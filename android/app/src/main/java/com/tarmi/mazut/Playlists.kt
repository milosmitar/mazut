package com.tarmi.mazut

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Korisnička plejlista — iOS `Playlist`: ime i uređena lista ključeva keša
 * (heševa), plus pauza između pesama pri automatskom prelasku.
 *
 * Šema JSON-a je **ista** kao na iOS-u (`id`, `name`, `songIDs`,
 * `delaySeconds`), da bi jednom mogla da se prenese s jednog sistema na drugi
 * bez prevođenja — ključevi su heš sadržaja izvornog fajla, a on je isti na
 * oba.
 */
data class Playlist(
    val id: String,
    val name: String,
    val songIds: List<String>,
    /** Pauza u sekundama (0 = bez pauze). */
    val delaySeconds: Int = 0,
)

/** `<filesDir>/playlists.json` — iOS čuva isti fajl pored keša stemova. */
object PlaylistStore {

    private const val TAG = "MazutPlaylists"
    private const val FILE = "playlists.json"

    /** Ponuđene pauze između pesama (iOS `PlaylistDetailView.delayOptions`). */
    val DELAY_OPTIONS = listOf(0, 1, 2, 5, 10)

    fun load(context: Context): List<Playlist> {
        val f = File(context.filesDir, FILE)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val ids = o.optJSONArray("songIDs") ?: JSONArray()
                Playlist(
                    id = o.getString("id"),
                    name = o.optString("name", "Playlist"),
                    songIds = (0 until ids.length()).map { ids.getString(it) },
                    delaySeconds = o.optInt("delaySeconds", 0),
                )
            }
        }.getOrElse {
            Log.w(TAG, "playlists.json se ne čita: ${it.message}")
            emptyList()
        }
    }

    fun save(context: Context, playlists: List<Playlist>) {
        val arr = JSONArray()
        for (p in playlists) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("songIDs", JSONArray(p.songIds))
                    .put("delaySeconds", p.delaySeconds)
            )
        }
        // Upis preko privremenog fajla: prekinut upis ne sme da obriše sve plejliste.
        val f = File(context.filesDir, FILE)
        val tmp = File(context.filesDir, "$FILE.tmp")
        runCatching {
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(f)) {
                f.writeText(arr.toString())
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "playlists.json se ne upisuje: ${it.message}") }
    }

    fun newPlaylist(name: String): Playlist =
        Playlist(
            id = UUID.randomUUID().toString().uppercase(),
            name = name.trim().ifEmpty { "Playlist" },
            songIds = emptyList(),
        )
}
