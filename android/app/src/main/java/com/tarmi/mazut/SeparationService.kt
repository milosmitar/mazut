package com.tarmi.mazut

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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

    // @Volatile: `worker` se upisuje sa radne niti a cita sa glavne. Bez toga
    // `onStartCommand` moze videti ustajalu ne-null vrednost i tiho odbiti novi
    // zahtev — korisnik izabere pesmu i nista se ne desi.
    @Volatile private var worker: Thread? = null
    /** startId tekuceg posla; `stopSelf(startId)` ne sme da obori sledeci. */
    @Volatile private var currentStartId = -1
    // Vidi ga korisnik (naslov notifikacije), pa na engleskom.
    @Volatile private var currentLabel = "Separation"

    override fun onBind(intent: Intent?): IBinder? = null

    @Synchronized
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        if (worker != null) {
            Log.i(TAG, "razdvajanje već radi, ignorišem novi zahtev")
            // Pozivalac je upotrebio startForegroundService(), pa i na ovoj
            // putanji MORA da se pozove startForeground() — inace sistem rusi
            // proces sa "did not then call Service.startForeground()".
            createChannel()
            startInForeground(notify(currentLabel, "separation in progress", 0, ongoing = true))
            return START_NOT_STICKY
        }
        intent ?: run {
            Log.e(TAG, "onStartCommand bez intenta")
            refuse(startId)
            return START_NOT_STICKY
        }
        val source = sourceFrom(intent) ?: run {
            // Npr. `--es file X` za fajl obrisan između provere u Activity-ju
            // i pokretanja servisa, ili intent bez izvora.
            Log.e(TAG, "intent bez izvora")
            refuse(startId)
            return START_NOT_STICKY
        }

        currentLabel = source.displayName(this)
        createChannel()
        startInForeground(notify(currentLabel, "starting", 0, ongoing = true))

        // Prekidači se čitaju SAD, dok intent sigurno postoji — radna nit ga ne
        // sme držati, jer `onStartCommand` sme da dobije null intent.
        val fresh = intent.getBooleanExtra(EXTRA_FRESH, false)
        val wav = intent.getBooleanExtra(EXTRA_WAV, false)
        val dumpMix = intent.getBooleanExtra(EXTRA_DUMP_MIX, false)
        val export = intent.getBooleanExtra(EXTRA_EXPORT, false)
        val tuning = MazutSeparator.OrtTuning(
            threads = intent.getIntExtra(EXTRA_THREADS, 0),
            spin = if (intent.hasExtra(EXTRA_SPIN)) intent.getBooleanExtra(EXTRA_SPIN, true) else null,
        )

        SeparationBus.clearCancel()
        worker = Thread({ run(source, fresh, wav, dumpMix, export, tuning) }, "mazut-separation")
            .apply { start() }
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

    private fun sourceFrom(intent: Intent?): AudioSource? {
        intent ?: return null
        intent.getStringExtra(EXTRA_FILE)?.let { name ->
            val f = File(getExternalFilesDir(null), name)
            return if (f.isFile) AudioSource.FromFile(f) else null
        }
        @Suppress("DEPRECATION")
        val uri: Uri? =
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_URI, Uri::class.java)
            else intent.getParcelableExtra(EXTRA_URI)
        return uri?.let { AudioSource.FromUri(it) }
    }

    private fun run(
        source: AudioSource,
        fresh: Boolean = false,
        wav: Boolean = false,
        dumpMix: Boolean = false,
        export: Boolean = false,
        tuning: MazutSeparator.OrtTuning = MazutSeparator.OrtTuning(),
    ) {
        // Ime za prikaz se razreši jednom: za SAF `Uri` je to upit nad
        // `ContentResolver`-om, a treba i notifikaciji i `SeparationBus`-u.
        val label = source.displayName(this)
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mazut:separation")
        // Rok na wake lock-u je sigurnosna mreža: ako nam nešto pukne tako da
        // release() ne stigne, baterija se ne prazni do kraja dana.
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        var lastNotify = 0L
        try {
            val separator = MazutSeparator(this)
            val result = separator.separate(
                source = source,
                fresh = fresh,
                wav = wav,
                dumpMix = dumpMix,
                tuning = tuning,
                isCancelled = { SeparationBus.cancelRequested },
            ) { stage, fraction ->
                SeparationBus.publish(
                    SeparationBus.State.Working(
                        label, stage, fraction, cancelling = SeparationBus.cancelRequested
                    )
                )
                // Notifikacija se osvežava najviše jednom u sekundi; češće je
                // samo opterećenje za sistem, a korisnik ne vidi razliku.
                val now = System.currentTimeMillis()
                if (now - lastNotify >= NOTIFY_INTERVAL_MS) {
                    lastNotify = now
                    update(notify(label, stage, (fraction * 100).toInt(), ongoing = true))
                }
            }
            when (result) {
                is MazutSeparator.Result.Done -> {
                    if (export) runCatching { separator.exportStems(result.files) }
                    SeparationBus.publish(
                        SeparationBus.State.Done(
                            label, result.files, result.fromCache, result.elapsedMs
                        )
                    )
                    finishNotification(
                        label,
                        if (result.fromCache) "from cache"
                        else "done in ${result.elapsedMs / 1000} s",
                    )
                }
                is MazutSeparator.Result.Cancelled -> {
                    // Kao iOS: prekid nije greška — nema dijaloga ni završne
                    // notifikacije, ekran se samo vraća na listu.
                    SeparationBus.publish(SeparationBus.State.Idle)
                }
                is MazutSeparator.Result.Failed -> {
                    SeparationBus.publish(
                        SeparationBus.State.Failed(label, result.message)
                    )
                    finishNotification(label, "failed: ${result.message}")
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "razdvajanje je puklo", e)
            SeparationBus.publish(
                SeparationBus.State.Failed(label, e.message ?: e.toString())
            )
            finishNotification(label, "failed")
        } finally {
            if (lock.isHeld) lock.release()
            finishJob()
        }
    }

    /**
     * Kraj posla: otpusti radnika i zaustavi servis.
     *
     * `@Synchronized`, zajedno sa `onStartCommand`, jer su `worker` i
     * `currentStartId` jedno stanje a menjaju se sa dve niti. Bez toga postoji
     * uzan prozor: ova metoda postavi `worker = null`, novi zahtev u tom
     * trenutku prođe i pokrene sledeći posao, a onda ova pozove
     * `stopForeground` + `stopSelf` i obori baš taj tek pokrenuti posao — tačno
     * ono što `stopSelf(id)` umesto golog `stopSelf()` treba da spreči.
     *
     * `stopSelf(currentStartId)`, ne id ovog posla: dok je radio, mogao je
     * stići odbijen zahtev sa novijim id-om, a `stopSelf` sa starijim sistem
     * ignoriše i servis ostane da visi.
     */
    @Synchronized
    private fun finishJob() {
        worker = null
        stopForegroundCompat()
        stopSelf(currentStartId)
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
        private const val CHANNEL = "separation"
        private const val NOTIF_ID = 1
        private const val NOTIF_DONE_ID = 2
        private const val NOTIFY_INTERVAL_MS = 1_000L

        // Pesma od 3.5 min traje ~5 min; 30 minuta pokriva i duge komade i
        // slabije telefone, a i dalje je rok.
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        const val ACTION_CANCEL = "com.tarmi.mazut.CANCEL_SEPARATION"
        const val EXTRA_FILE = "file"
        const val EXTRA_URI = "uri"
        const val EXTRA_FRESH = "fresh"
        const val EXTRA_WAV = "wav"
        const val EXTRA_DUMP_MIX = "dumpMix"
        const val EXTRA_EXPORT = "export"
        const val EXTRA_THREADS = "threads"
        const val EXTRA_SPIN = "spin"

        fun start(
            context: Context,
            file: String? = null,
            uri: Uri? = null,
            fresh: Boolean = false,
            wav: Boolean = false,
            dumpMix: Boolean = false,
            export: Boolean = false,
            tuning: MazutSeparator.OrtTuning = MazutSeparator.OrtTuning(),
        ) {
            val intent = Intent(context, SeparationService::class.java).apply {
                file?.let { putExtra(EXTRA_FILE, it) }
                uri?.let { putExtra(EXTRA_URI, it) }
                putExtra(EXTRA_FRESH, fresh)
                putExtra(EXTRA_WAV, wav)
                putExtra(EXTRA_DUMP_MIX, dumpMix)
                putExtra(EXTRA_EXPORT, export)
                if (tuning.threads > 0) putExtra(EXTRA_THREADS, tuning.threads)
                tuning.spin?.let { putExtra(EXTRA_SPIN, it) }
            }
            context.startForegroundService(intent)
        }
    }
}
