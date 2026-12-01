package com.tarmi.mazut

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Šta metronom svira na svakom udarcu (iOS `MetronomeSound`). */
enum class MetronomeSound(val label: String) {
    /** Sintetizovan sinusni klik, prvi udarac naglašen. */
    CLICK("Click"),
    /** Sintetizovani bubnjevi: kik na naglasku, hi-hat na ostalim. */
    DRUMS("Drums"),
}

/**
 * Jedan takt bubnjeva na fiksnoj mreži — iOS `DrumPattern`. `steps` ima
 * `beats * stepsPerBeat` polja, svako je niz slova glasova: `K` kik, `S` doboš,
 * `H` hi-hat, `-` pauza.
 */
class DrumPattern(val beats: Int, val stepsPerBeat: Int, val steps: List<String>)

/** Ritam za `MetronomeSound.DRUMS` — isti obrasci kao iOS `DrumGroove`. */
enum class DrumGroove(val label: String, val pattern: DrumPattern?) {
    /** Običan metronom u glasovima bubnjeva; jedini prati izabranu meru. */
    BASIC("Basic", null),
    ROCK("Rock", DrumPattern(4, 2, listOf("KH", "H", "SH", "H", "KH", "H", "SH", "H"))),
    SHUFFLE("Shuffle", DrumPattern(4, 3, listOf(
        "KH", "-", "H", "SH", "-", "H", "KH", "-", "H", "SH", "-", "H",
    ))),
    FUNK("Funk", DrumPattern(4, 4, listOf(
        "KH", "-", "H", "K", "SH", "-", "H", "-",
        "H", "-", "KH", "-", "SH", "-", "H", "K",
    ))),
    WALTZ("Waltz", DrumPattern(3, 2, listOf("KH", "H", "SH", "H", "SH", "H"))),
    BOSSA("Bossa", DrumPattern(4, 4, listOf(
        "KSH", "-", "H", "S", "KH", "-", "SH", "-",
        "KH", "-", "SH", "-", "KSH", "-", "H", "-",
    )));

    /** Fiksan broj udaraca u taktu, ili null kad ritam prati podešavanje. */
    val beats: Int? get() = pattern?.beats
}

/**
 * Metronom tačan na uzorak — iOS `Metronome`, bez provere tajminga (mikrofona).
 *
 * Isti princip kao na iOS-u: jedan takt se izrenderuje u bafer i taj bafer se
 * pušta u krug, pa tempo ne može da „pliva“ — razmak između udaraca je broj
 * uzoraka, ne tajmer. iOS za to ima `scheduleBuffer(.loops)`; ovde jedna nit
 * piše isti takt iznova u `AudioTrack` u blokirajućem režimu, pa `AudioTrack`
 * daje i sat i povratni pritisak (isto kao `StemPlayer`).
 *
 * `MODE_STATIC` sa `setLoopPoints` bi bio bliži iOS-u, ali takt od 6/4 na
 * 40 BPM je ~9 s zvuka, a statički bafer je ograničen deljenom memorijom i na
 * delu uređaja odbija toliko.
 *
 * Živi na nivou **procesa** (kao `PlayerHolder`): rotacija ne sme da napravi
 * drugi metronom dok prvi i dalje kucka.
 */
object Metronome {

    private const val TAG = "MazutMetronome"
    const val MIN_BPM = 40
    const val MAX_BPM = 240
    val TIME_SIGNATURES = listOf(1, 2, 3, 4, 6)

    var bpm by mutableStateOf(120)
        private set
    var beatsPerMeasure by mutableStateOf(4)
        private set
    var sound by mutableStateOf(MetronomeSound.CLICK)
        private set
    var groove by mutableStateOf(DrumGroove.BASIC)
        private set
    var isRunning by mutableStateOf(false)
        private set
    /**
     * Množilac tempa — brzina pesme u plejeru (iOS `tempoScale`). `bpm` ostaje
     * originalni tempo pesme; svira se `bpm × tempoScale`, pa klik prati
     * usporenu pesmu.
     */
    var tempoScale by mutableStateOf(1.0)
        private set

    /** Tempo koji se stvarno svira. */
    val effectiveBpm: Double get() = bpm * tempoScale

    /** Broj udaraca koji se stvarno svira: fiksan ritam pregazi podešavanje. */
    val activeBeatsPerMeasure: Int
        get() = if (sound == MetronomeSound.DRUMS) groove.beats ?: beatsPerMeasure else beatsPerMeasure

    /** Ritam drugačiji od `BASIC` sam određuje dužinu takta. */
    val grooveOverridesTimeSignature: Boolean
        get() = sound == MetronomeSound.DRUMS && groove.beats != null

