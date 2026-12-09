package com.tarmi.mazut.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.ChordTrack
import com.tarmi.mazut.R

/** Pre promene na sledeći akord se on oboji crveno — iOS `ChordWheelSheet.warnAhead`. */
private const val WARN_AHEAD = 1.0

/** Akord sad i sledeći, i tonalitet — za čitač ekrana (iOS `accessibilityText`). */
internal fun chordAccessibilityText(
    track: ChordTrack, current: ChordTrack.Segment?, next: ChordTrack.Segment?,
): String {
    var text = "Chord " + (current?.let(track::nameOf) ?: "none")
    if (current?.edited == true) text += ", corrected"
    if (next != null) text += ", next " + track.nameOf(next)
    return text + ", key " + track.keyName
}

/**
 * Krug kvinti iz plejera — iOS `ChordWheelSheet`: okrenut na tonalitet pesme
 * (njegovih šest akorda obojeno), akord koji svira ispunjen, sledeći uokviren.
 * Dodir na ime akorda gore levo otvara ispravku za odsečak koji je svirao u
 * tom trenutku.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChordWheelSheet(
    track: ChordTrack,
    position: () -> Double,
    playing: Boolean,
    onTogglePlay: () -> Unit,
    onEdit: (ChordTrack.Segment) -> Unit,
    onDismiss: () -> Unit,
) {
    // Položaj se osvežava sam (sheet je poseban prozor, a roditelj ga ne crta svaki frejm).
    var t by remember { mutableDoubleStateOf(position()) }
    LaunchedEffect(Unit) {
        while (true) { t = position(); kotlinx.coroutines.delay(100) }
    }
    val (current, next) = track.nowAndNext(t)
    val soon = next != null && next.start - t <= WARN_AHEAD
    val key = WheelSpot.of(track.key % 12, track.key >= 12)
    fun spot(s: ChordTrack.Segment?) = s?.root?.let { WheelSpot.of(it, s.minor) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // Odmah ceo: dopola bi krug (ili dugmad) ostao odsečen.
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color(0xFF1C1B1F),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier
                        .weight(1f)
                        .semantics(mergeDescendants = true) {
                            contentDescription = chordAccessibilityText(track, current, next)
                            if (current != null) onClick("Correct the chord") { onEdit(current); true }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = current != null) { current?.let(onEdit) }
                            .padding(end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            current?.let(track::nameOf) ?: "N.C.",
                            fontSize = 40.sp, fontWeight = FontWeight.Bold,
                            color = if (current?.root == null) MazutSecondary else Color.White,
                        )
                        // Kaže „dodirni da ispraviš“; crvena kad je akord već ispravljen.
                        Icon(
                            painterResource(R.drawable.ic_pencil), contentDescription = null,
                            tint = if (current?.edited == true) MazutRed else MazutSecondary,
                            modifier = Modifier.padding(start = 4.dp).size(16.dp),
                        )
                    }
                    if (next != null) {
                        Text("→", fontSize = 18.sp, color = MazutSecondary, modifier = Modifier.padding(horizontal = 10.dp))
                        Text(
                            track.nameOf(next), fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                            color = if (soon) MazutRed else MazutSecondary,
                        )
                    }
                }
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(MazutRed)
                        .clickable(onClick = onTogglePlay)
                        .semantics { contentDescription = if (playing) "Pause" else "Play" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                        contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            FifthsWheel(
                position = key.index, isMinor = key.minor, rotation = -key.index * 30f,
                select = null,
                modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth().aspectRatio(1f),
                current = spot(current), next = spot(next),
            )
            Spacer(Modifier.height(8.dp))
            Text("Key of ${track.keyName} — its chords are tinted", fontSize = 12.sp, color = MazutSecondary)
        }
    }
}

/**
 * Ispravka jednog akorda — iOS `ChordEditSheet`: koren, dur/mol ili bez
 * akorda, za ovaj odsečak ili za svaki u pesmi sa istim akordom.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChordEditSheet(
    track: ChordTrack,
    segment: ChordTrack.Segment,
    onSave: (root: Int?, minor: Boolean, everywhere: Boolean) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    var root by remember(segment) { mutableStateOf(segment.root) }
    var minor by remember(segment) { mutableStateOf(segment.minor) }
    var everywhere by remember(segment) { mutableStateOf(false) }
    val choice = ChordTrack.Segment(segment.start, segment.end, root, minor)
    // „Promeni sve“: ovaj i svaki drugi *prepoznat* odsečak sa istim akordom.
    val sameCount = 1 + track.chords.count {
        it.sameChord(segment) && it.edited != true && it.start != segment.start
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // Odmah ceo: dopola bi krug (ili dugmad) ostao odsečen.
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color(0xFF1C1B1F),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss) { Text("Cancel", color = MazutRed) }
                Text(
                    "Correct chord at ${clock(segment.start)}",
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                    modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                TextButton(
                    onClick = { onSave(root, minor, everywhere); onDismiss() },
                    enabled = !choice.sameChord(segment),
                ) { Text("Save", fontWeight = FontWeight.SemiBold, color = if (!choice.sameChord(segment)) MazutRed else MazutTertiary) }
            }
            Text(
                track.nameOf(choice), fontSize = 44.sp, fontWeight = FontWeight.Bold,
                color = if (root == null) MazutSecondary else Color.White,
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (rowStart in listOf(0, 6)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (pc in rowStart until rowStart + 6) {
                            val on = root == pc
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (on) MazutRed else Color.White.copy(alpha = 0.08f))
                                    .clickable { root = pc },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(track.rootName(pc), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            }
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Segmented(
                    options = listOf(false, true), selected = minor, onSelect = { minor = it },
                    modifier = Modifier.weight(1f), enabled = root != null,
                ) { m, _ ->
                    Text(if (m) "Minor" else "Major", fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        color = if (root != null) Color.White else MazutTertiary)
                }
                OutlinedButton(onClick = { root = null }) {
                    Text("No chord", color = if (root == null) MazutRed else MazutSecondary)
                }
            }
            if (sameCount > 1) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Change all $sameCount ${track.nameOf(segment)} in the song",
                        fontSize = 14.sp, color = Color.White, modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = everywhere, onCheckedChange = { everywhere = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = MazutRed),
                    )
                }
            }
            if (segment.edited == true) {
                TextButton(onClick = { onReset(); onDismiss() }) {
                    Text("Back to the detected chord", color = Color(0xFFFF453A), fontSize = 14.sp)
                }
            }
        }
    }
}
