package com.tarmi.mazut

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pregledna talasna forma pesme za liniju vremena u plejeru — iOS
 * `Waveform.swift`, isti format: **jedan bajt po korpi**, RMS mix-a u korpama
 * od 1024 sempla na 44.1 kHz (~23 ms), normalizovan na najglasniju korpu.
 * Korpe se linearno preslikavaju na trajanje pesme, pa zaglavlje ne treba.
 *
 * RMS a ne vrh: masterovana pesma skoro svuda dotiče punu skalu, pa bi talas
 * po vrhu bio puna crna površina.
 *
 * Dva puta do istih brojeva:
 *  - `fromMix` — pri razdvajanju, iz već dekodiranog izvora (jedan prolaz,
 *    nekoliko desetina ms); to je od sada uobičajen put.
 *  - `fromStems` — za pesme razdvojene pre ove verzije: šest stemova se
 *    dekodira **jedan po jedan** i sabira im se energija po korpi, pa u memoriji
 *    nikad ne stoji ceo mix (telefon ima 4 GB, a razdvajanje ih troši 2.4).
 *    Energija po korpi je suma kvadrata svih stemova, što nije isto što i RMS
 *    njihovog zbira (nema unakrsnih članova), ali razlika se na slici ne vidi.
 */
object Waveform {

    private const val TAG = "MazutWaveform"
    private const val FILE_NAME = "waveform-v1.bin"
    private const val SAMPLES_PER_BUCKET = 1024

    fun file(dir: File): File = File(dir, FILE_NAME)

    fun load(dir: File): ByteArray? {
        val f = file(dir)
        if (!f.isFile || f.length() == 0L) return null
        return runCatching { f.readBytes() }.getOrNull()
    }

    /** Upisuje nivoe pored stemova; obrisanu pesmu ne vaskrsava. */
    fun save(dir: File, levels: ByteArray) {
        if (!dir.isDirectory) return
        runCatching { file(dir).writeBytes(levels) }
            .onFailure { Log.w(TAG, "talasna forma se ne upisuje: ${it.message}") }
    }

    /** Nivoi iz dekodiranog izvora (levi + desni kanal, float u izvornoj frekvenciji). */
    fun fromMix(left: ByteBuffer, right: ByteBuffer, frames: Int, sampleRate: Int): ByteArray {
        val per = bucketSize(sampleRate)
        val l = floats(left)
        val r = floats(right)
        val buckets = (frames + per - 1) / per
        val rms = DoubleArray(buckets)
        var i = 0
        for (b in 0 until buckets) {
            val end = minOf(frames, i + per)
            var sum = 0.0
            var n = 0
            while (i < end) {
                val s = (l.get(i) + r.get(i)).toDouble()
                sum += s * s
                n++
                i++
            }
            rms[b] = if (n > 0) sqrt(sum / n) else 0.0
        }
        return normalize(rms)
    }

    /**
     * Nivoi iz šest stemova (dekodira ih jedan po jedan). Vraća null ako nijedan
     * fajl ne može da se pročita; `cancelled` prekida posao kad korisnik ode sa
     * ekrana.
     */
    fun fromStems(
        context: Context,
        stems: List<File>,
        cancelled: () -> Boolean = { false },
    ): ByteArray? {
        var energy: DoubleArray? = null
        var counts: IntArray? = null
        for (file in stems) {
            if (cancelled()) return null
            val audio = try {
                AudioDecoder.decode(context, AudioSource.FromFile(file))
            } catch (e: Throwable) {
                Log.w(TAG, "stem se ne dekodira (${file.name}): ${e.message}")
                continue
            }
            val per = bucketSize(audio.sampleRate)
            val buckets = (audio.frames + per - 1) / per
            if (energy == null || buckets > energy.size) {
                energy = (energy ?: DoubleArray(0)).copyOf(buckets)
                counts = (counts ?: IntArray(0)).copyOf(buckets)
            }
            val e = energy!!
            val c = counts!!
            val l = floats(audio.left)
            val r = floats(audio.right)
            var i = 0
            for (b in 0 until buckets) {
                val end = minOf(audio.frames, i + per)
                var sum = 0.0
                var n = 0
                while (i < end) {
                    val s = (l.get(i) + r.get(i)).toDouble()
                    sum += s * s
                    n++
                    i++
                }
                e[b] += sum
                if (n > c[b]) c[b] = n
            }
        }
        val e = energy ?: return null
        val c = counts ?: return null
        val rms = DoubleArray(e.size) { if (c[it] > 0) sqrt(e[it] / c[it]) else 0.0 }
        return normalize(rms)
    }

    private fun bucketSize(sampleRate: Int): Int =
        (SAMPLES_PER_BUCKET.toDouble() * sampleRate / NativeSeparator.SAMPLE_RATE)
            .roundToInt().coerceAtLeast(1)

    private fun floats(buf: ByteBuffer) =
        buf.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()

    /** Normalizacija na najglasniju korpu → 0…255, kao na iOS-u. */
    private fun normalize(rms: DoubleArray): ByteArray {
        val peak = rms.maxOrNull() ?: 0.0
        if (peak <= 0.0) return ByteArray(rms.size)
        return ByteArray(rms.size) { ((rms[it] / peak) * 255).roundToInt().coerceIn(0, 255).toByte() }
    }
}
