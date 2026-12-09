package com.tarmi.mazut

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.File
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tempo pesme (BPM) iz razdvojenih stemova — red-po-red prevod iOS
 * `TempoDetector.swift`; opis algoritma i na čemu je proveren stoji tamo.
 * Ukratko: mono signal na pola frekvencije iz bubnjeva (ili zbir svih stemova
 * kad bubnjeva praktično nema), envelopa početaka iz spektralnog fluksa,
 * autokorelacija ocenjena na 1–4 perioda udarca uz log-normalni prior oko
 * 120 BPM, pa medijana 30 s prozora u ±6 % oko celopesmovne vrednosti.
 *
 * Konstante vDSP-a su ovde ispisane ručno i provereno ih je pogodila: Hann
 * `vDSP_HANN_NORM` je 0.8165·(1 − cos 2πn/N), a `vDSP_fft_zrip` daje 2× DFT.
 * Oba skaliraju spektar pre `log(1 + 1000·|X|)`, pa bi bez njih envelopa bila
 * malo drugačija nego na iOS-u.
 *
 * Ista verzija kao iOS: algoritam je isti, pa keširan rezultat važi.
 */
object TempoDetector {
    private const val TAG = "MazutTempo"
    const val VERSION = 1
    private const val RANGE_LO = 60.0
    private const val RANGE_HI = 200.0
    private const val PARTS = 4

    /** Procena tempa, ili null (nečitljiv/tih zvuk, prekinuto). */
    fun detect(context: Context, stems: List<File>, cancelled: () -> Boolean): Double? {
        val t0 = System.nanoTime()
        var signal: FloatArray? = null
        var rate = 0.0
        // Red modela: 0 = drums.
        readMono(stems[0])?.let { (mono, sr) ->
            if (rms(mono) > 0.003f) { signal = mono; rate = sr }   // ≈ −50 dBFS
        }
        if (signal == null) {
            var sum: FloatArray? = null
            for (f in stems) {
                if (cancelled()) return null
                val (mono, sr) = readMono(f) ?: continue
                val s = sum
                if (s == null) { sum = mono; rate = sr; continue }
                val n = minOf(s.size, mono.size)
                val out = if (n == s.size) s else s.copyOf(n)
                for (i in 0 until n) out[i] += mono[i]
                sum = out
            }
            signal = sum
        }
        val x = signal ?: return null
        if (x.isEmpty() || rate <= 0 || cancelled()) return null

        val t1 = System.nanoTime()
        val hop = 128
        val env = onsetEnvelope(x, hop)
        val t2 = System.nanoTime()
        if (cancelled()) return null
        val bpm = tempo(env, rate / hop, cancelled)
        Log.i(TAG, "profil: zvuk ${(t1 - t0) / 1_000_000} ms, envelopa ${(t2 - t1) / 1_000_000} ms, " +
            "autokorelacija ${(System.nanoTime() - t2) / 1_000_000} ms")
        return bpm
    }

    /**
     * Tempo envelope početaka (`onsetEnvelope`) sa `frameRate` okvira/s — iOS
     * `TempoDetector.tempo(envelope:frameRate:)`. Deli ga `ChordDetector`, kome
     * trebaju i sami udarci, ne samo BPM.
     */
    internal fun tempo(env: FloatArray, frameRate: Double, cancelled: () -> Boolean = { false }): Double? {
        if (env.size <= 1000) return null       // < ~6 s zvuka

        val global = bestTempo(env, 0, env.size, frameRate, RANGE_LO, RANGE_HI, true) ?: return null

        val win = (30 * frameRate).toInt()
        val step = (15 * frameRate).toInt()
        val lo = global * 0.94
        val hi = global * 1.06
        val local = ArrayList<Double>()
        var start = 0
        while (start + win <= env.size) {
            if (cancelled()) return null
            bestTempo(env, start, start + win, frameRate, lo, hi, false)?.let(local::add)
            start += step
        }
        if (local.size < 3) return global
        local.sort()
        return local[local.size / 2]
    }

    // ---- zvuk ----

