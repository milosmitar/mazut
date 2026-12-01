package com.tarmi.mazut.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.LearningClip
import com.tarmi.mazut.LearningFolder
import com.tarmi.mazut.LearningStore
import com.tarmi.mazut.R
import com.tarmi.mazut.YouTube

/** Ugrađena vežba iz odeljka „Practice“ — iOS `practiceSection`. */
private class Drill(val key: String, val title: String, val subtitle: String, @DrawableRes val icon: Int)

private val DRILLS = listOf(
    Drill("chords", "Chords", "Tap a chord to see how it is fingered", R.drawable.ic_chords),
    Drill("circle", "Circle of Fifths", "Keys, their signatures and the chords in each", R.drawable.ic_circle_fifths),
    Drill("scales", "Scales", "Every position of a scale, in any key", R.drawable.ic_scales),
    Drill("notes", "Find the Note", "Play the note the app names, on the string it names", R.drawable.ic_guitar),
)

/**
 * Tab „Learning“ — iOS `LearningTab`: koren je folder kao svaki drugi
 * (podfolderi + stavke), samo što iznad njih stoji odeljak „Practice“.
 * Podfolderi se otvaraju **unutar taba** (iOS `NavigationLink`), pa traka sa
 * tabovima ostaje i „natrag“ se penje za jedan nivo.
 *
 * Razlike od iOS-a (sledeća faza): stavke su samo YouTube linkovi i otvaraju
 * se u aplikaciji YouTube / pregledaču — app nema dozvolu INTERNET, pa nema ni
 * ugrađenog plejera, sličica ni automatskog naslova (naslov se upiše pri
 * dodavanju). Video/foto/dokument još ne postoje. Četiri vežbe su preslikane
 * sa iOS-a (`ChordsScreen`, `CircleOfFifthsScreen`, `ScalesScreen`,
 * `NoteTrainerScreen`).
 */
@Composable
fun LearningScreen(
    root: LearningFolder,
    onChange: (LearningFolder) -> Unit,
    /** adb `--es learn chords|circle|scales|notes`: otvori tu vežbu. */
    requestDrill: MutableState<String?> = mutableStateOf(null),
    /** adb `--ez notesstart true`: runda „Find the Note“ kreće sama. */
    autoStartNotes: Boolean = false,
) {
    // Putanja kao string id-jeva razdvojenih „/“: `rememberSaveable` ga čuva
    // kroz rotaciju bez sopstvenog Saver-a.
    var pathText by rememberSaveable { mutableStateOf("") }
    var openDrill by rememberSaveable { mutableStateOf<String?>(null) }

    val path = pathText.split('/').filter { it.isNotEmpty() }
    // Folder obrisan ispod nas (npr. sa nivoa iznad) — vrati se na koren.
    val folder = LearningStore.folderAt(path, root)
    LaunchedEffect(folder == null) { if (folder == null) pathText = "" }

    LaunchedEffect(requestDrill.value) {
        requestDrill.value?.let { key ->
            if (DRILLS.any { it.key == key }) openDrill = key
            requestDrill.value = null
        }
    }

    val drill = DRILLS.firstOrNull { it.key == openDrill }
    when {
        drill != null -> {
            val back = { openDrill = null }
            BackHandler(onBack = back)
            when (drill.key) {
                "chords" -> ChordsScreen(back)
                "circle" -> CircleOfFifthsScreen(back)
                "scales" -> ScalesScreen(back)
                else -> NoteTrainerScreen(back, autoStart = autoStartNotes)
            }
        }
        folder != null -> {
            if (path.isNotEmpty()) BackHandler { pathText = path.dropLast(1).joinToString("/") }
            FolderScreen(
                path = path,
                folder = folder,
                root = root,
                onChange = onChange,
                onOpenFolder = { pathText = (path + it.id).joinToString("/") },
                onOpenDrill = { openDrill = it.key },
                onBack = { pathText = path.dropLast(1).joinToString("/") },
            )
        }
    }
}

