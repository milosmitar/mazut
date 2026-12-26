package com.tarmi.mazut

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Sinhrono puštanje šest stemova.
 *
 * **Zašto ne šest plejera.** Šest `AudioTrack`-ova (ili `ExoPlayer`-a) ima šest
 * satova i drifta jedan od drugog — kad slušaš isti takt iz šest izvora, to se
 * čuje. Ovde postoji **jedna** nit koja pročita blok N iz svih šest fajlova i
 * odmah ih pomeša, pa je sinhronost tačna po semplu po konstrukciji. iOS isto
 * rešava zajedničkim host-time startom u `StemMixerEngine`; Android nema takav
 * mehanizam, pa je mešanje u svojoj režiji jedini pouzdan put.
 *
 * **Zašto ne Oboe/AAudio.** Oni rešavaju nisku latenciju, a nje ovde nema
 * potrebe: nema živog ulaza, samo reprodukcija. `AudioTrack` u blokirajućem
 * upisu daje i takt i protivpritisak, uz daleko manje koda. Oboe postaje
 * neophodan tek za metronom i proveru ritma, gde latencija jeste bitna.
 *
 * Mešanje i upis su na jednoj niti; dekodiranje je na šest niti-radnika (po
 * stem), koje rade unapred (vidi `loop`). Nema zaključavanja — sa UI niti
 * prelaze samo pojačanja i petlja, svako kao ceo nov objekat (copy-on-write).
 *
 * Brzina (50–100 %, visina tona ostaje) je `PlaybackParams` na tracku, a A–B
 * petlja je skok u nalozima za čitanje, bez praznjenja bafera — pa je bez rupe.
 */
class StemPlayer(private val onState: () -> Unit) {

    /** Folder stemova koji su trenutno otvoreni — da se ne otvaraju dva puta. */
    var openedFor: String? = null

    @Volatile var isPlaying = false
        private set
    @Volatile var durationSeconds = 0.0
        private set
    /**
     * Raste svaki put kad pesma dođe do kraja. UI nema drugog načina da to
     * sazna: `isPlaying` padne na false i kad korisnik pauzira, a položaj na
     * kraju pesme nije tačno jednak trajanju (šest fajlova se razlikuju za
     * okvir-dva AAC-a).
     */
    @Volatile var finishedTick = 0
        private set
    /** Svi čitači su na kraju fajla — sledeće `play()` mora prvo nazad na 0. */
    @Volatile private var atEnd = false
    // Nit plejera cita SAMO `mix`. Glasnoca, mute i solo zive na UI niti i
    // posle svake promene se spakuju u jednu novu nisku (copy-on-write), pa
    // nema ni zaključavanja ni polja koja prelaze granicu niti bez @Volatile.
    @Volatile private var mix = FloatArray(STEMS) { 1f }

    private val volumes = FloatArray(STEMS) { 1f }
    private val muted = BooleanArray(STEMS)
    private var soloed = -1

    private var workers: List<StemWorker> = emptyList()
    private var track: AudioTrack? = null
    private var thread: Thread? = null
    @Volatile private var seekTo = -1.0
    /**
     * Traženje koje nit upravo obrađuje: `seekTo` je već obrisan, a `marks`
     * (pa i `positionSeconds`) još pokazuju stari položaj. `skip` računa od
     * njega, da ponovljeni ±5 s u tom trenutku ne krene od starog mesta.
     */
    @Volatile private var seekInFlight = -1.0
    @Volatile private var running = false
    /** Fajlovi iz `open` — da se posle pada niti plejer otvori ponovo (`recover`). */
    private var openedFiles: List<File>? = null
    /**
     * Poruka za ekran kad nit plejera pukne i ni ponovno otvaranje ne pomogne;
     * null dok sve radi. Na engleskom, jer je vidi korisnik.
     */
    @Volatile var failure: String? = null
        private set
    /** Nit plejera je pukla (ne zatvorena) — `play()` tada prvo otvara ponovo. */
    @Volatile private var crashed = false
    /** Samo `--ez practicetest`: sledeći blok baci grešku, kao pokvaren stem. */
    @Volatile var debugCrashNext = false
    /** Položaj u trenutku pada, za nastavak posle `recover`. */
    @Volatile private var crashedAt = 0.0
    private var sampleRate = SAMPLE_RATE

    // ---- brzina i A–B petlja ----
    //
    // Stanje za ekran je Compose stanje i menja ga samo UI nit. Nit plejera
    // vidi samo `loop` — jedan nepromenljiv objekat, objavljen ceo (isto kao
    // `mix`). Brzinu nit ne vidi uopšte: nju radi `AudioTrack` sam.