    fun updateBpm(value: Int) {
        val v = value.coerceIn(MIN_BPM, MAX_BPM)
        if (v == bpm) return
        bpm = v
        if (isRunning) requestApply()
    }

    fun updateTempoScale(value: Double) {
        if (value == tempoScale) return
        tempoScale = value
        if (isRunning) requestApply()
    }

    fun updateTimeSignature(beats: Int) {
        if (beats == beatsPerMeasure) return
        beatsPerMeasure = beats
        if (isRunning) requestApply()
    }

    fun updateSound(value: MetronomeSound) {
        if (value == sound) return
        sound = value
        if (isRunning) requestApply()
    }

    fun updateGroove(value: DrumGroove) {
        if (value == groove) return
        groove = value
        if (isRunning && sound == MetronomeSound.DRUMS) requestApply()
    }

    fun toggle() = if (isRunning) stop() else start()

    /** Menja samo želju; zvuk joj se prilagodi na audio niti (`apply`). */
    fun start() {
        if (isRunning) return
        isRunning = true
        requestApply()
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        requestApply()
    }

    // ---- reprodukcija ----
    //
    // Sav rad sa `AudioTrack`-om ide na jednu pozadinsku nit. Glavna nit samo
    // menja stanje (`bpm`, `isRunning`…) i javi da zvuk treba uskladiti sa
    // njim. Zahtevi se spajaju: povlačenje klizača preko 120 BPM ne pravi 120
    // ponovnih pokretanja nego jedno ili dva — `apply` uvek čita **trenutno**
    // stanje, pa je dovoljno da se izvrši jednom posle poslednje promene.
    //
    // Audio nit nikad ne čita Compose stanje: `requestApply` na glavnoj niti
    // uzme snimak (`Settings`), a `apply` radi samo sa njim. Snimak nosi i
    // redni broj zahteva, pa neuspelo pokretanje vraća dugme na „Start“ samo
    // ako posle njega nije stigao noviji zahtev.
    //
    // Svaka promena pravi **nov** `AudioTrack` sa svojom niti pisača i svojim
    // znakom za zaustavljanje. Ranije se isti track pauzirao, praznio i ponovo
    // punio uz deljeni `writing`, i to je imalo dve rupe: pisač koji ne izađe
    // za 500 ms vidi `writing = true` sledećeg pokretanja i nastavi da piše
    // stari takt uporedo sa novim; a nije obećano da `flush` vraća
    // `playbackHeadPosition` na 0, pa je pokazivač udaraca mogao da stoji na
    // prvom. Nov track nema ni jedno ni drugo, a glava kreće od 0.
    //
    // Track oslobađa **njegov pisač**, kad izađe iz petlje — nikad kontrolna
    // nit. `release` dok druga nit stoji u nativnom `write` je trka u nativnom
    // kodu, a pisač koji ne izađe za 500 ms bi baš tu stajao. Zakasneli pisač
    // ne smeta: njegov track je već pauziran i ispražnjen, pa ništa ne čuje.

    private val audio = Executors.newSingleThreadExecutor { r -> Thread(r, "MazutMetronomeCtl") }
    private val applyPending = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    /** Sve što audio nit treba da zna o željenom zvuku, uzeto na glavnoj niti. */
    private class Settings(
        val gen: Int,
        val running: Boolean,
        val bpm: Double,
        val beats: Int,
        val sound: MetronomeSound,
        val pattern: DrumPattern?,
        /** Samo za log. */
        val grooveName: String?,
    )

    /** Najnoviji snimak; `apply` uzima samo njega, pa se zahtevi i dalje spajaju. */
    private val latest = AtomicReference<Settings?>(null)
    /** Redni broj zahteva — dira ga samo glavna nit. */
    private var requestGen = 0

    /** Poziva se sa glavne niti posle svake promene stanja koja menja zvuk. */
    private fun requestApply() {
        latest.set(
            Settings(
                gen = ++requestGen,
                running = isRunning,
                bpm = effectiveBpm,
                beats = activeBeatsPerMeasure,
                sound = sound,
                pattern = if (sound == MetronomeSound.DRUMS) groove.pattern else null,
                grooveName = if (sound == MetronomeSound.DRUMS) groove.name else null,
            )
        )
        if (applyPending.compareAndSet(false, true)) audio.execute(::apply)
    }

    /** Tekući track i njegov pisač — dira ih samo audio nit. */
    private class Playback(val track: AudioTrack, val writer: Thread, val running: AtomicBoolean)
    private var current: Playback? = null

