//  Reads user data saved by an earlier version with the app's own stores, and checks
//  that nothing in it is dropped: everything in the old file must still be there after
//  a load + save. Run through ./run.sh, which gives it a throwaway home folder.

import Foundation

let fm = FileManager.default
let support = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
precondition(support.path.contains("update-check"), "must run through run.sh, never on real data")
let stemsDir = support.appendingPathComponent("MazutStems")
let learningIndex = support.appendingPathComponent("MazutLearning/folders.json")
var failures = 0
func check(_ ok: Bool, _ what: String) { if !ok { failures += 1; print("  FAIL \(what)") } }
func json(_ url: URL) -> Any? { (try? Data(contentsOf: url)).flatMap { try? JSONSerialization.jsonObject(with: $0) } }

/// Everything in `old` is in `new`. `path` is reported for the first difference.
func lost(_ old: Any, _ new: Any?, _ path: String = "") -> String? {
    switch (old, new) {
    case let (o as [String: Any], n as [String: Any]):
        for (k, v) in o { if let l = lost(v, n[k], "\(path)/\(k)") { return l } }
        return nil
    case let (o as [Any], n as [Any]):
        guard o.count == n.count else { return "\(path): \(o.count) → \(n.count) items" }
        if path.hasSuffix("deletedIDs") { return Set(o as! [String]) == Set(n as! [String]) ? nil : path }
        for i in o.indices { if let l = lost(o[i], n[i], "\(path)[\(i)]") { return l } }
        return nil
    case let (o as NSNumber, n as NSNumber): return abs(o.doubleValue - n.doubleValue) < 1e-6 ? nil : path
    case let (o as String, n as String): return o == n ? nil : path
    default: return "\(path) is gone"
    }
}
func roundTrip(_ url: URL, _ what: String, _ loadAndSave: () -> Void) {
    guard fm.fileExists(atPath: url.path) else { return }
    guard let old = json(url) else { return check(false, "\(what): not JSON") }
    loadAndSave()
    if let l = lost(old, json(url)) { check(false, "\(what): \(l)") }
}

let folders = ((try? fm.contentsOfDirectory(atPath: stemsDir.path)) ?? []).filter { $0.count == 64 }.sorted()
let hadName = Dictionary(uniqueKeysWithValues: folders.map { key in
    (key, (json(stemsDir.appendingPathComponent("\(key)/meta.json")) as? [String: Any])?["name"] as? String) })
let library = Dictionary(uniqueKeysWithValues: StemCache.library().map { ($0.id, $0) })
for key in folders {
    let dir = stemsDir.appendingPathComponent(key), id = String(key.prefix(8))
    check(library[key] != nil, "song \(id) is not in the library")
    if let name = hadName[key] ?? nil { check(library[key]?.name == name, "song \(id) lost its name") }
    roundTrip(dir.appendingPathComponent("meta.json"), "\(id) meta") { StemCache.setArtist(key: key, artist: library[key]?.storedArtist ?? "") }
    roundTrip(dir.appendingPathComponent("practice.json"), "\(id) practice") { PracticeStore.save(PracticeStore.load(songID: key), songID: key) }
    roundTrip(dir.appendingPathComponent("chord-edits.json"), "\(id) chord edits") { ChordStore.saveEdits(ChordStore.loadEdits(songID: key), songID: key) }
    roundTrip(dir.appendingPathComponent("notes.json"), "\(id) notes") {
        let l = SongNoteStore.load(songID: key); check(!l.lostSome, "\(id) notes unreadable"); _ = SongNoteStore.save(l.notes, songID: key) }
}
roundTrip(stemsDir.appendingPathComponent("playlists.json"), "playlists") { PlaylistStore.save(PlaylistStore.load()) }
roundTrip(learningIndex, "learning") {
    if case .ok(let t) = LearningStore.readIndexFile(at: learningIndex) { try? LearningStore.writeIndexFile(t, to: learningIndex) }
    else { check(false, "learning library unreadable") }
}
let leftovers = (fm.enumerator(atPath: support.path)?.allObjects as? [String] ?? []).filter { $0.contains("-unreadable-") }
check(leftovers.isEmpty, "set aside as unreadable: \(leftovers.count)")
print("  songs: \(folders.count), playlists: \(PlaylistStore.load().count)")

// The safeguards themselves, on the fixture only.
if CommandLine.arguments.contains("--safeguards") {
    let key = folders[0], dir = stemsDir.appendingPathComponent(key)
    func asides(_ d: URL, _ p: String) -> Int { try! fm.contentsOfDirectory(atPath: d.path).filter { $0.hasPrefix("\(p)-unreadable-") }.count }

    try! UpdateBackup.make(in: support, build: "9.9-9")
    let backups = support.appendingPathComponent("MazutBackups")
    let made = try! fm.contentsOfDirectory(atPath: backups.path)
    let copy = backups.appendingPathComponent(made[0])
    for f in ["MazutStems/playlists.json", "MazutStems/\(key)/notes.json", "MazutStems/\(key)/practice.json",
              "MazutStems/\(key)/chord-edits.json", "MazutStems/\(key)/meta.json", "MazutLearning/folders.json"] {
        check(fm.contentsEqual(atPath: copy.appendingPathComponent(f).path, andPath: support.appendingPathComponent(f).path), "backup of \(f)")
    }
    check(made.count == 1 && made[0].hasSuffix("before-9.9-9"), "backup name")

    let lists = stemsDir.appendingPathComponent("playlists.json")
    var raw = json(lists) as! [Any]; raw.append(["id": "future", "title": "no name"])
    try! JSONSerialization.data(withJSONObject: raw).write(to: lists)
    let good = PlaylistStore.load(); _ = PlaylistStore.load(); PlaylistStore.save(good)
    check(good.count == raw.count - 1 && asides(stemsDir, "playlists") == 1, "one bad playlist: others stay, original kept once")

    try! Data("{broken".utf8).write(to: dir.appendingPathComponent("practice.json"))
    PracticeStore.save(PracticeStore.load(songID: key), songID: key)
    check(asides(dir, "practice") == 1, "broken practice.json kept")

    try! Data(#"{"name":"N","duration":"1","rating":5}"#.utf8).write(to: dir.appendingPathComponent("meta.json"))
    StemCache.setArtist(key: key, artist: "A")
    let meta = json(dir.appendingPathComponent("meta.json")) as! [String: Any]
    check(meta["rating"] as? Int == 5 && meta["name"] as? String == "N" && meta["artist"] as? String == "A", "meta keeps unknown values")

    try! StemCache.markUnfinished(key: key); StemCache.removeUnfinished()
    check(fm.fileExists(atPath: dir.appendingPathComponent("notes.json").path) && StemCache.stems(for: key) == nil, "unfinished separation keeps notes")
    let other = String(repeating: "2", count: 64); try! StemCache.markUnfinished(key: other); StemCache.removeUnfinished()
    check(StemCache.existingDirectory(for: other) == nil, "unfinished separation without user data is removed")
}
print(failures == 0 ? "  OK" : "  \(failures) FAILED")
exit(failures == 0 ? 0 : 1)
