package com.tarmi.mazut.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.Metronome
import com.tarmi.mazut.PracticeSession
import com.tarmi.mazut.R
import com.tarmi.mazut.StemPlayer
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Ekran koji pušta pesmu — iOS `playerView`: linija vremena sa talasnom formom,
 * red transportnih dugmeta i šest stemova sa fejderima.
 *
 * Stanje se **čita iz plejera**, ne vodi se paralelno: nit plejera sama menja
 * položaj i staje na kraju pesme, pa bi druga kopija istine odmah počela da
 * laže (isto obrazloženje je stajalo u prvoj verziji ovog ekrana).
 *
 * Ispod transporta je sklopivi deo za vežbanje — iOS `practiceControls`:
 * A–B petlja, brzina i metronom koji prati tempo pesme. Svaka izmena petlje
 * ili brzine se čuva u `practice.json` pesme pola sekunde posle poslednje
 * (dugmad ±0.1 s se tako ne pretvaraju u upis po dodiru).
 *
 * Namerno nema (sledeća faza): pravljenje petlje prevlačenjem po lenjiru, zum
 * linije vremena, pozadinska reprodukcija.
 */
@Composable
fun PlayerScreen(
    player: StemPlayer,
    title: String,
    levels: ByteArray?,
    canPrevious: Boolean,
    canNext: Boolean,
    shuffle: Boolean,
    repeatOne: Boolean,
    onShuffle: () -> Unit,
    onRepeat: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onBack: () -> Unit,
) {
    var position by remember { mutableStateOf(0.0) }
    var playing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<Double?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(player) {
        while (true) {
            position = player.positionSeconds
            playing = player.isPlaying
            failure = player.failure
            delay(100)
        }
    }

    // Čuvanje brzine i petlje: jednom, kad izmene stanu.
    LaunchedEffect(player, player.rate, player.loopStart, player.loopEnd, player.loopEnabled) {
        delay(500)
        PracticeSession.save(player)
    }

    val prefs = LocalContext.current.getSharedPreferences("mazut", android.content.Context.MODE_PRIVATE)
    var expanded by remember { mutableStateOf(prefs.getBoolean(EXPANDED_KEY, true)) }

    val duration = player.durationSeconds.coerceAtLeast(0.1)
    val shown = draft ?: position

    Column(Modifier.fillMaxSize().background(MazutBackground).safeDrawingPadding()) {
        // Zaglavlje: strelica natrag i naslov pesme (iOS inline navigation bar).
        Box(Modifier.fillMaxWidth().height(44.dp)) {
            IconButton(onClick = onBack, modifier = Modifier.align(Alignment.CenterStart)) {
                Icon(
                    painterResource(R.drawable.ic_chevron_left), contentDescription = "Back",
                    tint = MazutRed, modifier = Modifier.size(22.dp),
                )
            }
            Text(
                title,
                fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                maxLines = 1,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 56.dp),
            )
        }

        Column(Modifier.padding(horizontal = 16.dp)) {
            SongTimeline(
                duration = duration,
                position = shown,
                levels = levels,
                loopStart = player.loopStart,
                loopEnd = player.loopEnd,
                loopEnabled = player.loopEnabled,
                onScrub = { draft = it },
                onSeek = { player.seek(it); draft = null },
                onLoopRegion = { a, b, on -> player.setLoopRegion(a, b, on) },
                onToggleLoop = { player.enableLoop(!player.loopEnabled) },
            )
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Clock(shown)
                Clock(duration)
            }
            failure?.let {
                Text(it, fontSize = 13.sp, color = HintOrange, modifier = Modifier.padding(top = 6.dp))
            }
            Spacer(Modifier.height(10.dp))
            Transport(
                playing = playing,
                shuffle = shuffle,
                repeatOne = repeatOne,
                canPrevious = canPrevious,
                canNext = canNext,
                onShuffle = onShuffle,
                onRepeat = onRepeat,
                onPrevious = onPrevious,
                onNext = onNext,
                onToggle = { player.toggle(); playing = player.isPlaying },
            )
            Spacer(Modifier.height(4.dp))
            ControlsToggle(player, expanded) {
                expanded = !expanded
                prefs.edit().putBoolean(EXPANDED_KEY, expanded).apply()
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
            ) {
                PracticeControls(player, position = { player.positionSeconds })
            }
            Spacer(Modifier.height(10.dp))
        }

        HorizontalDivider(color = MazutSeparator)

        Column(Modifier.verticalScroll(rememberScrollState())) {
            StemKind.entries.forEachIndexed { i, kind ->
                if (i > 0) HorizontalDivider(Modifier.padding(start = 16.dp), color = MazutSeparator)
                StemRow(player, kind)
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

private const val EXPANDED_KEY = "playerControlsExpanded"

/**
 * Sklapa/rasklapa petlju, brzinu i metronom. Sklopljeno pokazuje male znake za
 * ono što je i dalje uključeno, da ništa ne bude „skriveno uključeno“.
 */
@Composable
private fun ControlsToggle(player: StemPlayer, expanded: Boolean, onToggle: () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier
                .clip(CircleShape)
                .background(MazutRed)
                .clickable(onClick = onToggle)
                .padding(horizontal = 14.dp)
                .height(22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!expanded) {
                if (player.loopEnabled) {
                    Icon(painterResource(R.drawable.ic_loop), null, tint = Color.White,
                        modifier = Modifier.size(13.dp))
                }
                if (player.rate != 1f) {
                    Text("${(player.rate * 100).roundToInt()}%", fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold, color = Color.White)
                }
                if (Metronome.isRunning) {
                    Icon(painterResource(R.drawable.ic_metronome), null, tint = Color.White,
                        modifier = Modifier.size(13.dp))
                }
            }
            Icon(
                painterResource(R.drawable.ic_chevron_down),
                contentDescription = if (expanded) "Hide loop, speed and metronome"
                                     else "Show loop, speed and metronome",
                tint = Color.White,
                modifier = Modifier.size(13.dp).rotate(if (expanded) 180f else 0f),
            )
        }
    }
}

