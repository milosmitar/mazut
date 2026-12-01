package com.tarmi.mazut.learning

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Detekcija visine sa mikrofona — iOS `Tuner`: YIN nad prozorom od 8192
 * uzorka, medijana poslednjih pet očitavanja, pa najbliža nota i odstupanje u
 * centima.
 *
 * Jedna nit čita `AudioRecord` u komadima od 4096 uzoraka (~85 ms na 48 kHz,
 * isto koliko iOS tap) i na istoj niti radi YIN; očitavanje ide na glavnu nit.
 * Izvor je `UNPROCESSED` gde ga telefon ima, inače `VOICE_RECOGNITION` — oba
 * bez AGC-a, Android parnjak iOS `.measurement` moda.
 *
 * Dozvolu za mikrofon traži ekran pre `start()`; ovde se samo javi ako je
 * nema (`AudioRecord` se tad ne inicijalizuje).
 */
class Tuner(private val context: Context) {

    var isRunning by mutableStateOf(false)
        private set
    var hasSignal by mutableStateOf(false)
        private set
    var midiNote by mutableStateOf(0)
        private set
    var cents by mutableStateOf(0.0)
        private set
    /** Zašto mikrofon ne sluša iako je trebalo — bez ovoga bi vežba čekala večno. */
    var failure by mutableStateOf<String?>(null)
        private set

    /** Svako očitavanje (`midi` null bez upotrebljivog tona) sa RMS nivoom najnovijeg komada. */
    var onReading: ((midi: Int?, cents: Double, level: Float) -> Unit)? = null
    /** Mikrofon je stao sam od sebe — vidi `failure`. */
    var onFailure: (() -> Unit)? = null

    val noteNameWithOctave: String get() = noteName(midiNote, withOctave = true)

    private val main = Handler(Looper.getMainLooper())
    private var thread: Thread? = null
    /** Snimač tekuće sesije — `stop()` ga zaustavi, pa se blokirani `read` odmah vrati. */
    @Volatile private var record: AudioRecord? = null
    /** `start()` čeka da stara nit pusti snimač (ponovni pokušaj, ne blokiranje glavne niti). */
    private var pendingStart: Runnable? = null
    /** Broj sesije: očitavanja zakasnela posle `stop()` nose stari broj i bacaju se. */
    @Volatile private var session = 0
    private val history = ArrayDeque<Double>()

    fun start() {
        if (isRunning || pendingStart != null) return
        failure = null
        startWhenFree(attempt = 0)
    }

    /**
     * Prethodna nit još drži snimač dok ne izađe; drugi snimač otvoren uporedo
     * neki telefoni odbiju. `stop()` je zaustavio snimač, pa nit izlazi za
     * nekoliko ms — ovde se samo sačeka, na glavnoj niti bez blokiranja.
     */
    private fun startWhenFree(attempt: Int) {
        pendingStart = null
        val old = thread
        if (old != null && old.isAlive) {
            if (attempt >= 20) {   // ~1 s: stara nit je zaglavljena
                fail("Couldn't open the microphone. Check that no other app is using it.")
                return
            }
            val r = Runnable { startWhenFree(attempt + 1) }
            pendingStart = r
            main.postDelayed(r, 50)
            return
        }
        thread = null
        open()
    }