    /**
     * Fajl → mono na pola frekvencije ((L+R)/2, parovi usrednjeni), dekodiran
     * u `PARTS` delova paralelno, svaki svojim kodekom na svojoj niti.
     *
     * Zašto ne `AudioDecoder`: kod sistemskog AAC dekodera (`c2.android.aac`)
     * svaki `queueInputBuffer` košta ~0.9 ms IPC-a, po AAC okviru od 1024
     * uzorka — stem od 219 s se zato dekodirao 15.7 s od ukupno 16.8 s
     * detekcije (izmereno; čekanje na izlaz 1 s, prepisivanje 3 s). Brže slanje
     * ne postoji, ali četiri kodeka rade uporedo: 16.8 → 6.5 s (izmereno, isti
     * rezultat 97.16 BPM). Osam delova nije donelo ništa merljivo — tada je
     * usko grlo sam `media.swcodec`. Usput nema ni dva puna
     * stereo bafera (~85 MB): svaki okvir ide pravo u svoj polu-uzorak.
     */
    internal fun readMono(file: File): Pair<FloatArray, Double>? {
        val probe = MediaExtractor()
        val format: MediaFormat
        try {
            probe.setDataSource(file.absolutePath)
            val i = (0 until probe.trackCount).firstOrNull {
                probe.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            format = probe.getTrackFormat(i)
        } catch (e: Throwable) {
            Log.w(TAG, "stem se ne otvara (${file.name}): ${e.message}")
            return null
        } finally {
            probe.release()
        }
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
            format.getLong(MediaFormat.KEY_DURATION) else return null
        val totalFrames = durationUs * rate / 1_000_000
        if (totalFrames < 2) return null
        val out = FloatArray((totalFrames / 2).toInt() + 1)

        // Granice delova su parni okviri, pa svaki polu-uzorak piše tačno jedna nit.
        val bounds = LongArray(PARTS + 1) { (totalFrames * it / PARTS) and 1L.inv() }
        bounds[PARTS] = Long.MAX_VALUE
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val threads = (0 until PARTS).map { k ->
            Thread({
                runCatching { decodePart(file, rate, bounds[k], bounds[k + 1], out) }
                    .onFailure {
                        Log.w(TAG, "deo $k (${file.name}): ${it.message}")
                        failed.set(true)
                    }
            }, "MazutTempo$k").apply { start() }
        }
        threads.forEach { it.join() }
        if (failed.get()) return null
        return out to rate / 2.0
    }

    /** Dekodira okvire [from, to) u `out` (polu-uzorak = 0.25·(L+R) dva okvira). */
    private fun decodePart(file: File, rate: Int, from: Long, to: Long, out: FloatArray) {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(file.absolutePath)
            val track = (0 until ex.trackCount).first {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            // ~100 ms ranije: AAC posle skoka treba prethodni okvir (kao `StemReader`).
            val fromUs = from * 1_000_000 / rate
            ex.seekTo(maxOf(0L, fromUs - 100_000), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var float = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var shorts = ShortArray(0)
            var floats = FloatArray(0)
            val deadline = System.nanoTime() + 120_000_000_000L
            while (true) {
                check(System.nanoTime() < deadline) { "dekoder ne završava" }
                while (!inputDone) {
                    val ii = c.dequeueInputBuffer(0)
                    if (ii < 0) break
                    val n = ex.readSampleData(c.getInputBuffer(ii)!!, 0)
                    if (n < 0 || ex.sampleTime * rate / 1_000_000 >= to) {
                        c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        c.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
                val oi = c.dequeueOutputBuffer(info, 2000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    continue
                }
                if (oi < 0) continue
                if (info.size > 0) {
                    val buf = c.getOutputBuffer(oi)!!.order(ByteOrder.nativeOrder())
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val f0 = (info.presentationTimeUs * rate + 500_000) / 1_000_000
                    if (float) {
                        val n = buf.remaining() / 4
                        if (floats.size < n) floats = FloatArray(n)
                        buf.asFloatBuffer().get(floats, 0, n)
                        put(n / channels, channels, f0, from, to, out) { floats[it] }
                    } else {
                        val n = buf.remaining() / 2
                        if (shorts.size < n) shorts = ShortArray(n)
                        buf.asShortBuffer().get(shorts, 0, n)
                        put(n / channels, channels, f0, from, to, out) { shorts[it] / 32768f }
                    }
                }
                c.releaseOutputBuffer(oi, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } finally {
            codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
            ex.release()
        }
    }

    private inline fun put(
        frames: Int, channels: Int, f0: Long, from: Long, to: Long, out: FloatArray,
        sample: (Int) -> Float,
    ) {
        for (i in 0 until frames) {
            val f = f0 + i
            if (f < from || f >= to) continue
            val h = (f / 2).toInt()
            if (h >= out.size) break
            val l = sample(i * channels)
            val r = if (channels > 1) sample(i * channels + 1) else l
            out[h] += 0.25f * (l + r)
        }
    }

    internal fun rms(x: FloatArray): Float {
        var s = 0.0
        for (v in x) s += v.toDouble() * v
        return sqrt(s / x.size).toFloat()
    }

    // ---- envelopa početaka ----

    internal fun onsetEnvelope(x: FloatArray, hop: Int): FloatArray {
        val n = 512
        val bins = n / 2
        if (x.size <= n) return FloatArray(0)
        val frames = (x.size - n) / hop + 1
        val window = FloatArray(n) { (0.8164966 * (1 - cos(2 * PI * it / n))).toFloat() }
        val fft = Fft(n)
        val re = FloatArray(n)
        val im = FloatArray(n)
        var mag = FloatArray(bins)
        var prev = FloatArray(bins)
        val env = FloatArray(frames)

        for (f in 0 until frames) {
            val off = f * hop
            for (i in 0 until n) { re[i] = x[off + i] * window[i]; im[i] = 0f }
            fft.forward(re, im)
            // Bin 0 nosi samo DC (Nyquist je kod vDSP-a spakovan u imagp[0] i
            // bačen); ostali binovi ×2 kao `vDSP_fft_zrip`.
            mag[0] = 2 * kotlin.math.abs(re[0])
            for (k in 1 until bins) {
                val m = 2 * sqrt(re[k] * re[k] + im[k] * im[k])
                mag[k] = m
            }
            var s = 0f
            for (k in 0 until bins) {
                val v = ln(1f + 1000f * mag[k])
                mag[k] = v
                val d = v - prev[k]
                if (d > 0) s += d
            }
            env[f] = if (f == 0) 0f else s
            val t = prev; prev = mag; mag = t
        }

        // Oduzmi pokretni prosek od ~1 s (centriran), zadrži pozitivni deo.
        val w = minOf(171, frames or 1)
        if (frames <= w) return env
        val count = frames - w + 1
        val sums = FloatArray(count)
        var acc = 0.0
        for (i in 0 until w) acc += env[i]
        sums[0] = acc.toFloat()
        for (i in 1 until count) {
            acc += env[i + w - 1] - env[i - 1]
            sums[i] = acc.toFloat()
        }
        val invW = 1f / w
        for (i in 0 until count) sums[i] *= invW
        val localAvg = FloatArray(frames) { sums[0] }
        System.arraycopy(sums, 0, localAvg, w / 2, count)
        for (i in (w / 2 + count) until frames) localAvg[i] = sums[count - 1]
        for (i in 0 until frames) env[i] = maxOf(0f, env[i] - localAvg[i])

        // Blago glačanje (trougao ±12 ms) — vidi iOS za razlog.
        val k = floatArrayOf(1f / 9, 2f / 9, 3f / 9, 2f / 9, 1f / 9)
        val padded = FloatArray(frames + 4)
        System.arraycopy(env, 0, padded, 2, frames)
        for (i in 0 until frames) {
            env[i] = padded[i] * k[0] + padded[i + 1] * k[1] + padded[i + 2] * k[2] +
                padded[i + 3] * k[3] + padded[i + 4] * k[4]
        }
        return env
    }

    // ---- tempo iz envelope ----

    private fun bestTempo(
        env: FloatArray, from: Int, to: Int, frameRate: Double,
        lo: Double, hi: Double, prior: Boolean,
    ): Double? {
        val beats = 4
        val len0 = to - from
        val maxLag = ((frameRate * 60 / lo) * beats).toInt() + 2
        if (len0 <= maxLag * 2) return null

        val acf = DoubleArray(maxLag + 1)
        for (lag in 0..maxLag) {
            val len = len0 - lag
            var dot = 0f
            var i = from
            val end = from + len
            while (i < end) { dot += env[i] * env[i + lag]; i++ }
            acf[lag] = dot.toDouble() / len
        }
        if (acf[0] <= 0) return null
        val a0 = acf[0]
        for (i in acf.indices) acf[i] /= a0

        fun acfAt(lag: Double): Double {
            val i = lag.toInt()
            if (i + 1 >= acf.size) return 0.0
            val t = lag - i
            return acf[i] * (1 - t) + acf[i + 1] * t
        }

        var bestBpm = 0.0
        var bestScore = Double.NEGATIVE_INFINITY
        var bpm = lo
        while (bpm <= hi) {
            val period = frameRate * 60 / bpm
            var score = 0.0
            for (m in 1..beats) score += acfAt(period * m)
            score += 0.5 * maxOf(acfAt(period / 2), acfAt(period / 3))
            if (prior) {
                val octaves = ln(bpm / 120) / ln(2.0)
                score *= exp(-0.5 * octaves * octaves)
            }
            if (score > bestScore) { bestScore = score; bestBpm = bpm }
            bpm += 0.05
        }
        return if (bestScore > 0) bestBpm else null
    }

    /** Kompleksni radix-2 FFT na mestu, unapred izračunati faktori. */
    internal class Fft(private val n: Int) {
        private val cosT = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
        private val sinT = FloatArray(n / 2) { (-sin(2 * PI * it / n)).toFloat() }
        private val rev = IntArray(n).also { r ->
            val bits = Integer.numberOfTrailingZeros(n)
            for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits)
        }

        fun forward(re: FloatArray, im: FloatArray) {
            for (i in 0 until n) {
                val j = rev[i]
                if (j > i) {
                    var t = re[i]; re[i] = re[j]; re[j] = t
                    t = im[i]; im[i] = im[j]; im[j] = t
                }
            }
            var size = 2
            while (size <= n) {
                val half = size / 2
                val step = n / size
                var start = 0
                while (start < n) {
                    var k = 0
                    for (j in start until start + half) {
                        val wr = cosT[k]; val wi = sinT[k]
                        val l = j + half
                        val tr = re[l] * wr - im[l] * wi
                        val ti = re[l] * wi + im[l] * wr
                        re[l] = re[j] - tr; im[l] = im[j] - ti
                        re[j] += tr; im[j] += ti
                        k += step
                    }
                    start += size
                }
                size *= 2
            }
        }
    }
}
