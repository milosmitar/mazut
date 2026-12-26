//
//  LearningLibrary.swift
//  Mazut
//
//  Model and on-disk storage for the Learning tab: user-created, nestable
//  folders holding items — local videos, photos, and documents copied into
//  the app's storage, or YouTube links referenced by video ID. Stored as
//  JSON + media files under <Application Support>/MazutLearning/. Copied to and
//  from iCloud only when the user asks (`LearningCloudSync`). Separate from the
//  stem cache.
//

import Foundation
import Observation
import os
import AVFoundation
import ImageIO
import QuickLookThumbnailing
import UniformTypeIdentifiers

/// Where an item's file comes from.
nonisolated enum ClipSource: Codable, Hashable {
    case video(ext: String)      // file at LearningStore.mediaURL(for:)
    case image(ext: String)
    case document(ext: String)
    case youtube(videoID: String)
}

nonisolated enum LearningItemKind {
    case video, image, document, youtube
}

/// A single item inside a folder (video, photo, document, or YouTube link).
nonisolated struct LearningClip: Identifiable, Codable, Hashable {
    var id: String = UUID().uuidString
    var title: String
    var source: ClipSource
    var dateAdded: Date = Date()

    var kind: LearningItemKind {
        switch source {
        case .video: return .video
        case .image: return .image
        case .document: return .document
        case .youtube: return .youtube
        }
    }
}

/// A folder grouping related items and, recursively, more folders
/// (e.g. "Scale lesson" containing a "Warm-ups" subfolder).
nonisolated struct LearningFolder: Identifiable, Codable, Hashable {
    var id: String = UUID().uuidString
    var name: String
    var subfolders: [LearningFolder] = []
    var clips: [LearningClip] = []
    /// IDs of folders/items deleted anywhere in the tree (tombstones). Only used
    /// on the root, so merging an iCloud conflict version doesn't bring back
    /// items another device deleted (whose media files are already gone).
    var deletedIDs: Set<String> = []

    init(id: String = UUID().uuidString, name: String,
         subfolders: [LearningFolder] = [], clips: [LearningClip] = []) {
        self.id = id
        self.name = name
        self.subfolders = subfolders
        self.clips = clips
    }

    private enum CodingKeys: String, CodingKey { case id, name, subfolders, clips, deletedIDs }

    // Hand-written so indexes saved before `deletedIDs` existed still decode
    // (a decode failure moves folders.json aside).
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        name = try c.decode(String.self, forKey: .name)
        subfolders = try c.decodeIfPresent([LearningFolder].self, forKey: .subfolders) ?? []
        clips = try c.decodeIfPresent([LearningClip].self, forKey: .clips) ?? []
        deletedIDs = try c.decodeIfPresent(Set<String>.self, forKey: .deletedIDs) ?? []
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(id, forKey: .id)
        try c.encode(name, forKey: .name)
        try c.encode(subfolders, forKey: .subfolders)
        try c.encode(clips, forKey: .clips)
        if !deletedIDs.isEmpty { try c.encode(deletedIDs, forKey: .deletedIDs) }
    }

    /// IDs of this folder, its items and everything below it.
    var allIDs: [String] {
        [id] + clips.map(\.id) + subfolders.flatMap(\.allIDs)
    }
}

