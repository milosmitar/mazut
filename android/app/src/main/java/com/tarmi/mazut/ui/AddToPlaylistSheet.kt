package com.tarmi.mazut.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.CachedSong
import com.tarmi.mazut.Playlist
import com.tarmi.mazut.R

/**
 * „Add to Playlist“ — iOS `addToPlaylistSheet`: nova plejlista sa ovom pesmom,
 * postojeće plejliste (kvačica gde pesma već jeste) i izvođač pesme. Pesma ima
 * jednog izvođača; dodir drugog je premešta, novo ime je dodeljuje.
 *
 * `song` se čita iz tekuće liste pozivaoca, ne iz trenutka otvaranja, pa
 * kvačica izvođača prati promenu napravljenu baš ovde.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddToPlaylistSheet(
    song: CachedSong,
    playlists: List<Playlist>,
    artists: List<ArtistGroup>,
    onDismiss: () -> Unit,
    onAddToNew: (name: String) -> Unit,
    onAddTo: (Playlist) -> Unit,
    onSetArtist: (String) -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    var newArtist by remember { mutableStateOf("") }
    val currentKey = song.artist.lowercase()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1C1B1F),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp)
                .imePadding(),
        ) {
            Text(
                "Add to Playlist",
                fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Text(
                song.display,
                fontSize = 13.sp, color = MazutSecondary, maxLines = 1,
                modifier = Modifier.align(Alignment.CenterHorizontally)
                    .padding(horizontal = TabSide, vertical = 2.dp),
            )

            SectionLabel("New Playlist")
            InlineField(
                value = newName, onChange = { newName = it }, placeholder = "Name", action = "Add",
                onAction = { onAddToNew(newName) },
            )

            if (playlists.isNotEmpty()) {
                SectionLabel("Existing")
                playlists.forEach { p ->
                    CheckRow(p.name, checked = song.id in p.songIds) { onAddTo(p) }
                }
            }

            SectionLabel("Artists")
            artists.forEach { a ->
                CheckRow(a.name, checked = a.key == currentKey) {
                    if (a.key != currentKey) onSetArtist(a.name) else onDismiss()
                }
            }
            InlineField(
                value = newArtist, onChange = { newArtist = it }, placeholder = "New artist",
                action = "Set", onAction = { onSetArtist(newArtist) },
            )
            // Samo kad je izvođač zapisan (ovde ili iz oznake fajla); pesma
            // „Izvođač - Naslov“ posle toga opet uzima izvođača iz imena.
            if (song.storedArtist.isNotEmpty()) {
                TextButton(
                    onClick = { onSetArtist("") },
                    modifier = Modifier.padding(horizontal = TabSide - 12.dp),
                ) { Text("Remove Artist", color = MazutRed, fontSize = 16.sp) }
            }
            Text(
                "A song has one artist; it shows up under that artist in Playlists.",
                fontSize = 12.sp, color = MazutSecondary,
                modifier = Modifier.padding(horizontal = TabSide, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun CheckRow(title: String, checked: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = TabSide, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, fontSize = 17.sp, color = Color.White, modifier = Modifier.weight(1f))
        if (checked) {
            Icon(painterResource(R.drawable.ic_check), null,
                tint = MazutSecondary, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun InlineField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    action: String,
    onAction: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = TabSide),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NameField(value, onChange, placeholder, Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        val enabled = value.isNotBlank()
        TextButton(onClick = onAction, enabled = enabled) {
            Text(action, color = if (enabled) MazutRed else MazutTertiary, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold)
        }
    }
}