    /** Brzina puštanja, visina tona ostaje (1 = original). */
    var rate by mutableStateOf(1f)
        private set
    /** Granice petlje u sekundama (null = nije postavljena). */
    var loopStart by mutableStateOf<Double?>(null)
        private set
    var loopEnd by mutableStateOf<Double?>(null)
        private set
    /** Da li se A–B deo ponavlja (važi samo uz ispravan region). */
    var loopEnabled by mutableStateOf(false)
        private set

    /** Obe granice postavljene i dovoljno razmaknute. */
    val hasLoopRegion: Boolean
        get() {
            val a = loopStart ?: return false
            val b = loopEnd ?: return false
            return b - a >= MIN_LOOP - 0.0001
        }

    /** Aktivna petlja u okvirima — jedino što nit plejera čita od petlje. */
    private class LoopRegion(val start: Long, val end: Long)
    @Volatile private var loop: LoopRegion? = null

    // ---- položaj ----
    //
    // `playbackHeadPosition` broji okvire koje je `AudioTrack` pustio, a posle
    // skoka petlje sa B na A to više nije mesto u pesmi. Zato nit plejera
    // beleži oznake „okvir N upisan u track = okvir C pesme“; položaj je
    // poslednja oznaka koju je glava prošla plus koliko je od nje odmakla.
    // Skok se upisuje tek kad se stvarno upiše, pa ekran prelazi na A tačno
    // kad se A čuje, a ne ~190 ms ranije (koliko je u baferu).
    //
    // Glava broji okvire **sadržaja** i pri brzini ≠ 1 (razvlačenje radi
    // AudioFlinger posle bafera), pa oznake ne znaju ništa o brzini.
    private class Mark(val written: Long, val content: Long)
    @Volatile private var marks: List<Mark> = listOf(Mark(0, 0))

    val positionSeconds: Double
        get() {
            val t = track ?: return 0.0
            val head = runCatching { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL }
                .getOrDefault(0L)
            val ms = marks
            var m = ms[0]
            for (x in ms) if (x.written <= head) m = x
            return ((m.content + (head - m.written)).toDouble() / sampleRate)
                .coerceIn(0.0, durationSeconds)
        }

    fun open(files: List<File>) {
        close()
        require(files.size == STEMS) { "expected $STEMS stems, got ${files.size}" }
        // Ako N-ti citac pukne (iscrpljeni kodeci, neispravan fajl), prethodnih
        // N-1 je vec otvorilo MediaCodec i MediaExtractor. Bez ovoga nikad ne
        // bi dospeli u `readers`, pa ih ni close() ne bi otpustio.
        val rs = ArrayList<StemReader>(files.size)
        try {
            files.forEach { rs.add(StemReader(it)) }
        } catch (e: Throwable) {
            rs.forEach { runCatching { it.release() } }
            throw e
        }
        sampleRate = rs[0].sampleRate
        durationSeconds = rs.maxOf { it.durationUs } / 1_000_000.0

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    // Float izlaz: stemovi su već float, pa nema konverzije,
                    // a odsecanje radimo sami (vidi niže).
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            // ~190 ms: skok petlje sa B na A premotava šest dekodera (flush +
            // ~100 ms predzagrevanja svaki) dok track svira iz bafera. Sa
            // četiri bloka (93 ms) to je bilo na ivici. Cena je samo kašnjenje
            // fejdera/mute-a; pauza i traženje ne čekaju bafer.
            .setBufferSizeInBytes(BLOCK * BUFFER_BLOCKS * 2 * 4)
            .build()
        this.track = track

        workers = rs.mapIndexed { i, r -> StemWorker(r, "mazut-stem$i").also { it.start() } }
        openedFiles = files
        crashed = false
        running = true
        thread = Thread({ loop(track) }, "mazut-player").apply { start() }
    }

    fun play() {
        if (workers.isEmpty()) return
        // Nit plejera je pukla (greška dekodera, stem koji ne odgovara): bez
        // ovoga bi dugme prešlo na „pauza“ uz tišinu i položaj koji stoji.
        if (crashed && !recover()) {
            onState()
            return
        }
        // Posle kraja pesme su čitači na EOS-u i `read` vraća 0. Bez vraćanja
        // na početak `play()` samo ponovo upadne u granu „frames == 0": dugme
        // se prebaci na „pauza" i za manje od 100 ms vrati, a jedini način da
        // se pesma ponovo pusti bio bi prevlačenje po liniji vremena.
        if (atEnd) seekTo = 0.0
        isPlaying = true
        // Prazan track (tek otvoren, ili posle traženja) pušta nit plejera kad
        // ga napuni — vidi `primed`. runCatching: posle pada niti track je već
        // oslobođen (vidi `loop`).
        if (primed && seekTo < 0) track?.let { runCatching { it.play() } }
        onState()
    }

    fun pause() {
        isPlaying = false
        track?.let { runCatching { it.pause() } }
        onState()
    }

    fun toggle() = if (isPlaying) pause() else play()

