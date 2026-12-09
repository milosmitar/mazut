package com.tarmi.mazut

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * Podešavanja vežbanja jedne pesme — iOS `PracticeSettings`: brzina, tempo i
 * A–B petlja. Isti JSON oblik kao na iOS-u (`practice.json` u folderu pesme),
 * pa fajl prelazi između platformi i briše se zajedno sa pesmom.
 */
data class PracticeSettings(
    /** Brzina puštanja (1 = original). */
    val rate: Float? = null,
    /** Tempo koji je našao `TempoDetector` (računa se jednom po pesmi). */
    val detectedBPM: Double? = null,
    /** Tempo metronoma koji je korisnik izabrao za ovu pesmu (null = detektovani). */
    val bpm: Int? = null,
    /**
     * `TempoDetector.VERSION` koja je dala `detectedBPM` — upisuje se i kad
     * ništa nije nađeno, da se pesma bez prepoznatljivog tempa ne analizira na
     * svakom otvaranju.
     */
    val tempoVersion: Int? = null,
    val abLoop: SavedLoop? = null,
) {
    data class SavedLoop(val start: Double, val end: Double?, val enabled: Boolean?)

    val isEmpty: Boolean
        get() = (rate ?: 1f) == 1f && detectedBPM == null && bpm == null &&
            tempoVersion == null && abLoop == null
}

object PracticeStore {
    private const val TAG = "MazutPractice"
    private const val FILE = "practice.json"

    fun load(dir: File): PracticeSettings {
        val f = File(dir, FILE)
        if (!f.isFile) return PracticeSettings()
        return runCatching {
            val o = JSONObject(f.readText())
            PracticeSettings(
                rate = o.optDoubleOrNull("rate")?.toFloat(),
                detectedBPM = o.optDoubleOrNull("detectedBPM"),
                bpm = if (o.has("bpm")) o.getInt("bpm") else null,
                tempoVersion = if (o.has("tempoVersion")) o.getInt("tempoVersion") else null,
                abLoop = o.optJSONObject("abLoop")?.let { l ->
                    PracticeSettings.SavedLoop(
                        start = l.getDouble("start"),
                        end = l.optDoubleOrNull("end"),
                        enabled = if (l.has("enabled")) l.getBoolean("enabled") else null,
                    )
                },
            )
        }.getOrElse {
            Log.w(TAG, "practice.json se ne čita: ${it.message}")
            PracticeSettings()
        }
    }

