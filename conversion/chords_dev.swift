// chords_dev.swift — prototip prepoznavanja akorda iz razdvojenih stemova (macOS CLI).
//
// Prevođenje (OBAVEZNO -O: bez optimizacije Swift petlje su ~50× sporije, v. CLAUDE.md):
//   swiftc -O chords_dev.swift -o /tmp/chords_dev
//
// Upotreba:
//   /tmp/chords_dev <folder sa stemovima> [--prefix P] [--lab ref.lab] [--offset s]
//                   [--lab-out out.lab] [--json out.json] [--beats] [--vocals w]
//                   [--bass-weight w] [--bass-inv w] [--switch w] [--key-bonus w]   (Params, za merenja)
//   /tmp/chords_dev --synth          sintetički test sa poznatim akordima
//
// Stemovi se traže kao <folder>/<P><stem>.{m4a,wav}, stem ∈ bass drums guitar piano other
// vocals — isti nazivi kao u StemCache (<hash>/bass.m4a …), pa se može uperiti pravo u
// keš aplikacije. --prefix za fajlove tipa listen_test/onnx/pytorch_bass.wav.
//
// Metoda (klasična, bez modela — „faza 1"):
//   1. Signal na 22.05 kHz, mono. Harmonski deo = guitar + piano + other + vocals·0.3
//      (--vocals w; 0.3 meren na 6 pesama, v. README). Bas zasebno. Bubnjevi samo za udarce.
//   2. Udarci: tempo kao u TempoDetector.swift (ista onset kriva i ACF — kopirano),
//      zatim faza dinamičkim programiranjem (Ellis 2007), da se akordi računaju po udarcu.
//   3. Štimovanje: odstupanje spektralnih vrhova od 440 Hz mreže (kružna sredina, u centima).
//   4. Polutonski spektar (STFT 8192, hop 1024, max-pooling binova u poluton), log
//      kompresija, „beljenje" po visini (minus lokalni prosek ±6 polutonova) → hroma.
//      Isto za bas (niži opseg) → bas-hroma. Sve usrednjeno po udarcu.
//   5. Ocena akorda po udarcu: Pirsonova korelacija hrome sa šablonom akorda u koji su
//      uračunati alikvoti (1–4, opadanje 0.6) + bonus kad bas svira koren + mali bonus za
//      akorde iz tonaliteta (Krumhansl–Kessler). Stanje N (bez akorda) za tišinu.
//   6. Viterbi preko udaraca sa kaznom za promenu akorda.
//
// Rečnik: 12 dur + 12 mol + N (MIREX „majmin"). Sedmice, sus, dim — kasnije.
// Ocena (--lab): .lab u Harte zapisu (Isophonics, McGill Billboard), WCSR majmin
// uzorkovano na 10 ms, plus tačnost samog korena.

import Foundation
import AVFoundation
import Accelerate

// MARK: - Parametri (podešavati SAMO uz merenje na anotiranim pesmama)

struct Params {
    var stftN = 8192            // 0.37 s na 22.05 kHz; 2.7 Hz po binu
    var stftHop = 1024
    var harmMidi = 40...84      // E2…C6
    var bassMidi = 28...55      // E1…G3
    var harmonics = 4           // alikvoti u šablonu
    var harmonicDecay: Float = 0.6
    var bassWeight: Float = 0.6 // težina „bas svira koren"
    var bassInversion: Float = 0.4 // deo bonusa kad bas svira tercu/kvintu
    var keyBonus: Float = 0.05  // akord iz tonaliteta
    var switchPenalty: Float = 0.25
    var noChordScore: Float = 0.15
    var silenceDb: Float = -35  // ispod (u odnosu na najglasniji udarac) → N
    var vocalsWeight: Float = 0.3 // 6 anotiranih pesama: prosek 74.9 → 78.1 % (README)
    // NNLS hroma (Mauch & Dixon 2010) umesto direktnog savijanja spektra.
    var nnls = false
    var nnlsDecay: Float = 0.7  // amplituda h-tog alikvota u profilu note: decay^(h-1)
    var nnlsWhiten = true       // spektar pre NNLS: (s − lokalni prosek) / lokalna devijacija, ≥ 0
    var harmSpec = 36...108     // NNLS: opseg spektra (alikvoti nota idu iznad nota)
    var harmNotes = 36...96
    var bassSpec = 24...84
    var bassNotes = 24...60
}
var P = Params()

let rate = 22050.0
let pcNames = ["C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B"]

// MARK: - Akordi

/// 0…11 dur, 12…23 mol, 24 = N.
let chordCount = 25
let noChord = 24
func chordRoot(_ c: Int) -> Int { c % 12 }
func chordIsMinor(_ c: Int) -> Bool { c >= 12 && c < 24 }
func chordName(_ c: Int) -> String {
    c == noChord ? "N" : pcNames[chordRoot(c)] + (chordIsMinor(c) ? "m" : "")
}
func chordNotes(_ c: Int) -> [Int] {
    let r = chordRoot(c)
    return [r, (r + (chordIsMinor(c) ? 3 : 4)) % 12, (r + 7) % 12]
}

/// Šablon sa alikvotima: nota n doprinosi i klasama svojih harmonika (h·f → +12·log2 h).
func chordTemplate(_ c: Int) -> [Float] {
    var t = [Float](repeating: 0, count: 12)
    for n in chordNotes(c) {
        for h in 1...P.harmonics {
            let pc = (n + Int((12 * log2(Double(h))).rounded())) % 12
            t[pc] += pow(P.harmonicDecay, Float(h - 1))
        }
    }
    return t
}

func pearson(_ a: [Float], _ b: [Float]) -> Float {
    var ma: Float = 0, mb: Float = 0
    vDSP_meanv(a, 1, &ma, 12); vDSP_meanv(b, 1, &mb, 12)
    var num: Float = 0, da: Float = 0, db: Float = 0
    for i in 0..<12 {
        let x = a[i] - ma, y = b[i] - mb
        num += x * y; da += x * x; db += y * y
    }
    return da > 0 && db > 0 ? num / (da * db).squareRoot() : 0
}

// MARK: - Učitavanje

