package com.tarmi.mazut

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.saveable.rememberSaveable
import com.tarmi.mazut.ui.AddToPlaylistSheet
import com.tarmi.mazut.ui.NativeTabBar
import com.tarmi.mazut.ui.LocalBottomInset
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import com.tarmi.mazut.ui.LearningScreen
import com.tarmi.mazut.ui.LibraryScreen
import com.tarmi.mazut.ui.MazutBackground
import com.tarmi.mazut.ui.MazutRed
import com.tarmi.mazut.ui.MazutSecondary
import com.tarmi.mazut.ui.MazutTheme
import com.tarmi.mazut.ui.MetronomeScreen
import com.tarmi.mazut.ui.OnboardingScreen
import com.tarmi.mazut.ui.PlayerScreen
import com.tarmi.mazut.ui.PlaylistsScreen
import com.tarmi.mazut.ui.TabBackground
import com.tarmi.mazut.ui.TabBarHeight
import com.tarmi.mazut.ui.TabItem
import com.tarmi.mazut.ui.artistGroups
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Četiri taba (Songs, Playlists, Metronome, Learning) i plejer sa šest fejdera preko njih.
 * Izgled je preslikan sa iOS izdanja (`ContentView.swift`) — boje, raspored i
 * red stemova su isti, pa ista aplikacija na dva sistema izgleda kao jedna.
 *
 * Posao i dalje NE živi ovde nego u `SeparationService`; ovaj ekran samo
 * prikazuje `SeparationBus` i otvara `StemPlayer` nad keširanim stemovima, pa
 * rotacija i zaključan ekran ne prekidaju razdvajanje.
 *
 * Namerno nema (sledeća faza): video/foto/dokument u tabu Learning, provera
 * tajminga, pozadinska reprodukcija.
 */
class MainActivity : ComponentActivity() {