/** Petlja, brzina i metronom — iOS `practiceControls`. */
@Composable
private fun PracticeControls(player: StemPlayer, position: () -> Double) {
    var hint by remember { mutableStateOf<String?>(null) }
    var hintTick by remember { mutableStateOf(0) }
    LaunchedEffect(hintTick) {
        if (hint != null) { delay(2500); hint = null }
    }
    Column(
        Modifier.padding(top = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LoopBar(player, position) { hint = it; hintTick++ }
        hint?.let {
            Text(it, fontSize = 12.sp, color = HintOrange, modifier = Modifier.fillMaxWidth())
        }
        SpeedBar(player)
        MetronomeBar(player)
    }
}

private val HintOrange = Color(0xFFFF9F0A)

/** A / B (dodir = na trenutni položaj, −/+ = pomeri za 0.1 s), petlja i brisanje. */
@Composable
private fun LoopBar(player: StemPlayer, position: () -> Double, onHint: (String) -> Unit) {
    val a = player.loopStart
    val b = player.loopEnd
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LoopPoint(
            name = "A", time = a, enabled = true,
            onSet = { player.setLoopStart(position()) },
            onNudge = { player.nudgeLoopStart(it) },
            modifier = Modifier.weight(1f),
        )
        LoopPoint(
            name = "B", time = b, enabled = a != null,
            onSet = {
                val now = position()
                if (!player.setLoopEnd(now)) {
                    val start = a ?: 0.0
                    onHint(
                        if (now < start) "B must come after A (${preciseClock(start)})."
                        else "B must be at least ${StemPlayer.MIN_LOOP} s after A."
                    )
                }
            },
            onNudge = { player.nudgeLoopEnd(it) },
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = { player.enableLoop(!player.loopEnabled) },
            enabled = player.hasLoopRegion,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                painterResource(R.drawable.ic_loop),
                contentDescription = if (player.loopEnabled) "Loop on" else "Loop off",
                tint = when {
                    !player.hasLoopRegion -> MazutTertiary
                    player.loopEnabled -> MazutRed
                    else -> MazutSecondary
                },
                modifier = Modifier.size(20.dp),
            )
        }
        // Uvek u rasporedu (samo nevidljivo bez A), da postavljanje A ne
        // pomera red.
        IconButton(
            onClick = { player.clearLoop() },
            enabled = a != null,
            modifier = Modifier.size(36.dp).alpha(if (a == null) 0f else 1f),
        ) {
            Icon(
                painterResource(R.drawable.ic_close_circle), contentDescription = "Clear loop",
                tint = MazutSecondary, modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun LoopPoint(
    name: String,
    time: Double?,
    enabled: Boolean,
    onSet: () -> Unit,
    onNudge: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val fg = if (enabled) Color.White else MazutTertiary
    Row(
        modifier
            .height(34.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.10f)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NudgeButton(R.drawable.ic_minus, "Move $name earlier", enabled && time != null) { onNudge(-0.1) }
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .clickable(enabled = enabled, onClick = onSet),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                time?.let { "$name ${preciseClock(it)}" } ?: "Set $name",
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = fg,
                fontFamily = if (time != null) FontFamily.Monospace else null,
                maxLines = 1,
            )
        }
        NudgeButton(R.drawable.ic_plus, "Move $name later", enabled && time != null) { onNudge(0.1) }
    }
}

@Composable
private fun NudgeButton(icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .width(30.dp)
            .fillMaxHeight()
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon), contentDescription = label,
            tint = if (enabled) Color.White else MazutTertiary,
            modifier = Modifier.size(13.dp),
        )
    }
}

