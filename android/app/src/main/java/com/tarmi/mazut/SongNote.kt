package com.tarmi.mazut

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Beleške koje korisnik piše dok skida pesmu na sluh — iOS `SongNote.swift`:
 * kratka tablatura za gitaru/bas i slobodan tekst, vezani za deo pesme (A–B
 * petlju), za tačku u njoj ili za celu pesmu. Ritma namerno nema — čuje se sa
 * snimka.
 *
 * `notes.json` u folderu pesme ima **isti oblik** kao iOS Codable (ključevi i
 * nazivi tehnika), pa biblioteka može da pređe sa jednog sistema na drugi.
 */
enum class TabInstrument(val key: String, val label: String, val strings: List<String>) {
    /** Imena žica od najdeblje; indeks = `TabFret.string`. */
    GUITAR("guitar", "Guitar", listOf("E", "A", "D", "G", "B", "e")),
    BASS("bass", "Bass", listOf("E", "A", "D", "G"));

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key }
    }
}

/**
 * Tehnika na noti. `key` se čuva u `notes.json` (iOS rawValue). `above`: piše se
 * iznad žica, ne uz broj. Smer slajda i hammer/pull se ne čuva — sledi iz pragova.
 */
enum class TabTechnique(val key: String, val label: String, val symbol: String, val above: String? = null) {
    SLIDE("slide", "Slide", "/"),
    LEGATO("legato", "Hammer / pull", "h p"),
    VIBRATO("vibrato", "Vibrato", "~"),
    BEND_HALF("bendHalf", "Bend ½", "↑½"),
    BEND_FULL("bendFull", "Bend full", "↑1"),
    BEND_RELEASE("bendRelease", "Bend + release", "↑↓"),
    SLIDE_OUT("slideOut", "Slide out", "\\"),
    PALM_MUTE("palmMute", "Palm mute", "PM", "PM"),
    DEAD("dead", "Dead note", "x"),
    HARMONIC("harmonic", "Harmonic", "<>"),
    TAP("tap", "Tapping", "T", "T"),
    LET_RING("letRing", "Let ring", "ring", "ring"),
    TRILL("trill", "Trill", "tr", "tr"),
    TREMOLO("tremolo", "Tremolo", "trem", "trem");

    /** Tehnike koje ne mogu na istu notu sa ovom. */
    val excludes: List<TabTechnique>
        get() = GROUPS.firstOrNull { this in it }?.minus(this) ?: emptyList()

    companion object {
        private val GROUPS by lazy {
            listOf(listOf(SLIDE, LEGATO), listOf(BEND_HALF, BEND_FULL, BEND_RELEASE), listOf(DEAD, HARMONIC))
        }
    }
}

/** Jedna nota: žica (0 = najdeblja), prag i tehnike. */
data class TabFret(val string: Int, val fret: Int, val techniques: List<TabTechnique> = emptyList()) {
    fun with(t: TabTechnique, on: Boolean): TabFret {
        val rest = techniques.filter { it != t && !(on && it in t.excludes) }
        return copy(techniques = if (on) rest + t else rest)
    }
}

/** Kolona tablature: pragovi koji se sviraju zajedno, ili (bez njih) taktna crta. */
data class TabStep(val frets: List<TabFret> = emptyList()) {
    val isBar get() = frets.isEmpty()
    fun fretOn(string: Int): Int? = frets.firstOrNull { it.string == string }?.fret
}

