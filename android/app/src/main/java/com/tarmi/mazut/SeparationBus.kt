package com.tarmi.mazut

import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Stanje razdvajanja, deljeno između servisa i UI-a.
 *
 * Razdvajanje živi u `SeparationService`, a `Activity` sme da bude uništen i
 * ponovo napravljen u svakom trenutku (rotacija, memorija). Zato stanje ne sme
 * da stoji u `Activity`-ju — ovde je, pa UI samo prikazuje poslednje poznato.
 */
object SeparationBus {

    sealed interface State {
        /** Ništa se ne vrti. */
        data object Idle : State

        data class Working(
            val label: String,
            val stage: String,
            val fraction: Double,
            /** Prekid je zatražen (dugme ili notifikacija) i čeka kraj segmenta. */
            val cancelling: Boolean = false,
            /** Koja je po redu od koliko izabranih („Song 2 of 5"). */
            val index: Int = 1,
            val total: Int = 1,
        ) : State

        data class Done(
            val label: String,
            val files: List<File>,
            val fromCache: Boolean,
            val elapsedMs: Long,
        ) : State

        data class Failed(val label: String, val message: String) : State

        /**
         * Kraj reda od više pesama (i kad je prekinut). Nijedna se ne otvara —
         * samo se lista osveži, a neuspele se prijave zajedno.
         */
        data class Finished(val done: Int, val failures: List<String>) : State
    }

    @Volatile
    var state: State = State.Idle
        private set

    private val listeners = CopyOnWriteArraySet<(State) -> Unit>()

    // @Synchronized zajedno sa `requestCancel`: on čita stanje i objavljuje
    // njegovu kopiju, a radna nit u međuvremenu sme da objavi Done/Idle. Bez
    // zaključavanja bi stara kopija `Working(cancelling)` pregazila Done i
    // overlay bi ostao na „Cancelling…" do sledećeg razdvajanja. Slušaoci
    // se zovu pod istim ključem da bi videli objave istim redom; samo
    // postavljaju Compose stanje, pa ne blokiraju.
    @Synchronized
    fun publish(next: State) {
        // Novo razdvajanje = novo otvaranje. Bez ovoga ista pesma izabrana po
        // drugi put (keš-pogodak javlja isti heš) ne bi otvorila plejer —
        // overlay bi samo nestao i korisnik bi ostao na listi.
        if (next is State.Working) autoOpenedDone = null
        state = next
        listeners.forEach { it(next) }
    }

    fun addListener(l: (State) -> Unit) {
        listeners.add(l)
        l(state)
    }

    fun removeListener(l: (State) -> Unit) {
        listeners.remove(l)
    }

    // ---- red čekanja ----

    /** Jedna pesma za razdvajanje, sa razvojnim prekidačima iz adb-a. */
    class Job(
        val source: AudioSource,
        val fresh: Boolean = false,
        val wav: Boolean = false,
        val dumpMix: Boolean = false,
        val export: Boolean = false,
        val tuning: MazutSeparator.OrtTuning = MazutSeparator.OrtTuning(),
    )

    // Kotlin-ov ArrayDeque, izričito: `removeFirst` na java.util listama je na
    // starijim Androidima metoda koja ne postoji.
    private val queue = kotlin.collections.ArrayDeque<Job>()

    /** Redni broj tekuće pesme i ukupno u ovom krugu; dodate usput povećavaju `total`. */
    @Volatile var index = 0
        private set
    @Volatile var total = 0
        private set

    @Synchronized
    fun enqueue(jobs: List<Job>) {
        queue.addAll(jobs)
        total += jobs.size
    }

    /**
     * Sledeća pesma, ili null kad je red prazan. Usput briše zahtev za prekid:
     * on je važio za prethodnu pesmu i za sve što je TADA čekalo (`requestCancel`
     * ih je izbacio), a ne za ono što je stiglo posle njega.
     */
    @Synchronized
    fun next(): Job? {
        cancelRequested = false
        val job = queue.removeFirstOrNull() ?: return null
        index++
        return job
    }

    /**
     * Sistem je potrošio vreme za rad u pozadini (Android 15+: oko 6 h dnevno).
     * Prekida kao `requestCancel`, ali broji izgubljene pesme — korisnik to nije
     * tražio, pa mora da sazna. Tekuća se računa odmah, jer proces često ne
     * dočeka njen kraj; ako ipak uspe, `songEnded` je oduzme.
     */
    @Synchronized
    fun timeOut() {
        currentTimedOut = !cancelRequested   // već prekinuta po želji korisnika nije izgubljena
        lostToTimeout += queue.size + if (currentTimedOut) 1 else 0
        queue.clear()
        cancelRequested = true
    }

    /** Pesme ovog kruga koje je prekinuo istek vremena. */
    @Volatile var lostToTimeout = 0
        private set

    /** Istek je zatekao pesmu koja je još u toku; pesme posle nje su običan posao. */
    @Volatile var currentTimedOut = false
        private set

    @Synchronized
    fun songEnded(cancelled: Boolean) {
        if (currentTimedOut && !cancelled) lostToTimeout--
        currentTimedOut = false
    }

    @Synchronized
    fun endBatch() {
        lostToTimeout = 0
        currentTimedOut = false
        index = 0
        total = 0
    }

    /** UI je prikazao `Finished`; da se ne prijavi ponovo posle rotacije. */
    @Synchronized
    fun acknowledge() {
        if (state is State.Finished) publish(State.Idle)
    }

    val isWorking: Boolean get() = state is State.Working

    /**
     * Zahtev za prekid tekućeg razdvajanja (dugme u overlay-u ili u
     * notifikaciji). Radna nit ga proverava između faza i posle svakog
     * segmenta, pa prekid stiže za najviše jedan segment (~2 s na 8 Elite,
     * ~8 s na G99). Briše ga `next()`.
     */
    @Volatile
    var cancelRequested: Boolean = false
        private set

    @Synchronized
    fun requestCancel() {
        val current = state as? State.Working
        android.util.Log.i("MazutSeparator", "prekid zatražen (radi: ${current != null})")
        current ?: return
        cancelRequested = true
        queue.clear()   // prekida se ceo red, ne samo tekuća pesma
        // Nova vrednost stanja, da i overlay otvoren posle prekida iz
        // notifikacije odmah pokaže „Cancelling…".
        publish(current.copy(cancelling = true))
    }

    /**
     * Heš pesme koju je UI već sam otvorio posle razdvajanja.
     *
     * Stanje `Done` živi do kraja procesa, a Activity se pravi iznova (rotacija,
     * pritisak na memoriju) — bez ovoga bi svaki novi UI ponovo uskakao u plejer
     * i korisnik se ne bi mogao vratiti na listu.
     */
    @Volatile
    var autoOpenedDone: String? = null
}
