package com.tarmi.mazut.learning

/**
 * Biblioteka akorda — preslikano iz iOS `ChordsView.swift` (`ChordQuality`,
 * `CagedShape`, `ChordShape`, `Chord`, `ChordLibrary`). Ručno su upisani samo
 * otvoreni položaji; sve sa barréom se izvodi iz pet CAGED oblika.
 */
enum class ChordQuality(val label: String) {
    MAJOR("Major"), MINOR("Minor"), SEVENTH("7"), MINOR_SEVENTH("m7"),
    MAJOR_SEVENTH("maj7"), SUSPENDED("sus");

    /** (polutonova iznad osnove, stupanj skale od 0) za svaki ton akorda. */
    fun intervals(suffix: String): List<Pair<Int, Int>> = when (this) {
        MAJOR -> listOf(0 to 0, 4 to 2, 7 to 4)
        MINOR -> listOf(0 to 0, 3 to 2, 7 to 4)
        SEVENTH -> listOf(0 to 0, 4 to 2, 7 to 4, 10 to 6)
        MINOR_SEVENTH -> listOf(0 to 0, 3 to 2, 7 to 4, 10 to 6)
        MAJOR_SEVENTH -> listOf(0 to 0, 4 to 2, 7 to 4, 11 to 6)
        SUSPENDED -> if (suffix == "sus2") listOf(0 to 0, 2 to 1, 7 to 4) else listOf(0 to 0, 5 to 3, 7 to 4)
    }
}

/** Pet otvorenih oblika pomerenih uz vrat; `openRoot` je osnova otvorenog akorda. */
enum class CagedShape(val label: String, val openRoot: Int) {
    C("C", 0), A("A", 9), G("G", 7), E("E", 4), D("D", 2)
}

/** Jedan način hvatanja akorda u standardnom štimu. */
class ChordShape(
    /** Od duboke E do visoke E. −1 = prigušena, 0 = prazna, inače pragovi (apsolutno). */
    val frets: List<Int>,
    /** 0 = bez prsta; 1 = kažiprst … 4 = mali prst. */
    val fingers: List<Int>,
    val family: CagedShape?,
) {
    /** 0 za sve sa praznim žicama, inače najniži pritisnut prag. */
    val position: Int get() = if (0 in frets) 0 else frets.filter { it > 0 }.minOrNull() ?: 0

    /** „A shape · 3rd fret“, ispod birača verzija. */
    val caption: String
        get() {
            val place = if (position == 0) "open position" else "${ordinal(position)} fret"
            return if (family == null) place.replaceFirstChar { it.uppercase() }
            else "${family.label} shape · $place"
        }

    class Barre(val fret: Int, val finger: Int, val from: Int, val to: Int)

    /** Jedan prst preko više žica na istom pragu. */
    val barre: Barre?
        get() {
            for (finger in 1..4) {
                val strings = fingers.indices.filter { fingers[it] == finger }
                if (strings.size < 2) continue
                val first = strings.first()
                if (!strings.all { frets[it] == frets[first] }) continue
                return Barre(frets[first], finger, first, strings.last())
            }
            return null
        }

    /** Prag od kog crtež kreće: sedlo ako oblik staje u prvih pet, inače najniži prag. */
    val baseFret: Int
        get() {
            val fretted = frets.filter { it > 0 }
            val low = fretted.minOrNull() ?: return 1
            val high = fretted.max()
            return if (high > FRETS_SHOWN) low else 1
        }

    /** MIDI nota svake žice, null gde je prigušena. */
    val midiNotes: List<Int?> get() = GuitarTuning.STANDARD.strings.zip(frets) { open, f -> if (f < 0) null else open + f }

    companion object {
        const val FRETS_SHOWN = 5

        /** Skraćenica: "x32010" sa prstima "032010". */
        fun of(frets: String, fingers: String, family: CagedShape? = null) = ChordShape(
            frets.map { if (it == 'x') -1 else it.digitToInt() },
            fingers.map { it.digitToInt() },
            family,
        )
    }
}

class Chord(
    val root: String,
    val rootPitchClass: Int,
    val quality: ChordQuality,
    val suffix: String,
    val shapes: List<ChordShape>,
) {
    val name: String get() = root + suffix

    /** Tonovi iz teorije, osnova prva, napisani po slovu — septima od C je Bb, ne A#. */
    val tones: List<Pair<Int, String>> by lazy {
        val rootLetter = NoteSpelling.letterIndex(root)
        quality.intervals(suffix).map { (semitones, degree) ->
            val pc = (rootPitchClass + semitones) % 12
            pc to NoteSpelling.spell(pc, rootLetter + degree)
        }
    }

    /** Ime zvučne note onako kako ga ovaj akord piše. */
    fun spelled(midi: Int): String = tones.firstOrNull { it.first == midi % 12 }?.second ?: noteName(midi)
}

