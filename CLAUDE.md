# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

Mazut is an iOS/macOS SwiftUI app that separates a song into **6 stems** (drums, bass,
other, vocals, guitar, piano) **entirely on-device** by running Demucs v4 (`htdemucs_6s`)
through Core ML. No server, no network audio.

The repo has four parts:
- `Mazut/` — the shipping iOS/macOS app (Swift).
- `conversion/` — Python + standalone-Swift scripts used to convert and verify the model. Dev tooling, not part of the app build.
- `android/` — the in-progress Android port. Not shipping. See "Android port" below.
- `android-bench/` — a throwaway Gradle project that measured ONNX Runtime speed on a real
  phone. Kept only because its README records which speed levers were tried and why each
  failed; delete it and that evidence goes with it.

Note on language: everything the **user** sees is English on both platforms — iOS app code,
comments and UI strings (translated from Serbian in 2026-08), and on Android the screen text,
notifications and every error message that can reach the UI, including the ones that come up
from the native layer (`ort_inference.cpp`, `jni_separator.cpp`). Everything a **developer**
sees stays Serbian: `conversion/` and `android/` comments, docs, log lines and the adb test
scripts. Android has no `strings.xml` — like iOS it ships one language, so the text sits in
the Compose code.

## Build & run

The app is an Xcode project with no package manager — open and build in Xcode:

```bash
open Mazut.xcodeproj
```

Targets iOS/macOS (deployment target 26.0, Swift 5.0, bundle id `com.tarmi.Mazut`).
There is no test target, no linter config, and no CI. "Verify" means run in the
simulator/device: pick a song → "Razdvoj pesmu" → listen to the 6 stems.

Two shared schemes over the same target: **Mazut** (Run and Archive = Debug, icon `AppIconTest`
with a TEST ribbon) and **Mazut Release** (Release everywhere, icon `AppIcon`). Work goes to
`main`; App Store builds are archived from `prod` with "Mazut Release". On `prod` the "Mazut" scheme
is Release too (`LaunchAction` and `ArchiveAction` in `Mazut.xcscheme`) — the only difference
between the branches, keep it when merging `main` into `prod`. A Debug archive may go only to the
team, as **TestFlight Internal Only** in Distribute App, never to external testing or review. The "Download songs" link is compiled only under `#if DEBUG`, so it is never in a
Release binary. Debug builds with Swift `-O` too (set in the project), otherwise separation on
`main` would crawl; set it back to `-Onone` locally when stepping through code.

The Core ML model (`Mazut/HTDemucs6sCore.mlpackage`, **fp16 compute / fp32 I/O, weights
~72 MB**) is committed via **Git LFS**. After cloning without LFS: `git lfs install &&
git lfs pull`. Without the model file the app throws `SeparationError.modelMissing` at
separation time.

## Architecture: the "Strategy B" split

Core ML (MIL) cannot represent complex tensors, but `htdemucs` internally does
`torch.stft` → complex64 spectrograms. So the model was **cut**: STFT/ISTFT run in Swift
(vDSP/Accelerate), and only the real-valued neural core was converted to Core ML.

```
audio → [Swift STFT] → mag ─┐
                            ├─→ [Core ML core] → spec_out, time_out ─→ [Swift ISTFT + time] → 6 stems
audio (mix) ────────────────┘
```

Model I/O contract (must stay in sync with `DemucsDSP`/`DemucsSeparator`):
```
inputs:  mag [1,4,2048,336] (real cac spectrogram),  mix [1,2,343980]
outputs: spec_out [1,6,4,2048,336] (real cac),        time_out [1,6,2,343980]
stem[i] = ISTFT(view_as_complex(spec_out[:,i])) + time_out[:,i]
order:   drums, bass, other, vocals, guitar, piano   (== DemucsSeparator.modelOrder)
```

### Pipeline (app side)
1. `DemucsSeparator.separate(url:)` — orchestrates everything. Loads audio as 44.1 kHz
   stereo, chunks into 7.8 s segments (`segmentSamples = 343980`) with overlap-add, runs
   each segment, and writes 6 stem files. **GPU inference of segment `i` is overlapped
   with CPU ISTFT of `i-1` and STFT of `i+1`** — keep that pipelining intact when editing.
2. `DemucsDSP` — vDSP STFT (`magnitude`) and ISTFT (`istftChannel`), bit-matched to
   demucs `_spec`/`_ispec` (~132 dB SNR vs PyTorch). All numeric constants
   (`fwdScale = 1/128`, `invScale = 1/64`, pad/crop offsets, cac channel order
   `[L_re, L_im, R_re, R_im]`) are load-bearing — see `conversion/README.md` before
   touching them.
3. `StemCache` — persistent cache keyed by **SHA256 of the source file's content** under
   `<Application Support>/MazutStems/<hash>/`. Same song (any name/path) is separated only
   once. Stems stored as AAC `.m4a` (falls back to `.wav` for older caches).
