package com.tarmi.mazut.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.learning.Chord
import com.tarmi.mazut.learning.ChordLibrary
import com.tarmi.mazut.learning.ChordQuality
import com.tarmi.mazut.learning.prettyNote

/**
 * Akordi — iOS `ChordsView`: izbor vrste, mreža akorda, pa kutija sa prstima,
 * barréom, praznim/prigušenim žicama i notom svake žice.
 */
@Composable
fun ChordsScreen(onBack: () -> Unit) {
    var quality by rememberSaveable { mutableStateOf(ChordQuality.MAJOR) }
    var selectedName by rememberSaveable { mutableStateOf(ChordLibrary.all[0].name) }
    var shapeIndex by rememberSaveable { mutableStateOf(0) }

    val selected = ChordLibrary.all.firstOrNull { it.name == selectedName } ?: ChordLibrary.all[0]
    val shape = selected.shapes[shapeIndex.coerceAtMost(selected.shapes.size - 1)]

    fun select(chord: Chord) {
        selectedName = chord.name
        shapeIndex = 0
    }

    DrillScaffold("Chords", onBack) {
        ChipRow {
            ChordQuality.entries.forEach { q ->
                Chip(q.label, q == quality) {
                    // Osnova ostaje gde može: Em → 7 daje E7, pa se na crtežu pomeri samo jedan prst.
                    quality = q
                    val chords = ChordLibrary.chords(q)
                    (chords.firstOrNull { it.root == selected.root } ?: chords.firstOrNull())?.let(::select)
                }
            }
        }

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // iOS `.adaptive(minimum: 64)` sa razmakom 8.
            val columns = ((maxWidth.value + 8) / 72).toInt().coerceAtLeast(3)
            FixedGrid(ChordLibrary.chords(quality), columns) { chord ->
                val on = chord.name == selected.name
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (on) MazutRed else ChipOff)
                        .clickable { select(chord) }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(chord.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
                }
            }
        }

        LearnCard(padding = 18.dp) {
            Text(selected.name, fontSize = 44.sp, fontWeight = FontWeight.Bold, color = Color.White)
            if (selected.shapes.size > 1) {
                ChordVersionPicker(selected.shapes.size, shapeIndex) { shapeIndex = it }
            }
            Text(shape.caption, fontSize = 12.sp, color = MazutSecondary)
            ChordDiagram(
                shape, selected::spelled,
                Modifier.widthIn(max = 300.dp).fillMaxWidth().height(280.dp),
            )
            Text(
                selected.tones.joinToString(" · ") { prettyNote(it.second) },
                fontSize = 15.sp, fontWeight = FontWeight.Medium, color = MazutSecondary,
            )
        }
        Spacer(Modifier.height(4.dp))
    }
}
