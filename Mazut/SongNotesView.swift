//
//  SongNotesView.swift
//  Mazut
//
//  The user's notes for the song in the player (SongNote): the sheet with the
//  list, and the editor — tap frets on a neck, they land in the tab in order.
//  The sheet leaves the player usable behind it at half height.
//  Every change is saved right away: closing the sheet by a swipe, or the player
//  moving on to another song, loses nothing.
//

import SwiftUI
import Observation

/// Notes of the song in the player, and whether their sheet is up.
@Observable
final class SongNotebook {
    private(set) var songID: String?
    /// Sorted by place in the song.
    private(set) var notes: [SongNote] = []
    private(set) var saveFailed = false
    /// Some of the song's notes couldn't be read (see SongNoteStore.load).
    private(set) var lostSome = false
    @ObservationIgnored private var writable = true

    var isPresented = false
    /// The sheet's navigation: empty = the list, one element = that note's editor.
    var path: [SongNote] = []

    /// Song changed (nil = player closed). The sheet belongs to the old song.
    func open(songID: String?) {
        self.songID = songID
        let loaded = songID.map(SongNoteStore.load) ?? .init()
        notes = loaded.notes
        lostSome = loaded.lostSome
        writable = loaded.writable
        saveFailed = false
        isPresented = false
        path = []
    }

    func showList() {
        path = []
        isPresented = true
    }

    func show(_ note: SongNote) {
        path = [note]
        isPresented = true
    }

    /// Add or replace `note`; an empty one is dropped. Ignored if the player moved
    /// on to another song (the editor saves as it goes, so nothing is pending).
    func save(_ note: SongNote, songID: String) {
        guard songID == self.songID else { return }
        var new = notes.filter { $0.id != note.id }
        if !note.isEmpty { new.append(note) }
        // Notes for the whole song first, then by place.
        new.sort { ($0.start ?? -1, $0.end ?? 0) < ($1.start ?? -1, $1.end ?? 0) }
        guard new != notes else { return }
        notes = new
        saveFailed = !(writable && SongNoteStore.save(new, songID: songID))
    }

    /// The user has read the warning about unreadable notes.
    func acknowledgeLost() {
        lostSome = false
        if let songID { SongNoteStore.acknowledgeLost(songID: songID) }
    }

    func delete(_ note: SongNote) {
        guard let songID else { return }
        notes.removeAll { $0.id == note.id }
        saveFailed = !(writable && SongNoteStore.save(notes, songID: songID))
    }
}

extension SongNote {
    /// "0:32.0 – 0:41.5", just the time for a point, or "Whole song".
    var placeText: String {
        func text(_ t: Double) -> String {
            let tenths = Int((t * 10).rounded())
            return String(format: "%d:%02d.%d", tenths / 600, (tenths / 10) % 60, tenths % 10)
        }
        guard let start else { return "Whole song" }
        return end.map { "\(text(start)) – \(text($0))" } ?? text(start)
    }

    /// Take the player to the note: its stretch becomes the running loop. A note
    /// for the whole song leaves the playback and the loop alone.
    func goTo(in engine: StemMixerEngine) {
        guard let start else { return }
        // Set switched off, then jumpToLoopStart switches it on: one restart, not two.
        if let end, engine.setLoopRegion(start: start, end: end, enabled: false) {
            engine.jumpToLoopStart()
        } else {
            engine.seek(to: start)
        }
    }
}

// MARK: - Sheet with the list

struct SongNotesSheet: View {
    let engine: StemMixerEngine
    @Bindable var notebook: SongNotebook