    private val separator by lazy { MazutSeparator(this) }
    /** `--ez play true`: pusti odmah. Postoji jer `input keyevent` ne prolazi. */
    private var autoPlay = false
    /** `--ez selftest true`: prodji kroz solo, mute i trazenje i ostavi trag u logu. */
    private var selfTest = false
    /** `--ez practicetest true`: petlja, brzina i metronom u plejeru, trag u logu. */
    private var practiceTest = false
    /** `--es tab playlists|metronome|learning`: otvori taj tab (za snimke ekrana sa adb-a). */
    private val startTab = mutableStateOf<Int?>(null)
    /** `--es learn chords|circle|scales|notes`: otvori tu vežbu u tabu Learning. */
    private val startDrill = mutableStateOf<String?>(null)
    /** `--es song <deo imena ili heša>`: otvori pesmu iz keša (bez razdvajanja). */
    private val startSong = mutableStateOf<String?>(null)
    /** `--ez notesstart true`: „Find the Note“ odmah počne rundu (Start se ne može dodirnuti). */
    private val notesAutoStart = mutableStateOf(false)
    /** Uvod pri prvom pokretanju. `--ez intro true|false` ga otvara/preskače sa adb-a. */
    private val showIntro = mutableStateOf(false)
    private val prefs by lazy { getSharedPreferences("mazut", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UpdateBackup.runIfNeeded(this)   // pre svakog čitanja
        // Samo kad ništa ne radi: živa radna nit će sama javiti kako se završilo.
        if (SeparationBus.state is SeparationBus.State.Idle) StoppedNotice.read(this)?.let {
            SeparationBus.publish(SeparationBus.State.Finished(0, listOf(it)))
        }
        requestNotificationsIfNeeded()
        val dev = devIntent(intent)
        autoPlay = dev?.getBooleanExtra("play", false) == true
        selfTest = dev?.getBooleanExtra("selftest", false) == true
        practiceTest = dev?.getBooleanExtra("practicetest", false) == true
        if (dev?.getBooleanExtra("retempo", false) == true) PracticeSession.forceTempoOnce = true
        readDevSwitches(dev)

        // Pokretanje sa razvojnim prekidačem ne sme da završi iza uvoda.
        if (dev?.extras?.isEmpty != false && !prefs.getBoolean(SEEN_INTRO_KEY, false)) showIntro.value = true

        setContent {
            MazutTheme {
                if (showIntro.value) {
                    OnboardingScreen {
                        prefs.edit().putBoolean(SEEN_INTRO_KEY, true).apply()
                        showIntro.value = false
                    }
                    return@MazutTheme
                }
                MazutApp(
                    modelMissing = separator.modelFile().let { !it.isFile || it.length() == 0L },
                    modelMessage = separator.modelMissingMessage(),
                    prefs = prefs,
                    onSeparate = { uris -> SeparationService.start(this, uris = uris) },
                    onDownload = {
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOAD_SONGS?.url)))
                        }
                    },
                    playerFor = { files -> PlayerHolder.forFiles(files) },
                    autoPlay = autoPlay,
                    selfTest = selfTest,
                    practiceTest = practiceTest,
                    startTab = startTab,
                    startDrill = startDrill,
                    startSong = startSong,
                    notesAutoStart = notesAutoStart.value,
                )
            }
        }

        if (savedInstanceState == null) {
            readCancelSwitch(dev)
            startFromIntent(dev)
            readShared(intent)
        }
    }

    /**
     * „Open in Mazut": pesme ili video iz druge aplikacije (Share ili Open with).
     * Ne počinje samo — `IncomingSongs` čeka potvrdu na ekranu, jer je ovaj ekran
     * izvezen: bez pitanja bi bilo koja aplikacija mogla da pokrene višeminutno
     * razdvajanje. Samo `content://`; `file://` bi mogao da pokaže na naše fajlove.
     */
    private fun readShared(intent: Intent?) {
        intent ?: return
        // Povratak iz liste nedavnih ponovo donosi stari intent.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        @Suppress("DEPRECATION")
        val uris: List<Uri?> = when (intent.action) {
            Intent.ACTION_VIEW -> listOf(intent.data)
            Intent.ACTION_SEND -> listOf(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_STREAM)
            )
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)).orEmpty()
            else -> return
        }
        val songs = uris.filterNotNull().filter { it.scheme == "content" }
        if (songs.isNotEmpty()) IncomingSongs.uris.value += songs
    }

    /**
     * Aplikacija je već u prvom planu, a `am start` je poslao nov intent.
     * Bez ovoga `am start --es file …` tiho ne radi ništa (sistem javi samo
     * „intent has been delivered to currently running top-most instance"), pa
     * harness mora da radi `force-stop` pred svako pokretanje.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val dev = devIntent(intent)
        autoPlay = dev?.getBooleanExtra("play", false) == true
        selfTest = dev?.getBooleanExtra("selftest", false) == true
        practiceTest = dev?.getBooleanExtra("practicetest", false) == true
        if (dev?.getBooleanExtra("retempo", false) == true) PracticeSession.forceTempoOnce = true
        readDevSwitches(dev)
        readCancelSwitch(dev)
        startFromIntent(dev)
        readShared(intent)
    }

    /**
     * `--ez cancel true` — isto što i dugme „Cancel" (ekran se sa adb-a ne može
     * dodirnuti). Odvojeno od `readDevSwitches`, jer se ono čita i kad se
     * Activity ponovo pravi (rotacija): stari intent bi tada prekinuo neko
     * kasnije, nepovezano razdvajanje.
     */
    private fun readCancelSwitch(intent: Intent?) {
        if (intent?.getBooleanExtra("cancel", false) == true) SeparationBus.requestCancel()
    }

    /**
     * Razvojni prekidači (`--es file`, `--ez fresh`, `--es decodetest`…) važe
     * samo u debug buildu. `MainActivity` je izvezena (mora, pokretač je), pa bi
     * u release buildu bilo koja instalirana aplikacija mogla da obriše keš
     * pesme i pokrene razdvajanje od 5 minuta sa wake lock-om, ili da puni
     * memoriju dump-ovima. Na Androidu Debug nije sporiji (vidi CLAUDE.md), pa
     * harness ne gubi ništa.
     */
    private fun devIntent(intent: Intent?): Intent? =
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) intent
        else null

    /**
     * Prekidači za ono što se sa adb-a ne može dodirnuti (`input keyevent` je na
     * HyperOS-u odbijen): `--es tab …` bira tab, `--ez metronome true|false`
     * pali/gasi metronom (`--ei bpm N`, `--es sound click|drums`,
     * `--es groove basic|rock|…`, koji sam prebaci zvuk na bubnjeve), a `MazutMetronome` u logu kaže šta je pokrenuto.
     */
    private fun readDevSwitches(intent: Intent?) {
        intent ?: return
        if (intent.hasExtra("intro")) showIntro.value = intent.getBooleanExtra("intro", false)
        when (intent.getStringExtra("tab")) {
            "songs" -> startTab.value = TAB_SONGS
            "playlists" -> startTab.value = TAB_PLAYLISTS
            "metronome" -> startTab.value = TAB_METRONOME
            "learning" -> startTab.value = TAB_LEARNING
        }
        intent.getStringExtra("learn")?.let {
            startTab.value = TAB_LEARNING
            startDrill.value = it
        }
        intent.getStringExtra("song")?.let { startSong.value = it }
        // Akordi: `--es chordsheet wheel|edit` otvara prozor (dugme/dugi pritisak
        // se ne mogu dodirnuti), `--ez chordtest true` proverava ispravku i povratak.
        intent.getStringExtra("chordsheet")?.let { ChordSession.devSheet = it }
        // Beleške otvorene pesme: `--es songnotes list|edit` otvara prozor.
        intent.getStringExtra("songnotes")?.let { NoteSession.devSheet = it }
        if (intent.getBooleanExtra("chordtest", false)) ChordSession.devTest = true
        if (intent.getBooleanExtra("rechord", false)) ChordSession.forceOnce = true
        if (intent.hasExtra("notesstart")) notesAutoStart.value = intent.getBooleanExtra("notesstart", false)
        intent.getStringExtra("decodetest")?.let { runDecodeTest(it) }
        if (intent.hasExtra("bpm")) Metronome.updateBpm(intent.getIntExtra("bpm", 120))
        intent.getStringExtra("sound")?.let { name ->
            MetronomeSound.entries.firstOrNull { it.name.equals(name, true) }?.let(Metronome::updateSound)
        }
        // Ritam se čuje samo uz bubnjeve, pa `--es groove` uključi i njih —
        // inače bi `--es groove funk` sam od sebe svirao običan klik.
        intent.getStringExtra("groove")?.let { name ->
            DrumGroove.entries.firstOrNull { it.name.equals(name, true) }?.let {
                Metronome.updateSound(MetronomeSound.DRUMS)
                Metronome.updateGroove(it)
            }
        }
        if (intent.hasExtra("metronome")) {
            if (intent.getBooleanExtra("metronome", false)) Metronome.start() else Metronome.stop()
        }
    }

    /** Pokretanje iz adb-a (--es file …, --ez fresh/wav/export/dumpMix true, --ei threads N, --ez spin b). */
    private fun startFromIntent(intent: Intent?) {
        val name = intent?.getStringExtra("file") ?: return
        if (!File(getExternalFilesDir(null), name).isFile) return
        SeparationService.start(
            this, file = name,
            fresh = intent.getBooleanExtra("fresh", false),
            wav = intent.getBooleanExtra("wav", false),
            dumpMix = intent.getBooleanExtra("dumpMix", false),
            export = intent.getBooleanExtra("export", false),
            tuning = MazutSeparator.OrtTuning(
                threads = intent.getIntExtra("threads", 0),
                spin = if (intent.hasExtra("spin")) intent.getBooleanExtra("spin", true) else null,
            ),
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        // Samo pri stvarnom zatvaranju: na rotaciji je `isFinishing` false i
        // plejer mora da preživi, jer ga nova Activity nalazi u PlayerHolder-u.
        if (isFinishing) {
            PlayerHolder.release()
            Metronome.stop()
            // Dozvola za čitanje podeljenih pesama nestaje sa ovim ekranom.
            IncomingSongs.uris.value = emptyList()
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        // Odbijanje ne prekida razdvajanje — servis radi, samo se napredak ne vidi.
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
    }

    private companion object {
        /** Isti izvor pesama kao na iOS-u (`ContentView.downloadURL`). */
        /** Isti ključ kao iOS `@AppStorage("hasSeenIntro")`. */
        const val SEEN_INTRO_KEY = "hasSeenIntro"
    }
}

/** Pesme podeljene iz druge aplikacije koje čekaju potvrdu; preživljava rotaciju. */
private object IncomingSongs {
    val uris = mutableStateOf<List<Uri>>(emptyList())
}

@Composable
private fun MazutApp(
    modelMissing: Boolean,
    modelMessage: String,
    prefs: SharedPreferences,
    onSeparate: (List<Uri>) -> Unit,
    onDownload: () -> Unit,
    playerFor: (List<File>) -> StemPlayer?,
    autoPlay: Boolean,
    selfTest: Boolean,
    practiceTest: Boolean,
    startTab: MutableState<Int?>,
    startDrill: MutableState<String?>,
    startSong: MutableState<String?>,
    notesAutoStart: Boolean,
) {
    val context = LocalContext.current

    var state by remember { mutableStateOf(SeparationBus.state) }
    DisposableEffect(Unit) {
        val l: (SeparationBus.State) -> Unit = { state = it }
        SeparationBus.addListener(l)
        onDispose { SeparationBus.removeListener(l) }
    }

    var tab by rememberSaveable { mutableStateOf(TAB_SONGS) }
    LaunchedEffect(startTab.value) {
        startTab.value?.let { tab = it; startTab.value = null }
    }

    var sort by remember {
        mutableStateOf(LibrarySort.from(prefs.getString(SORT_KEY, null)))
    }
    var songs by remember { mutableStateOf<List<CachedSong>>(emptyList()) }
    var reload by remember { mutableStateOf(0) }
    // Čitanje liste dira disk (veličina foldera, trajanje iz stema), pa ne ide
    // na glavnu nit.
    LaunchedEffect(reload) {
        songs = withContext(Dispatchers.IO) { SongLibrary.all(context) }
    }
    // Odvojeno od liste: kopira ~35 MB, a biblioteka za to vreme ne sme da izgleda prazno.
    LaunchedEffect(Unit) {
        if (withContext(Dispatchers.IO) { DemoSongs.installIfNeeded(context) }) reload++
    }
    val sorted = remember(songs, sort) { SongLibrary.sorted(songs, sort) }

    var playlists by remember { mutableStateOf(PlaylistStore.load(context)) }
    fun updatePlaylists(changed: List<Playlist>) {
        playlists = changed
        PlaylistStore.save(context, changed)
    }
    var learning by remember { mutableStateOf(LearningStore.load(context)) }
    fun updateLearning(changed: LearningFolder) {
        learning = changed
        LearningStore.save(context, changed)
    }
    /** Pesma za koju je otvoren list „Add to Playlist“ (iOS `songToAdd`). */
    var songToAdd by remember { mutableStateOf<String?>(null) }

    var open by remember { mutableStateOf<CachedSong?>(null) }
    var player by remember { mutableStateOf<StemPlayer?>(null) }
    var shuffle by remember { mutableStateOf(false) }
    var repeatOne by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    // Red za puštanje — iOS `playQueue` / `autoAdvance` / `playbackDelay`.
    // Iz biblioteke: cela (sortirana) lista, bez prelaska na kraju pesme. Iz
    // plejliste ili izvođača: njene pesme, sa prelaskom i pauzom plejliste.
    var queue by remember { mutableStateOf<List<CachedSong>>(emptyList()) }
    var autoAdvance by remember { mutableStateOf(false) }
    var playbackDelay by remember { mutableStateOf(0) }
    // Menja se kad krene razdvajanje: prekida pauzu pred sledeću pesmu plejliste.
    var advanceCancels by remember { mutableStateOf(0) }

    /** Petlja pesme se uvek vraća isključena — vidi `PracticeSession.restore`. */
    fun openSong(
        song: CachedSong,
        play: Boolean,
        newQueue: List<CachedSong> = queue,
        advance: Boolean = autoAdvance,
    ) {
        // Pesma koja odlazi: sačuvaj joj brzinu i petlju odmah. Ekran plejera
        // čuva tek 0.5 s posle poslednje izmene, a promena pesme taj čekajući
        // upis otkaže — izmena tik pred Next bi se izgubila.
        player?.let { PracticeSession.save(it) }
        val p = playerFor(song.stems)
        if (p == null) {
            failure = "Can't open the stems for “${song.title}”."
            return
        }
        queue = newQueue
        autoAdvance = advance
        open = song
        player = p
        PracticeSession.restore(context, p, song.stems)
        ChordSession.open(song.stems)
        NoteSession.open(song.stems)
        if (play) p.play()
    }

    fun closePlayer() {
        player?.let { PracticeSession.save(it) }
        player?.pause()
        PracticeSession.close()
        ChordSession.close()
        NoteSession.close()
        PlayerHolder.release()
        player = null
        open = null
        reload++
    }

    // Razdvajanje se završilo → osveži listu i otvori novu pesmu (iOS isto
    // prelazi u plejer posle razdvajanja). `--ez play/selftest` tu i puštaju.
    LaunchedEffect(state) {
        when (val s = state) {
            is SeparationBus.State.Done -> {
                val hash = s.files.firstOrNull()?.parentFile?.name
                val list = withContext(Dispatchers.IO) { SongLibrary.all(context) }
                songs = list
                val song = list.firstOrNull { it.id == hash }
                if (song != null && open?.id != song.id &&
                    SeparationBus.autoOpenedDone != song.id
                ) {
                    SeparationBus.autoOpenedDone = song.id
                    playbackDelay = 0
                    openSong(song, play = autoPlay || selfTest || practiceTest,
                        newQueue = SongLibrary.sorted(list, sort), advance = false)
                }
                if (selfTest) player?.let { runSelfTest(it) }
                if (practiceTest) player?.let { runPracticeTest(it) }
            }
            is SeparationBus.State.Failed -> failure = s.message
            is SeparationBus.State.Finished -> {
                if (s.failures.isNotEmpty()) failure = s.failures.joinToString("\n")
                reload++
                StoppedNotice.save(context, null)
                SeparationBus.acknowledge()
            }
            else -> {}
        }
    }

    // `--es song …` (adb): otvori pesmu iz keša po delu imena ili heša.
    LaunchedEffect(startSong.value, songs) {
        val want = startSong.value?.lowercase() ?: return@LaunchedEffect
        val song = songs.firstOrNull { it.id.startsWith(want) || it.display.lowercase().contains(want) }
            ?: return@LaunchedEffect
        startSong.value = null
        openSong(song, play = autoPlay, newQueue = SongLibrary.sorted(songs, sort), advance = false)
    }

    // Rotacija (ili ubijena pa vraćena Activity): plejer živi u procesu i dalje
    // svira, pa ekran mora da se vrati na pesmu koja je u njemu otvorena —
    // inače bi lista stajala nad zvukom koji ide iz nevidljivog plejera.
    LaunchedEffect(songs) {
        if (open == null) {
            val key = PlayerHolder.openedKey()
            if (key != null) {
                songs.firstOrNull { it.stems.first().parent == key }?.let {
                    open = it
                    queue = SongLibrary.sorted(songs, sort)
                    player = PlayerHolder.forFiles(it.stems)
                }
            }
        }
    }

    // Talasna forma otvorene pesme: sa diska, a za pesme razdvojene pre ove
    // verzije se napravi iz stemova (šest dekodiranja, zato u pozadini) i
    // sačuva, pa je drugi put odmah tu.
    var levels by remember { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(open?.id) {
        levels = null
        val song = open ?: return@LaunchedEffect
        val dir = song.stems.first().parentFile ?: return@LaunchedEffect
        val cached = withContext(Dispatchers.IO) { Waveform.load(dir) }
        if (cached != null) {
            levels = cached
            return@LaunchedEffect
        }
        val built = withContext(Dispatchers.IO) {
            Waveform.fromStems(context, song.stems, cancelled = { !isActive })
        }
        if (built != null) {
            withContext(Dispatchers.IO) { Waveform.save(dir, built) }
            levels = built
        }
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) onSeparate(uris)
    }

    val index = queue.indexOfFirst { it.id == open?.id }
    val song = open
    val p = player

    Box(Modifier.fillMaxSize()) {
        // Tabovi ostaju u hijerarhiji i dok ih plejer pokriva (kao na iOS-u):
        // zamena jednog drugim bi pri svakom povratku iz pesme pravila listu
        // iznova i gubila položaj skrolovanja.
        // Donja traka je Material 3 `NavigationBar`, providna: ono što je iza
        // nje (tapet i sadržaj) se zamućuje kroz Haze. Zato tapet i tabovi
        // čine `hazeSource`, a traka stoji preko njih, ne ispod.
        val haze = remember { HazeState() }
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().hazeSource(haze)) {
            TabBackground()
            // Sadržaj ide do dna ekrana, ispod trake — inače kroz providnu traku
            // ne bi bilo šta da se vidi osim tapeta. Liste same dodaju mesto na
            // kraju (`LocalBottomInset`).
            val bottomInset = TabBarHeight +
                WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            CompositionLocalProvider(LocalBottomInset provides bottomInset) {
            Box(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                    ),
            ) {
                when (tab) {
                    TAB_SONGS -> LibraryScreen(
                        songs = sorted,
                        sort = sort,
                        onSort = {
                            sort = it
                            prefs.edit().putString(SORT_KEY, it.key).apply()
                        },
                        modelMissing = modelMissing,
                        modelMessage = modelMessage,
                        onPick = { pick.launch(arrayOf("audio/*", "video/*", "application/ogg")) },
                        onDownload = onDownload,
                        onOpen = {
                            playbackDelay = 0
                            openSong(it, play = false, newQueue = sorted, advance = false)
                        },
                        onAddToPlaylist = { songToAdd = it.id },
                        onDelete = { s -> SongLibrary.delete(context, s); reload++ },
                    )
                    TAB_PLAYLISTS -> PlaylistsScreen(
                        playlists = playlists,
                        songs = sorted,
                        onChange = ::updatePlaylists,
                        onPlay = { s, q, delaySec ->
                            playbackDelay = delaySec
                            openSong(s, play = true, newQueue = q, advance = true)
                        },
                    )
                    TAB_METRONOME -> MetronomeScreen()
                    TAB_LEARNING -> LearningScreen(
                        root = learning,
                        onChange = ::updateLearning,
                        requestDrill = startDrill,
                        autoStartNotes = notesAutoStart,
                    )
                }
            }
            }
            }
            NativeTabBar(
                items = TAB_ITEMS,
                selected = tab,
                onSelect = { tab = it },
                haze = haze,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        if (song != null && p != null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MazutBackground)
                    // Plejer je neproziran i guta dodire — tabovi ispod ne smeju
                    // da prime ni jedan.
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent()
                        }
                    }
            ) {
                PlayerScreen(
                    player = p,
                    title = song.display,
                    levels = levels,
                    canPrevious = index > 0,
                    canNext = if (shuffle) queue.size > 1 else index >= 0 && index < queue.size - 1,
                    shuffle = shuffle,
                    repeatOne = repeatOne,
                    onShuffle = { shuffle = !shuffle },
                    onRepeat = { repeatOne = !repeatOne },
                    onPrevious = { if (index > 0) openSong(queue[index - 1], play = true) },
                    onNext = {
                        if (shuffle) {
                            queue.filter { it.id != song.id }.randomOrNull()
                                ?.let { openSong(it, play = true) }
                        } else if (index >= 0 && index < queue.size - 1) {
                            openSong(queue[index + 1], play = true)
                        }
                    },
                    onBack = { closePlayer() },
                )
            }
            // Sistemsko „natrag“ vodi na listu, ne iz aplikacije.
            BackHandler { closePlayer() }
            // Kraj pesme — iOS `playNext`: ponavljanje vrti istu; mešanje
            // uzme slučajnu drugu iz reda; plejlista pređe na sledeću (posle
            // svoje pauze); pesma otvorena iz biblioteke staje.
            LaunchedEffect(p, repeatOne, shuffle, autoAdvance, index, queue, playbackDelay, advanceCancels) {
                var last = p.finishedTick
                while (true) {
                    delay(200)
                    if (p.finishedTick == last) continue
                    last = p.finishedTick
                    val next = when {
                        repeatOne -> { p.seek(0.0); p.play(); null }
                        shuffle && queue.size > 1 -> queue.filter { it.id != song.id }.random()
                        autoAdvance && index >= 0 && index < queue.size - 1 -> queue[index + 1]
                        else -> null
                    } ?: continue
                    // Pauza se prekida sama: ručna radnja menja ključeve ovog
                    // efekta, pa Compose otkaže korutinu dok čeka.
                    if (playbackDelay > 0) delay(playbackDelay * 1000L)
                    openSong(next, play = true)
                }
            }
        }

        (state as? SeparationBus.State.Working)?.let { SeparationOverlay(it) }
    }

    songToAdd?.let { id ->
        val target = songs.firstOrNull { it.id == id }
        if (target == null) {
            songToAdd = null
        } else {
            AddToPlaylistSheet(
                song = target,
                playlists = playlists,
                artists = remember(songs) { artistGroups(songs) },
                onDismiss = { songToAdd = null },
                onAddToNew = { name ->
                    updatePlaylists(playlists + PlaylistStore.newPlaylist(name).copy(songIds = listOf(id)))
                    songToAdd = null
                },
                onAddTo = { pl ->
                    if (id !in pl.songIds) {
                        updatePlaylists(playlists.map {
                            if (it.id == pl.id) it.copy(songIds = it.songIds + id) else it
                        })
                    }
                    songToAdd = null
                },
                onSetArtist = { artist ->
                    SongLibrary.setArtist(context, id, artist)
                    reload++
                    songToAdd = null
                },
            )
        }
    }

    IncomingSongs.uris.value.takeIf { it.isNotEmpty() }?.let { uris ->
        IncomingDialog(
            uris = uris,
            onConfirm = {
                IncomingSongs.uris.value = emptyList()
                player?.pause()
                advanceCancels++
                onSeparate(uris)
            },
            onDismiss = { IncomingSongs.uris.value = emptyList() },
        )
    }

    failure?.let { message ->
        AlertDialog(
            onDismissRequest = { failure = null },
            title = { Text("Error") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { failure = null }) { Text("OK") } },
        )
    }
}

