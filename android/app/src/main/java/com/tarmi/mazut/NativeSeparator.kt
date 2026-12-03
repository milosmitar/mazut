package com.tarmi.mazut

import java.nio.ByteBuffer

/**
 * Prima gotove semplove iz native pipeline-a, sleva nadesno, bez preklapanja.
 *
 * `left` i `right` su direktni baferi koji pokazuju U native memoriju pipeline-a
 * i vaze SAMO za trajanje poziva. Ne čuvati referencu — sledeći segment piše
 * preko istog mesta.
 */
interface StemSink {
    fun write(stem: Int, left: ByteBuffer, right: ByteBuffer, count: Int): Boolean
}

interface ProgressListener {
    fun onProgress(fraction: Double)
}

/**
 * Jedini JNI prelaz u razdvajanju: ceo pipeline (STFT → ORT → ISTFT + time →
 * overlap-add) je u C++, pa se granica prelazi jednom po pesmi.
 *
 * Nije thread-safe; jedan primerak = jedna sesija razdvajanja.
 */
class NativeSeparator : AutoCloseable {

    private var handle: Long = 0L

    val isOpen: Boolean get() = handle != 0L

    /** Vraća null kad je model učitan, inače poruku greške. */
    fun open(modelPath: String, threads: Int = 0, spin: Boolean = false): String? {
        check(handle == 0L) { "open() already called" }
        handle = nativeOpen(modelPath, threads, spin)
        if (handle == 0L) {
            // nativeOpen briše svoj primerak pri grešci, pa poruka ide kroz log;
            // ovde se vraća nešto što se može prikazati korisniku.
            return "the model cannot be loaded: $modelPath"
        }
        return null
    }

    /**
     * Razdvaja ceo komad. Blokira — pozivati sa pozadinske niti.
     * Presempliranje na 44100 Hz radi native strana.
     *
     * @return null kad je sve prošlo, inače poruka greške.
     */
    fun separate(
        left: ByteBuffer,
        right: ByteBuffer,
        frames: Int,
        inputRate: Int,
        sink: StemSink,
        progress: ProgressListener? = null,
    ): String? {
        check(handle != 0L) { "open() was not called" }
        require(left.isDirect && right.isDirect) { "audio buffers must be direct" }
        return nativeSeparate(handle, left, right, frames, inputRate, sink, progress)
    }

    override fun close() {
        if (handle != 0L) {
            nativeClose(handle)
            handle = 0L
        }
    }

    private external fun nativeOpen(modelPath: String, threads: Int, spin: Boolean): Long
    private external fun nativeClose(handle: Long)
    private external fun nativeLastError(handle: Long): String
    private external fun nativeSampleRate(): Int
    private external fun nativeSeparate(
        handle: Long,
        left: ByteBuffer,
        right: ByteBuffer,
        frames: Int,
        inputRate: Int,
        sink: StemSink,
        progress: ProgressListener?,
    ): String?

    companion object {
        init {
            System.loadLibrary("mazutjni")
        }

        /** Redosled stem-ova iz modela — mora ostati u ovom redu. */
        val STEM_NAMES = listOf("drums", "bass", "other", "vocals", "guitar", "piano")

        const val SAMPLE_RATE = 44100
    }
}
