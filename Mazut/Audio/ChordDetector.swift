//
//  ChordDetector.swift
//  Mazut
//
//  Chords of a separated song, beat by beat, fully on-device. A port of the
//  prototype conversion/chords_dev.swift — tune there (it scores against
//  annotated songs with --lab), then copy the change here and bump `version`.
//
//  1. Mono at 22.05 kHz. Harmony = guitar + piano + other + vocals × 0.3 (the
//     voice often carries the chord where the band is quiet; at full weight its
//     melody would pull off the chord). The bass stem separately, for the root.
//  2. Beats: tempo from TempoDetector's onset envelope (drums stem), then the
//     beat phase by dynamic programming over that envelope (Ellis 2007).
//  3. Tuning: circular mean of spectral peaks' offset from the 440 Hz grid.
//  4. Semitone spectrum (STFT 8192 / hop 1024, bins max-pooled per semitone),
//     log-compressed, whitened across pitch (minus the ±6-semitone mean),
//     folded to 12 pitch classes, averaged per beat. Same for the bass.
//  5. Per beat and chord: Pearson correlation with a template that includes
//     overtones (1–4, decay 0.6) + a bonus when the bass plays a chord tone
//     (root fully, third/fifth 0.4 — inversions) + a small bonus for chords of
//     the song's key (Krumhansl–Kessler). "No chord" for silence.
//  6. Viterbi over the beats with a penalty for changing chord.
//
//  Vocabulary: 12 major + 12 minor + no chord (MIREX "majmin").
//  Measured (conversion/README.md) on six songs with Isophonics annotations
//  (Queen, Beatles): 78.1 % of the time correct on average (72–84 % per song).
//
//  Per-sample work goes through vDSP; the remaining Swift loops are a few
//  million iterations — ~1 s in Debug, well under that in Release.
//

import Foundation
import Accelerate

/// One song's chords, as cached in chords-v1.json.
nonisolated struct ChordTrack: Codable, Equatable {
    /// ChordDetector.version that produced this (a newer detector recomputes).
    var version: Int
    /// Key of the song: 0…11 = major on that pitch class, 12…23 = minor (pc + 12).
    var key: Int
    var chords: [Segment]

    struct Segment: Codable, Equatable {
        var start: Double
        var end: Double
        /// Pitch class of the root (0 = C); nil = no chord (silence, drums only).
        var root: Int?
        var minor: Bool
        /// Set by the user (chord-edits.json), not the detector. Optional: absent in
        /// chords-v1.json.
        var edited: Bool?

        /// Same chord (root and quality), regardless of where or who set it.
        func sameChord(as other: Segment) -> Bool {
            root == other.root && (root == nil || minor == other.minor)
        }
    }

    /// The detected chords with the user's corrections laid over them: each edit
    /// replaces whatever is under it in its time range. Applied in the order they
    /// were saved, so where two overlap the newer one wins. Edits are stored apart
    /// from detection, so they survive a re-analysis by a newer detector version.
    func applying(_ edits: [Segment]) -> ChordTrack {
        guard !edits.isEmpty else { return self }
        var segments = chords
        for edit in edits {
            var out: [Segment] = []
            for s in segments {
                if s.end <= edit.start || s.start >= edit.end { out.append(s); continue }
                if s.start < edit.start { var left = s; left.end = edit.start; out.append(left) }
                if s.end > edit.end { var right = s; right.start = edit.end; out.append(right) }
            }
            var e = edit
            e.edited = true
            out.append(e)
            segments = out.sorted { $0.start < $1.start }
        }
        // Neighbours that ended up the same chord (and both detected or both edited) become one.
        var merged: [Segment] = []
        for s in segments {
            if let last = merged.last, last.sameChord(as: s), last.edited == s.edited,
               abs(last.end - s.start) < 1e-6 {
                merged[merged.count - 1].end = s.end
            } else {
                merged.append(s)
            }
        }
        return ChordTrack(version: version, key: key, chords: merged)
    }

    /// `edits` with the time range [start, end) cut out of them: an edit inside it
    /// goes, one across its edge keeps the part outside. Used both before saving
    /// a new edit (so stored edits never overlap) and to go back to detection.
    static func edits(_ edits: [Segment], without start: Double, _ end: Double) -> [Segment] {
        var out: [Segment] = []
        for e in edits {
            if e.end <= start || e.start >= end { out.append(e); continue }
            if e.start < start { var left = e; left.end = start; out.append(left) }
            if e.end > end { var right = e; right.start = end; out.append(right) }
        }
        return out
    }

    /// Index of the segment playing at `time` (binary search), nil outside.
    func index(at time: Double) -> Int? {
        var lo = 0, hi = chords.count - 1
        while lo <= hi {
            let mid = (lo + hi) / 2
            if time < chords[mid].start { hi = mid - 1 }
            else if time >= chords[mid].end { lo = mid + 1 }
            else { return mid }
        }
        return nil
    }

    /// The chord playing at `time` (nil = between/after chords) and the next
    /// actual chord after it, skipping "no chord" stretches.
    func nowAndNext(at time: Double) -> (current: Segment?, next: Segment?) {
        let i = index(at: time)
        let from = i.map { $0 + 1 } ?? (chords.firstIndex { $0.start > time } ?? chords.count)
        return (i.map { chords[$0] }, chords[min(from, chords.count)...].first { $0.root != nil })
    }

    /// "F♯m", "B♭", "N.C." — sharps or flats as the song's key writes them.
    func name(of segment: Segment) -> String {
        guard let root = segment.root else { return "N.C." }
        return spell(root) + (segment.minor ? "m" : "")
    }

    var keyName: String {
        spell(key % 12) + (key >= 12 ? " minor" : " major")
    }

    /// A root's name as this song's key writes it ("F♯", "B♭").
    func rootName(_ pc: Int) -> String { spell(pc) }

    private func spell(_ pc: Int) -> String {
        // Relative major's tonic decides: G D A E B F♯ write sharps, F B♭ E♭ A♭ D♭ flats.
        let major = key < 12 ? key : (key % 12 + 3) % 12
        // Written out with ♯/♭ here (KeyTheoryNames.pretty is main-actor UI code).
        let sharps = ["C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B"]
        let flats = ["C", "D♭", "D", "E♭", "E", "F", "G♭", "G", "A♭", "A", "B♭", "B"]
        let mixed = ["C", "C♯", "D", "E♭", "E", "F", "F♯", "G", "A♭", "A", "B♭", "B"]
        switch major {
        case 7, 2, 9, 4, 11, 6: return sharps[pc]
        case 5, 10, 3, 8, 1: return flats[pc]
        default: return mixed[pc]
        }
    }
}

