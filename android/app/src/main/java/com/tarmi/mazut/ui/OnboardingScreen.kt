package com.tarmi.mazut.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.R
import kotlinx.coroutines.launch

private class IntroFeature(@DrawableRes val icon: Int, val title: String, val detail: String)

private class IntroPage(
    @DrawableRes val icon: Int, val tint: Color, val title: String, val subtitle: String,
    val features: List<IntroFeature>,
)

/**
 * Iste stranice kao iOS `introPages`, ali **samo ono što Android ima**: nema
 * puštanja u pozadini i zaključanog ekrana, provere tajminga, ni videa/fotografija
 * u lekcijama. Kad nešto od toga stigne, dopiši ga ovde.
 */
private val introPages = listOf(
    IntroPage(
        R.drawable.ic_guitar, MazutRed, "Welcome to Mazut",
        "Split any song into its instruments and practice along with exactly the parts you need.",
        listOf(
            IntroFeature(R.drawable.ic_wand, "6 stems",
                "Vocals, drums, bass, guitar, piano and everything else — each on its own track."),
            IntroFeature(R.drawable.ic_phone, "100% on your device",
                "Separation runs locally on your phone. Your music never leaves it."),
            IntroFeature(R.drawable.ic_learning, "Built for practice",
                "A metronome, music theory drills and your own lessons."),
        ),
    ),
    IntroPage(
        R.drawable.ic_plus_circle, Color(0xFF0A84FF), "Songs", "Your library of separated songs.",
        listOf(
            IntroFeature(R.drawable.ic_wand, "Separate a song",
                "Tap Add new and choose songs or videos, or share them here from another app. Each is split into 6 stems."),
            IntroFeature(R.drawable.ic_timer, "Give it a few minutes",
                "Separation goes on with the screen off or in another app. A notification shows how far it got."),
            IntroFeature(R.drawable.ic_tray, "Separated only once",
                "Every song is saved, so next time it opens right away — even if you import it again."),
            IntroFeature(R.drawable.ic_list_add, "Add to playlist",
                "Long-press a song to put it in a playlist or delete it."),
            IntroFeature(R.drawable.ic_sort, "Sort", "Order the library by date, title, artist or duration."),
        ),
    ),
    IntroPage(
        R.drawable.ic_speaker, Color(0xFFFF9F0A), "Stem Mixer",
        "Open a song to get a mixer with one channel per instrument.",
        listOf(
            IntroFeature(R.drawable.ic_speaker, "Volume",
                "Turn each stem up or down — e.g. lower the guitar and play its part yourself."),
            IntroFeature(R.drawable.ic_speaker_off, "Mute", "Tap the speaker icon to silence a stem completely."),
            IntroFeature(R.drawable.ic_stem_vocals, "Solo (S)",
                "Hear only that stem — great for learning a part by ear."),
            IntroFeature(R.drawable.ic_repeat, "Repeat & shuffle", "Loop the current song, or jump to a random one."),
        ),
    ),
    IntroPage(
        R.drawable.ic_loop, MazutRed, "Practice Tools",
        "Drill the hard part of a song: loop it, slow it down, play along with the click.",
        listOf(
            IntroFeature(R.drawable.ic_expand, "Song timeline",
                "The waveform scrolls with the song, so you always see what's coming. Tap to jump, pinch to zoom."),
            IntroFeature(R.drawable.ic_skip_fwd_5, "Skip 5 seconds", "Tap to jump back or ahead; hold to keep going."),
            IntroFeature(R.drawable.ic_loop, "A–B loop",
                "Tap Set A, then Set B, and that part repeats without a gap. Use − / + to nudge either end."),
            IntroFeature(R.drawable.ic_tortoise, "Slow down", "Play at 50–100% speed without changing the pitch."),
            IntroFeature(R.drawable.ic_metronome, "Song tempo",
                "The metronome sets itself to the song's tempo and follows the speed. Tap the BPM to double or halve it."),
            IntroFeature(R.drawable.ic_tray, "Remembered per song",
                "Speed, tempo and the A–B loop are saved with each song. The loop comes back switched off — tap the loop button when you want it to repeat."),
        ),
    ),
    IntroPage(
        R.drawable.ic_chords, Color(0xFF7D7AFF), "Song Chords",
        "Every song's chords are recognised on your device and shown above the waveform.",
        listOf(
            IntroFeature(R.drawable.ic_play, "Jump to a chord", "Tap a chord in the timeline to play from where it starts."),
            IntroFeature(R.drawable.ic_circle_fifths, "Circle of fifths",
                "The button in the timeline's corner shows the song's key on the circle of fifths, lighting up each chord as it plays."),
            IntroFeature(R.drawable.ic_pencil, "Fix a wrong chord",
                "Long-press a chord in the timeline, or tap the chord's name above the circle of fifths, and pick the right one — for that spot or the whole song."),
            IntroFeature(R.drawable.ic_back_to_a, "Back to detected",
                "Your corrections are kept with the song and underlined in red; you can always return to the detected chord."),
        ),
    ),
    IntroPage(
        R.drawable.ic_pencil, Color(0xFFFFD60A), "Notes",
        "Working a song out by ear? Write down what you found, so you don't forget it.",
        listOf(
            IntroFeature(R.drawable.ic_guitar, "Tap the neck",
                "Tap the pencil in the player, then the frets in the order you play them. They turn into a guitar or bass tab."),
            IntroFeature(R.drawable.ic_doc, "Playing signs",
                "Slides, hammer-ons, bends, vibrato, palm mute and more — and plain text for everything else."),
            IntroFeature(R.drawable.ic_loop, "For a part or the whole song",
                "Set an A–B loop first to tie a note to that part, or write one for the whole song."),
            IntroFeature(R.drawable.ic_back_to_a, "Back in one tap",
                "Notes for a part show in yellow above the waveform. Tap one to loop that part and see what you wrote."),
        ),
    ),
    IntroPage(
        R.drawable.ic_playlist, Color(0xFFBF5AF2), "Playlists",
        "Group songs for a rehearsal, a gig or a practice session.",
        listOf(
            IntroFeature(R.drawable.ic_plus, "New playlist", "Create a playlist, then add songs from the Songs tab."),
            IntroFeature(R.drawable.ic_play, "Play in order", "Songs play one after another automatically."),
            IntroFeature(R.drawable.ic_timer, "Pause between songs",
                "Set a break between songs so you have time to get ready."),
            IntroFeature(R.drawable.ic_person, "Artists",
                "Set a song's artist and it shows up under that artist by itself."),
        ),
    ),
    IntroPage(
        R.drawable.ic_metronome, Color(0xFF30D158), "Metronome", "Keep time, with a click or a drummer.",
        listOf(
            IntroFeature(R.drawable.ic_metronome, "Tempo & time signature",
                "Set the BPM (40–240) and how many beats are in a measure."),
            IntroFeature(R.drawable.ic_stem_drums, "Click or drums",
                "Choose a plain click or a drum groove: rock, shuffle, funk, waltz, bossa…"),
        ),
    ),
    IntroPage(
        R.drawable.ic_learning, Color(0xFF40C8E0), "Learning", "Music theory drills and your own lesson library.",
        listOf(
            IntroFeature(R.drawable.ic_chords, "Chords", "Tap a chord to see how it's fingered on the fretboard."),
            IntroFeature(R.drawable.ic_circle_fifths, "Circle of Fifths",
                "Keys, their signatures and the chords that belong to each."),
            IntroFeature(R.drawable.ic_scales, "Scales", "Every position of a scale in any key, as notes or intervals."),
            IntroFeature(R.drawable.ic_guitar, "Find the Note",
                "The app names a note and a string — play it, and the microphone checks it."),
            IntroFeature(R.drawable.ic_folder, "Your lessons",
                "Make folders of YouTube links. They open in YouTube or your browser."),
        ),
    ),
)

