//
//  CurrentChordView.swift
//  Mazut
//
//  The player's chord sheets, opened from SongTimelineView: ChordWheelSheet
//  (circle button) — the circle of fifths from the Learning tab, turned to the
//  song's key, lighting each chord as it comes — and ChordEditSheet (long-press
//  on a chord, or tap the chord's name in ChordWheelSheet) to correct it (detection gets ~20 % of the time wrong);
//  corrections are stored apart from detection, see ChordTrack.applying.
//
//  The row under the timeline that showed the current/next chord was removed
//  (2026-12): the zoomed chord lane shows the coming chords itself.
//

import SwiftUI

/// Half-height sheet over the player: the circle of fifths turned to the song's
/// key (its six chords tinted), the chord playing now filled, the next one
/// outlined. The player stays usable underneath at the medium detent. Tapping
/// the chord's name (top left) opens ChordEditSheet for the stretch playing at
/// that moment.
struct ChordWheelSheet: View {
    let engine: StemMixerEngine
    let track: ChordTrack
    /// The song these chords belong to; an edit carries it, so a correction can't
    /// land in the next song if the player moves on while the editor is open.
    let songID: String?
    let setChord: (_ songID: String, _ segment: ChordTrack.Segment, _ root: Int?, _ minor: Bool,
                   _ everywhere: Bool) -> Void
    let resetChord: (_ songID: String, _ segment: ChordTrack.Segment) -> Void

    @State private var editing: SongTimelineView.EditTarget?

    /// Edit the stretch playing now — captured at the tap, since playback moves on.
    private func edit(_ segment: ChordTrack.Segment?) {
        guard let segment, let songID else { return }
        editing = .init(songID: songID, segment: segment)
    }

    private var keySpot: WheelSpot {
        WheelSpot(pitchClass: track.key % 12, minor: track.key >= 12)
    }

    private func spot(_ segment: ChordTrack.Segment?) -> WheelSpot? {
        guard let segment, let root = segment.root else { return nil }
        return WheelSpot(pitchClass: root, minor: segment.minor)
    }

    /// Seconds before a change at which the next chord is highlighted.
    static let warnAhead: TimeInterval = 1

    static func accessibilityText(track: ChordTrack, current: ChordTrack.Segment?,
                                  next: ChordTrack.Segment?) -> String {
        var text = "Chord " + (current.map(track.name(of:)) ?? "none")
        if current?.edited == true { text += ", corrected" }
        if let next { text += ", next " + track.name(of: next) }
        return text + ", key " + track.keyName
    }

    var body: some View {
        let t = engine.currentTime
        let (current, next) = track.nowAndNext(at: t)
        let soon = next.map { $0.start - t <= Self.warnAhead } ?? false
        let key = keySpot

        VStack(spacing: 12) {
            HStack(alignment: .firstTextBaseline, spacing: 12) {
                HStack(alignment: .firstTextBaseline, spacing: 12) {
                    Button {
                        edit(current)
                    } label: {
                        HStack(alignment: .firstTextBaseline, spacing: 4) {
                            Text(current.map(track.name(of:)) ?? "N.C.")
                                .font(.system(size: 40, weight: .bold, design: .rounded))
                                .foregroundStyle(current?.root == nil ? Color.secondary : Color.primary)
                            // Says "tap to correct"; red once the user has set it.
                            Image(systemName: "pencil")
                                .font(.callout.weight(.semibold))
                                .foregroundStyle(current?.edited == true ? Color.accentColor : Color.secondary)
                        }
                    }
                    .buttonStyle(.plain)
                    .disabled(current == nil || songID == nil)
                    if let next {
                        Image(systemName: "arrow.right")
                            .font(.callout.weight(.semibold))
                            .foregroundStyle(.secondary)
                        Text(track.name(of: next))
                            .font(.title2.weight(.semibold))
                            .foregroundStyle(soon ? Color.accentColor : Color.secondary)
                    }
                    Spacer()
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Self.accessibilityText(track: track, current: current, next: next))
                .accessibilityHint(current == nil ? "" : "Double-tap to correct the chord")
                .accessibilityAddTraits(current == nil ? [] : .isButton)
                .accessibilityAction { edit(current) }
                Button {
                    engine.togglePlayPause()
                } label: {
                    Image(systemName: engine.isPlaying ? "pause.circle.fill" : "play.circle.fill")
                        .font(.system(size: 40))
                }
                .accessibilityLabel(engine.isPlaying ? "Pause" : "Play")
            }

            FifthsWheel(position: key.index, isMinor: key.minor,
                        rotation: -Double(key.index) * 30,
                        current: spot(current), next: spot(next))
                .aspectRatio(1, contentMode: .fit)
                .frame(maxWidth: 380, maxHeight: .infinity)
                .animation(.easeOut(duration: 0.15), value: spot(current))
                .accessibilityHidden(true)

            Text("Key of \(track.keyName) — its chords are tinted")
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .padding(.horizontal, 20)
        .padding(.top, 20)
        .padding(.bottom, 8)
        .presentationDetents([.medium, .large])
        .presentationBackgroundInteraction(.enabled(upThrough: .medium))
        .presentationDragIndicator(.visible)
        .sheet(item: $editing) { target in
            ChordEditSheet(track: track, segment: target.segment,
                           save: { root, minor, everywhere in
                               setChord(target.songID, target.segment, root, minor, everywhere)
                           },
                           reset: { resetChord(target.songID, target.segment) })
        }
    }
}

/// Correcting one chord: root, major/minor or no chord, for this stretch or for
/// every stretch of the song that shows the same chord.
struct ChordEditSheet: View {
    let track: ChordTrack
    let segment: ChordTrack.Segment
    let save: (_ root: Int?, _ minor: Bool, _ everywhere: Bool) -> Void
    let reset: () -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var root: Int?
    @State private var minor: Bool
    @State private var everywhere = false