nonisolated enum ChordStore {
    private static let fileName = "chords-v1.json"
    /// The user's corrections, kept apart from detection (see ChordTrack.applying).
    private static let editsFileName = "chord-edits.json"

    static func loadEdits(songID: String) -> [ChordTrack.Segment] {
        guard let dir = StemCache.existingDirectory(for: songID),
              let data = try? Data(contentsOf: dir.appendingPathComponent(editsFileName)),
              let edits = try? JSONDecoder().decode([ChordTrack.Segment].self, from: data)
        else { return [] }
        return edits
    }

    static func saveEdits(_ edits: [ChordTrack.Segment], songID: String) {
        guard let dir = StemCache.existingDirectory(for: songID) else { return }
        let url = dir.appendingPathComponent(editsFileName)
        if edits.isEmpty {
            try? FileManager.default.removeItem(at: url)
        } else if let data = try? JSONEncoder().encode(edits) {
            try? data.write(to: url)
        }
    }

    static func load(songID: String) -> ChordTrack? {
        guard let dir = StemCache.existingDirectory(for: songID),
              let data = try? Data(contentsOf: dir.appendingPathComponent(fileName))
        else { return nil }
        return try? JSONDecoder().decode(ChordTrack.self, from: data)
    }

    static func save(_ track: ChordTrack, songID: String) {
        // Song deleted meanwhile → don't resurrect its folder.
        guard let dir = StemCache.existingDirectory(for: songID),
              let data = try? JSONEncoder().encode(track) else { return }
        try? data.write(to: dir.appendingPathComponent(fileName))
    }
}