@Composable
private fun IncomingDialog(uris: List<Uri>, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    // Ime je upit nad tuđim provajderom, pa ne ide na glavnu nit.
    val names by produceState(emptyList<String>(), uris) {
        value = withContext(Dispatchers.IO) {
            uris.take(SHOWN_NAMES).map { AudioSource.FromUri(it).displayName(context) }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (uris.size == 1) "Separate this song?" else "Separate ${uris.size} songs?") },
        text = {
            Text(
                (names + listOfNotNull("…".takeIf { uris.size > SHOWN_NAMES })).joinToString("\n") +
                    "\n\nIt takes a few minutes per song."
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Separate") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private const val SHOWN_NAMES = 5

private const val TAB_SONGS = 0
private const val TAB_PLAYLISTS = 1
private const val TAB_METRONOME = 2
private const val TAB_LEARNING = 3

/** Isti nazivi i redosled kao iOS `tabs`. */
private val TAB_ITEMS = listOf(
    TabItem("Songs", R.drawable.ic_plus_circle),
    TabItem("Playlists", R.drawable.ic_playlist),
    TabItem("Metronome", R.drawable.ic_metronome),
    TabItem("Learning", R.drawable.ic_learning),
)

private const val SORT_KEY = "librarySort"

/**
 * Napredak razdvajanja preko celog ekrana — iOS `separationOverlay`, sa istim
 * dugmetom „Cancel". Prekid stiže posle tekućeg segmenta (do ~8 s na G99), pa
 * dugme do tada piše „Cancelling…" i ne prima nove dodire.
 */
@Composable
private fun SeparationOverlay(s: SeparationBus.State.Working) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            // Zastor mora da pojede dodire: bez ovoga se kroz njega stiže do
            // „Dodaj novu" i do redova u listi, a servis drugi zahtev dok radi
            // samo odbaci uz jedan red u logu — korisniku se ne desi ništa.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent().changes.forEach { it.consume() }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(color = Color(0xFF1E1C20), shape = RoundedCornerShape(16.dp)) {
            Column(
                Modifier.padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (s.total > 1) {
                    Text("Song ${s.index} of ${s.total}", fontSize = 13.sp, color = MazutSecondary)
                    Spacer(Modifier.height(12.dp))
                }
                if (s.fraction > 0) {
                    LinearProgressIndicator(
                        progress = { s.fraction.toFloat() },
                        color = MazutRed,
                        trackColor = Color.White.copy(alpha = 0.18f),
                        modifier = Modifier.width(220.dp),
                    )
                } else {
                    LinearProgressIndicator(
                        color = MazutRed,
                        trackColor = Color.White.copy(alpha = 0.18f),
                        modifier = Modifier.width(220.dp),
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    if (s.fraction > 0) "Separating stems… ${(s.fraction * 100).toInt()}%"
                    else "${s.stage}…",
                    fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    s.label,
                    fontSize = 13.sp, color = MazutSecondary, textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                // `s.cancelling` pokriva prekid iz notifikacije; lokalni
                // `tapped` gasi dugme odmah na dodir, bez čekanja na Bus.
                var tapped by remember { mutableStateOf(false) }
                val cancelling = tapped || s.cancelling
                OutlinedButton(
                    onClick = {
                        tapped = true
                        SeparationBus.requestCancel()
                    },
                    enabled = !cancelling,
                    border = BorderStroke(1.dp, Color.White.copy(alpha = if (cancelling) 0.3f else 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = Color.White,
                        disabledContentColor = Color.White.copy(alpha = 0.5f),
                    ),
                ) {
                    Text(
                        if (cancelling) "Cancelling…" else if (s.total > 1) "Cancel all" else "Cancel",
                        fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

/**
 * Prodje kroz ono sto se sa adb-a ne moze dodirnuti: solo, mute i trazenje.
 * Plejer svake ~2 s loguje poziciju, vrh i pojacanja, pa se iz loga vidi da li
 * je svaka komanda zaista stigla do zvuka.
 */
private suspend fun runSelfTest(p: StemPlayer) {
    delay(4500)
    android.util.Log.i("MazutPlayer", "selftest: solo GITARA")
    p.toggleSolo(4)
    delay(4500)
    android.util.Log.i("MazutPlayer", "selftest: skidam solo, mute BUBNJEVI")
    p.toggleSolo(4); p.toggleMute(0)
    delay(4500)
    android.util.Log.i("MazutPlayer", "selftest: glasnoca BAS na 0.25")
    p.setVolume(1, 0.25f)
    delay(4500)
    android.util.Log.i("MazutPlayer", "selftest: trazenje na 150 s")
    p.seek(150.0)
    delay(5000)
    android.util.Log.i("MazutPlayer", "selftest: gotov")
}

/**
 * `--es decodetest a.mp3,b.m4a`: svaki fajl (iz `files/`) dekodira i
 * sekvencijalno i paralelno i uporedi ih uzorak po uzorak. Paralelno sme da
 * kaže „ne mogu“ (pa se radi sekvencijalno), ali ne sme da vrati drugačiji zvuk.
 */
private fun ComponentActivity.runDecodeTest(names: String) {
    val ctx = applicationContext
    Thread({
        for (name in names.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val src = AudioSource.FromFile(File(ctx.getExternalFilesDir(null), name))
            try {
                var t = System.nanoTime()
                val seq = AudioDecoder.decodeSequential(ctx, src)
                val seqMs = (System.nanoTime() - t) / 1_000_000
                t = System.nanoTime()
                // Mimo spiska proverenih formata — upravo to se ovde proverava.
                val par = ParallelDecoder.decode(ctx, src, anyFormat = true)
                val parMs = (System.nanoTime() - t) / 1_000_000
                if (par == null) {
                    android.util.Log.i(ParallelDecoder.TAG, "decodetest $name: sekv $seqMs ms, paralelno ODBIJENO (rezerva radi)")
                    continue
                }
                val sl = seq.left.asFloatBuffer(); val sr = seq.right.asFloatBuffer()
                val pl = par.left.asFloatBuffer(); val pr = par.right.asFloatBuffer()
                val n = minOf(seq.frames, par.frames)
                var maxDiff = 0f
                var firstBad = -1
                var lastBad = -1
                var bad = 0L
                for (i in 0 until n) {
                    val d = maxOf(kotlin.math.abs(sl.get(i) - pl.get(i)), kotlin.math.abs(sr.get(i) - pr.get(i)))
                    if (d > maxDiff) maxDiff = d
                    if (d > 1e-3f) { if (firstBad < 0) firstBad = i; lastBad = i; bad++ }
                }
                if (firstBad >= 0) {
                    // Razvojni trag: 2 s oko prve razlike, levi kanal, oba dekodiranja.
                    val from = maxOf(0, firstBad - par.sampleRate)
                    val len = minOf(2 * par.sampleRate, n - from)
                    for ((tag, buf) in listOf("seq" to sl, "par" to pl)) {
                        val bb = java.nio.ByteBuffer.allocate(len * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until len) bb.putFloat(buf.get(from + i))
                        File(ctx.getExternalFilesDir(null), "$name.$tag.$from.f32").writeBytes(bb.array())
                    }
                }
                android.util.Log.i(ParallelDecoder.TAG, "decodetest $name: loših $bad, poslednja @ $lastBad")
                android.util.Log.i(ParallelDecoder.TAG, ("decodetest %s: sekv %d ms, paralelno %d ms (%.1fx), " +
                    "okvira %d / %d, najveća razlika %.6f%s").format(name, seqMs, parMs, seqMs.toDouble() / parMs,
                    seq.frames, par.frames, maxDiff, if (firstBad >= 0) ", PRVA LOŠA @ $firstBad" else ""))
            } catch (e: Throwable) {
                android.util.Log.e(ParallelDecoder.TAG, "decodetest $name: ${e.message}", e)
            }
        }
        // Prava ulazna tačka (razdvajanje): koji put bira i koliko traje.
        for (name in names.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            runCatching { AudioDecoder.decode(ctx, AudioSource.FromFile(File(ctx.getExternalFilesDir(null), name))) }
                .onFailure { android.util.Log.e(ParallelDecoder.TAG, "decode $name: ${it.message}") }
        }
        android.util.Log.i(ParallelDecoder.TAG, "decodetest: gotov")
    }, "MazutDecodeTest").start()
}

/**
 * Petlja, brzina i metronom u plejeru — ono što se sa adb-a ne može dodirnuti.
 * `MazutPlayer` svake ~2 s loguje položaj, brzinu i petlju: u petlji 30–34 s
 * položaj mora da se vrti u tom opsegu, a na 0.5× da raste upola sporije od
 * sata (razmak između redova loga je ~2 s **upisanog** zvuka, pa na 0.5×
 * redovi stižu na ~4 s).
 */
private suspend fun runPracticeTest(p: StemPlayer) {
    val tag = "MazutPlayer"
    delay(2000)
    android.util.Log.i(tag, "practicetest: petlja 30.0–34.0 s")
    p.seek(28.0)
    p.setLoopStart(30.0)
    p.setLoopEnd(34.0)
    delay(14_000)
    android.util.Log.i(tag, "practicetest: brzina 0.5, metronom (${Metronome.bpm} BPM)")
    p.setRate(0.5f)
    Metronome.updateTempoScale(0.5)
    Metronome.start()
    val t0 = System.nanoTime()
    val pos0 = p.positionSeconds
    delay(10_000)
    android.util.Log.i(tag, "practicetest: brzina 0.5, metronom %.1f BPM; za %.1f s sata pomereno %.2f s pesme (u petlji)"
        .format(Metronome.effectiveBpm, (System.nanoTime() - t0) / 1e9, p.positionSeconds - pos0))
    Metronome.stop()
    p.setRate(1f)
    Metronome.updateTempoScale(1.0)
    p.clearLoop()
    android.util.Log.i(tag, "practicetest: petlja obrisana, brzina 1.0")
    delay(4000)
    // Pad niti plejera (pokvaren stem): Play mora ponovo da otvori pesmu na
    // istom mestu i istom brzinom, a ne da glumi sviranje uz tišinu.
    p.seek(60.0)
    p.setRate(0.75f)
    delay(2000)
    p.debugCrashNext = true
    delay(1500)
    android.util.Log.i(tag, "practicetest: posle pada svira %s, greška: %s".format(p.isPlaying, p.failure))
    p.play()
    delay(3000)
    android.util.Log.i(tag, "practicetest: posle Play svira %s, položaj %.1f s, brzina %.2f, greška: %s"
        .format(p.isPlaying, p.positionSeconds, p.rate, p.failure))
    p.setRate(1f)
    // Kraj pesme: nit plejera tu ima naloge u letu iza kraja fajla.
    val tick = p.finishedTick
    p.seek(p.durationSeconds - 3)
    delay(5000)
    android.util.Log.i(tag, "practicetest: kraj pesme %s, svira %s"
        .format(if (p.finishedTick == tick + 1) "javljen jednom" else "GRESKA (${p.finishedTick - tick})", p.isPlaying))
    p.play()
    delay(2500)
    android.util.Log.i(tag, "practicetest: play posle kraja → %.2f s, svira %s".format(p.positionSeconds, p.isPlaying))
    android.util.Log.i(tag, "practicetest: gotov")
}

/**
 * Plejer živi na nivou **procesa**, ne Activity-ja.
 *
 * Ista greška je već jednom napravljena na iOS-u i zapisana u `CLAUDE.md`
 * (`StemMixerEngine` mora ostati singleton, jer SwiftUI ponovo pokreće
 * inicijalizator `ContentView`-a). Ovde je mehanizam drugi a ishod isti:
 * Android sme da uništi i ponovo napravi Activity u svakom trenutku
 * (rotacija, pritisak na memoriju), pa plejer u njenom polju znači da stara
 * nit nastavi da svira dok nova Activity otvori drugu — dva miksa iste pesme
 * razmaknuta nekoliko ms, plus šest iscurelih kodeka po rotaciji.
 */
object PlayerHolder {
    private var player: StemPlayer? = null

    fun forFiles(files: List<File>): StemPlayer? {
        if (files.size != 6 || files.any { !it.isFile || it.length() == 0L }) return null
        val key = files.first().parent
        player?.let { if (it.openedFor == key) return it }
        // Stari plejer se zatvara tek kad se novi otvori. Obrnutim redom bi
        // neuspelo otvaranje (oštećen ili delimično obrisan stem, pa sledeća
        // pesma u plejlisti) ostavilo ekran nad već zatvorenim plejerom, u kom
        // play i seek ne rade ništa. Ovako greška ostavi tekuću pesmu da radi.
        val p = StemPlayer(onState = { /* UI prati preko položaja */ })
        return try {
            p.open(files)
            p.openedFor = key
            release()
            player = p
            p
        } catch (e: Throwable) {
            p.close()
            null
        }
    }

    /** Folder stemova koji je u plejeru otvoren, ili null ako plejera nema. */
    fun openedKey(): String? = player?.openedFor

    fun release() {
        player?.close()
        player = null
    }
}
