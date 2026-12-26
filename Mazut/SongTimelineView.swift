//
//  SongTimelineView.swift
//  Mazut
//
//  Player timeline: time ruler with the A–B loop region on top, the song's
//  chords (ChordDetector) under it, the waveform below, and the playhead.
//  Red accent + grays (app palette).
//
//  Gestures
//  - The loop shows only as a tint + edge lines over the waveform (no bar in
//    the ruler). After "Set A" and before "Set B" the tint grows from A to the
//    playhead.
//  - Ruler (still the handle for the loop, at the red edge lines): drag on
//    empty space → new loop region (applied, and switched on, on release);
//    drag near an edge → move A / B; drag inside → move the whole loop; tap
//    inside → loop on/off. While dragging, the view draws a local draft and
//    commits once on release (one transport restart).
//  - Waveform: tap → seek. Drag → scrub at 1× (whole song visible); when
//    zoomed, drag pans, and grabbing the playhead itself scrubs.
//  - Chord lane: tap a chord → seek to where it starts; long-press → correct it
//    (ChordEditSheet). Drags scrub at 1× and pan when zoomed (the playhead isn't
//    grabbed here, so a long-press on the playing chord works); a chord's name is
//    shown only where its box is wide enough. Corrected chords are underlined.
//  - Note lane (only when the song has notes, SongNote): tap a note → loop its
//    part and open it; elsewhere it behaves like the waveform.
//  - Circle button (bottom right, once there are chords) → ChordWheelSheet.
//  - Pinch anywhere → zoom (anchored under the fingers), from the whole song
//    down to `minSpan` seconds. When zoomed, the view scrolls under a playhead
//    held at a third of the width, so the coming chords are always in sight —
//    unless the user panned or pinched (follow resumes once the playhead reaches
//    that mark again, or after a tap-seek).
//  - Drawing runs per display frame (TimelineView) from `engine.displayTime()`,
//    which advances smoothly; `currentTime` moves in render-buffer steps that
//    made the zoomed, scrolling view judder. While following, the view's start is
//    derived from that time, not stored; a gesture first freezes it into
//    `visibleStart` (`freezeView`), so gestures map points with the stored start.
//  - Default zoom: once a song's chords are known the view zooms so a typical
//    chord box is wide enough for its name (`chordLabelWidth`). Until the user
//    pinches or taps "whole song" for that song; a new song starts over.
//

import SwiftUI

struct SongTimelineView: View {
    let engine: StemMixerEngine
    /// Loudness levels from `Waveform` (nil while being built → flat line).
    let levels: [UInt8]?
    /// Chords of the song (nil while being analysed → empty lane).
    let chords: ChordTrack?
    /// The song these chords belong to; an edit carries it, so a correction can't
    /// land in the next song if the player moves on while the editor is open.
    let songID: String?
    /// Correct `segment` of song `songID` to root/minor (root nil = no chord);
    /// `everywhere` = every detected stretch showing the same chord.
    let setChord: (_ songID: String, _ segment: ChordTrack.Segment, _ root: Int?, _ minor: Bool,
                   _ everywhere: Bool) -> Void
    /// Back to the detected chord in `segment`'s time range.
    let resetChord: (_ songID: String, _ segment: ChordTrack.Segment) -> Void
    /// The user's notes that have a place in the song (empty → no lane).
    let notes: [SongNote]
    let openNote: (SongNote) -> Void
    /// The circle of fifths. The player's state, not this view's: it and the notes
    /// both leave the player usable behind them, and only one sheet can be up.
    @Binding var showWheel: Bool
    /// Runs the action that opens a sheet, once any other sheet is out of the way.
    let presentSheet: (_ open: @escaping () -> Void) -> Void
    let sheetDismissed: () -> Void

    private let rulerHeight: CGFloat = 24
    private let chordHeight: CGFloat = 22
    private let waveHeight: CGFloat = 72
    private var noteHeight: CGFloat { notes.isEmpty ? 0 : 20 }
    /// Width of a note tied to a point, not a stretch (also the least a tap needs).
    private let noteMinWidth: CGFloat = 28
    /// Shortest visible span at maximum zoom (seconds).
    private let minSpan: TimeInterval = 4
    /// Touch slop for grabbing a region edge or the playhead (points).
    private let grabRadius: CGFloat = 16
    /// Width a chord box needs for its name to show (caption2 "C#m" + padding).
    private let chordLabelWidth: CGFloat = 36

