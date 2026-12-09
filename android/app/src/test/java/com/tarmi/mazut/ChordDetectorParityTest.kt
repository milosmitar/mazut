package com.tarmi.mazut

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Da li `ChordDetector.kt` daje iste akorde kao iOS `ChordDetector.swift` —
 * pokreće ga `conversion/chords_parity.sh`, koji iOS rezultat za iste WAV-ove
 * napravi CLI prevodom aplikacijskog Swift fajla. Bez svojstava se preskače.
 *
 * WAV se čita kao iOS `TempoDetector.readMono` (AVAudioFile u komadima od
 * 2^18 okvira, paran broj po komadu, (L+R)/4 po paru) — porede se algoritmi,
 * ne dekoderi.
 */
class ChordDetectorParityTest {

    @Test fun sameChordsAsIos() {
        val dir = System.getProperty("chordsStems")
        val expectedPath = System.getProperty("chordsExpected")
        assumeTrue("nema -PchordsStems / -PchordsExpected", dir != null && expectedPath != null)
        val prefix = System.getProperty("chordsPrefix") ?: ""
        // Red modela: drums, bass, other, vocals, guitar, piano.
        val names = listOf("drums", "bass", "other", "vocals", "guitar", "piano")

        val t0 = System.nanoTime()
        val track = ChordDetector.analyze({ readMono(File(dir, "$prefix${names[it]}.wav")) }, { false })
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertNotNull(track)
        val ios = ChordTrack.fromJson(JSONObject(File(expectedPath!!).readText()))
        val kt = track!!

        // Udeo vremena u kome se slažu koren i rod.
        val end = maxOf(ios.chords.lastOrNull()?.end ?: 0.0, kt.chords.lastOrNull()?.end ?: 0.0)
        var same = 0
        val step = 0.01
        val n = (end / step).toInt()
        for (i in 0 until n) {
            val t = (i + 0.5) * step
            val a = ios.indexAt(t)?.let { ios.chords[it] }
            val b = kt.indexAt(t)?.let { kt.chords[it] }
            if (a == null && b == null || a != null && b != null && a.sameChord(b)) same++
        }
        val agree = same.toDouble() / maxOf(1, n)
        println("akordi: iOS ${ios.chords.size}, Kotlin ${kt.chords.size}; tonalitet iOS ${ios.keyName}, " +
            "Kotlin ${kt.keyName}; slaganje %.2f %%; analiza $ms ms".format(agree * 100))
        for (i in 0 until maxOf(ios.chords.size, kt.chords.size).coerceAtMost(12)) {
            val a = ios.chords.getOrNull(i)
            val b = kt.chords.getOrNull(i)
            println("  %-28s %s".format(
                a?.let { "%.3f %s".format(it.start, ios.nameOf(it)) } ?: "-",
                b?.let { "%.3f %s".format(it.start, kt.nameOf(it)) } ?: "-",
            ))
        }
        assertEquals(ios.key, kt.key)
        assertTrue("slaganje ${agree * 100} %", agree >= 0.99)
    }

    /** WAV (PCM 16 bit ili float 32) → mono na pola frekvencije, kao iOS readMono. */
    private fun readMono(file: File): Pair<FloatArray, Double>? {
        if (!file.exists()) return null
        val raf = RandomAccessFile(file, "r")
        val all = ByteArray(raf.length().toInt()).also { raf.readFully(it); raf.close() }
        val b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = 0
        var rate = 0
        var bits = 0
        var format = 0
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= all.size) {
            val id = String(all, pos, 4)
            val len = b.getInt(pos + 4)
            if (id == "fmt ") {
                format = b.getShort(pos + 8).toInt()
                channels = b.getShort(pos + 10).toInt()
                rate = b.getInt(pos + 12)
                bits = b.getShort(pos + 22).toInt()
            } else if (id == "data") {
                dataOff = pos + 8
                dataLen = minOf(len, all.size - dataOff)
                break
            }
            pos += 8 + len + (len and 1)
        }
        if (dataOff < 0 || channels == 0) return null
        val bytesPer = bits / 8
        val frames = dataLen / (bytesPer * channels)
        fun sample(frame: Int, ch: Int): Float {
            val o = dataOff + (frame * channels + ch) * bytesPer
            return if (format == 3 || bits == 32) b.getFloat(o) else b.getShort(o) / 32768f
        }
        val chunk = 1 shl 18
        val out = ArrayList<Float>(frames / 2 + 1)
        var f0 = 0
        while (f0 < frames) {
            val n = minOf(chunk, frames - f0) and 1.inv()
            if (n <= 0) break
            var i = 0
            while (i < n) {
                val m0 = if (channels >= 2) sample(f0 + i, 0) + sample(f0 + i, 1) else 2 * sample(f0 + i, 0)
                val m1 = if (channels >= 2) sample(f0 + i + 1, 0) + sample(f0 + i + 1, 1) else 2 * sample(f0 + i + 1, 0)
                out.add(m0 * 0.25f + m1 * 0.25f)
                i += 2
            }
            f0 += minOf(chunk, frames - f0)
        }
        return out.toFloatArray() to rate / 2.0
    }
}
