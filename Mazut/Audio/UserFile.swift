//
//  UserFile.swift
//  Mazut
//
//  Safe reading and writing of the small JSON files that hold what the user made
//  (playlists, loops, chord corrections, song names). An app update must never
//  cost them any of it: a file this version can't read is copied aside before
//  anything is written over it, and writes are atomic.
//

import Foundation
import CryptoKit

nonisolated enum UserFile {

    static func read<T: Decodable>(_ type: T.Type, from url: URL) -> T? {
        guard let data = try? Data(contentsOf: url) else { return nil }
        if let value = try? JSONDecoder().decode(T.self, from: data) { return value }
        keepAside(data, of: url)
        return nil
    }

    /// Decodes each element on its own, so one unreadable element doesn't take the
    /// others along.
    static func readList<T: Decodable>(of type: T.Type, from url: URL) -> [T] {
        guard let data = try? Data(contentsOf: url) else { return [] }
        let entries = try? JSONDecoder().decode([Lossy<T>].self, from: data)
        let values = entries?.compactMap(\.value) ?? []
        if values.count != entries?.count { keepAside(data, of: url) }
        return values
    }

    static func write<T: Encodable>(_ value: T, to url: URL) {
        guard canReplace(url), let data = try? JSONEncoder().encode(value) else { return }
        try? data.write(to: url, options: .atomic)
    }

    static func remove(_ url: URL) {
        guard canReplace(url) else { return }
        try? FileManager.default.removeItem(at: url)
    }

    /// False if the file is there but can't even be opened: its content was never
    /// seen, so it must not be replaced.
    static func canReplace(_ url: URL) -> Bool {
        !FileManager.default.fileExists(atPath: url.path) || (try? Data(contentsOf: url)) != nil
    }

    /// "<name>-unreadable-<hash>.json" next to the original. Named by content, so
    /// reading the same file again doesn't pile up copies.
    static func keepAside(_ data: Data, of url: URL) {
        let hash = SHA256.hash(data: data).prefix(4).map { String(format: "%02x", $0) }.joined()
        let name = "\(url.deletingPathExtension().lastPathComponent)-unreadable-\(hash).json"
        let copy = url.deletingLastPathComponent().appendingPathComponent(name)
        guard !FileManager.default.fileExists(atPath: copy.path) else { return }
        try? data.write(to: copy, options: .atomic)
    }

    private struct Lossy<T: Decodable>: Decodable {
        let value: T?
        init(from decoder: Decoder) { value = try? T(from: decoder) }
    }
}

/// Before a new version touches anything, copies every JSON file of the user's
/// (a few KB in all; no audio, no media) to
/// `<Application Support>/MazutBackups/<date>-before-<version>-<build>/`, under the
/// same relative paths. There is no screen for it: it is what a later version
/// would repair from if an update got something wrong.
nonisolated enum UpdateBackup {
    private static let buildKey = "lastBackedUpBuild"
    private static let kept = 10

    /// Detection results are left out: the app recomputes them.
    private static func isUserFile(_ name: String) -> Bool {
        name.hasSuffix(".json") && !name.hasPrefix("chords-v")
    }

    /// Called first thing at launch, before any store is read.
    static func runIfNeeded() {
        let info = Bundle.main.infoDictionary
        let build = "\(info?["CFBundleShortVersionString"] ?? "0")-\(info?["CFBundleVersion"] ?? "0")"
        guard UserDefaults.standard.string(forKey: buildKey) != build else { return }
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        if (try? make(in: support, build: build)) != nil {   // failed (disk full) → next launch tries again
            UserDefaults.standard.set(build, forKey: buildKey)
        }
    }

    static func make(in support: URL, build: String) throws {
        let fm = FileManager.default
        var files: [String] = []
        for folder in ["MazutStems", "MazutLearning"] {
            let dir = support.appendingPathComponent(folder, isDirectory: true)
            // Two levels are enough: <folder>/x.json and <folder>/<song>/x.json.
            for name in (try? fm.contentsOfDirectory(atPath: dir.path)) ?? [] {
                if isUserFile(name) { files.append("\(folder)/\(name)"); continue }
                guard folder == "MazutStems" else { continue }
                let inner = (try? fm.contentsOfDirectory(atPath: dir.appendingPathComponent(name).path)) ?? []
                files += inner.filter(isUserFile).map { "\(folder)/\(name)/\($0)" }
            }
        }
        guard !files.isEmpty else { return }

        let backups = support.appendingPathComponent("MazutBackups", isDirectory: true)
        let partial = backups.appendingPathComponent(".partial", isDirectory: true)
        try? fm.removeItem(at: partial)
        for file in files {
            let copy = partial.appendingPathComponent(file)
            try fm.createDirectory(at: copy.deletingLastPathComponent(), withIntermediateDirectories: true)
            try fm.copyItem(at: support.appendingPathComponent(file), to: copy)
        }
        let stamp = Date().ISO8601Format(.iso8601(timeZone: .gmt, dateTimeSeparator: .standard, timeSeparator: .omitted))
        try fm.moveItem(at: partial, to: backups.appendingPathComponent("\(stamp)-before-\(build)", isDirectory: true))

        let all = try fm.contentsOfDirectory(atPath: backups.path).filter { $0.contains("-before-") }.sorted()
        for old in all.dropLast(kept) { try? fm.removeItem(at: backups.appendingPathComponent(old)) }
    }
}