    // Viewport: [visibleStart, visibleStart + span]; span == nil → whole song.
    @State private var visibleStart: TimeInterval = 0
    @State private var span: TimeInterval?
    @State private var follow = true
    /// The user picked a zoom for this song (pinch / "whole song"): the
    /// automatic default zoom leaves it alone.
    @State private var userZoomed = false

    @State private var pinchStart: (span: TimeInterval, start: TimeInterval)?
    @State private var waveDrag: WaveDrag?
    @State private var rulerDrag: RulerDrag?
    /// Start points of the drags in progress, and of the ones a pinch swallowed:
    /// a finger left down after a pinch must not turn into a scrub / seek / loop
    /// edit. Matched by start location (a new touch never starts at the exact
    /// same point), which also survives drags SwiftUI cancels without onEnded.
    @State private var waveDragStart: CGPoint?
    @State private var rulerDragStart: CGPoint?
    @State private var swallowedWaveStart: CGPoint?
    @State private var swallowedRulerStart: CGPoint?
    /// Region drawn while a ruler drag is in progress.
    @State private var draft: (start: TimeInterval, end: TimeInterval)?
    /// Fires the long-press on the chord lane unless the finger moves or lifts.
    @State private var holdTask: Task<Void, Never>?

    @State private var editing: EditTarget?

    struct EditTarget: Identifiable {
        let songID: String
        let segment: ChordTrack.Segment
        var id: Double { segment.start }
    }

    private enum WaveDrag { case pending, scrub, pan(startVisible: TimeInterval) }
    private enum RulerDrag {
        case pendingCreate, create
        case pendingMove(a: TimeInterval, b: TimeInterval), move(a: TimeInterval, b: TimeInterval)
        case resizeStart(b: TimeInterval), resizeEnd(a: TimeInterval)
    }

    private var duration: TimeInterval { max(engine.duration, 0.01) }
    private var visibleSpan: TimeInterval { min(span ?? duration, duration) }
    private var isZoomed: Bool { visibleSpan < duration - 0.01 }
    private var hasChords: Bool { chords?.chords.contains { $0.root != nil } ?? false }