@Composable
private fun FolderScreen(
    path: List<String>,
    folder: LearningFolder,
    root: LearningFolder,
    onChange: (LearningFolder) -> Unit,
    onOpenFolder: (LearningFolder) -> Unit,
    onOpenDrill: (Drill) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val isRoot = path.isEmpty()

    var creatingFolder by remember { mutableStateOf(false) }
    var addingYouTube by remember { mutableStateOf(false) }
    var renamingFolder by remember { mutableStateOf<LearningFolder?>(null) }
    var deletingFolder by remember { mutableStateOf<LearningFolder?>(null) }
    var renamingClip by remember { mutableStateOf<LearningClip?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun edit(change: (LearningFolder) -> LearningFolder) = onChange(LearningStore.mutate(path, root, change))

    fun open(clip: LearningClip) {
        if (clip.kind != "youtube") {
            error = "This item's file isn't on this device."
            return
        }
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, YouTube.watchUri(clip.value)))
        } catch (_: ActivityNotFoundException) {
            error = "No app on this phone can open YouTube links."
        }
    }

    val addMenu: @Composable RowScope.() -> Unit = {
        AddMenu(onNewFolder = { creatingFolder = true }, onYouTube = { addingYouTube = true })
    }

    Column(Modifier.fillMaxSize()) {
        if (isRoot) TabHeader("Learning", addMenu)
        else SubHeader(folder.name, onBack, addMenu)

        val empty = folder.subfolders.isEmpty() && folder.clips.isEmpty()
        // Koren uvek ima listu — u njoj su vežbe.
        if (empty && !isRoot) {
            FolderEmpty(onNewFolder = { creatingFolder = true }, onYouTube = { addingYouTube = true })
            return@Column
        }

        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp + LocalBottomInset.current)) {
            if (isRoot) {
                item { SectionLabel("Practice") }
                items(DRILLS, key = { "drill:" + it.key }) { d ->
                    LearningRow(
                        leading = { RowIcon(d.icon) },
                        title = d.title,
                        subtitle = d.subtitle,
                        onClick = { onOpenDrill(d) },
                    )
                    RowDivider()
                }
                if (empty) {
                    item {
                        Text(
                            "Add your own folders or YouTube links with +.",
                            fontSize = 13.sp, color = MazutSecondary,
                            modifier = Modifier.padding(horizontal = TabSide, vertical = 8.dp),
                        )
                    }
                }
            }
            if (folder.subfolders.isNotEmpty()) {
                item { SectionLabel("Folders") }
                items(folder.subfolders, key = { "folder:" + it.id }) { sub ->
                    LearningRow(
                        leading = { RowIcon(R.drawable.ic_folder) },
                        title = sub.name,
                        subtitle = summary(sub),
                        onClick = { onOpenFolder(sub) },
                        menu = { close ->
                            RenameDeleteItems(
                                onRename = { close(); renamingFolder = sub },
                                onDelete = { close(); deletingFolder = sub },
                            )
                        },
                    )
                    RowDivider()
                }
            }
            if (folder.clips.isNotEmpty()) {
                item { SectionLabel("Items") }
                items(folder.clips, key = { "clip:" + it.id }) { clip ->
                    LearningRow(
                        leading = { ClipThumbnail(clip) },
                        title = clip.title,
                        subtitle = kindLabel(clip.kind),
                        subtitleIcon = kindIcon(clip.kind),
                        onClick = { open(clip) },
                        menu = { close ->
                            RenameDeleteItems(
                                onRename = { close(); renamingClip = clip },
                                // Stavka se briše bez pitanja, kao iOS prevlačenje.
                                onDelete = {
                                    close()
                                    onChange(
                                        LearningStore.mutate(path, root) { f ->
                                            f.copy(clips = f.clips.filter { it.id != clip.id })
                                        }.let { it.copy(deletedIds = it.deletedIds + clip.id) }
                                    )
                                },
                            )
                        },
                    )
                    RowDivider()
                }
            }
        }
    }

    if (creatingFolder) {
        NameDialog(
            title = "New Folder", confirm = "Create", initial = "",
            onDismiss = { creatingFolder = false },
            onConfirm = { name ->
                edit { it.copy(subfolders = it.subfolders + LearningStore.newFolder(name)) }
                creatingFolder = false
            },
        )
    }
    if (addingYouTube) {
        YouTubeDialog(
            onDismiss = { addingYouTube = false },
            onAdd = { link, title ->
                val id = YouTube.videoId(link)
                if (id == null) {
                    error = "That doesn't look like a YouTube link."
                } else {
                    val clip = LearningStore.newYouTubeClip(id)
                        .let { c -> c.copy(title = title.trim().ifEmpty { c.title }) }
                    edit { it.copy(clips = it.clips + clip) }
                }
                addingYouTube = false
            },
        )
    }
    renamingFolder?.let { sub ->
        NameDialog(
            title = "Rename Folder", confirm = "Save", initial = sub.name,
            onDismiss = { renamingFolder = null },
            onConfirm = { name ->
                edit { f ->
                    f.copy(subfolders = f.subfolders.map {
                        if (it.id == sub.id) it.copy(name = name.trim().ifEmpty { sub.name }) else it
                    })
                }
                renamingFolder = null
            },
        )
    }
    renamingClip?.let { clip ->
        NameDialog(
            title = "Edit Title", confirm = "Save", initial = clip.title,
            onDismiss = { renamingClip = null },
            onConfirm = { name ->
                edit { f ->
                    f.copy(clips = f.clips.map {
                        if (it.id == clip.id) it.copy(title = name.trim().ifEmpty { clip.title }) else it
                    })
                }
                renamingClip = null
            },
        )
    }
    deletingFolder?.let { sub ->
        AlertDialog(
            onDismissRequest = { deletingFolder = null },
            title = { Text("Delete “${sub.name}”?") },
            text = { Text("Everything inside it is deleted too.") },
            confirmButton = {
                TextButton(onClick = {
                    onChange(
                        LearningStore.mutate(path, root) { f ->
                            f.copy(subfolders = f.subfolders.filter { it.id != sub.id })
                        }.let { it.copy(deletedIds = it.deletedIds + sub.allIds) }
                    )
                    deletingFolder = null
                }) { Text("Delete", color = MazutRed) }
            },
            dismissButton = { TextButton(onClick = { deletingFolder = null }) { Text("Cancel") } },
        )
    }
    error?.let { message ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Error") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } },
        )
    }
}

