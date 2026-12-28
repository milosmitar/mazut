package com.tarmi.mazut

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Nova verzija mora da pročita sve što su ranije sačuvale — Android strana
 * `tools/update_check` (isti fajlovi, šema je zajednička sa iOS-om). Postojeći
 * fixture se nikad ne menja da bi test prošao.
 */
class UpdateCheckTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Folder kao `filesDir`, sa podacima verzije iz `fixture`. */
    private fun filesDir(fixture: File): File {
        val root = tmp.newFolder()
        File(fixture, "MazutStems").copyRecursively(File(root, "MazutStems"))
        File(fixture, "MazutLearning").copyRecursively(File(root, "MazutLearning"))
        File(root, "MazutStems/playlists.json").renameTo(File(root, "playlists.json"))   // iOS ih drži uz pesme
        return root
    }
    private val fixtures = File("../../tools/update_check/fixtures").listFiles { f -> f.isDirectory }!!.toList()
    private fun song(root: File) = File(root, "MazutStems").listFiles { f -> f.isDirectory }!!.single()
    private fun asides(dir: File) = dir.list()!!.filter { "-unreadable-" in it }

    /** Prvo mesto na kome nešto iz `old` fali u `new`. */
    private fun lost(old: Any?, new: Any?, path: String): String? = when {
        old is JSONObject && new is JSONObject -> old.keys().asSequence().firstNotNullOfOrNull { lost(old.get(it), new.opt(it), "$path/$it") }
        old is JSONArray && new is JSONArray ->
            if (old.length() != new.length()) "$path: ${old.length()} → ${new.length()}"
            else (0 until old.length()).firstNotNullOfOrNull { lost(old.get(it), new.get(it), "$path[$it]") }
        old is Number && new is Number -> if (Math.abs(old.toDouble() - new.toDouble()) < 1e-6) null else path
        else -> if (old == new) null else path
    }
    private fun roundTrip(f: File, loadAndSave: () -> Unit) {
        fun json() = f.readText().let { if (it.trimStart().startsWith("[")) JSONArray(it) else JSONObject(it) }
        val old = json()
        loadAndSave()
        assertNull(lost(old, json(), f.name))
    }

    @Test fun `stari podaci se citaju bez gubitka`() {
        assertTrue(fixtures.isNotEmpty())
        for (fixture in fixtures) {
            val root = filesDir(fixture); val dir = song(root)
            roundTrip(File(root, "playlists.json")) { File(root, "playlists.json").let { PlaylistStore.save(it, PlaylistStore.load(it)) } }
            roundTrip(File(dir, "practice.json")) { PracticeStore.save(dir, PracticeStore.load(dir)) }
            roundTrip(File(dir, "chord-edits.json")) { ChordStore.saveEdits(dir, ChordStore.loadEdits(dir)) }
            roundTrip(File(dir, "notes.json")) { SongNoteStore.save(dir, SongNoteStore.load(dir).also { assertFalse(it.lostSome) }.notes) }
            roundTrip(File(dir, "meta.json")) { SongLibrary.writeMeta(dir) { } }
            File(root, "MazutLearning/folders.json").let { f -> roundTrip(f) { LearningStore.save(f, LearningStore.load(f)) } }
            assertEquals(emptyList<String>(), asides(root) + asides(dir) + asides(File(root, "MazutLearning")))
        }
    }

    @Test fun `necitljivo se cuva sa strane`() {
        val root = filesDir(fixtures.first()); val dir = song(root)
        val lists = File(root, "playlists.json")
        lists.writeText(JSONArray(lists.readText()).put(JSONObject("""{"title":"iz buducnosti"}""")).toString())
        repeat(2) { PlaylistStore.load(lists) }
        PlaylistStore.save(lists, PlaylistStore.load(lists))
        assertEquals(2, PlaylistStore.load(lists).size)
        assertEquals(1, asides(root).size)

        for (name in listOf("practice.json", "chord-edits.json", "meta.json")) File(dir, name).writeText("{pokvareno")
        PracticeStore.save(dir, PracticeStore.load(dir))
        ChordStore.saveEdits(dir, ChordStore.loadEdits(dir))
        SongLibrary.writeMeta(dir) { it.put("artist", "A") }
        assertEquals(3, asides(dir).size)
        assertTrue(asides(dir).all { File(dir, it).readText() == "{pokvareno" })

        val f = File(root, "MazutLearning/folders.json")
        val o = JSONObject(f.readText()); o.getJSONArray("clips").put(JSONObject("""{"id":"x","title":"novo"}"""))
        f.writeText(o.toString())
        assertEquals(1, LearningStore.load(f).clips.size)
        assertEquals(1, asides(f.parentFile!!).size)
    }

    @Test fun `prekinuto razdvajanje ne brise beleske`() {
        val dir = song(filesDir(fixtures.first()))
        StemCache.discard(dir)
        assertEquals(setOf("notes.json", "chord-edits.json", "practice.json", "meta.json"), dir.list()!!.toSet())
        listOf("notes.json", "chord-edits.json", "practice.json").forEach { File(dir, it).delete() }
        StemCache.discard(dir)
        assertFalse(dir.exists())
    }

    @Test fun `kopija pre nove verzije`() {
        val root = filesDir(fixtures.first()); val id = song(root).name
        UpdateBackup.make(root, "9.9-9")
        val copy = File(root, "MazutBackups").listFiles()!!.single()
        assertTrue(copy.name.endsWith("-before-9.9-9"))
        for (p in listOf("playlists.json", "MazutLearning/folders.json", "MazutStems/$id/notes.json",
            "MazutStems/$id/practice.json", "MazutStems/$id/chord-edits.json", "MazutStems/$id/meta.json"))
            assertEquals(File(root, p).readText(), File(copy, p).readText())
        assertFalse(File(copy, "MazutStems/$id/vocals.m4a").exists())
    }

    @Test fun `link za preuzimanje je samo u dev verziji`() {
        assertEquals(BuildConfig.FLAVOR == "dev", DOWNLOAD_SONGS != null)
    }
}