    @AppStorage("noteInstrument") private var lastInstrument = TabInstrument.guitar
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack(path: $notebook.path) {
            List {
                Section {
                    newNoteButton("New note for the whole song", systemImage: "music.note") {
                        SongNote(instrument: lastInstrument)
                    }
                    newNoteButton("New note at \(noteHere().placeText)", systemImage: "plus") { noteHere() }
                } footer: {
                    Text(engine.hasLoopRegion
                         ? "The second one is tied to the A–B loop."
                         : "Set an A–B loop to tie a note to a whole part.")
                }
                if notebook.lostSome {
                    Label("Some notes for this song couldn't be read. Their file is kept, but they aren't shown here.",
                          systemImage: "exclamationmark.triangle")
                        .font(.footnote)
                        .foregroundStyle(.orange)
                    Button("OK, don't show this again") { notebook.acknowledgeLost() }
                        .font(.footnote)
                }
                if !notebook.notes.isEmpty {
                    Section {
                        ForEach(notebook.notes) { note in
                            Button {
                                note.goTo(in: engine)
                                notebook.path = [note]
                            } label: {
                                row(note)
                            }
                            .buttonStyle(.plain)
                            .accessibilityHint(note.end == nil ? "Opens the note"
                                                               : "Loops this part and opens the note")
                        }
                        .onDelete { offsets in
                            for note in offsets.map({ notebook.notes[$0] }) { notebook.delete(note) }
                        }
                    }
                }
                if notebook.saveFailed { SaveFailedLabel() }
            }
            .navigationTitle("Notes")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
            .navigationDestination(for: SongNote.self) { note in
                if let songID = notebook.songID {
                    SongNoteEditor(engine: engine, notebook: notebook, songID: songID, note: note)
                        .id(note.id)
                }
            }
        }
        .presentationDetents([.medium, .large])
        .presentationBackgroundInteraction(.enabled(upThrough: .medium))
        .presentationDragIndicator(.visible)
        // Opaque: at half height the default glass lets the stem rows show
        // through the tab and the neck.
        .presentationBackground(Color(.secondarySystemBackground))
    }

    private func newNoteButton(_ title: String, systemImage: String,
                               make: @escaping () -> SongNote) -> some View {
        Button {
            notebook.path = [make()]
        } label: {
            Label {
                Text(title).foregroundStyle(Color.primary)
            } icon: {
                Image(systemName: systemImage)
            }
            .font(.headline)
            .monospacedDigit()
        }
    }

    /// A note for the A–B loop, or without one for the current position.
    private func noteHere() -> SongNote {
        if engine.hasLoopRegion, let a = engine.loopStart, let b = engine.loopEnd {
            return SongNote(start: a, end: b, instrument: lastInstrument)
        }
        return SongNote(start: engine.currentTime, instrument: lastInstrument)
    }

    private func row(_ note: SongNote) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(note.placeText).monospacedDigit()
                Spacer()
                if !note.steps.isEmpty { Text(note.instrument.label) }
            }
            .font(.caption)
            .foregroundStyle(.secondary)
            if !note.steps.isEmpty {
                TabStaff(note: note)
                    .allowsHitTesting(false)   // the row takes the tap
            }
            if !note.text.isEmpty {
                Text(note.text).font(.subheadline).lineLimit(3)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
    }
}

private struct SaveFailedLabel: View {
    var body: some View {
        Label("The last change couldn't be saved.", systemImage: "exclamationmark.triangle")
            .font(.footnote)
            .foregroundStyle(.orange)
    }
}

// MARK: - Editor

private struct SongNoteEditor: View {
    let engine: StemMixerEngine
    let notebook: SongNotebook
    let songID: String

    @State private var note: SongNote
    /// Selected column of the tab (-1 = before the first): new notes go after it.
    @State private var cursor: Int
    /// On: taps add to the selected column instead of starting a new one.
    @State private var chordMode = false
    /// Chord mode: the next tap starts a new chord.
    @State private var startsNewChord = false
    /// In a chord: the string the techniques go on (nil = all its notes).
    @State private var techniqueString: Int?
    @State private var confirmDelete = false
    @AppStorage("noteInstrument") private var lastInstrument = TabInstrument.guitar
    @FocusState private var textFocused: Bool

