//
//  SongNote.swift
//  Mazut
//
//  Notes the user writes while working a song out by ear: a short guitar/bass tab
//  and free text, tied to a stretch of the song (the A–B loop it was written in),
//  to a point in it, or to the song as a whole.
//  There is no rhythm in the tab — the recording is there to hear it.
//  Stored as notes.json inside the song's cache folder, like practice.json, so
//  they follow the song's content hash and are deleted together with the song.
//

import Foundation

nonisolated enum TabInstrument: String, Codable, CaseIterable, Identifiable {
    case guitar, bass

    var id: String { rawValue }
    var label: String { self == .guitar ? "Guitar" : "Bass" }
    /// String names, low → high (standard tuning). Index = `TabStep.Fret.string`.
    var stringNames: [String] {
        self == .guitar ? ["E", "A", "D", "G", "B", "e"] : ["E", "A", "D", "G"]
    }
}

/// Playing techniques written on a note. Raw values are stored in notes.json.
nonisolated enum TabTechnique: String, Codable, CaseIterable, Identifiable {
    // How the note is reached from the previous one on its string. The direction
    // is not stored: up or down, hammer-on or pull-off follows from the frets.
    case slide, legato
    case vibrato
    case bendHalf, bendFull, bendRelease
    case slideOut
    case palmMute, dead, harmonic, tap, letRing, trill, tremolo

    var id: String { rawValue }

    var label: String {
        switch self {
        case .slide: "Slide"
        case .legato: "Hammer / pull"
        case .vibrato: "Vibrato"
        case .bendHalf: "Bend ½"
        case .bendFull: "Bend full"
        case .bendRelease: "Bend + release"
        case .slideOut: "Slide out"
        case .palmMute: "Palm mute"
        case .dead: "Dead note"
        case .harmonic: "Harmonic"
        case .tap: "Tapping"
        case .letRing: "Let ring"
        case .trill: "Trill"
        case .tremolo: "Tremolo"
        }
    }

    /// As it's shown on its button.
    var symbol: String {
        switch self {
        case .slide: "/"
        case .legato: "h p"
        case .vibrato: "~"
        case .bendHalf: "↑½"
        case .bendFull: "↑1"
        case .bendRelease: "↑↓"
        case .slideOut: "\\"
        case .dead: "x"
        case .harmonic: "<>"
        case .palmMute, .tap, .letRing, .trill, .tremolo: above ?? ""
        }
    }

    /// Written above the staff, not beside the number.
    var above: String? {
        switch self {
        case .palmMute: "PM"
        case .tap: "T"
        case .letRing: "ring"
        case .trill: "tr"
        case .tremolo: "trem"
        default: nil
        }
    }

    /// Techniques that can't be on the same note as this one.
    var excludes: [TabTechnique] {
        let groups: [[TabTechnique]] = [[.slide, .legato], [.bendHalf, .bendFull, .bendRelease],
                                        [.dead, .harmonic]]
        return groups.first { $0.contains(self) }?.filter { $0 != self } ?? []
    }
}

/// One column of the tab: the frets played together, or (no frets) a bar line.
nonisolated struct TabStep: Codable, Hashable {
    struct Fret: Codable, Hashable {
        /// 0 = the lowest string.
        var string: Int
        var fret: Int
        /// nil, never empty (also: notes written before techniques existed).
        var techniques: [TabTechnique]?

        func has(_ t: TabTechnique) -> Bool { techniques?.contains(t) ?? false }

        mutating func set(_ t: TabTechnique, _ on: Bool) {
            var all = (techniques ?? []).filter { $0 != t && !(on && t.excludes.contains($0)) }
            if on { all.append(t) }
            techniques = all.isEmpty ? nil : all
        }
    }

    var frets: [Fret] = []

    var isBar: Bool { frets.isEmpty }

    func fret(on string: Int) -> Int? { frets.first { $0.string == string }?.fret }
}