data class SongNote(
    /** Velikim slovima, kao Swift-ov UUID. */
    val id: String = UUID.randomUUID().toString().uppercase(),
    /** Mesto u pesmi (s): `start` null = cela pesma, `end` null = tačka, ne deo. */
    val start: Double? = null,
    val end: Double? = null,
    val instrument: TabInstrument,
    val steps: List<TabStep> = emptyList(),
    val text: String = "",
) {
    /** Izmenjena beleška i nov kursor (izabrana kolona; -1 = ispred prve). */
    data class Edit(val note: SongNote, val cursor: Int)

    val isEmpty get() = steps.isEmpty() && text.isBlank()

    /** Jedan red za liniju vremena: prvi red teksta, inače prvi pragovi. */
    val title: String
        get() = text.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: steps.filter { !it.isBar }.take(8)
                .joinToString(" ") { s -> s.frets.joinToString("/") { it.fret.toString() } }

    /** Da li dosadašnja tablatura staje na žice instrumenta `other`. */
    fun fits(other: TabInstrument) =
        steps.all { s -> s.frets.all { it.string < other.strings.size } }

    /**
     * Znak ispred note do koje se dolazi slajdom ili hammer/pull-om: „/“ „\“ „h“
     * „p“, prema prethodnoj noti na istoj žici (bez nje: slajd odozdo / hammer).
     */
    fun linkSign(column: Int, string: Int): String? {
        val note = steps.getOrNull(column)?.frets?.firstOrNull { it.string == string } ?: return null
        val slide = TabTechnique.SLIDE in note.techniques
        if (!slide && TabTechnique.LEGATO !in note.techniques) return null
        val previous = steps.take(column).lastOrNull { it.fretOn(string) != null }?.fretOn(string)
        val down = previous != null && previous > note.fret
        return if (slide) (if (down) "\\" else "/") else (if (down) "p" else "h")
    }

    // ---- tehnike: na noti kolone na žici `string`, ili na svima (null) ----

    fun has(t: TabTechnique, column: Int, string: Int?): Boolean {
        val notes = steps.getOrNull(column)?.frets?.filter { string == null || it.string == string }
        return !notes.isNullOrEmpty() && notes.all { t in it.techniques }
    }

    fun toggleTechnique(t: TabTechnique, column: Int, string: Int?): SongNote {
        val step = steps.getOrNull(column) ?: return this
        val on = !has(t, column, string)
        return replacing(column, step.copy(frets = step.frets.map {
            if (string == null || it.string == string) it.with(t, on) else it
        }))
    }

    // ---- unos ----

    /** Nota u novoj koloni iza kursora. */
    fun insert(fret: Int, string: Int, after: Int) = insert(TabStep(listOf(TabFret(string, fret))), after)

    fun insertBar(after: Int) = insert(TabStep(), after)

    private fun insert(step: TabStep, after: Int): Edit {
        val at = (after + 1).coerceIn(0, steps.size)
        return Edit(copy(steps = steps.take(at) + step + steps.drop(at)), at)
    }

    /**
     * Pisanje akorda: nota ide u izabranu kolonu. Drugi prag na istoj žici je
     * ispravka (tehnike ostaju), isti prag je skida. Na taktnoj crti ili bez
     * izabrane kolone počinje novu.
     */
    fun toggle(fret: Int, string: Int, at: Int): Edit {
        val step = steps.getOrNull(at)
        if (step == null || step.isBar) return insert(fret, string, at)
        val old = step.frets.firstOrNull { it.string == string }
        val frets = when {
            old == null -> (step.frets + TabFret(string, fret)).sortedBy { it.string }
            old.fret == fret -> step.frets - old
            else -> step.frets.map { if (it === old) it.copy(fret = fret) else it }
        }
        // Prazna kolona bi se čitala kao taktna crta.
        return if (frets.isEmpty()) delete(at) else Edit(replacing(at, TabStep(frets)), at)
    }

    /** Briše kolonu; izabrana ostaje ona pre nje (-1 ako je nema), pa sledeći unos ide na njeno mesto. */
    fun delete(at: Int): Edit =
        if (at !in steps.indices) Edit(this, at)
        else Edit(copy(steps = steps.filterIndexed { i, _ -> i != at }), at - 1)

    private fun replacing(column: Int, step: TabStep) =
        copy(steps = steps.mapIndexed { i, s -> if (i == column) step else s })

    // ---- JSON (oblik iOS Codable-a: opcioni ključevi se izostavljaju) ----

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        start?.let { put("start", it) }
        end?.let { put("end", it) }
        put("instrument", instrument.key)
        put("text", text)
        put("steps", JSONArray().apply {
            steps.forEach { s ->
                put(JSONObject().put("frets", JSONArray().apply {
                    s.frets.forEach { f ->
                        put(JSONObject().put("string", f.string).put("fret", f.fret).apply {
                            if (f.techniques.isNotEmpty())
                                put("techniques", JSONArray().apply { f.techniques.forEach { put(it.key) } })
                        })
                    }
                }))
            }
        })
    }

    companion object {
        /** Baca na sve što ne razume (nepoznat instrument ili tehnika, žica van instrumenta). */
        fun fromJson(o: JSONObject): SongNote {
            val instrument = requireNotNull(TabInstrument.of(o.getString("instrument")))
            val steps = o.getJSONArray("steps").objects().map { s ->
                TabStep(s.getJSONArray("frets").objects().map { f ->
                    val keys = f.optJSONArray("techniques")
                    TabFret(
                        f.getInt("string").also { require(it in instrument.strings.indices) },
                        f.getInt("fret"),
                        (0 until (keys?.length() ?: 0)).map { i ->
                            TabTechnique.entries.first { it.key == keys!!.getString(i) }
                        },
                    )
                })
            }
            return SongNote(
                id = o.getString("id"),
                start = if (o.isNull("start")) null else o.getDouble("start"),
                end = if (o.isNull("end")) null else o.getDouble("end"),
                instrument = instrument, steps = steps, text = o.getString("text"),
            )
        }

        private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
    }
}