    init(engine: StemMixerEngine, notebook: SongNotebook, songID: String, note: SongNote) {
        self.engine = engine
        self.notebook = notebook
        self.songID = songID
        _note = State(initialValue: note)
        _cursor = State(initialValue: note.steps.count - 1)
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 12) {
                TabStaff(note: note, cursor: Binding(get: { cursor }, set: {
                    cursor = $0
                    startsNewChord = false
                }))
                    .onChange(of: cursor) { _, _ in techniqueString = nil }
                editKeys
                TabFretboard(instrument: note.instrument,
                             selected: note.steps.indices.contains(cursor) && !startsNewChord
                                ? note.steps[cursor] : nil,
                             tap: write)
                techniqueGrid
                TextField("Remarks, e.g. “second time ends on the 7th fret”",
                          text: $note.text, axis: .vertical)
                    .focused($textFocused)
                    .lineLimit(2...8)
                    .padding(10)
                    .background(Color.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 10))
                if notebook.saveFailed { SaveFailedLabel() }
                placeRow
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 8)
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(note.placeText)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if note.start != nil {
                    Button("Back to the start of the part", systemImage: "backward.end.fill") {
                        note.goTo(in: engine)
                    }
                }
                Button(engine.isPlaying ? "Pause" : "Play",
                       systemImage: engine.isPlaying ? "pause.fill" : "play.fill") {
                    engine.togglePlayPause()
                }
            }
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("Done") { textFocused = false }
            }
        }
        .onChange(of: note) { _, new in notebook.save(new, songID: songID) }
        .confirmationDialog("Delete this note?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                notebook.delete(note)
                notebook.path = []
            }
        }
    }

    private func write(string: Int, fret: Int) {
        if chordMode && !startsNewChord {
            let count = note.steps.count
            cursor = note.toggle(fret: fret, string: string, at: cursor)
            // Its last note was taken out: what's tapped next replaces that chord,
            // it doesn't go into the one before.
            startsNewChord = note.steps.count < count
        } else {
            cursor = note.insert(fret: fret, string: string, after: cursor)
            startsNewChord = false
        }
    }

    private var editKeys: some View {
        HStack(spacing: 8) {
            writingKeys
            Spacer(minLength: 0)
            Button {
                cursor = note.delete(at: cursor)
                startsNewChord = chordMode   // as in write(string:fret:)
            } label: {
                Image(systemName: "delete.left")
                    .frame(width: 52, height: 36)
                    .background(Color.primary.opacity(0.1), in: Capsule())
            }
            .buttonStyle(.plain)
            .buttonRepeatBehavior(.enabled)
            .disabled(!note.steps.indices.contains(cursor))
            .accessibilityLabel("Delete the selected column")
        }
        .font(.subheadline.weight(.semibold))
    }

    @ViewBuilder private var writingKeys: some View {
        key("Chord", on: chordMode) {
            chordMode.toggle()
            startsNewChord = false
        }
        .accessibilityHint("Taps on the neck add to the selected column")
        if chordMode {
            key("Next", on: startsNewChord) { startsNewChord = true }
                .accessibilityHint("The next tap starts a new chord")
        }
        key("Bar", on: false) { cursor = note.insertBar(after: cursor) }
            .accessibilityLabel("Bar line")
    }

    /// Techniques for the selected column, under the neck.
    private var techniqueGrid: some View {
        let notes = note.steps.indices.contains(cursor) ? note.steps[cursor].frets : []
        // A string whose note was taken out of the chord meanwhile = all.
        let string = notes.contains { $0.string == techniqueString } ? techniqueString : nil
        return VStack(alignment: .leading, spacing: 8) {
            if notes.count > 1 { techniqueStringMenu(notes, string: string) }
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 4), spacing: 8) {
                ForEach(TabTechnique.allCases) { t in
                    techniqueTile(t, on: note.has(t, column: cursor, string: string)) {
                        note.toggle(t, column: cursor, string: string)
                    }
                }
            }
            .disabled(notes.isEmpty)
            .opacity(notes.isEmpty ? 0.4 : 1)
        }
    }

    private func techniqueTile(_ t: TabTechnique, on: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 2) {
                Text(t.symbol)
                    .font(.system(.body, design: .rounded).weight(.bold))
                Text(t.label)
                    .font(.caption2)
                    .foregroundStyle(on ? Color.white : .secondary)
            }
            .lineLimit(1)
            .minimumScaleFactor(0.7)
            .padding(.horizontal, 4)
            .frame(maxWidth: .infinity, minHeight: 50)
            .background(on ? Color.accentColor : Color.primary.opacity(0.1),
                        in: RoundedRectangle(cornerRadius: 10))
            .foregroundStyle(on ? Color.white : Color.primary)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(t.label)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    /// In a chord: which of its notes the techniques go on.
    private func techniqueStringMenu(_ notes: [TabStep.Fret], string: Int?) -> some View {
        Menu {
            Picker("Techniques go on", selection: $techniqueString) {
                Text("All strings").tag(Int?.none)
                ForEach(notes.reversed(), id: \.string) { n in
                    Text("\(note.instrument.stringNames[n.string]) string, fret \(n.fret)")
                        .tag(Int?.some(n.string))
                }
            }
        } label: {
            HStack(spacing: 4) {
                Text(string.map { "On the \(note.instrument.stringNames[$0]) string" } ?? "On all strings")
                Image(systemName: "chevron.up.chevron.down").font(.caption2)
            }
            .font(.subheadline.weight(.semibold))
            .padding(.horizontal, 12)
            .frame(height: 36)
            .overlay(Capsule().stroke(Color.primary.opacity(0.3)))
            .foregroundStyle(Color.primary)
        }
        .accessibilityLabel("Techniques go on \(string.map { "the \(note.instrument.stringNames[$0]) string" } ?? "all strings")")
    }

    private func key(_ title: String, on: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .padding(.horizontal, 16)
                .frame(height: 36)
                .background(on ? Color.accentColor : Color.primary.opacity(0.1), in: Capsule())
                .foregroundStyle(on ? Color.white : Color.primary)
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    /// Instrument, where the note belongs, and deleting it.
    private var placeRow: some View {
        VStack(spacing: 12) {
            Picker("Instrument", selection: $note.instrument) {
                ForEach(TabInstrument.allCases) { Text($0.label).tag($0) }
            }
            .pickerStyle(.segmented)
            // A tab using the top strings has no place on a bass.
            .disabled(!TabInstrument.allCases.allSatisfy(note.fits))
            .onChange(of: note.instrument) { _, new in lastInstrument = new }

            if engine.hasLoopRegion, let a = engine.loopStart, let b = engine.loopEnd,
               a != note.start || b != note.end {
                Button("Move the note to the current A–B loop") {
                    note.start = a
                    note.end = b
                }
                .font(.subheadline)
            }
            if note.start != nil {
                Button("Make it a note for the whole song") {
                    note.start = nil
                    note.end = nil
                }
                .font(.subheadline)
            }
            if notebook.notes.contains(where: { $0.id == note.id }) {
                Button("Delete note", role: .destructive) { confirmDelete = true }
                    .font(.subheadline)
            }
        }
        .padding(.top, 4)
    }
}

