//
//  DemoSongs.swift
//  Mazut
//
//  Songs that ship with the app already separated, so a first launch has
//  something to play. The files live in Mazut/Demo and Android packs the same
//  folder as assets (build.gradle.kts). Only recordings whose licence allows
//  commercial use *and* adaptation (separating into stems is one) may go there,
//  and every one must be credited — see `MusicCreditsView`.
//

import Foundation

nonisolated struct DemoSong: Decodable, Identifiable {
    /// SHA256 of the source file, i.e. the song's normal cache key: importing
    /// the same file finds the demo instead of separating it again.
    let id: String
    /// Stem files are `demo-<slug>-<stem>.m4a`. The slug is in the name because
    /// Xcode flattens the folder into the bundle's root.
    let slug: String
    let title: String
    let artist: String
    let license: String
    let licenseURL: URL
    let sourceURL: URL
}

nonisolated enum DemoSongs {

    private static let installedKey = "demoSongsInstalled"          // all of them
    private static let installedIDsKey = "demoSongsInstalledIDs"    // so far

    static let all: [DemoSong] = {
        guard let url = Bundle.main.url(forResource: "demo-songs", withExtension: "json"),
              let data = try? Data(contentsOf: url),
              let songs = try? JSONDecoder().decode([DemoSong].self, from: data) else { return [] }
        return songs
    }()

    /// Copies the demo songs into the library, once per install: a demo the user
    /// deletes stays deleted. Returns whether anything was added.
    static func installIfNeeded() -> Bool {
        let defaults = UserDefaults.standard
        guard !defaults.bool(forKey: installedKey), !all.isEmpty else { return false }
        // Remembered one by one: if the second doesn't fit on the disk, the first,
        // deleted meanwhile to make room, must not come back with it.
        var installed = Set(defaults.stringArray(forKey: installedIDsKey) ?? [])
        var added = false
        do {
            for song in all where !installed.contains(song.id) {
                defer { defaults.set(Array(installed), forKey: installedIDsKey) }
                guard StemCache.stems(for: song.id) == nil else {
                    installed.insert(song.id)
                    continue
                }
                var files: [StemKind: URL] = [:]
                for kind in StemKind.allCases {
                    guard let url = Bundle.main.url(forResource: "demo-\(song.slug)-\(kind.rawValue)",
                                                    withExtension: "m4a") else {
                        throw CocoaError(.fileNoSuchFile)
                    }
                    files[kind] = url
                }
                try StemCache.install(key: song.id, stems: files, name: song.title, artist: song.artist)
                installed.insert(song.id)
                added = true
            }
            defaults.set(true, forKey: installedKey)
        } catch {
            // Most likely a full disk. Not marked as installed → tried again next launch.
        }
        return added
    }
}
