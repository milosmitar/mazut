//
//  AudioSessionHandoff.swift
//  Mazut
//
//  The one place that hands the audio session back to plain playback after the
//  microphone was in use (Tuner, TimingCoach), and that activates it for
//  playback (StemMixerEngine, Metronome).
//
//  Every AVAudioSession setCategory / setActive call blocks the calling thread,
//  and these come from the main thread (Thread Performance Checker flags them).
//  So: skip the category when it's already set, skip activation when the
//  session is already active, and activate asynchronously on iOS 27+.
//

import AVFoundation

enum AudioSessionHandoff {
    /// Whether the session is active, as far as Mazut's own calls and the
    /// system's interruptions tell (`noteActive`). Used only to skip a redundant
    /// activation; should it ever say "active" wrongly, AVAudioEngine.start()
    /// activates the session by itself.
    private(set) static var isActive = false
    /// Bumped whenever the session is known to go inactive; an asynchronous
    /// activation that completes after such a change is stale and must not mark
    /// the session active.
    private static var generation = 0

    static func noteActive(_ active: Bool) {
        if !active { generation &+= 1 }
        isActive = active
    }

    /// `.playback` category and an active session, then `done` (on the main
    /// thread; `false` if activation failed). Immediate when nothing needs doing.
    static func activatePlayback(_ done: @escaping (Bool) -> Void) {
        #if os(iOS)
        setPlaybackCategory()
        guard !isActive else { done(true); return }
        let session = AVAudioSession.sharedInstance()
        if #available(iOS 27.0, *) {
            let requested = generation
            session.activate(options: []) { ok, _ in
                DispatchQueue.main.async {
                    if ok, requested == generation { isActive = true }
                    done(ok)
                }
            }
        } else {
            let ok = (try? session.setActive(true)) != nil
            if ok { isActive = true }
            done(ok)
        }
        #else
        done(true)
        #endif
    }

    #if os(iOS)
    private static func setPlaybackCategory() {
        let session = AVAudioSession.sharedInstance()
        guard session.category != .playback || session.mode != .default else { return }
        try? session.setCategory(.playback, mode: .default)
    }
    #endif

    /// Back to `.playback` after recording.
    ///
    /// - `keepActive`: something of Mazut's is still sounding (a song, the
    ///   metronome). Deactivating under it would cut it off mid-song, so the
    ///   session stays active.
    /// - Otherwise the session is deactivated with `.notifyOthersOnDeactivation`,
    ///   so another app's audio that the microphone stopped (Spotify, a podcast)
    ///   is told it may resume.
    /// - `afterInterruption`: a call or Siri took the session; it is already
    ///   inactive and `setActive` would fail while the interruption lasts, so only
    ///   the category is reset.
    static func restorePlayback(keepActive: Bool, afterInterruption: Bool = false) {
        #if os(iOS)
        let session = AVAudioSession.sharedInstance()
        setPlaybackCategory()
        guard !afterInterruption else { noteActive(false); return }
        if keepActive {
            if !isActive, (try? session.setActive(true)) != nil { isActive = true }
        } else {
            try? session.setActive(false, options: .notifyOthersOnDeactivation)
            noteActive(false)
        }
        #endif
    }
}
