//
//  StemCache.swift
//  Mazut
//
//  Persistent cache of separated songs. Stems are stored in the Application
//  Support directory, in a subfolder named after the SHA256 hash of the
//  source song's content — so the same song (regardless of name/path) never
//  needs to be separated more than once.
//

import Foundation
import CryptoKit
import AVFoundation
import ImageIO
import UniformTypeIdentifiers

/// A single cached song for display in the library.
nonisolated struct CachedSong: Identifiable {
    let id: String              // key = content hash
    let name: String            // original file name (for display)
    let date: Date               // when it was separated
    let duration: TimeInterval  // song duration (seconds)
    let stems: [StemKind: URL]  // paths to the 6 stem files
    let size: Int64              // disk usage (bytes)
    let artworkURL: URL?         // cover.jpg if the song has embedded artwork, otherwise nil
    /// Artist from meta.json — set by the user, or read from the file's tags at
    /// separation time. Empty = fall back to the "Artist - Title" file name.
    var storedArtist: String = ""

    /// Stored artist if there is one, otherwise the artist from a name of the form
    /// "Artist - Title" (empty if there's no separator either).
    var artist: String {
        if !storedArtist.isEmpty { return storedArtist }
        guard let r = name.range(of: " - ") else { return "" }
        return String(name[..<r.lowerBound]).trimmingCharacters(in: .whitespaces)
    }

    /// Title without the artist (the whole name if there's no separator). With a
    /// stored artist, the "X - " prefix is only dropped when X is that artist —
    /// otherwise it's part of the title (e.g. "01 - Intro" tagged "Foo").
    var title: String {
        guard let r = name.range(of: " - ") else { return name }
        if !storedArtist.isEmpty {
            let prefix = name[..<r.lowerBound].trimmingCharacters(in: .whitespaces)
            guard prefix.caseInsensitiveCompare(storedArtist) == .orderedSame else { return name }
        }
        return String(name[r.upperBound...]).trimmingCharacters(in: .whitespaces)
    }
}

