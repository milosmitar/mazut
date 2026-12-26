//
//  SongInbox.swift
//  Mazut
//
//  Files sent to the app from outside ("Open in Mazut" in the share sheet).
//  They can arrive before ContentView exists (first launch, behind the intro),
//  so they wait here until it takes them.
//

import Foundation
import CoreTransferable
import UniformTypeIdentifiers

@Observable
final class SongInbox {
    static let shared = SongInbox()

    private(set) var urls: [URL] = []

    func add(_ url: URL) {
        guard url.isFileURL else { return }
        urls.append(url)
    }

    func takeAll() -> [URL] {
        defer { urls = [] }
        return urls
    }
}

/// A video picked from the photo library, to be imported as a song. Copied out of
/// the picker's temporary location (gone once the import returns) under its own
/// name, which becomes the song's name.
nonisolated struct PickedSongVideo: Transferable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(contentType: .movie) { video in
            SentTransferredFile(video.url)
        } importing: { received in
            Self(url: try ImportFiles.copy(received.file))
        }
    }
}

/// Copies of the songs waiting to be separated, each in a folder of its own. Kept
/// in Application Support rather than tmp: iOS may kill the app while it is away,
/// and the next launch picks the queue up from here.
nonisolated enum ImportFiles {

    private static var root: URL {
        URL.applicationSupportDirectory.appendingPathComponent("MazutImports", isDirectory: true)
    }

    static func copy(_ url: URL) throws -> URL {
        let needsScope = url.startAccessingSecurityScopedResource()
        defer { if needsScope { url.stopAccessingSecurityScopedResource() } }
        let fm = FileManager.default
        try fm.createDirectory(at: root, withIntermediateDirectories: true)
        var folder = root
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? folder.setResourceValues(values)
        // The name starts with the time, so sorting gives the queue's order back.
        let order = String(format: "%015.0f", Date().timeIntervalSince1970 * 1000)
        let dir = root.appendingPathComponent("\(order)-\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        let dest = dir.appendingPathComponent(url.lastPathComponent)
        do {
            // Under a hidden name first: a half-made copy is not a song to resume.
            let partial = dir.appendingPathComponent(".partial")
            try fm.copyItem(at: url, to: partial)
            try fm.moveItem(at: partial, to: dest)
        } catch {
            try? fm.removeItem(at: dir)
            throw error
        }
        return dest
    }

    /// Delete a copy made by `copy`.
    static func discard(_ copy: URL) {
        try? FileManager.default.removeItem(at: copy.deletingLastPathComponent())
    }

    // MARK: Picking up after the app was killed

    /// Marks the song being separated. If the app dies on it in the foreground, the
    /// song itself is the likely cause — resuming it would crash every launch.
    private static func attemptMarker(_ copy: URL) -> URL {
        copy.deletingLastPathComponent().appendingPathComponent(".attempt")
    }

    static func beginAttempt(_ copy: URL) {
        try? Data().write(to: attemptMarker(copy))
    }

    /// The app went to the background: being killed from here on isn't the song's fault.
    static func clearAttempts() {
        for dir in folders() {
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(".attempt"))
        }
    }

    /// Songs left from the previous run, in order, and the names of those given up
    /// on (deleted here).
    static func leftovers() -> (songs: [URL], failed: [String]) {
        let fm = FileManager.default
        var songs: [URL] = []
        var failed: [String] = []
        for dir in folders() {
            guard let copy = try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil,
                                                         options: .skipsHiddenFiles).first else {
                try? fm.removeItem(at: dir)
                continue
            }
            if fm.fileExists(atPath: attemptMarker(copy).path) {
                failed.append(copy.deletingPathExtension().lastPathComponent)
                discard(copy)
            } else {
                songs.append(copy)
            }
        }
        return (songs, failed)
    }

    private static func folders() -> [URL] {
        ((try? FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)) ?? [])
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
    }

    /// The system puts files opened from other apps in Documents/Inbox and leaves
    /// deleting them to us. Any other URL is the user's own file: not touched.
    static func discardIfInbox(_ url: URL) {
        let inbox = URL.documentsDirectory.appendingPathComponent("Inbox", isDirectory: true)
        guard url.deletingLastPathComponent().resolvingSymlinksInPath().path
                == inbox.resolvingSymlinksInPath().path else { return }
        try? FileManager.default.removeItem(at: url)
    }
}