/** Brzina, visina tona ostaje. Dodir na procenat vraća na 100 %. */
@Composable
private fun SpeedBar(player: StemPlayer) {
    val rate = player.rate
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painterResource(R.drawable.ic_tortoise), contentDescription = null,
            tint = if (rate < 1f) MazutRed else MazutSecondary,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(12.dp))
        MazutSlider(
            value = rate,
            onValueChange = { player.setRate((it * 20).roundToInt() / 20f) },
            // Metronom se pravi iznova na svaku promenu tempa, pa tek na puštanju.
            onValueChangeFinished = { Metronome.updateTempoScale(player.rate.toDouble()) },
            color = MazutRed,
            valueRange = StemPlayer.MIN_RATE..StemPlayer.MAX_RATE,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            "${(rate * 100).roundToInt()}%",
            fontSize = 15.sp, color = Color.White, fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .widthIn(min = 48.dp)
                .clickable {
                    player.setRate(1f)
                    Metronome.updateTempoScale(1.0)
                },
        )
    }
}

/**
 * Metronom preko pesme: uključi/isključi, pokazivač udarca i tempo pesme
 * (−/+, a dodir na tempo: ×2, ÷2, nazad na detektovani). Tempo koji korisnik
 * ovde namesti pamti se za pesmu.
 */
