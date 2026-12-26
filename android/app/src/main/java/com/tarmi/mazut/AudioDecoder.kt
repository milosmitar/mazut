package com.tarmi.mazut

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Dekodirani komad: dva **direktna** bafera (levi, desni) sa float semplovima u
 * izvornoj frekvenciji fajla. Direktni su da native strana može da ih pročita
 * bez kopiranja (`GetDirectBufferAddress`).
 *
 * Presempliranje na 44100 Hz NE radi ovde nego native strana (`Resampler`), da
 * bi ostalo u kodu koji se verifikuje na host-u.
 */
class DecodedAudio(
    val left: ByteBuffer,
    val right: ByteBuffer,
    val frames: Int,
    val sampleRate: Int,
) {
    val seconds: Double get() = frames.toDouble() / sampleRate
}

/**
 * Odakle dolazi pesma. Dva slučaja: korisnik ju je izabrao (SAF `Uri`), ili je
 * gurnuta u privatni folder app-a radi testiranja iz `adb` — za to drugo nije
 * potrebna ni jedna dozvola, pa prolazi i na API 33+.
 */
sealed interface AudioSource {
    val label: String

    fun open(context: Context): InputStream

    fun bind(context: Context, extractor: MediaExtractor)

    /**
     * Isti izvor, ali za `MediaMetadataRetriever` — iz njega se čitaju izvođač
     * i slika albuma za listu pesama (`SongLibrary.saveMeta`). Odvojeno od
     * `bind`, jer `MediaExtractor` i `MediaMetadataRetriever` nemaju zajednički
     * tip.
     */
    fun bindMeta(context: Context, retriever: MediaMetadataRetriever)

    /**
     * Ime za prikaz (ime fajla). `label` je za log i notifikaciju i sme da
     * bude bilo šta; ovo ide u `meta.json` i postaje naslov u listi, pa mora
     * da bude ono što korisnik prepoznaje.
     */
    fun displayName(context: Context): String

    class FromUri(private val uri: Uri) : AudioSource {
        override val label: String get() = uri.lastPathSegment ?: uri.toString()
        override fun open(context: Context): InputStream =
            requireNotNull(context.contentResolver.openInputStream(uri)) {
                "can't open $uri"
            }
        override fun bind(context: Context, extractor: MediaExtractor) {
            extractor.setDataSource(context, uri, null)
        }
        override fun bindMeta(context: Context, retriever: MediaMetadataRetriever) {
            retriever.setDataSource(context, uri)
        }
        /**
         * SAF `Uri` nema ime fajla u putanji: `lastPathSegment` za pesmu iz
         * medijateke daje „msf:1000000918". Pravo ime stoji u
         * `OpenableColumns.DISPLAY_NAME` i dobija se samo upitom.
         */
        override fun displayName(context: Context): String {
            val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
            runCatching {
                context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (i >= 0 && c.moveToFirst()) {
                        val name = c.getString(i)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
            return label
        }
    }

    class FromFile(private val file: File) : AudioSource {
        override val label: String get() = file.name
        override fun open(context: Context): InputStream = file.inputStream()
        override fun bind(context: Context, extractor: MediaExtractor) {
            require(file.isFile) { "no such file: ${file.absolutePath}" }
            extractor.setDataSource(file.absolutePath)
        }
        override fun bindMeta(context: Context, retriever: MediaMetadataRetriever) {
            retriever.setDataSource(file.absolutePath)
        }
        override fun displayName(context: Context): String = file.name
    }
}

/**
 * Dekodira bilo šta što `MediaCodec` ume (mp3, m4a, flac, wav, ogg…) u float
 * stereo. Android u javnom API-ju nema ništa što radi i dekodiranje i
 * presempliranje — `MediaCodec` daje semplove u frekvenciji fajla i tu staje.
 */
object AudioDecoder {

    // 10 min: duza pesma se ionako ne razdvaja u razumnom roku. Rok postoji da
    // dekoder koji nikad ne javi EOS ne vrti petlju zauvek u foreground
    // servisu, uz drzan wake lock.
    private const val DECODE_TIMEOUT_NS = 600L * 1_000_000_000L
    private const val TIMEOUT_US = 10_000L

    /** Video je često ceo koncert, a dekodiran zvuk mora da stane u memoriju. Isto na iOS-u. */
    private const val MAX_VIDEO_US = 15L * 60 * 1_000_000

