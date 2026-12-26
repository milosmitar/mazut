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
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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
import com.tarmi.mazut.ChordSession
import com.tarmi.mazut.ChordTrack
import com.tarmi.mazut.NoteSession
import com.tarmi.mazut.SongNote
import com.tarmi.mazut.StemPlayer
import com.tarmi.mazut.TabInstrument
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

    // Glatki položaj za liniju vremena, svaki frejm dok svira. `positionSeconds`
    // ide u skokovima (glava `AudioTrack`-a se pomera po periodu miksovanja),
    // što se u zumiranom prikazu koji klizi vidi kao trzanje. Zato se položaj
    // predviđa iz proteklog vremena i brzine, a sirova vrednost ga samo blago
    // vuče; veliko odstupanje (traženje, skok petlje) se preuzima odmah.
    var smooth by remember { mutableDoubleStateOf(0.0) }
    LaunchedEffect(player) {
        var lastNs = System.nanoTime()
        while (true) {
            if (player.isPlaying) withFrameNanos { } else delay(50)
            val nowNs = System.nanoTime()
            val dt = (nowNs - lastNs) / 1e9
            lastNs = nowNs
            val raw = player.positionSeconds
            smooth = if (!player.isPlaying) raw else {
                val predicted = smooth + dt * player.rate
                val err = raw - predicted
                if (abs(err) > 0.15) raw else predicted + err * 0.1
            }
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

    // Akordi pesme (null dok se računaju) i prozori za njih. Ispravka nosi
    // folder pesme, da ne padne u sledeću ako plejer pređe dalje dok je otvorena.
    val chords = ChordSession.shown
    var showWheel by remember(player) { mutableStateOf(false) }
    var editing by remember(player) { mutableStateOf<Pair<java.io.File?, ChordTrack.Segment>?>(null) }
    val edit: (ChordTrack.Segment) -> Unit = { editing = ChordSession.songDir to it }
    // adb `--es chordsheet wheel|edit` (dodir se sa adb-a ne može).
    LaunchedEffect(chords != null, ChordSession.devSheet) {
        val c = chords ?: return@LaunchedEffect
        when (ChordSession.devSheet) {
            "wheel" -> showWheel = true
            "edit" -> c.nowAndNext(player.positionSeconds).first?.let(edit)
                ?: c.chords.firstOrNull { it.root != null }?.let(edit)
            else -> return@LaunchedEffect
        }
        ChordSession.devSheet = null
    }

    // Beleške: prozor sa listom, ili odmah jedna (dodir na traku u liniji vremena).
    var showNotes by remember(player) { mutableStateOf(false) }
    var openNote by remember(player) { mutableStateOf<SongNote?>(null) }
    // Deo beleške postaje petlja koja se vrti; beleška za celu pesmu ne dira ništa.
    val goToNote: (SongNote) -> Unit = { note ->
        val from = note.start
        val to = note.end
        if (from != null) {
            if (to != null && player.setLoopRegion(from, to, enabled = false)) player.jumpToLoopStart()
            else player.seekOutOfLoop(from)
        }
    }
    // adb `--es songnotes list|edit` (dodir se sa adb-a ne može).
    LaunchedEffect(NoteSession.devSheet) {
        val which = NoteSession.devSheet ?: return@LaunchedEffect
        openNote = if (which == "edit") NoteSession.notes.firstOrNull() ?: SongNote(instrument = TabInstrument.GUITAR) else null
        showNotes = true
        NoteSession.devSheet = null
    }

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
            IconButton(
                onClick = { openNote = null; showNotes = true },
                modifier = Modifier.align(Alignment.CenterEnd),
            ) {
                Icon(
                    painterResource(R.drawable.ic_pencil), contentDescription = "Notes",
                    tint = MazutRed, modifier = Modifier.size(22.dp),
                )
            }
        }

        Column(Modifier.padding(horizontal = 16.dp)) {
            SongTimeline(
                songKey = player.openedFor,
                duration = duration,
                position = { draft ?: smooth },
                levels = levels,
                loopStart = player.loopStart,
                loopEnd = player.loopEnd,
                loopEnabled = player.loopEnabled,
                onScrub = { draft = it },
                onSeek = { player.seek(it); draft = null },
                onLoopRegion = { a, b, on -> player.setLoopRegion(a, b, on) },
                onToggleLoop = { player.enableLoop(!player.loopEnabled) },
                chords = chords,
                onEditChord = edit,
                onShowWheel = { showWheel = true },
                notes = NoteSession.notes,
                onOpenNote = { goToNote(it); openNote = it; showNotes = true },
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
                onSkip = { player.skip(it) },
            ) {
                ControlsToggle(player, expanded) {
                    expanded = !expanded
                    prefs.edit().putBoolean(EXPANDED_KEY, expanded).apply()
                }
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

        if (showWheel && chords != null) {
            ChordWheelSheet(
                track = chords,
                position = { smooth },
                playing = playing,
                onTogglePlay = { player.toggle(); playing = player.isPlaying },
                onEdit = edit,
                onDismiss = { showWheel = false },
            )
        }
        if (showNotes) {
            val a = player.loopStart
            val b = player.loopEnd
            NotesSheet(
                initial = openNote,
                loop = if (player.hasLoopRegion && a != null && b != null) a to b else null,
                position = { player.positionSeconds },
                playing = playing,
                onTogglePlay = { player.toggle(); playing = player.isPlaying },
                onGoTo = goToNote,
                onDismiss = { showNotes = false },
            )
        }
        val target = editing
        if (target != null && chords != null) {
            ChordEditSheet(
                track = chords,
                segment = target.second,
                onSave = { root, minor, everywhere ->
                    ChordSession.setChord(target.first, target.second, root, minor, everywhere)
                },
                onReset = { ChordSession.resetChord(target.first, target.second) },
                onDismiss = { editing = null },
            )
        }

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
    // Bez fillMaxWidth: u redu transporta bi zauzeo sve, pa dugme za ponavljanje
    // desno od njega ne bi dobilo mesta. Centriraju ga razmaci u tom redu.
    Box(contentAlignment = Alignment.Center) {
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
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Nazad na A (i petlja uključena, ako je B postavljeno). Uvek u
        // rasporedu, samo nevidljivo bez A — kao dugme za brisanje.
        Box(
            Modifier
                .size(34.dp)
                .alpha(if (a == null) 0f else 1f)
                .clip(CircleShape)
                .background(MazutRed)
                .then(
                    if (a == null) Modifier   // bez A: ni dodir ni čitač ekrana
                    else Modifier
                        .clickable(role = Role.Button) { player.jumpToLoopStart() }
                        .semantics { contentDescription = "Back to A" }
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(R.drawable.ic_back_to_a), contentDescription = null,
                tint = Color.White, modifier = Modifier.size(14.dp),
            )
        }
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
            FittedText(
                time?.let { "$name ${preciseClock(it)}" } ?: "Set $name",
                // Cifre iste širine (da vreme ne poigrava dok se pomera), ali ne
                // ceo monospace: on je širi za petinu i nije stajao u red.
                TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = fg, fontFeatureSettings = "tnum"),
            )
        }
        NudgeButton(R.drawable.ic_plus, "Move $name later", enabled && time != null) { onNudge(0.1) }
    }
}