/// Fajl → mono na pola frekvencije fajla (kao TempoDetector.readMono).
func readMono(_ url: URL) -> [Float]? {
    guard let file = try? AVAudioFile(forReading: url) else { return nil }
    let format = file.processingFormat
    guard abs(format.sampleRate / 2 - rate) < 1 else {
        print("! \(url.lastPathComponent): \(format.sampleRate) Hz, očekivano 44100"); return nil
    }
    let chunk: AVAudioFrameCount = 1 << 18
    guard file.length > 0,
          let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: chunk),
          let ch = buffer.floatChannelData else { return nil }
    var out = [Float](); out.reserveCapacity(Int(file.length / 2) + 1)
    var mixed = [Float](repeating: 0, count: Int(chunk))
    var half = [Float](repeating: 0, count: Int(chunk) / 2)
    let pairAverage: [Float] = [0.25, 0.25]
    while file.framePosition < file.length {
        do { try file.read(into: buffer, frameCount: chunk) } catch { break }
        let n = Int(buffer.frameLength) & ~1
        guard n > 0 else { break }
        if format.channelCount >= 2 {
            vDSP_vadd(ch[0], 1, ch[1], 1, &mixed, 1, vDSP_Length(n))
        } else {
            var two: Float = 2
            vDSP_vsmul(ch[0], 1, &two, &mixed, 1, vDSP_Length(n))
        }
        vDSP_desamp(mixed, 2, pairAverage, &half, vDSP_Length(n / 2), 2)
        out.append(contentsOf: half[0..<(n / 2)])
    }
    return out.isEmpty ? nil : out
}

func addInto(_ acc: inout [Float], _ x: [Float], weight: Float = 1) {
    if acc.isEmpty { acc = [Float](repeating: 0, count: x.count) }
    let n = min(acc.count, x.count)
    if acc.count > n { acc.removeLast(acc.count - n) }
    var w = weight
    vDSP_vsma(x, 1, &w, acc, 1, &acc, 1, vDSP_Length(n))
}

// MARK: - Onset kriva i tempo (KOPIJA iz Mazut/Audio/TempoDetector.swift, verzija 1)

func onsetEnvelope(_ x: [Float], hop: Int) -> [Float] {
    let n = 512, log2n = vDSP_Length(9), bins = n / 2
    guard x.count > n, let setup = vDSP_create_fftsetup(log2n, FFTRadix(kFFTRadix2)) else { return [] }
    defer { vDSP_destroy_fftsetup(setup) }
    let frames = (x.count - n) / hop + 1
    var window = [Float](repeating: 0, count: n)
    vDSP_hann_window(&window, vDSP_Length(n), Int32(vDSP_HANN_NORM))
    var windowed = [Float](repeating: 0, count: n)
    var re = [Float](repeating: 0, count: bins), im = [Float](repeating: 0, count: bins)
    var mag = [Float](repeating: 0, count: bins), prev = [Float](repeating: 0, count: bins)
    var diff = [Float](repeating: 0, count: bins)
    var env = [Float](repeating: 0, count: frames)
    var compress: Float = 1000, one: Float = 1, zero: Float = 0
    var count = Int32(bins)
    x.withUnsafeBufferPointer { xp in
        re.withUnsafeMutableBufferPointer { rp in
            im.withUnsafeMutableBufferPointer { ip in
                var split = DSPSplitComplex(realp: rp.baseAddress!, imagp: ip.baseAddress!)
                for f in 0..<frames {
                    vDSP_vmul(xp.baseAddress! + f * hop, 1, window, 1, &windowed, 1, vDSP_Length(n))
                    windowed.withUnsafeBufferPointer { wp in
                        wp.baseAddress!.withMemoryRebound(to: DSPComplex.self, capacity: bins) {
                            vDSP_ctoz($0, 2, &split, 1, vDSP_Length(bins))
                        }
                    }
                    vDSP_fft_zrip(setup, &split, 1, log2n, FFTDirection(FFT_FORWARD))
                    ip[0] = 0
                    vDSP_zvabs(&split, 1, &mag, 1, vDSP_Length(bins))
                    vDSP_vsmsa(mag, 1, &compress, &one, &mag, 1, vDSP_Length(bins))
                    vvlogf(&mag, mag, &count)
                    vDSP_vsub(prev, 1, mag, 1, &diff, 1, vDSP_Length(bins))
                    vDSP_vthr(diff, 1, &zero, &diff, 1, vDSP_Length(bins))
                    var s: Float = 0
                    vDSP_sve(diff, 1, &s, vDSP_Length(bins))
                    env[f] = f == 0 ? 0 : s
                    swap(&prev, &mag)
                }
            }
        }
    }
    let w = min(171, frames | 1)
    guard frames > w else { return env }
    var sums = [Float](repeating: 0, count: frames - w + 1)
    vDSP_vswsum(env, 1, &sums, 1, vDSP_Length(sums.count), vDSP_Length(w))
    var invW = 1 / Float(w)
    vDSP_vsmul(sums, 1, &invW, &sums, 1, vDSP_Length(sums.count))
    var local = [Float](repeating: sums.first ?? 0, count: frames)
    local.replaceSubrange((w / 2)..<(w / 2 + sums.count), with: sums)
    if let last = sums.last { for i in (w / 2 + sums.count)..<frames { local[i] = last } }
    vDSP_vsub(local, 1, env, 1, &env, 1, vDSP_Length(frames))
    vDSP_vthr(env, 1, &zero, &env, 1, vDSP_Length(frames))
    let kernel: [Float] = [1, 2, 3, 2, 1].map { $0 / 9 }
    var padded = [Float](repeating: 0, count: frames + kernel.count - 1)
    padded.replaceSubrange(2..<(2 + frames), with: env)
    vDSP_conv(padded, 1, kernel, 1, &env, 1, vDSP_Length(frames), vDSP_Length(kernel.count))
    return env
}

