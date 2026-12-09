package com.tarmi.mazut

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * Akordi jedne pesme — iOS `ChordTrack` (`ChordDetector.swift`), red po red.
 * Isti JSON kao Swift `Codable` (`chords-v1.json`, `chord-edits.json` u folderu
 * pesme), pa keš i ispravke prelaze između platformi.
 *
 * `key`: 0…11 = dur na toj klasi tona, 12…23 = mol (pc + 12).
 */
data class ChordTrack(val version: Int, val key: Int, val chords: List<Segment>) {

    /**
     * Jedan odsečak. `root` null = bez akorda (tišina, samo bubnjevi).
     * `edited`: postavio ga je korisnik (`chord-edits.json`), ne detektor.
     */
    data class Segment(
        val start: Double,
        val end: Double,
        val root: Int?,
        val minor: Boolean,
        val edited: Boolean? = null,
    ) {
        /** Isti akord (koren i rod), bez obzira gde je i ko ga je postavio. */
        fun sameChord(other: Segment) =
            root == other.root && (root == null || minor == other.minor)
    }

    /**
     * Prepoznati akordi sa ispravkama korisnika preko njih: svaka ispravka
     * zameni sve ispod sebe u svom opsegu, redom kojim su sačuvane (novija
     * pobeđuje). Ispravke stoje odvojeno od detekcije, pa prežive i ponovnu
     * analizu novijom verzijom detektora.
     */
    fun applying(edits: List<Segment>): ChordTrack {
        if (edits.isEmpty()) return this
        var segments = chords
        for (edit in edits) {
            val out = ArrayList<Segment>()
            for (s in segments) {
                if (s.end <= edit.start || s.start >= edit.end) { out.add(s); continue }
                if (s.start < edit.start) out.add(s.copy(end = edit.start))
                if (s.end > edit.end) out.add(s.copy(start = edit.end))
            }
            out.add(edit.copy(edited = true))
            segments = out.sortedBy { it.start }
        }
        // Susedi koji su postali isti akord (oba prepoznata ili oba ispravljena) — jedan.
        val merged = ArrayList<Segment>()
        for (s in segments) {
            val last = merged.lastOrNull()
            if (last != null && last.sameChord(s) && last.edited == s.edited &&
                abs(last.end - s.start) < 1e-6
            ) {
                merged[merged.size - 1] = last.copy(end = s.end)
            } else {
                merged.add(s)
            }
        }
        return ChordTrack(version, key, merged)
    }

    /** Indeks odsečka koji svira u `time` (binarna pretraga), null van njih. */
    fun indexAt(time: Double): Int? {
        var lo = 0
        var hi = chords.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            when {
                time < chords[mid].start -> hi = mid - 1
                time >= chords[mid].end -> lo = mid + 1
                else -> return mid
            }
        }
        return null
    }

    /** Akord koji svira u `time` i sledeći pravi akord posle njega (preskače „bez akorda“). */
    fun nowAndNext(time: Double): Pair<Segment?, Segment?> {
        val i = indexAt(time)
        val from = i?.let { it + 1 } ?: chords.indexOfFirst { it.start > time }.let { if (it < 0) chords.size else it }
        val next = chords.drop(minOf(from, chords.size)).firstOrNull { it.root != null }
        return (i?.let { chords[it] }) to next
    }

    /** „F♯m“, „B♭“, „N.C.“ — povisilice ili snizilice kako ih piše tonalitet pesme. */
    fun nameOf(segment: Segment): String {
        val root = segment.root ?: return "N.C."
        return spell(root) + if (segment.minor) "m" else ""
    }

    val keyName: String get() = spell(key % 12) + if (key >= 12) " minor" else " major"

    /** Ime korena kako ga piše tonalitet ove pesme. */
    fun rootName(pc: Int) = spell(pc)

    private fun spell(pc: Int): String {
        // Odlučuje tonika paralelnog dura: G D A E B F♯ pišu povisilice, F B♭ E♭ A♭ D♭ snizilice.
        val major = if (key < 12) key else (key % 12 + 3) % 12
        return when (major) {
            7, 2, 9, 4, 11, 6 -> SHARPS[pc]
            5, 10, 3, 8, 1 -> FLATS[pc]
            else -> MIXED[pc]
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("version", version)
        .put("key", key)
        .put("chords", JSONArray().apply { chords.forEach { put(it.toJson()) } })

    companion object {
        private val SHARPS = listOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
        private val FLATS = listOf("C", "D♭", "D", "E♭", "E", "F", "G♭", "G", "A♭", "A", "B♭", "B")
        private val MIXED = listOf("C", "C♯", "D", "E♭", "E", "F", "F♯", "G", "A♭", "A", "B♭", "B")

        /**
         * `edits` bez opsega [start, end): ispravka unutar njega otpada, ona preko
         * ivice zadrži deo van njega. Pre čuvanja nove ispravke (da se sačuvane
         * nikad ne preklapaju) i za povratak na prepoznati akord.
         */
        fun editsWithout(edits: List<Segment>, start: Double, end: Double): List<Segment> {
            val out = ArrayList<Segment>()
            for (e in edits) {
                if (e.end <= start || e.start >= end) { out.add(e); continue }
                if (e.start < start) out.add(e.copy(end = start))
                if (e.end > end) out.add(e.copy(start = end))
            }
            return out
        }

        fun fromJson(o: JSONObject): ChordTrack {
            val arr = o.getJSONArray("chords")
            return ChordTrack(
                version = o.getInt("version"),
                key = o.getInt("key"),
                chords = (0 until arr.length()).map { segmentFromJson(arr.getJSONObject(it)) },
            )
        }

        internal fun segmentFromJson(o: JSONObject) = Segment(
            start = o.getDouble("start"),
            end = o.getDouble("end"),
            root = if (o.has("root") && !o.isNull("root")) o.getInt("root") else null,
            minor = o.optBoolean("minor", false),
            edited = if (o.has("edited") && !o.isNull("edited")) o.getBoolean("edited") else null,
        )
    }
}

/** Swift `Codable` izostavlja nil polja — isto i ovde. */
private fun ChordTrack.Segment.toJson(): JSONObject = JSONObject().apply {
    put("start", start)
    put("end", end)
    root?.let { put("root", it) }
    put("minor", minor)
    edited?.let { put("edited", it) }
}

/**
 * Keš akorda i ispravki u folderu pesme — iOS `ChordStore`. Folder koji je
 * nestao (pesma obrisana) se nikad ne pravi ponovo.
 */
object ChordStore {
    private const val FILE = "chords-v1.json"
    private const val EDITS = "chord-edits.json"

    fun load(dir: File): ChordTrack? = runCatching {
        ChordTrack.fromJson(JSONObject(File(dir, FILE).readText()))
    }.getOrNull()

    fun save(dir: File, track: ChordTrack) {
        if (!dir.isDirectory) return
        runCatching { File(dir, FILE).writeText(track.toJson().toString()) }
    }

    fun loadEdits(dir: File): List<ChordTrack.Segment> = runCatching {
        val arr = JSONArray(File(dir, EDITS).readText())
        (0 until arr.length()).map { ChordTrack.segmentFromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun saveEdits(dir: File, edits: List<ChordTrack.Segment>) {
        if (!dir.isDirectory) return
        val f = File(dir, EDITS)
        if (edits.isEmpty()) { f.delete(); return }
        runCatching { f.writeText(JSONArray().apply { edits.forEach { put(it.toJson()) } }.toString()) }
    }
}