    /**
     * Prvo paralelno (`ParallelDecoder`: 4 dela, 4 kodeka, spojevi provereni —
     * samo wav/flac/opus, vidi `VERIFIED_MIMES`);
     * ako to ne ide — kratak fajl, nepouzdane vremenske oznake, spoj koji se
     * ne poklapa (VBR mp3 traži približno) — staro, sekvencijalno dekodiranje.
     */
    fun decode(context: Context, source: AudioSource): DecodedAudio {
        checkVideo(context, source)
        val t0 = System.nanoTime()
        val par = try {
            ParallelDecoder.decode(context, source)
        } catch (e: Throwable) {
            android.util.Log.w(ParallelDecoder.TAG, "paralelno nije uspelo (${source.label}): ${e.message}")
            null
        }
        if (par != null) {
            android.util.Log.i(ParallelDecoder.TAG, "profil: ${source.label} paralelno, " +
                "${(System.nanoTime() - t0) / 1_000_000} ms, ${"%.1f".format(par.seconds)} s zvuka")
            return par
        }
        val seq = decodeSequential(context, source)
        android.util.Log.i(ParallelDecoder.TAG, "profil: ${source.label} sekvencijalno, " +
            "${(System.nanoTime() - t0) / 1_000_000} ms, ${"%.1f".format(seq.seconds)} s zvuka")
        return seq
    }

    /** Video bez zvuka ili predug odbija se odmah, sa porukom koju korisnik razume. */
    private fun checkVideo(context: Context, source: AudioSource) {
        val ex = MediaExtractor()
        try {
            source.bind(context, ex)
            val formats = (0 until ex.trackCount).map { ex.getTrackFormat(it) }
            fun has(prefix: String) =
                formats.any { it.getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true }
            // Slika albuma u mp3/m4a se na nekim uređajima javi kao „video" trag
            // (mjpeg/png), pa je merilo pravi video kodek.
            val isVideo = formats.any {
                val mime = it.getString(MediaFormat.KEY_MIME).orEmpty()
                mime.startsWith("video/") && !mime.contains("jpeg") && !mime.contains("png")
            }
            if (!isVideo) return
            require(has("audio/")) { "This video has no sound." }
            val longest = formats.maxOf {
                if (it.containsKey(MediaFormat.KEY_DURATION)) it.getLong(MediaFormat.KEY_DURATION) else 0L
            }
            require(longest <= MAX_VIDEO_US) {
                "This video is longer than ${MAX_VIDEO_US / 60_000_000} minutes. Trim it to the song first."
            }
        } finally {
            ex.release()
        }
    }

    /** Jedan kodek od početka do kraja — merilo i rezerva za `ParallelDecoder`. */
    fun decodeSequential(context: Context, source: AudioSource): DecodedAudio {
        val extractor = MediaExtractor()
        try {
            source.bind(context, extractor)
            var track = -1
            var inFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    track = i
                    inFormat = f
                    break
                }
            }
            require(track >= 0 && inFormat != null) { "no audio track in the file" }
            extractor.selectTrack(track)

            var rate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var downmix = if (channels > 2) Downmix(channels) else null

            // Trajanje služi samo za procenu kapaciteta; baferi ionako rastu.
            val durationUs =
                if (inFormat.containsKey(MediaFormat.KEY_DURATION))
                    inFormat.getLong(MediaFormat.KEY_DURATION)
                else 0L
            val estimate =
                if (durationUs > 0) (durationUs / 1_000_000.0 * rate).toInt() + rate
                else rate * 60

            val left = GrowingChannel(estimate)
            val right = GrowingChannel(estimate)

