package com.tarmi.mazut

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * `StemSink` koji upisuje šest AAC `.m4a` fajlova **u toku** razdvajanja, isto
 * kao iOS (`DemucsSeparator` + `AVAudioFile`).
 *
 * ## Zašto nit po stemu
 *
 * Prva verzija je hranila kodeke sinhrono, iz pipeline niti, stem po stem.
 * Profil je pokazao da to uzima **179 s od 454 s** (39 %), i da vreme NE ide ni
 * na aritmetiku (konverzija float→int16 je bila 4 %) ni na čekanje da enkoder
 * oslobodi bafer (0 promašaja na `dequeueInputBuffer`), nego na
 * `queueInputBuffer` i `dequeueOutputBuffer`: 56700 bafera po ~1.2 ms, tj.
 * ~113 hiljada **binder IPC** round-tripova prema `media.swcodec` procesu.
 * Jedan AAC frame je 1024 sempla, pa je broj bafera posledica formata.
 *
 * Dva zaključka, oba iskorišćena ovde:
 *
 *  - šest kodeka je postojalo, a radio je jedan u svakom trenutku → **nit po
 *    stemu**, pa se enkodiranje šest stemova preklapa;
 *  - ta nit uglavnom **čeka** na IPC, ne računa → preklapanje sa inferencijom
 *    je skoro besplatno, i ne protivreči tome što je DSP namerno sekvencijalan
 *    (DSP se takmiči za ista velika jezgra, ovo ne).
 *
 * `KEY_MAX_INPUT_SIZE` dodatno smanjuje broj ulaznih IPC poziva: jedan bafer
 * nosi više AAC frame-ova.
 *
 * ## Obavezno
 *
 * **`finish()` se MORA pozvati.** `MediaMuxer` bez `stop()` ne upiše `moov`
 * atom i fajl ostaje neodsvirljiv — zato `StemCache.prepare()` briše nepotpun
 * keš.
 */
