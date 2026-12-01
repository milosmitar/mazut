package com.tarmi.mazut.learning

/**
 * Zajednička teorija za vežbe u tabu Learning — preslikano iz iOS
 * `NoteSpelling.swift`, `KeyTheoryNames` (ScalesView.swift), `GuitarTuning` i
 * `Tuner.noteName` (Tuner.swift). Ista pravila na oba sistema, pa akord,
 * skala i tonalitet uvek budu napisani isto.
 */
object NoteSpelling {
    val letters = listOf("C", "D", "E", "F", "G", "A", "B")
    private val naturals = intArrayOf(0, 2, 4, 5, 7, 9, 11)

    /** Indeks slova u `letters`: "F#" → 3. */
    fun letterIndex(name: String): Int = letters.indexOf(name.take(1)).coerceAtLeast(0)

    /** "F#" → 6, "Bb" → 10: slovo, pa svaki povisilica/snizilica posle njega. */
    fun pitchClass(name: String): Int {
        val shift = name.drop(1).sumOf { c -> if (c == '#') 1 else if (c == 'b') -1 else 0 }
        return (naturals[letterIndex(name)] + shift + 12) % 12
    }

    /** Visina napisana na datom slovu: (10, B) → "Bb", (5, E) → "E#". */
    fun spell(pitchClass: Int, onLetter: Int): String {
        var shift = (pitchClass - naturals[onLetter % 7] + 24) % 12
        if (shift > 6) shift -= 12
        val accidental = if (shift > 0) "#".repeat(shift) else "b".repeat(-shift)
        return letters[onLetter % 7] + accidental
    }
}

/** "F#" → "F♯", "Bb" → "B♭". Samo malo b posle slova je snizilica. */
fun prettyNote(name: String): String {
    if (name.isEmpty()) return name
    return name.take(1) + name.drop(1).replace("#", "♯").replace("b", "♭")
}

private val NOTE_NAMES = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

/** iOS `Tuner.noteName(forMidi:withOctave:)`. */
fun noteName(midi: Int, withOctave: Boolean = false): String {
    val name = NOTE_NAMES[((midi % 12) + 12) % 12]
    return if (withOctave) "$name${midi / 12 - 1}" else name
}

/** iOS `NoteTrainer.ordinal`. */
fun ordinal(n: Int): String = when (n) {
    1 -> "1st"
    2 -> "2nd"
    3 -> "3rd"
    else -> "${n}th"
}

/** Štim gitare — iOS `GuitarTuning`: MIDI brojevi žica od najdublje. */
data class GuitarTuning(val name: String, val strings: List<Int>) {
    companion object {
        // E2=40, A2=45, D3=50, G3=55, B3=59, E4=64
        val STANDARD = GuitarTuning("Standard (E)", listOf(40, 45, 50, 55, 59, 64))
        val ALL = listOf(
            STANDARD,
            GuitarTuning("Drop D", listOf(38, 45, 50, 55, 59, 64)),
            GuitarTuning("Drop C", listOf(36, 43, 48, 53, 57, 62)),
            GuitarTuning("Half step down (Eb)", listOf(39, 44, 49, 54, 58, 63)),
            GuitarTuning("Open G", listOf(38, 43, 50, 55, 59, 62)),
            GuitarTuning("Open D", listOf(38, 45, 50, 54, 57, 62)),
            GuitarTuning("DADGAD", listOf(38, 45, 50, 55, 57, 62)),
        )
    }
}