    @SuppressLint("MissingPermission")   // ekran je proverio dozvolu
    private fun open() {
        val id = ++session
        val rate = AudioTrackRate.preferred(context)
        // ~85 ms po očitavanju na svakoj stopi (4096 na 48 kHz, kao iOS tap):
        // `NoteTrainer.HOLD_READINGS` broji očitavanja, ne milisekunde.
        val chunkSize = (rate * CHUNK_SECONDS).toInt().coerceIn(1024, WINDOW)
        val source = if (supportsUnprocessed()) MediaRecorder.AudioSource.UNPROCESSED
            else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val minBytes = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val record = runCatching {
            AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT,
                max(minBytes, chunkSize * 4 * 2))
        }.getOrNull()
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            record?.release()
            fail("Couldn't open the microphone. Check that no other app is using it.")
            return
        }
        runCatching { record.startRecording() }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.release()
            fail("Couldn't open the microphone. Check that no other app is using it.")
            return
        }
        isRunning = true
        history.clear()
        this.record = record

        thread = Thread({
            val window = FloatArray(WINDOW)
            var filled = 0
            val chunk = FloatArray(chunkSize)
            try {
                while (session == id) {
                    val n = record.read(chunk, 0, chunkSize, AudioRecord.READ_BLOCKING)
                    if (session != id) break
                    if (n <= 0) {
                        Log.w(TAG, "read: $n")
                        main.post { if (session == id) { stop(); fail("The microphone stopped.") } }
                        break
                    }
                    // Klizni prozor: zadnjih WINDOW uzoraka.
                    if (filled + n <= WINDOW) {
                        System.arraycopy(chunk, 0, window, filled, n)
                        filled += n
                    } else {
                        val keep = WINDOW - n
                        System.arraycopy(window, filled - keep, window, 0, keep)
                        System.arraycopy(chunk, 0, window, keep, n)
                        filled = WINDOW
                    }
                    if (filled < WINDOW) continue
                    val freq = detectPitch(window, rate.toDouble())
                    val level = rms(chunk, n)
                    main.post { if (session == id) apply(freq, level) }
                }
            } finally {
                runCatching { record.stop() }
                record.release()
            }
        }, "MazutTuner").apply { start() }
    }

    fun stop() {
        pendingStart?.let(main::removeCallbacks)
        pendingStart = null
        session++
        // `stop` (ne `release`) odblokira `read` koji čeka; nit zatim izađe i
        // sama oslobodi snimač, pa se on nikad ne oslobađa dok se iz njega čita.
        record?.let { runCatching { it.stop() } }
        record = null
        if (!isRunning) return
        isRunning = false
        hasSignal = false
        history.clear()
    }

    private fun fail(message: String) {
        failure = message
        onFailure?.invoke()
    }

    private fun apply(freq: Double, level: Float) {
        if (!isRunning) return
        if (freq <= 0) {
            hasSignal = false
            onReading?.invoke(null, 0.0, level)
            return
        }
        history.addLast(freq)
        if (history.size > 5) history.removeFirst()
        val f = median(history)
        val (midi, c) = midiAndCents(f)
        midiNote = midi
        cents = c
        hasSignal = true
        onReading?.invoke(midi, c, level)
    }

    private fun supportsUnprocessed(): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
    }

    companion object {
        private const val TAG = "MazutTuner"
        /** 4096 uzoraka na 48 kHz — koliko iOS tap daje po očitavanju. */
        private const val CHUNK_SECONDS = 4096.0 / 48_000
        /** ~170 ms na 48 kHz — dovoljno za duboku E (~82 Hz) sa rezervom. */
        private const val WINDOW = 8192
        private const val MIN_FREQ = 60.0
        private const val MAX_FREQ = 1200.0
        private const val RMS_GATE = 0.01f

        private fun rms(x: FloatArray, n: Int): Float {
            var s = 0.0
            for (i in 0 until n) s += x[i] * x[i]
            return sqrt(s / max(1, n)).toFloat()
        }

        /** YIN — Hz, ili 0 kad ton nije periodičan ili dovoljno glasan. */
        fun detectPitch(x: FloatArray, sampleRate: Double): Double {
            val n = x.size
            val maxTau = min(n / 2, (sampleRate / MIN_FREQ).toInt())
            val minTau = max(2, (sampleRate / MAX_FREQ).toInt())
            if (maxTau <= minTau + 1) return 0.0
            if (rms(x, n) < RMS_GATE) return 0.0

            // 1) d(τ) = Σ (x[j] − x[j+τ])²
            val diff = FloatArray(maxTau)
            for (tau in 1 until maxTau) {
                var sum = 0f
                val count = n - tau
                for (j in 0 until count) {
                    val d = x[j] - x[j + tau]
                    sum += d * d
                }
                diff[tau] = sum
            }
            // 2) kumulativna normalizovana razlika
            val cmnd = FloatArray(maxTau) { 1f }
            var running = 0f
            for (tau in 1 until maxTau) {
                running += diff[tau]
                cmnd[tau] = if (running > 0) diff[tau] * tau / running else 1f
            }
            // 3) prvi lokalni minimum ispod praga
            var tau = minTau
            var found = -1
            while (tau < maxTau) {
                if (cmnd[tau] < 0.15f) {
                    while (tau + 1 < maxTau && cmnd[tau + 1] < cmnd[tau]) tau++
                    found = tau
                    break
                }
                tau++
            }
            if (found <= 0) return 0.0
            // 4) parabola kroz (τ−1, τ, τ+1)
            val better = if (found in 1 until maxTau - 1) {
                val s0 = cmnd[found - 1].toDouble()
                val s1 = cmnd[found].toDouble()
                val s2 = cmnd[found + 1].toDouble()
                val denom = s0 - 2 * s1 + s2
                if (denom != 0.0) found + (s0 - s2) / (2 * denom) else found.toDouble()
            } else found.toDouble()
            return if (better > 0) sampleRate / better else 0.0
        }

        private fun median(v: Collection<Double>): Double {
            if (v.isEmpty()) return 0.0
            val s = v.sorted()
            val mid = s.size / 2
            return if (s.size % 2 == 0) (s[mid - 1] + s[mid]) / 2 else s[mid]
        }

        fun midiAndCents(f: Double): Pair<Int, Double> {
            val exact = 69 + 12 * log2(f / 440)
            val midi = exact.roundToInt()
            return midi to (exact - midi) * 100
        }
    }
}

/** Izvorna stopa uređaja (ona bez preuzorkovanja), 48 kHz ako je telefon ne kaže. */
private object AudioTrackRate {
    fun preferred(context: Context): Int {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()?.takeIf { it > 0 } ?: 48_000
    }
}
