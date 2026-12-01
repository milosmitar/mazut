package com.tarmi.mazut.learning

/**
 * Položaji skala — preslikano iz iOS `ScalesView.swift`. Položaji se računaju,
 * ne upisuju: položaj n kreće od n-te note skale iznad osnove na dubokoj E
 * žici i penje se fiksnim brojem nota po žici — dve za pentatonike (pet
 * poznatih „kutija“), tri za skale od sedam nota.
 */
enum class ScaleKind(val label: String) {
    MINOR_PENTATONIC("Minor Pentatonic"),
    MAJOR_PENTATONIC("Major Pentatonic"),
    BLUES("Blues"),
    MAJOR("Major"),
    NATURAL_MINOR("Natural Minor"),
    HARMONIC_MINOR("Harmonic Minor");

    class Degree(val step: Int, val letter: Int, val interval: String)

    val degrees: List<Degree>
        get() = when (this) {
            MINOR_PENTATONIC -> d(0 to 0 to "1", 3 to 2 to "♭3", 5 to 3 to "4", 7 to 4 to "5", 10 to 6 to "♭7")
            MAJOR_PENTATONIC -> d(0 to 0 to "1", 2 to 1 to "2", 4 to 2 to "3", 7 to 4 to "5", 9 to 5 to "6")
            BLUES -> d(0 to 0 to "1", 3 to 2 to "♭3", 5 to 3 to "4", 6 to 4 to "♭5", 7 to 4 to "5", 10 to 6 to "♭7")
            MAJOR -> d(0 to 0 to "1", 2 to 1 to "2", 4 to 2 to "3", 5 to 3 to "4", 7 to 4 to "5", 9 to 5 to "6", 11 to 6 to "7")
            NATURAL_MINOR -> d(0 to 0 to "1", 2 to 1 to "2", 3 to 2 to "♭3", 5 to 3 to "4", 7 to 4 to "5", 8 to 5 to "♭6", 10 to 6 to "♭7")
            HARMONIC_MINOR -> d(0 to 0 to "1", 2 to 1 to "2", 3 to 2 to "♭3", 5 to 3 to "4", 7 to 4 to "5", 8 to 5 to "♭6", 11 to 6 to "7")
        }

    /** Note od kojih se grade položaji; bluz je mol pentatonika sa ♭5 dodatom unutar kutija. */
    val boxSteps: List<Int>
        get() = if (this == BLUES) MINOR_PENTATONIC.degrees.map { it.step } else degrees.map { it.step }

    val notesPerString: Int get() = if (boxSteps.size == 5) 2 else 3

    /** Durske skale pišu se snizilicama gde ima izbora (D♭, A♭), molske povisilicama. */
    val isMajorFamily: Boolean get() = this == MAJOR || this == MAJOR_PENTATONIC

    companion object {
        private fun d(vararg x: Pair<Pair<Int, Int>, String>) = x.map { Degree(it.first.first, it.first.second, it.second) }

        fun rootName(pitchClass: Int, majorFamily: Boolean): String =
            (if (majorFamily) listOf("C", "Db", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
            else listOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "G#", "A", "Bb", "B"))[pitchClass]
    }
}

/** Jedna tačka na vratu. `string` 0 = duboka E. */
data class ScaleNote(val string: Int, val fret: Int, val name: String, val interval: String) {
    val isRoot: Boolean get() = interval == "1"
}

class ScalePosition(val number: Int, val notes: List<ScaleNote>) {
    val lowestFret: Int get() = notes.minOfOrNull { it.fret } ?: 0
    val highestFret: Int get() = notes.maxOfOrNull { it.fret } ?: 0
}

object ScaleBuilder {
    private val openStrings = GuitarTuning.STANDARD.strings
    /** Najviši nacrtan prag; položaji preko njega se uzimaju oktavu niže. */
    const val TOP_FRET = 15

    private fun describe(midi: Int, root: Int, kind: ScaleKind): Pair<String, String>? {
        val rootLetter = NoteSpelling.letterIndex(ScaleKind.rootName(root, kind.isMajorFamily))
        val step = (midi - root + 120) % 12
        val degree = kind.degrees.firstOrNull { it.step == step } ?: return null
        return NoteSpelling.spell(midi % 12, rootLetter + degree.letter) to degree.interval
    }

