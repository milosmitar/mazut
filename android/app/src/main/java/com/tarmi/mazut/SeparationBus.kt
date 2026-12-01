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

        data class Working(val label: String, val stage: String, val fraction: Double) : State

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
     * Heš pesme koju je UI već sam otvorio posle razdvajanja.
     *
     * Stanje `Done` živi do kraja procesa, a Activity se pravi iznova (rotacija,
     * pritisak na memoriju) — bez ovoga bi svaki novi UI ponovo uskakao u plejer
     * i korisnik se ne bi mogao vratiti na listu.
     */
    @Volatile
    var autoOpenedDone: String? = null
}
