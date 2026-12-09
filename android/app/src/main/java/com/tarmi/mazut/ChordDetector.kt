package com.tarmi.mazut

import java.io.File
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Akordi razdvojene pesme, udarac po udarac, na uređaju — red-po-red prevod
 * iOS `ChordDetector.swift`; opis postupka, parametri i merenja stoje tamo i u
 * `conversion/README.md`. Ista `VERSION` kao iOS: algoritam je isti, pa
 * keširan rezultat (`chords-v1.json`) važi na obe platforme.
 *
 * vDSP zamene: Hann `vDSP_HANN_NORM` = 0.8165·(1 − cos 2πn/N), `vDSP_fft_zrip`
 * = 2× DFT (ovde kao u `TempoDetector.kt`). Oba samo skaliraju spektar, a sve
 * posle je relativno (hroma prema maksimumu pesme, štimovanje težinski), pa
 * ništa ne menjaju — zadržani su da brojevi prate iOS.
 *
 * Swift `rounded()` zaokružuje polovine od nule; `roundAway` radi isto
 * (Kotlin `round` ide na paran, `Math.round` naviše).
 *
 * Provera da daje iste akorde kao iOS: `conversion/chords_parity.sh`.
 * Ona dokazuje isti **algoritam** (oba čitaju iste WAV-ove). Na .m4a stemovima
 * ulaz nije bit-identičan: iOS i Android imaju različite AAC dekodere, a
 * `readMono` ovde dekodira u 4 dela paralelno (AAC limiter posle seek-a, vidi
 * CLAUDE.md „ParallelDecoder“). Razlike su na nivou šuma dekodera, ispod onoga
 * što pomera hromu po udarcu — keš (`chords-v1.json`) je zato deljen, ali
 * „identično“ važi za algoritam, ne za svaki bit izlaza na svakoj platformi.
 */
object ChordDetector {

    /** Podići kad se algoritam promeni — isto kao iOS `ChordDetector.version`. */
    const val VERSION = 2

    private const val STFT_N = 8192
    private const val STFT_HOP = 1024
    private val HARM_MIDI = 40..84          // E2…C6
    private val BASS_MIDI = 28..55          // E1…G3
    private const val HARMONICS = 4
    private const val HARMONIC_DECAY = 0.6f
    private const val BASS_WEIGHT = 0.6f
    private const val BASS_INVERSION = 0.4f
    private const val KEY_BONUS = 0.05f
    private const val SWITCH_PENALTY = 0.25f
    private const val NO_CHORD_SCORE = 0.15f
    private const val SILENCE_DB = -35f
    private const val VOCALS_WEIGHT = 0.3f
    private const val TUNING_MAX_HZ = 2000.0
    private const val NO_CHORD = 24

    // Red modela u listi stemova (kao `TempoDetector`): drums, bass, other, vocals, guitar, piano.
    private const val DRUMS = 0
    private const val BASS = 1
    private const val OTHER = 2
    private const val VOCALS = 3
    private const val GUITAR = 4
    private const val PIANO = 5

    /**
     * Akordi pesme iz stemova (red modela). null = nije moglo (stem nečitljiv,
     * prekinuto) — to se ne kešira, sledeće otvaranje pokušava ponovo.
     */
    fun detect(stems: List<File>, cancelled: () -> Boolean): ChordTrack? {
        if (stems.size < 6) return null
        return analyze({ TempoDetector.readMono(stems[it]) }, cancelled)
    }