nonisolated enum ChordDetector {

    /// Bump when the algorithm changes so cached results get recomputed.
    static let version = 2   // 2: vocals in the harmony (×0.3)

    // Parameters — measured in conversion/chords_dev.swift, keep the two equal.
    private static let stftN = 8192
    private static let stftHop = 1024
    private static let harmMidi = 40...84          // E2…C6
    private static let bassMidi = 28...55          // E1…G3
    private static let harmonics = 4
    private static let harmonicDecay: Float = 0.6
    private static let bassWeight: Float = 0.6
    private static let bassInversion: Float = 0.4
    private static let keyBonus: Float = 0.05
    private static let switchPenalty: Float = 0.25
    private static let noChordScore: Float = 0.15
    private static let silenceDb: Float = -35
    private static let vocalsWeight: Float = 0.3
    /// Spectral peaks up to here feed the tuning estimate.
    private static let tuningMaxHz = 2000.0

    private static let noChord = 24

    /// Chords of the song. nil = it couldn't be analysed (a stem unreadable, or the
    /// task was cancelled) — callers must not cache that, so the next open retries.
    /// A song that was analysed but holds no chords gives a track with none.
    ///
    /// Memory: a 10-minute song is 13 M samples (53 MB) per mono stem at 22.05 kHz.
    /// The work goes stem by stem — drums → beats, harmony → its chroma, bass → its
    /// chroma — and each signal is released once reduced to per-beat values, so at
    /// most the harmony sum and one stem being decoded are held at a time. The
    /// spectra keep only the bins read below.
    static func detect(stems: [StemKind: URL]) -> ChordTrack? {
        let hop = 128
        let none = ChordTrack(version: version, key: 0, chords: [])
        guard let drumsURL = stems[.drums], let bassURL = stems[.bass], let vocalsURL = stems[.vocals]
        else { return nil }

        // 1. Rhythm from the drums; practically silent drums → the sum of the
        //    other stems (as TempoDetector), built below once they are decoded.
        //    Scoped, so the drums signal is released as soon as the envelope exists.
        var env: [Float]?
        let rate: Double
        do {
            guard let (drums, sr) = TempoDetector.readMono(drumsURL), sr > 0 else { return nil }
            rate = sr
            var drumsRMS: Float = 0
            vDSP_rmsqv(drums, 1, &drumsRMS, vDSP_Length(drums.count))
            if drumsRMS > 0.003 { env = TempoDetector.onsetEnvelope(drums, hop: hop) }
        }
        guard !Task.isCancelled else { return nil }

        // 2. Harmony = guitar + piano + other + vocals × vocalsWeight.
        var harmonic: [Float] = []
        for kind in [StemKind.guitar, .piano, .other] {
            guard let url = stems[kind], let (x, _) = TempoDetector.readMono(url) else { return nil }
            add(&harmonic, x)
        }
        do {
            guard let (v, _) = TempoDetector.readMono(vocalsURL) else { return nil }
            var w = vocalsWeight
            let n = min(harmonic.count, v.count)
            harmonic.removeLast(harmonic.count - n)
            vDSP_vsma(v, 1, &w, harmonic, 1, &harmonic, 1, vDSP_Length(n))
        }
        var bass: [Float]?
        if env == nil {
            guard let (b, _) = TempoDetector.readMono(bassURL) else { return nil }
            var sum = harmonic
            add(&sum, b)
            env = TempoDetector.onsetEnvelope(sum, hop: hop)
            bass = b
        }
        guard let env, !harmonic.isEmpty, !Task.isCancelled else { return nil }
        let length = Double(harmonic.count) / rate
        let sampleCount = harmonic.count

        // 3. Beats.
        let frameRate = rate / Double(hop)
        var beatTimes: [Double]
        if let bpm = TempoDetector.tempo(envelope: env, frameRate: frameRate) {
            // +256: envelope frame f starts at f·hop, its 512-sample window is centred 256 later.
            beatTimes = trackBeats(env: env, period: frameRate * 60 / bpm)
                .map { (Double($0 * hop) + 256) / rate }
        } else {
            beatTimes = Array(stride(from: 0.0, to: length, by: 0.5))
        }
        guard !Task.isCancelled else { return nil }
        var bounds = [0.0]
        for t in beatTimes where t > 0.05 && t < length - 0.05 && t - bounds[bounds.count - 1] > 0.05 {
            bounds.append(t)
        }
        bounds.append(length)
        let beats = bounds.count - 1
        guard beats > 0 else { return none }

        // Loudness window per beat, without its first 20 % (the previous chord's tail).
        let loudSpans: [(a: Int, b: Int)] = (0..<beats).map { i in
            let a = min(sampleCount - 1, Int((bounds[i] + 0.2 * (bounds[i + 1] - bounds[i])) * rate))
            return (a, max(a + 1, min(sampleCount, Int(bounds[i + 1] * rate))))
        }
        func loudness(_ x: [Float]) -> [Float] {
            x.withUnsafeBufferPointer { p in
                loudSpans.map { s in
                    guard s.b <= x.count else { return 0 }
                    var r: Float = 0
                    vDSP_rmsqv(p.baseAddress! + s.a, 1, &r, vDSP_Length(s.b - s.a))
                    return r
                }
            }
        }

        // Per beat: mean of the chroma frames whose centre (f·hop) falls in [b_i, b_i+1).
        func perBeat(_ c: [Float], frames: Int) -> [[Float]] {
            (0..<beats).map { i in
                var a = Int((bounds[i] * rate / Double(stftHop)).rounded(.up))
                var b = Int((bounds[i + 1] * rate / Double(stftHop)).rounded(.up))
                a = max(0, min(a, frames - 1))
                b = min(frames, max(b, a + 1))
                var v = [Float](repeating: 0, count: 12)
                for f in a..<b { for k in 0..<12 { v[k] += c[f * 12 + k] } }
                let scale = 1 / Float(b - a)
                return v.map { $0 * scale }
            }
        }

        // Only bins up to what the tuning estimate (2 kHz) and the pitch range
        // (+1 semitone of tuning slack) read are kept — ~750 of 4096 for the
        // harmony, ~80 for the bass.
        let binHz = rate / Double(stftN)
        func bins(upToMidi m: Int) -> Int { Int(440 * pow(2, Double(m + 1 - 69) / 12) / binHz) + 3 }

        // 4. Harmony → chroma per beat; the signal is released afterwards.
        let harmBins = min(stftN / 2, max(Int(tuningMaxHz / binHz) + 3, bins(upToMidi: harmMidi.upperBound)))
        let harmLoud = loudness(harmonic)
        let (hm, hFrames) = stftMag(harmonic, n: stftN, hop: stftHop, keepBins: harmBins)
        harmonic = []
        guard hFrames > 0 else { return none }
        guard !Task.isCancelled else { return nil }
        let tuning = estimateTuning(mag: hm, frames: hFrames, bins: harmBins, n: stftN, rate: rate)
        let hBeats = perBeat(chroma(semitoneSpectrum(mag: hm, frames: hFrames, bins: harmBins, n: stftN,
                                                     rate: rate, midi: harmMidi, tuningCents: tuning),
                                    frames: hFrames, midi: harmMidi), frames: hFrames)
        guard !Task.isCancelled else { return nil }

        // 5. Bass → chroma per beat.
        if bass == nil {
            guard let (b, _) = TempoDetector.readMono(bassURL) else { return nil }
            bass = b
        }
        guard let bassSignal = bass else { return nil }
        bass = nil
        let bassLoud = loudness(bassSignal)
        let bassBins = min(stftN / 2, bins(upToMidi: bassMidi.upperBound))
        let (bm, bFrames) = stftMag(bassSignal, n: stftN, hop: stftHop, keepBins: bassBins)
        guard bFrames > 0 else { return none }
        guard !Task.isCancelled else { return nil }
        let bBeats = perBeat(chroma(semitoneSpectrum(mag: bm, frames: bFrames, bins: bassBins, n: stftN,
                                                     rate: rate, midi: bassMidi, tuningCents: tuning),
                                    frames: bFrames, midi: bassMidi), frames: bFrames)
        guard !Task.isCancelled else { return nil }

        return decide(hBeats: hBeats, bBeats: bBeats, loudness: zip(harmLoud, bassLoud).map { max($0, $1) },
                      bounds: bounds)
    }

    private static func add(_ acc: inout [Float], _ x: [Float]) {
        if acc.isEmpty { acc = x; return }
        let n = min(acc.count, x.count)
        if acc.count > n { acc.removeLast(acc.count - n) }
        vDSP_vadd(acc, 1, x, 1, &acc, 1, vDSP_Length(n))
    }

    // MARK: - Decision

    /// Per-beat chroma and loudness → chords (key, scores, Viterbi).
    private static func decide(hBeats: [[Float]], bBeats: [[Float]], loudness rms: [Float],
                               bounds: [Double]) -> ChordTrack {
        let beats = bounds.count - 1
        let loudest = rms.max() ?? 0
        guard loudest > 0 else { return ChordTrack(version: version, key: 0, chords: []) }

        // Key from the whole song's chroma.
        var total = [Float](repeating: 0, count: 12)
        for i in 0..<beats { for k in 0..<12 { total[k] += hBeats[i][k] + bBeats[i][k] } }
        let key = estimateKey(total)
        let inKey = diatonic(key: key)

        // Scores.
        let templates = (0..<24).map(template)
        var score = [[Float]](repeating: [Float](repeating: 0, count: 25), count: beats)
        for i in 0..<beats {
            let bsum = bBeats[i].reduce(0, +)
            let bp = bsum > 0 ? bBeats[i].map { $0 / bsum } : [Float](repeating: 1 / 12, count: 12)
            for c in 0..<24 {
                let notes = chordNotes(c)
                var s = pearson(hBeats[i], templates[c])
                let onChord = bp[notes[0]] + bassInversion * (bp[notes[1]] + bp[notes[2]])
                s += bassWeight * (onChord - (1 + 2 * bassInversion) / 12)
                if inKey.contains(c) { s += keyBonus }
                score[i][c] = s
            }
            let quiet = 20 * log10(max(rms[i], 1e-9) / loudest) < silenceDb
            score[i][noChord] = quiet ? 10 : noChordScore
        }

        // Viterbi: staying is free, changing costs switchPenalty.
        var acc = score[0]
        var back = [[Int]](repeating: [Int](repeating: 0, count: 25), count: beats)
        for i in 1..<beats {
            let bestPrev = acc.indices.max { acc[$0] < acc[$1] }!
            let switchFrom = acc[bestPrev] - switchPenalty
            var next = [Float](repeating: 0, count: 25)
            for c in 0..<25 {
                if acc[c] >= switchFrom { next[c] = acc[c]; back[i][c] = c }
                else { next[c] = switchFrom; back[i][c] = bestPrev }
                next[c] += score[i][c]
            }
            acc = next
        }
        var path = [Int](repeating: 0, count: beats)
        path[beats - 1] = acc.indices.max { acc[$0] < acc[$1] }!
        for i in stride(from: beats - 1, to: 0, by: -1) { path[i - 1] = back[i][path[i]] }

        var segments: [ChordTrack.Segment] = []
        for i in 0..<beats {
            let c = path[i]
            if let last = segments.last, (last.root ?? -1) == (c == noChord ? -1 : c % 12),
               last.minor == (c >= 12 && c < 24) {
                segments[segments.count - 1].end = bounds[i + 1]
            } else {
                segments.append(.init(start: bounds[i], end: bounds[i + 1],
                                      root: c == noChord ? nil : c % 12, minor: c >= 12 && c < 24))
            }
        }
        return ChordTrack(version: version, key: key, chords: segments)
    }

    // MARK: - Chords and key

    /// 0…11 major, 12…23 minor: root, third, fifth.
    private static func chordNotes(_ c: Int) -> [Int] {
        let r = c % 12
        return [r, (r + (c >= 12 ? 3 : 4)) % 12, (r + 7) % 12]
    }

    /// Chord template with overtones: note n also feeds the pitch classes of its
    /// harmonics (h·f → +12·log2 h semitones).
    private static func template(_ c: Int) -> [Float] {
        var t = [Float](repeating: 0, count: 12)
        for n in chordNotes(c) {
            for h in 1...harmonics {
                let pc = (n + Int((12 * log2(Double(h))).rounded())) % 12
                t[pc] += pow(harmonicDecay, Float(h - 1))
            }
        }
        return t
    }

    private static func pearson(_ a: [Float], _ b: [Float]) -> Float {
        var ma: Float = 0, mb: Float = 0
        vDSP_meanv(a, 1, &ma, 12)
        vDSP_meanv(b, 1, &mb, 12)
        var num: Float = 0, da: Float = 0, db: Float = 0
        for i in 0..<12 {
            let x = a[i] - ma, y = b[i] - mb
            num += x * y; da += x * x; db += y * y
        }
        return da > 0 && db > 0 ? num / (da * db).squareRoot() : 0
    }

    private static let kkMajor: [Float] = [6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88]
    private static let kkMinor: [Float] = [6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17]

    /// 0…11 major, 12…23 minor (Krumhansl–Kessler profile correlation).
    private static func estimateKey(_ total: [Float]) -> Int {
        var best = 0, bestR: Float = -2
        for k in 0..<24 {
            let profile = k < 12 ? kkMajor : kkMinor
            let rotated = (0..<12).map { profile[($0 - k % 12 + 12) % 12] }
            let r = pearson(total, rotated)
            if r > bestR { bestR = r; best = k }
        }
        return best
    }

    /// The key's diatonic major/minor chords (+ major V in minor — harmonic minor).
    private static func diatonic(key: Int) -> Set<Int> {
        let tonic = key < 12 ? key : (key % 12 + 3) % 12   // relative major
        var s = Set([0, 5, 7].map { (tonic + $0) % 12 } + [2, 4, 9].map { (tonic + $0) % 12 + 12 })
        if key >= 12 { s.insert((key % 12 + 7) % 12) }
        return s
    }

    // MARK: - Beats (Ellis 2007: DP over the onset envelope)

    private static func trackBeats(env: [Float], period: Double, tightness: Double = 100) -> [Int] {
        let n = env.count
        guard n > 0, period > 2 else { return [] }
        var mean: Float = 0, sd: Float = 0
        vDSP_normalize(env, 1, nil, 1, &mean, &sd, vDSP_Length(n))
        let local = env.map { Double(sd > 0 ? $0 / sd : 0) }
        // Transition cost depends only on the gap: precompute it.
        let lo = max(1, Int((period / 2).rounded())), hi = Int((period * 2).rounded())
        let cost = (0...hi).map { gap -> Double in
            guard gap >= lo else { return .infinity }
            let r = log(Double(gap) / period)
            return tightness * r * r
        }
        var cum = [Double](repeating: 0, count: n)
        var back = [Int](repeating: -1, count: n)
        for t in 0..<n {
            var best = -Double.infinity, arg = -1
            if t >= lo {
                for prev in max(0, t - hi)...(t - lo) {
                    let s = cum[prev] - cost[t - prev]
                    if s > best { best = s; arg = prev }
                }
            }
            cum[t] = local[t] + (arg >= 0 ? best : 0)
            back[t] = arg
        }
        let tail = max(0, n - Int(period.rounded()))
        var t = (tail..<n).max { cum[$0] < cum[$1] } ?? n - 1
        var beats: [Int] = []
        while t >= 0 { beats.append(t); t = back[t] }
        return beats.reversed()
    }

    // MARK: - Spectrum

    /// |STFT| (Hann, centred: frame f covers samples f·hop ± n/2, zeros outside
    /// the signal) → [frames × keepBins], the lowest `keepBins` of the n/2 bins.
    /// Edge frames are zero-padded in a frame-sized buffer, not by copying the
    /// whole signal.
    private static func stftMag(_ x: [Float], n: Int, hop: Int, keepBins: Int) -> (mag: [Float], frames: Int) {
        let bins = n / 2, log2n = vDSP_Length(log2(Double(n)))
        let frames = x.count / hop + 1
        guard frames > 0, let setup = vDSP_create_fftsetup(log2n, FFTRadix(kFFTRadix2)) else { return ([], 0) }
        defer { vDSP_destroy_fftsetup(setup) }
        var window = [Float](repeating: 0, count: n)
        vDSP_hann_window(&window, vDSP_Length(n), Int32(vDSP_HANN_NORM))
        var out = [Float](repeating: 0, count: frames * keepBins)
        var windowed = [Float](repeating: 0, count: n)
        var edge = [Float](repeating: 0, count: n)
        var re = [Float](repeating: 0, count: bins), im = [Float](repeating: 0, count: bins)
        x.withUnsafeBufferPointer { xp in
            re.withUnsafeMutableBufferPointer { rp in
                im.withUnsafeMutableBufferPointer { ip in
                    out.withUnsafeMutableBufferPointer { op in
                        var split = DSPSplitComplex(realp: rp.baseAddress!, imagp: ip.baseAddress!)
                        for f in 0..<frames {
                            let start = f * hop - n / 2
                            if start >= 0 && start + n <= x.count {
                                vDSP_vmul(xp.baseAddress! + start, 1, window, 1, &windowed, 1, vDSP_Length(n))
                            } else {
                                // Edge frame: the part inside the signal, zeros around it.
                                let lo = max(0, start), hi = min(x.count, start + n)
                                for i in 0..<n { edge[i] = 0 }
                                if hi > lo {
                                    for i in lo..<hi { edge[i - start] = xp[i] }
                                }
                                vDSP_vmul(edge, 1, window, 1, &windowed, 1, vDSP_Length(n))
                            }
                            windowed.withUnsafeBufferPointer { wp in
                                wp.baseAddress!.withMemoryRebound(to: DSPComplex.self, capacity: bins) {
                                    vDSP_ctoz($0, 2, &split, 1, vDSP_Length(bins))
                                }
                            }
                            vDSP_fft_zrip(setup, &split, 1, log2n, FFTDirection(FFT_FORWARD))
                            ip[0] = 0   // packed Nyquist
                            vDSP_zvabs(&split, 1, op.baseAddress! + f * keepBins, 1, vDSP_Length(keepBins))
                        }
                    }
                }
            }
        }
        return (out, frames)
    }

    /// Recording's tuning in cents (−50…50): circular mean of the peaks' offset
    /// from the nearest semitone, weighted by magnitude.
    /// `bins`: row length of `mag` (stftMag's keepBins).
    private static func estimateTuning(mag: [Float], frames: Int, bins: Int, n: Int, rate: Double) -> Double {
        let binHz = rate / Double(n)
        let lo = max(1, Int(100 / binHz)), hi = min(n / 2 - 2, bins - 2, Int(tuningMaxHz / binHz))
        guard hi > lo else { return 0 }
        var sx = 0.0, sy = 0.0
        mag.withUnsafeBufferPointer { m in
            for f in 0..<frames {
                let row = f * bins
                var peak: Float = 0
                vDSP_maxv(m.baseAddress! + row + lo, 1, &peak, vDSP_Length(hi - lo))
                guard peak > 0 else { continue }
                let thr = peak * 0.1
                for k in lo..<hi {
                    let a = m[row + k - 1], b = m[row + k], c = m[row + k + 1]
                    guard b > thr, b > a, b >= c else { continue }
                    let den = a - 2 * b + c
                    let dk = den != 0 ? Double(0.5 * (a - c) / den) : 0
                    let midi = 69 + 12 * log2((Double(k) + dk) * binHz / 440)
                    let angle = 2 * Double.pi * (midi - midi.rounded())
                    sx += Double(b) * cos(angle)
                    sy += Double(b) * sin(angle)
                }
            }
        }
        return sx == 0 && sy == 0 ? 0 : atan2(sy, sx) / (2 * .pi) * 100
    }

    /// Semitone spectrum [frames × pitches]: max of the bins nearest to pitch p,
    /// and the value interpolated at its exact frequency (low pitches are narrower
    /// than a bin).
    private static func semitoneSpectrum(mag: [Float], frames: Int, bins: Int, n: Int, rate: Double,
                                         midi: ClosedRange<Int>, tuningCents: Double) -> [Float] {
        let binHz = rate / Double(n)
        let pitches = midi.count
        let ranges: [(lo: Int, hi: Int, center: Double)] = midi.map { p in
            let fc = 440 * pow(2, (Double(p) - 69 + tuningCents / 100) / 12)
            let fl = fc * pow(2, -0.5 / 12), fh = fc * pow(2, 0.5 / 12)
            return (max(1, Int((fl / binHz).rounded(.up))), min(bins - 1, Int((fh / binHz).rounded(.down))),
                    fc / binHz)
        }
        var out = [Float](repeating: 0, count: frames * pitches)
        mag.withUnsafeBufferPointer { m in
            for f in 0..<frames {
                let row = f * bins
                for (i, r) in ranges.enumerated() {
                    let k0 = Int(r.center), t = Float(r.center - Double(k0))
                    var v: Float = k0 + 1 < bins ? m[row + k0] * (1 - t) + m[row + k0 + 1] * t : 0
                    if r.lo <= r.hi { for k in r.lo...r.hi where m[row + k] > v { v = m[row + k] } }
                    out[f * pitches + i] = v
                }
            }
        }
        return out
    }

    /// Semitone spectrum → chroma [frames × 12]: log compression (relative to the
    /// song's maximum), minus the local ±6-semitone mean, positive part, folded.
    private static func chroma(_ semi: [Float], frames: Int, midi: ClosedRange<Int>) -> [Float] {
        let pitches = midi.count
        var s = semi
        var mx: Float = 0
        vDSP_maxv(s, 1, &mx, vDSP_Length(s.count))
        var out = [Float](repeating: 0, count: frames * 12)
        guard mx > 0 else { return out }
        var scale = 1000 / mx, one: Float = 1, count = Int32(s.count)
        vDSP_vsmsa(s, 1, &scale, &one, &s, 1, vDSP_Length(s.count))
        vvlogf(&s, s, &count)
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
}
