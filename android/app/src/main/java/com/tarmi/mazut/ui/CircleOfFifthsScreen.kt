package com.tarmi.mazut.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.learning.ChordLibrary
import com.tarmi.mazut.learning.ChordQuality
import com.tarmi.mazut.learning.KeyTheory
import com.tarmi.mazut.learning.prettyNote
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private const val OUTER_IN = 0.68f
private const val INNER_IN = 0.40f

/**
 * Kvintni krug — iOS `CircleOfFifthsView`: durski tonaliteti spolja, njihovi
 * paralelni molovi unutra. Izbor tonaliteta okrene ga na vrh i osvetli šest
 * akorda koji mu pripadaju; ispod su predznak, lestvica i akordi sa rimskim
 * brojevima, svaki sa kutijom kako se svira.
 */
@Composable
fun CircleOfFifthsScreen(onBack: () -> Unit) {
    var position by rememberSaveable { mutableStateOf(0) }
    var isMinor by rememberSaveable { mutableStateOf(false) }
    var shownChord by rememberSaveable { mutableStateOf<String?>(null) }
    var shownVersion by rememberSaveable { mutableStateOf(0) }
    // Sabira se, ne izvodi iz položaja: sa F na C je jedan korak u smeru kazaljke, ne jedanaest nazad.
    var rotationTarget by rememberSaveable { mutableStateOf(0f) }
    val rotation = remember { Animatable(rotationTarget) }
    val scope = rememberCoroutineScope()

    val root = (if (isMinor) KeyTheory.minors else KeyTheory.majors)[position]
    val scale = KeyTheory.scale(root, if (isMinor) KeyTheory.minorSteps else KeyTheory.majorSteps)
    val degrees = if (isMinor) KeyTheory.minorChords else KeyTheory.majorChords
    val chords = scale.zip(degrees)   // (osnova, stupanj)

    fun select(newPosition: Int, minor: Boolean) {
        var step = (newPosition - position + 12) % 12
        if (step > 6) step -= 12
        rotationTarget -= step * 30f
        position = newPosition
        isMinor = minor
        shownChord = null
        shownVersion = 0
        scope.launch { rotation.animateTo(rotationTarget, spring(dampingRatio = 0.8f, stiffness = 200f)) }
    }

    DrillScaffold("Circle of Fifths", onBack) {
        FifthsWheel(
            position, isMinor, rotation.value, ::select,
            Modifier.widthIn(max = 380.dp).fillMaxWidth().aspectRatio(1f).padding(top = 8.dp),
        )

        // Tonalitet
        val signature = KeyTheory.signature(position)
        val relative = if (isMinor) KeyTheory.majors[position] + " major" else KeyTheory.minors[position] + " minor"
        LearnCard {
            Text("${prettyNote(root)} ${if (isMinor) "minor" else "major"}",
                fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text("Relative ${if (isMinor) "major" else "minor"}: ${prettyNote(relative)}",
                fontSize = 15.sp, color = MazutSecondary)
            HorizontalDivider(color = MazutSeparator)
            KeyRow("Key signature",
                if (signature.isEmpty()) "no sharps or flats" else signature.joinToString(" ") { prettyNote(it) })
            KeyRow("Scale", scale.joinToString(" ") { prettyNote(it) })
        }

        // Akordi
        LearnCard {
            Text("Chords in this key", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            FixedGrid(chords, 4, spacing = 6.dp) { (note, degree) ->
                val name = note + degree.suffix
                val on = name == shownChord
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (on) MazutRed else ChipOff)
                        .clickable {
                            shownChord = if (on) null else name
                            shownVersion = 0
                        }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(degree.numeral, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        color = if (on) Color.White.copy(alpha = 0.8f) else MazutSecondary)
                    Text(prettyNote(name), fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                        color = Color.White, maxLines = 1)
                }
            }

            val pick = chords.firstOrNull { (note, d) -> note + d.suffix == shownChord }
            if (pick == null) {
                Text("Tap a chord to see how it is played.", fontSize = 12.sp, color = MazutSecondary)
            } else {
                val (note, degree) = pick
                val chord = degree.quality?.let { ChordLibrary.chord(note, it, degree.suffix) }
                if (chord != null && chord.shapes.isNotEmpty()) {
                    val shape = chord.shapes[shownVersion.coerceAtMost(chord.shapes.size - 1)]
                    if (chord.shapes.size > 1) {
                        ChordVersionPicker(chord.shapes.size, shownVersion) { shownVersion = it }
                    }
                    ChordDiagram(shape, chord::spelled, Modifier.widthIn(max = 260.dp).fillMaxWidth().height(240.dp))
                    Text(shape.caption, fontSize = 12.sp, color = MazutSecondary)
                } else {
                    Text(
                        "${prettyNote(note + degree.suffix)} is diminished — no shape for it in the chord library yet.",
                        fontSize = 12.sp, color = MazutSecondary, textAlign = TextAlign.Center,
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun KeyRow(title: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(title, fontSize = 15.sp, color = MazutSecondary)
        Spacer(Modifier.width(12.dp).weight(1f))
        Text(value, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White, textAlign = TextAlign.End)
    }
}

/**
 * Mesto akorda/tonaliteta na točku — iOS `WheelSpot`. Durovi su kvinta
 * (7 polutonova) jedan od drugog, a 7·7 ≡ 1 (mod 12), pa ×7 pretvara klasu tona
 * u mesto; mol stoji unutar svog paralelnog dura, tri polutona gore.
 */
data class WheelSpot(val index: Int, val minor: Boolean) {
    companion object {
        fun of(pitchClass: Int, minor: Boolean) =
            WheelSpot((((if (minor) pitchClass + 3 else pitchClass) * 7) % 12), minor)
    }
}

/**
 * Točak — iOS `FifthsWheel`. Okreće se tako da izabrani tonalitet stoji gore;
 * natpisi ostaju uspravni. Dodir se preračuna u (indeks, prsten) uz
 * oduzimanje trenutnog okreta. U plejeru (`ChordWheelSheet`) dobija i akord
 * koji svira (ispunjen) i sledeći (uokviren); tonalitet pesme je tada samo
 * obojen. `select` null = točak samo prikazuje.
 */
@Composable
internal fun FifthsWheel(
    position: Int,
    isMinor: Boolean,
    rotation: Float,
    select: ((Int, Boolean) -> Unit)?,
    modifier: Modifier,
    current: WheelSpot? = null,
    next: WheelSpot? = null,
) {
    val measurer = rememberMeasurer()
    val rotationNow by rememberUpdatedState(rotation)
    val selectNow by rememberUpdatedState(select)
    Canvas(
        modifier.pointerInput(select != null) {
            if (select == null) return@pointerInput
            detectTapGestures { p ->
                val c = Offset(size.width / 2f, size.height / 2f)
                val radius = min(size.width, size.height) / 2f
                val r = hypot(p.x - c.x, p.y - c.y) / radius
                if (r < INNER_IN || r > 1f) return@detectTapGestures
                val deg = Math.toDegrees(atan2((p.y - c.y).toDouble(), (p.x - c.x).toDouble())).toFloat()
                val i = (((deg + 90f - rotationNow) / 30f).roundToInt() % 12 + 12) % 12
                selectNow?.invoke(i, r < OUTER_IN)
            }
        }
    ) {
        val radius = min(size.width, size.height) / 2f
        val c = Offset(size.width / 2f, size.height / 2f)
        val border = Color.Black.copy(alpha = 0.35f)

        fun isLit(i: Int, minor: Boolean) =
            if (current != null) current == WheelSpot(i, minor) else i == position && minor == isMinor

        // Lit: akord koji svira, ili (bez njega) izabrani tonalitet; tonika
        // pored akorda koji svira je za stepen tamnija.
        fun fill(i: Int, minor: Boolean): Color {
            if (isLit(i, minor)) return MazutRed
            if (current != null && i == position && minor == isMinor) return MazutRed.copy(alpha = 0.55f)
            val distance = min((i - position + 12) % 12, (position - i + 12) % 12)
            return if (distance <= 1) MazutRed.copy(alpha = 0.32f) else Color.White.copy(alpha = 0.07f)
        }

        fun sector(i: Int, inner: Float, outer: Float): Path {
            val start = i * 30f - 90f - 15f + rotation
            return Path().apply {
                arcTo(Rect(c, radius * outer), start, 30f, forceMoveTo = true)
                arcTo(Rect(c, radius * inner), start + 30f, -30f, forceMoveTo = false)
                close()
            }
        }

        for (i in 0 until 12) {
            for (minor in listOf(false, true)) {
                val path = sector(i, if (minor) INNER_IN else OUTER_IN, if (minor) OUTER_IN else 1f)
                drawPath(path, fill(i, minor))
                drawPath(path, border, style = Stroke(1.dp.toPx()))
            }
        }
        next?.let { n ->
            val path = sector(n.index, if (n.minor) INNER_IN else OUTER_IN, if (n.minor) OUTER_IN else 1f)
            drawPath(path, MazutRed, style = Stroke(3.dp.toPx()))
        }
        for (i in 0 until 12) {
            for (minor in listOf(false, true)) {
                val mid = radius * (if (minor) (INNER_IN + OUTER_IN) / 2 else (OUTER_IN + 1f) / 2)
                val angle = Math.toRadians((i * 30f - 90f + rotation).toDouble())
                val p = Offset(c.x + mid * cos(angle).toFloat(), c.y + mid * sin(angle).toFloat())
                val names = if (minor) KeyTheory.minors else KeyTheory.majors
                val alternate = (if (minor) KeyTheory.minorAlternates else KeyTheory.majorAlternates)[i]
                val suffix = if (minor) "m" else ""
                val lit = isLit(i, minor)
                val color = if (lit) Color.White else Color.White.copy(alpha = 0.9f)
                val main = prettyNote(names[i]) + suffix
                if (alternate == null) {
                    centeredText(measurer, main, p, color, if (minor) 14.sp else 19.sp, FontWeight.Bold)
                } else {
                    val dy = 8.dp.toPx()
                    centeredText(measurer, main, p.copy(y = p.y - dy * 0.6f), color, if (minor) 14.sp else 19.sp, FontWeight.Bold)
                    centeredText(measurer, prettyNote(alternate) + suffix, p.copy(y = p.y + dy * 1.1f),
                        color.copy(alpha = 0.75f), 11.sp, FontWeight.Medium)
                }
            }
        }
        // Sredina: predznak.
        centeredText(measurer, KeyTheory.signatureLabel(position), c.copy(y = c.y - 9.dp.toPx()),
            Color.White, 22.sp, FontWeight.Bold)
        centeredText(measurer, "key signature", c.copy(y = c.y + 14.dp.toPx()), MazutSecondary, 11.sp)
    }
}
