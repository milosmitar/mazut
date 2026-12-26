package com.tarmi.mazut

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Pravila tablature i `notes.json` — ista kao iOS `SongNote.swift`. */
class SongNoteTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tab(vararg frets: Int, string: Int = 2): SongNote {
        var n = SongNote(instrument = TabInstrument.GUITAR)
        frets.forEach { n = n.insert(it, string, n.steps.size - 1).note }
        return n
    }

    @Test fun insertsAfterCursorAndReplacesFirst() {
        val n = tab(5, 7, 8)
        assertEquals("5 6 7 8", n.insert(6, 2, 0).note.title)
        val del = n.delete(0)
        assertEquals(-1, del.cursor)
        assertEquals("3 7 8", del.note.insert(3, 2, del.cursor).note.title)
    }

    @Test fun chordEditing() {
        var e = tab(5, 7).toggle(4, 3, 1)
        assertEquals("5 7/4", e.note.title)
        // Ispravka praga čuva tehnike.
        e = e.note.toggleTechnique(TabTechnique.VIBRATO, 1, 3).toggle(6, 3, 1)
        assertEquals("5 7/6", e.note.title)
        assertTrue(e.note.has(TabTechnique.VIBRATO, 1, 3))
        assertFalse(e.note.has(TabTechnique.VIBRATO, 1, null))
        // Ispražnjena kolona nestaje (nije taktna crta).
        e = e.note.toggle(6, 3, 1).note.toggle(7, 2, 1)
        assertEquals(1, e.note.steps.size)
        assertEquals(0, e.cursor)
        // Na taktnoj crti počinje novu kolonu.
        val bar = e.note.insertBar(0)
        assertEquals(3, bar.note.toggle(9, 5, bar.cursor).note.steps.size)
    }

    @Test fun signsFollowThePreviousNote() {
        val n = tab(5, 7, 4)
        fun sign(t: TabTechnique, c: Int) = n.toggleTechnique(t, c, null).linkSign(c, 2)
        assertEquals("/", sign(TabTechnique.SLIDE, 1))
        assertEquals("\\", sign(TabTechnique.SLIDE, 2))
        assertEquals("h", sign(TabTechnique.LEGATO, 1))
        assertEquals("p", sign(TabTechnique.LEGATO, 2))
        assertEquals("/", sign(TabTechnique.SLIDE, 0))
        assertNull(n.linkSign(1, 2))
        val both = n.toggleTechnique(TabTechnique.BEND_FULL, 1, null).toggleTechnique(TabTechnique.BEND_HALF, 1, null)
        assertEquals(listOf(TabTechnique.BEND_HALF), both.steps[1].frets[0].techniques)
    }

    @Test fun storeRoundTripAndDeletedSong() {
        val notes = listOf(
            tab(5, 7).toggleTechnique(TabTechnique.SLIDE, 1, null).insertBar(1).note.copy(text = "a \"b\"\nc"),
            SongNote(start = 4.25, end = 9.5, instrument = TabInstrument.BASS, text = "x"),
        )
        assertTrue(SongNoteStore.save(tmp.root, notes))
        assertEquals(SongNoteStore.Loaded(notes), SongNoteStore.load(tmp.root))
        assertTrue(SongNoteStore.save(tmp.root, emptyList()))
        assertFalse(File(tmp.root, "notes.json").exists())
        val gone = File(tmp.root, "gone")
        assertFalse(SongNoteStore.save(gone, notes))
        assertFalse(gone.exists())
    }

    @Test fun unreadableNoteIsKeptAsideAndTheRestSurvive() {
        val raw = """[{"id":"A","text":"good","instrument":"guitar","start":4,"steps":[]},""" +
            """{"id":"B","text":"bad","instrument":"kazoo","steps":[]}]"""
        File(tmp.root, "notes.json").writeText(raw)
        val first = SongNoteStore.load(tmp.root)
        assertEquals(listOf("good"), first.notes.map { it.text })
        assertTrue(first.lostSome && first.writable)
        assertTrue(SongNoteStore.load(tmp.root).lostSome)           // dok korisnik ne potvrdi
        assertEquals(1, tmp.root.listFiles()!!.count { it.name.startsWith("notes-unreadable") })
        assertTrue(tmp.root.listFiles()!!.any { it.name.startsWith("notes-unreadable") && it.readText() == raw })
        SongNoteStore.acknowledgeLost(tmp.root)
        assertFalse(SongNoteStore.load(tmp.root).lostSome)
        assertTrue(tmp.root.listFiles()!!.any { it.name.startsWith("notes-kept") && it.readText() == raw })
    }

    /** Žica koju instrument nema: ne sme da prođe, ekran po njoj indeksira. */
    @Test fun noteOnMissingStringIsUnreadable() {
        File(tmp.root, "notes.json").writeText(
            """[{"id":"A","text":"","instrument":"bass","steps":[{"frets":[{"fret":1,"string":5}]}]}]""")
        val l = SongNoteStore.load(tmp.root)
        assertTrue(l.notes.isEmpty() && l.lostSome)
    }

    /** Traženje iza B isključuje petlju; ispred B je ostavlja. */
    @Test fun seekPastLoopEndLeavesTheLoop() {
        val p = StemPlayer {}
        // Trajanje inače dolazi iz otvorenih stemova.
        StemPlayer::class.java.getDeclaredField("durationSeconds").apply { isAccessible = true }.setDouble(p, 100.0)
        p.setLoopRegion(10.0, 20.0, true)
        p.seekOutOfLoop(5.0); assertTrue(p.loopEnabled)
        p.seekOutOfLoop(65.0); assertFalse(p.loopEnabled)
        assertTrue(p.hasLoopRegion)
    }

    /** Fajl napisan iOS aplikacijom (sve tehnike). */
    @Test fun readsIosFile() {
        val keys = TabTechnique.entries.map { it.key }
        val frets = keys.joinToString(",") { """{"frets":[{"techniques":["$it"],"fret":7,"string":2}]}""" }
        File(tmp.root, "notes.json").writeText(
            """[{"end":10.23613000755858,"id":"8A7345D0-A61E-4B31-AD85-40BF0B5F96D5","text":"Main riff",""" +
                """"instrument":"guitar","start":4.116704459561603,"steps":[{"frets":[]},$frets]}]""")
        val n = SongNoteStore.load(tmp.root).notes.single()
        assertEquals(10.23613000755858, n.end!!, 0.0)
        assertTrue(n.steps[0].isBar)
        assertEquals(TabTechnique.entries.toList(), n.steps.drop(1).map { it.frets[0].techniques.single() })
    }
}