    var body: some View {
        GeometryReader { geo in
            let width = geo.size.width
            // Per display frame only when zoomed (the view scrolls); at whole-song
            // zoom only the playhead moves, ~30 fps is plenty.
            TimelineView(.animation(minimumInterval: isZoomed ? nil : 1.0 / 30,
                                    paused: !engine.isPlaying)) { _ in
                let now = engine.displayTime()
                let start = viewStart(now)
                VStack(spacing: 0) {
                    ruler(width: width, start: start)
                        .frame(height: rulerHeight)
                        .contentShape(Rectangle())
                        .gesture(rulerGesture(width: width))
                    chordLane(width: width, now: now, start: start)
                        .frame(height: chordHeight)
                        .contentShape(Rectangle())
                        .gesture(waveGesture(width: width, grabsPlayhead: false,
                                             onTap: { x in seekToChord(at: x, width: width) },
                                             onHold: { x in editChord(at: x, width: width) }))
                        .modifier(ChordLaneAccessibility(track: chords, now: now,
                                                         edit: { editChord(at: now) },
                                                         showWheel: openWheel))
                    if !notes.isEmpty {
                        noteLane(width: width, start: start)
                            .frame(height: noteHeight)
                            .contentShape(Rectangle())
                            .gesture(waveGesture(width: width, grabsPlayhead: false,
                                                 onTap: { x in tapNoteLane(at: x, width: width) }))
                            // The Notes button lists the same notes.
                            .accessibilityHidden(true)
                    }
                    waveform(width: width, now: now, start: start)
                        .frame(height: waveHeight)
                        .contentShape(Rectangle())
                        .gesture(waveGesture(width: width))
                        .accessibilityElement()
                        .accessibilityLabel("Song position")
                        .accessibilityValue(timeText(now))
                        .accessibilityAdjustableAction { dir in
                            let step: TimeInterval = dir == .increment ? 5 : -5
                            engine.seek(to: engine.currentTime + step)
                        }
                }
                // Following was paused by a pan or pinch: pick up again when the
                // playhead *crosses* its mark left to right — there the view
                // doesn't have to jump. Not while a gesture moves the view (that
                // moves the mark too), and not when it merely sits right of it.
                .onChange(of: !follow && isZoomed && now < visibleStart + visibleSpan * playheadFraction) { wasLeft, isLeft in
                    if wasLeft, !isLeft, !follow, waveDrag == nil, rulerDrag == nil, pinchStart == nil {
                        follow = true
                    }
                }
            }
            .overlay(alignment: .topLeading) { zoomResetButton }
            .overlay(alignment: .bottomTrailing) { wheelButton }
            .simultaneousGesture(pinchGesture(width: width))
            // A new song starts over (ContentView also sets chords to nil first).
            .onChange(of: songID) { _, _ in resetZoom(width: width) }
            .onChange(of: engine.duration) { _, _ in resetZoom(width: width) }
            // Chords arrived: default zoom, unless the user already zoomed this
            // song. Edits to the chords (old and new both set) leave the view alone.
            .onChange(of: chords) { old, new in
                if new == nil { resetZoom(width: width) }
                else if old == nil { applyDefaultZoom(width: width) }
            }
            .onChange(of: width) { _, w in applyDefaultZoom(width: w) }
            .onAppear { applyDefaultZoom(width: width) }
        }
        .frame(height: rulerHeight + chordHeight + noteHeight + waveHeight)
        .clipped()
        .sheet(isPresented: $showWheel, onDismiss: sheetDismissed) {
            if let chords {
                ChordWheelSheet(engine: engine, track: chords, songID: songID,
                                setChord: setChord, resetChord: resetChord)
            }
        }
        .sheet(item: $editing) { target in
            if let chords {
                ChordEditSheet(track: chords, segment: target.segment,
                               save: { root, minor, everywhere in
                                   setChord(target.songID, target.segment, root, minor, everywhere)
                               },
                               reset: { resetChord(target.songID, target.segment) })
            }
        }
    }

    // MARK: - Coordinates

    /// Gestures map with the stored `visibleStart` (frozen by `freezeView` first);
    /// drawing passes the start of the frame being drawn.
    private func x(for t: TimeInterval, width: CGFloat, from start: TimeInterval? = nil) -> CGFloat {
        CGFloat((t - (start ?? visibleStart)) / visibleSpan) * width
    }

    private func time(at x: CGFloat, width: CGFloat, from start: TimeInterval? = nil) -> TimeInterval {
        let t = (start ?? visibleStart) + TimeInterval(x / max(width, 1)) * visibleSpan
        return min(max(0, t), engine.duration)
    }

    /// Playhead's place in a zoomed view, as a fraction of the width: the rest is
    /// what's coming.
    private let playheadFraction: TimeInterval = 1.0 / 3

    /// Where the view starts when the playhead is at `now`: following, it is
    /// derived from the playhead (smooth at display rate); otherwise — panned
    /// away, or a gesture in progress — it's the stored `visibleStart`.
    private func viewStart(_ now: TimeInterval) -> TimeInterval {
        guard follow, isZoomed, waveDrag == nil, rulerDrag == nil, pinchStart == nil else {
            return visibleStart
        }
        return clampStart(now - visibleSpan * playheadFraction)
    }

    /// Store the view's current start before a gesture reads or changes it.
    private func freezeView() {
        visibleStart = viewStart(engine.displayTime())
    }

    private func clampStart(_ s: TimeInterval) -> TimeInterval {
        min(max(0, s), max(0, duration - visibleSpan))
    }

