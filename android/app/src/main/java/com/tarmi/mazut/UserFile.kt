package com.tarmi.mazut

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Bezbedno čitanje i upis malih JSON fajlova u kojima je ono što je korisnik
 * napravio (plejliste, petlje, ispravke akorda, imena pesama) — iOS `UserFile`.
 * Nova verzija aplikacije to nikad ne sme da izgubi: fajl koji ne ume da
 * pročita prvo se kopira sa strane, a upis ide preko privremenog fajla.
 */
object UserFile {
    private const val TAG = "MazutFiles"

    /** null: fajla nema, ne otvara se, ili ga `parse` ne razume (tada je original sačuvan sa strane). */
    fun <T> read(file: File, parse: (String) -> T): T? {
        if (!file.isFile) return null
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        return runCatching { parse(raw) }.getOrElse {
            Log.w(TAG, "${file.name} se ne čita: ${it.message}")
            keepAside(file, raw)
            null
        }
    }

    /** Svaki element se čita posebno, pa jedan neispravan ne odnese ostale. */
    fun <T : Any> readList(file: File, parse: (JSONObject) -> T): List<T> {
        val array = read(file) { JSONArray(it) } ?: return emptyList()
        val values = (0 until array.length()).mapNotNull { i ->
            runCatching { parse(array.getJSONObject(i)) }.getOrNull()
        }
        if (values.size != array.length()) keepAside(file, file.readText())
        return values
    }

    /** False ako ništa nije upisano; stari fajl tada ostaje kakav je bio. */
    fun write(file: File, text: String): Boolean {
        if (!canReplace(file)) return false
        val tmp = File(file.parentFile, "${file.name}.tmp")
        return runCatching {
            tmp.writeText(text)
            if (!tmp.renameTo(file)) throw IOException("rename")
        }.onFailure {
            Log.w(TAG, "${file.name} se ne upisuje: ${it.message}")
            tmp.delete()
        }.isSuccess
    }

    fun remove(file: File) {
        if (canReplace(file)) file.delete()
    }

    /** False ako fajl postoji, a ne može ni da se otvori: sadržaj niko nije video, pa se ne sme zameniti. */
    private fun canReplace(file: File) = !file.exists() || runCatching { file.readBytes() }.isSuccess

    /** `<ime>-unreadable-<heš>.json`. Ime je po sadržaju, pa ponovno čitanje ne gomila kopije. */
    fun keepAside(file: File, raw: String) {
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .take(4).joinToString("") { "%02x".format(it) }
        val copy = File(file.parentFile, "${file.nameWithoutExtension}-unreadable-$hash.json")
        if (!copy.exists()) runCatching { copy.writeText(raw) }.onFailure { copy.delete() }
    }
}

/**
 * Pre nego što nova verzija išta dirne, kopira sve korisnikove JSON fajlove
 * (nekoliko KB; bez zvuka) u `<filesDir>/MazutBackups/<datum>-before-<verzija>/`
 * — iOS `UpdateBackup`. Ekrana za to nema: odatle bi kasnija verzija popravila
 * ono što je neka pokvarila.
 */
object UpdateBackup {
    private const val KEY = "lastBackedUpBuild"
    private const val KEPT = 10

    /** Prva stvar pri pokretanju, pre svakog čitanja. */
    fun runIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences("mazut", Context.MODE_PRIVATE)
        val build = "${BuildConfig.VERSION_NAME}-${BuildConfig.VERSION_CODE}"
        if (prefs.getString(KEY, null) == build) return
        // Nije uspelo (pun disk) → proba se pri sledećem pokretanju.
        runCatching { make(context.filesDir, build) }
            .onSuccess { prefs.edit().putString(KEY, build).apply() }
            .onFailure { Log.w("MazutFiles", "kopija pre nove verzije nije napravljena: ${it.message}") }
    }

    /** Prepoznati akordi se izostavljaju: aplikacija ih računa ponovo. */
    private fun isUserFile(f: File) = f.isFile && f.name.endsWith(".json") && !f.name.startsWith("chords-v")

    fun make(root: File, build: String) {
        fun jsons(dir: File) = dir.listFiles()?.filter(::isUserFile).orEmpty()
        val songs = File(root, "MazutStems").listFiles()?.filter { it.isDirectory }.orEmpty()
        val files = jsons(root) + jsons(File(root, "MazutLearning")) + songs.flatMap(::jsons)
        if (files.isEmpty()) return

        val backups = File(root, "MazutBackups")
        val partial = File(backups, ".partial")
        partial.deleteRecursively()
        for (f in files) f.copyTo(File(partial, f.relativeTo(root).path))
        val stamp = SimpleDateFormat("yyyy-MM-dd'T'HHmmss'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        if (!partial.renameTo(File(backups, "$stamp-before-$build"))) throw IOException("rename")
        backups.listFiles { f -> "-before-" in f.name }?.sortedBy { it.name }?.dropLast(KEPT)
            ?.forEach { it.deleteRecursively() }
    }
}
