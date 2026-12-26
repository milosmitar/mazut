package com.tarmi.mazut

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Process
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.io.File

/**
 * Razdvajanje u foreground servisu.
 *
 * Zašto ne običan `Executor` u `Activity`-ju: razdvajanje traje ~5 minuta, a
 * Android sme da ubije proces čim aplikacija nije u prvom planu. Korisnik
 * zaključa ekran i pet minuta rada propadne. iOS to rešava
 * `UIBackgroundModes`; ovde treba foreground servis.
 *
 * **Wake lock je obavezan, ne dodatna mera.** Foreground servis izuzima
 * aplikaciju od Doze-a, ali ne drži CPU budnim kad se ekran ugasi — bez
 * `PARTIAL_WAKE_LOCK` bi se razdvajanje zaustavilo na gašenje ekrana.
 */
class SeparationService : Service() {

    /** startId tekuceg posla; `stopSelf(startId)` ne sme da obori sledeci. */
    @Volatile private var currentStartId = -1
    // Vidi ga korisnik (naslov notifikacije), pa na engleskom.
    @Volatile private var currentLabel = "Separation"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        synchronized(LOCK) { handleStart(intent, startId) }

    /**
     * Android 15+: `dataSync` servis sme u pozadini oko 6 h dnevno. Posle ovog
     * poziva ima nekoliko sekundi da stane, inače sistem obori proces. Segment u
     * toku traje duže od toga, pa servis staje odmah, a radna nit za njim: ona je
     * zato vezana za proces (`worker` u companion-u), ne za ovaj primerak servisa.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        synchronized(LOCK) {
            Log.w(TAG, "isteklo vreme za rad u pozadini")
            if (worker != null) {
                SeparationBus.timeOut()
                // Obaveštenje ide SAD, ne kad radna nit stane: čim servis nije u prvom
                // planu, sistem ume da ubije proces zbog memorije (izmereno: 3 s, 4,5 GB)
                // i korisnik ne bi saznao ništa. Ako nit ipak dočeka kraj, prepisaće ga.
                val n = SeparationBus.lostToTimeout
                if (n > 0) finishNotification("Song separation stopped", timeoutMessage(n))
                // I na disk: HyperOS je posle 17 s prinudno ugasio proces, a to briše i
                // obaveštenja. Ekran poruku pokaže pri sledećem otvaranju.
                if (n > 0) StoppedNotice.save(this, timeoutMessage(n))
            }
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun timeoutMessage(n: Int) =
        if (n == 1) "1 song was not separated: Android limits how long an app may work in the " +
            "background. Add it again and keep Mazut open."
        else "$n songs were not separated: Android limits how long an app may work in the " +
            "background. Add them again and keep Mazut open."

    private fun handleStart(intent: Intent?, startId: Int): Int {
        current = this
        // Svaki isporučen `startId` se pamti, i odbijen — `stopSelf(id)` radi
        // samo sa POSLEDNJIM isporučenim id-om, pa bi nepotvrđen odbijen
        // zahtev ostavio servis pokrenut bez posla i bez notifikacije, zauvek.
        currentStartId = startId
        // Dugme „Cancel" iz notifikacije. Stiže kao običan startService (ne
        // startForegroundService), pa ovde ne treba startForeground().
        if (intent?.action == ACTION_CANCEL) {
            Log.i(TAG, "prekid iz notifikacije")
            SeparationBus.requestCancel()
            if (worker == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        // Poslovi se čitaju SAD, dok intent sigurno postoji — radna nit ga ne sme
        // držati, jer `onStartCommand` sme da dobije null intent.
        val jobs = jobsFrom(intent)
        if (worker != null) {
            Log.i(TAG, "razdvajanje već radi, u red ide još ${jobs.size}")
            SeparationBus.enqueue(jobs)
            // Pozivalac je upotrebio startForegroundService(), pa i na ovoj
            // putanji MORA da se pozove startForeground() — inace sistem rusi
            // proces sa "did not then call Service.startForeground()".
            createChannel()
            startInForeground(notify(currentLabel, "separation in progress", 0, ongoing = true))
            return START_NOT_STICKY
        }
        SeparationBus.enqueue(jobs)
        val first = SeparationBus.next() ?: run {
            // Npr. `--es file X` za fajl obrisan između provere u Activity-ju
            // i pokretanja servisa, ili intent bez izvora.
            Log.e(TAG, "intent bez izvora")
            refuse(startId)
            return START_NOT_STICKY
        }

        currentLabel = first.source.displayName(this)
        createChannel()
        startInForeground(notify(currentLabel, "starting", 0, ongoing = true))
        worker = Thread({ runQueue(first) }, "mazut-separation").apply { start() }
        // START_NOT_STICKY: ako nas sistem ubije, nema smisla da nas vrati sa
        // praznim intentom — korisnik će ponoviti sam.
        return START_NOT_STICKY
    }

    /**
     * Odbijanje zahteva bez posla. Pozivalac je upotrebio
     * `startForegroundService()`, pa i ovde MORA da se pozove
     * `startForeground()` pre zaustavljanja — inače sistem ubije proces
     * („did not then call Service.startForeground()“), isto kao na putanji
     * „već radi“ gore.
     */
    private fun refuse(startId: Int) {
        createChannel()
        startInForeground(notify(currentLabel, "nothing to separate", 0, ongoing = false))
        stopForegroundCompat()
        stopSelf(startId)
    }