    /// The loop region to draw: the draft while dragging, the engine's loop, or —
    /// after "Set A" and before "Set B" — a pending region growing from A to the
    /// playhead (shown once the playhead is past A).
    private func region(now: TimeInterval) -> (start: TimeInterval, end: TimeInterval)? {
        if let draft { return draft }
        guard let a = engine.loopStart else { return nil }
        if let b = engine.loopEnd { return (a, b) }
        return now > a ? (a, now) : (a, a)
    }

    /// A is set, B not yet: the region follows the playhead.
    private var regionPending: Bool { draft == nil && engine.loopStart != nil && engine.loopEnd == nil }

    /// Region looks "on" (red): a running loop, a draft (releasing enables it),
    /// or a pending A→playhead region.
    private var regionActive: Bool { draft != nil || engine.isLoopEnabled || regionPending }

    // MARK: - Drawing

    private func ruler(width: CGFloat, start: TimeInterval) -> some View {
        Canvas { ctx, size in
            // Ticks + time labels, spaced ≥ 56 pt apart.
            let pxPerSec = width / CGFloat(visibleSpan)
            let steps: [TimeInterval] = [1, 2, 5, 10, 15, 30, 60, 120, 300]
            let step = steps.first { CGFloat($0) * pxPerSec >= 56 } ?? 600
            var t = (start / step).rounded(.down) * step
            while t <= start + visibleSpan {
                let px = x(for: t, width: width, from: start)
                var tick = Path()
                tick.move(to: CGPoint(x: px, y: size.height - 7))
                tick.addLine(to: CGPoint(x: px, y: size.height))
                ctx.stroke(tick, with: .color(.secondary.opacity(0.6)), lineWidth: 1)
                ctx.draw(Text(timeText(t)).font(.caption2.monospacedDigit()).foregroundStyle(.secondary),
                         at: CGPoint(x: px + 3, y: size.height - 2), anchor: .bottomLeading)
                t += step
            }
            var base = Path()
            base.move(to: CGPoint(x: 0, y: size.height - 0.5))
            base.addLine(to: CGPoint(x: size.width, y: size.height - 0.5))
            ctx.stroke(base, with: .color(.secondary.opacity(0.35)), lineWidth: 1)
        }
    }

    private func waveform(width: CGFloat, now: TimeInterval, start: TimeInterval) -> some View {
        Canvas { ctx, size in
            let mid = size.height / 2
            let r = region(now: now)
            let active = regionActive

            // Background + loop tint.
            ctx.fill(Path(CGRect(origin: .zero, size: size)), with: .color(Color.gray.opacity(0.08)))
            if let r {
                let x0 = x(for: r.start, width: width, from: start), x1 = x(for: r.end, width: width, from: start)
                let tint: Color = active ? Color.accentColor.opacity(0.22) : Color.gray.opacity(0.14)
                ctx.fill(Path(CGRect(x: x0, y: 0, width: x1 - x0, height: size.height)), with: .color(tint))
                for bx in [x0, x1] {
                    var line = Path()
                    line.move(to: CGPoint(x: bx, y: 0))
                    line.addLine(to: CGPoint(x: bx, y: size.height))
                    ctx.stroke(line, with: .color(active ? .accentColor : .gray), lineWidth: 1)
                }
            }

            // Bars, one per 2 pt column: loudest bucket in the column.
            if let levels, !levels.isEmpty {
                let count = levels.count
                let colW: CGFloat = 2
                var col: CGFloat = 0
                while col < size.width {
                    let t0 = time(at: col, width: width, from: start)
                    let t1 = time(at: col + colW, width: width, from: start)
                    let i0 = min(count - 1, Int(t0 / duration * Double(count)))
                    let i1 = min(count, max(i0 + 1, Int(t1 / duration * Double(count))))
                    var v: UInt8 = 0
                    for i in i0..<i1 where levels[i] > v { v = levels[i] }
                    let h = max(1, CGFloat(v) / 255 * (size.height - 6))
                    let inLoop = r.map { t0 >= $0.start && t0 < $0.end } ?? false
                    let played = t0 < now
                    let color: Color
                    if inLoop && active {
                        color = played ? Color(red: 0.95, green: 0.35, blue: 0.3) : Color.accentColor
                    } else if r != nil && active {
                        color = Color.gray.opacity(played ? 0.45 : 0.28)   // outside a running loop: dimmed
                    } else {
                        color = played ? Color.primary.opacity(0.75) : Color.gray.opacity(0.5)
                    }
                    ctx.fill(Path(CGRect(x: col, y: mid - h / 2, width: colW - 0.6, height: h)),
                             with: .color(color))
                    col += colW
                }
            } else {
                var line = Path()
                line.move(to: CGPoint(x: 0, y: mid))
                line.addLine(to: CGPoint(x: size.width, y: mid))
                ctx.stroke(line, with: .color(.gray.opacity(0.5)), lineWidth: 1)
            }

            // Playhead with a grab knob on top.
            let px = x(for: now, width: width, from: start)
            var head = Path()
            head.move(to: CGPoint(x: px, y: 0))
            head.addLine(to: CGPoint(x: px, y: size.height))
            ctx.stroke(head, with: .color(.primary), lineWidth: 1.5)
            ctx.fill(Path(ellipseIn: CGRect(x: px - 5, y: -1, width: 10, height: 10)),
                     with: .color(.accentColor))
        }
    }