// MARK: - Tab

/// The tab as columns, high string on top. With a `cursor`, columns can be selected.
private struct TabStaff: View {
    let note: SongNote
    var cursor: Binding<Int>?

    private let rowHeight: CGFloat = 16
    private var strings: Int { note.instrument.stringNames.count }
    /// Room above the staff for "PM", "T"… In the list only if there are any; always
    /// in the editor, or the first one would push the grid away under the finger.
    private var aboveHeight: CGFloat {
        cursor != nil || note.steps.contains { !above($0).isEmpty } ? 13 : 0
    }

    var body: some View {
        HStack(alignment: .bottom, spacing: 0) {
            // String names; tapping them puts the cursor before the first column.
            VStack(spacing: 0) {
                ForEach((0..<strings).reversed(), id: \.self) { s in
                    Text(note.instrument.stringNames[s])
                        .font(.caption2.weight(.semibold).monospaced())
                        .foregroundStyle(cursor?.wrappedValue == -1 ? Color.accentColor : .secondary)
                        .frame(width: 18, height: rowHeight)
                }
            }
            .contentShape(Rectangle())
            .onTapGesture { cursor?.wrappedValue = -1 }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Start of the tab")
            .accessibilityHidden(cursor == nil)
            .accessibilityAddTraits(.isButton)

            ScrollViewReader { proxy in
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 0) {
                        ForEach(note.steps.indices, id: \.self) { i in
                            column(i, selected: cursor?.wrappedValue == i)
                                .contentShape(Rectangle())
                                .onTapGesture { cursor?.wrappedValue = i }
                                .accessibilityElement(children: .ignore)
                                .accessibilityLabel(describe(note.steps[i]))
                                .accessibilityAddTraits(cursor?.wrappedValue == i ? [.isButton, .isSelected] : .isButton)
                                .id(i)
                        }
                    }
                }
                .background(alignment: .bottom) { stringLines }
                .onChange(of: cursor?.wrappedValue, initial: true) { _, i in
                    if let i, i >= 0 { proxy.scrollTo(i) }
                }
                .onChange(of: note.steps.count) { _, _ in
                    if let i = cursor?.wrappedValue, i >= 0 { proxy.scrollTo(i) }
                }
            }
        }
        .frame(height: CGFloat(strings) * rowHeight + aboveHeight)
    }

    private func above(_ step: TabStep) -> String {
        TabTechnique.allCases
            .filter { t in t.above != nil && step.frets.contains { $0.has(t) } }
            .compactMap(\.above).joined(separator: " ")
    }

    /// A note as tab writes it: "/7", "h5", "7~", "7↑1", "x", "<12>".
    private func noteText(_ n: TabStep.Fret, column: Int) -> Text {
        let small = Font.system(size: 11, weight: .semibold, design: .rounded)
        let sign = Text(note.linkSign(column: column, string: n.string) ?? "").font(small)
        let number = Text(n.has(.dead) ? "x" : n.has(.harmonic) ? "<\(n.fret)>" : "\(n.fret)")
        let bend = n.has(.bendHalf) ? "↑½" : n.has(.bendFull) ? "↑1" : n.has(.bendRelease) ? "↑1↓" : ""
        let after = Text(bend + (n.has(.vibrato) ? "~" : "") + (n.has(.slideOut) ? "\\" : "")).font(small)
        return Text("\(sign)\(number)\(after)")
    }

    private var stringLines: some View {
        VStack(spacing: 0) {
            ForEach(0..<strings, id: \.self) { _ in
                Rectangle().fill(Color.primary.opacity(0.25))
                    .frame(height: 1)
                    .frame(height: rowHeight)
            }
        }
    }

    @ViewBuilder private func column(_ index: Int, selected: Bool) -> some View {
        let step = note.steps[index]
        let tint = selected ? Color.accentColor.opacity(0.35) : .clear
        if step.isBar {
            Rectangle()
                .fill(selected ? Color.accentColor : Color.primary.opacity(0.6))
                .frame(width: 1.5)
                .padding(.vertical, rowHeight / 2)
                .frame(width: 18)
                .background(tint)
                .padding(.top, aboveHeight)
        } else {
            VStack(spacing: 0) {
                if aboveHeight > 0 {
                    Text(above(step))
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundStyle(.secondary)
                        .fixedSize()
                        .frame(height: aboveHeight)
                }
                ForEach((0..<strings).reversed(), id: \.self) { s in
                    Group {
                        if let n = step.frets.first(where: { $0.string == s }) {
                            noteText(n, column: index)
                                .font(.system(size: 14, weight: .bold, design: .rounded).monospacedDigit())
                                .fixedSize()
                                .padding(.horizontal, 2)
                                // Breaks the string line behind the number.
                                .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 3))
                        } else {
                            Color.clear
                        }
                    }
                    .frame(height: rowHeight)
                }
            }
            // As wide as its longest sign needs.
            .frame(minWidth: 26)
            .fixedSize(horizontal: true, vertical: false)
            .background(tint, in: RoundedRectangle(cornerRadius: 4))
        }
    }

    private func describe(_ step: TabStep) -> String {
        guard !step.isBar else { return "Bar line" }
        return step.frets.map { n in
            (["\(note.instrument.stringNames[n.string].uppercased()) string \(n.fret == 0 ? "open" : "fret \(n.fret)")"]
                + (n.techniques ?? []).map(\.label)).joined(separator: " ")
        }
            .joined(separator: ", ")
    }
}