object ChordLibrary {

    private class Movable(val family: CagedShape, val offsets: List<Int?>, val fingers: List<Int>)

    private fun movable(family: CagedShape, offsets: List<Int?>, fingers: String) =
        Movable(family, offsets, fingers.map { it.digitToInt() })

    private val n: Int? = null

    /** Pokretni oblici po vrsti akorda — ne svaka vrsta ima svih pet. */
    private fun movables(quality: ChordQuality, suffix: String): List<Movable> = when (quality) {
        ChordQuality.MAJOR -> listOf(
            movable(CagedShape.C, listOf(n, 3, 2, 0, 1, 0), "043121"),
            movable(CagedShape.A, listOf(n, 0, 2, 2, 2, 0), "013331"),
            movable(CagedShape.G, listOf(3, 2, 0, 0, 0, 3), "321114"),
            movable(CagedShape.E, listOf(0, 2, 2, 1, 0, 0), "134211"),
            movable(CagedShape.D, listOf(n, n, 0, 2, 3, 2), "001243"),
        )
        ChordQuality.MINOR -> listOf(
            movable(CagedShape.C, listOf(n, 3, 1, 0, 1, n), "042130"),
            movable(CagedShape.A, listOf(n, 0, 2, 2, 1, 0), "013421"),
            movable(CagedShape.G, listOf(3, 1, 0, 0, 3, 3), "321144"),
            movable(CagedShape.E, listOf(0, 2, 2, 0, 0, 0), "134111"),
            movable(CagedShape.D, listOf(n, n, 0, 2, 3, 1), "001342"),
        )
        ChordQuality.SEVENTH -> listOf(
            movable(CagedShape.C, listOf(n, 3, 2, 3, 1, n), "032410"),
            movable(CagedShape.A, listOf(n, 0, 2, 0, 2, 0), "013141"),
            movable(CagedShape.G, listOf(3, 2, 0, 0, 0, 1), "431112"),
            movable(CagedShape.E, listOf(0, 2, 0, 1, 0, 0), "131211"),
            movable(CagedShape.D, listOf(n, n, 0, 2, 1, 2), "001324"),
        )
        ChordQuality.MINOR_SEVENTH -> listOf(
            movable(CagedShape.A, listOf(n, 0, 2, 0, 1, 0), "013121"),
            movable(CagedShape.E, listOf(0, 2, 0, 0, 0, 0), "131111"),
            movable(CagedShape.D, listOf(n, n, 0, 2, 1, 1), "001322"),
        )
        ChordQuality.MAJOR_SEVENTH -> listOf(
            movable(CagedShape.C, listOf(n, 3, 2, 0, 0, 0), "043111"),
            movable(CagedShape.A, listOf(n, 0, 2, 1, 2, 0), "013241"),
            movable(CagedShape.G, listOf(3, 2, 0, 0, 0, 2), "431112"),
            movable(CagedShape.E, listOf(0, n, 1, 1, 0, n), "103420"),
            movable(CagedShape.D, listOf(n, n, 0, 2, 2, 2), "001333"),
        )
        ChordQuality.SUSPENDED -> if (suffix == "sus2") listOf(
            movable(CagedShape.A, listOf(n, 0, 2, 2, 0, 0), "013411"),
            movable(CagedShape.D, listOf(n, n, 0, 2, 3, 0), "001341"),
        ) else listOf(
            movable(CagedShape.A, listOf(n, 0, 2, 2, 3, 0), "012341"),
            movable(CagedShape.E, listOf(0, 2, 2, 2, 0, 0), "123411"),
            movable(CagedShape.D, listOf(n, n, 0, 2, 3, 3), "001234"),
        )
    }

    /**
     * Sve verzije akorda: ručno upisani otvoreni položaji, plus svaki CAGED
     * oblik pomeren tamo gde svira ovu osnovu. Oblik koji padne na prag 0 *jeste*
     * otvoren akord, pa tu stoji ručno upisani.
     */
    private fun build(root: String, quality: ChordQuality, suffix: String, vararg open: ChordShape): Chord {
        val rootPc = NoteSpelling.pitchClass(root)
        val shapes = open.toMutableList()
        for (m in movables(quality, suffix)) {
            val nut = (rootPc - m.family.openRoot + 12) % 12
            if (nut == 0) continue
            shapes += ChordShape(m.offsets.map { o -> o?.let { nut + it } ?: -1 }, m.fingers, m.family)
        }
        val seen = HashSet<List<Int>>()
        // `sortedBy` je stabilan, pa jednak položaj zadrži redosled kao na iOS-u.
        val versions = shapes.filter { seen.add(it.frets) }.sortedBy { it.position }
        return Chord(root, rootPc, quality, suffix, versions)
    }