    /**
     * Posle pada niti: otvori iste stemove ponovo i nastavi gde je stalo, sa
     * istom brzinom i petljom (glasnoće i petlja žive u ovom objektu, pa ih
     * `open` ne dira). Neuspeh ostavi poruku u `failure`.
     */
    private fun recover(): Boolean {
        val files = openedFiles ?: return false
        val at = crashedAt
        val speed = rate
        return try {
            open(files)
            rate = 1f                       // nov track kreće od 1×
            if (speed != 1f) setRate(speed)
            seek(at)
            failure = null
            Log.i(TAG, "plejer ponovo otvoren posle pada, nastavlja od %.1f s".format(at))
            true
        } catch (e: Throwable) {
            Log.e(TAG, "ponovno otvaranje nije uspelo", e)
            failure = "Playback stopped and the song couldn't be reopened. Close it and try again."
            false
        }
    }

    /** Traženje po pesmi; obradi ga sama nit plejera, da nema deljenog stanja. */
    fun seek(seconds: Double) {
        seekTo = seconds.coerceIn(0.0, durationSeconds)
        onState()
    }

    /**
     * Traženje koje sme da izađe iz petlje: cilj iza B je isključuje (iOS `seek`
     * sa `exitsLoop`). Bez toga bi nit plejera takav cilj vratila na A.
     */
    fun seekOutOfLoop(seconds: Double) {
        val b = loopEnd
        if (loopEnabled && b != null && seconds >= b) enableLoop(false)
        seek(seconds)
    }

    /**
     * Skok za `seconds` (± 5 s dugmad). Računa od traženja koje nit još nije
     * obradila, ako ga ima — inače bi brzi dodiri jedan za drugim skakali od
     * istog starog položaja. Preko B uključene petlje nit sama vraća na A.
     */
    fun skip(seconds: Double) {
        val pending = seekTo
        val inFlight = seekInFlight
        val from = when {
            pending >= 0 -> pending
            inFlight >= 0 -> inFlight
            else -> positionSeconds
        }
        seek(from + seconds)
    }

    /**
     * Brzina 50–100 %, visina tona ostaje. Radi je `AudioTrack` sam
     * (`PlaybackParams`, razvlačenje u AudioFlinger-u) — iOS za to ima
     * `AVAudioUnitTimePitch`. Na 100 % AudioFlinger razvlačenje preskače.
     * Vraća false ako uređaj odbije (brzina ostaje stara).
     */
    fun setRate(value: Float): Boolean {
        val r = (value.coerceIn(MIN_RATE, MAX_RATE) * 100).roundToInt() / 100f
        val t = track ?: return false
        if (r == rate) return true
        val ok = runCatching {
            t.playbackParams = PlaybackParams().setSpeed(r).setPitch(1f)
        }.onFailure { Log.w(TAG, "brzina $r odbijena: ${it.message}") }.isSuccess
        if (ok) rate = r
        return ok
    }

    /** A na `time`. Briše B ako bi ostao pre A ili preblizu. */
    fun setLoopStart(time: Double) {
        val a = time.coerceIn(0.0, durationSeconds)
        loopStart = a
        val b = loopEnd
        if (b != null && b - a < MIN_LOOP) {
            loopEnd = null
            loopEnabled = false
        }
        publishLoop()
    }

    /**
     * B na `time` i petlja uključena. False (bez promene) ako A nije
     * postavljeno ili bi B bilo pre A / bliže od `MIN_LOOP`.
     */
    fun setLoopEnd(time: Double): Boolean {
        val a = loopStart ?: return false
        val b = time.coerceIn(0.0, durationSeconds)
        if (b - a < MIN_LOOP) return false
        loopEnd = b
        loopEnabled = true
        publishLoop()
        return true
    }

    /**
     * Obe granice odjednom — prevlačenje po lenjiru (nova petlja, pomeranje,
     * menjanje granice). Primenjuje se jednom, na puštanju prsta; dok traje,
     * linija vremena crta svoj nacrt. False (bez promene) ako je kraće od
     * `MIN_LOOP`.
     */
    fun setLoopRegion(start: Double, end: Double, enabled: Boolean): Boolean {
        val a = start.coerceIn(0.0, durationSeconds)
        val b = end.coerceIn(0.0, durationSeconds)
        if (b - a < MIN_LOOP - 0.0001) return false
        loopStart = a
        loopEnd = b
        loopEnabled = enabled
        publishLoop()
        return true
    }

    fun nudgeLoopStart(delta: Double) {
        val a = loopStart ?: return
        var n = (a + delta).coerceIn(0.0, durationSeconds)
        loopEnd?.let { n = min(n, it - MIN_LOOP) }
        loopStart = max(0.0, n)
        publishLoop()
    }

    fun nudgeLoopEnd(delta: Double) {
        val b = loopEnd ?: return
        var n = (b + delta).coerceIn(0.0, durationSeconds)
        loopStart?.let { n = max(n, it + MIN_LOOP) }
        loopEnd = min(durationSeconds, n)
        publishLoop()
    }