// MARK: - Neck

/// A neck to tap on, high string on top like the tab: the open strings stay in
/// place at the left, the frets scroll.
private struct TabFretboard: View {
    let instrument: TabInstrument
    /// The selected column, shown as dots.
    let selected: TabStep?
    let tap: (_ string: Int, _ fret: Int) -> Void

    private let topFret = 24
    private let rowHeight: CGFloat = 30
    private let fretWidth: CGFloat = 46
    private let openWidth: CGFloat = 38
    private let numbersHeight: CGFloat = 18
    private var strings: Int { instrument.stringNames.count }
    private var neckHeight: CGFloat { CGFloat(strings) * rowHeight }

    var body: some View {
        HStack(alignment: .top, spacing: 0) {
            VStack(spacing: 0) {
                ForEach((0..<strings).reversed(), id: \.self) { s in
                    cell(string: s, fret: 0)
                        .frame(width: openWidth, height: rowHeight)
                }
            }
            Rectangle().fill(Color.primary.opacity(0.75))   // the nut
                .frame(width: 3, height: neckHeight)
            ScrollView(.horizontal, showsIndicators: false) {
                VStack(spacing: 0) {
                    ForEach((0..<strings).reversed(), id: \.self) { s in
                        HStack(spacing: 0) {
                            ForEach(1...topFret, id: \.self) { f in
                                cell(string: s, fret: f)
                                    .frame(width: fretWidth, height: rowHeight)
                            }
                        }
                    }
                    HStack(spacing: 0) {
                        ForEach(1...topFret, id: \.self) { f in
                            Text("\(f)")
                                .font(.caption2.monospacedDigit())
                                .foregroundStyle(.secondary)
                                .frame(width: fretWidth, height: numbersHeight)
                        }
                    }
                    .accessibilityHidden(true)
                }
                .background(alignment: .top) { neck }
            }
        }
        .frame(height: neckHeight + numbersHeight, alignment: .top)
        .sensoryFeedback(.selection, trigger: selected)
    }