    /** Za `currentBeat` sa glavne niti. */
    @Volatile private var playingTrack: AudioTrack? = null
    /** Dužina takta u okvirima i broj udaraca u njemu — za pokazivač udaraca. */
    @Volatile private var measureFrames = 0
    @Volatile private var measureBeats = 0
    private var sampleRate = 48_000

    private fun apply() {
        applyPending.set(false)
        val s = latest.get() ?: return
        halt()
        if (!s.running) return
        current = launch(s) ?: run {
            // Track se nije napravio — dugme ne sme da ostane na „Stop“. Ali
            // samo ako je ovo poslednji zahtev: novi „Start“ posle neuspeha
            // ima svoj `apply` i ne sme da bude poništen ovim.
            main.post { if (requestGen == s.gen) isRunning = false }
            null
        }
    }

    private fun halt() {
        val p = current ?: return
        current = null
        playingTrack = null
        p.running.set(false)
        // `pause` odblokira `write` koji čeka na mesto u baferu.
        runCatching { p.track.pause(); p.track.flush() }
        p.writer.join(500)
        // Bez `release` ovde: track oslobađa pisač kad izađe (vidi gore).
        if (p.writer.isAlive) Log.w(TAG, "pisač nije izašao za 500 ms; oslobodiće track sam")
    }

