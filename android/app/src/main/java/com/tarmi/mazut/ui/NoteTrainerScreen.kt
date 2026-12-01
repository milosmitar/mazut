package com.tarmi.mazut.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.tarmi.mazut.Metronome
import com.tarmi.mazut.R
import com.tarmi.mazut.learning.GuitarTuning
import com.tarmi.mazut.learning.NoteTrainer
import com.tarmi.mazut.learning.noteName
import com.tarmi.mazut.learning.ordinal
import java.util.Locale

/**
 * „Find the Note“ — iOS `NoteTrainerView`: podešavanja, pa vežba (nota +
 * žica, vrat sa istaknutom žicom, povratna informacija sa mikrofona), pa
 * rezultati runde.
 *
 * Mikrofon se gasi kad ekran ode (drugi tab, natrag) i kad aplikacija ode u
 * pozadinu — Android od API 30 ionako utiša snimanje aplikacije koja nije u
 * prvom planu, a vežba bi tad brojala tišinu kao vreme.
 */
@Composable
fun NoteTrainerScreen(onBack: () -> Unit, autoStart: Boolean = false) {
    val context = LocalContext.current
    val trainer = remember { NoteTrainer(context) }
    var permissionDenied by remember { mutableStateOf(false) }

    // Metronom bi mikrofon čuo kao pogrešne note — utiša se pre slušanja.
    fun begin() {
        Metronome.stop()
        trainer.startRound()
    }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionDenied = !granted
        if (granted) begin()
    }
    fun requestStart() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            permissionDenied = false
            begin()
        } else {
            askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // `--es learn notes --ez notesstart true`: runda kreće sama (adb ne može da dodirne Start).
    LaunchedEffect(autoStart) { if (autoStart) requestStart() }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) trainer.suspend() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            trainer.suspend()
        }
    }

    Column(Modifier.fillMaxSize()) {
        SubHeader("Find the Note", onBack)
        when (trainer.phase) {
            NoteTrainer.Phase.Setup -> Setup(trainer, permissionDenied, ::requestStart)
            NoteTrainer.Phase.Playing, is NoteTrainer.Phase.Solved -> Drill(trainer)
            NoteTrainer.Phase.Finished -> Results(trainer, ::requestStart)
        }
    }
}

private fun openName(trainer: NoteTrainer, string: Int): String {
    val open = trainer.settings.tuning.strings
    return if (open.size == 6) noteName(open[6 - string]) else ""
}

// ---- podešavanja ----

@Composable
private fun Setup(trainer: NoteTrainer, permissionDenied: Boolean, onStart: () -> Unit) {
    val s = trainer.settings
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LearnCard(horizontal = Alignment.Start) {
                Text(
                    "The app names a note and a string. Find it on the fretboard and play it — the microphone listens for the right note in the right octave.",
                    fontSize = 15.sp, color = MazutSecondary,
                )
            }

            FormLabel("Strings")
            LearnCard(padding = 12.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (string in 1..6) {
                        val on = string in s.strings
                        Column(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (on) MazutRed else ChipOff)
                                .clickable {
                                    trainer.settings = s.copy(strings = if (on) s.strings - string else s.strings + string)
                                }
                                .padding(vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            val color = if (on) Color.White else MazutSecondary
                            Text("$string", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = color)
                            Text(openName(trainer, string), fontSize = 11.sp, color = color)
                        }
                    }
                }
            }

            FormLabel("Range")
            LearnCard(padding = 12.dp, horizontal = Alignment.Start) {
                Text("Up to fret", fontSize = 13.sp, color = MazutSecondary)
                Segmented(listOf(5, 7, 12, 15), s.maxFret, { trainer.settings = s.copy(maxFret = it) }) { v, _ ->
                    Text("$v", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Sharps too", fontSize = 17.sp, color = Color.White, modifier = Modifier.weight(1f))
                    Switch(
                        checked = s.includeSharps,
                        onCheckedChange = { trainer.settings = s.copy(includeSharps = it) },
                        colors = SwitchDefaults.colors(checkedTrackColor = MazutRed),
                    )
                }
            }

            FormLabel("Round")
            LearnCard(padding = 12.dp, horizontal = Alignment.Start) {
                Segmented(listOf(10, 20, 30), s.notesPerRound, { trainer.settings = s.copy(notesPerRound = it) }) { v, _ ->
                    Text("$v notes", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                }
                TuningPicker(s.tuning) { trainer.settings = s.copy(tuning = it) }
            }
        }

        // Izvan forme, iznad trake sa tabovima, kao Start metronoma.
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                .padding(top = 10.dp, bottom = 10.dp + LocalBottomInset.current),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (permissionDenied) {
                Text("Microphone access is off — turn it on in Settings › Apps › Mazut › Permissions.",
                    fontSize = 12.sp, color = Color(0xFFFF453A), textAlign = TextAlign.Center)
            } else if (!trainer.canStart) {
                Text("Pick at least one string.", fontSize = 12.sp, color = MazutSecondary)
            }
            Button(
                onClick = onStart,
                enabled = trainer.canStart,
                colors = ButtonDefaults.buttonColors(containerColor = MazutRed),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Icon(painterResource(R.drawable.ic_play), null, Modifier.size(18.dp), tint = Color.White)
                Spacer(Modifier.width(8.dp))
                Text("Start", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
            }
        }
    }
}