    fun enableLoop(on: Boolean) {
        loopEnabled = on && hasLoopRegion
        publishLoop()
    }

    /**
     * Nazad na A, gde god da je glava (pre, u ili posle petlje). Ako su
     * postavljeni i A i B, petlja se i uključi (iOS `jumpToLoopStart`).
     * Petlja se objavi pre traženja, pa nit plejera odmah zna za nju.
     */
    fun jumpToLoopStart() {
        val a = loopStart ?: return
        if (hasLoopRegion && !loopEnabled) {
            loopEnabled = true
            publishLoop()
        }
        seek(a)
    }

    fun clearLoop() {
        loopStart = null
        loopEnd = null
        loopEnabled = false
        publishLoop()
    }

    /**
     * Vrati sačuvanu petlju odmah posle otvaranja; uključena pomera i glavu na
     * A (da se ne sluša uvod do B). Neispravne vrednosti se odbacuju.
     */
    fun restoreLoop(start: Double, end: Double?, enabled: Boolean) {
        if (start < 0 || start >= durationSeconds) return
        loopStart = start
        if (end != null && end <= durationSeconds && end - start >= MIN_LOOP - 0.0001) {
            loopEnd = end
            loopEnabled = enabled
        }
        publishLoop()
        if (loop != null) seek(start)
    }

    private fun publishLoop() {
        val a = loopStart
        val b = loopEnd
        val region = if (loopEnabled && a != null && b != null && b - a >= MIN_LOOP - 0.0001)
            LoopRegion(frameOf(a), frameOf(b)) else null
        loop = region
        // Pauzirano iza B: odmah na A, da „Play“ ne krene van petlje. Dok
        // svira, to radi nit plejera (vidi `loop`).
        if (region != null && !isPlaying && positionSeconds >= b!!) seek(a!!)
    }

    private fun frameOf(seconds: Double): Long = (seconds * sampleRate).roundToLong()
    private fun usOf(frame: Long): Long = frame * 1_000_000L / sampleRate

    fun setVolume(stem: Int, v: Float) {
        volumes[stem] = v.coerceIn(0f, 1f)
        publish()
    }

    fun volume(stem: Int): Float = volumes[stem]

    fun isMuted(stem: Int) = muted[stem]
    fun isSoloed(stem: Int) = soloed == stem

    fun toggleMute(stem: Int) {
        muted[stem] = !muted[stem]
        publish()
        onState()
    }

    fun toggleSolo(stem: Int) {
        soloed = if (soloed == stem) -1 else stem
        publish()
        onState()
    }

    /** Pojačanje koje nit zaista koristi = glasnoća × (mute/solo). */
    private fun publish() {
        val g = FloatArray(STEMS)
        for (i in 0 until STEMS) {
            g[i] = when {
                muted[i] -> 0f
                soloed >= 0 && soloed != i -> 0f
                else -> volumes[i]
            }
        }
        mix = g
    }

    /**
     * Isprazni track posle skoka (traženje, ili petlja postavljena iza onoga
     * što je već upisano). Vraća gde glava stoji — od toga se broji upisano.
     */
    private fun flushTrack(track: AudioTrack): Long {
        track.pause()
        track.flush()
        // Nije obećano da `flush` vraća glavu na 0 (vidi `Metronome`), pa se
        // broji od onoga gde glava stvarno stoji.
        val w = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        // Ne `play()` odmah: prazan track bi krenuo „na suvo“ (vidi `primed`).
        primed = false
        return w
    }

    /**
     * U tracku ima dovoljno zvuka da krene. Posle otvaranja i svakog praznjenja
     * (traženje) track se pušta tek kad nit upiše `PRIME_BLOCKS` blokova
     * (~70 ms). Ranije je `play()` išao odmah, dok se prvi blokovi tek
     * dekodiraju: track je krenuo prazan (izmereno: 2–11 prekida na startu i
     * posle traženja), a ako stigne delić pa opet presuši, to je čujan zastoj.
     *
     * `play()` sa UI niti i nit plejera se ovde mimoilaze po Dekker-ovom
     * obrascu (obe `@Volatile`): UI upiše `isPlaying` pa čita `primed`, nit
     * upiše `primed` pa čita `isPlaying` — bar jedna strana vidi drugu i pozove
     * `track.play()` (dvostruki poziv ne smeta).
     */
    @Volatile private var primed = false

