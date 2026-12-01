package com.tarmi.mazut.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.CachedSong
import com.tarmi.mazut.Playlist
import com.tarmi.mazut.PlaylistStore
import com.tarmi.mazut.R

/** Izvođač sa brojem pesama — automatska grupa u tabu Playlists. */
class ArtistGroup(val key: String, val name: String, val count: Int)

/**
 * Izvođači A–Z, samo prepoznate pesme — iOS `artistGroups`. Ključ je ime malim
 * slovima, pa „Queen“ i „QUEEN“ završe u istoj grupi.
 */
fun artistGroups(songs: List<CachedSong>): List<ArtistGroup> =
    songs.filter { it.artist.isNotEmpty() }
        .groupBy { it.artist.lowercase() }
        .map { (key, list) -> ArtistGroup(key, list.first().artist, list.size) }
        .sortedBy { it.name.lowercase() }

/**
 * Tab „Playlists“ — iOS `playlistsTab`: korisničke plejliste i, ispod njih,
 * automatska grupa po izvođaču. Detalj plejliste i izvođača se otvara **unutar
 * taba** (iOS `NavigationLink` u `NavigationStack`-u taba), pa traka sa
 * tabovima ostaje vidljiva i povratak vraća baš na ovu listu.
 *
 * Pesme se u plejlistu dodaju iz taba Songs (dugi pritisak → „Add to
 * playlist“), kao što se na iOS-u dodaju prevlačenjem udesno.
 */
@Composable
fun PlaylistsScreen(
    playlists: List<Playlist>,
    songs: List<CachedSong>,
    onChange: (List<Playlist>) -> Unit,
    onPlay: (song: CachedSong, queue: List<CachedSong>, delaySeconds: Int) -> Unit,
) {
    var openPlaylist by rememberSaveable { mutableStateOf<String?>(null) }
    var openArtist by rememberSaveable { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }

    val playlist = playlists.firstOrNull { it.id == openPlaylist }
    when {
        playlist != null -> {
            BackHandler { openPlaylist = null }
            PlaylistDetail(
                playlist = playlist,
                library = songs,
                onBack = { openPlaylist = null },
                onChange = { changed -> onChange(playlists.map { if (it.id == changed.id) changed else it }) },
                onPlay = onPlay,
            )
        }
        openArtist != null -> {
            BackHandler { openArtist = null }
            val key = openArtist!!
            val list = songs.filter { it.artist.lowercase() == key }
            ArtistDetail(
                name = list.firstOrNull()?.artist ?: "Artist",
                songs = list,
                onBack = { openArtist = null },
                onPlay = { onPlay(it, list, 0) },
            )
        }
        else -> PlaylistsRoot(
            playlists = playlists,
            artists = remember(songs) { artistGroups(songs) },
            onNew = { creating = true },
            onOpen = { openPlaylist = it.id },
            onOpenArtist = { openArtist = it.key },
            onRename = { p, name -> onChange(playlists.map { if (it.id == p.id) it.copy(name = name) else it }) },
            onDelete = { p -> onChange(playlists.filter { it.id != p.id }) },
        )
    }

    if (creating) {
        NameDialog(
            title = "New Playlist",
            confirm = "Create",
            initial = "",
            onDismiss = { creating = false },
            onConfirm = { name ->
                onChange(playlists + PlaylistStore.newPlaylist(name))
                creating = false
            },
        )
    }
}

