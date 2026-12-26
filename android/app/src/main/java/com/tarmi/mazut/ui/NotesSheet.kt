package com.tarmi.mazut.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.NoteSession
import com.tarmi.mazut.R
import com.tarmi.mazut.SongNote
import com.tarmi.mazut.TabFret
import com.tarmi.mazut.TabInstrument
import com.tarmi.mazut.TabStep
import com.tarmi.mazut.TabTechnique
import kotlinx.coroutines.delay

private val SheetColor = Color(0xFF1C1B1F)
private val WarnOrange = Color(0xFFFF9F0A)
private const val INSTRUMENT_KEY = "noteInstrument"

/** „0:32.0 – 0:41.5“, samo vreme za tačku, ili „Whole song“. */
internal fun placeText(note: SongNote): String {
    val start = note.start ?: return "Whole song"
    return note.end?.let { "${preciseClock(start)} – ${preciseClock(it)}" } ?: preciseClock(start)
}

/**
 * Beleške pesme iz plejera — iOS `SongNotesSheet`. Na iOS-u plejer ostaje
 * dostupan iza prozora; ovde je prozor modalan (kao krug kvinti), pa editor zato
 * ima svoje puštanje i povratak na početak dela.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotesSheet(
    /** Otvori odmah ovu belešku (dodir na traku u liniji vremena); null = lista. */
    initial: SongNote?,
    loop: Pair<Double, Double>?,
    position: () -> Double,
    playing: Boolean,
    onTogglePlay: () -> Unit,
    onGoTo: (SongNote) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = SheetColor,
    ) {
        NotesPanel(initial, loop, position, playing, onTogglePlay, onGoTo)
    }
}