    /**
     * Sama analiza, bez Androida: `read(i)` daje mono stem `i` (red modela) na
     * pola frekvencije fajla, kao `TempoDetector.readMono`. Odvojeno da bi se
     * na računaru poredilo sa iOS-om (`ChordDetectorParityTest`).
     *
     * Memorija kao na iOS-u: stem po stem, a svaki signal se pusti čim se svede
     * na vrednosti po udarcu.
     */
    fun analyze(read: (Int) -> Pair<FloatArray, Double>?, cancelled: () -> Boolean): ChordTrack? {
        val hop = 128
        val none = ChordTrack(VERSION, 0, emptyList())

        // 1. Ritam iz bubnjeva; tihi bubnjevi → zbir ostalih (kao TempoDetector).
        var env: FloatArray? = null
        val rate: Double
        run {
            val (drums, sr) = read(DRUMS) ?: return null
            if (sr <= 0) return null
            rate = sr
            if (rms(drums) > 0.003f) env = TempoDetector.onsetEnvelope(drums, hop)
        }
        if (cancelled()) return null

        // 2. Harmonija = guitar + piano + other + vocals × VOCALS_WEIGHT.
        var harmonic = FloatArray(0)
        for (k in intArrayOf(GUITAR, PIANO, OTHER)) {
            val (x, _) = read(k) ?: return null
            harmonic = add(harmonic, x)
        }
        run {
            val (v, _) = read(VOCALS) ?: return null
            val n = minOf(harmonic.size, v.size)
            if (harmonic.size > n) harmonic = harmonic.copyOf(n)
            for (i in 0 until n) harmonic[i] = v[i] * VOCALS_WEIGHT + harmonic[i]
        }
        var bass: FloatArray? = null
        if (env == null) {
            val (b, _) = read(BASS) ?: return null
            env = TempoDetector.onsetEnvelope(add(harmonic.copyOf(), b), hop)
            bass = b
        }
        val envelope = env ?: return null
        if (harmonic.isEmpty() || cancelled()) return null
        val length = harmonic.size / rate
        val sampleCount = harmonic.size

        // 3. Udarci.
        val frameRate = rate / hop
        val bpm = TempoDetector.tempo(envelope, frameRate)
        val beatTimes: List<Double> = if (bpm != null) {
            // +256: okvir envelope f počinje na f·hop, a prozor od 512 je centriran 256 kasnije.
            trackBeats(envelope, frameRate * 60 / bpm).map { (it * hop + 256).toDouble() / rate }
        } else {
            generateSequence(0.0) { it + 0.5 }.takeWhile { it < length }.toList()
        }
        if (cancelled()) return null
        val bounds = ArrayList<Double>().apply { add(0.0) }
        for (t in beatTimes) {
            if (t > 0.05 && t < length - 0.05 && t - bounds[bounds.size - 1] > 0.05) bounds.add(t)
        }
        bounds.add(length)
        val beats = bounds.size - 1
        if (beats <= 0) return none

        // Glasnoća po udarcu, bez prvih 20 % (rep prethodnog akorda).
        val spanA = IntArray(beats)
        val spanB = IntArray(beats)
        for (i in 0 until beats) {
            val a = minOf(sampleCount - 1, ((bounds[i] + 0.2 * (bounds[i + 1] - bounds[i])) * rate).toInt())
            spanA[i] = a
            spanB[i] = maxOf(a + 1, minOf(sampleCount, (bounds[i + 1] * rate).toInt()))
        }
        fun loudness(x: FloatArray) = FloatArray(beats) { i ->
            if (spanB[i] > x.size) 0f else rms(x, spanA[i], spanB[i])
        }

        // Po udarcu: srednja vrednost okvira hrome čiji centar (f·hop) pada u [b_i, b_i+1).
        fun perBeat(c: FloatArray, frames: Int): Array<FloatArray> = Array(beats) { i ->
            var a = ceil(bounds[i] * rate / STFT_HOP).toInt()
            var b = ceil(bounds[i + 1] * rate / STFT_HOP).toInt()
            a = maxOf(0, minOf(a, frames - 1))
            b = minOf(frames, maxOf(b, a + 1))
            val v = FloatArray(12)
            for (f in a until b) for (k in 0 until 12) v[k] += c[f * 12 + k]
            val scale = 1f / (b - a)
            FloatArray(12) { v[it] * scale }
        }

        val binHz = rate / STFT_N
        fun binsUpToMidi(m: Int) = (440 * 2.0.pow((m + 1 - 69) / 12.0) / binHz).toInt() + 3

        // 4. Harmonija → hroma po udarcu; signal se zatim pušta.
        val harmBins = minOf(STFT_N / 2, maxOf((TUNING_MAX_HZ / binHz).toInt() + 3, binsUpToMidi(HARM_MIDI.last)))
        val harmLoud = loudness(harmonic)
        val (hm, hFrames) = stftMag(harmonic, STFT_N, STFT_HOP, harmBins, cancelled) ?: return null
        harmonic = FloatArray(0)
        if (hFrames <= 0) return none
        if (cancelled()) return null
        val tuning = estimateTuning(hm, hFrames, harmBins, STFT_N, rate)
        val hBeats = perBeat(
            chroma(semitoneSpectrum(hm, hFrames, harmBins, STFT_N, rate, HARM_MIDI, tuning), hFrames, HARM_MIDI),
            hFrames,
        )
        if (cancelled()) return null

        // 5. Bas → hroma po udarcu.
        val bassSignal = bass ?: (read(BASS) ?: return null).first
        bass = null
        val bassLoud = loudness(bassSignal)
        val bassBins = minOf(STFT_N / 2, binsUpToMidi(BASS_MIDI.last))
        val (bm, bFrames) = stftMag(bassSignal, STFT_N, STFT_HOP, bassBins, cancelled) ?: return null
        if (bFrames <= 0) return none
        if (cancelled()) return null
        val bBeats = perBeat(
            chroma(semitoneSpectrum(bm, bFrames, bassBins, STFT_N, rate, BASS_MIDI, tuning), bFrames, BASS_MIDI),
            bFrames,
        )
        if (cancelled()) return null

        val loud = FloatArray(beats) { maxOf(harmLoud[it], bassLoud[it]) }
        return decide(hBeats, bBeats, loud, bounds)
    }

