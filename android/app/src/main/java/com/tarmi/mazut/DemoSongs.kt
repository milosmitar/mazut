package com.tarmi.mazut

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Pesma koja stiže uz aplikaciju već razdvojena — iOS `DemoSong`. */
data class DemoSong(
    /** SHA256 izvornog fajla, tj. običan ključ keša. */
    val id: String,
    val slug: String,
    val title: String,
    val artist: String,
    val license: String,
    val licenseUrl: String,
    val sourceUrl: String,
)

/**
 * Demo pesme: prvo pokretanje odmah ima šta da svira, bez pet minuta čekanja.
 * Fajlovi su u `Mazut/Demo` (isti za iOS; gradle ih pakuje kao assets). Tamo
 * sme samo snimak čija licenca dozvoljava komercijalnu upotrebu i preradu, i
 * svaki mora biti potpisan (`MusicCreditsDialog`).
 */
object DemoSongs {

    private const val TAG = "MazutLibrary"
    private const val INSTALLED_KEY = "demoSongsInstalled"          // sve
    private const val INSTALLED_IDS_KEY = "demoSongsInstalledIDs"   // dosad

    fun all(context: Context): List<DemoSong> = runCatching {
        parse(context.assets.open("demo-songs.json").bufferedReader().use { it.readText() })
    }.onFailure { Log.w(TAG, "demo pesme se ne čitaju: ${it.message}") }.getOrDefault(emptyList())

    fun parse(json: String): List<DemoSong> {
        val array = JSONArray(json)
        return (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            DemoSong(
                id = o.getString("id"), slug = o.getString("slug"),
                title = o.getString("title"), artist = o.getString("artist"),
                license = o.getString("license"), licenseUrl = o.getString("licenseURL"),
                sourceUrl = o.getString("sourceURL"),
            )
        }
    }

    /** Jednom po instalaciji: demo koji korisnik obriše ostaje obrisan. Blokira (kopira ~35 MB). Vraća da li je nešto dodato. */
    @Synchronized
    fun installIfNeeded(context: Context): Boolean {
        val prefs = context.getSharedPreferences("mazut", Context.MODE_PRIVATE)
        if (prefs.getBoolean(INSTALLED_KEY, false)) return false
        val songs = all(context)
        if (songs.isEmpty()) return false
        val cache = StemCache(context)
        // Pamti se jedna po jedna: ako druga ne stane na disk, prva — u međuvremenu
        // obrisana da bi se oslobodio prostor — ne sme da se vrati zajedno sa njom.
        val installed = prefs.getStringSet(INSTALLED_IDS_KEY, emptySet()).orEmpty().toMutableSet()
        fun remember(id: String) {
            installed.add(id)
            prefs.edit().putStringSet(INSTALLED_IDS_KEY, installed.toSet()).apply()
        }
        var added = false
        runCatching {
            for (song in songs) {
                if (song.id in installed) continue
                if (cache.completeStems(song.id) != null) { remember(song.id); continue }
                cache.install(song.id) { dir ->
                    for (stem in NativeSeparator.STEM_NAMES) {
                        context.assets.open("demo-${song.slug}-$stem.m4a").use { input ->
                            File(dir, "$stem.m4a").outputStream().use { input.copyTo(it) }
                        }
                    }
                    val meta = JSONObject()
                        .put("name", song.title)
                        .put("artist", song.artist)
                        .put("date", System.currentTimeMillis().toString())
                    File(dir, "meta.json").writeText(meta.toString())
                }
                remember(song.id)
                added = true
            }
            prefs.edit().putBoolean(INSTALLED_KEY, true).apply()
        }.onFailure {
            // Najčešće pun disk. Nije označeno kao gotovo → proba se opet.
            Log.w(TAG, "demo pesme nisu dodate: ${it.message}")
        }
        return added
    }
}