    private fun jobsFrom(intent: Intent?): List<SeparationBus.Job> {
        intent ?: return emptyList()
        val name = intent.getStringExtra(EXTRA_FILE)
        val sources: List<AudioSource> = if (name != null) {
            val f = File(getExternalFilesDir(null), name)
            if (f.isFile) listOf(AudioSource.FromFile(f)) else emptyList()
        } else {
            @Suppress("DEPRECATION")
            val uris: List<Uri>? =
                if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
                else intent.getParcelableArrayListExtra(EXTRA_URIS)
            uris.orEmpty().map { AudioSource.FromUri(it) }
        }
        val tuning = MazutSeparator.OrtTuning(
            threads = intent.getIntExtra(EXTRA_THREADS, 0),
            spin = if (intent.hasExtra(EXTRA_SPIN)) intent.getBooleanExtra(EXTRA_SPIN, true) else null,
        )
        return sources.map {
            SeparationBus.Job(
                source = it,
                fresh = intent.getBooleanExtra(EXTRA_FRESH, false),
                wav = intent.getBooleanExtra(EXTRA_WAV, false),
                dumpMix = intent.getBooleanExtra(EXTRA_DUMP_MIX, false),
                export = intent.getBooleanExtra(EXTRA_EXPORT, false),
                tuning = tuning,
            )
        }
    }