    private fun s(frets: String, fingers: String, family: CagedShape? = null) = ChordShape.of(frets, fingers, family)

    val all: List<Chord> = listOf(
        build("C", ChordQuality.MAJOR, "", s("x32010", "032010", CagedShape.C)),
        build("D", ChordQuality.MAJOR, "", s("xx0232", "000132", CagedShape.D)),
        build("E", ChordQuality.MAJOR, "", s("022100", "023100", CagedShape.E)),
        build("F", ChordQuality.MAJOR, "", s("xx3211", "003211")),
        build("G", ChordQuality.MAJOR, "", s("320003", "210003", CagedShape.G)),
        build("A", ChordQuality.MAJOR, "", s("x02220", "001230", CagedShape.A)),
        build("B", ChordQuality.MAJOR, ""),

        build("C", ChordQuality.MINOR, "m"),
        build("D", ChordQuality.MINOR, "m", s("xx0231", "000231", CagedShape.D)),
        build("E", ChordQuality.MINOR, "m", s("022000", "023000", CagedShape.E)),
        build("F", ChordQuality.MINOR, "m"),
        build("G", ChordQuality.MINOR, "m"),
        build("A", ChordQuality.MINOR, "m", s("x02210", "002310", CagedShape.A)),
        build("B", ChordQuality.MINOR, "m"),

        build("C", ChordQuality.SEVENTH, "7", s("x32310", "032410", CagedShape.C)),
        build("D", ChordQuality.SEVENTH, "7", s("xx0212", "000213", CagedShape.D)),
        build("E", ChordQuality.SEVENTH, "7", s("020100", "020100", CagedShape.E)),
        build("F", ChordQuality.SEVENTH, "7"),
        build("G", ChordQuality.SEVENTH, "7", s("320001", "320001", CagedShape.G)),
        build("A", ChordQuality.SEVENTH, "7", s("x02020", "002030", CagedShape.A)),
        build("B", ChordQuality.SEVENTH, "7", s("x21202", "021304")),

        build("C", ChordQuality.MINOR_SEVENTH, "m7"),
        build("D", ChordQuality.MINOR_SEVENTH, "m7", s("xx0211", "000211", CagedShape.D)),
        build("E", ChordQuality.MINOR_SEVENTH, "m7", s("020000", "020000", CagedShape.E)),
        build("F", ChordQuality.MINOR_SEVENTH, "m7"),
        build("G", ChordQuality.MINOR_SEVENTH, "m7"),
        build("A", ChordQuality.MINOR_SEVENTH, "m7", s("x02010", "002010", CagedShape.A)),
        build("B", ChordQuality.MINOR_SEVENTH, "m7"),

        build("C", ChordQuality.MAJOR_SEVENTH, "maj7", s("x32000", "032000", CagedShape.C)),
        build("D", ChordQuality.MAJOR_SEVENTH, "maj7", s("xx0222", "000111", CagedShape.D)),
        build("E", ChordQuality.MAJOR_SEVENTH, "maj7", s("021100", "031200", CagedShape.E)),
        build("F", ChordQuality.MAJOR_SEVENTH, "maj7", s("xx3210", "003210")),
        build("G", ChordQuality.MAJOR_SEVENTH, "maj7", s("320002", "320001", CagedShape.G)),
        build("A", ChordQuality.MAJOR_SEVENTH, "maj7", s("x02120", "002130", CagedShape.A)),
        build("B", ChordQuality.MAJOR_SEVENTH, "maj7"),

        build("C", ChordQuality.SUSPENDED, "sus4", s("x33011", "034011")),
        build("D", ChordQuality.SUSPENDED, "sus2", s("xx0230", "000130", CagedShape.D)),
        build("D", ChordQuality.SUSPENDED, "sus4", s("xx0233", "000134", CagedShape.D)),
        build("E", ChordQuality.SUSPENDED, "sus4", s("022200", "023400", CagedShape.E)),
        build("A", ChordQuality.SUSPENDED, "sus2", s("x02200", "001200", CagedShape.A)),
        build("A", ChordQuality.SUSPENDED, "sus4", s("x02230", "001230", CagedShape.A)),
    )

    /** Bilo koji akord — iz biblioteke ako je tu, inače samo iz pokretnih oblika (npr. Eb). */
    fun chord(root: String, quality: ChordQuality, suffix: String): Chord? {
        all.firstOrNull { it.root == root && it.quality == quality && it.suffix == suffix }?.let { return it }
        val made = build(root, quality, suffix)
        return if (made.shapes.isEmpty()) null else made
    }

    fun chords(quality: ChordQuality): List<Chord> = all.filter { it.quality == quality }
}