func bestTempo(_ env: ArraySlice<Float>, frameRate: Double,
               range: ClosedRange<Double>, prior: Bool = true) -> Double? {
    let beats = 4
    let maxLag = Int((frameRate * 60 / range.lowerBound) * Double(beats)) + 2
    guard env.count > maxLag * 2 else { return nil }
    var acf = [Double](repeating: 0, count: maxLag + 1)
    env.withUnsafeBufferPointer { e in
        for lag in 0...maxLag {
            var dot: Float = 0
            let len = env.count - lag
            vDSP_dotpr(e.baseAddress!, 1, e.baseAddress! + lag, 1, &dot, vDSP_Length(len))
            acf[lag] = Double(dot) / Double(len)
        }
    }
    guard acf[0] > 0 else { return nil }
    let a0 = acf[0]
    for i in acf.indices { acf[i] /= a0 }
    func acfAt(_ lag: Double) -> Double {
        let i = Int(lag)
        guard i + 1 < acf.count else { return 0 }
        let t = lag - Double(i)
        return acf[i] * (1 - t) + acf[i + 1] * t
    }
    var best: (bpm: Double, score: Double)?
    var bpm = range.lowerBound
    while bpm <= range.upperBound {
        let period = frameRate * 60 / bpm
        var score = 0.0
        for k in 1...beats { score += acfAt(period * Double(k)) }
        score += 0.5 * max(acfAt(period / 2), acfAt(period / 3))
        if prior { let o = log2(bpm / 120); score *= exp(-0.5 * o * o) }
        if score > (best?.score ?? -.infinity) { best = (bpm, score) }
        bpm += 0.05
    }
    guard let best, best.score > 0 else { return nil }
    return best.bpm
}

func detectTempo(env: [Float], frameRate: Double) -> Double? {
    guard env.count > 1000, let global = bestTempo(env[...], frameRate: frameRate, range: 60...200)
    else { return nil }
    let win = Int(30 * frameRate), step = Int(15 * frameRate)
    let near = (global * 0.94)...(global * 1.06)
    var local: [Double] = []
    var start = 0
    while start + win <= env.count {
        if let t = bestTempo(env[start..<(start + win)], frameRate: frameRate, range: near, prior: false) {
            local.append(t)
        }
        start += step
    }
    guard local.count >= 3 else { return global }
    local.sort()
    return local[local.count / 2]
}

// MARK: - Udarci (Ellis 2007: DP nad onset krivom, kazna za odstupanje od perioda)

func trackBeats(env: [Float], period: Double, tightness: Double = 100) -> [Int] {
    let n = env.count
    guard n > 0, period > 2 else { return [] }
    var mean: Float = 0, sd: Float = 0
    vDSP_normalize(env, 1, nil, 1, &mean, &sd, vDSP_Length(n))
    let local = env.map { Double(sd > 0 ? $0 / sd : 0) }
    var cum = [Double](repeating: 0, count: n)
    var back = [Int](repeating: -1, count: n)
    let lo = Int((period / 2).rounded()), hi = Int((period * 2).rounded())
    for t in 0..<n {
        var best = -Double.infinity, arg = -1
        if t >= lo {
            for prev in max(0, t - hi)...(t - lo) {
                let r = log(Double(t - prev) / period)
                let s = cum[prev] - tightness * r * r
                if s > best { best = s; arg = prev }
            }
        }
        cum[t] = local[t] + (arg >= 0 ? best : 0)
        back[t] = arg
    }
    // Kraj: najbolji skor u poslednjem periodu.
    let tail = max(0, n - Int(period.rounded()))
    var t = (tail..<n).max { cum[$0] < cum[$1] } ?? n - 1
    var beats: [Int] = []
    while t >= 0 { beats.append(t); t = back[t] }
    return beats.reversed()
}

// MARK: - Spektar

/// |STFT| (Hann, centrirano: okvir f pokriva uzorak f·hop) → [frames × n/2].
func stftMag(_ x: [Float], n: Int, hop: Int) -> (mag: [Float], frames: Int) {
    let bins = n / 2, log2n = vDSP_Length(log2(Double(n)))
    var padded = [Float](repeating: 0, count: n / 2)
    padded.append(contentsOf: x); padded.append(contentsOf: [Float](repeating: 0, count: n / 2))
    let frames = (padded.count - n) / hop + 1
    guard frames > 0, let setup = vDSP_create_fftsetup(log2n, FFTRadix(kFFTRadix2)) else { return ([], 0) }
    defer { vDSP_destroy_fftsetup(setup) }
    var window = [Float](repeating: 0, count: n)
    vDSP_hann_window(&window, vDSP_Length(n), Int32(vDSP_HANN_NORM))
    var out = [Float](repeating: 0, count: frames * bins)
    var windowed = [Float](repeating: 0, count: n)
    var re = [Float](repeating: 0, count: bins), im = [Float](repeating: 0, count: bins)
    padded.withUnsafeBufferPointer { xp in
        re.withUnsafeMutableBufferPointer { rp in
            im.withUnsafeMutableBufferPointer { ip in
                out.withUnsafeMutableBufferPointer { op in
                    var split = DSPSplitComplex(realp: rp.baseAddress!, imagp: ip.baseAddress!)
                    for f in 0..<frames {
                        vDSP_vmul(xp.baseAddress! + f * hop, 1, window, 1, &windowed, 1, vDSP_Length(n))
                        windowed.withUnsafeBufferPointer { wp in
                            wp.baseAddress!.withMemoryRebound(to: DSPComplex.self, capacity: bins) {
                                vDSP_ctoz($0, 2, &split, 1, vDSP_Length(bins))
                            }
                        }
                        vDSP_fft_zrip(setup, &split, 1, log2n, FFTDirection(FFT_FORWARD))
                        ip[0] = 0
                        vDSP_zvabs(&split, 1, op.baseAddress! + f * bins, 1, vDSP_Length(bins))
                    }
                }
            }
        }
    }
    return (out, frames)
}

func midiOf(_ freq: Double, tuningCents: Double = 0) -> Double {
    69 + 12 * log2(freq / 440) - tuningCents / 100
}

/// Štimovanje snimka u centima (−50…50): kružna sredina odstupanja vrhova od polutona.
func estimateTuning(mag: [Float], frames: Int, n: Int) -> Double {
    let bins = n / 2, binHz = rate / Double(n)
    let lo = Int(100 / binHz), hi = min(bins - 2, Int(2000 / binHz))
    var sx = 0.0, sy = 0.0
    for f in 0..<frames {
        let row = f * bins
        var peak: Float = 0
        vDSP_maxv(mag.withUnsafeBufferPointer { $0.baseAddress! + row + lo }, 1, &peak, vDSP_Length(hi - lo))
        guard peak > 0 else { continue }
        let thr = peak * 0.1
        for k in lo..<hi {
            let a = mag[row + k - 1], b = mag[row + k], c = mag[row + k + 1]
            guard b > thr, b > a, b >= c else { continue }
            let den = a - 2 * b + c
            let dk = den != 0 ? Double(0.5 * (a - c) / den) : 0
            let m = midiOf((Double(k) + dk) * binHz)
            let ang = 2 * Double.pi * (m - m.rounded())
            sx += Double(b) * cos(ang); sy += Double(b) * sin(ang)
        }
    }
    return sx == 0 && sy == 0 ? 0 : atan2(sy, sx) / (2 * .pi) * 100
}

