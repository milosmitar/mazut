package com.tarmi.mazut

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Dekodiranje u `PARTS` delova uporedo, svaki svojim kodekom na svojoj niti.
 *
 * **Zašto.** Sistemski softverski dekoderi (`c2.android.aac`, `…mp3`) naplate
 * ~0.9 ms IPC-a za svaki `queueInputBuffer`, a to je jedan poziv po okviru od
 * ~1000 uzoraka: stem od 219 s se dekodirao ~16 s, iako sam dekoder čeka na
 * izlaz samo ~1 s (izmereno, vidi `TempoDetector`). Brže slanje ne postoji;
 * četiri kodeka rade uporedo.
 *
 * **Kako se delovi slažu.** Deo 0 kreće od početka bez traženja, pa su
 * njegovi uzorci tačno ono što bi dalo sekvencijalno dekodiranje (uključujući
 * ono što dekoder sam odseče na početku). Deo k premotava malo pre svoje
 * granice i slaže se **po vremenskoj oznaci izlaza**, uz pomak `c0` izmeren na
 * delu 0 (razlika brojanja uzoraka i oznaka — npr. odsečen uvodni okvir AAC-a).
 *
 * **Zašto se spoj proverava.** Oznake nisu svuda tačne: kod VBR mp3 bez tabele
 * `MediaExtractor` traži približno, pa bi spoj po oznakama ponovio ili preskočio
 * komad zvuka — tiho, i to u ulazu za razdvajanje. Zato svaki deo dekodira još
 * `OVERLAP_US` preko svoje granice, a spoj se prihvata samo ako se taj komad
 * poklapa sa početkom sledećeg dela (posle poravnanja, vidi `findLag`).
 * Inače `null` → sekvencijalno.
 */
object ParallelDecoder {
    const val TAG = "MazutDecoder"
    private const val PARTS = 4
    /** Kraće od ovoga ne vredi deliti. */
    private const val MIN_US = 20_000_000L
    /** Koliko pre granice deo počinje (stanje dekodera: AAC preklop, mp3 rezervoar bitova). */
    private const val PREROLL_US = 250_000L
    /** Koliko deo dekodira preko svoje granice, za proveru spoja. */
    private const val OVERLAP_US = 500_000L
    /** Najveća dozvoljena razlika na spoju (16-bit dekoder: obično tačno 0). */
    private const val TOLERANCE = 1e-3f
    private const val TIMEOUT_NS = 600L * 1_000_000_000L
    /** Najveći pomak spoja koji se traži (~0.1 s); preroll od 0.25 s ga pokriva. */
    private const val MAX_LAG = 4800
    /** Srednja snaga (L+R)² ispod koje je preklop „tih“ (~ −60 dBFS). */
    private const val SILENCE_POWER = 1e-6


    /** Deo: uzorci u direktnim baferima + (oznaka → indeks) za svaki izlazni bafer. */
    private class Part(cap: Int) {
        var left: FloatBuffer = direct(cap)
        var right: FloatBuffer = direct(cap)
        var size = 0
        var rate = 0
        val ptsUs = ArrayList<Long>()
        val offsets = ArrayList<Int>()

        fun ensure(extra: Int) {
            if (size + extra <= left.capacity()) return
            var cap = left.capacity().coerceAtLeast(1)
            while (cap < size + extra) cap = cap + cap / 2 + 1
            left = grow(left, cap); right = grow(right, cap)
        }

        private fun grow(old: FloatBuffer, cap: Int): FloatBuffer {
            val n = direct(cap)
            old.position(0); old.limit(size)
            n.put(old)
            n.clear()
            return n
        }
    }

