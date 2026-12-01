package com.tarmi.mazut.learning

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs

/**
 * Vežba „Find the Note“ — iOS `NoteTrainer`: aplikacija imenuje notu i žicu,
 * svirač je nađe i odsvira, a detekcija visine kaže da li je tačno.
 *
 * Mikrofon čuje visinu, ne žicu — A3 na 7. pragu 4. žice je istih 220 Hz kao
 * 2. prag 3. žice. Zato se prihvata tačna nota **i oktava** koju ta žica daje
 * u izabranom rasponu, a vrat zatim pokaže gde je bila.
 *
 * Sve se dešava na glavnoj niti (očitavanja štimera stižu tamo).
 */
class NoteTrainer(context: Context) {

    data class Settings(
        /** Gitarsko brojanje: 1 = visoka E … 6 = duboka E. */
        val strings: Set<Int> = (1..6).toSet(),
        val maxFret: Int = 12,
        val includeSharps: Boolean = false,
        val notesPerRound: Int = 10,
        val tuning: GuitarTuning = GuitarTuning.STANDARD,
    )

    data class Target(
        val string: Int,
        val pitchClass: Int,
        /** Pragovi na toj žici, u rasponu, koji daju ovu notu (dva kad raspon prelazi 12.). */
        val frets: List<Int>,
        val openMidi: Int,
    ) {
        val name: String get() = noteName(pitchClass)
        val acceptedMidi: Set<Int> get() = frets.map { openMidi + it }.toSet()
    }

    class Attempt(val target: Target, val seconds: Double, val wrongNotes: Int)

    class Summary(val attempts: List<Attempt>, val totalSeconds: Double) {
        val firstTry: Int get() = attempts.count { it.wrongNotes == 0 }
        val wrongNotes: Int get() = attempts.sumOf { it.wrongNotes }
        /** Iz samih pokušaja: ukupno vreme sadrži i pauzu posle svake nađene note. */
        val averageSeconds: Double get() = if (attempts.isEmpty()) 0.0 else attempts.sumOf { it.seconds } / attempts.size
        /** Note koje su trajale najduže — šta vežbati sledeće. */
        val toughest: List<Attempt> get() = attempts.sortedByDescending { it.seconds }.take(3)
    }

    sealed interface Phase {
        data object Setup : Phase
        data object Playing : Phase
        /** Nađena, na ovom pragu; sledeća meta stiže posle trenutka. */
        data class Solved(val fret: Int) : Phase
        data object Finished : Phase
    }

    var settings by mutableStateOf(Settings())
    var phase by mutableStateOf<Phase>(Phase.Setup)
        private set
    var target by mutableStateOf<Target?>(null)
        private set
    var targetNumber by mutableStateOf(0)
        private set
    /** Poslednja zadržana nota koja nije meta, za „Heard G3“. */
    var heardWrong by mutableStateOf<Int?>(null)
        private set
    var summary by mutableStateOf<Summary?>(null)
        private set

    val tuner = Tuner(context.applicationContext)

    private val main = Handler(Looper.getMainLooper())
    private var heldMidi: Int? = null
    private var heldCount = 0
    /** Pogrešna nota se broji jednom dok se drži, ne jednom po očitavanju. */
    private var countedWrong: Int? = null
    /**
     * Note prethodnog odgovora koje još zvone kad se pojavi sledeća meta. Ne
     * broje se ni kao pogodak ni kao greška dok žica ne utihne, ne trzne se
     * ponovo ili se ne zadrži druga nota — inače bi se sledeća meta iste
     * visine (A3 je i na 3. i na 4. žici) rešila sama.
     */
    private var ringing: Set<Int> = emptySet()
    private var lastLevel = 0f
    /** Kad je mikrofon stao sam, da sat preskoči tu rupu. */
    private var pausedAt: Long? = null
    private var targetShownAt = 0L
    private var roundStartedAt = 0L
    private var wrongForTarget = 0
    private val attempts = mutableListOf<Attempt>()
    private var advance: Runnable? = null

    init {
        tuner.onReading = { midi, cents, level -> handle(midi, cents, level) }
        tuner.onFailure = { pausedAt = now() }
    }

    val isActive: Boolean get() = phase == Phase.Playing || phase is Phase.Solved

    /** Mikrofon je stao usred runde (poziv, druga aplikacija) i može ponovo. */
    val isPaused: Boolean get() = tuner.failure != null && isActive

    /** Nastavi rundu; vreme bez mikrofona se ne računa noti koja se traži. */
    fun resume() {
        pausedAt?.let { p ->
            val gap = now() - p
            targetShownAt = if (targetShownAt < p) targetShownAt + gap else now()
            roundStartedAt += gap
        }
        pausedAt = null
        heldMidi = null
        heldCount = 0
        tuner.start()
    }

