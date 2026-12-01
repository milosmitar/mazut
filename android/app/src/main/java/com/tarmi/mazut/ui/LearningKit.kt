package com.tarmi.mazut.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.learning.ChordShape
import com.tarmi.mazut.learning.prettyNote
import kotlin.math.min

/**
 * Delovi koje dele vežbe u tabu Learning (Chords, Circle of Fifths, Scales,
 * Find the Note) — Android parnjaci iOS čipova, kartica, `ChordVersionPicker`,
 * `ChordDiagram` i `FretboardDrawing`.
 */

/** iOS `Color.primary.opacity(0.08)` — podloga neizabranog dugmeta. */
val ChipOff = Color.White.copy(alpha = 0.08f)
/** iOS `Color.primary.opacity(0.05)` — podloga kartice. */
val CardFill = Color.White.copy(alpha = 0.05f)
val SolvedGreen = Color(0xFF30D158)
val WrongOrange = Color(0xFFFF9F0A)
val BlueNote = Color(0xFF0A84FF)

/** Ekran vežbe: inline zaglavlje i sadržaj koji se skroluje. */
@Composable
fun DrillScaffold(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        SubHeader(title, onBack)
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(top = 12.dp, bottom = 12.dp + LocalBottomInset.current),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/** Kapsula koja se bira — iOS čip (vrsta akorda, skala, tonalitet). */
@Composable
fun Chip(text: String, on: Boolean, modifier: Modifier = Modifier, fill: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier
            .clip(CircleShape)
            .background(if (on) MazutRed else ChipOff)
            .clickable(onClick = onClick)
            .padding(horizontal = if (fill) 0.dp else 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
            color = if (on) Color.White else Color.White.copy(alpha = 0.9f), maxLines = 1,
        )
    }
}