    private fun direct(frames: Int): FloatBuffer =
        ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** null = ne može paralelno (pozivalac radi sekvencijalno). */
    /**
     * Pomak dela `b` (od pretpostavljenog `ib0`) pri kom se njegov početak
     * bit-identično poklapa sa krajem dela `a` od `ia0`; najmanji |pomak| prvi.
     */
    private fun findLag(a: Part, b: Part, ia0: Int, ib0: Int, len: Int): Int? {
        val quick = minOf(len, 1000)
        for (d in 0..MAX_LAG) {
            for (lag in if (d == 0) intArrayOf(0) else intArrayOf(d, -d)) {
                val ib = ib0 + lag
                if (ib < 0 || ib + len > b.size) continue
                if (matches(a, b, ia0, ib, quick) && matches(a, b, ia0, ib, len)) return lag
            }
        }
        return null
    }

    private fun matches(a: Part, b: Part, ia: Int, ib: Int, len: Int): Boolean {
        for (j in 0 until len) {
            if (abs(a.left.get(ia + j) - b.left.get(ib + j)) > TOLERANCE) return false
            if (abs(a.right.get(ia + j) - b.right.get(ib + j)) > TOLERANCE) return false
        }
        return true
    }

    /**
     * Formati za koje je na telefonu provereno da je paralelno dekodiranje
     * **celog fajla** identično sekvencijalnom (`--es decodetest`, 2026-12-01,
     * Redmi Note 14): wav 5.9×, flac 5.8×, opus 4.6× (posle poravnanja −312).
     *
     * Namerno NE:
     * - **AAC (m4a)**: Androidov AAC dekoder ima limiter čije stanje zavisi od
     *   cele istorije. Posle skoka vrhove stišava drugačije, i to se razilazi
     *   tek kasnije — spoj je prošao proveru, a fajl se razlikovao na 495 166
     *   uzoraka do 203. sekunde (razlika do 0.89). Nijedna verzija nije
     *   „tačnija“ (obe su tu 13 dB od ffmpeg-a), ali ulaz za razdvajanje ne sme
     *   da zavisi od toga kako je dekodiran.
     * - **mp3**: traženje je i kod CBR približno — pomaci spojeva su različiti
     *   (1359, 1071), a treći spoj se ne poklapa ni na jednom; VBR još gore.
     * Za njih bi pokušaj samo potrošio ~5 s pre rezerve.
     */
    private val VERIFIED_MIMES = setOf("audio/raw", "audio/flac", "audio/opus")

