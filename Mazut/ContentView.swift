//
//  ContentView.swift
//  Mazut
//

import SwiftUI
import PhotosUI
import UniformTypeIdentifiers
#if canImport(UIKit)
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif

/// Load an image from a file into a SwiftUI `Image` (cross-platform).
private func loadArtwork(_ url: URL) -> Image? {
#if canImport(UIKit)
    guard let img = UIImage(contentsOfFile: url.path) else { return nil }
    return Image(uiImage: img)
#elseif canImport(AppKit)
    guard let img = NSImage(contentsOfFile: url.path) else { return nil }
    return Image(nsImage: img)
#else
    return nil
#endif
}

/// Shared wallpaper behind all four tabs' root screens (Songs, Playlists,
/// Metronome, Learning). `List`s paint their own opaque background by
/// default, so each screen that uses one calls `.scrollContentBackground(.hidden)`
/// so this shows through around/behind their (still-opaque) row cards.
/// Placed inside each tab's own `NavigationStack` (not on the outer `TabView`)
/// since `NavigationStack` content otherwise sits on an opaque system background
/// that a `TabView`-level `.background()` can't show through.
struct TabBackgroundView: View {
    var body: some View {
        GeometryReader { geo in
            Image("TabBackground")
                .resizable()
                .aspectRatio(contentMode: .fill)
                .frame(width: geo.size.width, height: geo.size.height)
                .clipped()
                .blur(radius: 4)
                .overlay {
                    LinearGradient(
                        colors: [
                            Color.black.opacity(0.55),
                            Color.black.opacity(0.7),
                            Color.black.opacity(0.55),
                        ],
                        startPoint: .top, endPoint: .bottom
                    )
                }
        }
        .ignoresSafeArea()
    }
}

/// Something the user picked to be separated.
private enum ImportSource {
    case file(URL)
    /// From the photo library; loaded only when its turn comes (may download from iCloud).
    case video(PhotosPickerItem)
    /// Our own copy (`ImportFiles`), ready to be separated.
    case copied(URL)

    var name: String? {
        switch self {
        case .file(let url), .copied(let url): return url.deletingPathExtension().lastPathComponent
        case .video: return nil
        }
    }

    var isCopied: Bool {
        if case .copied = self { return true }
        return false
    }
}

struct ContentView: View {
    @Environment(\.scenePhase) private var scenePhase
    #if DEBUG
    @Environment(\.openURL) private var openURL
    /// External source for songs (opens in the browser). Debug builds only: it
    /// must not be compiled into anything that goes to App Store Connect.
    private let downloadURL = URL(string: "https://st-tancpol.ru/music")!
    #endif

    // Shared instance: SwiftUI can run a view's initializer multiple times,
    // and every `StemMixerEngine()` would re-bind the global bridges (remote
    // commands, Live Activity) to a new empty instance — see StemMixerEngine.shared.
    @State private var engine = StemMixerEngine.shared
    @State private var separator = DemucsSeparator()
    @State private var metronome = Metronome()
    @State private var timingCoach = TimingCoach()
    @AppStorage(TimingCoach.debugRecordingKey) private var timingDebugRecording = false
    /// Non-nil while the take summary sheet is up.
    @State private var timingSummary: TimingCoach.Summary?
    @State private var tuner = Tuner()
    @State private var stems: [Stem] = StemKind.allCases.map { Stem(kind: $0) }
    @State private var showImporter = false
    @State private var showVideoPicker = false
    @State private var pickedVideos: [PhotosPickerItem] = []
    /// Songs waiting to be separated, and where the current run is ("2 of 5").
    @State private var importQueue: [ImportSource] = []
    @State private var importIndex = 0
    @State private var importTotal = 0
    @State private var importTitle = ""
    @State private var loadError: String?
    @State private var separationTask: Task<Void, Never>?
    @State private var library: [CachedSong] = []
    /// Name of the currently loaded song (shown in the header instead of "Mazut").
    @State private var nowPlayingTitle: String?
    /// Key (id) of the currently playing song — for auto-advance to the next one.
    @State private var nowPlayingID: String?
    /// Library sort criterion (default: date). Persisted across launches.
    @AppStorage("librarySort") private var librarySortRaw = LibrarySort.date.rawValue
    /// "New artist" field in the Add to Playlist sheet.
    @State private var newArtistName = ""

    // MARK: - Playlists and playback queue

    @State private var playlists: [Playlist] = []
    @State private var selectedTab = 0
    /// Song for which the "Add to Playlist" sheet is open (swipe right).
    @State private var songToAdd: CachedSong?
    @State private var showNewPlaylistAlert = false
    @State private var newPlaylistName = ""
    /// Current playback queue and whether to advance to the next song when it finishes.
    @State private var playQueue: [CachedSong] = []
    @State private var autoAdvance = false
    /// Pause (seconds) between songs in the current playlist.
    @State private var playbackDelay = 0
    /// Task that waits out the pause, then plays the next song (cancelled on manual action).
    @State private var delayTask: Task<Void, Never>?
    /// Repeat the current song (independent of the queue/playlist).
    @State private var repeatEnabled = false
    /// Random pick of the next song from the queue, instead of the next one in order.
    @State private var shuffleEnabled = false
    /// Waveform of the current song for the timeline (nil while being built).
    @State private var waveformLevels: [UInt8]?
    /// Chords of the current song (ChordDetector), nil while analysing / unknown.
    @State private var chordTrack: ChordTrack?
    @State private var chordTask: Task<Void, Never>?
    /// The user's chord corrections for the current song (chord-edits.json).
    @State private var chordEdits: [ChordTrack.Segment] = []
    /// What the player shows: detection with the corrections laid over it. Kept,
    /// not computed on every render; `refreshShownChords()` after either changes.
    @State private var shownChords: ChordTrack?
    /// The user's notes for the current song, and their sheet.
    @State private var notebook = SongNotebook()
    @State private var showChordWheel = false
    /// What to open once the sheet that's up is gone (see `presentPlayerSheet`),
    /// and the song it was asked for.
    @State private var afterSheet: (songID: String?, open: () -> Void)?
    /// Runs `afterSheet` even if the closing sheet never reports back.
    @State private var afterSheetFallback: Task<Void, Never>?
    /// A sheet closed by `presentPlayerSheet` is still animating out.
    @State private var sheetClosing = false
    @State private var waveformTask: Task<Void, Never>?
    /// Short hint under the loop controls (e.g. why "Set B" was refused).
    @State private var loopHint: String?
    @State private var loopHintTask: Task<Void, Never>?
    /// Bumped on a refused loop action — drives the warning haptic.
    @State private var loopRejectCount = 0
    /// Player: loop / speed / metronome controls shown (false = collapsed, more room
    /// for the stems). Persisted across launches.
    /// Collapsed by default (new key, so an old stored "expanded" doesn't win).
    /// Plain @State, written through to UserDefaults on toggle: an @AppStorage
    /// change arrives via UserDefaults observation, outside withAnimation's
    /// transaction, so the panel just popped in while only the toggle animated.
    @State private var playerControlsExpanded =
        UserDefaults.standard.bool(forKey: Self.playerControlsExpandedKey)
    private static let playerControlsExpandedKey = "playerControlsExpandedV2"

    // MARK: - Song tempo (metronome)

    /// Tempo detected for the current song (nil = unknown / still detecting).
    @State private var detectedBPM: Double?
    /// Metronome tempo the user picked for the current song (overrides detection).
    @State private var songBPM: Int?
    @State private var tempoTask: Task<Void, Never>?
    /// TempoDetector version that analysed the current song (see PracticeSettings).
    @State private var tempoVersion: Int?
    /// Metronome tab's BPM before a song was opened — restored on leaving the player,
    /// so songs don't overwrite the plain metronome's tempo.
    @State private var bpmBeforePlayer: Int?

    var body: some View {
        // The tabs stay in the hierarchy while the player covers them: swapping
        // one for the other (if/else) rebuilt the tabs on every return from a
        // song, so the Songs list lost its scroll position.
        ZStack {
            tabs
                .allowsHitTesting(!engine.isLoaded)
                .accessibilityHidden(engine.isLoaded)
            if engine.isLoaded {
                playerView
                    // Opaque, so the tabs underneath never show through.
                    .background(Color(.systemBackground).ignoresSafeArea())
            }
        }
        // Dark everywhere — the tabs' wallpaper is dark (light-mode near-black text
        // is unreadable on it) and the player matches the rest of the app. Set on
        // the outer ZStack, not on `tabs`, so the player gets it too.
        .preferredColorScheme(.dark)
        .onAppear {
            resumeImports()
            takeInbox()   // after it: it would take these copies for leftovers
            library = StemCache.library()
            playlists = PlaylistStore.load()
            engine.onPlaybackFinished = { playNext() }
            engine.onRemoteNext = { playNextManual() }
            engine.onRemotePrevious = { playPrevious() }
            engine.onLoopEdited = { savePractice() }
        }
        // Leaving the foreground: write a loop nudge still waiting out its
        // debounce now — the app may be suspended or killed before it fires.
        .onChange(of: scenePhase) { _, phase in
            if phase != .active { engine.flushPendingLoopSave() }
        }
        // The metronome follows the song's speed (rate resets to 1 on unload,
        // so the Metronome tab is back at the plain BPM).
        .onChange(of: engine.rate, initial: true) { _, rate in
            metronome.tempoScale = Double(rate)
        }
        .fileImporter(
            isPresented: $showImporter,
            allowedContentTypes: [.audio, .movie],
            allowsMultipleSelection: true
        ) { result in
            switch result {
            case .success(let urls): importSongs(urls.map { .file($0) })
            case .failure(let error): loadError = error.localizedDescription
            }
        }
        .photosPicker(isPresented: $showVideoPicker, selection: $pickedVideos,
                      maxSelectionCount: 10, matching: .videos)
        .onChange(of: pickedVideos) { _, items in
            guard !items.isEmpty else { return }
            pickedVideos = []
            importSongs(items.map { .video($0) })
        }
        // "Open in Mazut". What arrived before this view existed is taken in onAppear.
        .onChange(of: SongInbox.shared.urls) { takeInbox() }
        .task {
            let added = await Task.detached { DemoSongs.installIfNeeded() }.value
            if added { library = StemCache.library() }
        }
        .alert("Error", isPresented: .constant(loadError != nil)) {
            Button("OK") { loadError = nil }
        } message: {
            Text(loadError ?? "")
        }
        .sheet(item: $songToAdd) { song in
            addToPlaylistSheet(song)
        }
        .overlay { if separationTask != nil { separationOverlay } }
    }

    // MARK: - Tabs (bottom menu)

    private var tabs: some View {
        TabView(selection: $selectedTab) {
            libraryTab
                .tabItem { Label("Songs", systemImage: "plus.circle.fill") }
                .tag(0)
            playlistsTab
                .tabItem { Label("Playlists", systemImage: "music.note.list") }
                .tag(1)
            metronomeTab
                .tabItem { Label("Metronome", systemImage: "metronome") }
                .tag(2)
            LearningTab()
                // For the practice drills, which silence it before listening.
                .environment(metronome)
                .tabItem { Label("Learning", systemImage: "graduationcap") }
                .tag(3)
            // tunerTab
            //     .tabItem { Label("Tuner", systemImage: "tuningfork") }
            //     .tag(4)
        }
        .onChange(of: selectedTab) { _, newValue in
            // The tuner and the timing coach only record while their tab is open.
            if newValue != 4 { tuner.stop() }
            if newValue != 2 { timingCoach.stop() }
        }
    }