nonisolated struct SongNote: Codable, Hashable, Identifiable {
    var id = UUID()
    /// Where in the song it belongs (seconds). `start` nil = the whole song;
    /// `end` nil = a point, not a stretch.
    var start: Double?
    var end: Double?
    var instrument: TabInstrument
    var steps: [TabStep] = []
    var text = ""

    var isEmpty: Bool {
        steps.isEmpty && text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// One line for the timeline: the text's first line, else the first frets.
    var title: String {
        let line = text.split(whereSeparator: \.isNewline)
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .first { !$0.isEmpty }
        if let line { return line }
        return steps.filter { !$0.isBar }.prefix(8)
            .map { step in step.frets.map { String($0.fret) }.joined(separator: "/") }
            .joined(separator: " ")
    }

    /// Every note is on a string the instrument has — the views index by it.
    var isValid: Bool {
        steps.allSatisfy { $0.frets.allSatisfy { instrument.stringNames.indices.contains($0.string) } }
    }

    /// Whether the tab written so far fits on `other`'s strings.
    func fits(_ other: TabInstrument) -> Bool {
        steps.allSatisfy { $0.frets.allSatisfy { $0.string < other.stringNames.count } }
    }

    /// The sign before a note reached by a slide or hammer-on/pull-off: "/" "\\"
    /// "h" "p", from the previous note on the same string (none → slid into from
    /// below, or hammered from nowhere).
    func linkSign(column: Int, string: Int) -> String? {
        guard steps.indices.contains(column),
              let note = steps[column].frets.first(where: { $0.string == string }),
              note.has(.slide) || note.has(.legato) else { return nil }
        let previous = steps[..<column].last { $0.fret(on: string) != nil }?.fret(on: string)
        let down = previous.map { $0 > note.fret } ?? false
        return note.has(.slide) ? (down ? "\\" : "/") : (down ? "p" : "h")
    }

    // MARK: Techniques — on the column's note on `string`, or all of them (nil).

    func has(_ t: TabTechnique, column: Int, string: Int?) -> Bool {
        guard steps.indices.contains(column) else { return false }
        let notes = steps[column].frets.filter { string == nil || $0.string == string }
        return !notes.isEmpty && notes.allSatisfy { $0.has(t) }
    }

    mutating func toggle(_ t: TabTechnique, column: Int, string: Int?) {
        guard steps.indices.contains(column) else { return }
        let on = !has(t, column: column, string: string)
        for i in steps[column].frets.indices
        where string == nil || steps[column].frets[i].string == string {
            steps[column].frets[i].set(t, on)
        }
    }

    // MARK: Editing — `cursor` is the selected column, -1 = before the first one.
    // Each returns the new cursor.

    /// Write a note in a new column after the cursor.
    mutating func insert(fret: Int, string: Int, after cursor: Int) -> Int {
        insert(TabStep(frets: [.init(string: string, fret: fret)]), after: cursor)
    }

    mutating func insertBar(after cursor: Int) -> Int {
        insert(TabStep(), after: cursor)
    }

    private mutating func insert(_ step: TabStep, after cursor: Int) -> Int {
        let at = min(max(cursor + 1, 0), steps.count)
        steps.insert(step, at: at)
        return at
    }

    /// Chord writing: put the note into the selected column (replacing that
    /// string's fret; the same fret again takes it out). On a bar line, or with
    /// nothing selected, it starts a new column.
    mutating func toggle(fret: Int, string: Int, at cursor: Int) -> Int {
        guard steps.indices.contains(cursor), !steps[cursor].isBar else {
            return insert(fret: fret, string: string, after: cursor)
        }
        if let i = steps[cursor].frets.firstIndex(where: { $0.string == string }) {
            if steps[cursor].frets[i].fret == fret {
                steps[cursor].frets.remove(at: i)
            } else {
                steps[cursor].frets[i].fret = fret   // a correction keeps the techniques
            }
        } else {
            steps[cursor].frets.append(.init(string: string, fret: fret))
            steps[cursor].frets.sort { $0.string < $1.string }
        }
        // An empty column would read as a bar line.
        return steps[cursor].frets.isEmpty ? delete(at: cursor) : cursor
    }

    /// Remove the selected column; the one before it becomes selected (-1 if there's
    /// none), so what's written next lands where the deleted column was.
    mutating func delete(at cursor: Int) -> Int {
        guard steps.indices.contains(cursor) else { return cursor }
        steps.remove(at: cursor)
        return cursor - 1
    }
}

nonisolated enum SongNoteStore {
    private static let fileName = "notes.json"

    struct Loaded {
        var notes: [SongNote] = []
        /// Some notes couldn't be read; the file as it was is kept beside notes.json.
        /// Stays true on every load until `acknowledgeLost` — a song can be opened
        /// many times before its notes are.
        var lostSome = false
        /// False: the file is there but can't be read or set aside, so nothing may
        /// be written over it.
        var writable = true
    }

    /// Decodes each note on its own, so one bad note doesn't take the others along.
    private struct Lossy: Decodable {
        let note: SongNote?
        init(from decoder: Decoder) {
            note = (try? SongNote(from: decoder)).flatMap { $0.isValid ? $0 : nil }
        }
    }

    private static let unreadablePrefix = "notes-unreadable-"

    private static func unreadableFiles(in dir: URL) -> [URL] {
        ((try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.lastPathComponent.hasPrefix(unreadablePrefix) }
    }

    /// The user has seen the warning: keep the files, under a name that no longer warns.
    static func acknowledgeLost(songID: String) {
        guard let dir = StemCache.existingDirectory(for: songID) else { return }
        for url in unreadableFiles(in: dir) {
            let kept = url.lastPathComponent.replacingOccurrences(of: unreadablePrefix, with: "notes-kept-")
            try? FileManager.default.moveItem(at: url, to: dir.appendingPathComponent(kept))
        }
    }

    static func load(songID: String) -> Loaded {
        guard let dir = StemCache.existingDirectory(for: songID) else { return Loaded() }
        let url = dir.appendingPathComponent(fileName)
        let lostBefore = !unreadableFiles(in: dir).isEmpty
        guard FileManager.default.fileExists(atPath: url.path) else { return Loaded(lostSome: lostBefore) }
        guard let data = try? Data(contentsOf: url) else { return Loaded(lostSome: true, writable: false) }
        let entries = try? JSONDecoder().decode([Lossy].self, from: data)
        let notes = entries?.compactMap(\.note) ?? []
        if let entries, notes.count == entries.count {
            return Loaded(notes: notes, lostSome: lostBefore)
        }
        // These were typed by hand: keep the original before anything is written
        // over it, then store what could be read (so this happens once).
        let aside = dir.appendingPathComponent("\(unreadablePrefix)\(Int(Date().timeIntervalSince1970)).json")
        guard (try? data.write(to: aside, options: .atomic)) != nil else {
            return Loaded(notes: notes, lostSome: true, writable: false)
        }
        _ = save(notes, songID: songID)
        return Loaded(notes: notes, lostSome: true)
    }

    /// False if nothing was written (disk full, or the song was deleted).
    static func save(_ notes: [SongNote], songID: String) -> Bool {
        // Never recreate a deleted song's folder.
        guard let dir = StemCache.existingDirectory(for: songID) else { return false }
        let url = dir.appendingPathComponent(fileName)
        do {
            if notes.isEmpty {
                if FileManager.default.fileExists(atPath: url.path) {
                    try FileManager.default.removeItem(at: url)
                }
            } else {
                try JSONEncoder().encode(notes).write(to: url, options: .atomic)
            }
            return true
        } catch {
            return false
        }
    }
}