            val mime = inFormat.getString(MediaFormat.KEY_MIME)!!
            val codec = MediaCodec.createDecoderByType(mime)
            var started = false
            try {
                codec.configure(inFormat, null, null, 0)
                codec.start()
                started = true

                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                // Rok: dekoder koji nikad ne javi EOS (krnj fajl, neki uredjajski
                // kodeci) bi inace vrteo ovu petlju zauvek — u foreground
                // servisu, uz drzan wake lock, sa UI-om zaglavljenim na
                // "dekodiranje". Bolje pasti glasno.
                val deadline = System.nanoTime() + DECODE_TIMEOUT_NS
                while (!outputDone) {
                    if (System.nanoTime() > deadline) {
                        error("decoding is taking too long " +
                            "(>${DECODE_TIMEOUT_NS / 1_000_000_000} s) — " +
                            "the decoder never signalled end of stream")
                    }
                    if (!inputDone) {
                        val idx = codec.dequeueInputBuffer(TIMEOUT_US)
                        if (idx >= 0) {
                            val buf = codec.getInputBuffer(idx)!!
                            val n = extractor.readSampleData(buf, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(
                                    idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(idx, 0, n, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val idx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                    if (idx >= 0) {
                        if (info.size > 0) {
                            val buf = codec.getOutputBuffer(idx)!!
                            buf.order(ByteOrder.LITTLE_ENDIAN)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            append(buf, encoding, channels, downmix, left, right)
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // Merodavan je IZLAZNI format, ne ulazni: dekoder sme da
                        // promeni i frekvenciju i broj kanala.
                        val out = codec.outputFormat
                        rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        encoding =
                            if (out.containsKey(MediaFormat.KEY_PCM_ENCODING))
                                out.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            else AudioFormat.ENCODING_PCM_16BIT
                        downmix = if (channels > 2) Downmix(
                            channels,
                            if (out.containsKey(MediaFormat.KEY_CHANNEL_MASK))
                                out.getInteger(MediaFormat.KEY_CHANNEL_MASK) else 0,
                        ) else null
                    }
                }
            } finally {
                // `stop()` na nepokrenutom kodeku baca `IllegalStateException`,
                // koji bi iz `finally` zamenio pravi izuzetak: pad na
                // `configure()` (format koji uređaj ne podržava) korisniku bi
                // se prijavio kao „Illegal state", bez ijednog traga o razlogu.
                if (started) runCatching { codec.stop() }
                runCatching { codec.release() }
            }

            val frames = minOf(left.size, right.size)
            require(frames > 0) { "decoding produced no samples" }
            // Zbir više kanala prelazi 1.0; stiša se cela pesma, i to samo koliko treba.
            if (downmix != null) {
                val peak = maxOf(left.peak(), right.peak())
                if (peak > 1f) { left.scale(1f / peak); right.scale(1f / peak) }
            }
            return DecodedAudio(left.finish(frames), right.finish(frames), frames, rate)
        } finally {
            extractor.release()
        }
    }

    private fun append(
        buf: ByteBuffer,
        encoding: Int,
        channels: Int,
        downmix: Downmix?,
        left: GrowingChannel,
        right: GrowingChannel,
    ) {
        when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val src = buf.asFloatBuffer()
                val frames = src.remaining() / channels
                left.ensure(frames)
                right.ensure(frames)
                for (f in 0 until frames) {
                    val base = f * channels
                    if (downmix != null) {
                        mix(downmix, left, right) { src.get(base + it) }
                        continue
                    }
                    val l = src.get(base)
                    val r = if (channels > 1) src.get(base + 1) else l
                    left.put(l)
                    right.put(r)
                }
            }
            AudioFormat.ENCODING_PCM_16BIT -> {
                // Podrazumevani izlaz svih dekodera.
                val src = buf.asShortBuffer()
                val frames = src.remaining() / channels
                left.ensure(frames)
                right.ensure(frames)
                for (f in 0 until frames) {
                    val base = f * channels
                    if (downmix != null) {
                        mix(downmix, left, right) { src.get(base + it) / 32768.0f }
                        continue
                    }
                    val l = src.get(base) / 32768.0f
                    val r = if (channels > 1) src.get(base + 1) / 32768.0f else l
                    left.put(l)
                    right.put(r)
                }
            }
            // Od API 31 dekoder sme da vrati i ENCODING_PCM_24BIT_PACKED ili
            // ENCODING_PCM_32BIT (FLAC, WAV na nekim uređajima). Citanje toga
            // kao int16 daje šum bez ijedne greške, pa se razdvajanje "uspešno"
            // završi sa šest pokvarenih stemova. Bolje pasti glasno.
            else -> error("the decoder returned an unsupported PCM encoding: $encoding")
        }
    }

    private inline fun mix(
        d: Downmix, left: GrowingChannel, right: GrowingChannel, sample: (Int) -> Float,
    ) {
        var l = 0f
        var r = 0f
        for (ch in d.left.indices) {
            val v = sample(ch)
            l += v * d.left[ch]
            r += v * d.right[ch]
        }
        left.put(l)
        right.put(r)
    }

    /** Direktan bafer koji raste. Mono se duplira, a višekanalni ide kroz `Downmix`. */
    private class GrowingChannel(capacityFrames: Int) {
        private var bytes = direct(capacityFrames)
        private var floats = bytes.asFloatBuffer()
        var size = 0
            private set

        fun ensure(extra: Int) {
            if (size + extra <= floats.capacity()) return
            var cap = floats.capacity().coerceAtLeast(1)
            while (cap < size + extra) cap = cap + cap / 2 + 1
            val grown = direct(cap)
            val view = grown.asFloatBuffer()
            for (i in 0 until size) view.put(i, floats.get(i))
            bytes = grown
            floats = view
        }

        fun put(v: Float) {
            floats.put(size, v)
            size++
        }

        fun peak(): Float {
            var p = 0f
            for (i in 0 until size) p = maxOf(p, kotlin.math.abs(floats.get(i)))
            return p
        }

        fun scale(gain: Float) {
            for (i in 0 until size) floats.put(i, floats.get(i) * gain)
        }

        /** Vraća bafer skraćen na `frames` semplova, spreman za native stranu. */
        fun finish(frames: Int): ByteBuffer {
            bytes.position(0)
            bytes.limit(frames * 4)
            return bytes.slice().order(ByteOrder.nativeOrder())
        }

        private fun direct(frames: Int): ByteBuffer =
            ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
    }
}