@Composable
private fun FormLabel(text: String) {
    Text(text, fontSize = 13.sp, color = MazutSecondary, modifier = Modifier.padding(start = 4.dp, top = 10.dp))
}

@Composable
private fun TuningPicker(selected: GuitarTuning, onSelect: (GuitarTuning) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Tuning", fontSize = 17.sp, color = Color.White, modifier = Modifier.weight(1f))
            Text(selected.name, fontSize = 17.sp, color = MazutSecondary)
            Spacer(Modifier.width(6.dp))
            Icon(painterResource(R.drawable.ic_chevron_down), null, Modifier.size(14.dp), tint = MazutSecondary)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            GuitarTuning.ALL.forEach { t ->
                DropdownMenuItem(
                    text = { Text(t.name) },
                    trailingIcon = if (t == selected) ({
                        Icon(painterResource(R.drawable.ic_check), null, Modifier.size(18.dp), tint = MazutRed)
                    }) else null,
                    onClick = { open = false; onSelect(t) },
                )
            }
        }
    }
}

// ---- vežba ----

@Composable
private fun Drill(trainer: NoteTrainer) {
    val solvedFret = (trainer.phase as? NoteTrainer.Phase.Solved)?.fret
    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text("${trainer.targetNumber} / ${trainer.settings.notesPerRound}",
            fontSize = 15.sp, color = MazutSecondary, modifier = Modifier.padding(top = 12.dp))

        trainer.target?.let { t ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(t.name, fontSize = 96.sp, fontWeight = FontWeight.Bold,
                    color = if (solvedFret != null) SolvedGreen else Color.White)
                Text("on the ${ordinal(t.string)} string (${openName(trainer, t.string)})",
                    fontSize = 20.sp, color = MazutSecondary)
            }
            NoteFretboard(trainer.settings.tuning, trainer.settings.maxFret, t.string, solvedFret,
                Modifier.fillMaxWidth().height(150.dp))
        }

        Box(Modifier.height(30.dp), contentAlignment = Alignment.Center) {
            val heard = trainer.heardWrong
            when {
                solvedFret != null -> Text(
                    "✓  " + if (solvedFret == 0) "Open string" else "${ordinal(solvedFret)} fret",
                    fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = SolvedGreen,
                )
                heard != null -> Text(
                    "✕  Heard ${noteName(heard, withOctave = true)} — try again",
                    fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = WrongOrange,
                )
                else -> Text(
                    if (trainer.tuner.hasSignal) trainer.tuner.noteNameWithOctave else "Listening…",
                    fontSize = 15.sp, color = MazutSecondary,
                )
            }
        }

        trainer.tuner.failure?.let {
            Text(it, fontSize = 12.sp, color = Color(0xFFFF453A), textAlign = TextAlign.Center)
        }
        if (trainer.isPaused) {
            ProminentButton("Resume", null, trainer::resume, fontSize = 15)
        }

        Spacer(Modifier.weight(1f))
        OutlinedButton(
            onClick = trainer::endRound,
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                .padding(top = 16.dp, bottom = 16.dp + LocalBottomInset.current),
        ) {
            Text("End round", color = MazutRed, fontSize = 17.sp)
        }
    }
}