/** Dugme „+“ sa menijem — iOS `addMenu` (bez videa/fotografije/dokumenta, za sada). */
@Composable
private fun AddMenu(onNewFolder: () -> Unit, onYouTube: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(
                painterResource(R.drawable.ic_plus), contentDescription = "Add",
                tint = Color.White, modifier = Modifier.size(22.dp),
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("New Folder") },
                leadingIcon = { Icon(painterResource(R.drawable.ic_folder_plus), null, Modifier.size(20.dp)) },
                onClick = { open = false; onNewFolder() },
            )
            HorizontalDivider(color = MazutSeparator)
            DropdownMenuItem(
                text = { Text("YouTube") },
                leadingIcon = { Icon(painterResource(R.drawable.ic_youtube), null, Modifier.size(20.dp)) },
                onClick = { open = false; onYouTube() },
            )
        }
    }
}

@Composable
private fun ColumnScope.RenameDeleteItems(onRename: () -> Unit, onDelete: () -> Unit) {
    DropdownMenuItem(
        text = { Text("Rename") },
        leadingIcon = { Icon(painterResource(R.drawable.ic_pencil), null, Modifier.size(20.dp)) },
        onClick = onRename,
    )
    DropdownMenuItem(
        text = { Text("Delete", color = MazutRed) },
        leadingIcon = { Icon(painterResource(R.drawable.ic_trash), null, Modifier.size(20.dp), tint = MazutRed) },
        onClick = onDelete,
    )
}