    /** `acc` skraćen na kraći od dva pa + `x` (Swift `add`). Prazan `acc` → kopija `x`. */
    private fun add(acc: FloatArray, x: FloatArray): FloatArray {
        if (acc.isEmpty()) return x.copyOf()
        val n = minOf(acc.size, x.size)
        val out = if (acc.size > n) acc.copyOf(n) else acc
        for (i in 0 until n) out[i] += x[i]
        return out
    }

    private fun rms(x: FloatArray, from: Int = 0, to: Int = x.size): Float {
        if (to <= from) return 0f
        var s = 0.0
        for (i in from until to) s += x[i].toDouble() * x[i]
        return sqrt(s / (to - from)).toFloat()
    }

    private fun roundAway(x: Double) = if (x >= 0) floor(x + 0.5) else -floor(-x + 0.5)

    // ---- odluka ----

    /** Hroma i glasnoća po udarcu → akordi (tonalitet, ocene, Viterbi). */
    private fun decide(
        hBeats: Array<FloatArray>, bBeats: Array<FloatArray>, rms: FloatArray, bounds: List<Double>,
    ): ChordTrack {
        val beats = bounds.size - 1
        val loudest = rms.maxOrNull() ?: 0f
        if (loudest <= 0) return ChordTrack(VERSION, 0, emptyList())

        // Tonalitet iz hrome cele pesme.
        val total = FloatArray(12)
        for (i in 0 until beats) for (k in 0 until 12) total[k] += hBeats[i][k] + bBeats[i][k]
        val key = estimateKey(total)
        val inKey = diatonic(key)

        // Ocene.
        val templates = Array(24) { template(it) }
        val score = Array(beats) { FloatArray(25) }
        for (i in 0 until beats) {
            val bsum = bBeats[i].sum()
            val bp = if (bsum > 0) FloatArray(12) { bBeats[i][it] / bsum } else FloatArray(12) { 1f / 12 }
            for (c in 0 until 24) {
                val notes = chordNotes(c)
                var s = pearson(hBeats[i], templates[c])
                val onChord = bp[notes[0]] + BASS_INVERSION * (bp[notes[1]] + bp[notes[2]])
                s += BASS_WEIGHT * (onChord - (1 + 2 * BASS_INVERSION) / 12)
                if (c in inKey) s += KEY_BONUS
                score[i][c] = s
            }
            val quiet = 20 * log10(maxOf(rms[i], 1e-9f) / loudest) < SILENCE_DB
            score[i][NO_CHORD] = if (quiet) 10f else NO_CHORD_SCORE
        }

        // Viterbi: ostanak je besplatan, promena košta SWITCH_PENALTY.
        var acc = score[0].copyOf()
        val back = Array(beats) { IntArray(25) }
        for (i in 1 until beats) {
            val bestPrev = argMax(acc)
            val switchFrom = acc[bestPrev] - SWITCH_PENALTY
            val next = FloatArray(25)
            for (c in 0 until 25) {
                if (acc[c] >= switchFrom) { next[c] = acc[c]; back[i][c] = c }
                else { next[c] = switchFrom; back[i][c] = bestPrev }
                next[c] += score[i][c]
            }
            acc = next
        }
        val path = IntArray(beats)
        path[beats - 1] = argMax(acc)
        for (i in beats - 1 downTo 1) path[i - 1] = back[i][path[i]]

        val segments = ArrayList<ChordTrack.Segment>()
        for (i in 0 until beats) {
            val c = path[i]
            val root = if (c == NO_CHORD) null else c % 12
            val minor = c in 12..23
            val last = segments.lastOrNull()
            if (last != null && (last.root ?: -1) == (root ?: -1) && last.minor == minor) {
                segments[segments.size - 1] = last.copy(end = bounds[i + 1])
            } else {
                segments.add(ChordTrack.Segment(bounds[i], bounds[i + 1], root, minor))
            }
        }
        return ChordTrack(VERSION, key, segments)
    }

