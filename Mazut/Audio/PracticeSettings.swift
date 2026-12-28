//
//  PracticeSettings.swift
//  Mazut
//
//  Per-song practice settings — playback speed, tempo and the A–B loop.
//  The loop is saved and restored wherever the song is opened from, but always
//  restored switched off — it repeats only once the user turns it on, so a
//  practice loop never traps playlist playback.
//  Stored as practice.json inside the song's cache folder
//  (<Application Support>/MazutStems/<hash>/), so it follows the song's
//  content hash and is deleted together with the song.
//

import Foundation

nonisolated struct PracticeSettings: Codable, Equatable {
    /// Playback speed (1 = original). Optional for forward-compatible JSON.
    var rate: Float?
    /// Tempo found by TempoDetector (computed once per song, then cached here).
    var detectedBPM: Double?
    /// Metronome tempo the user chose for this song (nil = use detectedBPM).
    var bpm: Int?
    /// TempoDetector.version that produced detectedBPM — set even when nothing
    /// was found, so a song without a detectable tempo isn't re-analysed on
    /// every open; a newer detector version recomputes.
    var tempoVersion: Int?
    /// The A–B loop. Its own key ("abLoop"): stray top-level loopStart/loopEnd
    /// left by an older build are ignored, so they never come back as a loop.
    var abLoop: SavedLoop?

    struct SavedLoop: Codable, Equatable {
        /// A in seconds.
        var start: Double
        /// B in seconds (nil = "Set A" pressed, B not yet).
        var end: Double?
        /// Whether the loop was repeating (nil = off). Still written, but iOS
        /// ignores it on restore (a loop always comes back off).
        var enabled: Bool?
    }

    var isEmpty: Bool {
        (rate ?? 1) == 1 && detectedBPM == nil && bpm == nil && tempoVersion == nil
            && abLoop == nil
    }
}

nonisolated enum PracticeStore {

    /// nil if the song's folder is gone (song deleted) — never recreate it,
    /// or an orphan folder holding only practice.json would be left behind.
    private static func fileURL(for songID: String) -> URL? {
        StemCache.existingDirectory(for: songID)?.appendingPathComponent("practice.json")
    }

    static func load(songID: String) -> PracticeSettings {
        fileURL(for: songID).flatMap { UserFile.read(PracticeSettings.self, from: $0) } ?? PracticeSettings()
    }

    static func save(_ settings: PracticeSettings, songID: String) {
        guard let url = fileURL(for: songID) else { return }
        if settings.isEmpty {
            UserFile.remove(url)
        } else {
            UserFile.write(settings, to: url)
        }
    }
}