/** Sadržaj prozora: lista, ili editor jedne beleške. */
@Composable
internal fun NotesPanel(
    initial: SongNote?,
    loop: Pair<Double, Double>?,
    position: () -> Double,
    playing: Boolean,
    onTogglePlay: () -> Unit,
    onGoTo: (SongNote) -> Unit,
) {
    var open by remember { mutableStateOf(initial) }
    val prefs = LocalContext.current.getSharedPreferences("mazut", android.content.Context.MODE_PRIVATE)
    val note = open
    // Editor uvek kreće od vrha (tablatura i vrat), a lista ostaje gde je bila.
    val listScroll = rememberScrollState()
    val editorScroll = key(note?.id) { rememberScrollState() }
    Column(
        Modifier.fillMaxWidth().imePadding().verticalScroll(if (note == null) listScroll else editorScroll)
            .padding(horizontal = 16.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (note == null) {
            NoteList(
                loop, position,
                instrument = { TabInstrument.of(prefs.getString(INSTRUMENT_KEY, null)) ?: TabInstrument.GUITAR },
                onNew = { open = it },
                onOpen = { onGoTo(it); open = it },
            )
        } else {
            key(note.id) {
                NoteEditor(
                    initial = note, loop = loop, playing = playing,
                    onTogglePlay = onTogglePlay, onGoTo = onGoTo,
                    onInstrument = { prefs.edit().putString(INSTRUMENT_KEY, it.key).apply() },
                    onBack = { open = null },
                )
            }
        }
    }
}

// ---- lista ----

@Composable
private fun NoteList(
    loop: Pair<Double, Double>?,
    position: () -> Double,
    instrument: () -> TabInstrument,
    onNew: (SongNote) -> Unit,
    onOpen: (SongNote) -> Unit,
) {
    // Bez petlje beleška ide na trenutno mesto, a pesma može da svira.
    var now by remember { mutableDoubleStateOf(position()) }
    LaunchedEffect(loop == null) {
        while (loop == null) { now = position(); delay(100) }
    }
    fun here() = SongNote(start = loop?.first ?: now, end = loop?.second, instrument = instrument())

    Text(
        "Notes", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
    )
    Column(Modifier.clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.06f))) {
        NewNoteRow("New note for the whole song", R.drawable.ic_doc) { onNew(SongNote(instrument = instrument())) }
        HorizontalDivider(Modifier.padding(start = 50.dp), color = MazutSeparator)
        NewNoteRow("New note at ${placeText(here())}", R.drawable.ic_plus) { onNew(here()) }
    }
    Text(
        if (loop != null) "The second one is tied to the A–B loop."
        else "Set an A–B loop to tie a note to a whole part.",
        fontSize = 13.sp, color = MazutSecondary, modifier = Modifier.padding(horizontal = 14.dp),
    )
    if (NoteSession.lostSome) {
        Warning("Some notes for this song couldn't be read. Their file is kept, but they aren't shown here.")
        TextButton(onClick = { NoteSession.acknowledgeLost() }) {
            Text("OK, don't show this again", color = Color.White, fontSize = 13.sp)
        }
    }
    if (NoteSession.saveFailed) Warning(SAVE_FAILED)
    NoteSession.notes.forEach { note ->
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color.White.copy(alpha = 0.06f))
                .clickable(onClickLabel = if (note.end == null) "Open the note" else "Loop this part and open the note") {
                    onOpen(note)
                }
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row {
                Text(placeText(note), fontSize = 12.sp, color = MazutSecondary, modifier = Modifier.weight(1f))
                if (note.steps.isNotEmpty()) Text(note.instrument.label, fontSize = 12.sp, color = MazutSecondary)
            }
            if (note.steps.isNotEmpty()) TabStaff(note, cursor = null)
            if (note.text.isNotBlank()) {
                Text(note.text, fontSize = 15.sp, color = Color.White, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun NewNoteRow(text: String, icon: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, tint = MazutRed, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
    }
}

private const val SAVE_FAILED = "The last change couldn't be saved."

@Composable
private fun Warning(text: String) {
    Text(text, fontSize = 13.sp, color = WarnOrange, modifier = Modifier.padding(horizontal = 14.dp))
}

// ---- editor ----

@Composable
private fun NoteEditor(
    initial: SongNote,
    loop: Pair<Double, Double>?,
    playing: Boolean,
    onTogglePlay: () -> Unit,
    onGoTo: (SongNote) -> Unit,
    onInstrument: (TabInstrument) -> Unit,
    onBack: () -> Unit,
) {
    val songDir = remember { NoteSession.songDir }
    var note by remember { mutableStateOf(initial) }
    /** Izabrana kolona (-1 = ispred prve): nove note idu iza nje. */
    var cursor by remember { mutableIntStateOf(initial.steps.size - 1) }
    /** Uključeno: dodiri dodaju u izabranu kolonu umesto da počnu novu. */
    var chordMode by remember { mutableStateOf(false) }
    /** U pisanju akorda: sledeći dodir počinje nov akord. */
    var startsNewChord by remember { mutableStateOf(false) }
    /** U akordu: žica na koju idu tehnike (null = sve note). */
    var techniqueString by remember(cursor) { mutableStateOf<Int?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    // Svaka izmena se čuva odmah — prozor može da se zatvori bilo kad.
    fun change(new: SongNote) { note = new; NoteSession.save(new, songDir) }
    fun apply(edit: SongNote.Edit) { cursor = edit.cursor; change(edit.note) }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconAction(R.drawable.ic_chevron_left, "Back to all notes", onBack)
        Text(
            placeText(note), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
            textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(1f),
        )
        if (note.start != null) {
            IconAction(R.drawable.ic_back_to_a, "Back to the start of the part") { onGoTo(note) }
        }
        IconAction(if (playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing) "Pause" else "Play", onTogglePlay)
    }

    TabStaff(note, cursor) { cursor = it; startsNewChord = false }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Chip("Chord", chordMode) { chordMode = !chordMode; startsNewChord = false }
        if (chordMode) Chip("Next", startsNewChord) { startsNewChord = true }
        Chip("Bar", false) { apply(note.insertBar(cursor)); startsNewChord = false }
        Spacer(Modifier.weight(1f))
        val canDelete = cursor in note.steps.indices
        TextButton(
            enabled = canDelete,
            onClick = {
                apply(note.delete(cursor))
                startsNewChord = chordMode       // kao u dodiru na vrat, ispod
            },
        ) {
            Icon(
                painterResource(R.drawable.ic_backspace), "Delete the selected column",
                tint = if (canDelete) Color.White else MazutTertiary, modifier = Modifier.size(24.dp),
            )
        }
    }

    TabFretboard(
        note.instrument,
        selected = if (startsNewChord) null else note.steps.getOrNull(cursor),
    ) { string, fret ->
        if (chordMode && !startsNewChord) {
            val edit = note.toggle(fret, string, cursor)
            // Skinuta je i poslednja nota: sledeća zamenjuje taj akord, ne ide u prethodni.
            startsNewChord = edit.note.steps.size < note.steps.size
            apply(edit)
        } else {
            apply(note.insert(fret, string, cursor))
            startsNewChord = false
        }
    }

    TechniqueGrid(note, cursor, techniqueString, onString = { techniqueString = it }) { t, string ->
        change(note.toggleTechnique(t, cursor, string))
    }

    OutlinedTextField(
        value = note.text,
        onValueChange = { change(note.copy(text = it)) },
        placeholder = { Text("Remarks, e.g. “second time ends on the 7th fret”", color = MazutSecondary) },
        minLines = 2, maxLines = 8,
        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = MazutRed, cursorColor = MazutRed),
        modifier = Modifier.fillMaxWidth(),
    )
    if (NoteSession.saveFailed) Warning(SAVE_FAILED)

    // Tablatura na tankim žicama nema gde na basu.
    val canSwitch = TabInstrument.entries.all(note::fits)
    Segmented(
        options = TabInstrument.entries, selected = note.instrument, enabled = canSwitch,
        onSelect = { change(note.copy(instrument = it)); onInstrument(it) },
    ) { i, _ ->
        Text(i.label, fontSize = 13.sp, fontWeight = FontWeight.Medium,
            color = if (canSwitch) Color.White else MazutTertiary)
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (loop != null && (loop.first != note.start || loop.second != note.end)) {
            TextButton(onClick = { change(note.copy(start = loop.first, end = loop.second)) }) {
                Text("Move the note to the current A–B loop", color = Color.White, fontSize = 14.sp)
            }
        }
        if (note.start != null) {
            TextButton(onClick = { change(note.copy(start = null, end = null)) }) {
                Text("Make it a note for the whole song", color = Color.White, fontSize = 14.sp)
            }
        }
        if (NoteSession.notes.any { it.id == note.id }) {
            TextButton(onClick = { confirmDelete = true }) {
                Text("Delete note", color = Color(0xFFFF453A), fontSize = 14.sp)
            }
        }
    }

    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete this note?") },
        confirmButton = {
            TextButton(onClick = { confirmDelete = false; NoteSession.delete(note, songDir); onBack() }) {
                Text("Delete", color = Color(0xFFFF453A))
            }
        },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel", color = Color.White) } },
    )
}