    /**
     * null = ne može paralelno (pozivalac radi sekvencijalno). `anyFormat`
     * zaobilazi `VERIFIED_MIMES` — samo za `--es decodetest`, da se nov format
     * proveri pre nego što se doda u spisak.
     */
    fun decode(context: Context, source: AudioSource, anyFormat: Boolean = false): DecodedAudio? {
        val probe = MediaExtractor()
        val format: MediaFormat
        try {
            source.bind(context, probe)
            val i = (0 until probe.trackCount).firstOrNull {
                probe.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            format = probe.getTrackFormat(i)
        } finally {
            probe.release()
        }
        val mime = format.getString(MediaFormat.KEY_MIME)
        if (!anyFormat && mime !in VERIFIED_MIMES) return null
        // Višekanalni zvuk ide kroz `Downmix`, koji postoji samo u sekvencijalnom putu.
        if (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) > 2) return null
        if (!format.containsKey(MediaFormat.KEY_DURATION)) return null
        val durationUs = format.getLong(MediaFormat.KEY_DURATION)
        if (durationUs < MIN_US) return null

        val bounds = LongArray(PARTS + 1) { durationUs * it / PARTS }
        val estimate = (durationUs / 1_000_000.0 * format.getInteger(MediaFormat.KEY_SAMPLE_RATE) /
            PARTS).toInt() + 96_000
        val parts = arrayOfNulls<Part>(PARTS)
        val error = AtomicReference<Throwable?>(null)
        val threads = (0 until PARTS).map { k ->
            Thread({
                try {
                    val last = k == PARTS - 1
                    parts[k] = decodePart(
                        context, source, Part(estimate),
                        fromUs = if (k == 0) -1 else bounds[k] - PREROLL_US,
                        untilUs = if (last) Long.MAX_VALUE else bounds[k + 1] + OVERLAP_US,
                    )
                } catch (e: Throwable) {
                    error.compareAndSet(null, e)
                }
            }, "MazutDecode$k").apply { start() }
        }
        threads.forEach { it.join() }
        error.get()?.let { throw it }
        val ps = parts.map { it!! }

        val rate = ps[0].rate
        if (rate <= 0 || ps.any { it.rate != rate || it.size == 0 || it.ptsUs.size < 3 }) {
            Log.w(TAG, "delovi se ne slažu (frekvencija ili prazan deo)")
            return null
        }
        fun idx(pts: Long) = (pts * rate / 1e6).roundToLong()

        // Pomak svakog dela: indeks u delu − indeks po oznaci, isti za sve
        // bafere osim prvog (dekoder sme da skrati prvi izlaz).
        val shift = LongArray(PARTS)
        for (k in 0 until PARTS) {
            val p = ps[k]
            val d = (1 until p.ptsUs.size).map { p.offsets[it] - idx(p.ptsUs[it]) }
            if (d.any { abs(it - d[0]) > 1 }) {
                Log.w(TAG, "deo $k: oznake nisu ravnomerne (${d.minOrNull()}..${d.maxOrNull()})")
                return null
            }
            shift[k] = d[0]
        }
        // Globalni indeks uzorka j dela k = j − shift[k] + c0 (c0 = shift[0]),
        // pa je pomak dela u odnosu na izlaz: start[k] = c0 − shift[k].
        val c0 = shift[0]
        val start = LongArray(PARTS) { c0 - shift[it] }
        // Granice odgovornosti: od deljenja vremena, u globalnim indeksima.
        val g = LongArray(PARTS + 1) { if (it == 0) 0L else idx(bounds[it]) + c0 }
        // Spojevi: poravnanje po samom zvuku, pa provera. Oznake su samo
        // polazna pretpostavka — izmereno na telefonu: CBR mp3 je posle skoka
        // pomeren za 1359 uzoraka, opus za −312 (njegov „pre-skip“), AAC i
        // lossless za 0. Pomak se traži od 0 naviše i prihvata se samo ako se
        // ceo preklop (0.4 s) poklopi; inače `null` → sekvencijalno (npr. VBR
        // mp3, gde je traženje dalje od tačnog nego što se ovde pretražuje).
        val checkLen = (OVERLAP_US * rate / 1_000_000 * 4 / 5).toInt()
        for (k in 1 until PARTS) {
            val a = ps[k - 1]
            val b = ps[k]
            val ia0 = (g[k] - start[k - 1]).toInt()
            if (ia0 < 0 || ia0 + checkLen > a.size) {
                Log.w(TAG, "spoj $k: prethodni deo ne pokriva preklop")
                return null
            }
            // Tišina se poklapa na svakom pomaku — tu se ne sme pogađati.
            var energy = 0.0
            for (j in 0 until checkLen) {
                val v = a.left.get(ia0 + j).toDouble() + a.right.get(ia0 + j)
                energy += v * v
            }
            if (energy / checkLen < SILENCE_POWER) {
                Log.w(TAG, "spoj $k: preklop je tih, poravnanje bi bilo pogađanje")
                return null
            }
            val ib0 = (g[k] - start[k]).toInt()
            val lag = findLag(a, b, ia0, ib0, checkLen)
            if (lag == null) {
                Log.w(TAG, "spoj $k se ne poklapa ni na jednom pomaku do ±$MAX_LAG")
                return null
            }
            start[k] -= lag
            if (lag != 0) Log.i(TAG, "spoj $k: pomak $lag uzoraka")
        }
        g[PARTS] = start[PARTS - 1] + ps[PARTS - 1].size

        val total = g[PARTS].toInt()
        if (total <= 0) return null
        val outL = ByteBuffer.allocateDirect(total * 4).order(ByteOrder.nativeOrder())
        val outR = ByteBuffer.allocateDirect(total * 4).order(ByteOrder.nativeOrder())
        val fl = outL.asFloatBuffer()
        val fr = outR.asFloatBuffer()
        for (k in 0 until PARTS) {
            val p = ps[k]
            val s = (g[k] - start[k]).toInt()
            val e = (g[k + 1] - start[k]).toInt()
            for ((src, dst) in listOf(p.left to fl, p.right to fr)) {
                src.limit(e); src.position(s)
                dst.position(g[k].toInt())
                dst.put(src)
            }
        }
        return DecodedAudio(outL, outR, total, rate)
    }