/** `notes.json` u folderu pesme — iOS `SongNoteStore`. */
object SongNoteStore {
    private const val FILE = "notes.json"

    data class Loaded(
        val notes: List<SongNote> = emptyList(),
        /**
         * Neke beleške nisu mogle da se pročitaju; original je sačuvan pored. Važi pri
         * svakom čitanju do `acknowledgeLost` — pesma se otvara i bez otvaranja beleški.
         */
        val lostSome: Boolean = false,
        /** False: fajl postoji, ali ne može da se pročita ni skloni — preko njega se ne piše. */
        val writable: Boolean = true,
    )

    private const val UNREADABLE = "notes-unreadable-"

    private fun unreadableFiles(dir: File) =
        dir.listFiles { f -> f.name.startsWith(UNREADABLE) }?.toList() ?: emptyList()

    /** Korisnik je video upozorenje: fajlovi ostaju, pod imenom koje više ne upozorava. */
    fun acknowledgeLost(dir: File) =
        unreadableFiles(dir).forEach { it.renameTo(File(dir, it.name.replace(UNREADABLE, "notes-kept-"))) }

    /** Svaka beleška se čita posebno, pa jedna neispravna ne odnese ostale. */
    fun load(dir: File): Loaded {
        val file = File(dir, FILE)
        val lostBefore = unreadableFiles(dir).isNotEmpty()
        if (!file.exists()) return Loaded(lostSome = lostBefore)
        val raw = runCatching { file.readText() }.getOrNull()
            ?: return Loaded(lostSome = true, writable = false)
        val array = runCatching { JSONArray(raw) }.getOrNull()
        val notes = if (array == null) emptyList() else (0 until array.length()).mapNotNull { i ->
            runCatching { SongNote.fromJson(array.getJSONObject(i)) }.getOrNull()
        }
        if (array != null && notes.size == array.length()) return Loaded(notes, lostSome = lostBefore)
        // Ovo je neko kucao rukom: prvo sačuvaj original, pa tek onda upiši ono
        // što je pročitano (tako se sklanja jednom, ne pri svakom otvaranju).
        val aside = File(dir, "$UNREADABLE${System.currentTimeMillis() / 1000}.json")
        if (runCatching { aside.writeText(raw) }.isFailure) {
            aside.delete()
            return Loaded(notes, lostSome = true, writable = false)
        }
        save(dir, notes)
        return Loaded(notes, lostSome = true)
    }

    /** False ako ništa nije upisano (pun disk, ili je pesma obrisana — folder se ne pravi ponovo). */
    fun save(dir: File, notes: List<SongNote>): Boolean {
        if (!dir.isDirectory) return false
        val file = File(dir, FILE)
        if (notes.isEmpty()) return !file.exists() || file.delete()
        // Preko privremenog fajla: prekid usred upisa ne sme da ostavi pola beleški.
        val tmp = File(dir, "$FILE.tmp")
        return runCatching {
            tmp.writeText(JSONArray().apply { notes.forEach { put(it.toJson()) } }.toString())
            check(tmp.renameTo(file))
        }.onFailure { tmp.delete() }.isSuccess
    }
}
