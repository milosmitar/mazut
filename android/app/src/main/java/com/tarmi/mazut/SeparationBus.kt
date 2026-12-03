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
        ) : State

        data class Done(
            val label: String,
            val files: List<File>,
            val fromCache: Boolean,
            val elapsedMs: Long,
        ) : State

        data class Failed(val label: String, val message: String) : State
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

    val isWorking: Boolean get() = state is State.Working

    /**
     * Zahtev za prekid tekućeg razdvajanja (dugme u overlay-u ili u
     * notifikaciji). Radna nit ga proverava između faza i posle svakog
     * segmenta, pa prekid stiže za najviše jedan segment (~2 s na 8 Elite,
     * ~8 s na G99). Servis ga briše na početku svakog posla.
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
        // Nova vrednost stanja, da i overlay otvoren posle prekida iz
        // notifikacije odmah pokaže „Cancelling…".
        publish(current.copy(cancelling = true))
    }

    fun clearCancel() {
        cancelRequested = false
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