4. `StemMixerEngine` — `AVAudioEngine` graph, one `AVAudioPlayerNode` per stem, synchronized
   transport (play/pause/seek) with per-stem volume/mute/solo. **Singleton** (`.shared`);
   also owns background playback: Now Playing info + remote commands (lock screen), audio
   session interruptions, and the Live Activity lifecycle. Graph: players → `stemMixer` →
   `AVAudioUnitTimePitch` (speed 50–100 %, pitch kept) → mainMixer. A–B loop = segments queued
   back-to-back on every player (gapless, ≥3 s queued ahead, refilled from the reference
   player's completion); players start together by host time (`play(at: hostTime)`);
   `currentFrame()` folds elapsed frames back into the loop. Never build start times from
   **`outputNode` sample time** — it diverges from the players' timeline once speed ≠ 100 %. Speed
   and the A–B loop persist per song in `<hash>/practice.json` (`PracticeStore`). The loop
   (`abLoop`) is saved and restored wherever the song was opened from (library, playlist,
   shuffle), but always restored **switched off** (the file's `enabled` is ignored): it
   repeats only once the user taps the loop button, so a practice loop never traps playlist
   playback (both platforms, since 2026-12). The
   metronome follows the speed via `Metronome.tempoScale` (= `engine.rate`; `bpm` stays the
   song's original tempo). On opening a song the metronome is set to its tempo:
   `TempoDetector` (drums-stem onset autocorrelation, vDSP; run once per song in the
   background, cached as `detectedBPM` in `practice.json`); a tempo the user sets in the
   player is saved as that song's `bpm` and wins. The Metronome tab's own BPM is restored
   when leaving the player. The player's scrubber is `SongTimelineView` (time ruler +
   waveform from `Waveform` cached as `<hash>/waveform-v1.bin`, pinch zoom — by default
   zoomed so the median chord box fits its name, playhead held at ⅓ of the width so the
   coming chords stay in view (drawn per display frame from `engine.displayTime()`, which
   extrapolates past render-buffer steps — `currentTime` alone made the scroll judder); the loop is only
   a tint over the waveform, growing A→playhead between "Set A" and "Set B"); dragging on
   the ruler creates/resizes/moves the loop — a local draft, committed once via
   `engine.setLoopRegion` on release.
   Chords: `ChordDetector` (`Mazut/Audio/`; classic chroma + bass + beat-synchronous Viterbi,
   12 major/minor + no chord) runs once per song in the background and is cached as
   `<hash>/chords-v1.json` (`ChordStore`, recomputed when `ChordDetector.version` changes).
   Shown as a chord lane in `SongTimelineView` (tap = seek to the chord). A circle button in
   the timeline's bottom-right corner opens `ChordWheelSheet` — the
   Learning tab's `FifthsWheel` turned to the song's key, the playing chord filled and the
   next one outlined (`WheelSpot(pitchClass:minor:)` maps a chord to its spot). A long-press
   on a chord in the lane (or a tap on the chord's name in `ChordWheelSheet`) opens `ChordEditSheet` to correct it (this stretch or every stretch with the
   same chord); corrections live in `<hash>/chord-edits.json`, apart from detection, and
   `ChordTrack.applying(_:)` lays them over it — so they survive a detector version bump. It is a port of `conversion/chords_dev.swift`,
   where the parameters are tuned and scored against Isophonics annotations — change the
   prototype first, measure, then copy into the app and bump `version`; the two must give
   identical output (checked by compiling the app's file into a CLI harness).
   Notes: what the user writes while working a song out by ear (both platforms, same `notes.json`) — `SongNote`
   (`Mazut/Audio/`; a guitar/bass tab as columns of frets, **deliberately without rhythm**, plus
   text; techniques are `TabTechnique`s on a note, where slide direction and hammer-on vs
   pull-off are derived from the previous note on the string, not stored) tied to a stretch of the song, a
   point, or the whole song (`start` nil), in `<hash>/notes.json`. `SongNotesView.swift` has the
   sheet (list + editor with a neck to tap on) and `SongNotebook`, the open song's notes; every
   edit is saved at once, so dismissing the sheet or a song change loses nothing. Notes that
   can't be decoded are kept in a `notes-unreadable-*.json`, never overwritten, and the sheet says
   so until the user confirms (then renamed `notes-kept-*`): it is hand-written data. Player sheets open through `presentPlayerSheet` (one sheet at a
   time; notes and `ChordWheelSheet` both leave the player usable behind them). `SongTimelineView`
   shows a note lane only when there are notes with a place; tapping one makes its stretch the running loop
   (replacing the song's saved loop) and opens it.
5. `ContentView` — single SwiftUI view: library list, file importer, transport, stem mixer.
6. `Mazut/Learning/` — the "Learning" tab: user-created folders of lesson clips, each a local
   video (picked via `PhotosPicker`, copied into the library's `Media/` folder)
   or a YouTube link (`ClipSource.youtube(videoID:)`). Folders/clips persist as JSON in
   `LearningStore` (mirrors `PlaylistStore`) under `<Application Support>/MazutLearning/`.
   iCloud sync is **manual** and still hidden (`LearningSync.isOffered = false`, not yet tried on real
   devices; add it to the in-app privacy policy when turning it on): the button in the tab's header runs `LearningCloudSync` (iCloud Documents,
   container `iCloud.com.tarmi.Mazut`, folder `MazutLearningSync/`). The local library stays primary; the
   merge is a union by id where only `deletedIDs` removes, with titles/order taken from the side that
   changed since `last-sync.json`. Known problems to
   fix before showing the button: an item added to a folder deleted elsewhere is lost, a save already in
   flight (import, YouTube title) overwrites the merged index, a first sync publishes its index if the
   cloud one isn't listed within 8 s, `writeIndexFile` swallows coordination errors, conflict versions are
   dropped before the merged index is written, and downloads/copies don't survive suspension cleanly. Songs, notes,
   chord edits and playlists are **not** synced.
   This is the **only feature in the app that touches the network**: YouTube playback embeds the standard iframe player in a `WKWebView`
   (`YouTubePlayerView`) since there's no way to get a directly playable URL from a YouTube
   link without violating its terms; thumbnails/titles come from YouTube's public
   `img.youtube.com` and `oembed` endpoints. Local clips play via AVKit's `VideoPlayer`.
7. `MazutWidget/` — widget extension (`MazutWidgetExtension` target) with the lock-screen
   Live Activity: per-stem on/off buttons via `ToggleStemIntent` (an `AudioPlaybackIntent`,
   so it runs in the app process). `StemActivityShared.swift` compiles into **both** targets
   (sync-group membership exception in the pbxproj).

8. `Metronome` + `TimingCoach` (`Mazut/Audio/`) — the Metronome tab's "Check my timing":
   the microphone tap lives on the metronome's own `AVAudioEngine`, onsets are graded against
   the click grid. With headphones nothing needs removing. Over the **phone's own speaker**
   the click becomes a 6 ms tick (`Metronome.shortClick`) and `ClickCanceller` (bottom of
   `TimingCoach.swift`) takes it out: blank ~7.5 ms around the tick, subtract a learned
   template for the next 80 ms. Other loud routes (AirPlay, HDMI, car, Mac) and the Drums
   sound over a speaker are refused.

9. Import and demo songs. `ContentView.importSongs` queues `ImportSource`s (audio or video files,
   videos from the photo library) and `runImports` separates them one by one: a failed song doesn't
   stop the rest, one song opens in the player, several only land in the library. "Open in Mazut"
   (`CFBundleDocumentTypes` in `Mazut/Info.plist`) goes through `SongInbox`, because a file can
   arrive while the intro is still up and `ContentView` doesn't exist. Video sound is read with
   `AVAssetReader` (max 15 min, both platforms). A cancelled or failed separation deletes its cache
   folder — all six files exist from the start, so it would otherwise pass for a finished song.
   Leaving the app **pauses** the separation (`ForegroundGate`): iPhones give no GPU in the
   background. A segment during which the app left is dropped and repeated with a reloaded model.
   Running on the CPU in the background was considered and rejected: `.cpuOnly` gives 9.2 dB with the
   shipped fp16 model (GPU 56.9, same segment, measured on a Mac 2026-12-23) and is ~4.7x slower.
   Picked songs are first copied to `<Application Support>/MazutImports/`, so the queue also survives
   iOS killing the app (`resumeImports`; the interrupted song starts over). `.attempt` marks the song
   in progress; it is written only in the foreground and cleared on going to the background: still there at launch = the app crashed on
   that song, which is then dropped instead of crashing every launch. `.unfinished` in a song's cache
   folder means its stems are partial; `StemCache.stems(for:)` ignores such a folder. It is removed last,
   after the name, artist and cover are saved: a cache hit never adds them later. All GPU work, loading the
   model included, goes through `inForeground`, which repeats whatever the app left in the middle of.
   `Mazut/Demo/` holds two demo songs **already separated** (`demo-<slug>-<stem>.m4a`, Git LFS, plus
   `demo-songs.json`); Android packs the same folder as assets. `DemoSongs` copies them into the
   library once (remembered per song), so a deleted demo stays deleted. Only recordings licensed for commercial use *and*
   adaptation (CC BY, CC0; not NC or ND) may go there, and each must stay credited (iOS Settings ›
   Music Credits, Android "Demo song credits" under the list). Stems must be 44.1 kHz stereo:
   `afconvert` silently drops to 24 kHz at low bit rates.

### Updates must not lose user data
The app is out with testers: whatever a released build saved, every later build must read. iOS keeps the
container across updates, so only our code can lose it.
- **Run `tools/update_check/run.sh` before every upload** (add the path of a container backup to check real
  data too). It loads and re-saves files of earlier builds with the app's own stores and fails if anything
  is dropped. When a build that changed a stored format is uploaded, add its files as
  `fixtures/<version>-<build>/`; never edit or delete an existing fixture to make the check pass.
- New stored fields are optional; never rename or repurpose a key, an enum raw value (`StemKind`,
  `TabTechnique`, …), a `ClipSource` case, a file or folder name, or a UserDefaults key. A new `StemKind`
  case would make `StemCache.stems(for:)` reject every existing song.
- User JSON goes through `UserFile`: an unreadable file is copied to `<name>-unreadable-<hash>.json` before
  it can be overwritten, and writes are atomic. `SongNoteStore` and `LearningStore` have their own version.
- `UpdateBackup` copies all user JSON to `MazutBackups/` on the first launch of each new build (last 10
  kept). It runs first in `MazutApp.init`; keep it ahead of anything that reads or migrates data.
- Throw away a separation with `StemCache.discardSeparation`, not `delete`: it keeps notes, loops and
  chord corrections. `delete` is only for the user deleting a song.
- Never change the bundle ID or the team: that is a different app to iOS, with an empty library.

### Known traps (do not regress)
- **Timing check over the speaker — what already failed, measured on a device** (details in
  the `TimingCoach.swift` header and on `ClickCanceller`): notch filters on the click; a
  one-off learned echo; **voice processing / system AEC** (removes the click by ducking the
  microphone → ~50 ms dead zone centred on the beat; also reconfigures the engine on start);
  connecting `inputNode` into the render graph while tapping it (a 23 ms block of zeros in
  every 3–4); learning the tick template from windows with playing in them, or aging out the
  template's quiet reference windows (both make the template *add* notes nobody played).
  The canceller counts microphone samples against click frames, so it needs input rate ==
  click render rate. A hidden switch (Settings › tap the version 5×) records takes as
  WAV + notes for offline analysis.
- **Core ML output strides**: `time_out` is channel-stride-padded (343984, not 343980) for
  ×16 alignment. `consume()` in `DemucsSeparator` reads outputs via `.strides`, never
  assuming contiguity. Ignoring strides silently breaks the time branch (~2 dB) while the
  spectral branch still looks fine.
- **Model I/O must stay fp32; do NOT enable the ANE.** The neural core uses **fp16 compute**
  (faster GPU) but **fp32 inputs/outputs**. If the model emits fp16 `spec_out`, the Swift
  `consume()` reads it as `Float` (4 B) and crashes (`EXC_BAD_ACCESS`) — `convert_mixed.py`
  forces fp32 outputs for this reason. Keep `computeUnits = .cpuAndGPU`: the ANE (`.all`)
  produces **garbage** for this model (spec −28 dB / time −1.6 dB), proven with both full-fp16
  and mixed precision — do not switch to `.all` to "speed it up." (fp16 *compute on GPU* is
  fine, ~54 dB; the old "fp16 destroys the time branch / fp32 is mandatory" note was from an
  older coremltools setup and no longer holds.)
- **`reduce_mean` ops must stay fp32 in the fp16 model.** Since macOS/iOS 27, fully fp16
  normalization reductions wreck the spectral branch (spec 10 dB instead of 57, while time
  still looks fine at 54 dB). `convert_mixed.py --full-fp16` keeps them fp32 at no speed
  cost. Always check **both** spec and time SNR with `snr_check.py` after any conversion or
  OS update.
- **`spec_out` is read strided in ISTFT** (`re[k*T+t]`, stride T). `consume()` copies it to a
  contiguous CPU buffer once (sequential memcpy) before ISTFT — keep that; it avoids strided
  access into GPU-backed Core ML output memory.
- **`StemMixerEngine` must stay a singleton.** Its `init()` binds global bridges (remote
  commands, interruption observers, `StemToggleBox.onToggle` for the Live Activity buttons).
  SwiftUI re-runs the `ContentView` initializer (e.g. on lock/background), so a plain
  `@State … = StemMixerEngine()` creates throwaway instances that re-point the bridges at an
  empty engine — lock-screen buttons then silently do nothing.
- **Audio session calls go through `AudioSessionHandoff`.** `setCategory`/`setActive` block the
  main thread (Thread Performance Checker flags them), so `activatePlayback` skips a category
  already set and a session already active (`isActive`, cleared on interruptions, media reset
  and returning to the foreground idle; a stale async activation is dropped by `generation`),
  and activates with `setActive(true)` on a private serial queue — not iOS 27's `activate(options:)`, suspected (not yet confirmed in the log) of making play wait up to ~2 min after returning from the background. `StemMixerEngine.play()` therefore starts in the
  completion: `isStarting` until then, and pause/stop/load drop a pending start (`playRequest`).
  Anything deciding whether a song is sounding checks `isPlaying || isStarting`.
  Don't add a bare `setActive(true)` to a play path.
- **`UIBackgroundModes`/`NSSupportsLiveActivities` live in the partial `Mazut/Info.plist`**,
  merged with the generated plist. `INFOPLIST_KEY_UIBackgroundModes` as a build setting is
  silently ignored by Xcode — don't "simplify" back to it. Both Info.plist files are excluded
  from resources via `PBXFileSystemSynchronizedBuildFileExceptionSet` entries in the pbxproj.
- **`StemChannel` in `MazutWidget/StemActivityShared.swift` must match `StemKind.allCases`
  order** (vocals, drums, bass, guitar, piano, other) — the Live Activity encodes channel
  state as a positional `[Bool]`.

### Performance — profile in Release ONLY
Separation is **GPU-bound in Release**: ~720 ms/segment, ~22 s for a 3.5-min song
(~9.5× realtime) on iPhone 13 mini. The CPU side (per segment: STFT ~14 ms, ISTFT ~96 ms,
AAC write ~77 ms) hides behind GPU inference; `DemucsSeparator` logs a `[Mazut] profil/segment`
line (os_log, subsystem `com.tarmi.Mazut`) with the breakdown.

**Never profile/benchmark separation in an `-Onone` build** (Debug used to be one). Swift `-Onone` inflates the vDSP DSP loops
(`DemucsDSP` STFT/ISTFT) ~50–60× (ISTFT 96 ms → ~5600 ms), making it falsely look
CPU/ISTFT-bound. The real bottleneck is the model, so speed work means model precision, not
the Swift DSP — which is already near the `.cpuAndGPU` ceiling.

## Android port (`android/`)

A **rewrite**, not a port. What transfers is the I/O contract, the DSP constants, the
pipeline architecture, and the model weights — nothing else. Status: the native core is
done and verified on a device; the Kotlin/platform layer is in progress.

```
android/core/          portable C++17, no dependencies
  demucs_dsp.{h,cpp}   STFT/ISTFT            ≙ DemucsDSP.swift
  pipeline.{h,cpp}     segmentation, overlap-add, sliding window
                                             ≙ DemucsSeparator.separate(url:)
  ort_inference.{h,cpp}  Inference over the ONNX Runtime C++ API
  *_test.cpp           host + on-device verification
  ./test.sh            host tests
  ./test_device.sh     cross-compile (NDK), push, run all three on the phone
  ./fetch_onnxruntime.sh   extracts ORT headers + arm64 .so from the Maven AAR
                           (version comes from app/build.gradle.kts, not a second constant)

android/app/          Kotlin: MediaCodec decode, AAC/WAV stem writing, SHA256 cache, JNI
  SeparationService   foreground service (dataSync) + partial wake lock
  SeparationBus       separation state and the queue of songs, held outside the Activity
  DemoSongs           copies the bundled demo songs into the library ≙ DemoSongs.swift
  StemPlayer          6-stem synchronized playback, speed, A–B loop ≙ StemMixerEngine
  Practice            practice.json + PracticeSession   ≙ PracticeSettings + ContentView
  TempoDetector       song BPM from the drums stem      ≙ TempoDetector.swift
  SongLibrary         meta.json per song → the library list ≙ StemCache.library()
  Waveform            waveform-v1.bin (RMS, 1 byte/bucket) ≙ Waveform.swift
  ChordDetector       chords per beat, line-for-line port ≙ ChordDetector.swift
  ChordTrack          ChordTrack + ChordStore (chords-v1.json, chord-edits.json)
  ChordSession        the open song's chords: background analysis, cache, edits
  SongNote            tab notes + notes.json, same schema and rules as iOS SongNote.swift
  NoteSession         the open song's notes, saved on every edit ≙ SongNotebook
  Playlists           playlists.json, same schema as iOS Playlist.swift
  Metronome           click / drum grooves, ported from Metronome.swift (no timing check)
  Learning            MazutLearning/folders.json, same schema as iOS LearningStore
  learning/           the drills' theory + mic: Chords, Scales (+ KeyTheory), MusicTheory,
                      Tuner (AudioRecord + YIN), NoteTrainer   ≙ Mazut/Learning/*.swift
  ui/                 Compose screens, design mirrored from iOS ContentView.swift:
                      Theme (mazut_red #A00500 + the same wallpaper), StemKind,
                      Controls (tab header, M3 bottom bar, segmented, slider),
                      LibraryScreen (song list), PlaylistsScreen, MetronomeScreen,
                      AddToPlaylistSheet, PlayerScreen (timeline + 6 faders),
                      LearningScreen (folders + YouTube links), LearningKit,
                      ChordsScreen, CircleOfFifthsScreen, ScalesScreen, NoteTrainerScreen,
                      ChordSheets (circle of fifths + chord correction from the player),
                      NotesSheet (notes list + tab editor; modal, unlike iOS)
  MainActivity        four tabs, the player over them, the queue, the adb switches
  ./run.sh            build + install + push the model + launch + follow the log
  src/androidTest/    Compose UI tests (timeline gestures) — see "Playback"
```

Separation runs in `SeparationService`, not in the Activity: it takes ~5 minutes and
Android may kill the process once the app leaves the foreground. `SeparationBus` holds the
state so a destroyed/recreated Activity (rotation, memory pressure) neither loses progress
nor starts a second run. This is the Android counterpart of the iOS `UIBackgroundModes`
entry.

Two flavors, like the two iOS schemes: **dev** (default; "Download songs" link, icon with a TEST band)
and **prod** (neither; the only one that may go to Play). They differ only in `src/dev` and `src/prod`
(`DOWNLOAD_SONGS`, `ic_launcher_art.png`), so the link's address and label aren't in the prod package at
all. Same `applicationId`: one replaces the other and keeps the library. `./run.sh` builds dev,
`./run.sh --prod` prod. There is no per-branch difference on Android. Release is still signed with the
**debug key**: make a real upload key before the first Play upload (phones with a debug-signed install
will then have to uninstall, losing their library).

**Updates must not lose user data** — same rules as iOS (see "Updates must not lose user data"), same
`UserFile` / `UpdateBackup` / `StemCache.discardSeparation`. `UpdateCheckTest` (JVM,
`./gradlew :app:testDevDebugUnitTest`) is the Android side of `tools/update_check` and reads the same
fixtures; run it before every upload.

The dev harness runs a whole separation from `adb`, with no screen interaction. **All adb
switches work only in a debuggable build** (`./gradlew :app:installDevDebug`; `MainActivity`
checks `FLAG_DEBUGGABLE`): the activity is exported, so in release any installed app could
otherwise wipe a song's cache (`fresh`) and start a 5-minute separation. Debug is not slower
here (see below). `adb install -r` kills the running app — check that nobody is separating
on the phone first (`adb shell pidof com.tarmi.mazut`), it once cut a user's run short:
```bash
adb push song.mp3 /sdcard/Android/data/com.tarmi.mazut/files/
adb shell am start -n com.tarmi.mazut/.MainActivity --es file song.mp3 \
  --ez fresh true      # clear this song's cache first (adb shell pm clear is
                       # refused on HyperOS: SecurityException CLEAR_APP_USER_DATA)
  --ez wav true        # write WAV instead of AAC (no encoder — diagnostics)
  --ez export true     # copy the stems where adb pull can reach them
```

The model is a separate ONNX export of the **same** core: `conversion/export_onnx.py`
(plus `mha_onnx.py`, needed because the ONNX exporter chokes on
`F.multi_head_attention_forward`). It is fp32 and **better** than the shipped Core ML fp16
(worst channel 51.2 dB vs Core ML's 22.7/15.7 dB on two stems of a real song).
`*.onnx` is gitignored — 109 MB, regenerate it.

Verified end to end on a real song (Redmi Note 14 4G / Helio G99, Release): a 219 s song
takes **347 s** at `overlap = 0.25` (38 segments, ~1.6× realtime; iOS: ~26 s), and the six
stems land at **38.8–65.8 dB** vs PyTorch at the same settings — better than the Core ML
fp16 model iOS ships today (56.6/53.7 overall, 22.7/15.7 dB on two stems of the same song).

Per-segment breakdown (`profil:` in logcat, the `profil/segment` equivalent):
inference ~7800 ms (89 %), DSP ~1000 ms (10 %), stem writing ~80 ms (1 %). Cold start costs
~1.9 s once per process (paging 109 MB of weights) — not per segment.

Second device (Xiaomi 24129PN74G / Snapdragon 8 Elite SM8750, 12 GB, Release, same song,
same settings, 8 threads, 2026-12-01): **95 s and 101 s** over two back-to-back fresh runs
(~2.2× realtime, ~3.5× faster than the G99). Per segment: inference **2075 ms** in both runs
(87 % / 82 %), DSP 287 / 424 ms, stem writing 27 ms. No throttling after both runs (thermal
status 0, CPU ~43 °C), so on this phone the spread between runs came from DSP, not inference.
Stem quality was not re-checked here: same model and code, not measured on this device.
The thread count was not tuned for its 2 big + 6 smaller cores.

**Debug and Release are equally fast here — unlike on iOS.** Measured on the same song:
Debug 316 s (inference 7452 ms/segment, DSP 800 ms), Release 334–344 s (7810–7979 ms,
~1000 ms). Debug came out *faster*, which can only be thermal (the phone had been idle for
hours), and that is itself the point: the build type is not a factor here. Three structural
reasons — 88 % of the time is inside ORT's prebuilt `.so` (identical in both), `cppFlags`
sets `-O2` in `defaultConfig` so **Debug has no `-O0`** (verified in
`compile_commands.json`), and the Kotlin layer is ~1 % and JIT-compiled by ART either way.
So the iOS rule ("never profile in Debug", where Swift `-Onone` inflates the DSP 50–60×)
does **not** carry over **for separation**: profiling it in a Debug build is fine. It does
**not** hold for playback, which is Kotlin on real-time threads: the same start-of-playback
test gave 0–3 underruns over four Debug runs and 0 over five Release runs (`prekidi` in the
`MazutPlayer` log). Judge glitches only in Release — since the adb switches are Debug-only,
that means a local Release build with `devIntent` temporarily returning the intent, never
committed.
Keep `-O2` in `defaultConfig`, though — move it under `release` and this stops being true.

**Per-segment inference varies ±11 % between runs** (7810–8722 ms measured across four
runs of the same song, thermal), so wall-clock comparisons of two settings need more than
one run each. Projecting a change from segment count alone overestimated the `overlap`
switch by 36 s.

### Playback (`StemPlayer`)
One thread mixes block N from all six stems into a single `AudioTrack`; the decoding is
on six `StemWorker` threads (one per stem) that execute read orders ~370 ms ahead. Six independent players (`AudioTrack` or ExoPlayer) have six clocks and drift
apart — audible when the same bar comes from six sources. iOS gets sync from a shared host
time in `StemMixerEngine`; Android has no equivalent, so mixing in our own code is the only
reliable route, and it makes sample-exact sync true by construction.

**Oboe/AAudio are not needed here.** They solve *latency*, and there is no live input — just
playback. `AudioTrack` in blocking-write mode supplies both the clock and backpressure.
Oboe only becomes necessary for the metronome and timing coach.

State: volume/mute/solo live on the UI thread and are published as one new array
(copy-on-write) that the audio thread reads as a snapshot — no locks, and no field crossing
the thread boundary unguarded.

Verified on device via `--ez selftest true` (solo, mute, volume, seek, each visible in the
`MazutPlayer` log line that prints position, peak, gains, speed, loop and `prekidi` —
the track's underrun count).

**Decoding must stay parallel and ahead.** With all six decoders pumped in turn on the
mixing thread, a 23 ms block took 16–40 ms to read (median 22 — every dequeue is IPC to
`media.swcodec`, so the time is waiting, not computing): playback sat at the edge of
real time, and an A–B loop jump (codec flush + 100 ms pre-roll, ~200 ms) caused 2–3
underruns per jump. Workers + 16 blocks of lookahead: 0 underruns. `pump()` also fills
every free codec input, not one per call.

Speed (50–100 %, pitch kept) is `PlaybackParams` on the track — AudioFlinger's time
stretch, the counterpart of `AVAudioUnitTimePitch`. `playbackHeadPosition` counts
**content** frames at any speed (measured: 0.5× moves the song 5 s per 10 s of clock).
The A–B loop is decided when read orders are **issued** (at B the next order seeks to A,
gapless) and the position when blocks are **written** (`Mark`: track frame → song frame
wherever a block doesn't continue the previous one), so the screen jumps to A exactly
when A is heard. Seeks are now sample-exact (`StemReader.seekTo`: seek 100 ms early, drop
decoded output by presentation time) — `SEEK_TO_CLOSEST_SYNC` was up to 23 ms off, which
made A drift. Per-song state lives in `practice.json` (same JSON as iOS `PracticeSettings`)
via `PracticeSession` (process-level, like `PlayerHolder`); same loop rule as iOS (always
saved, always restored off).
`TempoDetector.kt` is a port of the Swift one (same `VERSION`); on the test song Kotlin
97.16 vs Swift 97.21 BPM. ~6.5 s on the G99 (Swift on a Mac: 0.07 s); it was 17 s, 94 % of
it decoding: the system AAC decoder costs **~0.9 ms per `queueInputBuffer`** (one per
1024-sample frame), measured, not the output wait (1 s) or our copying (3 s). Neither
filling every free input nor thread priority changed it; decoding the stem in 4 parts
on 4 codecs in parallel did (8 parts: no further gain — `media.swcodec` saturates).
The same per-frame cost slows `AudioDecoder` (separation input, waveform). `ParallelDecoder`
splits it the same way, but only for formats proven **identical to sequential decoding over
the whole file** on the phone (`--es decodetest a.wav,b.mp3,…` compares sample by sample):
wav 4.7–5.9×, flac 4.9–5.8×, opus 2.9–4.6×. Parts are aligned by the audio itself (seam
overlap must match bit-exactly; silent overlaps are refused), not by timestamps: after a
seek CBR mp3 was off by 1359/1071 samples and opus by −312 (its pre-skip). Deliberately
**not** parallel: **AAC** — the Android AAC decoder has a limiter whose state depends on the
whole history, so after a seek peaks are limited differently and it diverges *later* (the
seam check passed while 495k samples differed by up to 0.89); **mp3** — seeking is
approximate even for CBR. Both go straight to sequential (a failed attempt would cost ~5 s).
Add a format to `VERIFIED_MIMES` only after `decodetest` shows zero difference. adb: `--ez practicetest true` walks loop,
0.5× speed + metronome, end of song; `--ez retempo true` ignores the cached tempo once.

The ruler drags the loop like iOS `SongTimelineView` (drag on empty = new loop,
switched on; near an edge = move A/B; inside = move all; tap inside = on/off), drawn
as a local draft and committed once on release via `setLoopRegion`.

**Gestures are verified by an instrumented test**, `app/src/androidTest/…/SongTimelineTest`
(`./gradlew :app:connectedDevDebugAndroidTest`): `input swipe/tap` is refused on HyperOS
like `input keyevent`, but a test may touch its own app. Running it installs the
**debug** build over the release one; `adb install -r` the release APK afterwards.
Without `android.injected.androidTest.leaveApksInstalledAfterRun=true` (in
`gradle.properties` — keep it) AGP **uninstalls the app after the tests**, wiping its
data: the separated-song cache, `practice.json` and the model in `Android/data`. That
happened once (2026-12-01) and the phone's library was lost.

Timeline zoom (pinch, playhead at ⅓, smooth follow per frame), ±5 s skip buttons with
hold-repeat, and chords: `ChordDetector.kt` is a line-for-line port of the Swift detector
(same `VERSION`, same `chords-v1.json`/`chord-edits.json` via `ChordTrack.kt`/`ChordStore`),
run once per song in the background by `ChordSession` (process-level, like `PracticeSession`).
Chord lane in the timeline (tap = seek, long-press = `ChordEditSheet`), default zoom from the
median chord length, circle-of-fifths button → `ChordWheelSheet` (`FifthsWheel` with
current/next). Parity with iOS: `conversion/chords_parity.sh listen_test/onnx pytorch_`
compiles the app's Swift detector into a CLI and runs the JVM test
`ChordDetectorParityTest` on the same WAVs (skipped without `-PchordsStems`); 100 % agreement
on all four stem sets (2026-12-03). Re-run it after changing either side.
On the device (Redmi 24116RACCG, MT6789, debug build) a 241 s song takes **42 s** to analyse
once (71 chords), then 2–57 ms from the cache. While the song plays (first open, tempo detection
running too) it takes 64 s; measured in Release on the same phone: **0 underruns** across that
whole window and in four 50 s cold/warm runs, so the extra decoding does not starve playback
there. Not measured on the slower G99. `--ez rechord true` skips the chord cache once. adb: `--es song <part of name or hash>` opens a
cached song without separating, `--es chordsheet wheel|edit` opens that sheet,
`--ez chordtest true` corrects one chord "everywhere", undoes it and logs `chordtest: … OK`
(tag `MazutChords`). Quote a value with spaces **inside** the shell string —
`adb shell "am start … --es song 'another brick'"` — otherwise `am` takes the second word
for a URI and silently drops every switch after it. The phone's log buffer is 256 KB and
rolls over in seconds; `adb logcat -G 16M` before a long run.
Notes: `--es songnotes list|edit` opens the sheet. `SongNoteTest` (JVM) covers the tab rules and the
JSON; change them together with iOS `SongNote.swift`. `SongNotesTest` (instrumented) taps through the
editor and the timeline's note lane; so far it ran only under Robolectric in a throwaway copy, not on a phone.
Timeline rule: no per-frame loops while idle (`withFrameNanos` in a `while(true)`) — they
burn frames with nothing playing and make every Compose UI test time out
(`ComposeNotIdleException`); follow-resume uses `snapshotFlow` on the position state.

First-launch intro: `ui/OnboardingScreen.kt` (iOS `OnboardingView`, same `hasSeenIntro` key). Its pages
list only what Android has — update them when a feature lands. A debug launch with any extra skips it;
`--ez intro true` shows it.

Not in this version: the timing check, the Learning tab's video/photo/document items, and background playback/MediaSession.

**Cancelling a separation** (overlay button, like iOS, plus a Cancel action on the notification) sets
`SeparationBus.cancelRequested`; the wrapping `StemSink` in `MazutSeparator` returns `false` on the next
segment, which stops the native pipeline the same way an encoder failure does — no separate JNI path. It
cancels the whole queue; songs already finished stay. The
partial cache dir is deleted after the encoders are aborted. Measured: stops within one segment (5 s on the
MT6789). adb: `--ez cancel true` (`MainActivity` is `singleTask`, so a running app should get the
intent in `onNewIntent`; before that it needed `am start --activity-single-top …`. Not re-checked on a phone).

**Songs from other apps** (Share / Open with) wait in `IncomingSongs` for a confirmation: the activity is
exported, so without it any app could start a separation. Only `content://` is accepted. `singleTask` is
needed because sharing would otherwise open a second `MainActivity` in the other app's task, over the same
process-wide player. Sharing, the queue, cancel-then-add and the queue in the background were checked on
the MT6789 (2026-12-23).
Read permission for a shared song dies with the Activity that received it, and passing on one we no longer
hold throws from `startForegroundService` — `SeparationService.start` then passes on only those we still hold.
**Android 15+ gives `dataSync` about 6 h a day in the background**: `onTimeout` must stop the service within
seconds, faster than a segment, so the worker thread lives in the companion object and outlives the service.
It usually doesn't get to finish: once the service is no longer in the foreground, Android or HyperOS kills
the process for its ~4.5 GB (3 s and 17 s after, measured), and HyperOS's force-stop also removes its
notifications. So `onTimeout` itself posts the notification and saves the message (`StoppedNotice`), and
the next launch shows it. To test with a real timeout: `adb shell device_config put activity_manager
data_sync_fgs_timeout_duration 12000`, start a separation, leave the app; `device_config delete` it afterwards.
**Surround sound** goes through `Downmix` (sequential decoder only): keeping the first two channels drops
the centre, i.e. the lead vocal. iOS reads such files with `AVAssetReader` for the same reason. The mix can
pass 2.0, so both platforms turn the song down to a peak of 1.0; otherwise the stems are clipped on writing.

### Tabs: Songs, Playlists, Metronome, Learning
Same names and order as iOS, but the bar is Android's own Material 3 `NavigationBar` (chosen
over a copy of the iOS floating capsule after trying both on the phone), translucent with a
blur of what is behind it via the Haze library (`dev.chrisbanes.haze` 1.5.4 — 1.6+ pulls
Compose 1.8+; no blur below API 31, a denser tint instead). Tab content is drawn **under** the
bar so the blur has something to show: every list adds `LocalBottomInset` to its bottom
padding and bottom-pinned buttons lift by it — a new scrolling screen must do the same, or
its last row ends up hidden behind the bar. Songs are added to a playlist by
**long-pressing** a row (menu: Add to playlist / Delete) — the Android stand-in for the iOS
swipe; the sheet also sets the song's artist (`SongLibrary.setArtist` → `meta.json`), which
is what fills the automatic Artists section. Playlist playback auto-advances with the
playlist's pause; library playback does not (same rule as iOS `openCached`).

Learning (`ui/LearningScreen.kt`) mirrors iOS `LearningView`: the root is a folder like any
other with the Practice section above it, subfolders open inside the tab, long-press gives
Rename/Delete. Only **YouTube links** can be added, and they open in the YouTube app or the
browser via `ACTION_VIEW`: the app deliberately has no `INTERNET` permission, so there is no
embedded player, no thumbnail and no fetched title (the add dialog asks for a title instead).
`folders.json` keeps the iOS Codable shape (`source: {"youtube": {"videoID": …}}`, `dateAdded`
in seconds since 2001, `deletedIDs` tombstones) so a library can move between platforms.

The four drills are ports of the iOS ones. The theory in `learning/` (`Chords.kt`,
`Scales.kt`, `MusicTheory.kt`) is a line-for-line translation and was checked against the
Swift source by dumping every chord shape, all 24 keys with their chords and every scale
position in all 12 keys from both and diffing: identical (1848 lines). Re-run that check after
changing either side — a wrong shape or spelling crashes nothing. Find the Note needs
`RECORD_AUDIO` (the only runtime permission besides notifications), asked on its Start. The
tuner reads `AudioRecord` (`UNPROCESSED`, else `VOICE_RECOGNITION` — no AGC, the counterpart
of iOS `.measurement`) in chunks sized from the device rate to ~85 ms (4096 at 48 kHz, like the iOS tap), since
`NoteTrainer.HOLD_READINGS` counts readings, not milliseconds — a fixed 4096 would make the
hold ~10 % longer at 44.1 kHz. `Tuner.stop()` stops (never releases) the recorder so a
blocked `read` returns; the reader thread releases it, and `start()` waits for that thread
by re-posting, never by blocking the main thread. The mic stops when the screen
leaves or the app goes to the background (`ON_STOP`). adb: `--es learn chords|circle|scales|notes`
opens a drill, `--ez notesstart true` starts a round (the `MazutTuner` log tag shows read
errors). `install -g` is refused on HyperOS, so grant the mic once by hand or with
`adb shell pm grant com.tarmi.mazut android.permission.RECORD_AUDIO` (not yet tried on HyperOS).

`Metronome` is a process-level object (like `PlayerHolder`) that loops a pre-rendered
one-measure buffer into a blocking `MODE_STREAM` `AudioTrack` — sample-accurate the same
way as iOS `scheduleBuffer(.loops)`. Not `MODE_STATIC` + `setLoopPoints`: 6/4 at 40 BPM is
~9 s of audio, beyond what a static buffer reliably gets. adb switches, since the screen
cannot be tapped: `--es tab songs|playlists|metronome|learning`, `--es learn …` (above), `--ez metronome true|false`,
`--ei bpm N`, `--es sound click|drums`, `--es groove basic|rock|shuffle|funk|waltz|bossa`
(a groove also switches the sound to drums — it is inaudible with the click); the
`MazutMetronome` log line shows what started.

Every metronome change (tempo, time signature, sound, groove, start/stop) goes to one
background thread and builds a **fresh** `AudioTrack` with its own writer thread and its own
stop flag; requests are coalesced, and the BPM slider commits only on release. Reusing one
track via pause/flush with a shared `writing` flag let a writer that missed its join keep
writing the old measure next to the new one, and `flush` is not guaranteed to reset
`playbackHeadPosition` (the beat indicator reads it). Don't "simplify" back to that.
The track is released **by its own writer thread** on exit, never by the control thread:
`release` while another thread sits in native `write` is a native race, and a writer that
misses the 500 ms join is exactly there. The control thread never reads Compose state —
`requestApply` snapshots it on the main thread (`Settings`, with a request number so a failed
start resets the button only if no newer request arrived).

### Screens (`android/app/.../ui/`)
The library list and the player are drawn to match iOS — same red, same wallpaper
image, same stem order/colours, same row layout, same timeline (ruler + waveform +
playhead). What makes that possible on the list screen is `meta.json` next to the
stems (name, date, duration, artist) plus `cover.jpg`: the cache key is a content
hash, so without that file a song has no name. It is written on separation **and on
a cache hit** (`onlyIfMissing = true`) — that hit is the only moment the source
file's name is visible again, and it is how songs separated before this existed get
a name instead of a short hash. The waveform is computed at separation time from the
already-decoded source; for older caches it is built once in the background from the
six stems, decoded **one at a time** with energy summed per bucket, so the whole mix
is never in memory.

### Android-specific traps (do not regress)
- **A cache is complete only with its `.complete-<ext>` marker**, written by
  `MazutSeparator` as the very last step. File sizes say nothing: the muxer writes data
  into all six files from the first block and the moov atom only in `stop()`, so a process
  killed mid-run (LMK, `adb install -r`) used to leave six non-empty unplayable files that
  the cache then served forever. Caches from before the marker are checked once (m4a only:
  every stem must open with a duration) and get the marker if they pass.
- **`StemPlayer` starts the track only once it holds `PRIME_BLOCKS` (7 of 8, ~160 ms)**, after
  opening and after every flush (seek): `play()` on an empty track used to start it dry
  while the decoders were still warming up — 2–13 underruns at start and after seeks.
- **`StemPlayer`'s track is released only by the player thread**, on its way out;
  `close()` pauses and joins. If the thread dies (decoder error, stem timeout) `play()`
  reopens the stems at the same position and speed (`recover`), else shows `failure`.
- **Never call `MediaCodec.start()` after `flush()` in synchronous mode.** That rule is for
  the *asynchronous* mode; in synchronous mode `flush()` leaves the codec Running and
  `start()` throws `IllegalStateException`, killing the player thread on the first seek.
- **Clamp the mix to ±1.0.** Not a precaution: AAC decoding overshoots (measured: vocals
  1.033, guitar 1.025) and the sum of six stems far more, so full volume clips without it.
- **Separation's resident footprint is ~2.4 GB native / 4.4 GB PSS** on a 4 GB phone, with
  ~700 MB swapped (peaks at 3.7 GB, then settles). It is bounded, not a leak, but it is
  close to the edge and is the likely source of the ±11 % per-segment variance. Untested
  lever: `threads()` returns 8 while 4→8 was measured to buy only 8 % speed, and the ORT
  arena grows per thread.
- **The adb harness cannot tap the screen** (`INJECT_EVENTS` refused), so UI-driven features
  need a switch: `--ez play true` auto-plays, `--ez selftest true` walks solo/mute/volume/seek.
  Adding a feature without one means it cannot be verified from here. It also cannot unlock
  the phone, so screenshots need the screen unlocked by hand; `adb shell svc power stayon usb`
  does wake it and keep it awake (that one is allowed), but the keyguard stays up.
- **`StemKind`'s display order is not the model's order.** The enum lists stems as iOS shows
  them (vocals, drums, bass, guitar, piano, other); its `model` field carries the index into
  the network's output (drums, bass, other, vocals, guitar, piano). Sorting the enum "to tidy
  it up" moves channels, and nothing crashes — the vocals just end up on the drums fader.
- **UI icons are hand-written vector drawables** (`res/drawable/ic_*.xml`), deliberately not
  `material-icons-extended`: that set is the single largest dex addition available here and
  twenty glyphs were needed. They can be checked without a phone by converting the `pathData`
  to SVG and rendering with `qlmanage -t`.
- **The pipeline is sequential, deliberately.** Do NOT copy the iOS GPU/CPU pipelining:
  on Android inference runs on the CPU, so overlapping DSP would steal the same cores.
- **ORT threads spin = off** (`MazutSeparator.SPIN`, `session.intra_op.allow_spinning = 0`). On the
  8 Elite in `android-bench` (2026-12-02), 8 threads *with* spinning was ~2× slower in three of four
  measurements (4080–4954 ms/segment) than without (1857/2595 ms); busy-waiting threads take cores from
  the ones computing. Confirmed on a real song on the MT6789 (Redmi Note 14 Pro, Release, 42 segments,
  2026-12-03): spin on 409 s (inference 7938 ms/segment) → spin off **327 s and 340 s** (6468 / 6734 ms),
  ~18 % faster. `--ei threads N --ez spin true|false` override both without a rebuild.
- **Keep the CPU EP with all cores.** Measured, not assumed: XNNPACK is 1.75× slower and
  wants 3.3 GB; NNAPI is 5.9× slower. int8 and a 3.9 s window both destroyed quality for
  no speed gain. The GPU path was assessed and rejected. See `conversion/README.md` before
  adding any EP.
- **DSP optimization is not where the time is.** The hand-written radix-2 FFT is 6× slower
  than vDSP, but that is 11 % next to inference. NEON or pffft would save ~10 s out of 223.
- **`OrtInference::open()` validates names, shapes and dtypes and fails loudly.** Keep it:
  Core ML silently returned a channel-stride of 343984 on iOS, and an fp16 output crashed
  the Swift reader.
- **Benchmark only after a warmup pass.** The first inference reads 109 MB of weights off
  disk; measuring it gives 8700 ms instead of 6700 and a 285 s estimate instead of 223.
- **An input one segment long is not one pipeline segment.** The stride is shorter than the
  segment (at `overlap = 0.25`, 257985), so 343980 samples produce **two** segments. Fixture tests that inject
  position-independent model output must set `overlap = 0`.
- **A twiddle sign error shows up as exactly −6.0 dB on half the cac channels** (real parts
  stay fine because `cos` is even). See `android/core/README.md`.
- **Never verify stems against a reference built with a different `overlap`.** The model's
  output for a given instant depends on where it sits in the 7.8 s window, so a different
  stride is a different answer. `onnx_check.py`, `DemucsSeparator.swift` and
  `android/core/pipeline.h` now all use **0.25** — keep them equal. When the apps were on
  0.1 and the reference on 0.25, the comparison reported drums 15.7 dB, other 4.4 dB and
  piano −0.4 dB for a pipeline actually at 53.9/54.9/36.5 dB, and three innocent culprits
  (the Kotlin conversion, the AAC encoder, the decoder) were blamed before the instrument
  was questioned.
- **AAC adds ~2048 samples (46 ms) of encoder delay.** All six stems get the same delay, so
  they stay aligned with each other and mixing is correct — but they are shifted against the
  original. The WAV path (`WavStemWriter`, `--ez wav true`) has zero delay, which is how the
  encoder was separated from everything else.
- **The partial wake lock is mandatory, not belt-and-braces.** A foreground service exempts
  the app from Doze but does **not** keep the CPU awake once the screen goes off — without
  `PowerManager.PARTIAL_WAKE_LOCK` separation stalls on screen-off. Verified by forcing deep
  Doze (below), 58/58 polls at `deep=IDLE`, separation finished in 339 s.
- **How to test background survival on HyperOS.** `adb shell input keyevent KEYCODE_POWER`
  (`INJECT_EVENTS`) and `settings put system screen_off_timeout` (`WRITE_SETTINGS`) are both
  refused, so the screen cannot be turned off from adb. Force Doze instead — a *stronger*
  test, since deep Doze is the state the foreground service exists to survive:
  ```bash
  adb shell dumpsys battery unplug && adb shell dumpsys deviceidle force-idle
  adb shell dumpsys deviceidle get deep        # must print IDLE while the run proceeds
  adb shell dumpsys deviceidle unforce && adb shell dumpsys battery reset   # always restore
  ```
  Four adb operations are blocked on this ROM: `install -g`, `pm clear`, `input keyevent`
  and `settings put`. Each one cost a debug cycle; work around them, don't fight them.
- **Stem writing must stay off the pipeline thread.** It was 179 s of 454 s (40 %) when the
  six AAC encoders were fed synchronously, stem after stem — not from arithmetic (the
  float→int16 conversion was 4 %) and not from waiting for the encoder (0 misses), but from
  ~113k binder IPC round trips to `media.swcodec`. One thread per stem plus
  `KEY_MAX_INPUT_SIZE = 64 KB` (15.9× fewer buffers) took it to 3 s.

### Why `overlap = 0.25`
Measured against a converged reference (overlap 0.75), not inherited from demucs. The error
falls monotonically with overlap — 0.1 → 0.25 → 0.5 gains ~4 dB per step on every stem with
real content — so 0.1 is genuinely **less accurate**, not merely different. Absolute error
at 0.1 reaches −34.7 dBFS on `guitar` (signal −16.5 dBFS), which is not safely inaudible
under a soloed stem; the comment that once called it a "negligible boundary artifact" was
wrong. Folding the error over the stride confirms it concentrates in the first ~15 % of each
stride, where the segments join (≈18 dB above the quietest part of the cycle).

Cost is ~19 % more segments: measured on Android as 322 → **347 s** (less than the 19 %
projection, because per-segment time varies ±11 % between runs); iOS is an estimate of
22 → ~26 s, not measured. Paid once per song, because both caches keep stems forever. Caches are keyed by source-file hash only, so songs
separated before this change keep their old stems until that song's cache is cleared; each
song stays internally consistent, so mixing eras in one library is harmless.

`piano` is the exception and it is **not** an overlap problem: on the test song its content
sits at −55.3 dBFS and the error sits at −55.4, unchanged across every setting (0.25 is even
marginally worse). The song has essentially no piano, so the model emits position-dependent
noise at the level of the "signal" — which is why its SNR looks catastrophic (−0.4 dB) while
being inaudible. Do not chase `piano` SNR on a song that has no piano.

## Regenerating the model (`conversion/`)

Only needed to rebuild `HTDemucs6sCore.mlpackage` from scratch; the app ships the LFS copy.
Pinned environment matters — coremltools 9.0 only supports up to torch 2.7, and numpy 2.x
breaks it. Python 3.9–3.12 all work (3.13 does not):

```bash
cd conversion
python3 -m venv .venv
.venv/bin/python -m pip install torch==2.7.0 torchaudio==2.7.0 "numpy<2" demucs coremltools soundfile certifi
# demucs downloads weights via torch.hub → needs SSL certs:
export SSL_CERT_FILE=$(.venv/bin/python -c "import certifi; print(certifi.where())")
.venv/bin/python convert_mixed.py --full-fp16   # → HTDemucs6sCore_fp16.mlpackage  (SHIPPED MODEL)
.venv/bin/python snr_check.py HTDemucs6sCore_fp16.mlpackage   # SNR per compute unit
```

The shipped model is **fp16** from `convert_mixed.py --full-fp16` (fp16 compute, fp32 I/O).
Copy it over `Mazut/HTDemucs6sCore.mlpackage` (it goes through Git LFS on commit).

Key scripts: `convert_core.py` (fp32 baseline; patches `_spec`/`_ispec` out, needs
`torch.backends.mha.set_fastpath_enabled(False)`), `convert_mixed.py` (fp16/mixed precision,
the shipped path), `snr_check.py` (SNR per compute unit — how the ANE-is-garbage finding was
made), `verify_core.py` (SNR vs PyTorch), `quantize_int8.py`/`optimize_model.py` (int8 weights,
37 MB — was shipped before fp16), `bench_istft.swift` (ISTFT microbenchmark; showed the DSP is
~12 ms on RAM, i.e. the device slowness was Debug `-Onone`), `gen_fixture.py` + `*_dev.swift`
(standalone macOS CLI validating the Swift DSP against PyTorch fixtures). Full findings and all
numeric constants are documented in `conversion/README.md` — read it before changing DSP or
conversion code.