    /** Prvi najveći (Swift `indices.max(by:)` vraća prvi od jednakih). */
    private fun argMax(a: FloatArray): Int {
        var best = 0
        for (i in 1 until a.size) if (a[best] < a[i]) best = i
        return best
    }

    // ---- akordi i tonalitet ----

    /** 0…11 dur, 12…23 mol: koren, terca, kvinta. */
    private fun chordNotes(c: Int): IntArray {
        val r = c % 12
        return intArrayOf(r, (r + if (c >= 12) 3 else 4) % 12, (r + 7) % 12)
    }

    /** Šablon akorda sa alikvotima: nota n hrani i klase tonova svojih harmonika. */
    private fun template(c: Int): FloatArray {
        val t = FloatArray(12)
        for (n in chordNotes(c)) {
            for (h in 1..HARMONICS) {
                val pc = (n + roundAway(12 * log2(h.toDouble())).toInt()) % 12
                t[pc] += HARMONIC_DECAY.pow(h - 1)
            }
        }
        return t
    }

    private fun pearson(a: FloatArray, b: FloatArray): Float {
        var ma = 0f
        var mb = 0f
        for (i in 0 until 12) { ma += a[i]; mb += b[i] }
        ma /= 12; mb /= 12
        var num = 0f
        var da = 0f
        var db = 0f
        for (i in 0 until 12) {
            val x = a[i] - ma
            val y = b[i] - mb
            num += x * y; da += x * x; db += y * y
        }
        return if (da > 0 && db > 0) num / sqrt(da * db) else 0f
    }

    private val KK_MAJOR = floatArrayOf(6.35f, 2.23f, 3.48f, 2.33f, 4.38f, 4.09f, 2.52f, 5.19f, 2.39f, 3.66f, 2.29f, 2.88f)
    private val KK_MINOR = floatArrayOf(6.33f, 2.68f, 3.52f, 5.38f, 2.60f, 3.53f, 2.54f, 4.75f, 3.98f, 2.69f, 3.34f, 3.17f)

    /** 0…11 dur, 12…23 mol (korelacija sa Krumhansl–Kessler profilom). */
    private fun estimateKey(total: FloatArray): Int {
        var best = 0
        var bestR = -2f
        for (k in 0 until 24) {
            val profile = if (k < 12) KK_MAJOR else KK_MINOR
            val rotated = FloatArray(12) { profile[(it - k % 12 + 12) % 12] }
            val r = pearson(total, rotated)
            if (r > bestR) { bestR = r; best = k }
        }
        return best
    }