nonisolated enum LearningStore {

    // MARK: - Location

    /// Must match the container registered under Signing & Capabilities → iCloud.
    static let iCloudContainerID = "iCloud.com.tarmi.Mazut"

    private struct State {
        var prepared = false
        var saveCount = 0
        /// Directories already created this launch — `root` and `mediaDirectory`
        /// are read per thumbnail row, and a createDirectory call per read is a
        /// filesystem round trip for nothing.
        var createdDirectories: Set<String> = []
    }

    private static let state = OSAllocatedUnfairLock(initialState: State())

    /// Serial queue for all index I/O and the (blocking) sync, so they never run
    /// on the main thread and stay ordered.
    private static let io = DispatchQueue(label: "com.tarmi.Mazut.learning-io", qos: .userInitiated)

    /// <Application Support>/MazutLearning/
    private static var root: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return ensureDirectory(base.appendingPathComponent("MazutLearning", isDirectory: true))
    }

    private static func ensureDirectory(_ dir: URL) -> URL {
        let isNew = state.withLock { $0.createdDirectories.insert(dir.path).inserted }
        if isNew { try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true) }
        return dir
    }

    private static var indexURL: URL { root.appendingPathComponent("folders.json") }

    /// Local files and generated thumbnails.
    static var mediaDirectory: URL {
        ensureDirectory(root.appendingPathComponent("Media", isDirectory: true))
    }

    /// The id of the implicit top-level folder — never shown as a row, just the
    /// container for whatever lives at the root of the Learning tab.
    static let rootID = "root"

    // MARK: - iCloud (on request only)

    private static let restoredKey = "learningAutomaticSyncUndone"

    /// nil when signed out of iCloud or when it is switched off for the app. Blocks.
    private static func container() -> URL? {
        guard FileManager.default.ubiquityIdentityToken != nil else { return nil }
        return FileManager.default.url(forUbiquityContainerIdentifier: iCloudContainerID)
    }

    /// Not "MazutLearning": that folder belongs to the short-lived automatic sync.
    private static func cloudRoot() throws -> URL {
        guard let container = container() else { throw LearningCloudSync.SyncError.noICloud }
        return container.appendingPathComponent("MazutLearningSync", isDirectory: true)
    }

    private static func onIOQueue<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { cont in
            io.async { cont.resume(with: Result { try work() }) }
        }
    }

    static func sync(progress: @escaping @Sendable (Int, Int) -> Void) async throws -> LearningCloudSync.Summary {
        try await onIOQueue { try LearningCloudSync.run(local: root, cloud: cloudRoot(), progress: progress) }
    }

    static func syncStatus() async throws -> LearningCloudSync.Status {
        try await onIOQueue { try LearningCloudSync.status(local: root, cloud: cloudRoot()) }
    }

    /// Runs before every `load()`: brings back a library the automatic sync moved
    /// to iCloud. Until that succeeds `load()` answers `.unavailable`, so an empty
    /// library is never shown (or edited) in its place.
    private static func prepareOnIOQueue() {
        guard !state.withLock({ $0.prepared }) else { return }
        let defaults = UserDefaults.standard
        if !defaults.bool(forKey: restoredKey), let container = container() {
            do {
                try LearningCloudSync.restoreAutomaticLibrary(
                    from: container.appendingPathComponent("MazutLearning", isDirectory: true), to: root)
                defaults.set(true, forKey: restoredKey)
            } catch {
                Logger(subsystem: "com.tarmi.Mazut", category: "learning")
                    .error("Learning restore failed: \(error.localizedDescription, privacy: .public)")
                return
            }
        }
        state.withLock { $0.prepared = true }
    }

    // MARK: - Index (folders.json)

    enum LoadResult {
        case loaded(LearningFolder)
        /// The library can't be read right now (still coming back from iCloud,
        /// or a transient read error). The caller must NOT let the user
        /// edit, or the next save() would replace the real library with a stub.
        case unavailable
    }

    /// Read the folder tree, on the I/O queue.
    static func load() async -> LoadResult {
        await withCheckedContinuation { (cont: CheckedContinuation<LoadResult, Never>) in
            io.async { cont.resume(returning: loadOnIOQueue()) }
        }
    }

    private static func loadOnIOQueue() -> LoadResult {
        prepareOnIOQueue()
        guard state.withLock({ $0.prepared }) else { return .unavailable }
        let empty = LearningFolder(id: rootID, name: "Learning")
        let url = indexURL
        guard FileManager.default.fileExists(atPath: url.path) else { return .loaded(empty) }

        switch readIndexFile(at: url) {
        case .ok(let tree):
            return .loaded(tree)
        case .readFailed:
            return .unavailable
        case .decodeFailed:
            // The file was read but doesn't match the current shape (e.g. an old
            // format from before a schema change). Rather than letting the next
            // save() overwrite — and lose — it, move it aside so it can be
            // recovered by hand if needed.
            let backup = root.appendingPathComponent("folders-unreadable-\(Int(Date().timeIntervalSince1970)).json")
            coordinate(writingAt: url, options: .forMoving) { try FileManager.default.moveItem(at: $0, to: backup) }
            return .loaded(empty)
        }
    }

    /// Incremented (on the caller's thread) by every `save()`. A `load()` that
    /// overlapped a save may return the tree from before it, so callers compare
    /// this before/after loading and drop such results.
    static var saveCount: Int { state.withLock { $0.saveCount } }

    static func save(_ root: LearningFolder) {
        state.withLock { $0.saveCount += 1 }
        guard let data = try? JSONEncoder().encode(root) else { return }
        io.async {
            coordinate(writingAt: indexURL, options: .forReplacing) { try data.write(to: $0, options: .atomic) }
        }
    }

    enum IndexRead {
        case ok(LearningFolder)
        case readFailed     // coordination or I/O error — may be transient
        case decodeFailed   // read fine, but not a valid index
    }

    static func readIndexFile(at url: URL) -> IndexRead {
        var data: Data?
        coordinate(readingAt: url) { data = try Data(contentsOf: $0) }
        guard let data else { return .readFailed }
        guard let tree = try? JSONDecoder().decode(LearningFolder.self, from: data) else { return .decodeFailed }
        return .ok(tree)
    }

    static func writeIndexFile(_ tree: LearningFolder, to url: URL) throws {
        let data = try JSONEncoder().encode(tree)
        var writeError: Error?
        coordinate(writingAt: url, options: .forReplacing) {
            do { try data.write(to: $0, options: .atomic) } catch { writeError = error; throw error }
        }
        if let writeError { throw writeError }
    }

    /// Merges two whole trees (roots): adds every folder/item from `other` that
    /// `target` doesn't have (matched by id), then drops anything either side
    /// has deleted.
    static func merge(_ other: LearningFolder, into target: inout LearningFolder) {
        target.deletedIDs.formUnion(other.deletedIDs)
        addMissing(from: other, into: &target, skipping: target.deletedIDs)
        prune(&target, removing: target.deletedIDs)
    }

    private static func addMissing(from other: LearningFolder, into target: inout LearningFolder,
                                   skipping deleted: Set<String>) {
        for clip in other.clips
        where !deleted.contains(clip.id) && !target.clips.contains(where: { $0.id == clip.id }) {
            target.clips.append(clip)
        }
        for sub in other.subfolders where !deleted.contains(sub.id) {
            if let idx = target.subfolders.firstIndex(where: { $0.id == sub.id }) {
                addMissing(from: sub, into: &target.subfolders[idx], skipping: deleted)
            } else {
                target.subfolders.append(sub)
            }
        }
    }

    private static func prune(_ folder: inout LearningFolder, removing deleted: Set<String>) {
        guard !deleted.isEmpty else { return }
        folder.clips.removeAll { deleted.contains($0.id) }
        folder.subfolders.removeAll { deleted.contains($0.id) }
        for i in folder.subfolders.indices { prune(&folder.subfolders[i], removing: deleted) }
    }

    // MARK: - Folder tree navigation

    /// Walk `path` (a list of subfolder IDs starting from `root`; empty = the
    /// root itself) and return that folder, or nil if the path no longer
    /// resolves (e.g. an ancestor was deleted elsewhere).
    static func folder(at path: [String], in root: LearningFolder) -> LearningFolder? {
        var current = root
        for id in path {
            guard let next = current.subfolders.first(where: { $0.id == id }) else { return nil }
            current = next
        }
        return current
    }

    /// Mutate the folder at `path` in place, then let the caller persist the result.
    static func mutate(at path: [String], in root: inout LearningFolder,
                       _ body: (inout LearningFolder) -> Void) {
        guard let first = path.first else { body(&root); return }
        guard let idx = root.subfolders.firstIndex(where: { $0.id == first }) else { return }
        mutate(at: Array(path.dropFirst()), in: &root.subfolders[idx], body)
    }

    // MARK: - Media files

    /// Local file for a video/image/document item, nil for YouTube items.
    static func mediaURL(for clip: LearningClip) -> URL? {
        switch clip.source {
        case .video(let ext), .image(let ext), .document(let ext):
            return mediaDirectory.appendingPathComponent("\(clip.id).\(ext)")
        case .youtube:
            return nil
        }
    }

    /// Cached poster/preview image for a locally stored item.
    static func thumbnailURL(for clip: LearningClip) -> URL {
        mediaDirectory.appendingPathComponent("\(clip.id)_thumb.jpg")
    }

    static func importVideo(from sourceURL: URL, title: String) throws -> LearningClip {
        let ext = sourceURL.pathExtension.isEmpty ? "mov" : sourceURL.pathExtension
        let clip = LearningClip(title: title, source: .video(ext: ext))
        try copyIntoMedia(sourceURL, to: clip.id, ext: ext)
        generateVideoThumbnail(for: clip)
        return clip
    }

    static func importImage(data: Data, ext: String, title: String) throws -> LearningClip {
        let clip = LearningClip(title: title, source: .image(ext: ext))
        let dest = mediaDirectory.appendingPathComponent("\(clip.id).\(ext)")
        try coordinatedWrite(to: dest) { try data.write(to: $0) }
        generateImageThumbnail(for: clip)
        return clip
    }

    static func importDocument(from sourceURL: URL, title: String) throws -> LearningClip {
        let ext = sourceURL.pathExtension.isEmpty ? "dat" : sourceURL.pathExtension
        let clip = LearningClip(title: title, source: .document(ext: ext))
        try copyIntoMedia(sourceURL, to: clip.id, ext: ext)
        generateDocumentThumbnail(for: clip)
        return clip
    }

    private static func copyIntoMedia(_ source: URL, to id: String, ext: String) throws {
        let needsScope = source.startAccessingSecurityScopedResource()
        defer { if needsScope { source.stopAccessingSecurityScopedResource() } }
        let dest = mediaDirectory.appendingPathComponent("\(id).\(ext)")
        try coordinatedWrite(to: dest) { url in
            try? FileManager.default.removeItem(at: url)
            try FileManager.default.copyItem(at: source, to: url)
        }
    }

    /// Poster frame for a video clip (best-effort, ignored on failure).
    private static func generateVideoThumbnail(for clip: LearningClip) {
        guard let url = mediaURL(for: clip) else { return }
        let asset = AVURLAsset(url: url)
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 480, height: 480)
        guard let cgImage = try? generator.copyCGImage(
            at: CMTime(seconds: 0.5, preferredTimescale: 60), actualTime: nil)
        else { return }
        writeThumbnail(cgImage, for: clip)
    }

    /// Down-sampled thumbnail for a photo (best-effort, ignored on failure).
    private static func generateImageThumbnail(for clip: LearningClip) {
        guard let url = mediaURL(for: clip),
              let src = CGImageSourceCreateWithURL(url as CFURL, nil)
        else { return }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 480,
        ]
        guard let thumb = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else { return }
        writeThumbnail(thumb, for: clip)
    }

    /// QuickLook-rendered thumbnail for an arbitrary document (PDF, Word, etc.), async
    /// since QLThumbnailGenerator has no synchronous API; best-effort, ignored on failure.
    private static func generateDocumentThumbnail(for clip: LearningClip) {
        guard let url = mediaURL(for: clip) else { return }
        let size = CGSize(width: 240, height: 240)
        // A fixed 3x scale (typical Retina density) avoids touching the
        // main-actor-isolated `UIScreen` from this nonisolated context.
        let request = QLThumbnailGenerator.Request(fileAt: url, size: size,
                                                    scale: 3, representationTypes: .thumbnail)
        QLThumbnailGenerator.shared.generateBestRepresentation(for: request) { representation, _ in
            guard let cgImage = representation?.cgImage else { return }
            writeThumbnail(cgImage, for: clip)
        }
    }

    private static func writeThumbnail(_ cgImage: CGImage, for clip: LearningClip) {
        try? coordinatedWrite(to: thumbnailURL(for: clip)) { url in
            guard let dest = CGImageDestinationCreateWithURL(
                url as CFURL, UTType.jpeg.identifier as CFString, 1, nil)
            else { return }
            CGImageDestinationAddImage(dest, cgImage, nil)
            CGImageDestinationFinalize(dest)
        }
    }

    /// Remove an item's media + thumbnail from disk (YouTube items have neither, so this is a no-op for them).
    static func deleteMedia(for clip: LearningClip) {
        let urls = [mediaURL(for: clip), thumbnailURL(for: clip)].compactMap { $0 }
        io.async {
            for url in urls {
                coordinate(writingAt: url, options: .forDeleting) { try FileManager.default.removeItem(at: $0) }
            }
        }
    }

    /// Remove media for every item in a folder and, recursively, its subfolders
    /// (used when deleting a folder).
    static func deleteAllMedia(in folder: LearningFolder) {
        for clip in folder.clips { deleteMedia(for: clip) }
        for sub in folder.subfolders { deleteAllMedia(in: sub) }
    }

    // MARK: - File coordination

    // Every access to files in the iCloud container goes through
    // NSFileCoordinator so it can't collide with the sync daemon. Harmless
    // (and cheap) for local files too.

    static func coordinate(readingAt url: URL, _ body: (URL) throws -> Void) {
        var error: NSError?
        NSFileCoordinator(filePresenter: nil).coordinate(readingItemAt: url, options: [], error: &error) { url in
            try? body(url)
        }
    }

    static func coordinate(writingAt url: URL, options: NSFileCoordinator.WritingOptions,
                                   _ body: (URL) throws -> Void) {
        var error: NSError?
        NSFileCoordinator(filePresenter: nil).coordinate(writingItemAt: url, options: options, error: &error) { url in
            try? body(url)
        }
    }

    /// Coordinated write that propagates both coordination and body errors.
    static func coordinatedWrite(to url: URL, _ body: (URL) throws -> Void) throws {
        var coordinationError: NSError?
        var bodyError: Error?
        NSFileCoordinator(filePresenter: nil).coordinate(
            writingItemAt: url, options: .forReplacing, error: &coordinationError
        ) { url in
            do { try body(url) } catch { bodyError = error }
        }
        if let error = coordinationError ?? bodyError { throw error }
    }
}