    /// One rounded box per chord; the one playing now is filled red. Names that
    /// don't fit are left out (zoom in to read them).
    private func chordLane(width: CGFloat, now: TimeInterval, start: TimeInterval) -> some View {
        Canvas { ctx, size in
            guard let chords else { return }
            let current = chords.index(at: now)
            let viewEnd = start + visibleSpan
            // Detected "no chord" stays empty; one the user set is drawn (dashed), so
            // the correction can be seen and found again.
            for (i, seg) in chords.chords.enumerated()
            where (seg.root != nil || seg.edited == true) && seg.end > start && seg.start < viewEnd {
                let x0 = max(0, x(for: seg.start, width: width, from: start))
                let x1 = min(size.width, x(for: seg.end, width: width, from: start))
                let rect = CGRect(x: x0 + 0.5, y: 2, width: max(0, x1 - x0 - 1), height: size.height - 4)
                let isNow = i == current
                if seg.root == nil {
                    ctx.stroke(Path(roundedRect: rect, cornerRadius: 3),
                               with: .color(isNow ? Color.accentColor : Color.gray.opacity(0.6)),
                               style: StrokeStyle(lineWidth: 1, dash: [3, 2]))
                } else {
                    ctx.fill(Path(roundedRect: rect, cornerRadius: 3),
                             with: .color(isNow ? Color.accentColor : Color.gray.opacity(0.2)))
                }
                if seg.edited == true && (!isNow || seg.root == nil) {
                    // Set by the user: a red line under the box.
                    ctx.fill(Path(CGRect(x: rect.minX, y: rect.maxY - 2, width: rect.width, height: 2)),
                             with: .color(Color.accentColor))
                }
                let label = ctx.resolve(Text(chords.name(of: seg))
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(seg.root == nil ? Color.secondary : isNow ? Color.white : Color.primary))
                let textWidth = label.measure(in: CGSize(width: CGFloat.infinity, height: size.height)).width
                if textWidth + 6 <= rect.width {
                    ctx.draw(label, at: CGPoint(x: rect.minX + 3, y: rect.midY), anchor: .leading)
                }
            }
        }
    }

    /// A note's box in the lane; a point or a very short stretch gets `noteMinWidth`.
    private func noteSpan(_ note: SongNote, width: CGFloat, start: TimeInterval) -> ClosedRange<CGFloat> {
        let noteStart = note.start ?? 0
        let x0 = x(for: noteStart, width: width, from: start)
        let x1 = x(for: note.end ?? noteStart, width: width, from: start)
        return x0...max(x1, x0 + noteMinWidth)
    }

