package com.tarmi.mazut

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File

/**
 * Akordi **otvorene** pesme — ono što iOS drži u `ContentView` (`chordTrack`,
 * `chordEdits`, `shownChords`, `loadChords`, `setChord`, `resetChord`).
 *
 * Na nivou procesa, kao `PracticeSession`: rotacija pravi novu Activity, a
 * pesma i dalje svira, pa analiza u toku ne sme da se izgubi niti pokrene
 * ponovo.
 */
object ChordSession {
    private const val TAG = "MazutChords"

    /** Prepoznati akordi sa ispravkama preko njih; null dok se računaju (i bez pesme). */
    var shown by mutableStateOf<ChordTrack?>(null)
        private set

    private var dir: File? = null
    private var detected: ChordTrack? = null
    private var edits: List<ChordTrack.Segment> = emptyList()
    /** Redni broj otvaranja — rezultat analize za staru pesmu se odbacuje. */
    @Volatile private var generation = 0

    /**
     * Pesma otvorena: keš ove verzije detektora, inače analiza u pozadini (pa
     * keš). Pesma bez akorda se kešira (prazna), da se ne analizira pri svakom
     * otvaranju; neuspela ili prekinuta analiza (null) ne, da sledeći put
     * pokuša ponovo.
     */
    fun open(stems: List<File>) {
        val d = stems.firstOrNull()?.parentFile ?: return
        val gen = ++generation
        dir = d
        detected = null
        edits = ChordStore.loadEdits(d)        // mali fajl; važi čim stignu akordi
        shown = null
        Thread({
            val t0 = System.nanoTime()
            // Greška ili nestanak memorije (duga pesma: desetine MB po stemu, dok
            // svira i tempo) ne sme da obori aplikaciju usred puštanja — pesma
            // tada samo ostane bez akorda, a ništa se ne kešira, pa sledeće
            // otvaranje pokuša ponovo.
            val track = try {
                val skipCache = forceOnce.also { forceOnce = false }
                val cached = if (skipCache) null
                    else ChordStore.load(d)?.takeIf { it.version == ChordDetector.VERSION }
                val t = cached ?: ChordDetector.detect(stems) { gen != generation }
                    ?.also { ChordStore.save(d, it) }
                Log.i(TAG, "akordi: ${t?.chords?.size ?: "nema"} " +
                    "(${if (cached != null) "keš" else "analiza"}) za ${(System.nanoTime() - t0) / 1_000_000} ms")
                t
            } catch (e: Throwable) {
                Log.e(TAG, "analiza akorda nije uspela", e)
                null
            }
            Handler(Looper.getMainLooper()).post {
                if (gen != generation) return@post
                detected = track
                refresh()
                if (devTest) runDevTest()
            }
        }, "MazutChords").apply { priority = Thread.MIN_PRIORITY }.start()
    }

    fun close() {
        generation++
        dir = null
        detected = null
        edits = emptyList()
        shown = null
    }

    private fun refresh() {
        shown = detected?.applying(edits)
    }

    /**
     * Korisnik je ispravio akord: `target` (odsečak prikazanih akorda) postaje
     * `root`/`minor` (root null = bez akorda). Sa `everywhere` se menja i svaki
     * *prepoznat* odsečak sa istim akordom — detektor rado ponavlja grešku, a
     * ono što je korisnik ručno postavio ostaje. `forDir`: pesma za koju je
     * ispravka; ako je plejer u međuvremenu prešao na drugu, odbija se.
     */
    fun setChord(forDir: File?, target: ChordTrack.Segment, root: Int?, minor: Boolean, everywhere: Boolean) {
        val d = dir ?: return
        if (forDir != d) return
        val current = shown ?: return
        val targets = ArrayList<ChordTrack.Segment>().apply { add(target) }
        if (everywhere) targets += current.chords.filter {
            it.sameChord(target) && it.edited != true && it.start != target.start
        }
        var e = edits
        for (t in targets) {
            // Sačuvane ispravke se nikad ne preklapaju: starije gube deo ispod nove.
            e = ChordTrack.editsWithout(e, t.start, t.end) +
                ChordTrack.Segment(t.start, t.end, root, minor, edited = true)
        }
        edits = e
        ChordStore.saveEdits(d, e)
        refresh()
    }

    /** Nazad na prepoznato u opsegu `target` — samo tu; ispravka preko ivice zadrži deo van. */
    fun resetChord(forDir: File?, target: ChordTrack.Segment) {
        val d = dir ?: return
        if (forDir != d) return
        edits = ChordTrack.editsWithout(edits, target.start, target.end)
        ChordStore.saveEdits(d, edits)
        refresh()
    }

    // ---- adb (samo debug build; MainActivity ih postavlja) ----

    /** `--es chordsheet wheel|edit`: plejer otvori taj prozor čim akordi stignu. */
    var devSheet by mutableStateOf<String?>(null)
    /** `--ez chordtest true`: posle učitavanja proveri ispravku i povratak (log `MazutChords`). */
    @Volatile var devTest = false
    /** `--ez rechord true`: sledeće otvaranje jednom zanemari keš (merenje hladnog otvaranja). */
    @Volatile var forceOnce = false

    private fun runDevTest() {
        devTest = false
        Log.i(TAG, "chordtest: počinje")
        val d = dir ?: return Log.i(TAG, "chordtest: nema pesme").let { }
        val track = shown ?: return Log.i(TAG, "chordtest: nema akorda (null)").let { }
        val target = track.chords.firstOrNull { it.root != null && it.edited != true }
            ?: return Log.i(TAG, "chordtest: nema akorda").let { }
        val t = (target.start + target.end) / 2
        val wanted = ((target.root ?: 0) + 1) % 12
        val same = track.chords.count { it.sameChord(target) && it.edited != true }
        setChord(d, target, wanted, minor = false, everywhere = true)
        val after = shown!!
        val changed = after.chords.count { it.root == wanted && !it.minor && it.edited == true }
        val atT = after.indexAt(t)?.let { after.chords[it] }
        val file = File(d, "chord-edits.json").isFile
        resetChord(d, after.chords[after.indexAt(t)!!])
        // Povratak samo na ovom mestu; ostale ispravke („sve“) poništi redom.
        while (true) {
            val e = shown!!.chords.firstOrNull { it.edited == true } ?: break
            resetChord(d, e)
        }
        val back = shown!!
        val ok = atT?.root == wanted && changed >= 1 && file && back == detected &&
            !File(d, "chord-edits.json").exists()
        Log.i(TAG, "chordtest: ${track.nameOf(target)}@${"%.2f".format(t)} → ${after.nameOf(atT!!)}, " +
            "istih $same, ispravljenih $changed, fajl $file, vraćeno ${back == detected} → ${if (ok) "OK" else "GREŠKA"}")
    }

    /** Folder otvorene pesme — uz ispravku, da se ne upiše u pogrešnu pesmu. */
    val songDir: File? get() = dir
}