/// Polutonski spektar [frames × pitches]: max binova čiji je najbliži poluton p, i
/// interpolirana vrednost na tačnoj frekvenciji tona (za niske tonove uže od bina).
func semitoneSpectrum(mag: [Float], frames: Int, n: Int, midi: ClosedRange<Int>,
                      tuningCents: Double) -> [Float] {
    let bins = n / 2, binHz = rate / Double(n)
    let pitches = midi.count
    var ranges: [(lo: Int, hi: Int, center: Double)] = []
    for p in midi {
        let fc = 440 * pow(2, (Double(p) - 69 + tuningCents / 100) / 12)
        let fl = fc * pow(2, -0.5 / 12), fh = fc * pow(2, 0.5 / 12)
        ranges.append((Int((fl / binHz).rounded(.up)), Int((fh / binHz).rounded(.down)), fc / binHz))
    }
    var out = [Float](repeating: 0, count: frames * pitches)
    for f in 0..<frames {
        let row = f * bins
        for (i, r) in ranges.enumerated() {
            let k0 = Int(r.center), t = Float(r.center - Double(k0))
            var v = k0 + 1 < bins ? mag[row + k0] * (1 - t) + mag[row + k0 + 1] * t : 0
            if r.lo <= r.hi {
                for k in max(1, r.lo)...min(bins - 1, r.hi) { v = max(v, mag[row + k]) }
            }
            out[f * pitches + i] = v
        }
    }
    return out
}

/// Polutonski spektar → hroma po okviru [frames × 12]: log kompresija (u odnosu na
/// maksimum cele pesme), oduzet lokalni prosek po visini (±6), pozitivni deo, savijanje.
func chroma(semi: [Float], frames: Int, midi: ClosedRange<Int>) -> [Float] {
    let pitches = midi.count
    var s = semi
    var mx: Float = 0
    vDSP_maxv(s, 1, &mx, vDSP_Length(s.count))
    guard mx > 0 else { return [Float](repeating: 0, count: frames * 12) }
    var scale = 1000 / mx, one: Float = 1, count = Int32(s.count)
    vDSP_vsmsa(s, 1, &scale, &one, &s, 1, vDSP_Length(s.count))
    vvlogf(&s, s, &count)
    var out = [Float](repeating: 0, count: frames * 12)
    for f in 0..<frames {
        let row = f * pitches
        for i in 0..<pitches {
            let a = max(0, i - 6), b = min(pitches - 1, i + 6)
            var mean: Float = 0
            for j in a...b { mean += s[row + j] }
            mean /= Float(b - a + 1)
            let v = s[row + i] - mean
            if v > 0 { out[f * 12 + (midi.lowerBound + i) % 12] += v }
        }
    }
    return out
}

// MARK: - NNLS hroma (Mauch & Dixon 2010, „approximate transcription")

/// Okvir polutonskog spektra y ≈ E·a, a ≥ 0: kolona E za notu n je njen harmonijski niz
/// (decay^(h−1) na polutonu n + round(12·log2 h)). Rešenje a su jačine nota bez alikvota.
/// Zato peti alikvot A (C♯) više ne izgleda kao C♯, i A ne liči na C♯m ili Am.
/// Hroma = zbir a po klasi tona, za note u `fold`.
func nnlsChroma(mag: [Float], frames: Int, n: Int, spec: ClosedRange<Int>, notes: ClosedRange<Int>,
                fold: ClosedRange<Int>, tuningCents: Double) -> [Float] {
    let semi = semitoneSpectrum(mag: mag, frames: frames, n: n, midi: spec, tuningCents: tuningCents)
    let rows = spec.count, cols = notes.count
    // Rečnik E [rows × cols].
    var E = [Double](repeating: 0, count: rows * cols)
    for (j, note) in notes.enumerated() {
        var h = 1
        while true {
            let p = note + Int((12 * log2(Double(h))).rounded())
            guard p <= spec.upperBound else { break }
            if p >= spec.lowerBound { E[(p - spec.lowerBound) * cols + j] += pow(Double(P.nnlsDecay), Double(h - 1)) }
            h += 1
        }
    }
    // G = EᵀE (zajednička za sve okvire).
    var G = [Double](repeating: 0, count: cols * cols)
    for a in 0..<cols { for b in 0..<cols {
        var sum = 0.0
        for r in 0..<rows { sum += E[r * cols + a] * E[r * cols + b] }
        G[a * cols + b] = sum
    } }
    var out = [Float](repeating: 0, count: frames * 12)
    var y = [Double](repeating: 0, count: rows), rhs = [Double](repeating: 0, count: cols)
    for f in 0..<frames {
        for r in 0..<rows { y[r] = Double(semi[f * rows + r]) }
        if P.nnlsWhiten {
            let src = y
            for r in 0..<rows {
                let a = max(0, r - 9), b = min(rows - 1, r + 9)
                var m = 0.0, v = 0.0
                for k in a...b { m += src[k] }
                m /= Double(b - a + 1)
                for k in a...b { v += (src[k] - m) * (src[k] - m) }
                let sd = (v / Double(b - a + 1)).squareRoot()
                y[r] = sd > 0 ? max(0, (src[r] - m) / sd) : 0
            }
        }
        for c in 0..<cols {
            var sum = 0.0
            for r in 0..<rows { sum += E[r * cols + c] * y[r] }
            rhs[c] = sum
        }
        let x = nnls(G: G, b: rhs, n: cols)
        for (j, note) in notes.enumerated() where fold.contains(note) {
            out[f * 12 + note % 12] += Float(x[j])
        }
    }
    return out
}