/** Uvod pri prvom pokretanju — iOS `OnboardingView`. `onFinish`: preskočeno ili pročitano do kraja. */
@Composable
fun OnboardingScreen(onFinish: () -> Unit) {
    val pager = rememberPagerState { introPages.size }
    val scope = rememberCoroutineScope()
    val last = pager.currentPage == introPages.lastIndex
    fun go(page: Int) { scope.launch { pager.animateScrollToPage(page) } }

    // „Natrag“ na prethodnu stranicu; sa prve izlazi iz aplikacije, kao inače.
    BackHandler(enabled = pager.currentPage > 0) { go(pager.currentPage - 1) }

    Box(Modifier.fillMaxSize()) {
        TabBackground()
        Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            HorizontalPager(pager, Modifier.weight(1f)) { IntroPageView(introPages[it]) }
            Row(
                Modifier.padding(top = 12.dp).clearAndSetSemantics {
                    contentDescription = "Page ${pager.currentPage + 1} of ${introPages.size}"
                },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                introPages.indices.forEach { i ->
                    val on = i == pager.currentPage
                    val width by animateDpAsState(if (on) 22.dp else 8.dp, label = "dot")
                    Box(
                        Modifier.size(width, 8.dp).clip(CircleShape)
                            .background(Color.White.copy(alpha = if (on) 1f else 0.3f))
                            .clickable { go(i) }
                    )
                }
            }
            ProminentButton(
                if (last) "Get started" else "Skip", icon = null, onClick = onFinish,
                color = if (last) MazutRed else Color.White.copy(alpha = 0.15f),
                modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 16.dp, bottom = 16.dp)
                    .widthIn(max = 520.dp).fillMaxWidth().height(50.dp),
            )
        }
    }
}

@Composable
private fun IntroPageView(page: IntroPage) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.padding(top = 32.dp).size(104.dp).background(page.tint.copy(alpha = 0.25f), CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(painterResource(page.icon), null, tint = page.tint, modifier = Modifier.size(50.dp)) }
        Text(
            page.title, fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, color = Color.White,
            textAlign = TextAlign.Center, modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp),
        )
        Text(
            page.subtitle, fontSize = 16.sp, lineHeight = 22.sp, color = MazutSecondary,
            textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        Column(
            Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp).widthIn(max = 520.dp).fillMaxWidth()
                .background(Color(0xFF1E1C20).copy(alpha = 0.8f), RoundedCornerShape(20.dp)).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            page.features.forEach { f ->
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Icon(painterResource(f.icon), null, tint = page.tint, modifier = Modifier.size(24.dp))
                    Column {
                        Text(f.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                        Text(f.detail, fontSize = 14.sp, lineHeight = 19.sp, color = MazutSecondary)
                    }
                }
            }
        }
    }
}
