package com.tarmi.mazut.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.tarmi.mazut.NoteSession
import com.tarmi.mazut.SongNote
import com.tarmi.mazut.SongNoteStore
import com.tarmi.mazut.TabInstrument
import com.tarmi.mazut.TabTechnique
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Beleške dodirom: unos na vratu, akord, tehnike, tekst, brisanje, i traka u liniji vremena. */
class SongNotesTest {
    @get:Rule val rule = createComposeRule()

    private lateinit var dir: File
    private var wentTo: SongNote? = null

    @Before fun open() {
        dir = File.createTempFile("song", "").apply { delete(); mkdirs() }
        NoteSession.open(listOf(File(dir, "drums.m4a")))
    }

    @After fun close() { NoteSession.close(); dir.deleteRecursively() }

    private fun panel(loop: Pair<Double, Double>? = null) = rule.setContent {
        MazutTheme {
            Box(Modifier.background(Color(0xFF1C1B1F))) {
                NotesPanel(null, loop, { 12.0 }, playing = false, onTogglePlay = {}, onGoTo = { wentTo = it })
            }
        }
    }

    private fun tap(description: String) =
        rule.onNodeWithContentDescription(description).performScrollTo().performClick()
    private fun tapText(text: String) = rule.onNodeWithText(text).performScrollTo().performClick()
    private fun saved() = SongNoteStore.load(dir).notes

    @Test fun wholeSongNoteWithChordAndTechniques() {
        panel()
        tapText("New note for the whole song")
        tap("D string 4, fret 2"); tap("D string 4, fret 4"); tap("Slide")
        tapText("Chord"); tap("G string 3, fret 4")
        tapText("On all strings"); rule.onNodeWithText("G string, fret 4").performClick()
        tap("Vibrato")
        rule.onNodeWithContentDescription("Vibrato").assertIsSelected()
        // Skinuta jedina nota akorda: sledeća ne sme u prethodni akord.
        tapText("Next"); tap("A string 5, fret 3"); tap("A string 5, fret 3"); tap("A string 5, fret 5")
        rule.onNodeWithText("Remarks", substring = true).performScrollTo().performTextInput("Main riff")
        rule.waitForIdle()

        val n = saved().single()
        assertNull(n.start)
        assertEquals("Main riff", n.text)
        assertEquals(listOf("2", "4/4", "5"), n.steps.map { s -> s.frets.joinToString("/") { "${it.fret}" } })
        assertEquals("/", n.linkSign(1, 2))
        assertEquals(listOf(TabTechnique.SLIDE), n.steps[1].frets[0].techniques)
        assertEquals(listOf(TabTechnique.VIBRATO), n.steps[1].frets[1].techniques)

        tap("Back to all notes")
        tapText("Main riff")
        tapText("Delete note"); rule.onNodeWithText("Delete").performClick()
        rule.waitForIdle()
        assertEquals(emptyList<SongNote>(), saved())
    }

    @Test fun editorOpensAtTheTopFromTheEndOfALongList() {
        repeat(12) {
            NoteSession.save(SongNote(start = it.toDouble(), instrument = TabInstrument.GUITAR, text = "note $it")
                .insert(5, 0, -1).note, dir)
        }
        panel()
        tapText("note 11")
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Back to all notes").assertIsDisplayed()
        rule.onNodeWithContentDescription("Start of the tab").assertIsDisplayed()
    }

    @Test fun loopNoteOpensItsPart() {
        panel(loop = 4.0 to 9.5)
        tapText("New note at 0:04.0 – 0:09.5")
        tap("E string 6, open")
        tap("Back to all notes")
        tapText("0:04.0 – 0:09.5")
        rule.waitForIdle()
        assertEquals(4.0, wentTo?.start); assertEquals(9.5, wentTo?.end)
    }

    @Test fun timelineLaneOpensTheNarrowestNote() {
        val long = SongNote(start = 10.0, end = 80.0, instrument = TabInstrument.GUITAR, text = "long")
        val short = SongNote(start = 40.0, end = 60.0, instrument = TabInstrument.GUITAR, text = "short")
        val whole = SongNote(instrument = TabInstrument.GUITAR, text = "whole")
        var opened: SongNote? = null
        var seeked: Double? = null
        rule.setContent {
            Box(Modifier.fillMaxWidth().testTag("timeline")) {
                SongTimeline(
                    songKey = "t", duration = 100.0, position = { 0.0 }, levels = null,
                    loopStart = null, loopEnd = null, loopEnabled = false,
                    onScrub = {}, onSeek = { seeked = it }, onLoopRegion = { _, _, _ -> }, onToggleLoop = {},
                    notes = listOf(whole, long, short), onOpenNote = { opened = it },
                )
            }
        }
        fun lane(at: Float) {
            rule.onNodeWithTag("timeline").performTouchInput { click(Offset(width * at, 56.dp.toPx())) }
            rule.waitForIdle()
        }
        lane(0.5f); assertEquals("short", opened?.text)
        lane(0.2f); assertEquals("long", opened?.text)
        assertNull(seeked)
        opened = null
        lane(0.95f); assertNull(opened); assertEquals(95.0, seeked!!, 1.0)
    }
}