    // ---- nit plejera ----
    //
    // Dekodiranje NIJE na ovoj niti. Svaki stem ima svoju nit-radnika
    // (`StemWorker`) koja izvršava naloge „pročitaj N okvira od mesta X“ redom
    // kojim stignu. Ova nit izdaje naloge do `LOOKAHEAD` blokova unapred, pa
    // uzima gotove blokove po redu, meša ih trenutnim pojačanjima i piše.
    //
    // Zašto: šest dekodera na jednoj niti čekalo se **redom**, a svako čekanje
    // je IPC ka `media.swcodec` — blok od 23 ms zvuka čitao se 16–40 ms
    // (izmereno), pa je plejer stalno bio na ivici. Skok petlje (premotavanje
    // + predzagrevanje, ~200 ms) prelivao je bafer: 2–3 prekida po skoku.
    // Paralelno i unapred, skok petlje se izda ~370 ms pre nego što se čuje.
    //
    // Petlja se odlučuje pri **izdavanju** naloga (sa B se ide na A), a
    // položaj pri **upisu** (oznaka gde god se blok ne nastavlja na prethodni),
    // pa ekran prelazi na A tačno kad se A čuje. Pojačanja se primenjuju pri
    // upisu, pa fejder kasni samo za baferom tracka, ne i za naloženim.

    private class Cmd(val gen: Int, val seekUs: Long, val start: Long, val frames: Int)
    private class Res(val cmd: Cmd, val data: FloatArray, val got: Int)

