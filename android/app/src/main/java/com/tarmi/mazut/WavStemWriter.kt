package com.tarmi.mazut

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * `StemSink` koji piše int16 WAV, bez enkodera.
 *
 * Postoji iz dva razloga:
 *
 *  1. **Dijagnostika.** Ima istu konverziju float→int16 kao AAC put, ali nema
 *     `MediaCodec`. Ako se stem koji je kroz AAC bio pokvaren kroz ovo dobije
 *     ispravan, krivac je enkoder; ako ostane pokvaren, krivac je ranije.
 *  2. iOS ima isti rezervni put (`.wav` za starije keševe).
 *
 * Cena je prostor: 6 × 37 MB za pesmu od 3.5 min, prema 6 × 5 MB za AAC.
 */
class WavStemWriter(
    private val files: List<File>,
    private val sampleRate: Int = NativeSeparator.SAMPLE_RATE,
) : StemSink, Closeable {

    private val outs = files.map { f ->
        f.parentFile?.mkdirs()
        RandomAccessFile(f, "rw").apply {
            setLength(0)
            write(header(0))
        }
    }
    private val written = LongArray(files.size)
    private var scratch = ByteArray(0)

    var lastError: String? = null
        private set

    override fun write(stem: Int, left: ByteBuffer, right: ByteBuffer, count: Int): Boolean {
        if (stem !in outs.indices) return false
        return try {
            val need = count * 4
            if (scratch.size < need) scratch = ByteArray(need)
            val l = left.order(ByteOrder.nativeOrder()).asFloatBuffer()
            val r = right.order(ByteOrder.nativeOrder()).asFloatBuffer()
            val buf = ByteBuffer.wrap(scratch).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                buf.putShort(toPcm16(l.get(i)))
                buf.putShort(toPcm16(r.get(i)))
            }
            outs[stem].write(scratch, 0, need)
            written[stem] += count
            true
        } catch (e: Exception) {
            lastError = "WAV write ${NativeSeparator.STEM_NAMES[stem]}: ${e.message}"
            false
        }
    }

    /** Upisuje prave dužine u RIFF zaglavlje. Bez ovoga je fajl nečitljiv. */
    fun finish() {
        outs.forEachIndexed { i, out ->
            out.seek(0)
            out.write(header(written[i]))
        }
        close()
    }

    override fun close() {
        outs.forEach { runCatching { it.close() } }
    }

    private fun header(frames: Long): ByteArray {
        val dataBytes = (frames * 4).toInt()
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + dataBytes); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16)
            putShort(1); putShort(2)                       // PCM, 2 kanala
            putInt(sampleRate); putInt(sampleRate * 4)
            putShort(4); putShort(16)                      // blok 4 B, 16 bita
            put("data".toByteArray()); putInt(dataBytes)
        }.array()
    }

    private fun toPcm16(v: Float): Short = (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
}