/// Lawson–Hanson NNLS nad normalnim jednačinama: min ½xᵀGx − bᵀx, x ≥ 0.
func nnls(G: [Double], b: [Double], n: Int) -> [Double] {
    var x = [Double](repeating: 0, count: n)
    var passive = [Bool](repeating: false, count: n)
    let tol = 1e-10 * max(1e-30, b.map(abs).max() ?? 0)
    var iterations = 0
    func solvePassive() -> (idx: [Int], z: [Double])? {
        let idx = (0..<n).filter { passive[$0] }
        let k = idx.count
        var A = [Double](repeating: 0, count: k * k), rhs = idx.map { b[$0] }
        for (r, i) in idx.enumerated() { for (c, j) in idx.enumerated() { A[r * k + c] = G[i * n + j] } }
        // Cholesky (A je simetrična, pozitivno definitna za nezavisne kolone; mali ridge za svaki slučaj).
        for i in 0..<k { A[i * k + i] += 1e-9 * max(1, A[i * k + i]) }
        for c in 0..<k {
            var d = A[c * k + c]
            for t in 0..<c { d -= A[c * k + t] * A[c * k + t] }
            guard d > 0 else { return nil }
            let l = d.squareRoot()
            A[c * k + c] = l
            for r in (c + 1)..<max(c + 1, k) {
                var v = A[r * k + c]
                for t in 0..<c { v -= A[r * k + t] * A[c * k + t] }
                A[r * k + c] = v / l
            }
        }
        for r in 0..<k { var v = rhs[r]; for t in 0..<r { v -= A[r * k + t] * rhs[t] }; rhs[r] = v / A[r * k + r] }
        for r in stride(from: k - 1, through: 0, by: -1) {
            var v = rhs[r]; for t in (r + 1)..<max(r + 1, k) { v -= A[t * k + r] * rhs[t] }; rhs[r] = v / A[r * k + r]
        }
        return (idx, rhs)
    }
    // Promenljive koje su upravo ušle i odmah ispale (z_j ≤ tol, npr. zbog ridge-a ili
    // zaokruživanja): ne biraju se ponovo dok se x ne promeni. Bez ovoga bi spoljna
    // petlja birala isti indeks dok ne potroši budžet iteracija i vratila nedovršeno x.
    var blocked = Set<Int>()
    while iterations < 3 * n {
        // Gradijent w = b − Gx; najveći pozitivan van pasivnog skupa ulazi.
        var j = -1, best = tol
        for i in 0..<n where !passive[i] && !blocked.contains(i) {
            var w = b[i]
            for t in 0..<n where x[t] != 0 { w -= G[i * n + t] * x[t] }
            if w > best { best = w; j = i }
        }
        guard j >= 0 else { break }
        passive[j] = true
        let before = x
        while iterations < 3 * n {
            iterations += 1
            guard let (idx, z) = solvePassive() else { passive[j] = false; return x }
            if z.allSatisfy({ $0 > tol }) {
                for (k, i) in idx.enumerated() { x[i] = z[k] }
                break
            }
            var alpha = 1.0
            for (k, i) in idx.enumerated() where z[k] <= tol {
                let d = x[i] - z[k]
                if d > 0 { alpha = min(alpha, x[i] / d) }
            }
            for (k, i) in idx.enumerated() { x[i] += alpha * (z[k] - x[i]) }
            for i in idx where x[i] <= tol { x[i] = 0; passive[i] = false }
        }
        if !passive[j] && x == before { blocked.insert(j) } else { blocked.removeAll() }
    }
    return x
}

// MARK: - Tonalitet (Krumhansl–Kessler)

let kkMajor: [Float] = [6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88]
let kkMinor: [Float] = [6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17]

/// 0…11 dur, 12…23 mol (koren = %12).
func estimateKey(_ total: [Float]) -> Int {
    var best = 0, bestR: Float = -2
    for k in 0..<24 {
        let prof = k < 12 ? kkMajor : kkMinor
        let rot = (0..<12).map { prof[($0 - k % 12 + 12) % 12] }
        let r = pearson(total, rot)
        if r > bestR { bestR = r; best = k }
    }
    return best
}

/// Dijatonski akordi tonaliteta (+ V dur u molu — harmonski mol).
func diatonic(key: Int) -> Set<Int> {
    let tonicMajor = key < 12 ? key : (key % 12 + 3) % 12   // relativni dur
    let maj = [0, 5, 7].map { (tonicMajor + $0) % 12 }
    let min = [2, 4, 9].map { (tonicMajor + $0) % 12 + 12 }
    var s = Set(maj + min)
    if key >= 12 { s.insert((key % 12 + 7) % 12) }
    return s
}

// MARK: - Analiza

struct Segment { var start: Double; var end: Double; var chord: Int }
struct Analysis {
    var bpm: Double?
    var tuning: Double
    var key: Int
    var beats: [Double]           // granice segmenata u sekundama (0 … kraj)
    var beatChords: [Int]
    var segments: [Segment]
    var seconds: [String: Double] // profil
}

