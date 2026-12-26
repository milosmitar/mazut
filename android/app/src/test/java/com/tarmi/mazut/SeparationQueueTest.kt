package com.tarmi.mazut

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Red čekanja u `SeparationBus` i spisak demo pesama. */
class SeparationQueueTest {

    private fun job(name: String) = SeparationBus.Job(AudioSource.FromFile(File(name)))
    private fun working() = SeparationBus.State.Working("a", "separating", 0.5)

    @After fun clean() {
        while (SeparationBus.next() != null) { /* isprazni */ }
        SeparationBus.endBatch()
        SeparationBus.publish(SeparationBus.State.Idle)
    }

    @Test fun `pesme idu redom, dodate usput produzavaju krug`() {
        SeparationBus.enqueue(listOf(job("1"), job("2")))
        assertEquals("1", SeparationBus.next()!!.source.label)
        SeparationBus.enqueue(listOf(job("3")))
        assertEquals(1, SeparationBus.index)
        assertEquals(3, SeparationBus.total)
        assertEquals("2", SeparationBus.next()!!.source.label)
        assertEquals("3", SeparationBus.next()!!.source.label)
        assertNull(SeparationBus.next())
    }

    @Test fun `prekid prazni red, ali ne ono sto stigne posle njega`() {
        SeparationBus.enqueue(listOf(job("1"), job("2")))
        SeparationBus.next()
        SeparationBus.publish(working())
        SeparationBus.requestCancel()
        assertTrue(SeparationBus.cancelRequested)
        SeparationBus.enqueue(listOf(job("3")))
        assertEquals("3", SeparationBus.next()!!.source.label)
        assertFalse(SeparationBus.cancelRequested)
        assertNull(SeparationBus.next())
    }

    @Test fun `ishod reda se prijavi jednom`() {
        SeparationBus.publish(SeparationBus.State.Finished(2, listOf("x")))
        SeparationBus.acknowledge()
        assertEquals(SeparationBus.State.Idle, SeparationBus.state)
    }

    @Test fun `istek vremena prazni red i pamti koliko je ostalo`() {
        SeparationBus.enqueue(listOf(job("1"), job("2"), job("3")))
        SeparationBus.next()
        SeparationBus.timeOut()
        assertTrue(SeparationBus.cancelRequested)
        assertEquals(3, SeparationBus.lostToTimeout)
        SeparationBus.songEnded(cancelled = false)   // tekuca je ipak stigla do kraja
        assertEquals(2, SeparationBus.lostToTimeout)
        assertNull(SeparationBus.next())
        SeparationBus.endBatch()
        assertEquals(0, SeparationBus.lostToTimeout)
    }

    @Test fun `pesma dodata posle isteka ne skriva prekinutu`() {
        SeparationBus.enqueue(listOf(job("1")))
        SeparationBus.next()
        SeparationBus.timeOut()
        SeparationBus.enqueue(listOf(job("2")))
        SeparationBus.songEnded(cancelled = true)
        assertEquals("2", SeparationBus.next()!!.source.label)
        assertFalse(SeparationBus.currentTimedOut)
        SeparationBus.songEnded(cancelled = false)
        assertEquals(1, SeparationBus.lostToTimeout)
    }

    @Test fun `istek posle prekida koji je trazio korisnik ne prijavljuje nista`() {
        SeparationBus.enqueue(listOf(job("1"), job("2")))
        SeparationBus.next()
        SeparationBus.publish(working())
        SeparationBus.requestCancel()
        SeparationBus.timeOut()
        SeparationBus.songEnded(cancelled = true)
        assertEquals(0, SeparationBus.lostToTimeout)
    }

    @Test fun `centralni kanal zavrsi u oba, a surround na svojoj strani`() {
        val g = 0.7071f
        val d = Downmix(6)   // FL FR FC LFE BL BR
        assertArrayEquals(floatArrayOf(1f, 0f, g, 0f, g, 0f), d.left, 1e-3f)
        assertArrayEquals(floatArrayOf(0f, 1f, g, 0f, 0f, g), d.right, 1e-3f)
        // Maska 5.1 sa bocnim umesto zadnjih; pogresna maska se ignorise.
        assertArrayEquals(d.left, Downmix(6, 0x4 or 0x8 or 0x10 or 0x20 or 0x800 or 0x1000).left, 0f)
        assertArrayEquals(d.left, Downmix(6, 0x4 or 0x8).left, 0f)
        assertArrayEquals(floatArrayOf(1f, 0f, g, 0f), Downmix(4, 0x4 or 0x8 or 0x10 or 0x20).left, 1e-3f)
    }

    @Test fun `svaka demo pesma ima svih sest stemova`() {
        val dir = File("../../Mazut/Demo")
        val songs = DemoSongs.parse(File(dir, "demo-songs.json").readText())
        assertTrue(songs.isNotEmpty())
        for (s in songs) {
            assertEquals(64, s.id.length)
            // Ispisano, ne `NativeSeparator.STEM_NAMES`: ta klasa učitava .so, kog na JVM-u nema.
            for (stem in listOf("drums", "bass", "other", "vocals", "guitar", "piano")) {
                // Kraće od ovoga je LFS pokazivač, ne zvuk.
                assertTrue("${s.slug} $stem", File(dir, "demo-${s.slug}-$stem.m4a").length() > 100_000)
            }
        }
    }
}
