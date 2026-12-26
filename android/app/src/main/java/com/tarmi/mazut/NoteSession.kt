package com.tarmi.mazut

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File

/**
 * Beleške **otvorene** pesme — iOS `SongNotebook`. Na nivou procesa, kao
 * `ChordSession`. Svaka izmena se upisuje odmah, pa zatvaranje prozora, rotacija
 * ili prelazak na sledeću pesmu ne gube ništa.
 */
object NoteSession {
    /** Prvo beleške za celu pesmu, pa po mestu u pesmi. */
    var notes by mutableStateOf<List<SongNote>>(emptyList())
        private set
    var saveFailed by mutableStateOf(false)
        private set
    /** Neke beleške nisu mogle da se pročitaju (vidi `SongNoteStore.load`). */
    var lostSome by mutableStateOf(false)
        private set

    /** Folder otvorene pesme — ide uz izmenu, da se ne upiše u pogrešnu pesmu. */
    var songDir: File? = null
        private set
    private var writable = true

    /** adb `--es songnotes list|edit`: otvori prozor sa beleškama (dodir se sa adb-a ne može). */
    var devSheet by mutableStateOf<String?>(null)

    fun open(stems: List<File>) = show(stems.firstOrNull()?.parentFile)

    fun close() = show(null)

    private fun show(dir: File?) {
        val loaded = dir?.let(SongNoteStore::load) ?: SongNoteStore.Loaded()
        songDir = dir
        notes = loaded.notes
        lostSome = loaded.lostSome
        writable = loaded.writable
        saveFailed = false
    }

    /** Dodaj ili zameni; prazna otpada. Odbija se ako je plejer prešao na drugu pesmu. */
    fun save(note: SongNote, forDir: File?) {
        val new = notes.filter { it.id != note.id } + (if (note.isEmpty) emptyList() else listOf(note))
        write(new.sortedWith(compareBy({ it.start ?: -1.0 }, { it.end ?: 0.0 })), forDir)
    }

    /** Korisnik je pročitao upozorenje o nečitljivim beleškama. */
    fun acknowledgeLost() {
        lostSome = false
        songDir?.let(SongNoteStore::acknowledgeLost)
    }

    fun delete(note: SongNote, forDir: File?) = write(notes.filter { it.id != note.id }, forDir)

    private fun write(new: List<SongNote>, forDir: File?) {
        val dir = songDir ?: return
        if (forDir != dir || new == notes) return
        notes = new
        saveFailed = !(writable && SongNoteStore.save(dir, new))
    }
}
