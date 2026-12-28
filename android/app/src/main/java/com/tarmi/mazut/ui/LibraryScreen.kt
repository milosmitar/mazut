package com.tarmi.mazut.ui

import com.tarmi.mazut.DemoSongs
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.platform.LocalContext
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.CachedSong
import com.tarmi.mazut.DOWNLOAD_SONGS
import com.tarmi.mazut.LibrarySort
import com.tarmi.mazut.R

/**
 * Početni ekran: „prethodno razdvojene“ pesme preko tapeta, sa plutajućim
 * dugmetom za novu — isti raspored kao iOS `libraryTab` / `SongRow`.
 *
 * Dve stvari su preuzete iz iOS-a namerno, jer se bez njih izgled raspada:
 *  - redovi su **prozirni** (iOS `listRowBackground(.clear)`), pa tapet prolazi
 *    kroz listu; čita se zahvaljujući gradijentu u `TabBackground`.
 *  - dugme „Dodaj novu“ pluta **nad** listom, ali lista ispod njega ima
 *    donju marginu njegove visine (iOS `safeAreaInset`), da poslednja pesma ne
 *    ostane zauvek ispod dugmeta.
 */
@Composable
fun LibraryScreen(
    songs: List<CachedSong>,
    sort: LibrarySort,
    onSort: (LibrarySort) -> Unit,
    modelMissing: Boolean,
    modelMessage: String,
    onPick: () -> Unit,
    onDownload: () -> Unit,
    onOpen: (CachedSong) -> Unit,
    onAddToPlaylist: (CachedSong) -> Unit,
    onDelete: (CachedSong) -> Unit,
) {
    var toDelete by remember { mutableStateOf<CachedSong?>(null) }

    // Tapet i sistemske margine crta `MazutApp` — isti su za sva tri taba.
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            TabHeader("Mazut")

            when {
                modelMissing -> ModelMissing(modelMessage)
                songs.isEmpty() -> EmptyState(onPick, onDownload)
                else -> Box(Modifier.weight(1f)) {
                    LazyColumn(contentPadding = PaddingValues(bottom = 96.dp + LocalBottomInset.current)) {
                        item { SectionHeader(sort, onSort) }
                        items(songs, key = { it.id }) { song ->
                            // Dugi pritisak = iOS prevlačenje reda: udesno „u
                            // plejlistu“, ulevo brisanje.
                            var menu by remember { mutableStateOf(false) }
                            Box {
                                SongRow(
                                    song = song,
                                    onClick = { onOpen(song) },
                                    onLongClick = { menu = true },
                                )
                                DropdownMenu(
                                    expanded = menu,
                                    onDismissRequest = { menu = false },
                                    offset = DpOffset(SIDE + 56.dp, 0.dp),
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Add to playlist") },
                                        leadingIcon = {
                                            Icon(painterResource(R.drawable.ic_list_add), null,
                                                Modifier.size(20.dp))
                                        },
                                        onClick = { menu = false; onAddToPlaylist(song) },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete", color = MazutRed) },
                                        leadingIcon = {
                                            Icon(painterResource(R.drawable.ic_trash), null,
                                                Modifier.size(20.dp), tint = MazutRed)
                                        },
                                        onClick = { menu = false; toDelete = song },
                                    )
                                }
                            }
                            HorizontalDivider(
                                Modifier.padding(start = SIDE + 56.dp, end = SIDE),
                                color = MazutSeparator,
                            )
                        }
                        item { Footer(songs) }
                    }
                    AddNewButton(onPick, onDownload, Modifier.align(Alignment.BottomCenter).padding(bottom = LocalBottomInset.current))
                }
            }
        }
    }

    toDelete?.let { song ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete stems?") },
            text = { Text("“${song.title}” — separating it again takes about five minutes.") },
            confirmButton = {
                TextButton(onClick = { onDelete(song); toDelete = null }) {
                    Text("Delete", color = MazutRed)
                }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
}

private val SIDE = 18.dp

@Composable
private fun SectionHeader(sort: LibrarySort, onSort: (LibrarySort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(start = SIDE, end = SIDE - 4.dp, top = 12.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Previously separated",
            fontSize = 13.sp, color = MazutSecondary, letterSpacing = 0.4.sp,
            modifier = Modifier.weight(1f),
        )
        Box {
            IconButton(onClick = { open = true }, modifier = Modifier.size(32.dp)) {
                Icon(
                    painterResource(R.drawable.ic_sort), contentDescription = "Sort",
                    tint = MazutSecondary, modifier = Modifier.size(18.dp),
                )
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                LibrarySort.entries.forEach { s ->
                    DropdownMenuItem(
                        text = { Text(s.label) },
                        onClick = { onSort(s); open = false },
                        trailingIcon = {
                            if (s == sort) {
                                Icon(
                                    painterResource(R.drawable.ic_check),
                                    contentDescription = null, tint = MazutRed,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SongRow(
    song: CachedSong,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = { Chevron() },
) {
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = SIDE, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(song)
        Spacer(Modifier.width(12.dp))
        Text(
            song.display,
            fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White,
            maxLines = 2, modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        trailing()
    }
}

@Composable
internal fun Chevron() {
    Icon(
        painterResource(R.drawable.ic_chevron_right), contentDescription = null,
        tint = MazutRed, modifier = Modifier.size(14.dp),
    )
}

/** Sličica pesme: ugrađena slika albuma ako je ima, inače nota na sivom. */
@Composable
private fun Artwork(song: CachedSong) {
    val shape = RoundedCornerShape(6.dp)
    val bitmap = remember(song.cover?.path, song.cover?.lastModified()) {
        song.cover?.let { f -> runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull() }
            ?.asImageBitmap()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap, contentDescription = null, contentScale = ContentScale.Crop,
            modifier = Modifier.size(44.dp).clip(shape),
        )
    } else {
        Box(
            Modifier.size(44.dp).clip(shape).background(Color.White.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(R.drawable.ic_stem_other), contentDescription = null,
                tint = MazutRed, modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun Footer(songs: List<CachedSong>) {
    val total = songs.sumOf { it.sizeBytes }
    Text(
        "${songs.size} ${songPlural(songs.size)} · total ${megabytes(total)}",
        fontSize = 13.sp, color = MazutSecondary,
        modifier = Modifier.padding(horizontal = SIDE, vertical = 10.dp),
    )
    MusicCreditsButton(Modifier.padding(horizontal = SIDE - 12.dp))
}

/**
 * Potpis demo pesama (CC BY ga traži, zajedno sa napomenom da je snimak
 * menjan). Na iOS-u stoji u Settings, kojih ovde nema — zato je na dnu liste,
 * i ostaje tu i kad se demo pesme obrišu, jer su i dalje u aplikaciji.
 */
@Composable
private fun MusicCreditsButton(modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = modifier) {
        Text("Demo song credits", fontSize = 13.sp, color = MazutSecondary)
    }
    if (!open) return
    val context = LocalContext.current
    val songs = remember { DemoSongs.all(context) }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Music Credits") },
        text = {
            Text(buildAnnotatedString {
                songs.forEach { song ->
                    append("“${song.title}” by ${song.artist}\n")
                    withLink(LinkAnnotation.Url(song.sourceUrl, LINK_STYLE)) { append("Source") }
                    append(" · ")
                    withLink(LinkAnnotation.Url(song.licenseUrl, LINK_STYLE)) { append(song.license) }
                    append("\n\n")
                }
                append("Separated into stems for Mazut. The artists don't endorse the app.")
            })
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("OK") } },
    )
}

private val LINK_STYLE = TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))

/**
 * Meni „Dodaj novu“ — pluta nad listom. Materijal ispod, boja preko njega na
 * delimičnoj prozirnosti: redom bi puna boja zaklonila zamućenje i ono se ne bi
 * videlo (isto obrazloženje stoji u iOS `addNewMenu`).
 */
@Composable
private fun AddNewButton(onPick: () -> Unit, onDownload: () -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier.fillMaxWidth().padding(horizontal = SIDE, vertical = 8.dp)) {
        Surface(
            onClick = { open = true },
            shape = RoundedCornerShape(30.dp),
            color = MazutRed,
            modifier = Modifier.fillMaxWidth().shadow(10.dp, RoundedCornerShape(30.dp)),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(R.drawable.ic_plus), contentDescription = null,
                    tint = Color.White, modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Add new", fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    color = Color.White)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("Separate songs or videos") },
                leadingIcon = {
                    Icon(painterResource(R.drawable.ic_wand), null, Modifier.size(20.dp))
                },
                onClick = { open = false; onPick() },
            )
            DOWNLOAD_SONGS?.let { link ->
                DropdownMenuItem(
                    text = { Text(link.label) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_globe), null, Modifier.size(20.dp))
                    },
                    onClick = { open = false; onDownload() },
                )
            }
        }
    }
}

@Composable
private fun EmptyState(onPick: () -> Unit, onDownload: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 32.dp).padding(bottom = LocalBottomInset.current),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painterResource(R.drawable.ic_wand), contentDescription = null,
            tint = MazutSecondary, modifier = Modifier.size(56.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text("Separate a song", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(Modifier.height(8.dp))
        Text(
            "Choose an audio file or a video. It's automatically separated into 6 stems: " +
                "vocals, drums, bass, guitar, piano, other. The first time takes " +
                "about five minutes; after that it's instant, from the cache.",
            fontSize = 15.sp, color = MazutSecondary, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = onPick,
            colors = ButtonDefaults.buttonColors(containerColor = MazutRed),
            shape = RoundedCornerShape(24.dp),
        ) {
            Icon(painterResource(R.drawable.ic_wand), null, Modifier.size(18.dp), tint = Color.White)
            Spacer(Modifier.width(8.dp))
            Text("Separate a song", fontWeight = FontWeight.SemiBold, color = Color.White)
        }
        DOWNLOAD_SONGS?.let { link ->
            TextButton(onClick = onDownload) {
                Icon(painterResource(R.drawable.ic_globe), null, Modifier.size(16.dp), tint = MazutSecondary)
                Spacer(Modifier.width(6.dp))
                Text(link.label, color = MazutSecondary, fontSize = 15.sp)
            }
        }
        MusicCreditsButton()
    }
}

@Composable
private fun ModelMissing(message: String) {
    Column(Modifier.fillMaxSize().padding(SIDE).padding(bottom = LocalBottomInset.current), verticalArrangement = Arrangement.Center) {
        Surface(color = Color.White.copy(alpha = 0.08f), shape = RoundedCornerShape(14.dp)) {
            Text(message, Modifier.padding(16.dp), fontSize = 13.sp, color = Color.White)
        }
    }
}

/** Vidljiv tekst je engleski, kao na iOS-u (`ContentView.songPlural`). */
internal fun songPlural(n: Int): String = if (n == 1) "song" else "songs"

private fun megabytes(bytes: Long): String {
    val mb = bytes / 1024.0 / 1024.0
    return if (mb >= 1024) "%.1f GB".format(mb / 1024) else "%.0f MB".format(mb)
}