@Composable
private fun MetronomeBar(player: StemPlayer) {
    val m = Metronome
    val session = PracticeSession
    var beat by remember { mutableStateOf(0) }
    LaunchedEffect(m.isRunning) {
        beat = 0
        while (m.isRunning) {
            beat = m.currentBeat()
            delay(20)
        }
    }
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { m.toggle() }, modifier = Modifier.size(36.dp)) {
            Icon(
                painterResource(R.drawable.ic_metronome),
                contentDescription = if (m.isRunning) "Stop metronome" else "Start metronome",
                tint = if (m.isRunning) MazutRed else MazutSecondary,
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(
                    when {
                        !m.isRunning -> Color(0x4D8E8E93)
                        m.activeBeatsPerMeasure > 1 && beat == 0 -> Color(0xFFFF453A)
                        else -> MazutRed
                    }
                )
        )
        Spacer(Modifier.weight(1f))
        IconButton(
            onClick = { session.setSongBpm(player, m.bpm - 1) },
            enabled = m.bpm > Metronome.MIN_BPM,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(painterResource(R.drawable.ic_minus_circle), "Slower", tint = Color.White,
                modifier = Modifier.size(22.dp))
        }
        Box {
            Column(
                Modifier
                    .widthIn(min = 84.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { menu = true }
                    .padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (session.bpmIsDetected) {
                        Icon(painterResource(R.drawable.ic_wand), null, tint = MazutSecondary,
                            modifier = Modifier.size(11.dp))
                        Spacer(Modifier.width(3.dp))
                    }
                    Text("${m.bpm} BPM", fontSize = 15.sp, color = Color.White,
                        fontFamily = FontFamily.Monospace)
                }
                if (session.detecting && session.detectedBPM == null && session.songBPM == null) {
                    Text("detecting…", fontSize = 11.sp, color = MazutSecondary)
                } else if (m.tempoScale != 1.0) {
                    // Usporena pesma → klik je prati; pokaži tempo koji se stvarno svira.
                    Text("→ ${m.effectiveBpm.roundToInt()}", fontSize = 11.sp,
                        color = MazutSecondary, fontFamily = FontFamily.Monospace)
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Double (${m.bpm * 2} BPM)") },
                    enabled = m.bpm * 2 <= Metronome.MAX_BPM,
                    onClick = { menu = false; session.setSongBpm(player, m.bpm * 2) },
                )
                DropdownMenuItem(
                    text = { Text("Half (${m.bpm / 2} BPM)") },
                    enabled = m.bpm / 2 >= Metronome.MIN_BPM,
                    onClick = { menu = false; session.setSongBpm(player, m.bpm / 2) },
                )
                session.detectedBPM?.let { d ->
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("Use detected (${"%.1f".format(d)} BPM)") },
                        enabled = !session.bpmIsDetected,
                        onClick = { menu = false; session.useDetectedBpm(player) },
                    )
                }
            }
        }
        IconButton(
            onClick = { session.setSongBpm(player, m.bpm + 1) },
            enabled = m.bpm < Metronome.MAX_BPM,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(painterResource(R.drawable.ic_plus_circle), "Faster", tint = Color.White,
                modifier = Modifier.size(22.dp))
        }
    }
}

/** m:ss.s — za granice petlje, gde su desetinke bitne. */
private fun preciseClock(t: Double): String {
    val tenths = (t.coerceAtLeast(0.0) * 10).roundToInt()
    return "%d:%02d.%d".format(tenths / 600, (tenths / 10) % 60, tenths % 10)
}

@Composable
private fun Clock(seconds: Double) {
    Text(
        clock(seconds),
        fontSize = 12.sp, color = MazutSecondary, fontFamily = FontFamily.Monospace,
    )
}