    private func noteLane(width: CGFloat, start: TimeInterval) -> some View {
        Canvas { ctx, size in
            for note in notes {
                let span = noteSpan(note, width: width, start: start)
                guard span.upperBound > 0, span.lowerBound < size.width else { continue }
                let x0 = max(0, span.lowerBound), x1 = min(size.width, span.upperBound)
                let rect = CGRect(x: x0 + 0.5, y: 1, width: max(0, x1 - x0 - 1), height: size.height - 4)
                let box = Path(roundedRect: rect, cornerRadius: 3)
                ctx.fill(box, with: .color(Color.yellow.opacity(0.18)))
                ctx.stroke(box, with: .color(Color.yellow.opacity(0.55)), lineWidth: 1)
                var clipped = ctx
                clipped.clip(to: box)
                clipped.draw(Text("\(Image(systemName: "pencil")) \(note.title)")
                                .font(.caption2.weight(.semibold)).foregroundStyle(.yellow),
                             at: CGPoint(x: rect.minX + 4, y: rect.midY), anchor: .leading)
            }
        }
    }

    /// Notes may overlap: the narrowest one under the finger wins, so a short note
    /// inside a long one can be reached.
    private func tapNoteLane(at px: CGFloat, width: CGFloat) {
        let hit = notes.map { ($0, noteSpan($0, width: width, start: visibleStart)) }
            .filter { $0.1.contains(px) }
            .min { $0.1.upperBound - $0.1.lowerBound < $1.1.upperBound - $1.1.lowerBound }
        if let hit { openNote(hit.0) } else { engine.seek(to: time(at: px, width: width)) }
    }

    private func seekToChord(at x: CGFloat, width: CGFloat) {
        guard let chords, let i = chords.index(at: time(at: x, width: width)),
              chords.chords[i].root != nil || chords.chords[i].edited == true else { return }
        engine.seek(to: chords.chords[i].start)
        follow = true
    }

    private func editChord(at x: CGFloat, width: CGFloat) {
        editChord(at: time(at: x, width: width))
    }

    /// Open the editor for the chord at `t` — a detected "no chord" stretch too,
    /// so a chord the detector missed can be set.
    private func editChord(at t: TimeInterval) {
        guard let chords, let songID, let i = chords.index(at: t) else { return }
        let target = EditTarget(songID: songID, segment: chords.chords[i])
        presentSheet { editing = target }
    }

    private func openWheel() {
        presentSheet { showWheel = true }
    }

    @ViewBuilder private var wheelButton: some View {
        if hasChords {
            Button {
                openWheel()
            } label: {
                Image(systemName: "circle.circle")
                    .font(.system(size: 17, weight: .semibold))
                    .padding(5)
                    .background(Circle().fill(Color.black.opacity(0.55)))
                    .foregroundStyle(Color.accentColor)
            }
            .buttonStyle(.plain)
            .padding(4)
            .accessibilityLabel("Circle of fifths")
            .accessibilityHint("Shows the chords as they come on the circle of fifths")
        }
    }

    @ViewBuilder private var zoomResetButton: some View {
        if isZoomed {
            Button {
                withAnimation(.easeOut(duration: 0.2)) { span = nil; visibleStart = 0 }
                follow = true
                userZoomed = true
            } label: {
                Image(systemName: "arrow.down.left.and.arrow.up.right")
                    .font(.caption2.weight(.bold))
                    .padding(5)
                    .background(Circle().fill(Color.black.opacity(0.55)))
                    .foregroundStyle(.white)
            }
            .buttonStyle(.plain)
            .padding(.top, rulerHeight + chordHeight + noteHeight + 4)
            .padding(.leading, 4)
            .accessibilityLabel("Show whole song")
        }
    }

    // MARK: - Gestures