    private fun loop(track: AudioTrack) {
        val ws = workers
        val bufs = arrayOfNulls<FloatArray>(STEMS)
        val out = FloatArray(BLOCK * 2)
        var blocks = 0L
        var gen = 0
        var issue = 0L               // sledeći okvir pesme za nalog
        var seekNext = false         // sledeći nalog prvo premotava na `issue`
        val inFlight = ArrayDeque<Cmd>()
        var written = 0L             // upisano u track, u brojanju glave
        var lastEnd = 0L             // okvir pesme gde se završio poslednji upisani blok
        var sincePrime = 0           // blokova upisanih od poslednjeg praznjenja
        // Ostatak bloka koji `pause()` nije pustio u `AudioTrack` — vidi upis
        // na dnu petlje. `out` se ne puni ponovo dok se ovo ne isprazni.
        var pendingFrom = 0
        var pendingTo = 0
        try {
            while (running) {
                val want = seekTo
                if (want >= 0) {
                    seekInFlight = want
                    seekTo = -1.0
                    atEnd = false
                    pendingTo = 0        // posle traženja je stari ostatak pogrešan zvuk
                    gen++                // nalozi u letu postaju bajati
                    issue = frameOf(want)
                    seekNext = true
                    written = flushTrack(track)
                    sincePrime = 0
                    lastEnd = issue
                    marks = listOf(Mark(written, issue))
                    seekInFlight = -1.0
                }
                if (!isPlaying) {
                    Thread.sleep(IDLE_MS)
                    continue
                }
                if (pendingTo > 0) {
                    val wrote = track.write(out, pendingFrom, pendingTo - pendingFrom,
                        AudioTrack.WRITE_BLOCKING)
                    if (wrote < 0) throw IllegalStateException("AudioTrack.write = $wrote")
                    pendingFrom += wrote
                    written += wrote / 2
                    // Opet prekinuto (nova pauza): nazad na vrh, da pauza i
                    // traženje ostanu odzivni.
                    if (pendingFrom < pendingTo) continue
                    pendingTo = 0
                }

                // Izdaj naloge unapred. Na B se nalog sam vraća na A.
                val lp = loop
                while (inFlight.size < LOOKAHEAD) {
                    var seekUs = -1L
                    if (seekNext) { seekUs = usOf(issue); seekNext = false }
                    if (lp != null && issue >= lp.end) {
                        issue = lp.start
                        seekUs = usOf(issue)
                    }
                    val n = if (lp != null && issue < lp.end)
                        min(BLOCK.toLong(), lp.end - issue).toInt() else BLOCK
                    val c = Cmd(gen, seekUs, issue, n)
                    for (w in ws) w.cmds.put(c)
                    inFlight.addLast(c)
                    issue += n
                }

                if (debugCrashNext) { debugCrashNext = false; error("test: namerni pad niti") }
                // Najstariji nalog, od svih šest radnika.
                val c = inFlight.removeFirst()
                var got = 0
                for (i in 0 until STEMS) {
                    val r = ws[i].results.poll(WORKER_TIMEOUT_S, TimeUnit.SECONDS)
                        ?: throw IllegalStateException("stem $i ne odgovara ${WORKER_TIMEOUT_S}s")
                    check(r.cmd === c) { "stem $i van reda" }
                    if (r.got < 0) throw IllegalStateException("stem $i: greška u dekoderu")
                    bufs[i] = r.data
                    got = maxOf(got, r.got)
                }
                fun recycle() { for (i in 0 until STEMS) bufs[i]?.let { ws[i].pool.offer(it) } }

                if (c.gen != gen) { recycle(); continue }          // posle traženja
                val lp2 = loop
                if (lp2 != null) {
                    // Petlja je postavljena/pomerena iza onoga što je već u
                    // tracku: isprazni ga, inače bi se čulo do ~190 ms posle B.
                    if (lastEnd > lp2.end) {
                        pendingTo = 0
                        written = flushTrack(track)
                        sincePrime = 0
                        lastEnd = lp2.start
                        marks = listOf(Mark(written, lp2.start))
                    }
                    // Bajati blokovi iza B (naloženi pre nego što je petlja
                    // postavljena) se bacaju; blok preko B se seče.
                    if (c.start >= lp2.end) { recycle(); continue }
                    if (c.start + got > lp2.end) got = (lp2.end - c.start).toInt()
                }
                if (got == 0) {
                    recycle()
                    if (lp2 != null) continue    // kraj fajla pre B — nalog za A stiže
                    isPlaying = false            // kraj pesme
                    atEnd = true
                    finishedTick++
                    track.pause()
                    onState()
                    continue
                }

                val g = mix
                val n = got * 2
                java.util.Arrays.fill(out, 0, n, 0f)
                for (i in 0 until STEMS) {
                    val gi = g[i]
                    if (gi == 0f) continue
                    val src = bufs[i]!!
                    for (j in 0 until n) out[j] += src[j] * gi
                }
                recycle()
                // Odsecanje je obavezno, ne mera predostrožnosti: AAC dekodiranje
                // prelazi 1.0 (izmereno: vocals 1.033, guitar 1.025), a suma šest
                // stemova pogotovo — bez ovoga puna glasnoća klipuje.
                for (j in 0 until n) out[j] = out[j].coerceIn(-1f, 1f)

                // Blok se ne nastavlja na prethodni (skok petlje) → nova oznaka
                // položaja, na mestu gde ulazi u track.
                if (c.start != lastEnd) marks = (marks + Mark(written, c.start)).takeLast(4)
                lastEnd = c.start + got

                // `pause()` prekida blokirani upis, pa `write` ume da vrati
                // manje od traženog. Ostatak se MORA dopisati, a ne odbaciti:
                // čitači su te semplove već potrošili, pa bi ispali iz zvuka
                // (čujan prekid pri nastavku), a `positionSeconds` — koji
                // broji `playbackHeadPosition` — polako bi se razišao od
                // sadržaja. Dopisuje se na vrhu petlje, da pauza i traženje u
                // međuvremenu prođu.
                val wrote = track.write(out, 0, n, AudioTrack.WRITE_BLOCKING)
                if (wrote < 0) throw IllegalStateException("AudioTrack.write = $wrote")
                written += wrote / 2
                if (wrote < n) {
                    pendingFrom = wrote
                    pendingTo = n
                }
                // Track krene tek kad ima zvuka u sebi (vidi `primed`). Bafer
                // ima mesta za `BUFFER_BLOCKS`, pa upis u još nepušten track ne
                // blokira.
                if (!primed && ++sincePrime >= PRIME_BLOCKS) {
                    sincePrime = 0
                    primed = true
                    if (isPlaying) track.play()
                }

                // Razvojni trag: bez njega se reprodukcija ne može proveriti sa
                // adb-a, jer je `input keyevent` na ovom telefonu zabranjen.
                blocks++
                if (blocks % LOG_EVERY == 0L) {
                    var peak = 0f
                    for (j in 0 until n) { val a = kotlin.math.abs(out[j]); if (a > peak) peak = a }
                    val l = loop
                    // `underrunCount` raste kad track ostane bez zvuka — tako
                    // se sa adb-a vidi da li je skok petlje B→A stigao na vreme.
                    Log.i(TAG, "pozicija %.2f s / %.1f s, vrh %.3f, pojacanja %s, brzina %.2f, petlja %s, prekidi %d"
                        .format(positionSeconds, durationSeconds, peak,
                            g.joinToString(",") { "%.2f".format(it) }, rate,
                            l?.let { "%.2f-%.2f".format(it.start.toDouble() / sampleRate,
                                it.end.toDouble() / sampleRate) } ?: "-",
                            runCatching { track.underrunCount }.getOrDefault(-1)))
                }
            }
        } catch (e: InterruptedException) {
            // zatvaranje
        } catch (e: Throwable) {
            if (running) {
                Log.e(TAG, "plejer je pukao", e)
                crashedAt = positionSeconds
                crashed = true
                failure = "Playback stopped (a stem couldn't be decoded). Press Play to try again."
                isPlaying = false
                onState()
            }
        } finally {
            // Jedino mesto gde se track oslobađa: ovde u njega sigurno niko ne
            // piše. `close()` ga samo pauzira i čeka — `release` dok je ova nit
            // u nativnom `write` bio bi trka u nativnom kodu (isto pravilo kao
            // pisač u `Metronome`).
            runCatching { track.release() }
        }
    }