    /** `fromUs` < 0 = od početka bez traženja. Dekodira dok oznaka izlaza ne pređe `untilUs`. */
    private fun decodePart(
        context: Context, source: AudioSource, part: Part, fromUs: Long, untilUs: Long,
    ): Part {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            source.bind(context, ex)
            val track = (0 until ex.trackCount).first {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            if (fromUs >= 0) ex.seekTo(maxOf(0L, fromUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            part.rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var shorts = ShortArray(0)
            var floats = FloatArray(0)
            var l = FloatArray(0)
            var r = FloatArray(0)
            val deadline = System.nanoTime() + TIMEOUT_NS
            while (true) {
                check(System.nanoTime() < deadline) {
                    "decoding is taking too long — the decoder never signalled end of stream"
                }
                while (!inputDone) {
                    val ii = c.dequeueInputBuffer(0)
                    if (ii < 0) break
                    val n = ex.readSampleData(c.getInputBuffer(ii)!!, 0)
                    // Ulaz staje malo posle `untilUs`; izlaz posle granice se ionako ne traži.
                    // (Poslednji deo ima `untilUs = MAX_VALUE` — bez sabiranja, da ne pređe opseg.)
                    if (n < 0 || (untilUs != Long.MAX_VALUE && ex.sampleTime > untilUs + PREROLL_US)) {
                        c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        c.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
                val oi = c.dequeueOutputBuffer(info, 2000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // Merodavan je IZLAZNI format (HE-AAC npr. udvostruči frekvenciju).
                    val f = c.outputFormat
                    part.rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    encoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    continue
                }
                if (oi < 0) continue
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0) {
                    val buf = c.getOutputBuffer(oi)!!.order(ByteOrder.nativeOrder())
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val frames: Int
                    when (encoding) {
                        AudioFormat.ENCODING_PCM_16BIT -> {
                            val n = buf.remaining() / 2
                            if (shorts.size < n) shorts = ShortArray(n)
                            buf.asShortBuffer().get(shorts, 0, n)
                            frames = n / channels
                            if (l.size < frames) { l = FloatArray(frames); r = FloatArray(frames) }
                            for (f in 0 until frames) {
                                val b = f * channels
                                l[f] = shorts[b] / 32768.0f
                                r[f] = if (channels > 1) shorts[b + 1] / 32768.0f else l[f]
                            }
                        }
                        AudioFormat.ENCODING_PCM_FLOAT -> {
                            val n = buf.remaining() / 4
                            if (floats.size < n) floats = FloatArray(n)
                            buf.asFloatBuffer().get(floats, 0, n)
                            frames = n / channels
                            if (l.size < frames) { l = FloatArray(frames); r = FloatArray(frames) }
                            for (f in 0 until frames) {
                                val b = f * channels
                                l[f] = floats[b]
                                r[f] = if (channels > 1) floats[b + 1] else l[f]
                            }
                        }
                        // Isto kao `AudioDecoder.append`: tuđe kodiranje kao int16 bi bio šum.
                        else -> error("the decoder returned an unsupported PCM encoding: $encoding")
                    }
                    if (frames > 0) {
                        part.ptsUs.add(info.presentationTimeUs)
                        part.offsets.add(part.size)
                        part.ensure(frames)
                        part.left.position(part.size); part.left.put(l, 0, frames)
                        part.right.position(part.size); part.right.put(r, 0, frames)
                        part.size += frames
                    }
                }
                c.releaseOutputBuffer(oi, false)
                if (eos || info.presentationTimeUs > untilUs) break
            }
            part.left.clear(); part.right.clear()
            return part
        } finally {
            codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
            ex.release()
        }
    }
}