    private func cell(string: Int, fret: Int) -> some View {
        let on = selected?.fret(on: string) == fret
        return Button {
            tap(string, fret)
        } label: {
            ZStack {
                if on { Circle().fill(Color.accentColor).padding(3) }
                if fret == 0 {
                    Text(instrument.stringNames[string])
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(on ? Color.white : .secondary)
                } else if on {
                    Text("\(fret)").font(.footnote.weight(.bold)).foregroundStyle(.white)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        // Counted the players' way: string 1 is the thinnest.
        .accessibilityLabel("\(instrument.stringNames[string].uppercased()) string \(strings - string), "
                            + (fret == 0 ? "open" : "fret \(fret)"))
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private var neck: some View {
        Canvas { ctx, size in
            for f in 1...topFret {
                let x = CGFloat(f) * fretWidth
                var wire = Path()
                wire.move(to: CGPoint(x: x, y: rowHeight / 2))
                wire.addLine(to: CGPoint(x: x, y: size.height - rowHeight / 2))
                ctx.stroke(wire, with: .color(.primary.opacity(0.25)), lineWidth: 1)
            }
            FretboardDrawing.drawInlays(in: ctx, frets: 1...topFret,
                                        x: { (CGFloat($0) - 0.5) * fretWidth },
                                        centerY: size.height / 2, rowGap: rowHeight, diameter: 9)
            for s in 0..<strings {
                let y = (CGFloat(s) + 0.5) * rowHeight
                var line = Path()
                line.move(to: CGPoint(x: 0, y: y))
                line.addLine(to: CGPoint(x: size.width, y: y))
                ctx.stroke(line, with: .color(.primary.opacity(0.4)), lineWidth: 1)
            }
        }
        .frame(height: neckHeight)
    }
}