    /** Svaki par (žica, nota) koji podešavanja dozvoljavaju, sa pragovima koji ga daju. */
    val candidates: List<Target>
        get() {
            val open = settings.tuning.strings
            if (open.size != 6) return emptyList()
            val out = mutableListOf<Target>()
            for (string in settings.strings.sorted()) {
                val openMidi = open[6 - string]
                val byNote = LinkedHashMap<Int, MutableList<Int>>()
                for (fret in 0..settings.maxFret) {
                    val pc = (openMidi + fret) % 12
                    if (!settings.includeSharps && isSharp(pc)) continue
                    byNote.getOrPut(pc) { mutableListOf() } += fret
                }
                for ((pc, frets) in byNote) out += Target(string, pc, frets, openMidi)
            }
            return out
        }

    val canStart: Boolean get() = settings.strings.isNotEmpty() && settings.tuning.strings.size == 6

    fun startRound() {
        if (!canStart) return
        cancelAdvance()
        attempts.clear()
        summary = null
        targetNumber = 0
        ringing = emptySet()
        pausedAt = null
        roundStartedAt = now()
        tuner.start()
        nextTarget()
    }

    /** Nazad na podešavanja, runda se napušta. */
    fun endRound() {
        cancelAdvance()
        tuner.stop()
        target = null
        phase = Phase.Setup
    }

    /** Odlazak sa ekrana: mikrofon se gasi; rezultati na ekranu ostaju. */
    fun suspend() {
        cancelAdvance()
        tuner.stop()
        if (isActive) phase = Phase.Setup
    }

    private fun cancelAdvance() {
        advance?.let(main::removeCallbacks)
        advance = null
    }

    private fun nextTarget() {
        val all = candidates
        val next = all.filter { it != target }.randomOrNull() ?: all.randomOrNull() ?: return endRound()
        target = next
        targetNumber += 1
        heardWrong = null
        countedWrong = null
        heldMidi = null
        heldCount = 0
        wrongForTarget = 0
        targetShownAt = now()
        phase = Phase.Playing
    }

    private fun handle(midi: Int?, cents: Double, level: Float) {
        val attack = level > ATTACK_FLOOR && level > lastLevel * ATTACK_RISE
        lastLevel = level
        val t = target
        if (phase != Phase.Playing || t == null) return
        if (attack && ringing.isNotEmpty()) {
            // Ponovo trznuto: šta god sad zvuči je nov odgovor i mora da se zadrži.
            ringing = emptySet()
            heldMidi = null
            heldCount = 0
        }
        if (midi == null || abs(cents) > CENTS_TOLERANCE) {
            heldMidi = null
            heldCount = 0
            // Tišina završava pogrešnu notu i zvonjenje prethodnog odgovora.
            if (midi == null) {
                countedWrong = null
                ringing = emptySet()
            }
            return
        }
        if (midi == heldMidi) heldCount++ else { heldMidi = midi; heldCount = 1 }
        if (heldCount < HOLD_READINGS) return
        if (midi in ringing) return
        ringing = emptySet()

        if (midi in t.acceptedMidi) {
            solve(t, midi - t.openMidi)
        } else if (midi != countedWrong) {
            countedWrong = midi
            heardWrong = midi
            wrongForTarget++
        }
    }

    private fun solve(t: Target, fret: Int) {
        attempts += Attempt(t, (now() - targetShownAt) / 1000.0, wrongForTarget)
        ringing = t.acceptedMidi
        heardWrong = null
        phase = Phase.Solved(fret)
        val r = Runnable {
            advance = null
            if (targetNumber >= settings.notesPerRound) finish() else nextTarget()
        }
        advance = r
        main.postDelayed(r, SOLVED_PAUSE_MS)
    }

    private fun finish() {
        tuner.stop()
        val end = pausedAt ?: now()
        summary = Summary(attempts.toList(), (end - roundStartedAt) / 1000.0)
        target = null
        phase = Phase.Finished
    }

    private fun now() = SystemClock.elapsedRealtime()

    companion object {
        /** Očitavanja zaredom (~85 ms svako) koja nota mora da izdrži: oko četvrt sekunde. */
        private const val HOLD_READINGS = 3
        private const val CENTS_TOLERANCE = 35.0
        private const val SOLVED_PAUSE_MS = 900L
        /** Komad toliko glasniji od prethodnog je novo trzanje, ne žica koja još zvoni. */
        private const val ATTACK_RISE = 1.8f
        private const val ATTACK_FLOOR = 0.02f

        fun isSharp(pc: Int) = pc in setOf(1, 3, 6, 8, 10)
    }
}