    /**
     * Jedan stem na svojoj niti: izvršava naloge redom i vraća blokove. Čitač
     * dira samo ova nit, pa nema zaključavanja — i samo ona ga oslobađa, kad
     * izađe: `release` dok je druga nit u `read` bila bi trka u nativnom kodu
     * (isto pravilo kao pisač u `Metronome`).
     */
    private class StemWorker(private val reader: StemReader, name: String) {
        val cmds = LinkedBlockingQueue<Cmd>()
        val results = LinkedBlockingQueue<Res>()
        /** Vraćeni baferi, da se ne pravi 8 KB smeća po bloku po stemu. */
        val pool = ConcurrentLinkedQueue<FloatArray>()
        private val thread = Thread({ run() }, name).apply { priority = Thread.MAX_PRIORITY }

        fun start() = thread.start()

        private fun run() {
            try {
                while (true) {
                    val c = cmds.take()
                    if (c === STOP) break
                    val buf = pool.poll() ?: FloatArray(BLOCK * 2)
                    val got = try {
                        if (c.seekUs >= 0) reader.seekTo(c.seekUs)
                        reader.read(buf, c.frames)
                    } catch (e: Throwable) {
                        Log.e(TAG, "stem ${thread.name}: ${e.message}")
                        -1
                    }
                    results.put(Res(c, buf, got))
                    if (got < 0) break
                }
            } catch (_: InterruptedException) {
            } finally {
                runCatching { reader.release() }
            }
        }

        fun stop() {
            cmds.put(STOP)
            thread.interrupt()
            thread.join(1000)
        }
    }

    fun close() {
        running = false
        isPlaying = false
        // `pause` odblokira `write` koji čeka na mesto u baferu; track oslobađa
        // nit plejera sama kad izađe (vidi kraj `loop`). Ako ne izađe za 1 s
        // (npr. čeka radnika do 3 s), oslobodiće ga kasnije — bezbedno.
        track?.let { runCatching { it.pause() } }
        thread?.interrupt()
        thread?.join(1000)
        if (thread?.isAlive == true) Log.w(TAG, "nit plejera nije izašla za 1 s; track oslobađa sama")
        thread = null
        track = null
        // Radnici sami oslobađaju svoje čitače kad izađu.
        workers.forEach { runCatching { it.stop() } }
        workers = emptyList()
        marks = listOf(Mark(0, 0))
        durationSeconds = 0.0
    }

    companion object {
        private const val TAG = "MazutPlayer"
        private const val STEMS = 6
        private const val BLOCK = 1024
        private const val BUFFER_BLOCKS = 8
        /** Blokova u tracku pre nego što krene (~70 ms), < `BUFFER_BLOCKS`. */
        private const val PRIME_BLOCKS = 7
        /** Blokova naloženih unapred (~370 ms). */
        private const val LOOKAHEAD = 16
        private const val WORKER_TIMEOUT_S = 3L
        private val STOP = Cmd(-1, -1, 0, 0)
        private const val SAMPLE_RATE = 44100
        private const val IDLE_MS = 20L
        private const val LOG_EVERY = 86L     // ~2 s na 1024 frame-a i 44.1 kHz
        /** Najkraća petlja (iOS `minLoopLength`). */
        const val MIN_LOOP = 0.5
        /** Opseg brzine (iOS `rateRange`). */
        const val MIN_RATE = 0.5f
        const val MAX_RATE = 1.0f
    }
}

/**
 * Jedan stem: `MediaExtractor` + `MediaCodec` + mali FIFO, sve na niti svog
 * `StemWorker`-a, pa nema sinhronizacije. `read` uvek napuni ceo blok (dopunjava nulama na
 * kraju fajla) i vrati koliko je semplova bilo **stvarnih** — tako kraj pesme
 * ne pravi škljocaj ni kad se šest fajlova razlikuju za jedan AAC okvir.
 */
private class StemReader(file: File) {
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()

    private var fifo = FloatArray(16384)
    private var head = 0     // indeks prvog nepročitanog float-a
    private var tail = 0     // indeks prvog slobodnog
    private var inputDone = false
    private var outputDone = false
    /** Posle traženja: izlaz pre ovog trenutka (µs) se baca; −1 = ništa. */
    private var skipUntilUs = -1L

    var sampleRate = 44100
        private set
    var durationUs = 0L
        private set
    private var channels = 2
    private var encoding = AudioFormat.ENCODING_PCM_16BIT

