//
//  LearningCloudSync.swift
//  Mazut
//
//  Manual iCloud sync of the Learning library. The library itself always lives
//  in Application Support (`LearningStore`); the iCloud container only holds a
//  second copy, touched when the user taps the iCloud button. Copies on the
//  same volume are APFS clones, so the second copy takes almost no extra space
//  on the device.
//
//  Everything here blocks and runs on `LearningStore`'s I/O queue. It works on
//  plain folder URLs, so it can be exercised without iCloud.
//

import Foundation
import os

nonisolated enum LearningCloudSync {

    enum SyncError: LocalizedError {
        case noICloud, unreadableLibrary, notDownloaded

        var errorDescription: String? {
            switch self {
            case .noICloud:
                return "iCloud isn't available. Sign in to iCloud in the Settings app and allow it for Mazut."
            case .unreadableLibrary:
                return "The library couldn't be read, so nothing was changed. Try again later."
            case .notDownloaded:
                return "The library couldn't be downloaded from iCloud. Check your connection and try again."
            }
        }
    }

    struct Summary {
        var uploaded = 0
        var downloaded = 0
        /// Items whose file isn't here or in iCloud yet (another device is still uploading it).
        var missing = 0
    }

    /// What the user should know before starting.
    struct Status {
        /// Size of the files that would be added to iCloud.
        var bytesToUpload: Int64 = 0
        /// Files handed to iCloud earlier that the system hasn't uploaded yet.
        var filesUploading = 0
        var isICloudFull = false
    }

    private static let log = Logger(subsystem: "com.tarmi.Mazut", category: "learning")
    private static let indexName = "folders.json"
    /// The tree as of the last sync on this device: tells which side changed since.
    private static let baseName = "last-sync.json"

    // MARK: - Sync

    static func run(local: URL, cloud: URL, progress: (Int, Int) -> Void) throws -> Summary {
        let fm = FileManager.default
        let localMedia = local.appendingPathComponent("Media", isDirectory: true)
        let cloudMedia = cloud.appendingPathComponent("Media", isDirectory: true)
        try fm.createDirectory(at: localMedia, withIntermediateDirectories: true)
        try fm.createDirectory(at: cloudMedia, withIntermediateDirectories: true)

        let localIndex = local.appendingPathComponent(indexName)
        let cloudIndex = cloud.appendingPathComponent(indexName)
        let baseURL = local.appendingPathComponent(baseName)

        var localTree = LearningFolder(id: LearningStore.rootID, name: "Learning")
        if fm.fileExists(atPath: localIndex.path) {
            guard case .ok(let tree) = LearningStore.readIndexFile(at: localIndex) else { throw SyncError.unreadableLibrary }
            localTree = tree
        }
        var base: LearningFolder?
        if case .ok(let tree) = LearningStore.readIndexFile(at: baseURL) { base = tree }

        // On a device's first sync the container may look empty only because
        // iCloud hasn't listed it yet, so give it a moment.
        var merged = localTree
        if itemExists(cloudIndex) || (base == nil && waitUntilDownloaded(cloudIndex, timeout: 8)) {
            guard waitUntilDownloaded(cloudIndex, timeout: 30) else { throw SyncError.notDownloaded }
            guard case .ok(var cloudTree) = LearningStore.readIndexFile(at: cloudIndex) else { throw SyncError.unreadableLibrary }
            mergeConflicts(at: cloudIndex, into: &cloudTree)
            // Titles and order come from the side that changed; from this device
            // if both did. Either way it is a union, so nothing added anywhere is
            // lost, and only `deletedIDs` removes.
            if localTree == base {
                merged = cloudTree
                LearningStore.merge(localTree, into: &merged)
            } else {
                LearningStore.merge(cloudTree, into: &merged)
            }
        }

        // Files first, index last: an index must not list files nobody has.
        var summary = Summary()
        let clips = fileClips(in: merged)
        for (i, clip) in clips.enumerated() {
            progress(i, clips.count)
            for name in fileNames(of: clip) {
                let here = localMedia.appendingPathComponent(name)
                let there = cloudMedia.appendingPathComponent(name)
                let isThumbnail = name.hasSuffix("_thumb.jpg")
                switch (fm.fileExists(atPath: here.path), itemExists(there)) {
                case (true, false):
                    try copy(here, to: there)
                    if !isThumbnail { summary.uploaded += 1 }
                case (false, true):
                    if waitUntilDownloaded(there, timeout: 60), (try? copy(there, to: here)) != nil {
                        if !isThumbnail { summary.downloaded += 1 }
                    } else if !isThumbnail {
                        summary.missing += 1
                    }
                case (false, false):
                    if !isThumbnail { summary.missing += 1 }
                case (true, true):
                    break   // write-once files with UUID names: the same file
                }
            }
        }
        progress(clips.count, clips.count)

        try LearningStore.writeIndexFile(merged, to: cloudIndex)
        try LearningStore.writeIndexFile(merged, to: localIndex)
        try LearningStore.writeIndexFile(merged, to: baseURL)
        removeFiles(of: merged.deletedIDs, in: cloudMedia)
        removeFiles(of: merged.deletedIDs, in: localMedia)
        return summary
    }

    static func status(local: URL, cloud: URL) -> Status {
        let fm = FileManager.default
        let localMedia = local.appendingPathComponent("Media", isDirectory: true)
        let cloudMedia = cloud.appendingPathComponent("Media", isDirectory: true)
        var status = Status()
        if case .ok(let tree) = LearningStore.readIndexFile(at: local.appendingPathComponent(indexName)) {
            for name in fileClips(in: tree).flatMap(fileNames) where !itemExists(cloudMedia.appendingPathComponent(name)) {
                status.bytesToUpload += size(of: localMedia.appendingPathComponent(name)) ?? 0
            }
        }
        let keys: Set<URLResourceKey> = [.ubiquitousItemIsUploadedKey, .ubiquitousItemUploadingErrorKey]
        for file in (try? fm.contentsOfDirectory(at: cloudMedia, includingPropertiesForKeys: Array(keys))) ?? [] {
            guard let values = try? file.resourceValues(forKeys: keys) else { continue }
            if values.ubiquitousItemIsUploaded == false { status.filesUploading += 1 }
            if let error = values.ubiquitousItemUploadingError,
               error.domain == NSCocoaErrorDomain, error.code == NSUbiquitousFileNotUploadedDueToQuotaError {
                status.isICloudFull = true
            }
        }
        return status
    }

    // MARK: - Undoing the automatic sync

    /// One build (2026-12-26) moved the whole library into `<container>/MazutLearning`
    /// by itself. Bring it back into the app, and delete that folder only once
    /// every file is verified here. Throws, changing nothing, if a file can't be read.
    static func restoreAutomaticLibrary(from old: URL, to local: URL) throws {
        let fm = FileManager.default
        let oldIndex = old.appendingPathComponent(indexName)
        guard itemExists(oldIndex) else { return }
        guard waitUntilDownloaded(oldIndex, timeout: 20) else { throw SyncError.notDownloaded }
        guard case .ok(var oldTree) = LearningStore.readIndexFile(at: oldIndex) else { throw SyncError.unreadableLibrary }
        mergeConflicts(at: oldIndex, into: &oldTree)

        let localMedia = local.appendingPathComponent("Media", isDirectory: true)
        let oldMedia = old.appendingPathComponent("Media", isDirectory: true)
        try fm.createDirectory(at: localMedia, withIntermediateDirectories: true)

        var tree = oldTree
        let localIndex = local.appendingPathComponent(indexName)
        if fm.fileExists(atPath: localIndex.path) {
            guard case .ok(let localTree) = LearningStore.readIndexFile(at: localIndex) else { throw SyncError.unreadableLibrary }
            tree = localTree
            LearningStore.merge(oldTree, into: &tree)
        }

        var isComplete = true
        for clip in fileClips(in: tree) {
            for name in fileNames(of: clip) {
                let from = oldMedia.appendingPathComponent(name)
                let to = localMedia.appendingPathComponent(name)
                guard itemExists(from) else {
                    if !name.hasSuffix("_thumb.jpg"), !fm.fileExists(atPath: to.path) { isComplete = false }
                    continue
                }
                guard waitUntilDownloaded(from, timeout: 60) else { throw SyncError.notDownloaded }
                if !fm.fileExists(atPath: to.path) { try copy(from, to: to) }
                guard let a = size(of: from), a == size(of: to) else { throw SyncError.notDownloaded }
            }
        }
        try LearningStore.writeIndexFile(tree, to: localIndex)
        guard case .ok(let check) = LearningStore.readIndexFile(at: localIndex), check == tree else {
            throw SyncError.unreadableLibrary
        }
        guard isComplete else {
            log.error("Learning restore: some files are nowhere to be found; keeping the iCloud folder")
            return
        }
        LearningStore.coordinate(writingAt: old, options: .forDeleting) { try fm.removeItem(at: $0) }
    }

    // MARK: - Helpers

    private static func fileClips(in folder: LearningFolder) -> [LearningClip] {
        folder.clips.filter { $0.kind != .youtube } + folder.subfolders.flatMap(fileClips)
    }

    private static func fileNames(of clip: LearningClip) -> [String] {
        switch clip.source {
        case .video(let ext), .image(let ext), .document(let ext):
            return ["\(clip.id).\(ext)", "\(clip.id)_thumb.jpg"]
        case .youtube:
            return []
        }
    }

    /// iCloud keeps both copies when two devices write the index at once.
    private static func mergeConflicts(at url: URL, into tree: inout LearningFolder) {
        guard let conflicts = NSFileVersion.unresolvedConflictVersionsOfItem(at: url), !conflicts.isEmpty else { return }
        var allRead = true
        for version in conflicts {
            guard let data = try? Data(contentsOf: version.url),
                  let other = try? JSONDecoder().decode(LearningFolder.self, from: data)
            else { allRead = false; continue }
            LearningStore.merge(other, into: &tree)
            version.isResolved = true
        }
        if allRead { try? NSFileVersion.removeOtherVersionsOfItem(at: url) }
    }

    /// Copies under a temporary name first, so an interrupted copy never passes for the file.
    private static func copy(_ from: URL, to: URL) throws {
        let fm = FileManager.default
        let temp = to.deletingLastPathComponent().appendingPathComponent(".copying-\(UUID().uuidString)")
        defer { try? fm.removeItem(at: temp) }
        var readError: Error?
        LearningStore.coordinate(readingAt: from) { url in
            do { try fm.copyItem(at: url, to: temp) } catch { readError = error }
        }
        if let readError { throw readError }
        try LearningStore.coordinatedWrite(to: to) { try fm.moveItem(at: temp, to: $0) }
    }

    private static func removeFiles(of ids: Set<String>, in media: URL) {
        guard !ids.isEmpty else { return }
        for file in (try? FileManager.default.contentsOfDirectory(at: media, includingPropertiesForKeys: nil)) ?? [] {
            var name = file.lastPathComponent
            if name.hasPrefix("."), name.hasSuffix(".icloud") { name = String(name.dropFirst().dropLast(7)) }
            let id = name.replacingOccurrences(of: "_thumb.jpg", with: "").split(separator: ".").first.map(String.init) ?? ""
            guard ids.contains(id) else { continue }
            LearningStore.coordinate(writingAt: file, options: .forDeleting) { try FileManager.default.removeItem(at: $0) }
        }
    }

    private static func size(of url: URL) -> Int64? {
        (try? FileManager.default.attributesOfItem(atPath: url.path))?[.size] as? Int64
    }

    /// Older OSes show a not-yet-downloaded file as a hidden ".<name>.icloud" next to it.
    private static func itemExists(_ url: URL) -> Bool {
        let placeholder = url.deletingLastPathComponent().appendingPathComponent(".\(url.lastPathComponent).icloud")
        return FileManager.default.fileExists(atPath: url.path) || FileManager.default.fileExists(atPath: placeholder.path)
    }

    /// True once the latest version is on disk. Gives up after `timeout` seconds
    /// without progress; progress is judged by the bytes on disk, since a large
    /// video on a slow line may take minutes and still be fine.
    private static func waitUntilDownloaded(_ url: URL, timeout: TimeInterval) -> Bool {
        var lastBytes = -1
        var lastProgress = Date()
        while true {
            var fresh = url
            fresh.removeAllCachedResourceValues()
            let values = try? fresh.resourceValues(forKeys: [.isUbiquitousItemKey, .ubiquitousItemDownloadingStatusKey,
                                                             .totalFileAllocatedSizeKey])
            if let values {
                if values.isUbiquitousItem != true { return FileManager.default.fileExists(atPath: url.path) }
                if values.ubiquitousItemDownloadingStatus == .current { return true }
            }
            let bytes = values?.totalFileAllocatedSize ?? 0
            if bytes != lastBytes { lastBytes = bytes; lastProgress = Date() }
            if Date().timeIntervalSince(lastProgress) > timeout { return false }
            try? FileManager.default.startDownloadingUbiquitousItem(at: url)
            Thread.sleep(forTimeInterval: 0.25)
        }
    }
}