/**
 * Jedan red teksta koji se smanji koliko treba da stane (iOS
 * `minimumScaleFactor`): na uskom telefonu ili sa krupnim sistemskim slovima bi
 * se inače odsekle desetinke, a baš njih menjaju −/+.
 */
@Composable
private fun FittedText(text: String, style: TextStyle) {
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(contentAlignment = Alignment.Center) {
        val needed = measurer.measure(text, style, softWrap = false, maxLines = 1).size.width
        val scale = if (needed > constraints.maxWidth) constraints.maxWidth / (needed + 1f) else 1f
        Text(text, style = style.copy(fontSize = style.fontSize * scale), maxLines = 1, softWrap = false)
    }
}

@Composable
private fun NudgeButton(icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .width(28.dp)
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
internal fun preciseClock(t: Double): String {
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

/**
 * Transport kao na iOS-u: gore prethodna pesma, −5 s, play, +5 s, sledeća;
 * dole mešanje, dugme za rasklapanje (`toggle`) i ponavljanje.
 */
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
    onSkip: (Double) -> Unit,
    toggle: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onPrevious, enabled = canPrevious) {
                Icon(
                    painterResource(R.drawable.ic_prev), contentDescription = "Previous song",
                    tint = if (canPrevious) Color.White else MazutTertiary,
                    modifier = Modifier.size(22.dp),
                )
            }
            SkipButton(-5.0, onSkip)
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
            SkipButton(5.0, onSkip)
            IconButton(onClick = onNext, enabled = canNext) {
                Icon(
                    painterResource(R.drawable.ic_next), contentDescription = "Next song",
                    tint = if (canNext) Color.White else MazutTertiary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onShuffle) {
                Icon(
                    painterResource(R.drawable.ic_shuffle), contentDescription = "Shuffle",
                    tint = if (shuffle) MazutRed else MazutSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            toggle()
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onRepeat) {
                Icon(
                    painterResource(R.drawable.ic_repeat), contentDescription = "Repeat song",
                    tint = if (repeatOne) MazutRed else MazutSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * ±N s (iOS `SkipButton`). Dodir skoči jednom; držanje skače dalje — na
 * 0.3 s, posle ~1.5 s na 0.15 s — dok se prst ne digne. Ponavljanje se gasi u
 * `finally`, pa staje i kad sistem prekine dodir (poziv, obaveštenja).
 */
@Composable
private fun SkipButton(seconds: Double, onSkip: (Double) -> Unit) {
    val skip by rememberUpdatedState(onSkip)
    val scope = rememberCoroutineScope()
    var held by remember { mutableStateOf(false) }
    val label = if (seconds < 0) "Back ${(-seconds).toInt()} seconds" else "Forward ${seconds.toInt()} seconds"
    Box(
        Modifier
            .size(48.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                role = Role.Button
                onClick(label) { skip(seconds); true }
            }
            .pointerInput(seconds) {
                awaitEachGesture {
                    awaitFirstDown()
                    held = true
                    skip(seconds)
                    val repeat = scope.launch {
                        delay(400)
                        var ticks = 0
                        while (isActive) {
                            skip(seconds)
                            ticks++
                            delay(if (ticks < 4) 300 else 150)
                        }
                    }
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        repeat.cancel()
                        held = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(if (seconds < 0) R.drawable.ic_skip_back_5 else R.drawable.ic_skip_fwd_5),
            contentDescription = null,
            tint = MazutRed.copy(alpha = if (held) 0.5f else 1f),
            modifier = Modifier.size(28.dp),
        )
    }
}

/**
 * Linija vremena: lenjir sa vremenima, talasna forma mix-a i glava za čitanje —
 * iOS `SongTimelineView`. Petlja je samo nijansa preko talasne forme; između
 * „Set A“ i „Set B“ raste od A do glave.
 *
 * Pokreti (isto kao iOS):
 * - **lenjir**: prevlačenje po praznom → nova petlja (uključena na puštanju);
 *   kod crvene ivice → pomera A ili B; unutar petlje → pomera celu petlju;
 *   dodir unutar petlje → uključi/isključi. Dok traje, crta se nacrt, a
 *   plejer dobija petlju jednom, na puštanju.
 * - **talasna forma**: dodir → traženje; prevlačenje → nacrt položaja (cela
 *   pesma) ili pomeranje prikaza (zumirano; hvatanje same glave i dalje traži).
 * - **akordi** (traka ispod lenjira): dodir → skok na početak akorda; dugi
 *   pritisak (0.5 s, bez pomeranja) → ispravka; prevlačenje kao po talasnoj
 *   formi, samo što se glava tu ne hvata (da dugi pritisak radi i na akordu
 *   koji svira). Ime se piše samo gde kućica ima mesta.
 * - **beleške** (traka ispod akorda, samo kad ih pesma ima): dodir → `onOpenNote`;
 *   van beleške kao talasna forma.
 * - **dugme kruga kvinti** (dole desno, kad ima akorda) → `onShowWheel`.
 * - Početni zum: kad stignu akordi pesme, prikaz se zumira tako da prosečan
 *   akord bude širok `CHORD_LABEL_WIDTH` (ime stane). Dok korisnik sam ne
 *   zumira tu pesmu; nova pesma kreće iz početka.
 * - **dva prsta** bilo gde → zum (sidro pod prstima), od cele pesme do
 *   `MIN_SPAN` sekundi. Zumirano, prikaz klizi ispod glave koja stoji na
 *   trećini širine, pa se vidi šta dolazi; posle pomeranja ili zuma prikaz
 *   ostaje gde je ostavljen, dok glava ne pređe tu trećinu (ili do dodira).
 *
 * Dok se prevlači, crta se **nacrt** položaja a plejer se ne dira: svaki
 * `seek` ispražnjava `AudioTrack` i pomera šest dekodera, pa bi prevlačenje od
 * dvadeset tačaka bilo dvadeset praznjenja. Pomeri se jednom, na puštanju.
 *
 * `position` je lambda i čita se tek u crtanju: menja se svaki frejm, pa se
 * tako crta iznova samo platno, ne ceo ekran.
 */
@Composable
internal fun SongTimeline(
    songKey: Any?,
    duration: Double,
    position: () -> Double,
    levels: ByteArray?,
    loopStart: Double?,
    loopEnd: Double?,
    loopEnabled: Boolean,
    /** Nacrt položaja dok se prevlači; null = nacrt otpada (prevlačenje postalo zum). */
    onScrub: (Double?) -> Unit,
    onSeek: (Double) -> Unit,
    onLoopRegion: (Double, Double, Boolean) -> Unit,
    onToggleLoop: () -> Unit,
    chords: ChordTrack? = null,
    onEditChord: (ChordTrack.Segment) -> Unit = {},
    onShowWheel: () -> Unit = {},
    notes: List<SongNote> = emptyList(),
    onOpenNote: (SongNote) -> Unit = {},
) {
    // Imena akorda se mere na svaki frejm dok svira; 8 (podrazumevano) je
    // manje od broja vidljivih kućica, pa bi se merilo iznova.
    val measurer = rememberTextMeasurer(cacheSize = 64)
    val chordStyle = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    val labelStyle = TextStyle(
        color = MazutSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
    )
    // Nacrt petlje dok se prevlači po lenjiru — plejer se dira samo na puštanju.
    var loopDraft by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    // Prikaz: [visibleStart, visibleStart + span]; span == null → cela pesma.
    // Nova pesma počinje od cele pesme.
    var span by remember(songKey) { mutableStateOf<Double?>(null) }
    var visibleStart by remember(songKey) { mutableDoubleStateOf(0.0) }
    var follow by remember(songKey) { mutableStateOf(true) }
    var gesture by remember { mutableStateOf(false) }
    /** Korisnik je sam izabrao zum za ovu pesmu (prsti / cela pesma): automatika ga ne dira. */
    var userZoomed by remember(songKey) { mutableStateOf(false) }
    var widthPx by remember { mutableIntStateOf(0) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val curChords by rememberUpdatedState(chords)
    val editChord by rememberUpdatedState(onEditChord)
    // Beleška za celu pesmu nema mesto na liniji.
    val placed = remember(notes) { notes.filter { it.start != null } }
    val curNotes by rememberUpdatedState(placed)
    val openNote by rememberUpdatedState(onOpenNote)
    val noteHeight = if (placed.isEmpty()) 0.dp else NOTE_HEIGHT

    // Pokret traje preko više rekompozicija; ključ `pointerInput` je samo
    // trajanje, a trenutne granice i radnje se čitaju kroz ove reference.
    val curA by rememberUpdatedState(loopStart)
    val curB by rememberUpdatedState(loopEnd)
    val curEnabled by rememberUpdatedState(loopEnabled)
    val seek by rememberUpdatedState(onSeek)
    val scrub by rememberUpdatedState(onScrub)
    val commitLoop by rememberUpdatedState(onLoopRegion)
    val toggleLoop by rememberUpdatedState(onToggleLoop)
    val pos by rememberUpdatedState(position)

    fun visibleSpan() = minOf(span ?: duration, duration)
    fun isZoomed() = visibleSpan() < duration - 0.01
    fun clampStart(s: Double) = s.coerceIn(0.0, maxOf(0.0, duration - visibleSpan()))
    /** Početak prikaza za glavu na `now`: prateći se računa iz glave, inače sačuvan. */
    fun viewStart(now: Double) =
        if (follow && isZoomed() && !gesture) clampStart(now - visibleSpan() * PLAYHEAD_FRACTION)
        else visibleStart

    // Praćenje stoji posle pomeranja/zuma; nastavlja se kad glava *pređe*
    // trećinu s leva na desno — tu prikaz ne mora da skoči. `snapshotFlow` se
    // budi samo kad se položaj (stanje) ili prikaz promeni, ne na svaki frejm:
    // petlja po frejmu bi radila i dok pesma stoji, a Compose testovi nikad ne
    // bi dočekali mirovanje.
    val watching = !follow && isZoomed()
    LaunchedEffect(songKey, watching) {
        if (!watching) return@LaunchedEffect
        var wasLeft = false
        snapshotFlow { pos() < visibleStart + visibleSpan() * PLAYHEAD_FRACTION }.collect { left ->
            if (wasLeft && !left && !follow && !gesture) follow = true
            wasLeft = left
        }
    }

    // Akordi stigli → početni zum (osim ako je korisnik već zumirao ovu pesmu).
    // Ispravke akorda (chords se menja, ali ne iz null) prikaz ne diraju.
    LaunchedEffect(songKey, chords != null, widthPx, duration) {
        val c = chords ?: return@LaunchedEffect
        if (userZoomed || widthPx <= 0) return@LaunchedEffect
        val lengths = c.chords.filter { it.root != null }.map { it.end - it.start }.sorted()
        if (lengths.isEmpty()) return@LaunchedEffect
        val median = lengths[lengths.size / 2]
        val widthDp = with(density) { widthPx.toDp().value }
        val s = maxOf(minOf(MIN_SPAN, duration), widthDp / CHORD_LABEL_WIDTH * median)
        span = if (s >= duration - 0.01) null else s
        follow = true
    }

    // Akord pod glavom, za čitač ekrana: položaj se menja svaki frejm, a ovo
    // samo kad pređe na sledeći akord — opis se ne pravi iznova 60× u sekundi.
    val hasChords = remember(chords) { chords?.chords?.any { it.root != null } == true }
    val chordIndex by remember(chords) { derivedStateOf { chords?.indexAt(pos()) } }

    Box(
        Modifier.fillMaxWidth().height(RULER_HEIGHT + CHORD_HEIGHT + noteHeight + WAVE_HEIGHT)
            .onSizeChanged { widthPx = it.width },
    ) {
    Canvas(
        Modifier
            .fillMaxSize()
            .semantics {
                val c = chords
                if (c != null && hasChords) {
                    val cur = chordIndex?.let { c.chords[it] }
                    val nxt = cur?.let { c.nowAndNext(it.start).second }
                    contentDescription = chordAccessibilityText(c, cur, nxt)
                    if (cur != null) onClick("Correct the chord") { editChord(cur); true }
                }
            }
            .pointerInput(duration, songKey) {
                val slop = 4.dp.toPx()
                val grab = 16.dp.toPx()
                val minLen = StemPlayer.MIN_LOOP

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // Zamrzni prikaz: dok traje pokret, tačke se preračunavaju
                    // sa sačuvanim početkom, a ne sa onim koji klizi.
                    visibleStart = viewStart(pos())
                    gesture = true
                    val vs0 = visibleStart
                    val span0 = visibleSpan()
                    fun timeAt(x: Float) =
                        (visibleStart + (x / size.width) * visibleSpan()).coerceIn(0.0, duration)
                    fun xAt(t: Double) = ((t - visibleStart) / visibleSpan() * size.width).toFloat()

                    val x0 = down.position.x
                    val inRuler = down.position.y < RULER_HEIGHT.toPx()
                    val inChords = !inRuler && down.position.y < (RULER_HEIGHT + CHORD_HEIGHT).toPx()
                    val notesTop = (RULER_HEIGHT + CHORD_HEIGHT).toPx()
                    val inNotes = curNotes.isNotEmpty() && down.position.y >= notesTop &&
                        down.position.y < notesTop + NOTE_HEIGHT.toPx()
                    // U traci akorda se glava ne hvata (dugi pritisak na akord koji svira);
                    // ni u traci beleški (dodir na belešku koja svira).
                    val onPlayhead = !inChords && !inNotes && abs(x0 - xAt(pos())) < grab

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
                    var pinch: Pair<Float, Float>? = null   // početni razmak prstiju, sidro (udeo širine)
                    var panning = false
                    var held = false
                    var holdTried = false
                    var completed = false
                    try {
                        while (true) {
                            // Dugi pritisak na akord: 0.5 s bez pomeranja i bez drugog prsta.
                            val waitHold = inChords && !moved && !holdTried && pinch == null && curChords != null
                            val ev = if (waitHold) {
                                val remaining = HOLD_MS - (android.os.SystemClock.uptimeMillis() - down.uptimeMillis)
                                withTimeoutOrNull(maxOf(1L, remaining)) { awaitPointerEvent() }
                            } else awaitPointerEvent()
                            if (ev == null) {
                                holdTried = true                 // jednom po dodiru
                                val c = curChords
                                val i = c?.indexAt(timeAt(x0))
                                if (c != null && i != null) {
                                    held = true
                                    editChord(c.chords[i])
                                    // Ostatak dodira ne radi ništa (prozor ga obično i prekine).
                                    while (awaitPointerEvent().changes.any { it.pressed }) { }
                                    break
                                }
                                continue
                            }
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2) {
                                // Dva prsta: zum. Sve ostalo iz ovog pokreta otpada.
                                val p0 = pressed[0].position
                                val p1 = pressed[1].position
                                val dist = (p0 - p1).getDistance().coerceAtLeast(1f)
                                val cx = ((p0.x + p1.x) / 2 / size.width).coerceIn(0f, 1f)
                                val pz = pinch ?: (dist to cx).also {
                                    pinch = it
                                    loopDraft = null
                                    if (moved && !inRuler) scrub(null)
                                    follow = false
                                    userZoomed = true
                                }
                                val anchorTime = vs0 + pz.second * span0
                                val newSpan = (span0 * pz.first / dist)
                                    .coerceIn(minOf(MIN_SPAN, duration), duration)
                                span = if (newSpan >= duration - 0.01) null else newSpan
                                visibleStart = clampStart(anchorTime - pz.second * newSpan)
                                ev.changes.forEach { it.consume() }
                                continue
                            }
                            if (pinch != null) continue       // prst ostao posle zuma: ništa
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            lastX = ch.position.x
                            if (!moved && abs(lastX - x0) > slop) {
                                moved = true
                                panning = !inRuler && isZoomed() && !onPlayhead
                            }
                            if (!moved) continue
                            ch.consume()
                            if (panning) {
                                follow = false
                                visibleStart = clampStart(vs0 - (lastX - x0) / size.width * span0)
                                continue
                            }
                            val t = timeAt(lastX)
                            if (!inRuler) { scrub(t); continue }
                            loopDraft = when (kind) {
                                RulerDrag.PENDING_CREATE -> {
                                    val anchor = timeAt(x0)
                                    minOf(anchor, t) to maxOf(anchor, t)
                                }
                                RulerDrag.PENDING_MOVE -> {
                                    val dt = (lastX - x0) / size.width * visibleSpan()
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
                            held || pinch != null || panning -> {}
                            inChords && !moved -> {                  // dodir na akord: na njegov početak
                                val c = curChords
                                val i = c?.indexAt(timeAt(x0))
                                if (c != null && i != null &&
                                    (c.chords[i].root != null || c.chords[i].edited == true)
                                ) { seek(c.chords[i].start); follow = true }
                            }
                            inNotes && !moved -> {
                                // Beleške mogu da se preklope: uža pobeđuje, da se kratka
                                // unutar duge može otvoriti.
                                val hit = curNotes
                                    .map { it to noteSpan(it, NOTE_MIN_WIDTH.toPx(), ::xAt) }
                                    .filter { x0 in it.second }
                                    .minByOrNull { it.second.endInclusive - it.second.start }
                                if (hit != null) openNote(hit.first) else seek(timeAt(x0))
                                follow = true
                            }
                            !inRuler -> { seek(timeAt(lastX)); follow = true }  // dodir ili kraj prevlačenja
                            !moved && kind == RulerDrag.PENDING_MOVE -> toggleLoop()
                            !moved -> {}                             // dodir po praznom lenjiru
                            d != null -> commitLoop(d.first, d.second,
                                if (kind == RulerDrag.PENDING_CREATE) true else curEnabled)
                        }
                        completed = true
                    } finally {
                        gesture = false
                        // Pokret prekinut pre kraja (nova pesma restartuje pointerInput,
                        // sistem otme dodir): nacrti ne smeju da ostanu — nacrt položaja
                        // bi držao sat i glavu na mestu stare pesme.
                        if (!completed) {
                            loopDraft = null
                            scrub(null)
                        }
                    }
                }
            }
    ) {
        val now = pos()
        val vSpan = visibleSpan()
        val start = viewStart(now)
        val rulerH = RULER_HEIGHT.toPx()
        val chordH = CHORD_HEIGHT.toPx()
        val noteH = noteHeight.toPx()
        val waveTop = rulerH + chordH + noteH
        val waveH = WAVE_HEIGHT.toPx()
        val pxPerSec = size.width / vSpan.toFloat()
        fun xOf(t: Double) = ((t - start) * pxPerSec).toFloat()

        // --- lenjir: podeoci na najmanje 56 dp ---
        val minGap = 56.dp.toPx()
        val step = listOf(1, 2, 5, 10, 15, 30, 60, 120, 300)
            .firstOrNull { it * pxPerSec >= minGap }?.toDouble() ?: 600.0
        var t = kotlin.math.floor(start / step) * step
        while (t <= start + vSpan) {
            val x = xOf(t)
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

        // --- akordi: kućica po akordu; onaj koji svira je crven ---
        chords?.let { c ->
            val current = c.indexAt(now)
            val viewEnd = start + vSpan
            val pad = 2.dp.toPx()
            for ((i, seg) in c.chords.withIndex()) {
                if (!(seg.root != null || seg.edited == true) || seg.end <= start || seg.start >= viewEnd) continue
                val x0 = maxOf(0f, xOf(seg.start))
                val x1 = minOf(size.width, xOf(seg.end))
                val w = maxOf(0f, x1 - x0 - 1f)
                val top = rulerH + pad
                val h = chordH - 2 * pad
                val isNow = i == current
                val corner = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx())
                if (seg.root == null) {
                    // „Bez akorda“ koji je korisnik postavio: isprekidano, da se vidi i nađe.
                    drawRoundRect(
                        color = if (isNow) MazutRed else Color.Gray.copy(alpha = 0.6f),
                        topLeft = Offset(x0 + 0.5f, top), size = Size(w, h), cornerRadius = corner,
                        style = androidx.compose.ui.graphics.drawscope.Stroke(
                            1.dp.toPx(),
                            pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(6f, 4f)),
                        ),
                    )
                } else {
                    drawRoundRect(
                        color = if (isNow) MazutRed else Color.White.copy(alpha = 0.14f),
                        topLeft = Offset(x0 + 0.5f, top), size = Size(w, h), cornerRadius = corner,
                    )
                }
                if (seg.edited == true && (!isNow || seg.root == null)) {
                    // Postavio korisnik: crvena crta ispod kućice.
                    drawRect(MazutRed, topLeft = Offset(x0 + 0.5f, top + h - 2.dp.toPx()), size = Size(w, 2.dp.toPx()))
                }
                val label = measurer.measure(
                    c.nameOf(seg),
                    chordStyle.copy(color = if (seg.root == null) MazutSecondary else Color.White),
                )
                if (label.size.width + 6.dp.toPx() <= w) {
                    drawText(label, topLeft = Offset(x0 + 3.dp.toPx(), top + (h - label.size.height) / 2))
                }
            }
        }

        // --- beleške ---
        for (note in placed) {
            val s = noteSpan(note, NOTE_MIN_WIDTH.toPx(), ::xOf)
            if (s.endInclusive <= 0f || s.start >= size.width) continue
            val x0 = maxOf(0f, s.start) + 0.5f
            val w = minOf(size.width, s.endInclusive) - x0 - 0.5f
            if (w <= 1f) continue
            val top = rulerH + chordH + 1.dp.toPx()
            val h = noteH - 4.dp.toPx()
            val corner = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx())
            drawRoundRect(NoteYellow.copy(alpha = 0.18f), Offset(x0, top), Size(w, h), corner)
            drawRoundRect(NoteYellow.copy(alpha = 0.55f), Offset(x0, top), Size(w, h), corner,
                style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
            val room = (w - 8.dp.toPx()).toInt()
            if (room > 0) {
                val label = measurer.measure(
                    note.title, chordStyle.copy(color = NoteYellow), maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    constraints = androidx.compose.ui.unit.Constraints(maxWidth = room),
                )
                drawText(label, topLeft = Offset(x0 + 4.dp.toPx(), top + (h - label.size.height) / 2))
            }
        }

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
                val t0 = start + col / pxPerSec
                val t1 = start + (col + colW) / pxPerSec
                var i0 = (t0 / duration * levels.size).toInt().coerceIn(0, levels.size - 1)
                val i1 = (t1 / duration * levels.size).toInt().coerceIn(i0 + 1, levels.size)
                var v = 0
                while (i0 < i1) {
                    val x = levels[i0].toInt() and 0xFF
                    if (x > v) v = x
                    i0++
                }
                val h = (v / 255f * (waveH - 6.dp.toPx())).coerceAtLeast(1f)
                val played = t0 < now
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
            ?: loopStart?.let { a -> if (now > a) now else null }
        val regionActive = draftNow != null || loopEnabled || (loopStart != null && loopEnd == null)
        if (regionStart != null && regionEnd != null && regionEnd > regionStart) {
            val x0 = xOf(regionStart)
            val x1 = xOf(regionEnd)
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
        val px = xOf(now)
        if (px >= -1f && px <= size.width + 1f) {
            drawLine(
                color = Color.White, start = Offset(px, waveTop), end = Offset(px, waveTop + waveH),
                strokeWidth = 1.5.dp.toPx() / 2,
            )
            drawCircle(color = MazutRed, radius = 5.dp.toPx(), center = Offset(px, waveTop + 1.dp.toPx()))
        }
    }
        // Zumirano: dugme za celu pesmu (gore levo na talasnoj formi, kao iOS).
        if (span != null) {
            Box(
                Modifier
                    .padding(start = 4.dp, top = RULER_HEIGHT + CHORD_HEIGHT + noteHeight + 4.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable { span = null; visibleStart = 0.0; follow = true; userZoomed = true }
                    .semantics { contentDescription = "Show whole song" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.ic_expand), contentDescription = null,
                    tint = Color.White, modifier = Modifier.size(13.dp),
                )
            }
        }
        // Krug kvinti (dole desno, kad pesma ima akorde) — iOS `wheelButton`.
        if (chords?.chords?.any { it.root != null } == true) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable(onClick = onShowWheel)
                    .semantics { contentDescription = "Circle of fifths" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.ic_circle_fifths), contentDescription = null,
                    tint = MazutRed, modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** Širina kućice akorda u kojoj ime stane (dp) — iOS `chordLabelWidth`. */
private const val CHORD_LABEL_WIDTH = 36.0
/** Dugi pritisak na akord (ms). */
private const val HOLD_MS = 500L
/** Najkraći vidljivi raspon pri najvećem zumu (s) — iOS `minSpan`. */
private const val MIN_SPAN = 4.0
/** Mesto glave u zumiranom prikazu, udeo širine — iOS `playheadFraction`. */
private const val PLAYHEAD_FRACTION = 1.0 / 3

private enum class RulerDrag { PENDING_CREATE, PENDING_MOVE, RESIZE_START, RESIZE_END }

private val RULER_HEIGHT = 24.dp
private val CHORD_HEIGHT = 22.dp
private val NOTE_HEIGHT = 20.dp
/** Najmanja širina beleške (ona vezana za tačku nema svoju) — i meta za dodir. */
private val NOTE_MIN_WIDTH = 28.dp
private val WAVE_HEIGHT = 72.dp
private val NoteYellow = Color(0xFFFFD60A)

/** Kućica beleške u traci: od početka do kraja dela, bar `minWidth` široka. */
private fun noteSpan(note: SongNote, minWidth: Float, x: (Double) -> Float): ClosedFloatingPointRange<Float> {
    val from = note.start ?: 0.0
    val x0 = x(from)
    return x0..maxOf(x(note.end ?: from), x0 + minWidth)
}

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