func analyze(harmonic: [Float], bass: [Float], rhythm: [Float]) -> Analysis {
    var prof: [String: Double] = [:]
    var t0 = Date()
    func lap(_ name: String) { prof[name] = Date().timeIntervalSince(t0); t0 = Date() }
    let length = Double(harmonic.count) / rate

    // Udarci.
    let hop = 128, frameRate = rate / Double(hop)
    let env = onsetEnvelope(rhythm, hop: hop)
    let bpm = detectTempo(env: env, frameRate: frameRate)
    var beatTimes: [Double]
    if let bpm {
        // +256: okvir onset krive f počinje na f·hop, centar je pola prozora (512) dalje.
        beatTimes = trackBeats(env: env, period: frameRate * 60 / bpm)
            .map { (Double($0 * hop) + 256) / rate }
    } else {
        beatTimes = Array(stride(from: 0.0, to: length, by: 0.5))
    }
    lap("udarci")
    var bounds = [0.0] + beatTimes.filter { $0 > 0.05 && $0 < length - 0.05 } + [length]
    bounds = bounds.enumerated().filter { $0.offset == 0 || $0.element - bounds[$0.offset - 1] > 0.05 }.map(\.element)

    // Hroma.
    let n = P.stftN, sh = P.stftHop
    let (hm, hFrames) = stftMag(harmonic, n: n, hop: sh)
    let tuning = estimateTuning(mag: hm, frames: hFrames, n: n)
    let (bm, bFrames) = stftMag(bass, n: n, hop: sh)
    let hChroma: [Float], bChroma: [Float]
    if P.nnls {
        hChroma = nnlsChroma(mag: hm, frames: hFrames, n: n, spec: P.harmSpec, notes: P.harmNotes,
                             fold: P.harmMidi, tuningCents: tuning)
        bChroma = nnlsChroma(mag: bm, frames: bFrames, n: n, spec: P.bassSpec, notes: P.bassNotes,
                             fold: P.bassMidi, tuningCents: tuning)
    } else {
        hChroma = chroma(semi: semitoneSpectrum(mag: hm, frames: hFrames, n: n, midi: P.harmMidi,
                                                tuningCents: tuning), frames: hFrames, midi: P.harmMidi)
        bChroma = chroma(semi: semitoneSpectrum(mag: bm, frames: bFrames, n: n, midi: P.bassMidi,
                                                tuningCents: tuning), frames: bFrames, midi: P.bassMidi)
    }
    lap("hroma")

    // Po udarcu: prosek okvira čiji centar (f·hop) pada u [b_i, b_i+1).
    let beatsCount = bounds.count - 1
    func beatAverage(_ c: [Float], frames: Int) -> [[Float]] {
        (0..<beatsCount).map { i in
            let a = Int((bounds[i] * rate / Double(sh)).rounded(.up))
            var b = Int((bounds[i + 1] * rate / Double(sh)).rounded(.up))
            var a2 = min(a, frames - 1); if b <= a2 { b = a2 + 1 }
            a2 = max(0, a2); b = min(frames, b)
            var v = [Float](repeating: 0, count: 12)
            for f in a2..<b { for k in 0..<12 { v[k] += c[f * 12 + k] } }
            return v.map { $0 / Float(max(1, b - a2)) }
        }
    }
    let hBeats = beatAverage(hChroma, frames: hFrames)
    let bBeats = beatAverage(bChroma, frames: bFrames)

    // Glasnoća po udarcu (harmonski + bas), za N.
    // Bez prvih 20 % udarca: tu još zvuči rep prethodnog akorda.
    let rms: [Float] = (0..<beatsCount).map { i in
        let a = Int((bounds[i] + 0.2 * (bounds[i + 1] - bounds[i])) * rate)
        let b = max(a + 1, min(harmonic.count, Int(bounds[i + 1] * rate)))
        var r1: Float = 0, r2: Float = 0
        vDSP_rmsqv(harmonic.withUnsafeBufferPointer { $0.baseAddress! + a }, 1, &r1, vDSP_Length(b - a))
        if b <= bass.count { vDSP_rmsqv(bass.withUnsafeBufferPointer { $0.baseAddress! + a }, 1, &r2, vDSP_Length(b - a)) }
        return max(r1, r2)
    }
    let loudest = rms.max() ?? 0

    // Tonalitet iz hrome cele pesme (harmonski + bas).
    var total = [Float](repeating: 0, count: 12)
    for i in 0..<beatsCount { for k in 0..<12 { total[k] += hBeats[i][k] + bBeats[i][k] } }
    let key = estimateKey(total)
    let inKey = diatonic(key: key)

    // Emisije.
    let templates = (0..<24).map(chordTemplate)
    var score = [[Float]](repeating: [Float](repeating: 0, count: chordCount), count: beatsCount)
    for i in 0..<beatsCount {
        let bsum = bBeats[i].reduce(0, +)
        let bp = bsum > 0 ? bBeats[i].map { $0 / bsum } : [Float](repeating: 1 / 12, count: 12)
        for c in 0..<24 {
            var s = pearson(hBeats[i], templates[c])
            // Bas na korenu pun bonus; na terci/kvinti (obrtaj C/E, C/G) delimičan.
            let notes = chordNotes(c)
            let onChord = bp[notes[0]] + P.bassInversion * (bp[notes[1]] + bp[notes[2]])
            s += P.bassWeight * (onChord - (1 + 2 * P.bassInversion) / 12)
            if inKey.contains(c) { s += P.keyBonus }
            score[i][c] = s
        }
        let quiet = loudest > 0 && 20 * log10(max(rms[i], 1e-9) / loudest) < P.silenceDb
        score[i][noChord] = quiet ? 10 : P.noChordScore
    }

    // Viterbi.
    var acc = score[0]
    var back = [[Int]](repeating: [Int](repeating: 0, count: chordCount), count: beatsCount)
    for i in 1..<max(1, beatsCount) {
        let bestPrev = acc.indices.max { acc[$0] < acc[$1] }!
        var next = [Float](repeating: 0, count: chordCount)
        for c in 0..<chordCount {
            let switchFrom = acc[bestPrev] - P.switchPenalty
            if acc[c] >= switchFrom { next[c] = acc[c]; back[i][c] = c }
            else { next[c] = switchFrom; back[i][c] = bestPrev }
            next[c] += score[i][c]
        }
        acc = next
    }
    var path = [Int](repeating: 0, count: beatsCount)
    path[beatsCount - 1] = acc.indices.max { acc[$0] < acc[$1] }!
    for i in stride(from: beatsCount - 1, to: 0, by: -1) { path[i - 1] = back[i][path[i]] }
    lap("akordi")

    var segs: [Segment] = []
    for i in 0..<beatsCount {
        if let last = segs.last, last.chord == path[i] { segs[segs.count - 1].end = bounds[i + 1] }
        else { segs.append(Segment(start: bounds[i], end: bounds[i + 1], chord: path[i])) }
    }
    return Analysis(bpm: bpm, tuning: tuning, key: key, beats: bounds, beatChords: path,
                    segments: segs, seconds: prof)
}

// MARK: - Ocena prema .lab (Harte zapis)

/// Harte oznaka → akord u majmin rečniku; nil = izuzeto iz ocene (X, sus, dim, aug, 5…).
func majmin(_ label: String) -> Int?? {
    if label == "N" { return .some(noChord) }
    if label == "X" { return .none }
    let parts = label.split(separator: ":", maxSplits: 1).map(String.init)
    let rootStr = parts[0]
    guard let letter = rootStr.first,
          var pc = ["C": 0, "D": 2, "E": 4, "F": 5, "G": 7, "A": 9, "B": 11][String(letter)] else { return .none }
    for ch in rootStr.dropFirst() { if ch == "#" { pc += 1 } else if ch == "b" { pc -= 1 } }
    pc = (pc + 12) % 12
    var quality = parts.count > 1 ? parts[1] : "maj"
    if let s = quality.firstIndex(of: "/") { quality = String(quality[..<s]) }
    if let s = quality.firstIndex(of: "(") {
        // Samo lista intervala, npr. G:(1,5) (power-akord): dur/mol odlučuje terca;
        // bez terce (1,5 / 1) → izuzeto, kao u MIREX majmin.
        let intervals = quality[quality.index(after: s)...].split(separator: ",")
            .map { $0.trimmingCharacters(in: CharacterSet(charactersIn: ") ")) }
        quality = String(quality[..<s])
        if quality.isEmpty {
            if intervals.contains("3") { return .some(pc) }
            if intervals.contains("b3") { return .some(pc + 12) }
            return .none
        }
    }
    if quality.isEmpty { quality = "maj" }
    let majors: Set = ["maj", "7", "maj7", "maj6", "6", "9", "maj9", "11", "13", "maj13"]
    let minors: Set = ["min", "min7", "min6", "min9", "minmaj7", "min11", "min13"]
    if majors.contains(quality) { return .some(pc) }
    if minors.contains(quality) { return .some(pc + 12) }
    return .none
}