    // MARK: - Tab: Songs (library "Previously separated" + adding new ones)

    private var libraryTab: some View {
        NavigationStack {
            ZStack {
                TabBackgroundView()
                Group {
                    if library.isEmpty { emptyState } else { libraryView }
                }
            }
            .tabHeader("Mazut", showsMenu: true)
        }
    }

    private var libraryView: some View {
        let songs = sortedLibrary
        return List {
                Section {
                    ForEach(songs) { song in
                        Button {
                            // Queue = the whole (sorted) library → manual switching works,
                            // but without auto-advance at the end of the song.
                            playbackDelay = 0
                            openCached(song, queue: songs, autoAdvance: false)
                        } label: {
                            SongRow(song: song)
                                .contentShape(Rectangle())
                        }
                        .swipeActions(edge: .leading, allowsFullSwipe: true) {
                            Button {
                                songToAdd = song
                            } label: {
                                Label("To playlist", systemImage: "text.badge.plus")
                            }
                            .tint(.green)
                        }
                    }
                    .onDelete { offsets in
                        for i in offsets { StemCache.delete(key: songs[i].id) }
                        library = StemCache.library()
                    }
                } header: {
                    HStack {
                        Text("Previously separated")
                        Spacer()
                        Menu {
                            Picker("Sort", selection: $librarySortRaw) {
                                ForEach(LibrarySort.allCases) { sort in
                                    Label(sort.label, systemImage: sort.systemImage)
                                        .tag(sort.rawValue)
                                }
                            }
                        } label: {
                            Label("Sort", systemImage: "arrow.up.arrow.down")
                                .labelStyle(.iconOnly)
                        }
                    }
                } footer: {
                    let total = library.reduce(Int64(0)) { $0 + $1.size }
                    Text("\(library.count) \(songPlural(library.count)) · total \(total.formatted(.byteCount(style: .file)))")
                }
                // `scrollContentBackground(.hidden)` only clears the scroll view's
                // own backdrop; each row still paints the grouped-background grey
                // on top of it. This is what lets the wallpaper through.
                .listRowBackground(Color.clear)
                // Row content inset. On its own this measures from the inset-group
                // card's edge, not the screen's — the `contentMargins` below is
                // what removes that outer margin so 10 really is 10.
                .listRowInsets(EdgeInsets(top: 8, leading: Self.listSideInset,
                                          bottom: 8, trailing: Self.listSideInset))
            }
        .listStyle(.insetGrouped)
        .scrollContentBackground(.hidden)
        // Drops the inset-grouped section's own side margin, which would otherwise
        // stack on top of the row insets and land the content near 30 pt.
        .contentMargins(.horizontal, 0, for: .scrollContent)
        .scrollIndicators(.hidden)
        // Not stacked below the list any more. `safeAreaInset` does both halves of
        // what a floating button needs: it draws the button over the scroll view,
        // so rows pass behind it and the blur has something to blur, *and* it
        // insets the scroll content by the button's height, so the last song can
        // still be scrolled clear instead of sitting under it forever.
        .safeAreaInset(edge: .bottom, spacing: 0) {
            addNewMenu
        }
    }