/**
 * Vrat kako ga tablatura čita: 1. žica (visoka E) gore. Ciljna žica je
 * istaknuta; kad se nota nađe, zelena tačka pokaže prag. iOS `FretboardView`.
 */
@Composable
private fun NoteFretboard(tuning: GuitarTuning, maxFret: Int, highlighted: Int, dotFret: Int?, modifier: Modifier) {
    val measurer = rememberMeasurer()
    Canvas(modifier) {
        val labelWidth = 22.dp.toPx()
        val width = size.width - labelWidth
        val rowHeight = size.height / 7
        val fretWidth = width / (maxFret + 1)
        fun y(string: Int) = rowHeight * string
        fun x(fret: Int) = labelWidth + fretWidth * (fret + 0.5f)

        drawInlays(0..maxFret, ::x, size.height / 2, rowHeight, 8.dp.toPx())

        for (fret in 0..maxFret) {
            val fx = labelWidth + fretWidth * (fret + 1)
            drawLine(
                Color.White.copy(alpha = if (fret == 0) 0.7f else 0.25f),
                Offset(fx, y(1)), Offset(fx, y(6)),
                if (fret == 0) 3.dp.toPx() else 1.dp.toPx(),
            )
        }
        for (string in 1..6) {
            val on = string == highlighted
            drawLine(
                if (on) MazutRed else Color.White.copy(alpha = 0.35f),
                Offset(labelWidth, y(string)), Offset(size.width, y(string)),
                if (on) 3.dp.toPx() else 1.dp.toPx(),
            )
            if (tuning.strings.size == 6) {
                centeredText(measurer, noteName(tuning.strings[6 - string]), Offset(labelWidth / 2, y(string)),
                    if (on) MazutRed else MazutSecondary, 11.sp, FontWeight.Bold)
            }
        }
        if (dotFret != null) drawCircle(SolvedGreen, 9.dp.toPx(), Offset(x(dotFret), y(highlighted)))
    }
}

// ---- rezultati ----

@Composable
private fun Results(trainer: NoteTrainer, onAgain: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        trainer.summary?.let { sum ->
            Column(Modifier.padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("${sum.firstTry} of ${sum.attempts.size}", fontSize = 56.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text("found on the first try", fontSize = 17.sp, color = MazutSecondary)
            }
            LearnCard(padding = 0.dp) {
                ResultRow("Time", seconds(sum.totalSeconds))
                HorizontalDivider(color = MazutSeparator)
                ResultRow("Per note", seconds(sum.averageSeconds))
                HorizontalDivider(color = MazutSeparator)
                ResultRow("Wrong notes", "${sum.wrongNotes}")
            }
            if (sum.toughest.isNotEmpty()) {
                LearnCard(padding = 14.dp, horizontal = Alignment.Start) {
                    Text("Took the longest", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    sum.toughest.forEach { a ->
                        Row(Modifier.fillMaxWidth()) {
                            Text("${a.target.name} · ${ordinal(a.target.string)} string",
                                fontSize = 15.sp, color = Color.White, modifier = Modifier.weight(1f))
                            Text(seconds(a.seconds), fontSize = 15.sp, color = MazutSecondary)
                        }
                    }
                }
            }
        }
        ProminentButton("Play again", null, onAgain, Modifier.fillMaxWidth())
        TextButton(onClick = trainer::endRound) { Text("Change settings", color = MazutRed, fontSize = 17.sp) }
        Spacer(Modifier.height(8.dp + LocalBottomInset.current))
    }
}

@Composable
private fun ResultRow(title: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text(title, fontSize = 17.sp, color = MazutSecondary, modifier = Modifier.weight(1f))
        Text(value, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
    }
}

private fun seconds(s: Double): String =
    if (s < 60) String.format(Locale.US, "%.1f s", s)
    else String.format(Locale.US, "%d:%02d", s.toInt() / 60, s.toInt() % 60)