@Composable
private fun PlaylistsRoot(
    playlists: List<Playlist>,
    artists: List<ArtistGroup>,
    onNew: () -> Unit,
    onOpen: (Playlist) -> Unit,
    onOpenArtist: (ArtistGroup) -> Unit,
    onRename: (Playlist, String) -> Unit,
    onDelete: (Playlist) -> Unit,
) {
    var renaming by remember { mutableStateOf<Playlist?>(null) }
    var deleting by remember { mutableStateOf<Playlist?>(null) }

    Column(Modifier.fillMaxSize()) {
        TabHeader("Playlists") {
            IconButton(onClick = onNew) {
                Icon(
                    painterResource(R.drawable.ic_plus), contentDescription = "New Playlist",
                    tint = Color.White, modifier = Modifier.size(22.dp),
                )
            }
        }

        if (playlists.isEmpty() && artists.isEmpty()) {
            PlaylistsEmpty(onNew)
            return@Column
        }

        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp + LocalBottomInset.current)) {
            item { SectionLabel("Playlists") }
            if (playlists.isEmpty()) {
                item {
                    Text(
                        "Create a playlist with +, then add songs by long-pressing them in the Songs tab.",
                        fontSize = 15.sp, color = MazutSecondary,
                        modifier = Modifier.padding(horizontal = TabSide, vertical = 8.dp),
                    )
                }
            }
            items(playlists, key = { it.id }) { p ->
                GroupRow(
                    icon = R.drawable.ic_playlist,
                    title = p.name,
                    subtitle = "${p.songIds.size} ${songPlural(p.songIds.size)}",
                    onClick = { onOpen(p) },
                    menu = { close ->
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            onClick = { close(); renaming = p },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete", color = MazutRed) },
                            leadingIcon = {
                                Icon(painterResource(R.drawable.ic_trash), null,
                                    Modifier.size(20.dp), tint = MazutRed)
                            },
                            onClick = { close(); deleting = p },
                        )
                    },
                )
                RowDivider()
            }
            if (artists.isNotEmpty()) {
                item { SectionLabel("Artists") }
                items(artists, key = { "artist:" + it.key }) { a ->
                    GroupRow(
                        icon = R.drawable.ic_person,
                        title = a.name,
                        subtitle = "${a.count} ${songPlural(a.count)}",
                        onClick = { onOpenArtist(a) },
                    )
                    RowDivider()
                }
            }
        }
    }

    renaming?.let { p ->
        NameDialog(
            title = "Rename Playlist",
            confirm = "Save",
            initial = p.name,
            onDismiss = { renaming = null },
            onConfirm = { onRename(p, it.trim().ifEmpty { p.name }); renaming = null },
        )
    }
    deleting?.let { p ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete “${p.name}”?") },
            text = { Text("The songs stay in your library.") },
            confirmButton = {
                TextButton(onClick = { onDelete(p); deleting = null }) { Text("Delete", color = MazutRed) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

/** Red plejliste ili izvođača — iOS `playlistRow` / `artistRow`. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupRow(
    icon: Int,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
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
            Icon(painterResource(icon), null, tint = MazutRed, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 17.sp, color = Color.White, maxLines = 1)
                Text(subtitle, fontSize = 12.sp, color = MazutSecondary)
            }
            Icon(
                painterResource(R.drawable.ic_chevron_right), null,
                tint = MazutRed, modifier = Modifier.size(14.dp),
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
private fun RowDivider() {
    HorizontalDivider(Modifier.padding(start = TabSide + 36.dp, end = TabSide), color = MazutSeparator)
}

@Composable
private fun PlaylistsEmpty(onNew: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 40.dp).padding(bottom = LocalBottomInset.current),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painterResource(R.drawable.ic_playlist), null,
            tint = MazutSecondary, modifier = Modifier.size(56.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text("No playlists", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(Modifier.height(8.dp))
        Text(
            "Create a playlist, then add songs by long-pressing them in the Songs tab.",
            fontSize = 15.sp, color = MazutSecondary, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        ProminentButton("New Playlist", R.drawable.ic_plus, onNew)
    }
}

/**
 * Pesme jedne plejliste — iOS `PlaylistDetailView`. Dodir pušta pesmu sa
 * automatskim prelaskom na sledeću (uz pauzu plejliste); u režimu „Edit“ se
 * pesme pomeraju strelicama i uklanjaju — iOS ima prevlačenje, ovde su
 * strelice jer prevlačenje u `LazyColumn` traži biblioteku koja nije potrebna
 * ni za šta drugo.
 */
@Composable
private fun PlaylistDetail(
    playlist: Playlist,
    library: List<CachedSong>,
    onBack: () -> Unit,
    onChange: (Playlist) -> Unit,
    onPlay: (CachedSong, List<CachedSong>, Int) -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    var delayMenu by remember { mutableStateOf(false) }
    // Pesme obrisane iz keša se preskaču (iOS isto).
    val songs = remember(playlist, library) {
        val byId = library.associateBy { it.id }
        playlist.songIds.mapNotNull { byId[it] }
    }

    fun reorder(from: Int, to: Int) {
        val ids = songs.map { it.id }.toMutableList()
        if (to !in ids.indices) return
        ids.add(to, ids.removeAt(from))
        onChange(playlist.copy(songIds = ids))
    }

    Column(Modifier.fillMaxSize()) {
        SubHeader(playlist.name, onBack) {
            Box {
                IconButton(onClick = { delayMenu = true }) {
                    Icon(
                        painterResource(R.drawable.ic_timer), contentDescription = "Pause",
                        tint = if (playlist.delaySeconds > 0) MazutRed else Color.White,
                        modifier = Modifier.size(22.dp),
                    )
                }
                DropdownMenu(expanded = delayMenu, onDismissRequest = { delayMenu = false }) {
                    Text(
                        "Pause between songs",
                        fontSize = 12.sp, color = MazutSecondary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    PlaylistStore.DELAY_OPTIONS.forEach { sec ->
                        DropdownMenuItem(
                            text = { Text(if (sec == 0) "No pause" else "$sec s") },
                            onClick = { delayMenu = false; onChange(playlist.copy(delaySeconds = sec)) },
                            trailingIcon = {
                                if (sec == playlist.delaySeconds) {
                                    Icon(painterResource(R.drawable.ic_check), null,
                                        tint = MazutRed, modifier = Modifier.size(16.dp))
                                }
                            },
                        )
                    }
                }
            }
            if (songs.isNotEmpty()) {
                TextButton(onClick = { editing = !editing }) {
                    Text(
                        if (editing) "Done" else "Edit",
                        color = MazutRed, fontSize = 17.sp,
                        fontWeight = if (editing) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
        }

        if (songs.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 40.dp).padding(bottom = LocalBottomInset.current),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(painterResource(R.drawable.ic_stem_other), null,
                    tint = MazutSecondary, modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(12.dp))
                Text("Playlist is empty", fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    color = Color.White)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Add songs by long-pressing them in the Songs tab.",
                    fontSize = 15.sp, color = MazutSecondary, textAlign = TextAlign.Center,
                )
            }
            return@Column
        }

        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp + LocalBottomInset.current)) {
            if (playlist.delaySeconds > 0) {
                item { SectionLabel("Pause between songs: ${playlist.delaySeconds} s") }
            }
            itemsIndexed(songs, key = { _, s -> s.id }) { i, song ->
                SongRow(
                    song = song,
                    onClick = { if (!editing) onPlay(song, songs, playlist.delaySeconds) },
                    trailing = {
                        if (editing) {
                            EditControls(
                                canUp = i > 0,
                                canDown = i < songs.size - 1,
                                onUp = { reorder(i, i - 1) },
                                onDown = { reorder(i, i + 1) },
                                onRemove = {
                                    onChange(playlist.copy(songIds = playlist.songIds - song.id))
                                },
                            )
                        } else {
                            Chevron()
                        }
                    },
                )
                HorizontalDivider(
                    Modifier.padding(start = TabSide + 56.dp, end = TabSide),
                    color = MazutSeparator,
                )
            }
        }
    }
}

@Composable
private fun EditControls(
    canUp: Boolean,
    canDown: Boolean,
    onUp: () -> Unit,
    onDown: () -> Unit,
    onRemove: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onUp, enabled = canUp, modifier = Modifier.size(36.dp)) {
            Icon(painterResource(R.drawable.ic_arrow_up), "Move up",
                tint = if (canUp) Color.White else MazutTertiary, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onDown, enabled = canDown, modifier = Modifier.size(36.dp)) {
            Icon(painterResource(R.drawable.ic_arrow_down), "Move down",
                tint = if (canDown) Color.White else MazutTertiary, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(36.dp)) {
            Icon(painterResource(R.drawable.ic_trash), "Remove from playlist",
                tint = MazutRed, modifier = Modifier.size(20.dp))
        }
    }
}

/** Pesme jednog izvođača, puštene kao plejlista (iOS `artistDetail`). */
@Composable
private fun ArtistDetail(
    name: String,
    songs: List<CachedSong>,
    onBack: () -> Unit,
    onPlay: (CachedSong) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        SubHeader(name, onBack)
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp + LocalBottomInset.current)) {
            items(songs, key = { it.id }) { song ->
                SongRow(song = song, onClick = { onPlay(song) })
                HorizontalDivider(
                    Modifier.padding(start = TabSide + 56.dp, end = TabSide),
                    color = MazutSeparator,
                )
            }
        }
    }
}

/** Dijalog sa jednim poljem za ime (nova plejlista, preimenovanje). */
@Composable
fun NameDialog(
    title: String,
    confirm: String,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { NameField(name, { name = it }, "Name") },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }) { Text(confirm, color = MazutRed) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
