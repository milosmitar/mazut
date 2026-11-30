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

Note: iOS app code, comments, and UI strings are in English (translated from Serbian in
2026-08). `conversion/` and `android/` scripts, comments, and docs are in Serbian.

## Build & run

The app is an Xcode project with no package manager — open and build in Xcode:

```bash
open Mazut.xcodeproj
```

Targets iOS/macOS (deployment target 26.0, Swift 5.0, bundle id `com.tarmi.Mazut`).
There is no test target, no linter config, and no CI. "Verify" means run in the
simulator/device: pick a song → "Razdvoj pesmu" → listen to the 6 stems.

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
   (`abLoop`) is restored — an enabled one jumps to A — only when the user picked the song
   (library tap, next/previous in the library, fresh separation). Playlist playback and songs
   the app advanced to by itself (shuffle) get `persistLoop == false`: no saved loop, loop
   edits not saved, so a practice loop never traps playback. The
   metronome follows the speed via `Metronome.tempoScale` (= `engine.rate`; `bpm` stays the
   song's original tempo). On opening a song the metronome is set to its tempo:
   `TempoDetector` (drums-stem onset autocorrelation, vDSP; run once per song in the
   background, cached as `detectedBPM` in `practice.json`); a tempo the user sets in the
   player is saved as that song's `bpm` and wins. The Metronome tab's own BPM is restored
   when leaving the player. The player's scrubber is `SongTimelineView` (time ruler +
   waveform from `Waveform` cached as `<hash>/waveform-v1.bin`, pinch zoom; the loop is only
   a tint over the waveform, growing A→playhead between "Set A" and "Set B"); dragging on
   the ruler creates/resizes/moves the loop — a local draft, committed once via
   `engine.setLoopRegion` on release.
5. `ContentView` — single SwiftUI view: library list, file importer, transport, stem mixer.
6. `Mazut/Learning/` — the "Learning" tab: user-created folders of lesson clips, each a local
   video (picked via `PhotosPicker`, copied into the library's `Media/` folder)
   or a YouTube link (`ClipSource.youtube(videoID:)`). Folders/clips persist as JSON in
   `LearningStore` (mirrors `PlaylistStore`) under `<Application Support>/MazutLearning/`.
   `LearningStore` also has iCloud sync code (container `iCloud.com.tarmi.Mazut`), but it is
   **inactive**: the app has no iCloud entitlement yet (needs a paid developer account), so
   `url(forUbiquityContainerIdentifier:)` returns nil and the library stays local. Enabling it
   means adding the iCloud capability (iCloud Documents + that container) in Signing &
   Capabilities. This is the **only feature in the app that touches the network**: YouTube playback embeds the standard iframe player in a `WKWebView`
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

**Never profile/benchmark separation in Debug.** Swift `-Onone` inflates the vDSP DSP loops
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
  SeparationBus       separation state, held outside the Activity
  StemPlayer          6-stem synchronized playback   ≙ StemMixerEngine
  SongLibrary         meta.json per song → the library list ≙ StemCache.library()
  Waveform            waveform-v1.bin (RMS, 1 byte/bucket) ≙ Waveform.swift
  ui/                 Compose screens, design mirrored from iOS ContentView.swift:
                      Theme (mazut_red #A00500 + the same wallpaper), StemKind,
                      LibraryScreen (song list), PlayerScreen (timeline + 6 faders)
  MainActivity        the two screens, the queue, and the adb switches
  ./run.sh            build + install + push the model + launch + follow the log
```

Separation runs in `SeparationService`, not in the Activity: it takes ~5 minutes and
Android may kill the process once the app leaves the foreground. `SeparationBus` holds the
state so a destroyed/recreated Activity (rotation, memory pressure) neither loses progress
nor starts a second run. This is the Android counterpart of the iOS `UIBackgroundModes`
entry.

The dev harness runs a whole separation from `adb`, with no screen interaction:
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

**Debug and Release are equally fast here — unlike on iOS.** Measured on the same song:
Debug 316 s (inference 7452 ms/segment, DSP 800 ms), Release 334–344 s (7810–7979 ms,
~1000 ms). Debug came out *faster*, which can only be thermal (the phone had been idle for
hours), and that is itself the point: the build type is not a factor here. Three structural
reasons — 88 % of the time is inside ORT's prebuilt `.so` (identical in both), `cppFlags`
sets `-O2` in `defaultConfig` so **Debug has no `-O0`** (verified in
`compile_commands.json`), and the Kotlin layer is ~1 % and JIT-compiled by ART either way.
So the iOS rule ("never profile in Debug", where Swift `-Onone` inflates the DSP 50–60×)
does **not** carry over: profiling an Android Debug build from Android Studio is fine.
Keep `-O2` in `defaultConfig`, though — move it under `release` and this stops being true.

**Per-segment inference varies ±11 % between runs** (7810–8722 ms measured across four
runs of the same song, thermal), so wall-clock comparisons of two settings need more than
one run each. Projecting a change from segment count alone overestimated the `overlap`
switch by 36 s.

### Playback (`StemPlayer`)
One thread reads block N from all six files and mixes them immediately into a single
`AudioTrack`. Six independent players (`AudioTrack` or ExoPlayer) have six clocks and drift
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
`MazutPlayer` log line that prints position, peak and gains).

Not in this version: playlists, A–B loop, speed, metronome, background
playback/MediaSession, and cancelling a running separation (iOS has that button).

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
