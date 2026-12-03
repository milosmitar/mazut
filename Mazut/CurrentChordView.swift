//
//  CurrentChordView.swift
//  Mazut
//
//  Under the player timeline: the chord playing now, large, and the next one.
//  The next chord turns red in the last second before the change, so it can be
//  read ahead while playing. Its own view so that only it redraws on every
//  playback-time tick, not the whole player.
//
//  The circle button opens ChordWheelSheet: the circle of fifths from the
//  Learning tab, turned to the song's key, lighting each chord as it comes.
//

import SwiftUI

struct CurrentChordView: View {
    let engine: StemMixerEngine
    let track: ChordTrack

    @State private var showWheel = false

    /// Seconds before a change at which the next chord is highlighted.
    static let warnAhead: TimeInterval = 1

    var body: some View {
        let t = engine.currentTime
        let (current, next) = track.nowAndNext(at: t)
        let soon = next.map { $0.start - t <= Self.warnAhead } ?? false

        HStack(alignment: .firstTextBaseline, spacing: 10) {
            chordText(current: current, next: next, soon: soon)
            Button {
                showWheel = true
            } label: {
                Image(systemName: "circle.circle")
                    .font(.system(size: 20))
            }
            .accessibilityLabel("Circle of fifths")
            .accessibilityHint("Shows the chords as they come on the circle of fifths")
        }
        .sheet(isPresented: $showWheel) {
            ChordWheelSheet(engine: engine, track: track)
        }
    }

    /// Chord now → next, and the key; one accessibility element.
    private func chordText(current: ChordTrack.Segment?, next: ChordTrack.Segment?, soon: Bool) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Text(current.map(track.name(of:)) ?? "N.C.")
                .font(.system(size: 30, weight: .bold, design: .rounded))
                .foregroundStyle(current?.root == nil ? Color.secondary : Color.primary)
                .frame(minWidth: 64, alignment: .leading)
            if let next {
                Image(systemName: "arrow.right")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                Text(track.name(of: next))
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(soon ? Color.accentColor : Color.secondary)
            }
            Spacer()
            Text(track.keyName)
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Self.accessibilityText(track: track, current: current, next: next))
    }

    static func accessibilityText(track: ChordTrack, current: ChordTrack.Segment?,
                                  next: ChordTrack.Segment?) -> String {
        var text = "Chord " + (current.map(track.name(of:)) ?? "none")
        if let next { text += ", next " + track.name(of: next) }
        return text + ", key " + track.keyName
    }
}

/// Half-height sheet over the player: the circle of fifths turned to the song's
/// key (its six chords tinted), the chord playing now filled, the next one
/// outlined. The player stays usable underneath at the medium detent.
struct ChordWheelSheet: View {
    let engine: StemMixerEngine
    let track: ChordTrack

    private var keySpot: WheelSpot {
        WheelSpot(pitchClass: track.key % 12, minor: track.key >= 12)
    }

    private func spot(_ segment: ChordTrack.Segment?) -> WheelSpot? {
        guard let segment, let root = segment.root else { return nil }
        return WheelSpot(pitchClass: root, minor: segment.minor)
    }

    var body: some View {
        let t = engine.currentTime
        let (current, next) = track.nowAndNext(at: t)
        let soon = next.map { $0.start - t <= CurrentChordView.warnAhead } ?? false
        let key = keySpot

        VStack(spacing: 12) {
            HStack(alignment: .firstTextBaseline, spacing: 12) {
                HStack(alignment: .firstTextBaseline, spacing: 12) {
                    Text(current.map(track.name(of:)) ?? "N.C.")
                        .font(.system(size: 40, weight: .bold, design: .rounded))
                        .foregroundStyle(current?.root == nil ? Color.secondary : Color.primary)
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
                .accessibilityLabel(CurrentChordView.accessibilityText(track: track, current: current, next: next))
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
    }
}