    /**
     * Upis; prazna podešavanja brišu fajl. Folder se nikad ne pravi — ako ga
     * nema, pesma je obrisana i ne sme da ostane siroče sa samo ovim fajlom.
     */
    fun save(dir: File, s: PracticeSettings) {
        if (!dir.isDirectory) return
        val f = File(dir, FILE)
        if (s.isEmpty) { f.delete(); return }
        val o = JSONObject()
        s.rate?.let { o.put("rate", it.toDouble()) }
        s.detectedBPM?.let { o.put("detectedBPM", it) }
        s.bpm?.let { o.put("bpm", it) }
        s.tempoVersion?.let { o.put("tempoVersion", it) }
        s.abLoop?.let { l ->
            o.put("abLoop", JSONObject().apply {
                put("start", l.start)
                l.end?.let { put("end", it) }
                l.enabled?.let { put("enabled", it) }
            })
        }
        runCatching {
            val tmp = File(dir, "$FILE.tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(f)) { f.writeText(o.toString()); tmp.delete() }
        }.onFailure { Log.w(TAG, "practice.json se ne upisuje: ${it.message}") }
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (has(key) && !isNull(key)) getDouble(key) else null
}

/**
 * Stanje vežbanja **otvorene** pesme — ono što iOS drži u `ContentView`
 * (`detectedBPM`, `songBPM`, `bpmBeforePlayer`).
 *
 * Živi na nivou procesa, kao `PlayerHolder`: rotacija pravi novu Activity, a
 * plejer (sa petljom i brzinom) i dalje svira — da ovo stoji u Compose stanju,
 * posle rotacije bi se zaboravio izmereni tempo i tempo metronoma pre plejera.
 */
object PracticeSession {
    private const val TAG = "MazutTempo"

    /** Folder otvorene pesme; null kad plejer nije otvoren. */
    var dir: File? = null
        private set
    var detectedBPM by mutableStateOf<Double?>(null)
        private set
    var songBPM by mutableStateOf<Int?>(null)
        private set
    private var tempoVersion: Int? = null
    /** Detekcija tempa je u toku (za „detecting…“). */
    var detecting by mutableStateOf(false)
        private set

    /** `--ez retempo true`: sledeće otvaranje meri tempo iznova, keš se ignoriše. */
    @Volatile var forceTempoOnce = false

    /** Tempo metronoma pre ulaska u plejer — vraća se na izlasku (iOS `bpmBeforePlayer`). */
    private var bpmBeforePlayer: Int? = null
    /** Redni broj otvaranja — rezultat detekcije za staru pesmu se odbacuje. */
    // @Volatile: čita ga i nit detekcije tempa (`cancelled`), a menja glavna nit.
    @Volatile private var generation = 0

    /**
     * Posle `PlayerHolder.forFiles`: vrati brzinu, petlju i tempo metronoma;
     * tempo pesme koji još nije izmeren meri se u pozadini.
     *
     * Petlja se vraća odakle god da je pesma otvorena (biblioteka, plejlista,
     * mešanje), ali uvek **isključena** — `enabled` iz fajla se zanemaruje.
     * Ponavlja se tek kad je korisnik uključi, pa vežbačka petlja ne može da
     * zarobi puštanje plejliste. Isto kao iOS (od 2026-12).
     */
    fun restore(
        context: Context,
        player: StemPlayer,
        stems: List<File>,
    ) {
        val d = stems.first().parentFile ?: return
        if (bpmBeforePlayer == null) bpmBeforePlayer = Metronome.bpm
        val gen = ++generation
        dir = d
        val saved = PracticeStore.load(d)
        player.setRate(saved.rate ?: 1f)
        saved.abLoop?.let { player.restoreLoop(it.start, it.end, enabled = false) }
        Metronome.updateTempoScale(player.rate.toDouble())

        detectedBPM = saved.detectedBPM
        songBPM = saved.bpm
        tempoVersion = saved.tempoVersion
        (saved.bpm ?: saved.detectedBPM?.let(::metronomeBpm))?.let(Metronome::updateBpm)
        detecting = false
        val force = forceTempoOnce.also { forceTempoOnce = false }
        if (saved.tempoVersion == TempoDetector.VERSION && !force) return

        detecting = true
        val app = context.applicationContext
        Thread({
            val t0 = System.nanoTime()
            val found = TempoDetector.detect(app, stems) { gen != generation }
            Log.i(TAG, "tempo: ${found?.let { "%.2f BPM".format(it) } ?: "nije nađen"} " +
                "za ${(System.nanoTime() - t0) / 1_000_000} ms")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (gen != generation) return@post
                detecting = false
                tempoVersion = TempoDetector.VERSION
                if (found != null) {
                    detectedBPM = found
                    if (songBPM == null) Metronome.updateBpm(metronomeBpm(found))
                }
                save(player)
            }
        }, "MazutTempo").start()
    }

    /** Pesma zatvorena: metronom se vraća na tempo koji je imao pre plejera. */
    fun close() {
        generation++
        dir = null
        detecting = false
        detectedBPM = null
        songBPM = null
        Metronome.updateTempoScale(1.0)
        bpmBeforePlayer?.let(Metronome::updateBpm)
        bpmBeforePlayer = null
    }

    /** Sačuvaj brzinu, tempo i petlju otvorene pesme (iOS `savePractice`). */
    fun save(player: StemPlayer) {
        val d = dir ?: return
        if (player.openedFor != d.path) return
        val loop = player.loopStart?.let {
            PracticeSettings.SavedLoop(it, player.loopEnd, if (player.loopEnabled) true else null)
        }
        PracticeStore.save(d, PracticeSettings(
            rate = player.rate,
            detectedBPM = detectedBPM,
            bpm = songBPM,
            tempoVersion = tempoVersion,
            abLoop = loop,
        ))
    }

    /** Korisnik je u plejeru namestio tempo — pamti se za ovu pesmu. */
    fun setSongBpm(player: StemPlayer, bpm: Int) {
        val v = bpm.coerceIn(Metronome.MIN_BPM, Metronome.MAX_BPM)
        Metronome.updateBpm(v)
        songBPM = v
        save(player)
    }

    /** Nazad na detektovani tempo (zaboravi izbor korisnika). */
    fun useDetectedBpm(player: StemPlayer) {
        val d = detectedBPM ?: return
        Metronome.updateBpm(metronomeBpm(d))
        songBPM = null
        save(player)
    }

    /** Tempo metronoma dolazi od detekcije (korisnik ga nije menjao). */
    val bpmIsDetected: Boolean
        get() = songBPM == null && detectedBPM?.let(::metronomeBpm) == Metronome.bpm

    fun metronomeBpm(bpm: Double): Int =
        bpm.roundToInt().coerceIn(Metronome.MIN_BPM, Metronome.MAX_BPM)
}