/**
 * Red liste — iOS `row` (ikonica, naslov, red ispod) i `clipRow` (sličica +
 * vrsta stavke). Dugi pritisak otvara meni, Android zamena za iOS prevlačenje.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LearningRow(
    leading: @Composable () -> Unit,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    @DrawableRes subtitleIcon: Int? = null,
    menu: (@Composable ColumnScope.(close: () -> Unit) -> Unit)? = null,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = if (menu != null) ({ open = true }) else null,
                )
                .padding(horizontal = TabSide, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leading()
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title, fontSize = 17.sp, color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (subtitleIcon != null) {
                        Icon(painterResource(subtitleIcon), null, Modifier.size(12.dp), tint = MazutSecondary)
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(subtitle, fontSize = 12.sp, color = MazutSecondary, maxLines = 2)
                }
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                painterResource(R.drawable.ic_chevron_right), null,
                tint = MazutTertiary, modifier = Modifier.size(14.dp),
            )
        }
        if (menu != null) {
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                menu { open = false }
            }
        }
    }
}

@Composable
private fun RowIcon(@DrawableRes icon: Int) {
    // Ista širina kao sličica stavke, da naslovi svih redova stoje u istoj koloni.
    Box(Modifier.width(44.dp), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, tint = MazutRed, modifier = Modifier.size(24.dp))
    }
}

/** iOS `clipThumbnail` bez slike sa mreže: siva pločica sa ikonicom vrste. */
@Composable
private fun ClipThumbnail(clip: LearningClip) {
    Box(
        Modifier
            .size(44.dp)
            .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(kindIcon(clip.kind)), null,
            tint = if (clip.kind == "youtube") MazutRed else MazutSecondary,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun RowDivider() {
    HorizontalDivider(Modifier.padding(start = TabSide + 58.dp, end = TabSide), color = MazutSeparator)
}

/** Prazan podfolder — iOS `emptyState`. */
@Composable
private fun FolderEmpty(onNewFolder: () -> Unit, onYouTube: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 40.dp).padding(bottom = LocalBottomInset.current),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(painterResource(R.drawable.ic_tray), null, tint = MazutSecondary, modifier = Modifier.size(56.dp))
        Spacer(Modifier.height(16.dp))
        Text("Empty folder", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(Modifier.height(8.dp))
        Text(
            "Add a subfolder or a YouTube link.",
            fontSize = 15.sp, color = MazutSecondary, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ProminentButton("Folder", R.drawable.ic_plus, onNewFolder, fontSize = 15)
            ProminentButton("YouTube", R.drawable.ic_plus, onYouTube, fontSize = 15)
        }
    }
}

/** iOS „Add from YouTube“; ovde i naslov, jer app ne sme na mrežu da ga sam pročita. */
@Composable
private fun YouTubeDialog(onDismiss: () -> Unit, onAdd: (link: String, title: String) -> Unit) {
    var link by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add from YouTube") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Paste a link to a YouTube video.", color = MazutSecondary)
                NameField(link, { link = it }, "YouTube link")
                NameField(title, { title = it }, "Title (optional)")
            }
        },
        confirmButton = {
            TextButton(onClick = { onAdd(link, title) }, enabled = link.isNotBlank()) {
                Text("Add", color = if (link.isNotBlank()) MazutRed else MazutTertiary)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun summary(f: LearningFolder): String {
    val parts = mutableListOf<String>()
    if (f.subfolders.isNotEmpty()) {
        parts += "${f.subfolders.size} ${if (f.subfolders.size == 1) "folder" else "folders"}"
    }
    if (f.clips.isNotEmpty()) {
        parts += "${f.clips.size} ${if (f.clips.size == 1) "item" else "items"}"
    }
    return if (parts.isEmpty()) "Empty" else parts.joinToString(" · ")
}

private fun kindLabel(kind: String) = when (kind) {
    "video" -> "Video"
    "image" -> "Photo"
    "document" -> "Document"
    else -> "YouTube"
}

@DrawableRes
private fun kindIcon(kind: String) = when (kind) {
    "video" -> R.drawable.ic_video
    "image" -> R.drawable.ic_photo
    "document" -> R.drawable.ic_doc
    else -> R.drawable.ic_youtube
}