nonisolated enum StemCache {

    /// Format of cached stems (AAC in an .m4a container — ~6× smaller than PCM .wav).
    static let stemExtension = "m4a"

    /// Cache root: <Application Support>/MazutStems/
    private static var root: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let dir = base.appendingPathComponent("MazutStems", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    /// SHA256 of the file's content (hex) — a stable key independent of name/path.
    static func key(for url: URL) throws -> String {
        let needsScope = url.startAccessingSecurityScopedResource()
        defer { if needsScope { url.stopAccessingSecurityScopedResource() } }
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    /// Folder for the given key (creates it if it doesn't exist).
    static func directory(for key: String) -> URL {
        let dir = root.appendingPathComponent(key, isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    /// Folder for the given key only if it already exists (never creates it) —
    /// for side files that must not resurrect a deleted song.
    static func existingDirectory(for key: String) -> URL? {
        let dir = root.appendingPathComponent(key, isDirectory: true)
        var isDir: ObjCBool = false
        return FileManager.default.fileExists(atPath: dir.path, isDirectory: &isDir) && isDir.boolValue
            ? dir : nil
    }

    /// Present while a song is being separated. All six files exist from the first
    /// moment, so without it a run killed half-way would look like a finished song.
    private static func unfinishedMarker(_ dir: URL) -> URL {
        dir.appendingPathComponent(".unfinished")
    }

    static func markUnfinished(key: String) throws {
        try Data().write(to: unfinishedMarker(directory(for: key)))
    }

    static func markFinished(key: String) {
        guard let dir = existingDirectory(for: key) else { return }
        try? FileManager.default.removeItem(at: unfinishedMarker(dir))
    }

    /// Delete what killed separations left behind. Only at launch, before a new
    /// one starts.
    static func removeUnfinished() {
        let fm = FileManager.default
        let dirs = (try? fm.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)) ?? []
        for dir in dirs where fm.fileExists(atPath: unfinishedMarker(dir).path) {
            discardSeparation(key: dir.lastPathComponent)
        }
    }

    /// What the user made for a song, as opposed to what the app can produce again.
    private static func userFiles(in dir: URL) -> [URL] {
        ((try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? [])
            .filter { url in
                ["notes", "chord-edits", "practice"].contains { url.lastPathComponent.hasPrefix($0) }
            }
    }

    /// Throw away an unfinished separation. Normally the whole folder, but if the
    /// song was here before (its stems missing or no longer accepted) and has
    /// notes, loops or corrections, those stay for when it is separated again.
    static func discardSeparation(key: String) {
        guard let dir = existingDirectory(for: key) else { return }
        guard !userFiles(in: dir).isEmpty else { return delete(key: key) }
        for kind in StemKind.allCases {
            for ext in [stemExtension, "wav"] {
                try? FileManager.default.removeItem(at: dir.appendingPathComponent("\(kind.rawValue).\(ext)"))
            }
        }
        try? FileManager.default.removeItem(at: unfinishedMarker(dir))
    }

    /// Map of stems if all 6 files are present, otherwise nil (cache miss).
    /// Looks for .m4a, falling back to .wav (for older caches).
    static func stems(for key: String) -> [StemKind: URL]? {
        let fm = FileManager.default
        let dir = root.appendingPathComponent(key, isDirectory: true)
        guard !fm.fileExists(atPath: unfinishedMarker(dir).path) else { return nil }
        var map: [StemKind: URL] = [:]
        for kind in StemKind.allCases {
            let m4a = dir.appendingPathComponent("\(kind.rawValue).\(stemExtension)")
            let wav = dir.appendingPathComponent("\(kind.rawValue).wav")
            if fm.fileExists(atPath: m4a.path) {
                map[kind] = m4a
            } else if fm.fileExists(atPath: wav.path) {
                map[kind] = wav
            } else {
                return nil
            }
        }
        return map
    }

    /// Path to the song's cached artwork (cover.jpg) if it exists.
    static func artworkURL(for key: String) -> URL? {
        let url = root.appendingPathComponent(key, isDirectory: true).appendingPathComponent("cover.jpg")
        return FileManager.default.fileExists(atPath: url.path) ? url : nil
    }

    /// Extract the embedded artwork from the source song and save it as a small
    /// thumbnail (cover.jpg) in the cache folder. No artwork — nothing is written.
    static func saveArtwork(key: String, from sourceURL: URL) async {
        let dest = directory(for: key).appendingPathComponent("cover.jpg")
        guard !FileManager.default.fileExists(atPath: dest.path) else { return }

        let needsScope = sourceURL.startAccessingSecurityScopedResource()
        defer { if needsScope { sourceURL.stopAccessingSecurityScopedResource() } }

        let asset = AVURLAsset(url: sourceURL)
        guard let metadata = try? await asset.load(.commonMetadata) else { return }
        let items = AVMetadataItem.metadataItems(from: metadata,
                                                 filteredByIdentifier: .commonIdentifierArtwork)
        guard let item = items.first, let data = try? await item.load(.dataValue) else { return }
        writeThumbnail(data: data, to: dest, maxPixel: 240)
    }

    /// Down-sample the image (ImageIO, cross-platform) and write it as JPEG.
    private static func writeThumbnail(data: Data, to dest: URL, maxPixel: Int) {
        guard let src = CGImageSourceCreateWithData(data as CFData, nil) else { return }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixel,
        ]
        guard let thumb = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary),
              let out = CGImageDestinationCreateWithURL(dest as CFURL, UTType.jpeg.identifier as CFString, 1, nil)
        else { return }
        CGImageDestinationAddImage(out, thumb, nil)
        CGImageDestinationFinalize(out)
    }

    /// Read the artist tag from the source song into meta.json (unless one is already
    /// stored, e.g. set by the user). No tag — nothing is written.
    static func saveArtistTag(key: String, from sourceURL: URL) async {
        let needsScope = sourceURL.startAccessingSecurityScopedResource()
        defer { if needsScope { sourceURL.stopAccessingSecurityScopedResource() } }

        let asset = AVURLAsset(url: sourceURL)
        guard let metadata = try? await asset.load(.commonMetadata) else { return }
        let items = AVMetadataItem.metadataItems(from: metadata,
                                                 filteredByIdentifier: .commonIdentifierArtist)
        guard let item = items.first,
              let value = try? await item.load(.stringValue)?
                  .trimmingCharacters(in: .whitespacesAndNewlines),
              !value.isEmpty else { return }
        updateMeta(key: key) { meta in
            if (meta["artist"] ?? "").isEmpty { meta["artist"] = value }
        }
    }

    /// Set (or, with an empty string, clear) the song's artist.
    static func setArtist(key: String, artist: String) {
        let trimmed = artist.trimmingCharacters(in: .whitespacesAndNewlines)
        updateMeta(key: key) { meta in
            meta["artist"] = trimmed.isEmpty ? nil : trimmed
        }
    }

    /// Serialises every meta.json read-modify-write: the separator (background)
    /// and `library()` (main) can touch the same file at once, and without this
    /// the later write drops the other's key (e.g. the artist tag).
    private static let metaLock = NSLock()

    /// Read-modify-write of the song's meta.json; keys not touched by `change` are kept.
    private static func updateMeta(key: String, _ change: (inout [String: String]) -> Void) {
        metaLock.lock()
        defer { metaLock.unlock() }
        let url = directory(for: key).appendingPathComponent("meta.json")
        guard UserFile.canReplace(url) else { return }
        var all = readMeta(url)
        var meta = all.compactMapValues { $0 as? String }
        let before = meta
        change(&meta)
        for key in before.keys where meta[key] == nil { all[key] = nil }
        all.merge(meta) { $1 }   // values of other types (another version's) stay
        if let data = try? JSONSerialization.data(withJSONObject: all) {
            try? data.write(to: url, options: .atomic)
        }
    }

    private static func readMeta(_ url: URL) -> [String: Any] {
        guard let data = try? Data(contentsOf: url) else { return [:] }
        if let meta = try? JSONSerialization.jsonObject(with: data) as? [String: Any] { return meta }
        UserFile.keepAside(data, of: url)
        return [:]
    }

    /// Write metadata (name + date) alongside the cached stems. Merged into an
    /// existing meta.json, so re-separating a song keeps the artist the user set.
    static func saveMeta(key: String, name: String) {
        let date = ISO8601DateFormatter().string(from: Date())
        updateMeta(key: key) { meta in
            meta["name"] = name
            meta["date"] = date
        }
    }

    /// Add an already separated song (a demo). Assembled aside and moved into place
    /// in one step, so an interrupted copy never shows up as a finished song.
    static func install(key: String, stems: [StemKind: URL], name: String, artist: String) throws {
        let fm = FileManager.default
        let staging = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try fm.createDirectory(at: staging, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: staging) }
        for (kind, url) in stems {
            try fm.copyItem(at: url, to: staging.appendingPathComponent("\(kind.rawValue).\(stemExtension)"))
        }
        let meta = ["name": name, "artist": artist, "date": ISO8601DateFormatter().string(from: Date())]
        try JSONSerialization.data(withJSONObject: meta)
            .write(to: staging.appendingPathComponent("meta.json"))
        let dest = root.appendingPathComponent(key, isDirectory: true)
        for file in userFiles(in: dest) {
            try fm.copyItem(at: file, to: staging.appendingPathComponent(file.lastPathComponent))
        }
        try? fm.removeItem(at: dest)   // leftovers of an unfinished separation
        try fm.moveItem(at: staging, to: dest)
    }

    /// All cached songs, newest first.
    static func library() -> [CachedSong] {
        let fm = FileManager.default
        guard let dirs = try? fm.contentsOfDirectory(
            at: root, includingPropertiesForKeys: [.isDirectoryKey]) else { return [] }

        let iso = ISO8601DateFormatter()
        var songs: [CachedSong] = []
        for dir in dirs {
            guard (try? dir.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory == true else { continue }
            let key = dir.lastPathComponent
            guard let stems = stems(for: key) else { continue }   // incomplete folder → skip

            var name = key
            var date = Date.distantPast
            let meta = readMeta(dir.appendingPathComponent("meta.json")).compactMapValues { $0 as? String }
            name = meta["name"] ?? name
            if let d = meta["date"], let parsed = iso.date(from: d) { date = parsed }
            // Duration is computed once and cached in meta.json (reading audio is slow).
            var duration = meta["duration"].flatMap(TimeInterval.init) ?? 0
            if duration == 0, let any = stems[.vocals] ?? stems.values.first {
                duration = audioDuration(of: any)
                let value = String(duration)
                updateMeta(key: key) { $0["duration"] = value }
            }

            songs.append(CachedSong(id: key, name: name, date: date, duration: duration,
                                    stems: stems, size: folderSize(dir),
                                    artworkURL: artworkURL(for: key),
                                    storedArtist: meta["artist"] ?? ""))
        }
        return songs.sorted { $0.date > $1.date }
    }

    /// Audio file duration in seconds (0 if it can't be read).
    private static func audioDuration(of url: URL) -> TimeInterval {
        guard let file = try? AVAudioFile(forReading: url) else { return 0 }
        let sr = file.processingFormat.sampleRate
        return sr > 0 ? Double(file.length) / sr : 0
    }

    /// Total disk usage of the cache (bytes).
    static func totalSize() -> Int64 {
        folderSize(root)
    }

    /// Delete a cached song.
    static func delete(key: String) {
        try? FileManager.default.removeItem(at: root.appendingPathComponent(key, isDirectory: true))
    }

    /// Sum of the sizes of all files in the (sub)folder.
    private static func folderSize(_ dir: URL) -> Int64 {
        guard let en = FileManager.default.enumerator(
            at: dir, includingPropertiesForKeys: [.fileSizeKey]) else { return 0 }
        var total: Int64 = 0
        for case let url as URL in en {
            if let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize {
                total += Int64(size)
            }
        }
        return total
    }
}