    /// `onTap`: what a tap at x does (default: seek there; the chord lane seeks to
    /// the start of the chord under the finger instead). `onHold`: a long-press
    /// (0.5 s without moving) at x. `grabsPlayhead`: a drag starting on the
    /// playhead scrubs even when zoomed.
    private func waveGesture(width: CGFloat, grabsPlayhead: Bool = true,
                             onTap: ((CGFloat) -> Void)? = nil,
                             onHold: ((CGFloat) -> Void)? = nil) -> some Gesture {
        DragGesture(minimumDistance: 0)
            .onChanged { v in
                waveDragStart = v.startLocation
                guard pinchStart == nil, v.startLocation != swallowedWaveStart else { return }
                if waveDrag == nil {
                    freezeView()
                    let onPlayhead = grabsPlayhead
                        && abs(v.startLocation.x - x(for: engine.displayTime(), width: width)) < grabRadius
                    waveDrag = onPlayhead ? .scrub : .pending
                    if !onPlayhead, let onHold {
                        let start = v.startLocation
                        holdTask?.cancel()
                        holdTask = Task { @MainActor in
                            try? await Task.sleep(for: .milliseconds(500))
                            guard !Task.isCancelled, case .pending = waveDrag, waveDragStart == start else { return }
                            // Done with this touch now, not on release: the sheet
                            // the hold opens usually cancels the touch, and a
                            // cancelled DragGesture never calls onEnded — a drag
                            // state left set would keep the view from following.
                            // Swallowed, so if the touch does go on it does nothing.
                            swallowedWaveStart = start
                            waveDrag = nil
                            onHold(start.x)
                        }
                    }
                }
                if case .pending = waveDrag, abs(v.translation.width) > 4 {
                    holdTask?.cancel()
                    waveDrag = isZoomed ? .pan(startVisible: visibleStart) : .scrub
                }
                switch waveDrag {
                case .scrub:
                    engine.seek(to: time(at: v.location.x, width: width), exitsLoop: false)
                case .pan(let startVisible):
                    follow = false
                    visibleStart = clampStart(startVisible - TimeInterval(v.translation.width / width) * visibleSpan)
                default: break
                }
            }
            .onEnded { v in
                holdTask?.cancel()
                defer { waveDrag = nil; waveDragStart = nil }
                if v.startLocation == swallowedWaveStart { swallowedWaveStart = nil; return }
                guard pinchStart == nil else { return }
                switch waveDrag {
                case .pending:   // tap
                    if let onTap { onTap(v.location.x) } else {
                        engine.seek(to: time(at: v.location.x, width: width))
                    }
                    follow = true
                case .scrub:
                    engine.endScrub(at: time(at: v.location.x, width: width))
                    follow = true
                default: break
                }
            }
    }

    private func rulerGesture(width: CGFloat) -> some Gesture {
        DragGesture(minimumDistance: 0)
            .onChanged { v in
                rulerDragStart = v.startLocation
                guard pinchStart == nil, v.startLocation != swallowedRulerStart else { return }
                if rulerDrag == nil {
                    freezeView()
                    rulerDrag = beginRulerDrag(at: v.startLocation.x, width: width)
                }
                let t = time(at: v.location.x, width: width)
                let moved = abs(v.translation.width) > 4
                let minLen = StemMixerEngine.minLoopLength

                switch rulerDrag {
                case .pendingCreate where moved:
                    rulerDrag = .create
                    fallthrough
                case .create:
                    let anchor = time(at: v.startLocation.x, width: width)
                    draft = (min(anchor, t), max(anchor, t))
                case .pendingMove(let a, let b) where moved:
                    rulerDrag = .move(a: a, b: b)
                    fallthrough
                case .move:
                    guard case .move(let a, let b) = rulerDrag else { break }
                    let dt = TimeInterval(v.translation.width / width) * visibleSpan
                    let shift = min(max(dt, -a), engine.duration - b)
                    draft = (a + shift, b + shift)
                case .resizeStart(let b):
                    draft = (max(0, min(t, b - minLen)), b)
                case .resizeEnd(let a):
                    draft = (a, min(engine.duration, max(t, a + minLen)))
                default: break
                }
            }
            .onEnded { v in
                defer { rulerDrag = nil; draft = nil; rulerDragStart = nil }
                if v.startLocation == swallowedRulerStart { swallowedRulerStart = nil; return }
                guard pinchStart == nil else { return }
                switch rulerDrag {
                case .pendingMove:
                    engine.setLoopEnabled(!engine.isLoopEnabled)     // tap on region
                case .create:
                    if let d = draft { engine.setLoopRegion(start: d.start, end: d.end, enabled: true) }
                case .move, .resizeStart, .resizeEnd:
                    if let d = draft {
                        engine.setLoopRegion(start: d.start, end: d.end, enabled: engine.isLoopEnabled)
                    }
                default: break   // tap on empty ruler: nothing
                }
            }
    }