func evaluate(_ segs: [Segment], labPath: String, offset: Double) {
    guard let text = try? String(contentsOfFile: labPath, encoding: .utf8) else {
        print("! ne mogu da pročitam \(labPath)"); return
    }
    var ref: [(Double, Double, Int?)] = []
    for line in text.split(whereSeparator: \.isNewline) {
        let f = line.split(whereSeparator: { $0 == " " || $0 == "\t" }).map(String.init)
        guard f.count >= 3, let a = Double(f[0]), let b = Double(f[1]) else { continue }
        ref.append((a - offset, b - offset, majmin(f[2]) ?? nil))
    }
    evaluate(segs, reference: ref)
}

func evaluate(_ segs: [Segment], reference ref: [(Double, Double, Int?)]) {
    var total = 0, correct = 0, rootOK = 0, excluded = 0
    var confusion: [String: Int] = [:]
    var si = 0
    let end = min(ref.last?.1 ?? 0, segs.last?.end ?? 0)
    var t = 0.0, ri = 0
    while t < end {
        while ri < ref.count && ref[ri].1 <= t { ri += 1 }
        while si < segs.count && segs[si].end <= t { si += 1 }
        if ri < ref.count, ref[ri].0 <= t, si < segs.count {
            if let r = ref[ri].2 {
                let e = segs[si].chord
                total += 1
                if e == r { correct += 1 }
                if (e == noChord) == (r == noChord) && (e == noChord || chordRoot(e) == chordRoot(r)) { rootOK += 1 }
                if e != r { confusion["\(chordName(r)) → \(chordName(e))", default: 0] += 1 }
            } else { excluded += 1 }
        }
        t += 0.01
    }
    guard total > 0 else { print("! nema zajedničkog vremena sa referencom"); return }
    print(String(format: "\nOCENA  majmin WCSR %.1f %%   koren %.1f %%   (%.0f s ocenjeno, %.0f s izuzeto)",
                 100 * Double(correct) / Double(total), 100 * Double(rootOK) / Double(total),
                 Double(total) / 100, Double(excluded) / 100))
    let top = confusion.filter { $0.value >= 10 }.sorted { $0.value > $1.value }.prefix(8)
    if !top.isEmpty {
        print("najčešće greške (referenca → procena):")
        for (k, v) in top { print(String(format: "  %-12@ %5.1f s", k as NSString, Double(v) / 100)) }
    }
}

// MARK: - Ispis

func mmss(_ s: Double) -> String { String(format: "%d:%05.2f", Int(s) / 60, s.truncatingRemainder(dividingBy: 60)) }

func keyName(_ k: Int) -> String { pcNames[k % 12] + (k < 12 ? " dur" : " mol") }

func report(_ a: Analysis, showBeats: Bool) {
    print(String(format: "tempo %@   štimovanje %+.0f centi   tonalitet %@   udaraca %d",
                 a.bpm.map { String(format: "%.1f BPM", $0) } ?? "—", a.tuning, keyName(a.key), a.beats.count - 1))
    print("profil: " + a.seconds.sorted { $0.key < $1.key }.map { String(format: "%@ %.2f s", $0.key, $0.value) }.joined(separator: ", "))
    print("")
    if showBeats {
        for i in 0..<(a.beats.count - 1) { print("\(mmss(a.beats[i]))  \(chordName(a.beatChords[i]))") }
        return
    }
    // Po redu: akordi sa trajanjem u udarcima.
    var line = ""
    for s in a.segments {
        let beats = a.beats.filter { $0 >= s.start - 1e-6 && $0 < s.end - 1e-6 }.count
        line += String(format: "%@ %@(%d)  ", mmss(s.start), chordName(s.chord), beats)
        if line.count > 90 { print(line); line = "" }
    }
    if !line.isEmpty { print(line) }
}

func writeLab(_ segs: [Segment], to path: String) {
    let text = segs.map { s -> String in
        let label = s.chord == noChord ? "N" : pcNames[chordRoot(s.chord)] + (chordIsMinor(s.chord) ? ":min" : ":maj")
        return String(format: "%.3f\t%.3f\t%@", s.start, s.end, label)
    }.joined(separator: "\n") + "\n"
    try? text.write(toFile: path, atomically: true, encoding: .utf8)
}

func writeJSON(_ a: Analysis, to path: String) {
    let obj: [String: Any] = [
        "version": 1,
        "bpm": a.bpm as Any,
        "tuningCents": (a.tuning * 10).rounded() / 10,
        "key": keyName(a.key),
        "chords": a.segments.map { ["start": ($0.start * 1000).rounded() / 1000,
                                    "end": ($0.end * 1000).rounded() / 1000,
                                    "label": chordName($0.chord)] },
    ]
    if let d = try? JSONSerialization.data(withJSONObject: obj, options: [.prettyPrinted, .sortedKeys]) {
        try? d.write(to: URL(fileURLWithPath: path))
    }
}

// MARK: - Sintetički test