/** Vodoravni red čipova koji se skroluje. */
@Composable
fun ChipRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/** Mreža sa fiksnim brojem kolona jednake širine (iOS `LazyVGrid` sa `.flexible`). */
@Composable
fun <T> FixedGrid(
    items: List<T>,
    columns: Int,
    spacing: Dp = 8.dp,
    cell: @Composable (T) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
        items.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(spacing)) {
                row.forEach { Box(Modifier.weight(1f)) { cell(it) } }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** Zaobljena kartica — iOS `.background(Color.primary.opacity(0.05), in: RoundedRectangle(16))`. */
@Composable
fun LearnCard(
    modifier: Modifier = Modifier,
    padding: Dp = 16.dp,
    horizontal: Alignment.Horizontal = Alignment.CenterHorizontally,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .background(CardFill, RoundedCornerShape(16.dp))
            .padding(padding),
        horizontalAlignment = horizontal,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

/** v1, v2, … za verzije akorda, redom uz vrat — iOS `ChordVersionPicker`. */
@Composable
fun ChordVersionPicker(count: Int, selection: Int, onSelect: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(count) { i ->
            val on = i == selection
            Box(
                Modifier
                    .widthIn(min = 40.dp)
                    .clip(CircleShape)
                    .background(if (on) MazutRed else ChipOff)
                    .clickable { onSelect(i) }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("v${i + 1}", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            }
        }
    }
}

/** Tekst centriran na tački — `drawText` sam crta od gornjeg levog ugla. */
fun DrawScope.centeredText(
    measurer: TextMeasurer,
    text: String,
    center: Offset,
    color: Color,
    size: TextUnit,
    weight: FontWeight = FontWeight.Normal,
) {
    if (text.isEmpty()) return
    val layout = measurer.measure(text, TextStyle(color = color, fontSize = size, fontWeight = weight, textAlign = TextAlign.Center))
    drawText(layout, topLeft = Offset(center.x - layout.size.width / 2f, center.y - layout.size.height / 2f))
}

/**
 * Kutija akorda — iOS `ChordDiagram`: žice uspravno, duboka E levo, sedlo
 * gore. Prsti klize na novo mesto kad se akord promeni (iOS to dobija od
 * pozicioniranih view-ova; ovde svaki položaj ima svoju animaciju).
 */
@Composable
fun ChordDiagram(shape: ChordShape, noteName: (Int) -> String, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val base = shape.baseFret
    val barre = shape.barre
    val spec = spring<Float>(dampingRatio = 0.8f, stiffness = 300f)

    // Položaj (u pragovima od vrha crteža) i vidljivost svake tačke.
    val dotRow = (0 until 6).map { s ->
        val f = shape.frets[s]
        animateFloatAsState(if (f > 0) (f - base + 0.5f) else 0.5f, spec, label = "row$s")
    }
    val dotAlpha = (0 until 6).map { s ->
        val f = shape.frets[s]
        val underBarre = barre != null && shape.fingers[s] == barre.finger && f == barre.fret
        animateFloatAsState(if (f > 0 && !underBarre) 1f else 0f, spec, label = "alpha$s")
    }
    val barreRow by animateFloatAsState(barre?.let { it.fret - base + 0.5f } ?: 0.5f, spec, label = "barreRow")
    val barreFrom by animateFloatAsState(barre?.from?.toFloat() ?: 0f, spec, label = "barreFrom")
    val barreTo by animateFloatAsState(barre?.to?.toFloat() ?: 5f, spec, label = "barreTo")
    val barreAlpha by animateFloatAsState(if (barre != null) 1f else 0f, spec, label = "barreAlpha")

    Canvas(modifier) {
        val top = 30.dp.toPx()
        val bottom = 26.dp.toPx()
        val side = 34.dp.toPx()
        val width = size.width - side * 2
        val height = size.height - top - bottom
        val stringGap = width / 5
        val fretGap = height / ChordShape.FRETS_SHOWN
        val dot = min(stringGap, fretGap) * 0.7f
        fun x(s: Float) = side + stringGap * s
        fun lineY(row: Int) = top + fretGap * row
        val grid = Color.White.copy(alpha = 0.45f)
        val stroke = 1.5.dp.toPx()

        for (s in 0 until 6) drawLine(grid, Offset(x(s.toFloat()), lineY(0)), Offset(x(s.toFloat()), lineY(ChordShape.FRETS_SHOWN)), stroke)
        for (r in 0..ChordShape.FRETS_SHOWN) drawLine(grid, Offset(x(0f), lineY(r)), Offset(x(5f), lineY(r)), stroke)

        if (base == 1) {
            val h = 6.dp.toPx()
            drawRoundRect(
                Color.White.copy(alpha = 0.85f), Offset(side - 2.dp.toPx(), lineY(0) - h / 2),
                Size(width + 4.dp.toPx(), h), CornerRadius(h / 2),
            )
        } else {
            centeredText(measurer, "${base}fr", Offset(side / 2 - 2.dp.toPx(), top + fretGap * 0.5f),
                MazutSecondary, 12.sp, FontWeight.Bold)
        }

        if (barreAlpha > 0.01f) {
            val y = top + fretGap * barreRow
            val left = x(barreFrom) - dot / 2
            val right = x(barreTo) + dot / 2
            drawRoundRect(MazutRed.copy(alpha = barreAlpha), Offset(left, y - dot / 2), Size(right - left, dot), CornerRadius(dot / 2))
            barre?.let {
                centeredText(measurer, "${it.finger}", Offset((left + right) / 2, y),
                    Color.White.copy(alpha = barreAlpha), (dot * 0.5f).toSp(), FontWeight.Bold)
            }
        }

        for (s in 0 until 6) {
            val f = shape.frets[s]
            centeredText(measurer, if (f < 0) "×" else if (f == 0) "○" else "",
                Offset(x(s.toFloat()), top / 2 - 2.dp.toPx()), MazutSecondary, 17.sp, FontWeight.SemiBold)

            val a = dotAlpha[s].value
            if (a > 0.01f) {
                val c = Offset(x(s.toFloat()), top + fretGap * dotRow[s].value)
                drawCircle(MazutRed.copy(alpha = a), radius = dot / 2 * (0.6f + 0.4f * a), center = c)
                val finger = shape.fingers[s]
                if (finger > 0) centeredText(measurer, "$finger", c, Color.White.copy(alpha = a), (dot * 0.5f).toSp(), FontWeight.Bold)
            }

            centeredText(measurer, shape.midiNotes[s]?.let { prettyNote(noteName(it)) } ?: "",
                Offset(x(s.toFloat()), size.height - bottom / 2), MazutSecondary, 12.sp, FontWeight.Medium)
        }
    }
}

/** Pragovi sa jednom tačkom na vratu; 12. ima dve — iOS `FretboardDrawing`. */
private val SINGLE_INLAYS = listOf(3, 5, 7, 9, 15)

fun DrawScope.drawInlays(frets: IntRange, x: (Int) -> Float, centerY: Float, rowGap: Float, diameter: Float) {
    val color = Color.White.copy(alpha = 0.15f)
    for (f in SINGLE_INLAYS) if (f in frets) drawCircle(color, diameter / 2, Offset(x(f), centerY))
    if (12 in frets) {
        drawCircle(color, diameter / 2, Offset(x(12), centerY - rowGap))
        drawCircle(color, diameter / 2, Offset(x(12), centerY + rowGap))
    }
}

/** Za ekrane koji crtaju tekst na Canvasu. */
@Composable
fun rememberMeasurer(): TextMeasurer = rememberTextMeasurer()