    fun positions(root: Int, kind: ScaleKind): List<ScalePosition> {
        val steps = kind.boxSteps
        val rootFret = (root - openStrings[0] % 12 + 12) % 12
        val base = openStrings[0] + rootFret
        val ladder = (0 until steps.size * 6).map { i -> base + 12 * (i / steps.size) + steps[i % steps.size] }

        return steps.indices.map { start ->
            var notes = mutableListOf<ScaleNote>()
            var next = start
            for (string in 0 until 6) {
                repeat(kind.notesPerString) {
                    val midi = ladder[next++]
                    describe(midi, root, kind)?.let { (name, interval) ->
                        notes += ScaleNote(string, midi - openStrings[string], name, interval)
                    }
                }
            }
            if (kind == ScaleKind.BLUES) notes += blueNotes(notes, root)
            // Preko vrha crteža isti oblik oktavu niže; ispod sedla oktavu više.
            val low = notes.minOf { it.fret }
            val high = notes.maxOf { it.fret }
            val shift = if (low < 0) 12 else if (high > TOP_FRET && low >= 12) -12 else 0
            if (shift != 0) notes = notes.map { it.copy(fret = it.fret + shift) }.toMutableList()
            ScalePosition(start + 1, notes)
        }
    }

    /** Svaka ♭5 na žicama unutar raspona kutije. */
    private fun blueNotes(box: List<ScaleNote>, root: Int): List<ScaleNote> {
        val low = box.minOfOrNull { it.fret } ?: return emptyList()
        val high = box.maxOf { it.fret }
        val added = mutableListOf<ScaleNote>()
        for (string in 0 until 6) for (fret in low..high) {
            if ((openStrings[string] + fret - root + 120) % 12 != 6) continue
            describe(openStrings[string] + fret, root, ScaleKind.BLUES)?.let { (name, interval) ->
                added += ScaleNote(string, fret, name, interval)
            }
        }
        return added
    }

    /** Svaka nota skale od sedla do `TOP_FRET`, za prikaz celog vrata. */
    fun wholeNeck(root: Int, kind: ScaleKind): List<ScaleNote> =
        (0 until 6).flatMap { string ->
            (0..TOP_FRET).mapNotNull { fret ->
                describe(openStrings[string] + fret, root, kind)?.let { (name, interval) ->
                    ScaleNote(string, fret, name, interval)
                }
            }
        }
}

/** Tonaliteti u kvintnom krugu — iOS `KeyTheory` (CircleOfFifthsView.swift). */
object KeyTheory {
    /** U smeru kazaljke od vrha, kvinta razmaka. Položaj 6 je F♯ = G♭. */
    val majors = listOf("C", "G", "D", "A", "E", "B", "F#", "Db", "Ab", "Eb", "Bb", "F")
    val minors = listOf("A", "E", "B", "F#", "C#", "G#", "D#", "Bb", "F", "C", "G", "D")
    val majorAlternates = mapOf(6 to "Gb")
    val minorAlternates = mapOf(6 to "Eb")

    val majorSteps = listOf(0, 2, 4, 5, 7, 9, 11)
    val minorSteps = listOf(0, 2, 3, 5, 7, 8, 10)

    /** (rimski broj, nastavak akorda, vrsta u biblioteci); null = umanjen, za njega nema oblika. */
    class Degree(val numeral: String, val suffix: String, val quality: ChordQuality?)

    val majorChords = listOf(
        Degree("I", "", ChordQuality.MAJOR), Degree("ii", "m", ChordQuality.MINOR),
        Degree("iii", "m", ChordQuality.MINOR), Degree("IV", "", ChordQuality.MAJOR),
        Degree("V", "", ChordQuality.MAJOR), Degree("vi", "m", ChordQuality.MINOR),
        Degree("vii°", "dim", null),
    )
    val minorChords = listOf(
        Degree("i", "m", ChordQuality.MINOR), Degree("ii°", "dim", null),
        Degree("III", "", ChordQuality.MAJOR), Degree("iv", "m", ChordQuality.MINOR),
        Degree("v", "m", ChordQuality.MINOR), Degree("VI", "", ChordQuality.MAJOR),
        Degree("VII", "", ChordQuality.MAJOR),
    )

    /** Povisilice (položaji 0…6) ili snizilice (7…11) u predznaku, redom kojim se pišu. */
    fun signature(position: Int): List<String> =
        if (position <= 6) listOf("F#", "C#", "G#", "D#", "A#", "E#", "B#").take(position)
        else listOf("Bb", "Eb", "Ab", "Db", "Gb", "Cb", "Fb").take(12 - position)

    fun signatureLabel(position: Int): String = when {
        position == 0 -> "0"
        position == 6 -> "6♯ / 6♭"
        position < 6 -> "$position♯"
        else -> "${12 - position}♭"
    }

    /** Sedam nota, po jedna na svakom slovu — zato F♯ dur ima E♯, ne F. */
    fun scale(root: String, steps: List<Int>): List<String> {
        val rootLetter = NoteSpelling.letterIndex(root)
        val rootPc = NoteSpelling.pitchClass(root)
        return steps.mapIndexed { degree, step -> NoteSpelling.spell((rootPc + step) % 12, rootLetter + degree) }
    }
}