    /// What a ruler drag starting at `x` does: grab an edge, the middle, or create.
    private func beginRulerDrag(at x0: CGFloat, width: CGFloat) -> RulerDrag {
        guard let a = engine.loopStart, let b = engine.loopEnd else { return .pendingCreate }
        let xa = x(for: a, width: width), xb = x(for: b, width: width)
        let da = abs(x0 - xa), db = abs(x0 - xb)
        // Narrow region: the nearer edge wins; wide: middle grabs the whole loop.
        if min(da, db) < grabRadius && (xb - xa < grabRadius * 3 || x0 < xa + grabRadius || x0 > xb - grabRadius) {
            return da <= db ? .resizeStart(b: b) : .resizeEnd(a: a)
        }
        if x0 > xa && x0 < xb { return .pendingMove(a: a, b: b) }
        return .pendingCreate
    }

    private func pinchGesture(width: CGFloat) -> some Gesture {
        MagnifyGesture()
            .onChanged { v in
                if pinchStart == nil {
                    freezeView()
                    pinchStart = (visibleSpan, visibleStart)
                    userZoomed = true
                    follow = false   // resumes when the playhead reaches its mark
                    holdTask?.cancel()
                    waveDrag = nil
                    rulerDrag = nil
                    // Fingers already down belong to the pinch from now on.
                    swallowedWaveStart = waveDragStart
                    swallowedRulerStart = rulerDragStart
                    draft = nil
                }
                guard let s = pinchStart else { return }
                let anchorFrac = TimeInterval(min(max(v.startLocation.x / max(width, 1), 0), 1))
                let anchorTime = s.start + anchorFrac * s.span
                let newSpan = min(max(s.span / TimeInterval(v.magnification), min(minSpan, duration)), duration)
                span = newSpan >= duration - 0.01 ? nil : newSpan
                visibleStart = clampStart(anchorTime - anchorFrac * newSpan)
            }
            .onEnded { _ in pinchStart = nil }
    }

    /// New song (or its chords not known yet): whole song, automatic zoom again.
    private func resetZoom(width: CGFloat) {
        span = nil
        visibleStart = 0
        follow = true
        userZoomed = false
        applyDefaultZoom(width: width)
    }

    /// Zoom so the median chord box is `chordLabelWidth` wide — slow songs get a
    /// wider view, fast ones a narrower one. No chords (yet) → whole song.
    private func applyDefaultZoom(width: CGFloat) {
        guard !userZoomed, width > 0, engine.duration > 0, let chords else { return }
        let lengths = chords.chords.filter { $0.root != nil }.map { $0.end - $0.start }.sorted()
        guard !lengths.isEmpty else { return }
        let median = lengths[lengths.count / 2]
        let s = max(min(minSpan, duration), TimeInterval(width / chordLabelWidth) * median)
        span = s >= duration - 0.01 ? nil : s
        follow = true
        visibleStart = clampStart(engine.currentTime - visibleSpan * playheadFraction)
    }

    private func timeText(_ t: TimeInterval) -> String {
        guard t.isFinite else { return "0:00" }
        let s = Int(t)
        return String(format: "%d:%02d", s / 60, s % 60)
    }
}

/// The chord lane as one accessibility element: the chord now and next, the key,
/// with actions to correct the chord and open the circle of fifths.
private struct ChordLaneAccessibility: ViewModifier {
    let track: ChordTrack?
    let now: TimeInterval
    let edit: () -> Void
    let showWheel: () -> Void

    func body(content: Content) -> some View {
        if let track, track.chords.contains(where: { $0.root != nil }) {
            let (current, next) = track.nowAndNext(at: now)
            content
                .accessibilityElement()
                .accessibilityLabel(ChordWheelSheet.accessibilityText(track: track, current: current, next: next))
                .accessibilityAction(named: "Correct the chord") { edit() }
                .accessibilityAction(named: "Circle of fifths") { showWheel() }
        } else {
            content.accessibilityHidden(true)
        }
    }
}
