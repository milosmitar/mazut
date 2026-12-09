package com.tarmi.mazut.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/**
 * Pokreti na liniji vremena (iOS `SongTimelineView`): lenjir pravi, pomera i
 * menja petlju, dodir unutar nje je pali/gasi, talasna forma traži. Stanje
 * petlje drži test, kao plejer: povratni pozivi ga menjaju isto kao
 * `StemPlayer.setLoopRegion` / `enableLoop`.
 *
 * Pesma je 100 s, pa je udeo širine = sekunde / 100.
 */
class SongTimelineTest {

    @get:Rule val rule = createComposeRule()

    private var a by mutableStateOf<Double?>(null)
    private var b by mutableStateOf<Double?>(null)
    private var on by mutableStateOf(false)
    private var seekedTo: Double? = null
    private var commits = 0

    private fun show() = rule.setContent {
        Box(Modifier.fillMaxWidth().testTag("timeline")) {
            SongTimeline(
                songKey = "test",
                duration = 100.0,
                position = { 0.0 },
                levels = null,
                loopStart = a,
                loopEnd = b,
                loopEnabled = on,
                onScrub = {},
                onSeek = { seekedTo = it },
                onLoopRegion = { s, e, en ->
                    if (e - s >= 0.5) { a = s; b = e; on = en }
                    commits++
                },
                onToggleLoop = { on = !on },
            )
        }
    }

    /** Prevlačenje po lenjiru (gornjih 24 dp) od udela `from` do `to` širine. */
    private fun rulerSwipe(from: Float, to: Float) =
        rule.onNodeWithTag("timeline").performTouchInput {
            val y = 10.dp.toPx()
            swipe(Offset(width * from, y), Offset(width * to, y), durationMillis = 300)
        }

    private fun rulerTap(at: Float) =
        rule.onNodeWithTag("timeline").performTouchInput { click(Offset(width * at, 10.dp.toPx())) }

    private fun near(expected: Double, actual: Double?) {
        assertNotNull(actual)
        assert(abs(expected - actual!!) < 1.0) { "očekivano ~$expected, dobijeno $actual" }
    }

    @Test fun rulerCreatesMovesResizesAndToggles() {
        show()

        rulerSwipe(0.20f, 0.50f)                 // nova petlja, uključena
        rule.waitForIdle()
        near(20.0, a); near(50.0, b); assertEquals(true, on)

        rulerSwipe(0.35f, 0.45f)                 // sredina → pomera celu
        rule.waitForIdle()
        near(30.0, a); near(60.0, b); assertEquals(true, on)

        rulerSwipe(0.60f, 0.80f)                 // ivica B
        rule.waitForIdle()
        near(30.0, a); near(80.0, b)

        rulerSwipe(0.30f, 0.10f)                 // ivica A
        rule.waitForIdle()
        near(10.0, a); near(80.0, b)

        rulerTap(0.45f)                          // dodir unutar → isključi
        rule.waitForIdle()
        assertEquals(false, on)

        rulerSwipe(0.40f, 0.50f)                 // pomeranje ne pali isključenu
        rule.waitForIdle()
        near(20.0, a); near(90.0, b); assertEquals(false, on)

        val before = commits
        rulerTap(0.95f)                          // dodir po praznom: ništa
        rule.waitForIdle()
        assertEquals(before, commits); assertEquals(false, on)
        assertNull(seekedTo)                     // lenjir nikad ne traži
    }

    @Test fun waveformTapSeeks() {
        show()
        rule.onNodeWithTag("timeline").performTouchInput {
            click(Offset(width * 0.70f, (24 + 36).dp.toPx()))
        }
        rule.waitForIdle()
        near(70.0, seekedTo)
        assertNull(a)                            // talasna forma ne pravi petlju
    }

    @Test fun waveformDragScrubsWithoutLoop() {
        show()
        rule.onNodeWithTag("timeline").performTouchInput {
            val y = (24 + 36).dp.toPx()
            swipe(Offset(width * 0.20f, y), Offset(width * 0.60f, y), durationMillis = 300)
        }
        rule.waitForIdle()
        near(60.0, seekedTo)
        assertNull(a)
    }

    /**
     * Zum dva prsta oko sredine, 4× (100 s → 25 s, prikaz 37.5–62.5 s): dodir na
     * 70 % širine traži unutar prikaza (~55 s), ne 70 s cele pesme. Glava je na
     * 0 s, van prikaza, pa praćenje ne pomera prikaz pre dodira.
     */
    @Test fun pinchZoomsAndTapSeeksInsideView() {
        show()
        rule.onNodeWithTag("timeline").performTouchInput {
            val y = (24 + 36).dp.toPx()
            val c = width * 0.5f
            val d0 = width * 0.05f
            val d1 = width * 0.20f
            // pinch(start0, end0, start1, end1): svaki prst od svog početka do svog kraja.
            pinch(Offset(c - d0, y), Offset(c - d1, y), Offset(c + d0, y), Offset(c + d1, y),
                durationMillis = 400)
        }
        rule.waitForIdle()
        assertNull(seekedTo)                     // zum ne traži
        rule.onNodeWithTag("timeline").performTouchInput {
            click(Offset(width * 0.70f, (24 + 36).dp.toPx()))
        }
        rule.waitForIdle()
        near(55.0, seekedTo)
    }
}
