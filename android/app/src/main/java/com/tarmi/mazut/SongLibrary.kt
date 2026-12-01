package com.tarmi.mazut

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Jedna keširana pesma, onako kako je lista prikazuje — iOS `CachedSong`.
 *
 * Ime, izvođač, trajanje i datum ne mogu da se izvedu iz samih stemova (ključ
 * keša je heš **sadržaja** izvornog fajla, pa u imenu foldera nema ničega), zato
 * ih razdvajanje upisuje u `meta.json` pored stemova. Pesma bez tog fajla
 * (razdvojena pre ove verzije) i dalje se prikazuje — samo pod kratkim hešom,
 * dok je korisnik ponovo ne izabere.
 */
data class CachedSong(
    /** Ključ keša: SHA256 sadržaja izvornog fajla. */
    val id: String,
    /** Ime izvornog fajla bez ekstenzije; prazno ako nije zapisano. */
    val name: String,
    val dateMs: Long,
    val duration: Double,
    val sizeBytes: Long,
    val cover: File?,
    val storedArtist: String,
    /** Šest fajlova u **redu modela** (`NativeSeparator.STEM_NAMES`). */
    val stems: List<File>,
) {
    /** Zapisani izvođač, inače prefiks iz imena „Izvođač - Naslov“. */
    val artist: String
        get() {
            if (storedArtist.isNotEmpty()) return storedArtist
            val i = name.indexOf(" - ")
            return if (i < 0) "" else name.substring(0, i).trim()
        }

    /**
     * Naslov bez izvođača. Kad izvođač postoji u `meta.json`, prefiks „X - “
     * se skida samo ako je X baš taj izvođač — inače je deo naslova
     * („01 - Intro“ u albumu označenom sa „Foo“).
     */
    val title: String
        get() {
            if (name.isEmpty()) return "Song ${id.take(8)}"
            val i = name.indexOf(" - ")
            if (i < 0) return name
            if (storedArtist.isNotEmpty() &&
                !name.substring(0, i).trim().equals(storedArtist, ignoreCase = true)
            ) return name
            return name.substring(i + 3).trim()
        }

    /** „IZVOĐAČ - Naslov“, ili samo naslov kad izvođača nema (iOS `SongRow.label`). */
    val display: String
        get() = if (artist.isEmpty()) title else "${artist.uppercase()} - $title"
}

/** Kriterijum sortiranja liste (iOS `LibrarySort`). */
enum class LibrarySort(val key: String, val label: String) {
    DATE("date", "Date"),
    TITLE("title", "Title"),
    ARTIST("artist", "Artist"),
    DURATION("duration", "Duration");

    companion object {
        fun from(key: String?) = entries.firstOrNull { it.key == key } ?: DATE
    }
}

/**
 * Lista keširanih pesama i njihov `meta.json`.
 *
 * Isti podaci kao na iOS-u (`StemCache.library()`), ali bez njegovog
 * `NSLock`-a: ovde `meta.json` dira samo razdvajanje (radna nit servisa) i
 * dopuna pri čitanju liste, i to kroz `synchronized` ispod.
 */
object SongLibrary {

    private const val TAG = "MazutLibrary"
    private const val META = "meta.json"
    private const val COVER = "cover.jpg"
    /** Najveća strana sličice — u listi je 44 dp, pa je 256 px dovoljno i na xxhdpi. */
    private const val COVER_SIDE = 256

    private val lock = Any()

    fun all(context: Context): List<CachedSong> {
        val cache = StemCache(context)
        val dirs = cache.rootDir().listFiles()?.filter { it.isDirectory } ?: return emptyList()
        val songs = ArrayList<CachedSong>(dirs.size)
        for (dir in dirs) {
            val hash = dir.name
            val stems = cache.completeStems(hash) ?: continue   // nepotpun folder → preskoči
            val meta = readMeta(dir)
            var duration = meta.optString("duration").toDoubleOrNull() ?: 0.0
            if (duration <= 0) {
                duration = durationOf(stems.first())
                if (duration > 0) writeMeta(dir) { it.put("duration", duration.toString()) }
            }
            val cover = File(dir, COVER).takeIf { it.isFile && it.length() > 0 }
            songs.add(
                CachedSong(
                    id = hash,
                    name = meta.optString("name"),
                    dateMs = meta.optString("date").toLongOrNull() ?: dir.lastModified(),
                    duration = duration,
                    sizeBytes = folderSize(dir),
                    cover = cover,
                    storedArtist = meta.optString("artist"),
                    stems = stems,
                )
            )
        }
        return songs.sortedByDescending { it.dateMs }
    }

    fun sorted(songs: List<CachedSong>, by: LibrarySort): List<CachedSong> = when (by) {
        LibrarySort.DATE -> songs.sortedByDescending { it.dateMs }
        LibrarySort.TITLE -> songs.sortedBy { it.title.lowercase() }
        LibrarySort.ARTIST -> songs.sortedBy { it.artist.lowercase() }
        LibrarySort.DURATION -> songs.sortedBy { it.duration }
    }