@Composable
private fun IconAction(icon: Int, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(painterResource(icon), contentDescription = label, tint = Color.White, modifier = Modifier.size(20.dp))
    }
}

/** Tehnike za izabranu kolonu, po četiri u redu, ispod vrata. */
@Composable
private fun TechniqueGrid(
    note: SongNote, cursor: Int, wanted: Int?,
    onString: (Int?) -> Unit, onToggle: (TabTechnique, Int?) -> Unit,
) {
    val notes = note.steps.getOrNull(cursor)?.frets ?: emptyList()
    // Žica čija je nota u međuvremenu skinuta iz akorda = sve.
    val string = wanted?.takeIf { w -> notes.any { it.string == w } }
    val names = note.instrument.strings
    if (notes.size > 1) {
        var menu by remember { mutableStateOf(false) }
        Box {
            Row(
                Modifier.clip(CircleShape).border(1.dp, Color.White.copy(alpha = 0.3f), CircleShape)
                    .clickable(role = Role.DropdownList) { menu = true }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (string == null) "On all strings" else "On the ${names[string]} string",
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                Spacer(Modifier.width(6.dp))
                Icon(painterResource(R.drawable.ic_chevron_down), null, tint = Color.White, modifier = Modifier.size(12.dp))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("All strings") }, onClick = { onString(null); menu = false })
                notes.reversed().forEach { n ->
                    DropdownMenuItem(
                        text = { Text("${names[n.string]} string, fret ${n.fret}") },
                        onClick = { onString(n.string); menu = false },
                    )
                }
            }
        }
    }
    val enabled = notes.isNotEmpty()
    Column(Modifier.alpha(if (enabled) 1f else 0.4f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TabTechnique.entries.chunked(4).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { t ->
                    val on = note.has(t, cursor, string)
                    Column(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 52.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (on) MazutRed else Color.White.copy(alpha = 0.1f))
                            .clickable(enabled = enabled, role = Role.Button) { onToggle(t, string) }
                            .semantics(mergeDescendants = true) { contentDescription = t.label; selected = on }
                            .padding(horizontal = 2.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(t.symbol, fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold,
                            color = Color.White, maxLines = 1, modifier = Modifier.clearAndSetSemantics { })
                        Text(t.label, fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.sp,
                            color = if (on) Color.White else MazutSecondary, textAlign = TextAlign.Center,
                            maxLines = 2, modifier = Modifier.clearAndSetSemantics { })
                    }
                }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

// ---- tablatura ----

private val STAFF_ROW = 18.dp
private val ABOVE_ROW = 14.dp

/** Tablatura po kolonama, tanka žica gore. Sa `cursor` se kolone mogu birati. */
@Composable
private fun TabStaff(note: SongNote, cursor: Int?, onSelect: (Int) -> Unit = {}) {
    val names = note.instrument.strings
    fun above(s: TabStep) = TabTechnique.entries
        .filter { t -> t.above != null && s.frets.any { t in it.techniques } }.joinToString(" ") { it.above!! }
    // Mesto za „PM“, „T“… U listi samo ako ih ima; u editoru uvek, da prva
    // oznaka ne pomeri mrežu ispod prsta.
    val aboveH = if (cursor != null || note.steps.any { above(it).isNotEmpty() }) ABOVE_ROW else 0.dp

    val state = rememberLazyListState()
    LaunchedEffect(cursor, note.steps.size) {
        if (cursor == null || cursor !in note.steps.indices) return@LaunchedEffect
        withFrameNanos { }                              // raspored sa novom kolonom
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == cursor }
        if (item == null || item.offset < 0 || item.offset + item.size > info.viewportEndOffset) {
            state.scrollToItem(cursor, -(info.viewportEndOffset * 0.7f).toInt())
        }
    }

    Row(Modifier.fillMaxWidth().height(STAFF_ROW * names.size + aboveH)) {
        // Imena žica; dodir na njih stavlja kursor ispred prve kolone.
        Column(
            Modifier
                .padding(top = aboveH)
                .then(if (cursor == null) Modifier.clearAndSetSemantics { } else Modifier
                    .clickable { onSelect(-1) }
                    .clearAndSetSemantics {
                        contentDescription = "Start of the tab"
                        role = Role.Button
                        onClick { onSelect(-1); true }
                    }),
        ) {
            names.reversed().forEach { name ->
                Box(Modifier.size(20.dp, STAFF_ROW), contentAlignment = Alignment.Center) {
                    Text(name, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold,
                        color = if (cursor == -1) MazutRed else MazutSecondary)
                }
            }
        }
        LazyRow(
            state = state,
            userScrollEnabled = cursor != null,        // u listi dodir pripada redu
            modifier = Modifier.weight(1f).fillMaxHeight().drawBehind {
                val row = STAFF_ROW.toPx()
                for (s in names.indices) {
                    val y = aboveH.toPx() + row * (s + 0.5f)
                    drawLine(Color.White.copy(alpha = 0.25f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                }
            },
        ) {
            itemsIndexed(note.steps) { i, step ->
                val on = cursor == i
                val label = if (step.isBar) "Bar line" else step.frets.joinToString(", ") { n ->
                    (listOf("${names[n.string].uppercase()} string " + if (n.fret == 0) "open" else "fret ${n.fret}") +
                        n.techniques.map { it.label }).joinToString(" ")
                }
                Column(
                    Modifier
                        .fillMaxHeight()
                        .widthIn(min = if (step.isBar) 20.dp else 28.dp)
                        .background(if (on) MazutRed.copy(alpha = 0.45f) else Color.Transparent, RoundedCornerShape(4.dp))
                        .then(if (cursor == null) Modifier else Modifier.clickable { onSelect(i) })
                        .clearAndSetSemantics {
                            contentDescription = label
                            if (cursor != null) {
                                selected = on
                                role = Role.Button
                                onClick { onSelect(i); true }
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (step.isBar) {
                        Box(
                            Modifier.padding(top = aboveH + STAFF_ROW / 2)
                                .size(1.5.dp, STAFF_ROW * (names.size - 1))
                                .background(Color.White.copy(alpha = if (on) 1f else 0.6f))
                        )
                    } else {
                        if (aboveH > 0.dp) Box(Modifier.height(aboveH), contentAlignment = Alignment.Center) {
                            Text(above(step), fontSize = 10.sp, lineHeight = 12.sp, color = MazutSecondary, maxLines = 1)
                        }
                        for (s in names.indices.reversed()) {
                            Box(Modifier.height(STAFF_ROW), contentAlignment = Alignment.Center) {
                                step.frets.firstOrNull { it.string == s }?.let { n ->
                                    Text(
                                        noteText(note, i, n), fontSize = 14.sp, lineHeight = 17.sp,
                                        fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, softWrap = false,
                                        // Podloga prekida liniju žice iza broja.
                                        modifier = Modifier.background(SheetColor, RoundedCornerShape(3.dp))
                                            .padding(horizontal = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Nota kako se piše u tablaturi: „/7“, „h5“, „7~“, „7↑1“, „x“, „<12>“. */
private fun noteText(note: SongNote, column: Int, n: TabFret) = buildAnnotatedString {
    val small = SpanStyle(fontSize = 11.sp)
    fun has(t: TabTechnique) = t in n.techniques
    note.linkSign(column, n.string)?.let { withStyle(small) { append(it) } }
    append(if (has(TabTechnique.DEAD)) "x" else if (has(TabTechnique.HARMONIC)) "<${n.fret}>" else "${n.fret}")
    withStyle(small) {
        if (has(TabTechnique.BEND_HALF)) append("↑½")
        if (has(TabTechnique.BEND_FULL)) append("↑1")
        if (has(TabTechnique.BEND_RELEASE)) append("↑1↓")
        if (has(TabTechnique.VIBRATO)) append("~")
        if (has(TabTechnique.SLIDE_OUT)) append("\\")
    }
}

// ---- vrat ----

private const val TOP_FRET = 24
private val NECK_ROW = 34.dp
private val FRET_WIDTH = 48.dp

/** Vrat po kome se dodiruje, tanka žica gore: prazne žice stoje levo, pragovi klize. */
@Composable
private fun TabFretboard(instrument: TabInstrument, selected: TabStep?, onTap: (string: Int, fret: Int) -> Unit) {
    val names = instrument.strings
    @Composable fun Cell(string: Int, fret: Int, modifier: Modifier) {
        val on = selected?.fretOn(string) == fret
        // Brojanje svirača: prva žica je najtanja.
        val label = "${names[string].uppercase()} string ${names.size - string}, " +
            if (fret == 0) "open" else "fret $fret"
        Box(
            modifier.height(NECK_ROW)
                .clickable(role = Role.Button) { onTap(string, fret) }
                .semantics { contentDescription = label; this.selected = on },
            contentAlignment = Alignment.Center,
        ) {
            if (on) Box(Modifier.size(27.dp).background(MazutRed, CircleShape))
            if (on || fret == 0) Text(
                if (fret == 0) names[string] else "$fret",
                fontSize = 13.sp, fontWeight = FontWeight.Bold,
                color = if (on) Color.White else MazutSecondary, modifier = Modifier.clearAndSetSemantics { },
            )
        }
    }
    Row(Modifier.fillMaxWidth()) {
        Column { for (s in names.indices.reversed()) Cell(s, 0, Modifier.width(40.dp)) }
        Box(Modifier.size(3.dp, NECK_ROW * names.size).background(Color.White.copy(alpha = 0.75f)))
        Column(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
            Column(Modifier.drawBehind {
                val w = FRET_WIDTH.toPx()
                val h = NECK_ROW.toPx()
                for (f in 1..TOP_FRET) drawLine(
                    Color.White.copy(alpha = 0.25f), Offset(f * w, h / 2), Offset(f * w, size.height - h / 2), 1.dp.toPx())
                drawInlays(1..TOP_FRET, { (it - 0.5f) * w }, size.height / 2, h, 9.dp.toPx())
                for (s in names.indices) drawLine(
                    Color.White.copy(alpha = 0.4f), Offset(0f, (s + 0.5f) * h), Offset(size.width, (s + 0.5f) * h), 1.dp.toPx())
            }) {
                for (s in names.indices.reversed()) Row { for (f in 1..TOP_FRET) Cell(s, f, Modifier.width(FRET_WIDTH)) }
            }
            Row(Modifier.clearAndSetSemantics { }) {
                for (f in 1..TOP_FRET) Text(
                    "$f", fontSize = 11.sp, color = MazutSecondary, textAlign = TextAlign.Center,
                    modifier = Modifier.width(FRET_WIDTH),
                )
            }
        }
    }
}