/// Ton sa alikvotima 1/h, okidan na svakom udarcu sa eksponencijalnim gašenjem.
func synth() {
    let bpm = 96.0, beat = 60 / bpm
    let tuningCents = 30.0                // namerno raštimovano
    // (akord, udaraca, bas-nota ili nil = koren). Ima i obrtaj (C/E) i promenu na pola takta.
    let prog: [(Int, Int, Int?)] = [
        (7, 4, nil), (2, 4, nil), (4 + 12, 4, nil), (0, 4, 4),            // G D Em C/E
        (9 + 12, 4, nil), (0, 2, nil), (2, 2, nil), (7, 4, nil),         // Am C D G
        (9 + 12, 4, nil), (5, 4, nil), (0, 4, nil), (7, 4, nil),         // Am F C G
        (11 + 12, 2, nil), (4, 2, nil), (9 + 12, 4, nil), (noChord, 4, nil),
    ]
    let beatsTotal = prog.reduce(0) { $0 + $1.1 } + 2
    let n = Int(Double(beatsTotal) * beat * rate)
    var harm = [Float](repeating: 0, count: n), bass = harm, drums = harm
    func freq(_ midi: Int) -> Double { 440 * pow(2, (Double(midi) - 69 + tuningCents / 100) / 12) }
    func addNote(_ x: inout [Float], midi: Int, at: Double, dur: Double, amp: Float, harmonics: Int) {
        let a = Int(at * rate), b = min(x.count, Int((at + dur) * rate))
        let f0 = freq(midi)
        for i in a..<b {
            let t = Double(i - a) / rate
            let envl = Float(exp(-t * 3)) * amp
            var v: Float = 0
            for h in 1...harmonics { v += Float(sin(2 * .pi * f0 * Double(h) * t)) / Float(h) }
            x[i] += envl * v
        }
    }
    var ref: [(Double, Double, Int?)] = [(0, beat, noChord)]
    var t = beat
    var rng = SystemRandomNumberGenerator()
    for (c, beats, bassNote) in prog {
        let dur = Double(beats) * beat
        ref.append((t, t + dur, c))
        for k in 0..<beats {
            let bt = t + Double(k) * beat
            for i in 0..<Int(0.01 * rate) { drums[Int(bt * rate) + i] += Float.random(in: -0.8...0.8, using: &rng) }
            guard c != noChord else { continue }
            // Voicing: koren u 3. oktavi + terca i kvinta iznad (kao gitara/klavir).
            let root = 48 + chordRoot(c)
            for m in [root] + chordNotes(c).dropFirst().map({ 48 + $0 < root ? 60 + $0 : 48 + $0 }) + [root + 12] {
                addNote(&harm, midi: m, at: bt, dur: beat, amp: 0.12, harmonics: 6)
            }
            addNote(&bass, midi: 36 + (bassNote ?? chordRoot(c)), at: bt, dur: beat, amp: 0.3, harmonics: 3)
        }
        t += dur
    }
    ref.append((t, Double(n) / rate, noChord))
    for i in 0..<n { harm[i] += Float.random(in: -0.003...0.003, using: &rng) }

    print("SINTETIKA  \(bpm) BPM, štimovanje +\(Int(tuningCents)) centi, G dur / e mol, sa C/E obrtajem\n")
    let a = analyze(harmonic: harm, bass: bass, rhythm: drums)
    report(a, showBeats: false)
    evaluate(a.segments, reference: ref)
}

// MARK: - main

var args = Array(CommandLine.arguments.dropFirst())
func option(_ name: String) -> String? {
    guard let i = args.firstIndex(of: name), i + 1 < args.count else { return nil }
    let v = args[i + 1]; args.removeSubrange(i...(i + 1)); return v
}
func flag(_ name: String) -> Bool {
    guard let i = args.firstIndex(of: name) else { return false }
    args.remove(at: i); return true
}

if flag("--synth") { synth(); exit(0) }
let prefix = option("--prefix") ?? ""
let lab = option("--lab"), labOut = option("--lab-out"), jsonOut = option("--json")
let offset = Double(option("--offset") ?? "0") ?? 0
if let w = option("--vocals"), let v = Float(w) { P.vocalsWeight = v }
if let w = option("--bass-weight"), let v = Float(w) { P.bassWeight = v }
if let w = option("--bass-inv"), let v = Float(w) { P.bassInversion = v }
if let w = option("--switch"), let v = Float(w) { P.switchPenalty = v }
if let w = option("--key-bonus"), let v = Float(w) { P.keyBonus = v }
if flag("--nnls") { P.nnls = true }
if let w = option("--nnls-decay"), let v = Float(w) { P.nnlsDecay = v }
if flag("--no-whiten") { P.nnlsWhiten = false }
if let w = option("--harmonics"), let v = Int(w) { P.harmonics = v }
let showBeats = flag("--beats")
guard let dir = args.first else {
    print("upotreba: chords_dev <folder> [--prefix P] [--lab ref.lab] [--offset s] [--lab-out f] [--json f] [--beats] [--vocals w]\n          [--bass-weight w] [--bass-inv w] [--switch w] [--key-bonus w]\n          chords_dev --synth")
    exit(1)
}

func stem(_ kind: String) -> [Float]? {
    for ext in ["m4a", "wav"] {
        let url = URL(fileURLWithPath: dir).appendingPathComponent("\(prefix)\(kind).\(ext)")
        if FileManager.default.fileExists(atPath: url.path) { return readMono(url) }
    }
    return nil
}

let t0 = Date()
var harmonic: [Float] = []
for kind in ["guitar", "piano", "other"] { if let x = stem(kind) { addInto(&harmonic, x) } }
if P.vocalsWeight > 0, let v = stem("vocals") { addInto(&harmonic, v, weight: P.vocalsWeight) }
guard !harmonic.isEmpty, let bass = stem("bass") else { print("! nema stemova u \(dir) (prefiks '\(prefix)')"); exit(1) }
// Ritam iz bubnjeva; ako su praktično tihi, iz zbira (kao TempoDetector).
var rhythm = stem("drums") ?? []
var drumsRms: Float = 0
if !rhythm.isEmpty { vDSP_rmsqv(rhythm, 1, &drumsRms, vDSP_Length(rhythm.count)) }
if drumsRms <= 0.003 { rhythm = harmonic; addInto(&rhythm, bass) }
print(String(format: "učitavanje %.2f s, %.1f s zvuka", Date().timeIntervalSince(t0), Double(harmonic.count) / rate))

let result = analyze(harmonic: harmonic, bass: bass, rhythm: rhythm)
report(result, showBeats: showBeats)
if let lab { evaluate(result.segments, labPath: lab, offset: offset) }
if let labOut { writeLab(result.segments, to: labOut); print("→ \(labOut)") }
if let jsonOut { writeJSON(result, to: jsonOut); print("→ \(jsonOut)") }