    /** Pesme iz reda, jedna za drugom. Neuspela ne prekida ostale. */
    private fun runQueue(first: SeparationBus.Job) {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mazut:separation")
        // Bez brojanja: svaka pesma samo produži rok, a otpušta se jednom, na
        // kraju — između dve pesme CPU ne sme da zaspi.
        lock.setReferenceCounted(false)
        var done = 0
        val failures = mutableListOf<String>()
        try {
            var job = first
            while (true) {
                // Rok je sigurnosna mreža: ako nam nešto pukne tako da release()
                // ne stigne, baterija se ne prazni do kraja dana.
                lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                val label = job.source.displayName(this)
                currentLabel = label
                val result = runOne(job, label)
                when (result) {
                    is MazutSeparator.Result.Done -> done++
                    is MazutSeparator.Result.Failed -> failures.add("$label: ${result.message}")
                    is MazutSeparator.Result.Cancelled -> {}
                }
                job = nextOrFinish(label, result, done, failures) ?: break
            }
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private fun runOne(job: SeparationBus.Job, label: String): MazutSeparator.Result {
        var lastNotify = 0L
        return try {
            val separator = MazutSeparator(this)
            val result = separator.separate(
                source = job.source,
                fresh = job.fresh,
                wav = job.wav,
                dumpMix = job.dumpMix,
                tuning = job.tuning,
                isCancelled = { SeparationBus.cancelRequested },
            ) { stage, fraction ->
                val index = SeparationBus.index
                val total = SeparationBus.total
                SeparationBus.publish(
                    SeparationBus.State.Working(
                        label, stage, fraction, cancelling = SeparationBus.cancelRequested,
                        index = index, total = total,
                    )
                )
                // Notifikacija se osvežava najviše jednom u sekundi; češće je
                // samo opterećenje za sistem, a korisnik ne vidi razliku.
                val now = System.currentTimeMillis()
                // Posle `onTimeout` servis više ne postoji: notifikacija „u toku" bi ostala da visi.
                if (now - lastNotify >= NOTIFY_INTERVAL_MS && !SeparationBus.currentTimedOut) {
                    lastNotify = now
                    val text = if (total > 1) "$index of $total · $stage" else stage
                    update(notify(label, text, (fraction * 100).toInt(), ongoing = true))
                }
            }
            if (result is MazutSeparator.Result.Done && job.export) {
                runCatching { separator.exportStems(result.files) }
            }
            result
        } catch (e: Throwable) {
            Log.e(TAG, "razdvajanje je puklo", e)
            MazutSeparator.Result.Failed(e.message ?: e.toString())
        }
    }

    /**
     * Sledeća pesma, ili kraj: objavi ishod, otpusti radnika i zaustavi servis.
     *
     * Pod istim ključem kao `onStartCommand`, jer su red, `worker` i
     * `currentStartId` jedno stanje a menjaju se sa dve niti. Bez toga postoji
     * uzan prozor: ova metoda vidi prazan red, novi zahtev u tom trenutku stane
     * u red jer `worker` još postoji, i niko ga nikad ne uzme.
     *
     * `stopSelf(currentStartId)`, ne id prvog posla: dok je radio, mogao je
     * stići zahtev sa novijim id-om, a `stopSelf` sa starijim sistem ignoriše
     * i servis ostane da visi. `current`, ne `this`: posle `onTimeout` je zahtev
     * mogao da stigne novom primerku servisa, a ova nit i dalje pripada starom.
     */
    private fun nextOrFinish(
        label: String,
        last: MazutSeparator.Result,
        done: Int,
        failures: List<String>,
    ): SeparationBus.Job? = synchronized(LOCK) {
        val timedOut = SeparationBus.currentTimedOut
        SeparationBus.songEnded(cancelled = last is MazutSeparator.Result.Cancelled)
        val unfinished = SeparationBus.lostToTimeout
        // Nit je ipak dočekala kraj pesme: na disk ide tačan broj, dok ga ekran ne pokaže.
        if (timedOut) StoppedNotice.save(this, if (unfinished > 0) timeoutMessage(unfinished) else null)
        SeparationBus.next()?.let { return it }
        if (SeparationBus.total > 1 || unfinished > 0) {
            val problems = failures.toMutableList()
            if (unfinished > 0) problems.add(timeoutMessage(unfinished))
            SeparationBus.publish(SeparationBus.State.Finished(done, problems))
            val notDone = failures.size + unfinished
            val text = if (notDone == 0) "$done done" else "$done done, $notDone not separated"
            finishNotification("Song separation", text)
        } else when (last) {
            is MazutSeparator.Result.Done -> {
                SeparationBus.publish(
                    SeparationBus.State.Done(label, last.files, last.fromCache, last.elapsedMs)
                )
                finishNotification(
                    label,
                    if (last.fromCache) "from cache" else "done in ${last.elapsedMs / 1000} s",
                )
            }
            is MazutSeparator.Result.Cancelled -> {
                // Kao iOS: prekid nije greška — nema dijaloga ni završne
                // notifikacije, ekran se samo vraća na listu.
                SeparationBus.publish(SeparationBus.State.Idle)
            }
            is MazutSeparator.Result.Failed -> {
                SeparationBus.publish(SeparationBus.State.Failed(label, last.message))
                finishNotification(label, "failed: ${last.message}")
            }
        }
        SeparationBus.endBatch()
        worker = null
        current?.run {
            stopForegroundCompat()
            stopSelf(currentStartId)
        }
        current = null
        return null
    }

    // ---- notifikacije ----

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Song separation", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Progress of separating a song into six stems" }
        )
    }

    private fun notify(label: String, stage: String, percent: Int, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, SeparationService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(label)
            .setContentText(if (percent > 0) "$stage — $percent %" else stage)
            .setStyle(Notification.BigTextStyle())   // duža poruka se vidi cela kad se raširi
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(open)
            .setOngoing(ongoing)
            .apply {
                if (ongoing) {
                    setProgress(100, percent.coerceIn(0, 100), percent <= 0)
                    addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
                }
            }
            .build()
    }

    private fun startInForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun update(n: Notification) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }

    /** Završna notifikacija ostaje, ali bez progress bara i bez `ongoing`. */
    private fun finishNotification(label: String, text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_DONE_ID, notify(label, text, 0, ongoing = false))
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 33) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
    }

    companion object {
        private const val TAG = "MazutSeparator"

        // Radna nit i servis pripadaju procesu, ne primerku servisa — vidi `onTimeout`.
        private val LOCK = Any()
        @Volatile private var worker: Thread? = null
        @Volatile private var current: SeparationService? = null

        private const val CHANNEL = "separation"
        private const val NOTIF_ID = 1
        private const val NOTIF_DONE_ID = 2
        private const val NOTIFY_INTERVAL_MS = 1_000L

        // Pesma od 3.5 min traje ~5 min; 30 minuta pokriva i duge komade i
        // slabije telefone, a i dalje je rok.
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        const val ACTION_CANCEL = "com.tarmi.mazut.CANCEL_SEPARATION"
        const val EXTRA_FILE = "file"
        const val EXTRA_URIS = "uris"
        const val EXTRA_FRESH = "fresh"
        const val EXTRA_WAV = "wav"
        const val EXTRA_DUMP_MIX = "dumpMix"
        const val EXTRA_EXPORT = "export"
        const val EXTRA_THREADS = "threads"
        const val EXTRA_SPIN = "spin"

        fun start(
            context: Context,
            file: String? = null,
            uris: List<Uri> = emptyList(),
            fresh: Boolean = false,
            wav: Boolean = false,
            dumpMix: Boolean = false,
            export: Boolean = false,
            tuning: MazutSeparator.OrtTuning = MazutSeparator.OrtTuning(),
        ) {
            val intent = Intent(context, SeparationService::class.java).apply {
                file?.let { putExtra(EXTRA_FILE, it) }
                if (uris.isNotEmpty()) {
                    putParcelableArrayListExtra(EXTRA_URIS, ArrayList(uris))
                    grantRead(this, uris)
                }
                putExtra(EXTRA_FRESH, fresh)
                putExtra(EXTRA_WAV, wav)
                putExtra(EXTRA_DUMP_MIX, dumpMix)
                putExtra(EXTRA_EXPORT, export)
                if (tuning.threads > 0) putExtra(EXTRA_THREADS, tuning.threads)
                tuning.spin?.let { putExtra(EXTRA_SPIN, it) }
            }
            try {
                context.startForegroundService(intent)
                return
            } catch (e: SecurityException) {
                // Dozvola za neku od pesama više ne važi (ekran koji ju je dobio je
                // zatvoren, ili je druga aplikacija nije ni dala), pa ne možemo ni da
                // je prenesemo. Prenosi se samo za one koje držimo; ostale se prijave
                // svaka svojom porukom, umesto da aplikacija padne.
                Log.w(TAG, "dozvola se ne može preneti na servis: ${e.message}")
            }
            grantRead(intent, uris.filter {
                context.checkUriPermission(
                    it, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION,
                ) == PackageManager.PERMISSION_GRANTED
            })
            try {
                context.startForegroundService(intent)
            } catch (e: SecurityException) {
                Log.w(TAG, "ni provereni ne prolaze, kreće bez prenosa: ${e.message}")
                grantRead(intent, emptyList())
                context.startForegroundService(intent)
            }
        }

        /**
         * Dozvola za čitanje pripada ekranu koji ju je dobio. Red od više pesama
         * traje i pola sata, a ekran za to vreme može da nestane — zato se
         * dozvola prenosi i na servis.
         */
        private fun grantRead(intent: Intent, uris: List<Uri>) {
            if (uris.isEmpty()) {
                intent.clipData = null
                intent.flags = intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION.inv()
                return
            }
            intent.clipData = ClipData.newRawUri("songs", uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}

/** Poruka da je sistem prekinuo razdvajanje, sačuvana za slučaj da proces ne preživi. */
object StoppedNotice {
    private const val KEY = "separationStopped"

    // `commit`, ne `apply`: proces može da nestane svakog trena.
    fun save(context: Context, message: String?) {
        prefs(context).edit().putString(KEY, message).commit()
    }

    fun read(context: Context): String? = prefs(context).getString(KEY, null)

    private fun prefs(context: Context) = context.getSharedPreferences("mazut", Context.MODE_PRIVATE)
}