    /** Dijatonski dur/mol akordi tonaliteta (+ dur V u molu — harmonski mol). */
    private fun diatonic(key: Int): Set<Int> {
        val tonic = if (key < 12) key else (key % 12 + 3) % 12   // paralelni dur
        val s = HashSet<Int>()
        for (d in intArrayOf(0, 5, 7)) s.add((tonic + d) % 12)
        for (d in intArrayOf(2, 4, 9)) s.add((tonic + d) % 12 + 12)
        if (key >= 12) s.add((key % 12 + 7) % 12)
        return s
    }

    // ---- udarci (Ellis 2007: dinamičko programiranje nad envelopom) ----

    private fun trackBeats(env: FloatArray, period: Double, tightness: Double = 100.0): List<Int> {
        val n = env.size
        if (n <= 0 || period <= 2) return emptyList()
        // vDSP_normalize: standardna devijacija (deli sa N); envelopa se samo deli njome.
        var mean = 0.0
        for (v in env) mean += v
        mean /= n
        var varSum = 0.0
        for (v in env) { val d = v - mean; varSum += d * d }
        val sd = sqrt(varSum / n).toFloat()
        val local = DoubleArray(n) { if (sd > 0) (env[it] / sd).toDouble() else 0.0 }
        // Cena prelaza zavisi samo od razmaka: unapred.
        val lo = maxOf(1, roundAway(period / 2).toInt())
        val hi = roundAway(period * 2).toInt()
        val cost = DoubleArray(hi + 1) { gap ->
            if (gap < lo) Double.POSITIVE_INFINITY
            else { val r = ln(gap / period); tightness * r * r }
        }
        val cum = DoubleArray(n)
        val back = IntArray(n) { -1 }
        for (t in 0 until n) {
            var best = Double.NEGATIVE_INFINITY
            var arg = -1
            if (t >= lo) {
                for (prev in maxOf(0, t - hi)..(t - lo)) {
                    val s = cum[prev] - cost[t - prev]
                    if (s > best) { best = s; arg = prev }
                }
            }
            cum[t] = local[t] + if (arg >= 0) best else 0.0
            back[t] = arg
        }
        val tail = maxOf(0, n - roundAway(period).toInt())
        var t = n - 1
        if (tail < n) {
            t = tail
            for (i in tail + 1 until n) if (cum[t] < cum[i]) t = i
        }
        val beats = ArrayList<Int>()
        while (t >= 0) { beats.add(t); t = back[t] }
        beats.reverse()
        return beats
    }

    // ---- spektar ----

    /**
     * |STFT| (Hann, centrirano: okvir f pokriva uzorke f·hop ± n/2, nule van
     * signala) → [okviri × keepBins], najnižih `keepBins` od n/2 binova.
     */
    private fun stftMag(
        x: FloatArray, n: Int, hop: Int, keepBins: Int, cancelled: () -> Boolean,
    ): Pair<FloatArray, Int>? {
        val frames = x.size / hop + 1
        if (frames <= 0) return FloatArray(0) to 0
        val window = FloatArray(n) { (0.8164966 * (1 - cos(2 * PI * it / n))).toFloat() }
        val fft = TempoDetector.Fft(n)
        val out = FloatArray(frames * keepBins)
        val re = FloatArray(n)
        val im = FloatArray(n)
        for (f in 0 until frames) {
            if (f % 256 == 0 && cancelled()) return null
            val start = f * hop - n / 2
            if (start >= 0 && start + n <= x.size) {
                for (i in 0 until n) re[i] = x[start + i] * window[i]
            } else {
                // Ivični okvir: deo unutar signala, nule oko njega.
                for (i in 0 until n) {
                    val j = start + i
                    re[i] = if (j >= 0 && j < x.size) x[j] * window[i] else 0f
                }
            }
            java.util.Arrays.fill(im, 0f)
            fft.forward(re, im)
            val row = f * keepBins
            // Bin 0: vDSP pakuje Nyquist u imagp[0], a kod ga briše → samo 2·|DC|.
            out[row] = 2 * kotlin.math.abs(re[0])
            for (k in 1 until keepBins) out[row + k] = 2 * sqrt(re[k] * re[k] + im[k] * im[k])
        }
        return out to frames
    }

