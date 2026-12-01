package com.tarmi.mazut.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.DrumGroove
import com.tarmi.mazut.Metronome
import com.tarmi.mazut.MetronomeSound
import com.tarmi.mazut.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Sivi neaktivni udarac (iOS `Color.gray.opacity(0.3)`). */
private val BeatIdle = Color(0x4D8E8E93)
/** Akcenat osim prvog udarca — iOS `accentColor`, ovde ista crvena aplikacije. */
private val BeatAccent = MazutRed
/** Prvi udarac takta — iOS `.red` (sistemska, svetlija od `mazut_red`). */
private val BeatFirst = Color(0xFFFF453A)

/**
 * Tab „Metronome“ — iOS `metronomeTab`: tempo, pokazivač udaraca, mera, zvuk
 * (klik ili bubnjevi sa ritmovima) i Start/Stop.
 *
 * Namerno bez „Check my timing“ (mikrofon i ocena tajminga): na Androidu traži
 * Oboe i sopstveno poništavanje klika, pa je za sledeću fazu.
 */
@Composable
fun MetronomeScreen() {
    val m = Metronome
    var beat by remember { mutableStateOf(0) }
    LaunchedEffect(m.isRunning) {
        beat = 0
        while (m.isRunning) {
            beat = m.currentBeat()
            delay(20)
        }
    }
    val beats = m.activeBeatsPerMeasure
    // Tempo dok se klizač vuče. Metronomu ide tek na puštanju: svaka promena
    // tempa pokreće takt ispočetka, pa bi povlačenje od 60 do 180 bilo 120
    // seckanja na prvi udarac.
    var draftBpm by remember { mutableStateOf<Int?>(null) }
    val shownBpm = draftBpm ?: m.bpm

    Column(Modifier.fillMaxSize()) {
        TabHeader("Metronome")
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = TabSide + 14.dp)
                .padding(top = 12.dp, bottom = 24.dp + LocalBottomInset.current),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            // Tempo
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "$shownBpm",
                    fontSize = 76.sp, fontWeight = FontWeight.Bold, color = Color.White,
                    lineHeight = 80.sp,
                )
                Text("BPM", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = MazutSecondary)
            }

            // Pokazivač udaraca
            Row(
                Modifier.height(28.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (i in 0 until beats) {
                    val lit = m.isRunning && (beats == 1 || i == beat)
                    val color = when {
                        beats == 1 -> if (m.isRunning) BeatAccent else BeatIdle
                        lit -> if (i == 0) BeatFirst else BeatAccent
                        else -> BeatIdle
                    }
                    val scale by animateFloatAsState(
                        if (beats > 1 && lit) 1.35f else 1f, tween(80), label = "beat",
                    )
                    Box(Modifier.size(18.dp).scale(scale).clip(CircleShape).background(color))
                }
            }

            // Tempo: −, klizač, +
            Row(verticalAlignment = Alignment.CenterVertically) {
                RoundIcon(R.drawable.ic_minus_circle, "Slower") { m.updateBpm(m.bpm - 1) }
                Spacer(Modifier.width(12.dp))
                MazutSlider(
                    value = shownBpm.toFloat(),
                    onValueChange = { draftBpm = it.roundToInt() },
                    onValueChangeFinished = {
                        draftBpm?.let { m.updateBpm(it) }
                        draftBpm = null
                    },
                    valueRange = Metronome.MIN_BPM.toFloat()..Metronome.MAX_BPM.toFloat(),
                    color = MazutRed,
                    thumbSize = 26.dp,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                RoundIcon(R.drawable.ic_plus_circle, "Faster") { m.updateBpm(m.bpm + 1) }
            }

            // Mera — fiksan ritam donosi svoju.
            Segmented(
                options = Metronome.TIME_SIGNATURES,
                selected = m.beatsPerMeasure,
                onSelect = { m.updateTimeSignature(it) },
                enabled = !m.grooveOverridesTimeSignature,
                modifier = Modifier.alpha(if (m.grooveOverridesTimeSignature) 0.4f else 1f),
            ) { n, on ->
                Text(
                    if (n == 1) "1/1" else "$n/4",
                    fontSize = 13.sp, color = Color.White,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                )
            }

            // Zvuk
            Segmented(
                options = MetronomeSound.entries,
                selected = m.sound,
                onSelect = { m.updateSound(it) },
            ) { s, on ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painterResource(
                            if (s == MetronomeSound.CLICK) R.drawable.ic_metronome
                            else R.drawable.ic_stem_drums
                        ),
                        null, tint = Color.White, modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        s.label, fontSize = 13.sp, color = Color.White,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
            }

            // Ritam — ima smisla samo za bubnjeve.
            AnimatedVisibility(
                visible = m.sound == MetronomeSound.DRUMS,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                GroovePicker(m.groove, m.beatsPerMeasure) { m.updateGroove(it) }
            }

            // Start / Stop
            ProminentButton(
                text = if (m.isRunning) "Stop" else "Start",
                icon = if (m.isRunning) R.drawable.ic_stop else R.drawable.ic_play,
                onClick = { m.toggle() },
                color = if (m.isRunning) BeatFirst else MazutRed,
                fontSize = 20,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            )
        }
    }
}

@Composable
private fun RoundIcon(icon: Int, description: String, onClick: () -> Unit) {
    Icon(
        painterResource(icon), contentDescription = description, tint = MazutRed,
        modifier = Modifier.size(36.dp).clip(CircleShape).clickable(onClick = onClick),
    )
}

/**
 * Vodoravni čipovi ritmova (iOS `groovePicker`). `Basic` prati izabranu meru,
 * ostali pokazuju dužinu takta koju sami donose.
 */
@Composable
private fun GroovePicker(selected: DrumGroove, beatsPerMeasure: Int, onSelect: (DrumGroove) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DrumGroove.entries.forEach { g ->
            val on = g == selected
            val beats = g.beats ?: beatsPerMeasure
            Column(
                Modifier
                    .clip(CircleShape)
                    .background(if (on) MazutRed else Color(0x2E8E8E93))
                    .clickable { onSelect(g) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(g.label, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Color.White)
                Text(
                    if (beats == 1) "1/1" else "$beats/4",
                    fontSize = 11.sp,
                    color = if (on) Color.White.copy(alpha = 0.8f) else MazutSecondary,
                )
            }
        }
    }
}