    private fun launch(s: Settings): Playback? {
        sampleRate = AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC)
            .takeIf { it > 0 } ?: 48_000
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT,
        )
        val t = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(max(minBytes, 4096) * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }.getOrElse {
            Log.w(TAG, "AudioTrack se ne pravi: ${it.message}")
            return null
        }

        val beats = s.beats
        val measure = makeMeasure(s)
        Log.i(TAG, "start: ${"%.1f".format(s.bpm)} BPM, $beats udaraca, ${s.sound.name}" +
            "${s.grooveName?.let { "/$it" } ?: ""}, " +
            "takt ${measure.size} okvira @ $sampleRate Hz")

        val running = AtomicBoolean(true)
        val writer = Thread({
            // Pisanje u komadima, ne ceo takt odjednom: blokirajući `write` od
            // 9 s ne bi primetio zaustavljanje sve dok ne isprazni bafer.
            val chunk = 1024
            var pos = 0
            try {
                while (running.get()) {
                    val n = min(chunk, measure.size - pos)
                    val w = runCatching { t.write(measure, pos, n, AudioTrack.WRITE_BLOCKING) }
                        .getOrDefault(-1)
                    if (w < 0) {
                        if (running.get()) Log.w(TAG, "write: $w")
                        break
                    }
                    pos += w
                    if (pos >= measure.size) pos = 0
                }
            } finally {
                // Izašao je sam (greška u `write`: izvučene slušalice, restart
                // audio servera), a niko ga nije zaustavio. Bez ovoga bi metronom
                // ćutao, a dugme ostalo na „Stop“.
                val died = running.get()
                if (playingTrack === t) playingTrack = null
                // Jedino mesto gde se track oslobađa: ovde u njemu sigurno niko ne piše.
                runCatching { t.release() }
                if (died) main.post { if (requestGen == s.gen) isRunning = false }
            }
        }, "MazutMetronome").apply { priority = Thread.MAX_PRIORITY }

        // `play` pre pisača: pisač koji odmah padne oslobodi track, a `play` na
        // oslobođenom tracku baca izuzetak. Pisanje posle `play` samo puni bafer.
        if (runCatching { t.play() }.isFailure) {
            Log.w(TAG, "play nije uspeo")
            t.release()
            return null
        }
        measureFrames = measure.size
        measureBeats = beats
        playingTrack = t
        writer.start()
        return Playback(t, writer, running)
    }

    /** Trenutni udarac (od 0) za vizuelni pokazivač; 0 dok ne svira. */
    fun currentBeat(): Int {
        val t = playingTrack ?: return 0
        val frames = measureFrames
        val beats = measureBeats
        if (frames <= 0 || beats <= 0) return 0
        // Svaki track je nov, pa glava kreće od 0 baš na početku takta.
        val head = runCatching { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL }
            .getOrDefault(0L)
        val pos = (head % frames).toInt()
        return (pos / max(1, frames / beats)).coerceIn(0, beats - 1)
    }

    // ---- bafer jednog takta (preslikano iz iOS `makeMeasureBuffer`) ----

    private fun makeMeasure(s: Settings): FloatArray {
        val framesPerBeat = max(1, (sampleRate * 60.0 / s.bpm).toInt())
        val beats = s.beats
        val total = framesPerBeat * beats
        val out = FloatArray(total)
        val rng = Rng()
        val pattern = s.pattern
        if (pattern != null) {
            val stepCount = pattern.beats * pattern.stepsPerBeat
            pattern.steps.take(stepCount).forEachIndexed { i, step ->
                // Celobrojna podela: koraci ostaju ravnomerni, bez nagomilanog zaokruživanja.
                val start = (total.toLong() * i / stepCount).toInt()
                for (voice in step) when (voice) {
                    'K' -> kick(out, start, rng)
                    'S' -> snare(out, start, rng)
                    'H' -> hiHat(out, start, rng)
                }
            }
        } else {
            for (beat in 0 until beats) {
                // Naglasak samo kad ima više od jednog udarca; 1/1 ostaje ravan.
                val accent = beats > 1 && beat == 0
                val start = beat * framesPerBeat
                when (s.sound) {
                    MetronomeSound.CLICK -> click(out, start, accent)
                    MetronomeSound.DRUMS ->
                        if (accent || beats == 1) kick(out, start, rng) else hiHat(out, start, rng)
                }
            }
        }
        normalize(out)
        return out
    }

    /** Glasovi koji se preklapaju mogu preći punu skalu — tad se takt utiša. */
    private fun normalize(out: FloatArray) {
        var peak = 0f
        for (s in out) peak = max(peak, abs(s))
        if (peak <= 0.95f) return
        val g = 0.95f / peak
        for (i in out.indices) out[i] *= g
    }

    /** Klik: sinus koji opada, naglašen na prvom udarcu. */
    private fun click(out: FloatArray, start: Int, accent: Boolean) {
        val total = out.size
        val frames = min(total, (sampleRate * 0.03).toInt())
        val decay = sampleRate * 0.008
        val freq = if (accent) 1500.0 else 1000.0
        val amp = if (accent) 0.9f else 0.55f
        for (n in 0 until frames) {
            val t = n.toDouble() / sampleRate
            val env = exp(-n / decay).toFloat()
            out[(start + n) % total] += sin(2 * PI * freq * t).toFloat() * env * amp
        }
    }

    /** Kik: sinus čija visina pada 140 → 48 Hz, sa kratkim šumom za napad. */
    private fun kick(out: FloatArray, start: Int, rng: Rng) {
        val total = out.size
        val frames = min(total, (sampleRate * 0.28).toInt())
        val transient = min(frames, (sampleRate * 0.004).toInt())
        var phase = 0.0
        for (n in 0 until frames) {
            val t = n.toDouble() / sampleRate
            val freq = 48 + 92 * exp(-t / 0.025)
            phase += 2 * PI * freq / sampleRate
            val env = exp(-t / 0.11).toFloat()
            var s = sin(phase).toFloat() * env * 0.85f
            if (n < transient) s += rng.noise() * (1 - n.toFloat() / transient) * 0.25f
            out[(start + n) % total] += s
        }
    }

    /** Hi-hat: beli šum kroz jednopolni visokopropusni filter, vrlo brzo opada. */
    private fun hiHat(out: FloatArray, start: Int, rng: Rng) {
        val total = out.size
        val frames = min(total, (sampleRate * 0.07).toInt())
        var prevIn = 0f
        var prevOut = 0f
        for (n in 0 until frames) {
            val x = rng.noise()
            prevOut = 0.87f * (prevOut + x - prevIn)
            prevIn = x
            val env = exp(-n.toDouble() / sampleRate / 0.012).toFloat()
            out[(start + n) % total] += prevOut * env * 0.4f
        }
    }

    /** Doboš: šum ograničenog opsega plus kratak ton od 185 Hz za telo. */
    private fun snare(out: FloatArray, start: Int, rng: Rng) {
        val total = out.size
        val frames = min(total, (sampleRate * 0.18).toInt())
        var prevIn = 0f
        var prevOut = 0f
        for (n in 0 until frames) {
            val t = n.toDouble() / sampleRate
            val x = rng.noise()
            prevOut = 0.7f * (prevOut + x - prevIn)
            prevIn = x
            val noiseEnv = exp(-t / 0.055).toFloat()
            val tone = sin(2 * PI * 185 * t).toFloat() * exp(-t / 0.03).toFloat() * 0.3f
            out[(start + n) % total] += prevOut * noiseEnv * 0.5f + tone
        }
    }

    /** Isti LCG i seme kao na iOS-u, pa takt zvuči isto na oba sistema. */
    private class Rng {
        private var state = -0x61c8864680b583ebL   // 0x9E3779B97F4A7C15
        fun noise(): Float {
            state = state * 6364136223846793005L + 1442695040888963407L
            return (state ushr 32).toInt().toFloat() / Int.MAX_VALUE
        }
    }
}