class AacStemWriter(
    files: List<File>,
    sampleRate: Int = NativeSeparator.SAMPLE_RATE,
    bitRate: Int = 192_000,
) : StemSink, Closeable {

    /** Prva greška bilo koje radne niti; prekida razdvajanje. */
    private val failure = AtomicReference<String?>(null)

    // Ako N-ti enkoder pukne (iscrpljeni kodeci, muxer ne moze da otvori fajl),
    // prethodnih N-1 vec ima pokrenut MediaCodec, MediaMuxer i NE-demon nit koja
    // ceka na `pending.take()`. Izuzetak bi izleteo pre nego sto objekat nastane,
    // pa `close()` nema ko da pozove — enkoderi ostaju, a proces ne moze da se
    // ugasi zbog tih niti.
    private val writers: List<One> = run {
        val built = ArrayList<One>(files.size)
        try {
            files.forEachIndexed { i, f -> built.add(One(i, f, sampleRate, bitRate, failure)) }
        } catch (e: Throwable) {
            built.forEach { runCatching { it.abort() } }
            throw e
        }
        built
    }
    private var finished = false

    val lastError: String? get() = failure.get()

    override fun write(stem: Int, left: ByteBuffer, right: ByteBuffer, count: Int): Boolean {
        if (failure.get() != null) return false
        if (stem !in writers.indices) return false
        return try {
            // Baferi pokazuju u native memoriju pipeline-a i vaze SAMO sada, pa
            // se sadržaj mora prekopirati pre predaje radnoj niti. Kopija je
            // ujedno i konverzija u int16, pa je dvostruko manja od float-a.
            writers[stem].submit(
                left.order(ByteOrder.nativeOrder()).asFloatBuffer(),
                right.order(ByteOrder.nativeOrder()).asFloatBuffer(),
                count,
            )
            failure.get() == null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            failure.compareAndSet(null, "writing was interrupted")
            false
        } catch (e: Exception) {
            failure.compareAndSet(null, "writing ${NativeSeparator.STEM_NAMES[stem]}: ${e.message}")
            false
        }
    }

    /** Zatvara zapise i upisuje `moov` atom. Bez ovoga fajlovi su neupotrebljivi. */
    fun finish() {
        if (finished) return
        finished = true
        // Svi dobiju signal pre nego što se čeka na bilo kog — inače bi se
        // šest niti zatvaralo jedna za drugom i izgubila bi se paralelnost.
        writers.forEach { it.signalEnd() }
        writers.forEach { it.await() }
        logProfile()
    }

    override fun close() {
        writers.forEach { it.abort() }
    }

    private fun logProfile() {
        val convert = writers.sumOf { it.convertNs } / 1e9
        val blocked = writers.sumOf { it.blockedNs } / 1e9
        val wait = writers.sumOf { it.waitNs } / 1e9
        val queue = writers.sumOf { it.queueNs } / 1e9
        val drain = writers.sumOf { it.drainNs } / 1e9
        val mux = writers.sumOf { it.muxNs } / 1e9
        val buffers = writers.sumOf { it.buffers }
        val misses = writers.sumOf { it.misses }
        Log.i(TAG, "profil upisa: %d bafera, %d promasaja".format(buffers, misses))
        Log.i(TAG, "  na pipeline niti: konverzija %.1f s + cekanje na red %.1f s".format(convert, blocked))
        Log.i(
            TAG,
            "  na radnim nitima (preklapa se): bafer %.1f s, queue %.1f s, drain %.1f s (muxer %.1f s)"
                .format(wait, queue, drain, mux),
        )
    }

    /** Jedan stem: kodek, muxer, red i radna nit. */
    private class One(
        index: Int,
        private val file: File,
        private val sampleRate: Int,
        bitRate: Int,
        private val failure: AtomicReference<String?>,
    ) {
        private class Chunk(var pcm: ShortArray, var frames: Int)

        private val codec: MediaCodec =
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val muxer: MediaMuxer
        private val info = MediaCodec.BufferInfo()
        private var track = -1
        private var started = false
        private var framesWritten = 0L

        @Volatile private var released = false

        // Dubina 2 je dovoljna da radna nit uvek ima posla, a drži memoriju
        // nisko: 2 × jednog stride-a × 4 B = 2.5 MB po stemu.
        private val pending = ArrayBlockingQueue<Chunk>(2)
        private val free = ArrayBlockingQueue<Chunk>(3)
        private val end = Chunk(ShortArray(0), -1)

        var convertNs = 0L; private set
        var blockedNs = 0L; private set
        var waitNs = 0L; private set
        var queueNs = 0L; private set
        var drainNs = 0L; private set
        var muxNs = 0L; private set
        var buffers = 0L; private set
        var misses = 0L; private set

        private val thread = Thread({ loop() }, "mazut-aac-$index")

        init {
            // `codec` je vec napravljen u inicijalizatoru polja, pa ga svaki
            // izlazak izuzetkom odavde ostavlja neotpustenog — isto vazi i za
            // `muxer` kad pukne `thread.start()`.
            var mux: MediaMuxer? = null
            try {
                val format =
                    MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2)
                        .apply {
                            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                            setInteger(
                                MediaFormat.KEY_AAC_PROFILE,
                                MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                            )
                            // Veći ulazni bafer = manje IPC poziva po istoj količini
                            // audija. Podrazumevani nosi jedan AAC frame (4096 B).
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
                        }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                file.parentFile?.mkdirs()
                mux = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = mux
                thread.start()
            } catch (e: Throwable) {
                runCatching { codec.release() }
                mux?.let { m -> runCatching { m.release() } }
                throw e
            }
        }

        /** Zove se sa pipeline niti. Blokira ako je red pun — to je backpressure. */
        fun submit(left: FloatBuffer, right: FloatBuffer, count: Int) {
            val t0 = System.nanoTime()
            val chunk = (free.poll() ?: Chunk(ShortArray(count * 2), 0)).also {
                if (it.pcm.size < count * 2) it.pcm = ShortArray(count * 2)
                it.frames = count
            }
            val tConvert = System.nanoTime()
            val pcm = chunk.pcm
            for (i in 0 until count) {
                pcm[i * 2] = toPcm16(left.get(i))
                pcm[i * 2 + 1] = toPcm16(right.get(i))
            }
            val tPut = System.nanoTime()
            convertNs += tPut - tConvert
            pending.put(chunk)
            // Dva dela koja pipeline nit stvarno plaća: uzimanje bafera iz
            // basena i čekanje da radna nit oslobodi mesto u redu.
            blockedNs += (tConvert - t0) + (System.nanoTime() - tPut)
        }

        fun signalEnd() {
            // offer sa rokom, ne put(): ako je radna nit pukla a red ostao pun,
            // put() bi visio zauvek i finish() se nikad ne bi vratio.
            if (!pending.offer(end, 5, TimeUnit.SECONDS)) {
                // Prekid preskace flushEnd(), pa muxer.stop() nikad ne ide i
                // fajl ostaje bez moov atoma. To se MORA prijaviti, inace
                // razdvajanje "uspe" sa neodsvirljivim fajlom.
                failure.compareAndSet(null, "${file.name}: the worker thread is not accepting data")
                thread.interrupt()
            }
        }

        fun await() {
            // Rok i ovde: bolje prijaviti nepotpun keš nego zaglaviti app.
            thread.join(JOIN_TIMEOUT_MS)
            if (thread.isAlive) {
                failure.compareAndSet(null, "${file.name}: writing did not finish in time")
                thread.interrupt()
            }
        }

        /**
         * Prekida radnu nit — za putanju greške, gde finish() nije pozvan.
         *
         * Čeka je PRE otpuštanja kodeka. `interrupt()` ne može da probudi nit
         * koja stoji u `dequeueInputBuffer`/`writeSampleData`, pa bi otpuštanje
         * bez čekanja ostavilo do šest niti koje još pišu u iste fajlove — a
         * sledeći pokušaj iste pesme otvara te iste putanje.
         */
        fun abort() {
            thread.interrupt()
            thread.join(ABORT_TIMEOUT_MS)
            release()
        }

        private fun loop() {
            try {
                while (true) {
                    val chunk = pending.take()
                    if (chunk.frames < 0) break
                    feed(chunk.pcm, chunk.frames)
                    free.offer(chunk)
                }
                flushEnd()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                failure.compareAndSet(null, "${file.name}: writing stopped before the end")
            } catch (e: Exception) {
                failure.compareAndSet(null, "${file.name}: ${e.message}")
            } finally {
                release()
            }
        }

        private fun feed(pcm: ShortArray, frames: Int) {
            var done = 0
            while (done < frames) {
                var t = System.nanoTime()
                val idx = codec.dequeueInputBuffer(TIMEOUT_US)
                waitNs += System.nanoTime() - t
                if (idx < 0) {
                    misses++
                    drain(false)
                    continue
                }
                val buf = codec.getInputBuffer(idx)!!
                buf.clear()
                // 4 bajta po frame-u: 2 kanala × 16 bita.
                val room = buf.remaining() / 4
                val n = minOf(room, frames - done)
                buf.order(ByteOrder.nativeOrder()).asShortBuffer()
                    .put(pcm, done * 2, n * 2)
                t = System.nanoTime()
                codec.queueInputBuffer(idx, 0, n * 4, ptsUs(framesWritten), 0)
                queueNs += System.nanoTime() - t
                buffers++
                framesWritten += n
                done += n
                drain(false)
            }
        }

        private fun flushEnd() {
            var idx = codec.dequeueInputBuffer(TIMEOUT_US)
            var tries = 0
            while (idx < 0 && tries++ < 200) {
                drain(false)
                idx = codec.dequeueInputBuffer(TIMEOUT_US)
            }
            if (idx >= 0) {
                codec.queueInputBuffer(
                    idx, 0, 0, ptsUs(framesWritten), MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            drain(true)
            if (started) muxer.stop()
        }

        fun release() {
            if (released) return
            released = true
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { muxer.release() }
        }

        private fun drain(endOfStream: Boolean) {
            val t = System.nanoTime()
            try {
                drainInner(endOfStream)
            } finally {
                drainNs += System.nanoTime() - t
            }
        }

        private fun drainInner(endOfStream: Boolean) {
            var guard = 0
            while (guard++ < 10_000) {
                val idx = codec.dequeueOutputBuffer(info, if (endOfStream) TIMEOUT_US else 0L)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) return
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        // Zapis se dodaje OVDE, iz izlaznog formata: tu su csd
                        // podaci koji muxer-u trebaju, a ne smeju kao sempl.
                        if (!started) {
                            track = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            started = true
                        }
                    }
                    idx >= 0 -> {
                        val out = codec.getOutputBuffer(idx)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && started && out != null) {
                            out.position(info.offset)
                            out.limit(info.offset + info.size)
                            val tMux = System.nanoTime()
                            muxer.writeSampleData(track, out, info)
                            muxNs += System.nanoTime() - tMux
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        private fun ptsUs(frames: Long): Long = frames * 1_000_000L / sampleRate

        private fun toPcm16(v: Float): Short = (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
    }

    private companion object {
        const val TAG = "MazutSeparator"
        const val TIMEOUT_US = 10_000L

        // 16 AAC frame-ova po ulaznom baferu (1024 sempla × 2 kanala × 2 B × 16).
        const val MAX_INPUT_SIZE = 64 * 1024
        const val JOIN_TIMEOUT_MS = 60_000L
        const val ABORT_TIMEOUT_MS = 5_000L
    }
}