// MARK: - Sync state for the UI

@MainActor
@Observable
final class LearningSync {
    /// The button is hidden until the sync has been tried on real devices.
    static let isOffered = false

    /// Bumps after a sync, so thumbnails that arrived are redrawn.
    private(set) var revision = 0
    private(set) var isRunning = false
    private(set) var done = 0
    private(set) var total = 0

    private static let lastSyncKey = "learningLastSync"
    var lastSync: Date? { UserDefaults.standard.object(forKey: Self.lastSyncKey) as? Date }

    func run() async throws -> LearningCloudSync.Summary {
        isRunning = true
        (done, total) = (0, 0)
        defer { isRunning = false; revision += 1 }
        let summary = try await LearningStore.sync { done, total in
            Task { @MainActor in (self.done, self.total) = (done, total) }
        }
        UserDefaults.standard.set(Date(), forKey: Self.lastSyncKey)
        return summary
    }
}

// MARK: - YouTube helpers

/// No API key / SDK — just URL parsing and the public oEmbed + thumbnail
/// endpoints. Playback itself is done by embedding the standard YouTube
/// iframe player (see YouTubePlayerView), since there is no way to obtain a
/// directly playable video URL without violating YouTube's terms.
nonisolated enum YouTube {

    /// Extract the video ID from any common YouTube URL shape, or a bare ID.
    /// An empty ID (`watch?v=&list=…`) is not a link: it would save a clip that
    /// opens an empty page.
    static func videoID(from text: String) -> String? {
        guard let id = parseVideoID(from: text)?.trimmingCharacters(in: .whitespaces),
              !id.isEmpty else { return nil }
        return id
    }

    private static func parseVideoID(from text: String) -> String? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        if trimmed.range(of: #"^[\w-]{11}$"#, options: .regularExpression) != nil {
            return trimmed
        }
        guard let comps = URLComponents(string: trimmed) else { return nil }
        let host = comps.host?.lowercased() ?? ""

        if host.contains("youtu.be") {
            let id = comps.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            return id.isEmpty ? nil : id
        }
        if host.contains("youtube.com") {
            if let v = comps.queryItems?.first(where: { $0.name == "v" })?.value { return v }
            let parts = comps.path.split(separator: "/").map(String.init)
            if let idx = parts.firstIndex(where: { $0 == "shorts" || $0 == "embed" || $0 == "live" }),
               idx + 1 < parts.count {
                return parts[idx + 1]
            }
        }
        return nil
    }

    /// Public thumbnail image for a video ID (no API key needed).
    static func thumbnailURL(for videoID: String) -> URL? {
        URL(string: "https://img.youtube.com/vi/\(videoID)/hqdefault.jpg")
    }

    /// Best-effort title lookup via the public oEmbed endpoint. Returns nil on any failure.
    static func fetchTitle(for videoID: String) async -> String? {
        var comps = URLComponents(string: "https://www.youtube.com/oembed")!
        comps.queryItems = [
            URLQueryItem(name: "url", value: "https://www.youtube.com/watch?v=\(videoID)"),
            URLQueryItem(name: "format", value: "json"),
        ]
        guard let url = comps.url else { return nil }
        guard let (data, _) = try? await URLSession.shared.data(from: url) else { return nil }
        guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return json["title"] as? String
    }
}