@Composable
private fun Transport(
    playing: Boolean,
    shuffle: Boolean,
    repeatOne: Boolean,
    canPrevious: Boolean,
    canNext: Boolean,
    onShuffle: () -> Unit,
    onRepeat: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToggle: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onShuffle) {
            Icon(
                painterResource(R.drawable.ic_shuffle), contentDescription = "Shuffle",
                tint = if (shuffle) MazutRed else MazutSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        IconButton(onClick = onPrevious, enabled = canPrevious) {
            Icon(
                painterResource(R.drawable.ic_prev), contentDescription = "Previous",
                tint = if (canPrevious) Color.White else MazutTertiary,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(MazutRed),
            contentAlignment = Alignment.Center,
        ) {
            IconButton(onClick = onToggle, modifier = Modifier.size(52.dp)) {
                Icon(
                    painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play),
                    contentDescription = if (playing) "Pause" else "Play",
                    tint = Color.White, modifier = Modifier.size(24.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        IconButton(onClick = onNext, enabled = canNext) {
            Icon(
                painterResource(R.drawable.ic_next), contentDescription = "Next",
                tint = if (canNext) Color.White else MazutTertiary,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        IconButton(onClick = onRepeat) {
            Icon(
                painterResource(R.drawable.ic_repeat), contentDescription = "Repeat",
                tint = if (repeatOne) MazutRed else MazutSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Linija vremena: lenjir sa vremenima, talasna forma mix-a i glava za čitanje —
 * iOS `SongTimelineView`, bez zuma. Petlja je samo nijansa preko talasne forme;
 * između „Set A“ i „Set B“ raste od A do glave.
 *
 * Pokreti (isto kao iOS):
 * - **lenjir**: prevlačenje po praznom → nova petlja (uključena na puštanju);
 *   kod crvene ivice → pomera A ili B; unutar petlje → pomera celu petlju;
 *   dodir unutar petlje → uključi/isključi. Dok traje, crta se nacrt, a
 *   plejer dobija petlju jednom, na puštanju.
 * - **talasna forma**: dodir → traženje; prevlačenje → nacrt položaja.
 *
 * Dok se prevlači, crta se **nacrt** položaja a plejer se ne dira: svaki
 * `seek` ispražnjava `AudioTrack` i pomera šest dekodera, pa bi prevlačenje od
 * dvadeset tačaka bilo dvadeset praznjenja. Pomeri se jednom, na puštanju.
 */
@Composable
internal fun SongTimeline(
    duration: Double,
    position: Double,
    levels: ByteArray?,
    loopStart: Double?,
    loopEnd: Double?,
    loopEnabled: Boolean,
    onScrub: (Double) -> Unit,
    onSeek: (Double) -> Unit,
    onLoopRegion: (Double, Double, Boolean) -> Unit,
    onToggleLoop: () -> Unit,
) {
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(
        color = MazutSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
    )
    // Nacrt petlje dok se prevlači po lenjiru — plejer se dira samo na puštanju.
    var loopDraft by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    // Pokret traje preko više rekompozicija; ključ `pointerInput` je samo
    // trajanje, a trenutne granice i radnje se čitaju kroz ove reference.
    val curA by rememberUpdatedState(loopStart)
    val curB by rememberUpdatedState(loopEnd)
    val curEnabled by rememberUpdatedState(loopEnabled)
    val seek by rememberUpdatedState(onSeek)
    val scrub by rememberUpdatedState(onScrub)
    val commitLoop by rememberUpdatedState(onLoopRegion)
    val toggleLoop by rememberUpdatedState(onToggleLoop)

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(RULER_HEIGHT + WAVE_HEIGHT)
            .pointerInput(duration) {
                val slop = 4.dp.toPx()
                val grab = 16.dp.toPx()
                val minLen = StemPlayer.MIN_LOOP
                fun timeAt(x: Float) = (x / size.width).toDouble().coerceIn(0.0, 1.0) * duration
                fun xAt(t: Double) = (t / duration * size.width).toFloat()

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val x0 = down.position.x
                    val inRuler = down.position.y < RULER_HEIGHT.toPx()

                    // Šta prevlačenje po lenjiru radi — iOS `beginRulerDrag`.
                    val a = curA
                    val b = curB
                    var kind = RulerDrag.PENDING_CREATE
                    if (inRuler && a != null && b != null) {
                        val xa = xAt(a)
                        val xb = xAt(b)
                        val da = abs(x0 - xa)
                        val db = abs(x0 - xb)
                        // Uska petlja: bliža ivica; široka: sredina hvata celu petlju.
                        kind = when {
                            minOf(da, db) < grab &&
                                (xb - xa < grab * 3 || x0 < xa + grab || x0 > xb - grab) ->
                                if (da <= db) RulerDrag.RESIZE_START else RulerDrag.RESIZE_END
                            x0 > xa && x0 < xb -> RulerDrag.PENDING_MOVE
                            else -> RulerDrag.PENDING_CREATE
                        }
                    }

                    var moved = false
                    var lastX = x0
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) break
                        lastX = ch.position.x
                        if (!moved && abs(lastX - x0) > slop) moved = true
                        if (!moved) continue
                        ch.consume()
                        val t = timeAt(lastX)
                        if (!inRuler) { scrub(t); continue }
                        loopDraft = when (kind) {
                            RulerDrag.PENDING_CREATE -> {
                                val anchor = timeAt(x0)
                                minOf(anchor, t) to maxOf(anchor, t)
                            }
                            RulerDrag.PENDING_MOVE -> {
                                val dt = (lastX - x0) / size.width * duration
                                val shift = dt.coerceIn(-a!!, duration - b!!)
                                (a + shift) to (b + shift)
                            }
                            RulerDrag.RESIZE_START ->
                                t.coerceIn(0.0, maxOf(0.0, b!! - minLen)) to b
                            RulerDrag.RESIZE_END ->
                                a!! to t.coerceIn(minOf(duration, a + minLen), duration)
                        }
                    }

                    val d = loopDraft
                    loopDraft = null
                    when {
                        !inRuler -> seek(timeAt(lastX))          // dodir ili kraj prevlačenja
                        !moved && kind == RulerDrag.PENDING_MOVE -> toggleLoop()
                        !moved -> {}                             // dodir po praznom lenjiru
                        d != null -> commitLoop(d.first, d.second,
                            if (kind == RulerDrag.PENDING_CREATE) true else curEnabled)
                    }
                }
            }
    ) {
        val rulerH = RULER_HEIGHT.toPx()
        val waveTop = rulerH
        val waveH = WAVE_HEIGHT.toPx()
        val pxPerSec = size.width / duration.toFloat()

        // --- lenjir: podeoci na najmanje 56 dp ---
        val minGap = 56.dp.toPx()
        val step = listOf(1, 2, 5, 10, 15, 30, 60, 120, 300)
            .firstOrNull { it * pxPerSec >= minGap }?.toDouble() ?: 600.0
        var t = 0.0
        while (t <= duration) {
            val x = (t * pxPerSec).toFloat()
            drawLine(
                color = MazutSecondary.copy(alpha = 0.6f),
                start = Offset(x, rulerH - 7.dp.toPx()), end = Offset(x, rulerH),
                strokeWidth = 1f,
            )
            val label = measurer.measure(clock(t), labelStyle)
            drawText(
                label,
                topLeft = Offset(x + 3.dp.toPx(), rulerH - 4.dp.toPx() - label.size.height),
            )
            t += step
        }
        drawLine(
            color = MazutSecondary.copy(alpha = 0.35f),
            start = Offset(0f, rulerH - 0.5f), end = Offset(size.width, rulerH - 0.5f),
            strokeWidth = 1f,
        )

        // --- talasna forma ---
        drawRect(
            color = Color.White.copy(alpha = 0.06f),
            topLeft = Offset(0f, waveTop), size = Size(size.width, waveH),
        )
        val mid = waveTop + waveH / 2
        if (levels != null && levels.isNotEmpty()) {
            val colW = 2.dp.toPx()
            var col = 0f
            while (col < size.width) {
                val t0 = col / pxPerSec
                val t1 = (col + colW) / pxPerSec
                var i0 = (t0 / duration * levels.size).toInt().coerceIn(0, levels.size - 1)
                val i1 = (t1 / duration * levels.size).toInt().coerceIn(i0 + 1, levels.size)
                var v = 0
                while (i0 < i1) {
                    val x = levels[i0].toInt() and 0xFF
                    if (x > v) v = x
                    i0++
                }
                val h = (v / 255f * (waveH - 6.dp.toPx())).coerceAtLeast(1f)
                val played = t0 < position
                drawRect(
                    color = if (played) Color.White.copy(alpha = 0.78f)
                            else Color.White.copy(alpha = 0.32f),
                    topLeft = Offset(col, mid - h / 2),
                    size = Size(colW - 0.6f, h),
                )
                col += colW
            }
        } else {
            drawLine(
                color = Color.White.copy(alpha = 0.3f),
                start = Offset(0f, mid), end = Offset(size.width, mid), strokeWidth = 1f,
            )
        }

        // --- petlja: nijansa preko talasne forme ---
        // Nacrt dok se prevlači; inače petlja plejera; posle „Set A“ a pre
        // „Set B“ raste od A do glave.
        val draftNow = loopDraft
        val regionStart = draftNow?.first ?: loopStart
        val regionEnd = draftNow?.second ?: loopEnd
            ?: loopStart?.let { a -> if (position > a) position else null }
        val regionActive = draftNow != null || loopEnabled || (loopStart != null && loopEnd == null)
        if (regionStart != null && regionEnd != null && regionEnd > regionStart) {
            val x0 = (regionStart * pxPerSec).toFloat()
            val x1 = (regionEnd * pxPerSec).toFloat()
            drawRect(
                color = MazutRed.copy(alpha = if (regionActive) 0.38f else 0.18f),
                topLeft = Offset(x0, waveTop), size = Size(x1 - x0, waveH),
            )
            for (x in listOf(x0, x1)) drawLine(
                color = MazutRed, start = Offset(x, waveTop), end = Offset(x, waveTop + waveH),
                strokeWidth = 1.5.dp.toPx(),
            )
        }

        // --- glava za čitanje ---
        val px = (position * pxPerSec).toFloat().coerceIn(0f, size.width)
        drawLine(
            color = Color.White, start = Offset(px, waveTop), end = Offset(px, waveTop + waveH),
            strokeWidth = 1.5.dp.toPx() / 2,
        )
        drawCircle(color = MazutRed, radius = 5.dp.toPx(), center = Offset(px, waveTop + 1.dp.toPx()))
    }
}

private enum class RulerDrag { PENDING_CREATE, PENDING_MOVE, RESIZE_START, RESIZE_END }

private val RULER_HEIGHT = 24.dp
private val WAVE_HEIGHT = 72.dp

/**
 * Jedan stem: ime u boji svog kanala, prigušivanje, solo i fejder — iOS
 * `StemRow`. Mute i solo se čitaju iz plejera posle svake promene, jer je solo
 * ekskluzivan i jedan red menja i ostale.
 */
@Composable
private fun StemRow(player: StemPlayer, kind: StemKind) {
    // Ključ je `player`, ne `Unit`: na sledećoj pesmi se pravi nov `StemPlayer`
    // sa svim pojačanjima na 1 i bez mute-a, a Compose bi bez ključa zadržao
    // stare vrednosti — red bi crtao prigušene bubnjeve i bas na 0.25 dok oba
    // zapravo sviraju punom glasnoćom.
    var volume by remember(player) { mutableStateOf(player.volume(kind.model)) }
    val tick = SoloTick.value
    var muted by remember(player) { mutableStateOf(player.isMuted(kind.model)) }
    var soloed by remember(player) { mutableStateOf(player.isSoloed(kind.model)) }

    LaunchedEffect(tick, player) {
        muted = player.isMuted(kind.model)
        soloed = player.isSoloed(kind.model)
    }

    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painterResource(kind.icon), contentDescription = null,
                tint = kind.color, modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                kind.label,
                fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                color = if (muted) MazutSecondary else Color.White,
            )
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = { player.toggleMute(kind.model); SoloTick.value++ },
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    painterResource(if (muted) R.drawable.ic_speaker_off else R.drawable.ic_speaker),
                    contentDescription = if (muted) "Unmute" else "Mute",
                    tint = if (muted) MazutRed else Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(4.dp))
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(if (soloed) kind.color else Color.Transparent)
                    .border(1.dp, if (soloed) kind.color else MazutSeparator, CircleShape)
                    .pointerInput(kind) {
                        detectTapGestures { player.toggleSolo(kind.model); SoloTick.value++ }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "S",
                    fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    color = if (soloed) Color.White else MazutSecondary,
                )
            }
        }
        MazutSlider(
            value = volume,
            onValueChange = { volume = it; player.setVolume(kind.model, it) },
            color = kind.color,
        )
    }
}

/** Solo je ekskluzivan, pa promena na jednom redu mora da osveži ostale. */
private object SoloTick {
    var value by mutableStateOf(0)
}

fun clock(seconds: Double): String {
    val t = seconds.coerceAtLeast(0.0).roundToInt()
    return "%d:%02d".format(t / 60, t % 60)
}
