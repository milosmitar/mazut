package com.tarmi.mazut

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Stavka u tabu Learning — iOS `LearningClip`. Za sada Android pravi samo
 * YouTube linkove; video/foto/dokument se čitaju (ako fajl jednom stigne sa
 * iOS-a) i prikazuju, ali se ne otvaraju — medija fajlova ovde nema.
 *
 * `source` je onakav kakav Swift `Codable` piše enum sa pridruženim
 * vrednostima: `{"youtube":{"videoID":"…"}}`, `{"video":{"ext":"mov"}}`.
 */
data class LearningClip(
    val id: String,
    val title: String,
    /** "youtube" | "video" | "image" | "document" */
    val kind: String,
    /** YouTube ID ili ekstenzija fajla, zavisno od `kind`. */
    val value: String,
    /** Sekunde od 2001-01-01 — Swift `Date` u podrazumevanom JSON kodiranju. */
    val dateAdded: Double,
)

/** Folder (može da se gnezdi) — iOS `LearningFolder`. Koren ima id `root`. */
data class LearningFolder(
    val id: String,
    val name: String,
    val subfolders: List<LearningFolder> = emptyList(),
    val clips: List<LearningClip> = emptyList(),
    /** Nadgrobni spomenici (iOS ih koristi za spajanje iCloud verzija); samo na korenu. */
    val deletedIds: Set<String> = emptySet(),
) {
    val allIds: List<String> get() = listOf(id) + clips.map { it.id } + subfolders.flatMap { it.allIds }
}

/**
 * `<filesDir>/MazutLearning/folders.json` — isto ime i šema kao iOS
 * `LearningStore`, da bi biblioteka mogla da se prenese bez prevođenja.
 */
object LearningStore {

    private const val TAG = "MazutLearning"
    const val ROOT_ID = "root"

    private fun file(context: Context) = File(File(context.filesDir, "MazutLearning"), "folders.json")

    fun emptyRoot() = LearningFolder(ROOT_ID, "Learning")

    fun load(context: Context): LearningFolder {
        val f = file(context)
        if (!f.isFile) return emptyRoot()
        return runCatching { readFolder(JSONObject(f.readText())) }.getOrElse {
            // Kao iOS: nečitljiv indeks se skloni u stranu, ne briše se.
            Log.w(TAG, "folders.json se ne čita (${it.message}), sklanjam ga")
            f.renameTo(File(f.parentFile, "folders.corrupt-${System.currentTimeMillis()}.json"))
            emptyRoot()
        }
    }

    fun save(context: Context, root: LearningFolder) {
        val f = file(context)
        f.parentFile?.mkdirs()
        val text = writeFolder(root).toString()
        // Upis preko privremenog fajla: prekinut upis ne sme da obriše biblioteku.
        val tmp = File(f.parentFile, "folders.json.tmp")
        runCatching {
            tmp.writeText(text)
            if (!tmp.renameTo(f)) {
                f.writeText(text)
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "folders.json se ne upisuje: ${it.message}") }
    }

    fun newId(): String = UUID.randomUUID().toString().uppercase()

    fun newFolder(name: String) = LearningFolder(newId(), name.trim().ifEmpty { "Folder" })

    fun newYouTubeClip(videoId: String) = LearningClip(
        id = newId(),
        title = "YouTube Clip",
        kind = "youtube",
        value = videoId,
        dateAdded = System.currentTimeMillis() / 1000.0 - SWIFT_EPOCH_OFFSET,
    )

    /** Folder na putanji (id-jevi od korena naniže); prazna putanja = koren. */
    fun folderAt(path: List<String>, root: LearningFolder): LearningFolder? {
        var f = root
        for (id in path) f = f.subfolders.firstOrNull { it.id == id } ?: return null
        return f
    }

    /** Vrati koren u kome je folder na `path` zamenjen sa `change(folder)`. */
    fun mutate(path: List<String>, root: LearningFolder, change: (LearningFolder) -> LearningFolder): LearningFolder {
        if (path.isEmpty()) return change(root)
        val head = path.first()
        return root.copy(subfolders = root.subfolders.map {
            if (it.id == head) mutate(path.drop(1), it, change) else it
        })
    }

    /** Sekunde između 1970-01-01 i 2001-01-01 (Swift `timeIntervalSinceReferenceDate`). */
    private const val SWIFT_EPOCH_OFFSET = 978_307_200.0

    private fun readFolder(o: JSONObject): LearningFolder {
        val subs = o.optJSONArray("subfolders") ?: JSONArray()
        val clips = o.optJSONArray("clips") ?: JSONArray()
        val deleted = o.optJSONArray("deletedIDs") ?: JSONArray()
        return LearningFolder(
            id = o.getString("id"),
            name = o.optString("name", "Folder"),
            subfolders = (0 until subs.length()).map { readFolder(subs.getJSONObject(it)) },
            clips = (0 until clips.length()).mapNotNull { readClip(clips.getJSONObject(it)) },
            deletedIds = (0 until deleted.length()).map { deleted.getString(it) }.toSet(),
        )
    }

    private fun readClip(o: JSONObject): LearningClip? {
        val src = o.optJSONObject("source") ?: return null
        val kind = src.keys().asSequence().firstOrNull() ?: return null
        val inner = src.optJSONObject(kind) ?: JSONObject()
        val value = if (kind == "youtube") inner.optString("videoID") else inner.optString("ext")
        return LearningClip(
            id = o.getString("id"),
            title = o.optString("title", "Item"),
            kind = kind,
            value = value,
            dateAdded = o.optDouble("dateAdded", 0.0),
        )
    }

    private fun writeFolder(f: LearningFolder): JSONObject {
        val o = JSONObject()
            .put("id", f.id)
            .put("name", f.name)
            .put("subfolders", JSONArray(f.subfolders.map(::writeFolder)))
            .put("clips", JSONArray(f.clips.map(::writeClip)))
        if (f.deletedIds.isNotEmpty()) o.put("deletedIDs", JSONArray(f.deletedIds.toList()))
        return o
    }

    private fun writeClip(c: LearningClip): JSONObject {
        val key = if (c.kind == "youtube") "videoID" else "ext"
        return JSONObject()
            .put("id", c.id)
            .put("title", c.title)
            .put("source", JSONObject().put(c.kind, JSONObject().put(key, c.value)))
            .put("dateAdded", c.dateAdded)
    }
}

/** iOS `YouTube.videoID(from:)` — ID iz svakog uobičajenog oblika linka, ili goli ID. */
object YouTube {
    private val BARE_ID = Regex("^[\\w-]{11}$")

    /** Prazan ID (`watch?v=&list=…`) nije link ni na jednom sistemu — iOS isto. */
    fun videoId(text: String): String? = parse(text)?.trim()?.ifBlank { null }

    private fun parse(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        if (BARE_ID.matches(t)) return t
        val uri = runCatching { Uri.parse(t) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if ("youtu.be" in host) return uri.path?.trim('/')?.ifEmpty { null }
        if ("youtube.com" in host) {
            runCatching { uri.getQueryParameter("v") }.getOrNull()?.let { return it }
            val parts = uri.pathSegments
            val i = parts.indexOfFirst { it == "shorts" || it == "embed" || it == "live" }
            if (i >= 0 && i + 1 < parts.size) return parts[i + 1]
        }
        return null
    }

    fun watchUri(id: String): Uri = Uri.parse("https://www.youtube.com/watch?v=$id")
}