    /**
     * Štimovanje snimka u centima (−50…50): kružna sredina odstupanja vrhova od
     * najbližeg polutona, težinski po jačini. `bins`: dužina reda u `mag`.
     */
    private fun estimateTuning(mag: FloatArray, frames: Int, bins: Int, n: Int, rate: Double): Double {
        val binHz = rate / n
        val lo = maxOf(1, (100 / binHz).toInt())
        val hi = minOf(n / 2 - 2, bins - 2, (TUNING_MAX_HZ / binHz).toInt())
        if (hi <= lo) return 0.0
        var sx = 0.0
        var sy = 0.0
        for (f in 0 until frames) {
            val row = f * bins
            var peak = 0f
            for (k in lo until hi) if (mag[row + k] > peak) peak = mag[row + k]
            if (peak <= 0) continue
            val thr = peak * 0.1f
            for (k in lo until hi) {
                val a = mag[row + k - 1]
                val b = mag[row + k]
                val c = mag[row + k + 1]
                if (!(b > thr && b > a && b >= c)) continue
                val den = a - 2 * b + c
                val dk = if (den != 0f) (0.5f * (a - c) / den).toDouble() else 0.0
                val midi = 69 + 12 * log2((k + dk) * binHz / 440)
                val angle = 2 * PI * (midi - roundAway(midi))
                sx += b * cos(angle)
                sy += b * sin(angle)
            }
        }
        return if (sx == 0.0 && sy == 0.0) 0.0 else atan2(sy, sx) / (2 * PI) * 100
    }

    /**
     * Polutonski spektar [okviri × visine]: maksimum binova najbližih visini p,
     * i vrednost interpolirana na njenoj tačnoj frekvenciji (niske visine su
     * uže od jednog bina).
     */
    private fun semitoneSpectrum(
        mag: FloatArray, frames: Int, bins: Int, n: Int, rate: Double, midi: IntRange, tuningCents: Double,
    ): FloatArray {
        val binHz = rate / n
        val pitches = midi.last - midi.first + 1
        val rLo = IntArray(pitches)
        val rHi = IntArray(pitches)
        val rCenter = DoubleArray(pitches)
        for ((i, p) in midi.withIndex()) {
            val fc = 440 * 2.0.pow((p - 69 + tuningCents / 100) / 12)
            val fl = fc * 2.0.pow(-0.5 / 12)
            val fh = fc * 2.0.pow(0.5 / 12)
            rLo[i] = maxOf(1, ceil(fl / binHz).toInt())
            rHi[i] = minOf(bins - 1, floor(fh / binHz).toInt())
            rCenter[i] = fc / binHz
        }
        val out = FloatArray(frames * pitches)
        for (f in 0 until frames) {
            val row = f * bins
            for (i in 0 until pitches) {
                val k0 = rCenter[i].toInt()
                val t = (rCenter[i] - k0).toFloat()
                var v = if (k0 + 1 < bins) mag[row + k0] * (1 - t) + mag[row + k0 + 1] * t else 0f
                if (rLo[i] <= rHi[i]) for (k in rLo[i]..rHi[i]) if (mag[row + k] > v) v = mag[row + k]
                out[f * pitches + i] = v
            }
        }
        return out
    }

    /**
     * Polutonski spektar → hroma [okviri × 12]: log kompresija (prema maksimumu
     * pesme), minus lokalna sredina ±6 polutonova, pozitivni deo, presavijeno.
     */
    private fun chroma(semi: FloatArray, frames: Int, midi: IntRange): FloatArray {
        val pitches = midi.last - midi.first + 1
        var mx = 0f
        for (v in semi) if (v > mx) mx = v
        val out = FloatArray(frames * 12)
        if (mx <= 0) return out
        val scale = 1000 / mx
        val s = FloatArray(semi.size) { ln(semi[it] * scale + 1f) }
        for (f in 0 until frames) {
            val row = f * pitches
            for (i in 0 until pitches) {
                val a = maxOf(0, i - 6)
                val b = minOf(pitches - 1, i + 6)
                var mean = 0f
                for (j in a..b) mean += s[row + j]
                mean /= (b - a + 1)
                val v = s[row + i] - mean
                if (v > 0) out[f * 12 + (midi.first + i) % 12] += v
            }
        }
        return out
    }
}
