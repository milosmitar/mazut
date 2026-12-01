package com.tarmi.mazut.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.learning.ScaleBuilder
import com.tarmi.mazut.learning.ScaleKind
import com.tarmi.mazut.learning.ScaleNote
import com.tarmi.mazut.learning.ScalePosition
import com.tarmi.mazut.learning.prettyNote
import kotlin.math.max
import kotlin.math.min

/**
 * Položaji skala — iOS `ScalesView`: izbor skale i tonaliteta, ceo vrat na
 * vrhu, pa svaki položaj na svom komadu vrata.
 */
@Composable
fun ScalesScreen(onBack: () -> Unit) {
    var kind by rememberSaveable { mutableStateOf(ScaleKind.MINOR_PENTATONIC) }
    var root by rememberSaveable { mutableStateOf(9) }   // A
    var showIntervals by rememberSaveable { mutableStateOf(false) }

    val positions = remember(kind, root) { ScaleBuilder.positions(root, kind) }
    val neck = remember(kind, root) { ScaleBuilder.wholeNeck(root, kind) }
    val rootName = prettyNote(ScaleKind.rootName(root, kind.isMajorFamily))

    DrillScaffold("Scales", onBack) {
        ChipRow {
            ScaleKind.entries.forEach { k -> Chip(k.label, k == kind) { kind = k } }
        }
        FixedGrid((0 until 12).toList(), 6, spacing = 6.dp) { pc ->
            Chip(prettyNote(ScaleKind.rootName(pc, kind.isMajorFamily)), pc == root,
                Modifier.fillMaxWidth(), fill = true) { root = pc }
        }
        Segmented(
            listOf(false, true), showIntervals, { showIntervals = it },
            Modifier.widthIn(max = 240.dp),
        ) { v, _ ->
            Text(if (v) "Intervals" else "Notes", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
        }

        ScaleCard("$rootName ${kind.label} · whole neck") {
            ScaleFretboard(neck, 0..ScaleBuilder.TOP_FRET, showIntervals, Modifier.fillMaxWidth().height(140.dp))
        }
        positions.forEach { p ->
            ScaleCard(title(p)) {
                ScaleFretboard(p.notes, window(p), showIntervals, Modifier.fillMaxWidth().height(150.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun ScaleCard(title: String, content: @Composable () -> Unit) {
    LearnCard(padding = 14.dp, horizontal = Alignment.Start) {
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
        content()
    }
}

private fun title(p: ScalePosition): String {
    val place = if (p.lowestFret == 0) "open – ${p.highestFret}" else "frets ${p.lowestFret}–${p.highestFret}"
    return "Position ${p.number} · $place"
}

/** Pragovi koje crtež položaja pokazuje: njegov raspon, bar pet širok, od sedla kad počinje nisko. */
private fun window(p: ScalePosition): IntRange {
    val low = if (p.lowestFret <= 1) 0 else p.lowestFret
    return low..max(p.highestFret, low + 4)
}

/**
 * Komad vrata kako ga tablatura čita — visoka E gore — sa notama skale kao
 * tačkama; osnova je crvena, plava nota (♭5) plava. iOS `ScaleFretboard`.
 */
@Composable
private fun ScaleFretboard(notes: List<ScaleNote>, frets: IntRange, showIntervals: Boolean, modifier: Modifier) {
    val measurer = rememberMeasurer()
    Canvas(modifier) {
        val numbers = 16.dp.toPx()
        val height = size.height - numbers
        val rowGap = height / 6
        val count = frets.last - frets.first + 1
        val columnWidth = size.width / count
        fun y(string: Int) = rowGap * (5 - string + 0.5f)
        fun x(fret: Int) = columnWidth * (fret - frets.first + 0.5f)
        val hasNut = frets.first == 0

        drawInlays(frets, ::x, height / 2, rowGap, 6.dp.toPx())

        // Pragovi na desnoj ivici kolone svakog praga; sedlo je desna ivica kolone prazne žice.
        for (fret in frets) {
            val fx = x(fret) + columnWidth / 2
            if (fx >= size.width - 0.5f) continue
            val isNut = hasNut && fret == 0
            drawLine(
                Color.White.copy(alpha = if (isNut) 0.75f else 0.25f),
                Offset(fx, y(5)), Offset(fx, y(0)),
                if (isNut) 3.dp.toPx() else 1.dp.toPx(),
            )
        }
        for (string in 0 until 6) {
            val startX = if (hasNut) x(0) + columnWidth / 2 else 0f
            drawLine(Color.White.copy(alpha = 0.35f), Offset(startX, y(string)), Offset(size.width, y(string)), 1.dp.toPx())
        }
        for (fret in frets) {
            if (fret > 0 && (fret == frets.first || fret in listOf(3, 5, 7, 9, 12, 15))) {
                centeredText(measurer, "$fret", Offset(x(fret), size.height - numbers / 2), MazutSecondary, 11.sp)
            }
        }

        val dot = min(rowGap * 0.9f, columnWidth * 0.8f)
        for (note in notes) {
            if (note.fret !in frets) continue
            val c = Offset(x(note.fret), y(note.string))
            val blue = note.interval == "♭5"
            val fill = if (note.isRoot) MazutRed else if (blue) BlueNote else Color(0xFFD9D9D9)
            drawCircle(fill, dot / 2, c)
            val label = if (showIntervals) note.interval else prettyNote(note.name)
            centeredText(measurer, label, c, if (note.isRoot || blue) Color.White else Color.Black,
                (dot * 0.45f).toSp(), FontWeight.Bold)
        }
    }
}