    /// "Add new" menu (separate / download). Floats over the library — the
    /// `safeAreaInset` in `libraryView` is what places it.
    private var addNewMenu: some View {
        Menu {
            Button {
                showImporter = true
            } label: {
                Label("Separate songs", systemImage: "wand.and.stars")
            }
            Button {
                showVideoPicker = true
            } label: {
                Label("From your videos", systemImage: "video")
            }
            #if DEBUG
            Button {
                openURL(downloadURL)
            } label: {
                Label("Download songs", systemImage: "globe")
            }
            #endif
        } label: {
            Label("Add new", systemImage: "plus")
                .font(.headline)
                .foregroundStyle(.white)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 14)
                .background {
                    // Material underneath, colour over it at partial opacity. The
                    // order matters: a solid fill would have nothing to see
                    // through, and the blur would be invisible. The hairline keeps
                    // the edge legible where a pale row passes behind it.
                    RoundedRectangle(cornerRadius: 30, style: .continuous)
                        .fill(.ultraThinMaterial)
                        .overlay {
                            RoundedRectangle(cornerRadius: 30, style: .continuous)
                                .fill(Color("mazut_red"))
                        }
                        .overlay {
                            RoundedRectangle(cornerRadius: 30, style: .continuous)
                                .strokeBorder(Color.white.opacity(0.18), lineWidth: 0.5)
                        }
                        .shadow(color: .black.opacity(0.35), radius: 10, y: 4)
                }
        }
        .buttonStyle(.plain)
        // Lines the button up with the floating tab bar below it. Measured rather
        // than guessed — the system gives no constant for it — off a screenshot:
        // the bar's capsule runs 339 pt wide on a 375 pt screen.
        .padding(.horizontal, Self.floatingBarInset)
        .padding(.bottom, 8)
    }

    /// Side inset the system's floating tab bar uses. The one number to nudge if
    /// the button and the bar ever drift apart.
    private static let floatingBarInset: CGFloat = 18
    /// Side inset for the library rows.
    private static let listSideInset: CGFloat = 18

    // MARK: - Artists (recognised songs, grouped)

    /// Grouping key for a song's artist (case-insensitive; "" = unknown artist).
    nonisolated private static func artistKey(_ song: CachedSong) -> String {
        song.artist.lowercased()
    }

    /// Artists A–Z with display name and song count. Only recognised songs —
    /// ones without an artist aren't grouped.
    private var artistGroups: [(key: String, name: String, count: Int)] {
        Dictionary(grouping: library.filter { !$0.artist.isEmpty }, by: Self.artistKey)
            .map { key, songs in (key: key, name: songs[0].artist, count: songs.count) }
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    /// An artist's songs, in the library's sort order.
    private func songs(byArtist key: String) -> [CachedSong] {
        sortedLibrary.filter { Self.artistKey($0) == key }
    }

    /// Give a song an artist (stored in its meta.json) and reload the library.
    private func assignArtist(_ artist: String, to song: CachedSong) {
        let trimmed = artist.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty else { return }
        StemCache.setArtist(key: song.id, artist: trimmed)
        library = StemCache.library()
    }

    // MARK: - Tab: Playlists

    private var playlistsTab: some View {
        NavigationStack {
            ZStack {
                TabBackgroundView()
                playlistsContent
            }
            .tabHeader("Playlists") {
                Button {
                    newPlaylistName = ""
                    showNewPlaylistAlert = true
                } label: {
                    Image(systemName: "plus")
                }
                .accessibilityLabel("New Playlist")
            }
            .alert("New Playlist", isPresented: $showNewPlaylistAlert) {
                TextField("Name", text: $newPlaylistName)
                Button("Cancel", role: .cancel) {}
                Button("Create") { _ = createPlaylist(newPlaylistName) }
            }
        }
    }

    private var playlistsContent: some View {
        let artists = artistGroups
        return Group {
            if playlists.isEmpty && artists.isEmpty {
                playlistsEmptyState
            } else {
                List {
                    Section("Playlists") {
                        if playlists.isEmpty {
                            Text("Create a playlist with +, then add songs by swiping right in the Songs tab.")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                        ForEach(playlists) { playlist in
                            NavigationLink {
                                PlaylistDetailView(
                                    playlistID: playlist.id,
                                    playlists: $playlists,
                                    library: library,
                                    onPlay: { song, queue, delay in
                                        playbackDelay = delay
                                        openCached(song, queue: queue, autoAdvance: true, autoPlay: true)
                                    }
                                )
                            } label: {
                                playlistRow(playlist)
                            }
                        }
                        .onDelete { offsets in deletePlaylists(offsets) }
                    }
                    // Automatic, one per artist of the recognised songs.
                    if !artists.isEmpty {
                        Section("Artists") {
                            ForEach(artists, id: \.key) { artist in
                                NavigationLink {
                                    artistDetail(key: artist.key)
                                } label: {
                                    artistRow(name: artist.name, count: artist.count)
                                }
                            }
                        }
                    }
                }
                .scrollContentBackground(.hidden)
            }
        }
    }

    private func artistRow(name: String, count: Int) -> some View {
        HStack(spacing: 12) {
            Image(systemName: "person.fill")
                .foregroundStyle(Color.accentColor)
            VStack(alignment: .leading, spacing: 2) {
                Text(name)
                    .font(.body)
                Text("\(count) \(songPlural(count))")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    /// An artist's songs, played like a playlist (auto-advance through them).
    private func artistDetail(key: String) -> some View {
        let songs = songs(byArtist: key)
        return List {
            ForEach(songs) { song in
                Button {
                    playbackDelay = 0
                    openCached(song, queue: songs, autoAdvance: true, autoPlay: true)
                } label: {
                    SongRow(song: song)
                        .contentShape(Rectangle())
                }
            }
        }
        .navigationTitle(songs.first?.artist ?? "Artist")
        .navigationBarTitleDisplayMode(.inline)
    }

    private var playlistsEmptyState: some View {
        VStack(spacing: 16) {
            Image(systemName: "music.note.list")
                .font(.system(size: 56))
                .foregroundStyle(.secondary)
            Text("No playlists")
                .font(.title2.bold())
            Text("Create a playlist, then add songs by swiping right in the Songs tab.")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 40)
            Button {
                newPlaylistName = ""
                showNewPlaylistAlert = true
            } label: {
                Label("New Playlist", systemImage: "plus")
                    .font(.headline)
            }
            .buttonStyle(.borderedProminent)
        }
    }

    private func playlistRow(_ playlist: Playlist) -> some View {
        HStack(spacing: 12) {
            Image(systemName: "music.note.list")
                .foregroundStyle(Color.accentColor)
            VStack(alignment: .leading, spacing: 2) {
                Text(playlist.name)
                    .font(.body)
                Text("\(playlist.songIDs.count) \(songPlural(playlist.songIDs.count))")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    // MARK: - Tab: Metronome (placeholder)

    private var metronomeTab: some View {
        NavigationStack {
            ZStack {
                TabBackgroundView()
                metronomeContent
            }
            .tabHeader("Metronome")
        }
        .sheet(item: $timingSummary) { summary in
            TimingSummarySheet(summary: summary)
        }
    }

    private var metronomeContent: some View {
        // Scrolls: with the drum grooves and the timing check the column no
        // longer fits on a small phone.
        ScrollView {
            VStack(spacing: 22) {
                // Tempo
                VStack(spacing: 2) {
                    Text("\(metronome.bpm)")
                        .font(.system(size: 76, weight: .bold, design: .rounded))
                        .monospacedDigit()
                        .contentTransition(.numericText())
                    Text("BPM")
                        .font(.headline)
                        .foregroundStyle(.secondary)
                }

                // Beat indicator
                HStack(spacing: 14) {
                    ForEach(0..<metronome.activeBeatsPerMeasure, id: \.self) { i in
                        Circle()
                            .fill(beatColor(i))
                            .frame(width: 18, height: 18)
                            .scaleEffect(metronome.activeBeatsPerMeasure > 1
                                         && metronome.isRunning && i == metronome.currentBeat ? 1.35 : 1)
                            .animation(.easeOut(duration: 0.08), value: metronome.currentBeat)
                    }
                }
                .frame(height: 28)

                // Tempo adjustment
                HStack(spacing: 20) {
                    Button { metronome.bpm = max(40, metronome.bpm - 1) } label: {
                        Image(systemName: "minus.circle.fill").font(.largeTitle)
                    }
                    Slider(
                        value: Binding(
                            get: { Double(metronome.bpm) },
                            set: { metronome.bpm = Int($0.rounded()) }
                        ),
                        in: 40...240, step: 1
                    )
                    Button { metronome.bpm = min(240, metronome.bpm + 1) } label: {
                        Image(systemName: "plus.circle.fill").font(.largeTitle)
                    }
                }
                .buttonStyle(.plain)
                .padding(.horizontal)

                // Time signature (number of beats) — a fixed groove brings its own.
                Picker("Time signature", selection: $metronome.beatsPerMeasure) {
                    ForEach([1, 2, 3, 4, 6], id: \.self) { n in
                        Text(n == 1 ? "1/1" : "\(n)/4").tag(n)
                    }
                }
                .pickerStyle(.segmented)
                .disabled(grooveOverridesTimeSignature)
                .opacity(grooveOverridesTimeSignature ? 0.4 : 1)
                .padding(.horizontal)

                // Sound: synthetic click or drum kit (kick on the accent, hi-hat elsewhere)
                Picker("Sound", selection: $metronome.sound) {
                    ForEach(MetronomeSound.allCases) { s in
                        Label(s.label, systemImage: s.symbol).tag(s)
                    }
                }
                .pickerStyle(.segmented)
                .padding(.horizontal)

                // Groove — only meaningful for the drum kit.
                if metronome.sound == .drums {
                    groovePicker
                        .padding(.horizontal)
                        .transition(.opacity.combined(with: .move(edge: .top)))
                }

                // Start / Stop
                Button {
                    metronome.toggle()
                    if !metronome.isRunning { stopListeningAndReport() }
                } label: {
                    Label(metronome.isRunning ? "Stop" : "Start",
                          systemImage: metronome.isRunning ? "stop.fill" : "play.fill")
                        .font(.title3.bold())
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                }
                .buttonStyle(.borderedProminent)
                .tint(metronome.isRunning ? .red : .accentColor)
                .padding(.horizontal)

                timingSection
                    .padding(.horizontal)
            }
            .padding(.horizontal)
            
        }
        .scrollBounceBehavior(.basedOnSize)
        .animation(.easeInOut(duration: 0.2), value: metronome.sound)
        .animation(.easeInOut(duration: 0.2), value: timingCoach.isListening)
        // Picking a groove picks what you'll play along with it: a triplet or
        // 16th groove graded on 8ths would be half a step off on every note.
        // Only on a change, so the picker stays the player's to override.
        .onChange(of: metronome.groove) { matchSubdivisionToGroove() }
        .onChange(of: metronome.sound) { matchSubdivisionToGroove() }
    }

    private func matchSubdivisionToGroove() {
        guard metronome.sound == .drums, !timingCoach.isListening,
              let steps = metronome.groove.pattern?.stepsPerBeat,
              let subdivision = TimingCoach.Subdivision(rawValue: max(steps, 2)) else { return }
        timingCoach.subdivision = subdivision
    }

    // MARK: - Timing check (microphone)

    /// Grades what you play against the click grid. The coach decides by itself
    /// what the current route allows (headphones, the phone's speaker, or a
    /// refusal), so the UI gates on nothing beyond the metronome actually running.
    private var timingSection: some View {
        VStack(spacing: 10) {
            Button {
                if timingCoach.isListening {
                    stopListeningAndReport()
                } else {
                    timingCoach.start(metronome: metronome)
                }
            } label: {
                Label(timingCoach.isListening
                        ? (timingCoach.mode == .calibration ? "Cancel calibration" : "Stop listening")
                        : "Check my timing",
                      systemImage: timingCoach.isListening ? "waveform" : "mic")
                    .font(.subheadline.bold())
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 8)
            }
            .buttonStyle(.bordered)
            .tint(timingCoach.isListening ? .green : .accentColor)
            .disabled(!metronome.isRunning)

            if timingCoach.permissionDenied {
                Text("Microphone access is off — turn it on in Settings › Mazut.")
                    .font(.caption)
                    .foregroundStyle(.red)
                    .multilineTextAlignment(.center)
            } else if let failure = timingCoach.failure, !timingCoach.isListening {
                Text(failure)
                    .font(.caption)
                    .foregroundStyle(.red)
                    .multilineTextAlignment(.center)
            } else if timingCoach.isListening {
                if timingCoach.mode == .calibration { calibrationReadout } else { timingReadout }
            } else {
                Label("Play along with the click — each note gets measured against it. Headphones measure most precisely; over the phone's speaker, let four clicks pass first.",
                      systemImage: "headphones")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }

            if !timingCoach.isListening {
                subdivisionRow
                calibrationRow
                debugRecordingRow
            }
        }
    }

    /// What you play between the clicks, so those notes are measured where they
    /// belong — and whether they count at all. Only between takes: the coach
    /// reads it per note, and a take graded on two grids means nothing.
    private var subdivisionRow: some View {
        VStack(spacing: 6) {
            Picker("Playing", selection: $timingCoach.subdivision) {
                ForEach(TimingCoach.Subdivision.allCases) { Text($0.label).tag($0) }
            }
            .pickerStyle(.segmented)
            Toggle("Grade only notes on the click", isOn: $timingCoach.gradesBeatsOnly)
                .font(.caption)
            Text(timingCoach.gradesBeatsOnly
                    ? "Notes between the clicks are heard but left out of the score."
                    : "Notes between the clicks are measured against the \(timingCoach.subdivision.label.lowercased()) grid.")
                .font(.caption2)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
    }

    /// The last take's recording, while the hidden debug switch (Settings ›
    /// tap the version five times) is on.
    @ViewBuilder
    private var debugRecordingRow: some View {
        if timingDebugRecording, !timingCoach.lastRecording.isEmpty {
            ShareLink(items: timingCoach.lastRecording) {
                Label("Share last recording", systemImage: "square.and.arrow.up")
            }
            .font(.caption.bold())
        }
    }

    /// Headphones (Bluetooth above all) add delay the system doesn't report, so
    /// every note would read late by the same amount. Calibrating measures it
    /// once per pair of headphones and takes it off every note.
    private var calibrationRow: some View {
        VStack(spacing: 6) {
            if let message = timingCoach.calibrationMessage {
                Text(message)
                    .font(.caption)
                    .foregroundStyle(.green)
                    .multilineTextAlignment(.center)
            } else if let calibration = timingCoach.currentCalibration {
                let value = Int(calibration.offsetMs.rounded())
                Text("\(calibration.routeName): calibrated, \(value > 0 ? "+" : "")\(value) ms")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            } else {
                Text("Every note reads late by about the same amount? Calibrate your headphones.")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            HStack(spacing: 16) {
                Button {
                    timingCoach.start(metronome: metronome, calibrate: true)
                } label: {
                    Label(timingCoach.currentCalibration == nil ? "Calibrate headphones" : "Recalibrate",
                          systemImage: "dial.medium")
                }
                if timingCoach.currentCalibration != nil {
                    Button("Reset", role: .destructive) { timingCoach.resetCalibration() }
                }
            }
            .font(.caption.bold())
            .buttonStyle(.borderless)
            .disabled(!metronome.isRunning)
        }
    }

    private var calibrationReadout: some View {
        VStack(spacing: 8) {
            inputMeter
            Text("Play short, sharp notes exactly on the click")
                .font(.subheadline)
            ProgressView(value: Double(timingCoach.calibrationCount),
                         total: Double(TimingCoach.calibrationNotes + TimingCoach.calibrationLeadIn))
                .frame(maxWidth: 200)
            Text("\(timingCoach.calibrationCount) / \(TimingCoach.calibrationNotes + TimingCoach.calibrationLeadIn) notes")
                .font(.caption.monospacedDigit())
                .foregroundStyle(.secondary)
        }
    }

    /// A microphone reading zero is how a dead microphone shows itself.
    private var inputMeter: some View {
        ProgressView(value: Double(min(timingCoach.inputLevel * 3, 1)))
            .progressViewStyle(.linear)
            .tint(timingCoach.inputLevel > 0.01 ? .green : .gray)
            .frame(maxWidth: 160)
    }

    private var timingReadout: some View {
        VStack(spacing: 8) {
            // Shows the microphone is actually hearing something, so "no
            // readings" can be told apart from "no signal".
            inputMeter

            if let heard = timingCoach.clickLearningProgress {
                // Speaker take: the coach is learning the click's sound and
                // needs to hear it alone first.
                VStack(spacing: 6) {
                    Label("Don't play yet — listen to \(timingCoach.clickLearningNeeded) clicks",
                          systemImage: "hand.raised.fill")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.orange)
                    HStack(spacing: 8) {
                        ForEach(0..<timingCoach.clickLearningNeeded, id: \.self) { step in
                            Circle()
                                .fill(step < heard ? Color.orange : Color.secondary.opacity(0.3))
                                .frame(width: 8, height: 8)
                        }
                    }
                }
                .animation(.easeOut(duration: 0.15), value: heard)
            } else if let hit = timingCoach.lastHit {
                Text(deviationText(hit.deviationMs))
                    .font(.title3.weight(.semibold).monospacedDigit())
                    .foregroundStyle(hit.isOnTime ? Color.green : Color.orange)
                    .contentTransition(.numericText())
            } else {
                Text("Play along…")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }

            TimingTapeChart(hits: timingCoach.hits)
                .frame(height: 132)
                // Not `hits.count`: it stops changing once the tape is full, so
                // the animation would die exactly when scrolling begins.
                .animation(.easeOut(duration: 0.15), value: timingCoach.hits.last?.index)

            if let accuracy = timingCoach.accuracy, let offset = timingCoach.averageOffsetMs {
                Text("\(Int((accuracy * 100).rounded()))% of the last \(timingCoach.scoredCount) on the beat · \(tendencyText(offset))")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            if timingCoach.clickOverloading {
                Label("The click is overloading the microphone — turn the volume down a little.",
                      systemImage: "speaker.wave.3.fill")
                    .font(.caption)
                    .foregroundStyle(.orange)
                    .multilineTextAlignment(.center)
            }

            // Which stage is alive — notes heard vs. notes actually measured.
            Text(timingStatusText)
                .font(.caption2)
                .foregroundStyle(.tertiary)
        }
    }

    private var timingStatusText: String {
        let rate = timingCoach.inputSampleRate > 0
            ? "\(Int((timingCoach.inputSampleRate / 1000).rounded())) kHz"
            : "no input"
        // The output figure is the one correction nobody checks: if every note
        // reads late by the same amount on Bluetooth, this is where to look.
        let output = timingCoach.outputLatencyMs.map { " · output \(Int($0.rounded())) ms" } ?? ""
        let calibrated = timingCoach.appliedOffsetMs != 0
            ? " · calibrated \(Int(timingCoach.appliedOffsetMs.rounded())) ms" : ""
        let speaker = timingCoach.clickMasking ? "speaker · " : ""
        return "\(speaker)mic \(rate) · notes \(timingCoach.detectedNotes) · measured \(timingCoach.gradedNotes)\(output)\(calibrated)"
    }

    /// "+18 ms · late" — sign included, so early/late is readable at a glance.
    private func deviationText(_ ms: Double) -> String {
        let value = Int(ms.rounded())
        let signed = value > 0 ? "+\(value)" : "\(value)"
        if abs(ms) <= TimingCoach.toleranceMs { return "\(signed) ms · on time" }
        return "\(signed) ms · \(value < 0 ? "early" : "late")"
    }

    /// The systematic part of the error, averaged over the recent notes.
    private func tendencyText(_ ms: Double) -> String {
        guard abs(ms) > 8 else { return "steady" }
        return ms < 0 ? "rushing by \(Int(-ms.rounded())) ms" : "dragging by \(Int(ms.rounded())) ms"
    }

    /// Stop the timing check and show the take summary — but only when the user
    /// ended it themselves and only if the take was long enough to say anything.
    /// A stop from a tab change or an unplugged cable raises no sheet.
    private func stopListeningAndReport() {
        timingSummary = timingCoach.stop(reason: .user)
    }

    /// A groove other than `.basic` fixes its own bar length, so the time
    /// signature picker has nothing to say while one is selected.
    private var grooveOverridesTimeSignature: Bool {
        metronome.sound == .drums && metronome.groove.beats != nil
    }

    /// Horizontal chips of drum grooves. `Basic` follows the time signature
    /// picker; the others show the bar length they bring with them.
    private var groovePicker: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(DrumGroove.allCases) { g in
                    let selected = metronome.groove == g
                    let beats = g.beats ?? metronome.beatsPerMeasure
                    Button {
                        metronome.groove = g
                    } label: {
                        VStack(spacing: 1) {
                            Text(g.label).font(.subheadline.weight(.medium))
                            Text(beats == 1 ? "1/1" : "\(beats)/4")
                                .font(.caption2)
                                .foregroundStyle(selected ? Color.white.opacity(0.8) : Color.secondary)
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 7)
                        .background(Capsule().fill(selected ? Color.accentColor : Color.gray.opacity(0.18)))
                        .foregroundStyle(selected ? Color.white : Color.primary)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 2)
        }
    }

    /// Beat dot color: the active beat lights up (first one red, others accent).
    /// In 1/1 the color doesn't change per beat — it stays constant while running.
    private func beatColor(_ i: Int) -> Color {
        if metronome.activeBeatsPerMeasure == 1 {
            return metronome.isRunning ? .accentColor : Color.gray.opacity(0.3)
        }
        if metronome.isRunning && i == metronome.currentBeat {
            return i == 0 ? .red : .accentColor
        }
        return Color.gray.opacity(0.3)
    }

    // MARK: - Tab: Tuner (guitar tuner)

    /// In tune when there is a signal and the deviation is less than 5 cents.
    private var tunerInTune: Bool { tuner.hasSignal && abs(tuner.cents) < 5 }

    private var tunerTab: some View {
        NavigationStack {
            VStack(spacing: 28) {
                // Tuning selection
                Picker("Tuning", selection: $tuner.tuning) {
                    ForEach(GuitarTuning.all) { Text($0.name).tag($0) }
                }
                .pickerStyle(.menu)

                Spacer()

                // Large note + deviation
                VStack(spacing: 4) {
                    Text(tuner.hasSignal ? tuner.noteNameWithOctave : "—")
                        .font(.system(size: 88, weight: .bold, design: .rounded))
                        .foregroundStyle(tunerInTune ? Color.green : .primary)
                        .contentTransition(.numericText())
                        .animation(.easeOut(duration: 0.12), value: tuner.midiNote)
                    Text(tuner.hasSignal
                         ? "\(tuner.cents >= 0 ? "+" : "")\(Int(tuner.cents.rounded())) c · \(Int(tuner.frequency.rounded())) Hz"
                         : "play a string")
                        .font(.headline)
                        .monospacedDigit()
                        .foregroundStyle(.secondary)
                }

                centsMeter

                // Target strings (hidden in chromatic mode)
                if !tuner.tuning.isChromatic {
                    let nearest = tuner.hasSignal
                        ? tuner.tuning.nearestString(toMidi: tuner.midiNote) : nil
                    HStack(spacing: 10) {
                        ForEach(Array(tuner.tuning.strings.enumerated()), id: \.offset) { idx, midi in
                            Text(Tuner.noteName(forMidi: midi, withOctave: true))
                                .font(.subheadline.bold())
                                .monospacedDigit()
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 10)
                                .background(stringChipColor(isNearest: idx == nearest))
                                .foregroundStyle(idx == nearest ? .white : .primary)
                                .clipShape(RoundedRectangle(cornerRadius: 8))
                        }
                    }
                }

                if tuner.permissionDenied {
                    Text("Microphone access was denied. Enable it in Settings → Mazut → Microphone.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                }

                Spacer()
            }
            .padding()
            .navigationTitle("Tuner")
            .onAppear { tuner.start() }
            .onDisappear { tuner.stop() }
        }
    }

    /// Horizontal cents meter: center = in tune, needle slides left/right.
    private var centsMeter: some View {
        GeometryReader { geo in
            let w = geo.size.width
            let frac = max(-1, min(1, tuner.cents / 50))   // −50…+50 c → −1…+1
            ZStack(alignment: .leading) {
                Capsule()
                    .fill(Color.gray.opacity(0.2))
                    .frame(height: 6)
                    .frame(maxHeight: .infinity, alignment: .center)
                // Center mark
                Rectangle()
                    .fill(Color.secondary)
                    .frame(width: 2)
                    .position(x: w / 2, y: geo.size.height / 2)
                // Needle
                Circle()
                    .fill(tunerInTune ? Color.green : Color.accentColor)
                    .frame(width: 22, height: 22)
                    .position(x: w / 2 + CGFloat(frac) * (w / 2 - 11),
                              y: geo.size.height / 2)
                    .opacity(tuner.hasSignal ? 1 : 0.25)
                    .animation(.easeOut(duration: 0.08), value: tuner.cents)
            }
        }
        .frame(height: 44)
        .padding(.horizontal)
    }

    private func stringChipColor(isNearest: Bool) -> Color {
        guard isNearest else { return Color.gray.opacity(0.15) }
        return tunerInTune ? .green : .accentColor
    }

    // MARK: - "Add to Playlist" (swipe right)

    private func addToPlaylistSheet(_ song: CachedSong) -> some View {
        NavigationStack {
            List {
                Section("New Playlist") {
                    HStack {
                        TextField("Name", text: $newPlaylistName)
                        Button("Add") {
                            let pl = createPlaylist(newPlaylistName)
                            addSong(song, to: pl)
                            songToAdd = nil
                        }
                        .disabled(newPlaylistName.trimmingCharacters(in: .whitespaces).isEmpty)
                    }
                }
                if !playlists.isEmpty {
                    Section("Existing") {
                        ForEach(playlists) { pl in
                            Button {
                                addSong(song, to: pl)
                                songToAdd = nil
                            } label: {
                                HStack {
                                    Text(pl.name)
                                        .foregroundStyle(.primary)
                                    Spacer()
                                    if pl.songIDs.contains(song.id) {
                                        Image(systemName: "checkmark")
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
                artistsSection(for: song)
            }
            .navigationTitle("Add to Playlist")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { songToAdd = nil }
                }
            }
            .onAppear { newPlaylistName = ""; newArtistName = "" }
        }
    }

    /// Add to Playlist sheet: the song's artist (one per song) — tap another one to
    /// move the song to it, or type a new one. Reads the song from `library`, not
    /// the sheet's snapshot, so the checkmark follows a change made here.
    private func artistsSection(for song: CachedSong) -> some View {
        let current = library.first { $0.id == song.id } ?? song
        let currentKey = Self.artistKey(current)
        return Section {
            ForEach(artistGroups, id: \.key) { artist in
                Button {
                    if artist.key != currentKey { assignArtist(artist.name, to: song) }
                    songToAdd = nil
                } label: {
                    HStack {
                        Text(artist.name)
                            .foregroundStyle(.primary)
                        Spacer()
                        if artist.key == currentKey {
                            Image(systemName: "checkmark")
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }
            HStack {
                TextField("New artist", text: $newArtistName)
                Button("Set") {
                    assignArtist(newArtistName, to: song)
                    newArtistName = ""
                    songToAdd = nil
                }
                .disabled(newArtistName.trimmingCharacters(in: .whitespaces).isEmpty)
            }
            // Only when one is stored (set here or from the file's tag); a song
            // named "Artist - Title" falls back to that name afterwards.
            if !current.storedArtist.isEmpty {
                Button("Remove Artist", role: .destructive) {
                    StemCache.setArtist(key: song.id, artist: "")
                    library = StemCache.library()
                    songToAdd = nil
                }
            }
        } header: {
            Text("Artists")
        } footer: {
            Text("A song has one artist; it shows up under that artist in Playlists.")
        }
    }

    // MARK: - Playlist mutations

    @discardableResult
    private func createPlaylist(_ name: String) -> Playlist {
        let trimmed = name.trimmingCharacters(in: .whitespaces)
        let pl = Playlist(id: UUID().uuidString,
                          name: trimmed.isEmpty ? "Playlist" : trimmed,
                          songIDs: [])
        playlists.append(pl)
        PlaylistStore.save(playlists)
        return pl
    }

    private func addSong(_ song: CachedSong, to playlist: Playlist) {
        guard let idx = playlists.firstIndex(where: { $0.id == playlist.id }) else { return }
        guard !playlists[idx].songIDs.contains(song.id) else { return }
        playlists[idx].songIDs.append(song.id)
        PlaylistStore.save(playlists)
    }

    private func deletePlaylists(_ offsets: IndexSet) {
        playlists.remove(atOffsets: offsets)
        PlaylistStore.save(playlists)
    }

    // MARK: - Player (shown while a song is loaded)

    private var playerView: some View {
        NavigationStack {
            VStack(spacing: 0) {
                transportBar
                Divider()
                stemList
            }
            .navigationTitle(nowPlayingTitle ?? "Mazut")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button { backToList() } label: {
                        Label("Back", systemImage: "chevron.left")
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        if notebook.isPresented { notebook.showList() }
                        else { presentPlayerSheet { notebook.showList() } }
                    } label: {
                        Label("Notes", systemImage: "square.and.pencil")
                    }
                }
            }
        }
        .sheet(isPresented: $notebook.isPresented, onDismiss: runAfterSheet) {
            SongNotesSheet(engine: engine, notebook: notebook)
        }
    }

    /// The notes and the circle of fifths leave the player usable behind them, but
    /// SwiftUI shows one sheet at a time: opening another silently did nothing.
    /// Close the one that's up first and open the next when it's gone.
    private func presentPlayerSheet(_ open: @escaping () -> Void) {
        guard notebook.isPresented || showChordWheel || sheetClosing else { return open() }
        // A second tap while the sheet is closing only replaces what comes next.
        afterSheet = (nowPlayingID, open)
        guard !sheetClosing else { return }
        sheetClosing = true
        notebook.isPresented = false
        showChordWheel = false
        afterSheetFallback = Task {
            try? await Task.sleep(for: .seconds(1.5))
            if !Task.isCancelled { runAfterSheet() }
        }
    }

    private func runAfterSheet() {
        let next = afterSheet
        cancelAfterSheet()
        // Another song meanwhile: what was asked for (a note) isn't its.
        if engine.isLoaded, let next, next.songID == nowPlayingID { next.open() }
    }

    private func cancelAfterSheet() {
        afterSheetFallback?.cancel()
        afterSheetFallback = nil
        afterSheet = nil
        sheetClosing = false
    }

    private func backToList() {
        delayTask?.cancel()
        tempoTask?.cancel()
        tempoTask = nil   // else a stale task keeps "detecting…" up
        waveformTask?.cancel()
        waveformLevels = nil
        chordTask?.cancel()
        chordTask = nil
        chordTrack = nil
        chordEdits = []
        shownChords = nil
        notebook.open(songID: nil)
        showChordWheel = false
        cancelAfterSheet()
        engine.unload()
        // Leaving the player silences the metronome (started there for the song).
        if metronome.isRunning {
            if timingCoach.isListening { stopListeningAndReport() }
            metronome.stop()
        }
        if let b = bpmBeforePlayer { metronome.bpm = b }
        bpmBeforePlayer = nil
        detectedBPM = nil
        songBPM = nil
        tempoVersion = nil
        stems = StemKind.allCases.map { Stem(kind: $0) }
        nowPlayingTitle = nil
        nowPlayingID = nil
        playQueue = []
        autoAdvance = false
        playbackDelay = 0
        library = StemCache.library()
    }

    private var separationOverlay: some View {
        ZStack {
            Color.black.opacity(0.55).ignoresSafeArea()
            VStack(spacing: 16) {
                if importTotal > 1, importIndex > 0 {
                    Text("Song \(importIndex) of \(importTotal)")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                ProgressView(value: separator.isRunning ? separator.progress : 0)
                    .progressViewStyle(.linear)
                    .frame(width: 220)
                Text(separator.isRunning ? "Separating stems… \(Int(separator.progress * 100))%"
                                         : "Preparing…")
                    .font(.headline)
                    .foregroundStyle(.white)
                Text(importTitle)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                    .frame(maxWidth: 220)

                Button(role: .cancel) {
                    cancelImports()
                } label: {
                    Text(importTotal > 1 ? "Cancel all" : "Cancel")
                        .font(.subheadline.bold())
                        .padding(.horizontal, 20)
                        .padding(.vertical, 8)
                }
                .buttonStyle(.bordered)
                .tint(.white)
            }
            .padding(28)
            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16))
        }
    }

    // MARK: - Empty state

    private var emptyState: some View {
        VStack(spacing: 16) {
            Spacer()
            Image(systemName: "waveform.badge.plus")
                .font(.system(size: 56))
                .foregroundStyle(.secondary)
            Text("Separate a song")
                .font(.title2.bold())
            Text("Choose an audio file or a video. It's automatically separated into 6 stems: vocals, drums, bass, guitar, piano, other.")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 40)
            Button {
                showImporter = true
            } label: {
                Label("Separate a song", systemImage: "wand.and.stars")
                    .font(.headline)
            }
            .buttonStyle(.borderedProminent)
            .padding(.top, 8)

            Button {
                showVideoPicker = true
            } label: {
                Label("From your videos", systemImage: "video")
                    .font(.subheadline)
            }

            #if DEBUG
            Button {
                openURL(downloadURL)
            } label: {
                Label("Download songs", systemImage: "globe")
                    .font(.subheadline)
            }
            #endif
            Spacer()
        }
    }

    // MARK: - Library sorting

    /// Library ordered by the selected criterion.
    private var sortedLibrary: [CachedSong] {
        switch LibrarySort(rawValue: librarySortRaw) ?? .date {
        case .date:
            return library.sorted { $0.date > $1.date }          // newest first
        case .title:
            return library.sorted { $0.title.localizedCaseInsensitiveCompare($1.title) == .orderedAscending }
        case .artist:
            return library.sorted { $0.artist.localizedCaseInsensitiveCompare($1.artist) == .orderedAscending }
        case .duration:
            return library.sorted { $0.duration < $1.duration }
        }
    }

    /// English plural for "song": 1 → song, otherwise → songs.
    private func songPlural(_ n: Int) -> String {
        n == 1 ? "song" : "songs"
    }

    // MARK: - Playback

    /// Load a cached song into the mixer without re-running separation.
    /// `queue` is the playback queue, `autoAdvance` whether to advance to the next
    /// song at the end, `autoPlay` whether playback starts immediately,
    private func openCached(_ song: CachedSong, queue: [CachedSong],
                            autoAdvance: Bool, autoPlay: Bool = false) {
        delayTask?.cancel()
        self.playQueue = queue
        self.autoAdvance = autoAdvance
        // engine.load delivers a pending (debounced) loop save for the previous
        // song first, while nowPlayingID still names it.
        // Carry over settings (volume / mute / solo) from the previous song.
        let prev = Dictionary(stems.map { ($0.kind, $0) }, uniquingKeysWith: { a, _ in a })
        let assigned = StemKind.allCases.map { kind -> Stem in
            let stem = Stem(kind: kind)
            stem.url = song.stems[kind]
            if let p = prev[kind] {
                stem.volume = p.volume
                stem.isMuted = p.isMuted
                stem.isSolo = p.isSolo
            }
            return stem
        }
        stems = assigned
        do {
            if !engine.isLoaded { bpmBeforePlayer = metronome.bpm }
            try engine.load(stems: stems)
            nowPlayingTitle = song.name
            nowPlayingID = song.id
            // Now Playing first: restorePractice (speed, jump to A) republishes
            // it, and must not show the previous song's title/artwork meanwhile.
            engine.setNowPlaying(title: song.title, artist: song.artist,
                                 artworkURL: song.artworkURL)
            restorePractice(stems: song.stems)
            if autoPlay { engine.play() }
        } catch {
            loadError = error.localizedDescription
            // The engine is half rebuilt and nowPlayingID still
            // describe the previous song — a later loop or speed save would land
            // in its practice.json. Close the player cleanly instead.
            backToList()
        }
    }

    /// Advance to the next song (song ended naturally). If repeat is enabled,
    /// just restarts the same song from the beginning; otherwise picks the next one —
    /// random (shuffle) or in order, but only if auto-advance is enabled
    /// (i.e. playback started from a playlist) — shuffle bypasses that requirement.
    private func playNext() {
        if repeatEnabled {
            engine.seek(to: 0)
            engine.play()
            return
        }
        guard let next = nextSongForAdvance() else { return }
        guard playbackDelay > 0 else {
            openCached(next, queue: playQueue, autoAdvance: autoAdvance, autoPlay: true)
            return
        }
        // Pause between songs, then play the next one (unless the user interrupts).
        delayTask?.cancel()
        delayTask = Task {
            try? await Task.sleep(for: .seconds(playbackDelay))
            guard !Task.isCancelled else { return }
            openCached(next, queue: playQueue, autoAdvance: autoAdvance, autoPlay: true)
        }
    }

    /// Next song for auto-advance at the end of a song: random (shuffle, always
    /// available) or next in order (only when auto-advance is enabled).
    private func nextSongForAdvance() -> CachedSong? {
        guard let idx = currentQueueIndex else { return nil }
        if shuffleEnabled { return randomOtherSong(excluding: idx) }
        guard autoAdvance, idx + 1 < playQueue.count else { return nil }
        return playQueue[idx + 1]
    }

    /// Random song from the queue, different from the one at index `idx` (if there's more than one).
    private func randomOtherSong(excluding idx: Int) -> CachedSong? {
        let candidates = playQueue.indices.filter { $0 != idx }
        guard let j = candidates.randomElement() else { return nil }
        return playQueue[j]
    }

    /// Position of the current song in the playback queue.
    private var currentQueueIndex: Int? {
        guard let id = nowPlayingID else { return nil }
        return playQueue.firstIndex { $0.id == id }
    }

    private var canGoNext: Bool {
        guard let i = currentQueueIndex else { return false }
        if shuffleEnabled { return playQueue.count > 1 }
        return i + 1 < playQueue.count
    }

    /// Manual ("previous" button): first press rewinds to the start of the song; if ≤ 5s
    /// of playback have elapsed, moves to the previous song in the queue.
    private func playPrevious() {
        if engine.currentTime > 5 {
            engine.seek(to: 0)
            return
        }
        guard let i = currentQueueIndex, i > 0 else {
            engine.seek(to: 0)   // no previous song → just rewind to start
            return
        }
        openCached(playQueue[i - 1], queue: playQueue, autoAdvance: autoAdvance, autoPlay: true)
    }

    /// Manual (button) — next song in the queue (random if shuffle is enabled,
    /// otherwise in order); preserves the current advance mode.
    private func playNextManual() {
        guard let i = currentQueueIndex else { return }
        if shuffleEnabled {
            guard let next = randomOtherSong(excluding: i) else { return }
            openCached(next, queue: playQueue, autoAdvance: autoAdvance, autoPlay: true)
            return
        }
        guard i + 1 < playQueue.count else { return }
        openCached(playQueue[i + 1], queue: playQueue, autoAdvance: autoAdvance, autoPlay: true)
    }

    // MARK: - Transport

    private var transportBar: some View {
        VStack(spacing: 0) {
            transportHeader
            if playerControlsExpanded {
                practiceControls
                    .padding(.horizontal)
                    .padding(.top, 4)
                    .padding(.bottom, 12)
                    // Slides down from under the header as the space opens (no
                    // fade). The header is opaque and drawn on top (zIndex), and
                    // .clipped() below cuts off what's still above the bar.
                    .transition(.move(edge: .top))
            }
        }
        .clipped()
    }

    /// Timeline, transport buttons and the expand toggle. Opaque black and above the
    /// practice controls, so they slide out from underneath it instead of showing
    /// through while animating.
    private var transportHeader: some View {
        VStack(spacing: 10) {
            SongTimelineView(engine: engine, levels: waveformLevels, chords: shownChords,
                             songID: nowPlayingID, setChord: setChord, resetChord: resetChord,
                             notes: notebook.notes.filter { $0.start != nil }, openNote: { note in
                                 note.goTo(in: engine)
                                 if notebook.isPresented { notebook.show(note) }
                                 else { presentPlayerSheet { notebook.show(note) } }
                             },
                             showWheel: $showChordWheel, presentSheet: presentPlayerSheet,
                             sheetDismissed: runAfterSheet)

            HStack(spacing: 26) {
                Button {
                    playPrevious()
                } label: {
                    Image(systemName: "backward.end.fill")
                        .font(.system(size: 18))
                }
                .accessibilityLabel("Previous song")

                // exitsLoop false: inside a running A–B loop a skip past B wraps
                // to A instead of switching the loop off (and saving that).
                SkipButton(seconds: -5) { engine.seek(to: engine.currentTime + $0, exitsLoop: false) }

                Button {
                    engine.togglePlayPause()
                } label: {
                    Image(systemName: engine.isPlaying ? "pause.circle.fill" : "play.circle.fill")
                        .font(.system(size: 44))
                }

                SkipButton(seconds: 5) { engine.seek(to: engine.currentTime + $0, exitsLoop: false) }

                Button {
                    playNextManual()
                } label: {
                    Image(systemName: "forward.end.fill")
                        .font(.system(size: 18))
                }
                .disabled(!canGoNext)
                .accessibilityLabel("Next song")
            }

            HStack {
                Button {
                    shuffleEnabled.toggle()
                } label: {
                    Image(systemName: "shuffle")
                        .font(.system(size: 16))
                        .foregroundStyle(shuffleEnabled ? Color.accentColor : .secondary)
                        .frame(width: 44, height: 28)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Shuffle")
                .accessibilityAddTraits(shuffleEnabled ? .isSelected : [])

                Spacer()
                controlsToggle
                Spacer()

                Button {
                    repeatEnabled.toggle()
                } label: {
                    Image(systemName: "repeat")
                        .font(.system(size: 16))
                        .foregroundStyle(repeatEnabled ? Color.accentColor : .secondary)
                        .frame(width: 44, height: 28)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Repeat song")
                .accessibilityAddTraits(repeatEnabled ? .isSelected : [])
            }
        }
        .padding(.horizontal)
        .padding(.top, 12)
        .padding(.bottom, 6)
        .background(Color.black)
        .zIndex(1)
    }

    /// Loop, speed and metronome — the collapsible part of the player.
    private var practiceControls: some View {
        VStack(spacing: 12) {
            loopBar
            if let loopHint {
                Text(loopHint)
                    .font(.caption)
                    .foregroundStyle(.orange)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .transition(.opacity)
            }
            speedBar
            metronomeBar
        }
    }

    /// Collapses / expands the loop, speed and metronome controls. While collapsed it
    /// shows small icons for whatever is still active, so nothing is "hidden on".
    private var controlsToggle: some View {
        Button {
            withAnimation(.easeInOut(duration: 0.3)) { playerControlsExpanded.toggle() }
            UserDefaults.standard.set(playerControlsExpanded, forKey: Self.playerControlsExpandedKey)
        } label: {
            HStack(spacing: 8) {
                if !playerControlsExpanded {
                    if engine.isLoopEnabled {
                        Image(systemName: "arrow.triangle.2.circlepath")
                    }
                    if abs(engine.rate - 1) > 0.001 {
                        Text("\(Int((engine.rate * 100).rounded()))%")
                            .monospacedDigit()
                    }
                    if metronome.isRunning {
                        Image(systemName: "metronome")
                    }
                }
                Image(systemName: "chevron.down")
                    .font(.footnote.weight(.bold))
                    .rotationEffect(.degrees(playerControlsExpanded ? 180 : 0))
            }
            .font(.caption.weight(.semibold))
            .foregroundStyle(.black)
            .padding(.horizontal, 14)
            .frame(height: 22)
            .background(Capsule().fill(Color.accentColor))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(playerControlsExpanded ? "Hide loop, speed and metronome"
                                                   : "Show loop, speed and metronome")
    }

    // MARK: - Loop (A–B) and speed

    /// A / B markers (tap = set at the current position, −/+ = nudge by 0.1 s),
    /// loop on/off and clear.
    private var loopBar: some View {
        HStack(spacing: 8) {
            // Back to A (and loop on, if B is set). Always in the layout, just
            // invisible without A, like the clear button — no row shift.
            Button {
                engine.jumpToLoopStart()
            } label: {
                Image(systemName: "backward.end.fill")
                    .font(.system(size: 14, weight: .bold))
                    .foregroundStyle(.white)
                    .frame(width: 34, height: 34)
                    .background(Circle().fill(Color("mazut_red")))
                    .contentShape(Circle())
            }
            .opacity(engine.loopStart == nil ? 0 : 1)
            .disabled(engine.loopStart == nil)
            .accessibilityHidden(engine.loopStart == nil)
            .accessibilityLabel("Back to A")

            loopPointControl("A", time: engine.loopStart,
                             set: { engine.setLoopStart(engine.currentTime) },
                             nudge: { engine.nudgeLoopStart(by: $0) })
            loopPointControl("B", time: engine.loopEnd,
                             set: { setLoopEndOrExplain() },
                             nudge: { engine.nudgeLoopEnd(by: $0) })
                .disabled(engine.loopStart == nil)

            Button {
                engine.setLoopEnabled(!engine.isLoopEnabled)
            } label: {
                Image(systemName: "arrow.triangle.2.circlepath")
                    .font(.system(size: 18))
                    .foregroundStyle(engine.isLoopEnabled ? Color.accentColor : .secondary)
            }
            .disabled(!engine.hasLoopRegion)
            .accessibilityLabel(engine.isLoopEnabled ? "Loop on" : "Loop off")

            // Always in the layout (just invisible without A), so setting A
            // doesn't add width and shift the row.
            Button {
                engine.clearLoop()
            } label: {
                Image(systemName: "xmark.circle")
                    .font(.system(size: 18))
                    .foregroundStyle(.secondary)
            }
            .opacity(engine.loopStart == nil ? 0 : 1)
            .disabled(engine.loopStart == nil)
            .accessibilityHidden(engine.loopStart == nil)
            .accessibilityLabel("Clear loop")
        }
        // The A/B capsules are flexible (see loopPointControl): the row always
        // fits the screen width instead of pushing the whole player wider.
        .frame(maxWidth: .infinity)
        .buttonStyle(.plain)
        .sensoryFeedback(.warning, trigger: loopRejectCount)
    }

    /// "Set B": if refused (before A or closer than the minimum), say why.
    private func setLoopEndOrExplain() {
        guard !engine.setLoopEnd(engine.currentTime) else { return }
        loopRejectCount += 1
        let a = engine.loopStart ?? 0
        let minLen = StemMixerEngine.minLoopLength
        showLoopHint(engine.currentTime < a
            ? "B must come after A (\(preciseTimeString(a)))."
            : "B must be at least \(minLen.formatted()) s after A.")
    }

    private func showLoopHint(_ text: String) {
        loopHintTask?.cancel()
        withAnimation { loopHint = text }
        loopHintTask = Task {
            try? await Task.sleep(for: .seconds(2.5))
            guard !Task.isCancelled else { return }
            withAnimation { loopHint = nil }
        }
    }

    private func loopPointControl(_ name: String, time: TimeInterval?,
                                  set: @escaping () -> Void,
                                  nudge: @escaping (TimeInterval) -> Void) -> some View {
        HStack(spacing: 0) {
            nudgeButton("minus", label: "Move \(name) earlier") { nudge(-0.1) }
                .disabled(time == nil)

            Button {
                set()
            } label: {
                Text(time.map { "\(name) \(preciseTimeString($0))" } ?? "Set \(name)")
                    .font(.footnote.monospacedDigit().weight(.semibold))
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
                    // Flexible width (the two capsules share what the row has
                    // left): a fixed/minimum width let "A 0:12.3" overflow the
                    // screen, and SwiftUI then stretched the whole player wider
                    // than the display. Long times shrink instead.
                    .frame(minWidth: 0, maxWidth: .infinity)
                    .frame(height: 34)
                    .contentShape(Rectangle())
            }
            .accessibilityHint("Sets \(name) at the current position")

            nudgeButton("plus", label: "Move \(name) later") { nudge(0.1) }
                .disabled(time == nil)
        }
        .font(.footnote.weight(.semibold))
        .padding(.horizontal, 2)
        .frame(maxWidth: .infinity)
        .background(Capsule().fill(Color.secondary.opacity(0.15)))
    }

    /// −/+ beside a loop point.
    private func nudgeButton(_ systemName: String, label: String,
                             action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: systemName)
                .frame(width: 28, height: 34)
                // Without this only the glyph's own pixels take the tap — a thin
                // "−" is a ~10×2 pt target, which is why minus "didn't work".
                .contentShape(Rectangle())
        }
        .accessibilityLabel(label)
    }

    /// Playback speed, pitch preserved. Tap the percentage to reset to 100%.
    private var speedBar: some View {
        HStack(spacing: 12) {
            Image(systemName: "tortoise")
                .foregroundStyle(engine.rate < 1 ? Color.accentColor : .secondary)
            Slider(
                value: Binding(
                    get: { Double(engine.rate) },
                    set: { engine.setRate(Float($0)) }
                ),
                in: Double(StemMixerEngine.rateRange.lowerBound)...Double(StemMixerEngine.rateRange.upperBound),
                step: 0.05
            ) { editing in
                if !editing { savePractice() }
            }
            Button {
                engine.setRate(1)
                savePractice()
            } label: {
                Text("\(Int((engine.rate * 100).rounded()))%")
                    .font(.subheadline.monospacedDigit())
                    .frame(minWidth: 48, alignment: .trailing)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Speed \(Int((engine.rate * 100).rounded())) percent")
            .accessibilityHint("Resets to 100 percent")
        }
    }

    /// Save the current song's speed, tempo and A–B loop (see PracticeStore) —
    /// wherever the song was opened from (library, playlist, shuffle).
    private func savePractice() {
        guard let id = nowPlayingID else { return }
        var settings = PracticeSettings(rate: engine.rate,
                                        detectedBPM: detectedBPM,
                                        bpm: songBPM,
                                        tempoVersion: tempoVersion)
        settings.abLoop = engine.loopStart.map {
            .init(start: $0, end: engine.loopEnd,
                  enabled: engine.isLoopEnabled ? true : nil)
        }
        PracticeStore.save(settings, songID: id)
    }

    /// Restore the song's saved speed and its A–B loop. The loop comes back
    /// switched **off**, wherever the song was opened from: it repeats only once
    /// the user turns it on, so a saved loop never traps playlist/shuffle playback.
    /// Call after `engine.load` and setting `nowPlayingID`.
    /// The metronome goes to the song's tempo: the user's choice for this song,
    /// else the detected one — detected now in the background if not cached yet.
    private func restorePractice(stems songStems: [StemKind: URL]) {
        tempoTask?.cancel()
        tempoTask = nil   // else a stale task keeps "detecting…" up
        guard let id = nowPlayingID else { return }
        loadWaveform(songID: id, stems: songStems)
        loadChords(songID: id, stems: songStems)
        notebook.open(songID: id)
        let saved = PracticeStore.load(songID: id)
        engine.setRate(saved.rate ?? 1)
        if let loop = saved.abLoop {
            // `enabled` in the file is ignored: always restored off.
            engine.restoreLoop(start: loop.start, end: loop.end, enabled: false)
        }

        detectedBPM = saved.detectedBPM
        songBPM = saved.bpm
        tempoVersion = saved.tempoVersion
        if let bpm = saved.bpm ?? saved.detectedBPM.map(Self.metronomeBPM) {
            metronome.bpm = bpm
        }
        // Already analysed by this detector version (found or not) → done.
        guard saved.tempoVersion != TempoDetector.version else { return }
        tempoTask = Task {
            let detection = Task.detached(priority: .utility) {
                TempoDetector.detect(stems: songStems)
            }
            // Cancelling tempoTask (song changed / player closed) doesn't reach a
            // detached task on its own — forward it so decoding stops early.
            let found = await withTaskCancellationHandler {
                await detection.value
            } onCancel: {
                detection.cancel()
            }
            // Song changed meanwhile → the result belongs to a song no longer shown.
            guard !Task.isCancelled, nowPlayingID == id else { return }
            tempoTask = nil   // hides "detecting…" even if nothing was found
            tempoVersion = TempoDetector.version
            if let found {
                detectedBPM = found
                if songBPM == nil { metronome.bpm = Self.metronomeBPM(found) }
            }
            savePractice()
        }
    }

    /// Timeline waveform: cached file, or built in the background (~0.5 s) and cached.
    private func loadWaveform(songID id: String, stems songStems: [StemKind: URL]) {
        waveformTask?.cancel()
        waveformLevels = nil
        waveformTask = Task {
            let build = Task.detached(priority: .utility) { () -> [UInt8]? in
                if let cached = Waveform.load(songID: id) { return cached }
                guard let levels = Waveform.build(stems: songStems) else { return nil }
                Waveform.save(levels, songID: id)
                return levels
            }
            let levels = await withTaskCancellationHandler {
                await build.value
            } onCancel: {
                build.cancel()
            }
            guard !Task.isCancelled, nowPlayingID == id else { return }
            waveformLevels = levels
            waveformTask = nil
        }
    }

    /// Chords: cached file from this detector version, or analysed in the
    /// background (~0.2 s in Release) and cached. A song analysed without chords
    /// is cached too (empty), so it isn't re-analysed on every open; a failed or
    /// cancelled analysis (nil) is not, so the next open tries again.
    private func loadChords(songID id: String, stems songStems: [StemKind: URL]) {
        chordTask?.cancel()
        chordTrack = nil
        chordEdits = ChordStore.loadEdits(songID: id)   // small file; edits apply as soon as chords arrive
        refreshShownChords()
        chordTask = Task {
            let work = Task.detached(priority: .utility) { () -> ChordTrack? in
                if let cached = ChordStore.load(songID: id), cached.version == ChordDetector.version {
                    return cached
                }
                guard let track = ChordDetector.detect(stems: songStems), !Task.isCancelled
                else { return nil }
                ChordStore.save(track, songID: id)
                return track
            }
            let track = await withTaskCancellationHandler {
                await work.value
            } onCancel: {
                work.cancel()
            }
            guard !Task.isCancelled, nowPlayingID == id else { return }
            chordTrack = track
            refreshShownChords()
            chordTask = nil
        }
    }

    private func refreshShownChords() {
        shownChords = chordTrack?.applying(chordEdits)
    }

    /// The user corrected a chord of song `songID`: `target` (a segment of the shown
    /// chords) becomes `root`/`minor` (root nil = no chord). With `everywhere`,
    /// every *detected* stretch showing the same chord changes too — detection
    /// tends to repeat a mistake, but chords the user set by hand stay as set.
    /// Refused if the player moved on to another song while the editor was open.
    private func setChord(songID: String, _ target: ChordTrack.Segment, root: Int?, minor: Bool,
                          everywhere: Bool) {
        guard songID == nowPlayingID, let shown = shownChords else { return }
        var targets = [target]
        if everywhere {
            targets += shown.chords.filter {
                $0.sameChord(as: target) && $0.edited != true && $0.start != target.start
            }
        }
        for t in targets {
            // Stored edits never overlap: older ones lose the part under the new one.
            chordEdits = ChordTrack.edits(chordEdits, without: t.start, t.end)
            chordEdits.append(.init(start: t.start, end: t.end, root: root, minor: minor, edited: true))
        }
        ChordStore.saveEdits(chordEdits, songID: songID)
        refreshShownChords()
    }

    /// Back to what was detected in `target`'s time range — only there: an edit
    /// reaching past it keeps the part outside.
    private func resetChord(songID: String, _ target: ChordTrack.Segment) {
        guard songID == nowPlayingID else { return }
        chordEdits = ChordTrack.edits(chordEdits, without: target.start, target.end)
        ChordStore.saveEdits(chordEdits, songID: songID)
        refreshShownChords()
    }

    /// Detected (fractional) tempo → the metronome's integer range.
    nonisolated private static func metronomeBPM(_ bpm: Double) -> Int {
        min(240, max(40, Int(bpm.rounded())))
    }

    /// User set the metronome tempo in the player — remembered for this song.
    private func setSongBPM(_ bpm: Int) {
        metronome.bpm = min(240, max(40, bpm))
        songBPM = metronome.bpm
        savePractice()
    }

    /// Back to the detected tempo (forget the user's choice for this song).
    private func useDetectedBPM() {
        guard let d = detectedBPM else { return }
        metronome.bpm = Self.metronomeBPM(d)
        songBPM = nil
        savePractice()
    }

    /// Metronome tempo comes from detection (not changed by the user).
    private var bpmIsDetected: Bool {
        songBPM == nil && detectedBPM.map(Self.metronomeBPM) == metronome.bpm
    }

    /// Tap on the tempo: ×2 / ÷2 (detection's typical miss) and back to detected.
    private var tempoMenu: some View {
        Menu {
            Button("Double (\(metronome.bpm * 2) BPM)", systemImage: "multiply") {
                setSongBPM(metronome.bpm * 2)
            }
            .disabled(metronome.bpm * 2 > 240)
            Button("Half (\(metronome.bpm / 2) BPM)", systemImage: "divide") {
                setSongBPM(metronome.bpm / 2)
            }
            .disabled(metronome.bpm / 2 < 40)
            if let d = detectedBPM {
                Divider()
                Button("Use detected (\(d.formatted(.number.precision(.fractionLength(1)))) BPM)",
                       systemImage: "wand.and.stars") {
                    useDetectedBPM()
                }
                .disabled(bpmIsDetected)
            }
        } label: {
            VStack(spacing: 0) {
                HStack(spacing: 3) {
                    if bpmIsDetected {
                        Image(systemName: "wand.and.stars")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                    Text("\(metronome.bpm) BPM")
                        .font(.subheadline.monospacedDigit())
                }
                if tempoTask != nil && detectedBPM == nil && songBPM == nil {
                    Text("detecting…")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                } else if metronome.tempoScale != 1 {
                    // Slowed song → the click follows; show the tempo actually played.
                    Text("→ \(Int(metronome.effectiveBPM.rounded()))")
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
            }
            .frame(minWidth: 78)
            .contentShape(Rectangle())
        }
        .accessibilityLabel("Tempo \(metronome.bpm) BPM\(bpmIsDetected ? ", detected" : "")")
        .accessibilityHint("Double, halve, or use the detected tempo")
    }

    /// Compact metronome bar below the transport buttons — on/off + tempo.
    /// The metronome plays over the song and keeps its state between songs in a playlist.
    private var metronomeBar: some View {
        HStack(spacing: 14) {
            Button {
                metronome.toggle()
            } label: {
                Image(systemName: "metronome")
                    .font(.title3)
                    .foregroundStyle(metronome.isRunning ? Color.accentColor : .secondary)
            }
            .buttonStyle(.plain)

            // Live beat indicator.
            Circle()
                .fill(metronomeDotColor)
                .frame(width: 10, height: 10)
                .animation(.easeOut(duration: 0.08), value: metronome.currentBeat)

            Spacer()

            Button { setSongBPM(metronome.bpm - 1) } label: {
                Image(systemName: "minus.circle")
            }
            tempoMenu
            Button { setSongBPM(metronome.bpm + 1) } label: {
                Image(systemName: "plus.circle")
            }
        }
        .buttonStyle(.plain)
        .font(.title3)
        .padding(.top, 4)
    }

    private var metronomeDotColor: Color {
        guard metronome.isRunning else { return Color.gray.opacity(0.3) }
        if metronome.activeBeatsPerMeasure > 1 && metronome.currentBeat == 0 { return .red }
        return .accentColor
    }

    // MARK: - Stems

    private var stemList: some View {
        List(stems) { stem in
            StemRow(stem: stem) {
                engine.applyMixToAllTracks()
            }
            // The plain list draws a line above the first row, right under the
            // header's Divider — hide it so there's only one.
            .listRowSeparator(stem.id == stems.first?.id ? .hidden : .automatic, edges: .top)
        }
        .listStyle(.plain)
        .scrollIndicators(.hidden)
    }

    // MARK: - Import

    /// Queue files (audio or video) for separation. Files that arrive while a run is
    /// under way join it.
    private func importSongs(_ sources: [ImportSource]) {
        guard !sources.isEmpty else { return }
        importQueue += sources
        importTotal += sources.count
        guard separationTask == nil else { return }
        delayTask?.cancel()
        engine.pause()
        separationTask = Task { await runImports() }
    }

    /// Queue the songs sent from other apps. Copied right away, not when their turn
    /// comes: they may join a running queue, and that has to survive the app being
    /// killed. The inbox is on the same volume, so the copy is an instant clone.
    private func takeInbox() {
        guard Self.importsResumed else { return }   // onAppear is about to do it
        importSongs(SongInbox.shared.takeAll().map { url in
            guard let copy = try? ImportFiles.copy(url) else { return .file(url) }
            ImportFiles.discardIfInbox(url)
            return .copied(copy)
        })
    }

    /// Stop the run and drop everything waiting *now*. A song that arrives before the
    /// run has wound down isn't part of that: `runImports` starts a new run for it.
    private func cancelImports() {
        separationTask?.cancel()
        for source in importQueue {
            switch source {
            case .file(let url): ImportFiles.discardIfInbox(url)
            case .copied(let url): ImportFiles.discard(url)
            case .video: break
            }
        }
        importQueue = []
    }

    /// Once per launch: carry on with the songs that were waiting when iOS killed the app.
    private func resumeImports() {
        guard !Self.importsResumed else { return }
        Self.importsResumed = true
        StemCache.removeUnfinished()
        let left = ImportFiles.leftovers()
        importSongs(left.songs.map { .copied($0) })
        if !left.failed.isEmpty {
            loadError = left.failed.map { "\($0): The app closed unexpectedly while separating this song." }
                .joined(separator: "\n")
        }
    }
    private static var importsResumed = false

    /// Separates the queued songs one after another. A song that fails doesn't stop
    /// the rest. A single song opens in the player; several just land in the library.
    private func runImports() async {
#if canImport(UIKit)
        // The separation pauses when the screen locks (see ForegroundGate).
        UIApplication.shared.isIdleTimerDisabled = true
        defer { UIApplication.shared.isIdleTimerDisabled = false }
#endif
        var last: (stems: [StemKind: URL], title: String)?
        var failures: [String] = []
        func failed(_ error: Error) {
            guard !Task.isCancelled, !(error is CancellationError) else { return }
            failures.append(importTotal > 1 ? "\(importTitle): \(error.localizedDescription)"
                                            : error.localizedDescription)
        }
        while !importQueue.isEmpty, !Task.isCancelled {
            // First our own copies of everything picked: they survive the app being
            // killed while it's away, the picker's access to the originals doesn't.
            if let i = importQueue.firstIndex(where: { !$0.isCopied }) {
                let source = importQueue[i]
                importTitle = source.name ?? "Video"
                let copy: Result<URL, Error>
                do { copy = .success(try await localCopy(of: source)) } catch { copy = .failure(error) }
                if case .file(let url) = source { ImportFiles.discardIfInbox(url) }
                // Cancelled meanwhile: the queue was emptied and `i` means nothing any more.
                if Task.isCancelled {
                    if case .success(let url) = copy { ImportFiles.discard(url) }
                    break
                }
                switch copy {
                case .success(let url): importQueue[i] = .copied(url)
                case .failure(let error):
                    failed(error)
                    importQueue.remove(at: i)
                    importIndex += 1
                }
                continue
            }
            guard case .copied(let local) = importQueue.removeFirst() else { continue }
            defer { ImportFiles.discard(local) }
            let title = local.deletingPathExtension().lastPathComponent
            importIndex += 1
            importTitle = title
            do {
                // Marked only in the foreground: the marker is cleared when the app
                // leaves, so one written later would blame this song if iOS then kills
                // the app. Both happen on the main thread, so nothing slips between.
                while !ForegroundGate.shared.isOpen { await ForegroundGate.shared.wait() }
                try Task.checkCancellation()
                ImportFiles.beginAttempt(local)
                last = (try await separator.separate(url: local), title)
            } catch {
                failed(error)   // cancelled by the user: no error, back to the list
            }
        }

        let single = importTotal == 1
        // Only after a cancel: songs that arrived behind it (see cancelImports).
        let arrivedLate = importQueue
        importQueue = []
        importTotal = 0
        importIndex = 0
        library = StemCache.library()   // the new songs are now in the cache
        if single, let last, !Task.isCancelled { openSeparated(last.stems, title: last.title) }
        if !failures.isEmpty { loadError = failures.joined(separator: "\n") }
        separationTask = nil
        importSongs(arrivedLate)
    }

    private func localCopy(of source: ImportSource) async throws -> URL {
        switch source {
        case .file(let url):
            // Off the main thread: videos are large, and iCloud files download here.
            return try await Task.detached { try ImportFiles.copy(url) }.value
        case .copied(let url):
            return url
        case .video(let item):
            guard let video = try await item.loadTransferable(type: PickedSongVideo.self) else {
                throw DemucsSeparator.SeparationError.audioLoad
            }
            return video.url
        }
    }

    /// Open a freshly separated song in the player.
    private func openSeparated(_ map: [StemKind: URL], title: String) {
        let assigned = StemKind.allCases.map { Stem(kind: $0) }
        for stem in assigned { stem.url = map[stem.kind] }
        stems = assigned
        playQueue = []
        autoAdvance = false
        if !engine.isLoaded { bpmBeforePlayer = metronome.bpm }
        do {
            try engine.load(stems: stems)
        } catch {
            loadError = error.localizedDescription
            backToList()   // see openCached
            return
        }
        nowPlayingTitle = title
        // Song key = the name of the folder containing the stems (content hash).
        nowPlayingID = map.values.first?.deletingLastPathComponent().lastPathComponent
        // Now Playing before restorePractice (see openCached).
        if let cached = library.first(where: { $0.id == nowPlayingID }) {
            engine.setNowPlaying(title: cached.title, artist: cached.artist,
                                 artworkURL: cached.artworkURL)
        } else {
            engine.setNowPlaying(title: title)
        }
        restorePractice(stems: map)
    }

    /// m:ss.s — for loop boundaries, where tenths matter.
    private func preciseTimeString(_ t: TimeInterval) -> String {
        guard t.isFinite else { return "0:00.0" }
        let tenths = Int((t * 10).rounded())
        return String(format: "%d:%02d.%d", tenths / 600, (tenths / 10) % 60, tenths % 10)
    }
}

// MARK: - Row for a single song (shared: library + playlists)

struct SongRow: View {
    let song: CachedSong

    var body: some View {
        HStack(spacing: 12) {
            artwork
            Text(Self.label(for: song))
                .font(.system(size: 16, weight: .bold))
                
                .foregroundStyle(.white)
                .lineLimit(2)
            Spacer()
            Image(systemName: "chevron.right")
                .font(.caption)
                .foregroundStyle(Color("mazut_red"))
        }
    }

    /// Song thumbnail: embedded album art if present, otherwise a placeholder with a note icon.
    @ViewBuilder
    private var artwork: some View {
        let side: CGFloat = 44
        if let url = song.artworkURL, let img = loadArtwork(url) {
            img
                .resizable()
                .aspectRatio(contentMode: .fill)
                .frame(width: side, height: side)
                .clipShape(RoundedRectangle(cornerRadius: 6))
        } else {
            RoundedRectangle(cornerRadius: 6)
                .fill(.quaternary)
                .frame(width: side, height: side)
                .overlay {
                    Image(systemName: "music.note")
                        .foregroundStyle(Color("mazut_red"))
                }
        }
    }

    /// "ARTIST - Title", or just the title when there's no artist.
    ///
    /// Uppercased on the string rather than with `.textCase(.uppercase)`, which
    /// applies to the whole `Text` and would take the song title with it. The
    /// lock screen keeps the artist as written — `setNowPlaying` passes
    /// `song.artist` straight through — since that is system UI, not ours.
    static func label(for song: CachedSong) -> String {
        song.artist.isEmpty ? song.title : "\(song.artist.uppercased()) - \(song.title)"
    }
}

// MARK: - Playlist details

private struct PlaylistDetailView: View {
    let playlistID: String
    @Binding var playlists: [Playlist]
    let library: [CachedSong]
    /// (song, full queue, pause in seconds) → play the song with auto-advance to the next.
    let onPlay: (CachedSong, [CachedSong], Int) -> Void

    /// Offered pauses between songs (seconds).
    private let delayOptions = [0, 1, 2, 5, 10]

    private var playlist: Playlist? {
        playlists.first { $0.id == playlistID }
    }

    /// Playlist songs, in order; ones removed from the cache are skipped.
    private var songs: [CachedSong] {
        guard let playlist else { return [] }
        let byID = Dictionary(library.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        return playlist.songIDs.compactMap { byID[$0] }
    }

    var body: some View {
        Group {
            if songs.isEmpty {
                VStack(spacing: 12) {
                    Image(systemName: "music.note")
                        .font(.system(size: 48))
                        .foregroundStyle(.secondary)
                    Text("Playlist is empty")
                        .font(.headline)
                    Text("Add songs by swiping right in the Songs tab.")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 40)
                }
            } else {
                List {
                    Section {
                        ForEach(songs) { song in
                            Button {
                                onPlay(song, songs, playlist?.delay ?? 0)
                            } label: {
                                SongRow(song: song)
                                    .contentShape(Rectangle())
                            }
                        }
                        .onDelete { remove($0) }
                        .onMove { move(from: $0, to: $1) }
                    } header: {
                        if let delay = playlist?.delay, delay > 0 {
                            Text("Pause between songs: \(delay) s")
                        }
                    }
                }
            }
        }
        .navigationTitle(playlist?.name ?? "Playlist")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Picker("Pause between songs", selection: delayBinding) {
                        ForEach(delayOptions, id: \.self) { sec in
                            Text(sec == 0 ? "No pause" : "\(sec) s").tag(sec)
                        }
                    }
                } label: {
                    Label("Pause", systemImage: "timer")
                }
            }
            if !songs.isEmpty {
                ToolbarItem(placement: .topBarTrailing) { EditButton() }
            }
        }
    }

    /// Binding to the playlist pause (reads from the model, writes and saves).
    private var delayBinding: Binding<Int> {
        Binding(
            get: { playlist?.delay ?? 0 },
            set: { newValue in
                guard let idx = playlists.firstIndex(where: { $0.id == playlistID }) else { return }
                playlists[idx].delaySeconds = newValue
                PlaylistStore.save(playlists)
            }
        )
    }

    private func remove(_ offsets: IndexSet) {
        guard let idx = playlists.firstIndex(where: { $0.id == playlistID }) else { return }
        let ids = offsets.map { songs[$0].id }
        playlists[idx].songIDs.removeAll { ids.contains($0) }
        PlaylistStore.save(playlists)
    }

    private func move(from source: IndexSet, to destination: Int) {
        guard let idx = playlists.firstIndex(where: { $0.id == playlistID }) else { return }
        playlists[idx].songIDs.move(fromOffsets: source, toOffset: destination)
        PlaylistStore.save(playlists)
    }
}

// MARK: - Row for a single stem

private struct StemRow: View {
    @Bindable var stem: Stem
    /// Call when any control changes so the engine refreshes the mix.
    let onChange: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Image(systemName: stem.kind.systemImage)
                    .foregroundStyle(stem.kind.color)
                Text(stem.displayName)
                    .font(.headline)
                if stem.url == nil {
                    Text("— empty")
                        .font(.caption)
                        .foregroundStyle(.tertiary)
                }
                Spacer()
                Button {
                    stem.isMuted.toggle()
                    onChange()
                } label: {
                    Image(systemName: stem.isMuted ? "speaker.slash.fill" : "speaker.wave.2.fill")
                        .foregroundStyle(stem.isMuted ? .red : .primary)
                }
                .buttonStyle(.plain)

                Button {
                    stem.isSolo.toggle()
                    onChange()
                } label: {
                    Text("S")
                        .font(.caption.bold())
                        .padding(6)
                        .background(stem.isSolo ? stem.kind.color : Color.clear)
                        .foregroundStyle(stem.isSolo ? .white : .secondary)
                        .clipShape(Circle())
                        .overlay(Circle().stroke(.secondary.opacity(0.4)))
                }
                .buttonStyle(.plain)
            }

            Slider(value: $stem.volume, in: 0...1) { _ in
                onChange()
            }
            .tint(stem.kind.color)
            .disabled(stem.url == nil)
        }
        .padding(.vertical, 6)
        .opacity(stem.url == nil ? 0.5 : 1)
    }
}

// MARK: - Library sorting

/// Song list sort criterion.
private enum LibrarySort: String, CaseIterable, Identifiable {
    case date, title, artist, duration

    var id: String { rawValue }

    var label: String {
        switch self {
        case .date:     return "Date"
        case .title:    return "Title"
        case .artist:   return "Artist"
        case .duration: return "Duration"
        }
    }

    var systemImage: String {
        switch self {
        case .date:     return "calendar"
        case .title:    return "textformat"
        case .artist:   return "person"
        case .duration: return "clock"
        }
    }
}

#Preview {
    ContentView()
}

/// ±N-second skip. A tap skips once; held, it keeps skipping — every 0.3 s at
/// first, every 0.15 s after about 1.5 s — until released.
///
/// The press lives in @GestureState, which resets when the touch is cancelled
/// (call, Control Center, app to background); a DragGesture's onEnded doesn't
/// run then, and the repeat would go on to the end of the song.
private struct SkipButton: View {
    let seconds: TimeInterval
    let skip: (TimeInterval) -> Void

    @GestureState private var pressed = false
    @State private var repeatTask: Task<Void, Never>?

    var body: some View {
        Image(systemName: seconds < 0 ? "gobackward.5" : "goforward.5")
            .font(.system(size: 24))
            .foregroundStyle(Color.accentColor)
            .opacity(repeatTask == nil ? 1 : 0.5)
            .frame(width: 44, height: 44)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .updating($pressed) { _, state, _ in state = true }
            )
            .onChange(of: pressed) { _, isPressed in
                repeatTask?.cancel()
                repeatTask = nil
                guard isPressed else { return }
                skip(seconds)
                repeatTask = Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(400))
                    var ticks = 0
                    while !Task.isCancelled {
                        skip(seconds)
                        ticks += 1
                        try? await Task.sleep(for: .milliseconds(ticks < 4 ? 300 : 150))
                    }
                }
            }
            .onDisappear { repeatTask?.cancel(); repeatTask = nil }
            .accessibilityElement()
            .accessibilityLabel(seconds < 0 ? "Back \(Int(-seconds)) seconds"
                                             : "Forward \(Int(seconds)) seconds")
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { skip(seconds) }
    }
}