    fun delete(context: Context, song: CachedSong) {
        StemCache(context).clear(song.id)
    }

    /**
     * Izvođač pesme (iOS `StemCache.setArtist`) — jedan po pesmi, u
     * `meta.json`. Prazan string ga briše, pa pesma „Izvođač - Naslov“ opet
     * dobija izvođača iz imena.
     */
    fun setArtist(context: Context, songId: String, artist: String) {
        val dir = File(StemCache(context).rootDir(), songId)
        if (!dir.isDirectory) return
        writeMeta(dir) { it.put("artist", artist.trim()) }
    }

    /**
     * Upisuje ime i datum pored stemova i, ako ih ima, izvođača i sliku albuma
     * iz oznaka izvornog fajla.
     *
     * `onlyIfMissing` je za slučaj keš-pogotka: tamo se ne sme pregaziti datum
     * prvog razdvajanja, ali pesma razdvojena pre ove verzije tek tu i dobije
     * ime — inače bi zauvek stajala u listi kao kratak heš.
     */
    fun saveMeta(
        context: Context,
        hash: String,
        source: AudioSource,
        durationSeconds: Double,
        onlyIfMissing: Boolean,
    ) {
        val dir = StemCache(context).dirFor(hash)
        if (!dir.isDirectory) return
        // Ime se upisuje uvek, i na keš-pogodak: `onlyIfMissing` čuva datum
        // prvog razdvajanja, ali ime sme (i treba) da se osveži — tako pesma
        // izabrana pre ove popravke, zapisana kao „msf:1000000918", dobije
        // pravi naslov čim je korisnik ponovo izabere.
        val name = source.displayName(context).substringBeforeLast('.')
        writeMeta(dir) { meta ->
            if (name.isNotEmpty()) meta.put("name", name)
            if (!onlyIfMissing || meta.optString("date").isEmpty()) {
                meta.put("date", System.currentTimeMillis().toString())
            }
            if (durationSeconds > 0 && (!onlyIfMissing || meta.optString("duration").isEmpty())) {
                meta.put("duration", durationSeconds.toString())
            }
        }
        runCatching { saveTags(context, dir, source) }
            .onFailure { Log.w(TAG, "oznake fajla se ne čitaju: ${it.message}") }
    }

    /** Izvođač i slika albuma iz oznaka izvornog fajla (ako ih ima). */
    private fun saveTags(context: Context, dir: File, source: AudioSource) {
        val cover = File(dir, COVER)
        val meta = readMeta(dir)
        if (cover.isFile && meta.optString("artist").isNotEmpty()) return

        val mmr = MediaMetadataRetriever()
        try {
            source.bindMeta(context, mmr)
            val artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()
            if (!artist.isNullOrEmpty() && meta.optString("artist").isEmpty()) {
                writeMeta(dir) { it.put("artist", artist) }
            }
            if (!cover.isFile) {
                val bytes = mmr.embeddedPicture
                if (bytes != null && bytes.isNotEmpty()) {
                    val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (full != null) {
                        val side = maxOf(full.width, full.height).coerceAtLeast(1)
                        val scale = minOf(1f, COVER_SIDE.toFloat() / side)
                        val small = if (scale < 1f) {
                            Bitmap.createScaledBitmap(
                                full, (full.width * scale).toInt().coerceAtLeast(1),
                                (full.height * scale).toInt().coerceAtLeast(1), true,
                            )
                        } else full
                        cover.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                    }
                }
            }
        } finally {
            runCatching { mmr.release() }
        }
    }

    // ---- meta.json ----

    private fun readMeta(dir: File): JSONObject = synchronized(lock) {
        val f = File(dir, META)
        if (!f.isFile) return JSONObject()
        return runCatching { JSONObject(f.readText()) }.getOrElse { JSONObject() }
    }

    /**
     * Čitaj–promeni–upiši; ključevi koje `change` ne dira ostaju. Zato se
     * izvođač koji je pročitan iz oznaka ne izgubi kad se pesma ponovo
     * razdvoji.
     */
    private fun writeMeta(dir: File, change: (JSONObject) -> Unit) = synchronized(lock) {
        val f = File(dir, META)
        val meta = if (f.isFile) runCatching { JSONObject(f.readText()) }.getOrElse { JSONObject() }
        else JSONObject()
        change(meta)
        runCatching { f.writeText(meta.toString()) }
            .onFailure { Log.w(TAG, "meta.json se ne upisuje: ${it.message}") }
    }

    // ---- pomoćno ----

    /** Trajanje stema u sekundama (0 ako se ne može pročitati). */
    private fun durationOf(file: File): Double {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L) / 1000.0
        } catch (e: Throwable) {
            // WAV iz dijagnostičkog puta: 44-bajtno zaglavlje, stereo int16.
            if (file.extension == "wav" && file.length() > 44) {
                (file.length() - 44).toDouble() / 4.0 / NativeSeparator.SAMPLE_RATE
            } else 0.0
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun folderSize(dir: File): Long =
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}