    init {
        extractor.setDataSource(file.absolutePath)
        var trackIndex = -1
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                trackIndex = i; break
            }
        }
        require(trackIndex >= 0) { "no audio track in ${file.name}" }
        extractor.selectTrack(trackIndex)
        val format = extractor.getTrackFormat(trackIndex)
        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        if (format.containsKey(MediaFormat.KEY_DURATION)) {
            durationUs = format.getLong(MediaFormat.KEY_DURATION)
        }
        codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
    }

    /**
     * Traženje **tačno na okvir**. Ranije je `SEEK_TO_CLOSEST_SYNC` padao na
     * granicu AAC okvira (do 23 ms pored), što je za traženje svejedno, ali za
     * petlju nije: A bi „plivao“. Sada: premotaj ~100 ms ranije (AAC posle
     * `flush` treba prethodni okvir da bi prvi izlaz bio čist — predzagrevanje),
     * pa odbaci dekodirano do `us` po vremenskoj oznaci izlaza. Svih šest
     * stemova ima iste oznake, pa ostaju poravnati.
     */
    fun seekTo(us: Long) {
        extractor.seekTo(max(0L, us - PREROLL_US), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        // Posle flush() se NE sme zvati start(): to vazi samo za asinhroni
        // rezim. U sinhronom (ovde) flush() ostavlja kodek u Running stanju, pa
        // start() baca IllegalStateException i rusi nit plejera na prvom
        // trazenju.
        codec.flush()
        head = 0; tail = 0
        inputDone = false; outputDone = false
        skipUntilUs = us
    }

    /** Vrati broj STVARNIH frame-ova; ostatak `dst` je nula. */
    fun read(dst: FloatArray, frames: Int): Int {
        val need = frames * 2
        while (tail - head < need && !outputDone) pump()
        val have = min(need, tail - head)
        if (have > 0) System.arraycopy(fifo, head, dst, 0, have)
        if (have < need) java.util.Arrays.fill(dst, have, need, 0f)
        head += have
        if (head == tail) { head = 0; tail = 0 }
        return have / 2
    }

    private fun pump() {
        // Napuni SVE slobodne ulaze, ne jedan. Sa jednim ulazom po krugu izlaz
        // za njega još nije gotov kad ga tražimo, pa `dequeueOutputBuffer`
        // odčeka svoj timeout — šest stemova redom, i blok od 23 ms zvuka se
        // čitao 16–40 ms (izmereno). Plejer je tako stalno bio na ivici, a
        // skok petlje (premotavanje + predzagrevanje) prelivao bi bafer.
        // Sa punim redom dekoder radi unapred i izlaz je obično već tu.
        while (!inputDone) {
            val ii = codec.dequeueInputBuffer(0)
            if (ii < 0) break
            val buf = codec.getInputBuffer(ii)!!
            val n = extractor.readSampleData(buf, 0)
            if (n < 0) {
                codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputDone = true
            } else {
                codec.queueInputBuffer(ii, 0, n, extractor.sampleTime, 0)
                extractor.advance()
            }
        }
        val oi = codec.dequeueOutputBuffer(info, 2000)
        when {
            oi >= 0 -> {
                if (info.size > 0) {
                    val buf = codec.getOutputBuffer(oi)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    append(buf, info.presentationTimeUs)
                }
                codec.releaseOutputBuffer(oi, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
            oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                // Merodavan je IZLAZNI format, isto kao u AudioDecoder-u.
                val out = codec.outputFormat
                sampleRate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                encoding =
                    if (out.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        out.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    else AudioFormat.ENCODING_PCM_16BIT
            }
        }
    }

    private fun append(buf: java.nio.ByteBuffer, ptsUs: Long) {
        buf.order(ByteOrder.nativeOrder())
        val samples = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> buf.remaining() / 4
            else -> buf.remaining() / 2
        }
        val outFrames = samples / channels
        var from = 0
        if (skipUntilUs >= 0) {
            val skip = ((skipUntilUs - ptsUs) * sampleRate + 500_000) / 1_000_000
            // Više od 2 s znači da oznake ne valjaju — bolje pustiti nego
            // progutati pesmu do kraja tražeći trenutak koji nikad ne dođe.
            if (skip in outFrames.toLong()..(2L * sampleRate)) return
            from = skip.coerceIn(0L, outFrames.toLong()).toInt()
            if (skip > 2L * sampleRate) from = 0
            skipUntilUs = -1
        }
        ensure((outFrames - from) * 2)
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val fb = buf.asFloatBuffer()
            for (f in from until outFrames) {
                val l = fb.get(f * channels)
                fifo[tail++] = l
                fifo[tail++] = if (channels > 1) fb.get(f * channels + 1) else l
            }
        } else {
            val sb = buf.asShortBuffer()
            for (f in from until outFrames) {
                val l = sb.get(f * channels) / 32768f
                fifo[tail++] = l
                fifo[tail++] = if (channels > 1) sb.get(f * channels + 1) / 32768f else l
            }
        }
    }

    private fun ensure(extra: Int) {
        if (tail + extra <= fifo.size) return
        if (head > 0) {                       // prvo sabij, pa onda rasti
            System.arraycopy(fifo, head, fifo, 0, tail - head)
            tail -= head; head = 0
        }
        if (tail + extra > fifo.size) fifo = fifo.copyOf(maxOf(fifo.size * 2, tail + extra))
    }

    private companion object {
        const val PREROLL_US = 100_000L
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { extractor.release() }
    }
}