    init(track: ChordTrack, segment: ChordTrack.Segment,
         save: @escaping (Int?, Bool, Bool) -> Void, reset: @escaping () -> Void) {
        self.track = track
        self.segment = segment
        self.save = save
        self.reset = reset
        _root = State(initialValue: segment.root)
        _minor = State(initialValue: segment.minor)
    }

    /// How many stretches "Change all" would change: this one and every other
    /// *detected* stretch with the same chord (corrected ones stay as set).
    private var sameCount: Int {
        1 + track.chords.filter { $0.sameChord(as: segment) && $0.edited != true && $0.start != segment.start }.count
    }

    private var choice: ChordTrack.Segment {
        .init(start: segment.start, end: segment.end, root: root, minor: minor)
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                Text(track.name(of: choice))
                    .font(.system(size: 44, weight: .bold, design: .rounded))
                    .foregroundStyle(root == nil ? Color.secondary : Color.primary)
                    .contentTransition(.identity)

                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 6), spacing: 8) {
                    ForEach(0..<12, id: \.self) { pc in
                        let on = root == pc
                        Button {
                            root = pc
                        } label: {
                            Text(track.rootName(pc))
                                .font(.headline)
                                .frame(maxWidth: .infinity, minHeight: 40)
                                .background(on ? Color.accentColor : Color.primary.opacity(0.08),
                                            in: RoundedRectangle(cornerRadius: 10))
                                .foregroundStyle(on ? Color.white : Color.primary)
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(on ? .isSelected : [])
                    }
                }

                HStack(spacing: 10) {
                    Picker("Quality", selection: $minor) {
                        Text("Major").tag(false)
                        Text("Minor").tag(true)
                    }
                    .pickerStyle(.segmented)
                    .disabled(root == nil)
                    Button("No chord") { root = nil }
                        .buttonStyle(.bordered)
                        .tint(root == nil ? .accentColor : .secondary)
                }

                if sameCount > 1 {
                    Toggle("Change all \(sameCount) \(track.name(of: segment)) in the song", isOn: $everywhere)
                        .font(.subheadline)
                }

                if segment.edited == true {
                    Button("Back to the detected chord", role: .destructive) {
                        reset()
                        dismiss()
                    }
                    .font(.subheadline)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 20)
            .padding(.top, 8)
            .navigationTitle("Correct chord at \(timeText(segment.start))")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        save(root, minor, everywhere)
                        dismiss()
                    }
                    .disabled(choice.sameChord(as: segment))
                }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private func timeText(_ t: Double) -> String {
        let s = Int(t)
        return String(format: "%d:%02d", s / 60, s % 60)
    }
}
