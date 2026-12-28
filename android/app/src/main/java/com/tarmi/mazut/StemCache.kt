package com.tarmi.mazut

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * Keš razdvojenih stem-ova, ključ je **SHA256 sadržaja** izvornog fajla —
 * isto kao na iOS-u (`StemCache`). Ista pesma pod drugim imenom ili sa druge
 * putanje razdvaja se samo jednom.
 *
 * Hash po sadržaju, a ne po imenu ili `Uri`-ju: SAF `Uri` nije stabilan između
 * pokretanja, a ime fajla ne govori ništa o tome da li je sadržaj isti.
 */
class StemCache(private val context: Context) {

    private val root: File get() = File(context.filesDir, "MazutStems")

    fun hashOf(source: AudioSource): String {
        val digest = MessageDigest.getInstance("SHA-256")
        source.open(context).use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun dirFor(hash: String): File = File(root, hash)

    /**
     * Ekstenzija je deo ključa, ne detalj: `--ez wav true` upisuje `.wav`, pa bi
     * keš koji gleda samo `.m4a` vratio AAC stemove baš u dijagnostici koja
     * postoji da enkoder ISKLJUČI, a WAV prolaz nikad ne bi prepoznao kao
     * keširan i brisao bi ga pred svako ponovno razdvajanje.
     */
    fun stemFile(hash: String, stem: Int, ext: String = "m4a"): File =
        File(dirFor(hash), "${NativeSeparator.STEM_NAMES[stem]}.$ext")

    /**
     * Potpun = razdvajanje je stiglo do kraja, što kaže oznaka `.complete-<ext>`
     * upisana kao POSLEDNJI korak (`markComplete`).
     *
     * Dužina fajlova to ne govori: muxer piše podatke u svih šest fajlova od
     * prvog bloka, a moov atom tek u `stop()`. Proces ubijen usred razdvajanja
     * (low-memory killer — razdvajanje drži ~4.4 GB PSS na telefonu od 4 GB)
     * ostavljao je šest nepraznih, neodsvirljivih fajlova; keš ih je proglasio
     * gotovim i pesma je ostajala pokvarena zauvek.
     *
     * Keš napravljen pre oznake se jednom proveri (svaki stem se mora otvoriti
     * i imati trajanje) i, ako prođe, dobije oznaku — inače bi svaka stara
     * pesma bila obrisana kao nedovršena.
     */
    fun isComplete(hash: String, ext: String = "m4a"): Boolean {
        if (marker(hash, ext).isFile) return true
        // Samo m4a: delimičan WAV (dijagnostički `--ez wav`) se otvara i usred
        // razdvajanja, pa bi ga lista pesama proglasila gotovim dok se još piše.
        // AAC bez moov atoma pada na otvaranju, pa je ta provera sigurna.
        if (ext != "m4a") return false
        val files = NativeSeparator.STEM_NAMES.indices.map { stemFile(hash, it, ext) }
        if (files.any { it.length() == 0L }) return false
        if (!files.all(::playable)) return false
        runCatching { marker(hash, ext).createNewFile() }
        return true
    }

    /** Poslednji korak uspešnog razdvajanja, posle `finish()` svih enkodera. */
    fun markComplete(hash: String, ext: String) {
        marker(hash, ext).createNewFile()
    }

    private fun marker(hash: String, ext: String) = File(dirFor(hash), ".complete-$ext")

    /** Fajl se otvara i ima audio trag sa trajanjem (AAC bez moov atoma pada već na otvaranju). */
    private fun playable(file: File): Boolean {
        val ex = android.media.MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            (0 until ex.trackCount).any {
                val f = ex.getTrackFormat(it)
                f.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true &&
                    f.containsKey(android.media.MediaFormat.KEY_DURATION) &&
                    f.getLong(android.media.MediaFormat.KEY_DURATION) > 0
            }
        } catch (e: Exception) {
            false
        } finally {
            ex.release()
        }
    }

    fun prepare(hash: String): File {
        val dir = dirFor(hash)
        // Nepotpun keš (prekinuto razdvajanje) se briše — polovičan .m4a je gori
        // od nikakvog, jer MediaMuxer bez stop() ne upiše moov atom.
        if (dir.exists() && !isComplete(hash)) discard(dir)
        dir.mkdirs()
        return dir
    }

    /**
     * Dodaje već razdvojenu pesmu (demo). `fill` puni folder sa strane, pa se on
     * premesti odjednom — prekinuto kopiranje se nikad ne vidi kao gotova pesma.
     */
    fun install(hash: String, fill: (File) -> Unit) {
        val staging = File(context.filesDir, "demo-staging")
        staging.deleteRecursively()
        check(staging.mkdirs()) { "can't create $staging" }
        try {
            fill(staging)
            File(staging, marker(hash, "m4a").name).createNewFile()
            val dest = dirFor(hash)
            userFiles(dest).forEach { it.copyTo(File(staging, it.name), overwrite = true) }
            dest.deleteRecursively()   // ostaci nedovršenog razdvajanja
            rootDir()
            check(staging.renameTo(dest)) { "can't move $staging to $dest" }
        } finally {
            staging.deleteRecursively()
        }
    }

    /** Neuspelo ili prekinuto razdvajanje; `clear` je samo za brisanje pesme. */
    fun discardSeparation(hash: String) = discard(dirFor(hash))

    companion object {
        /** Ono što je korisnik napravio za pesmu, za razliku od onoga što aplikacija ume ponovo. */
        internal fun userFiles(dir: File): List<File> = dir.listFiles { f ->
            listOf("notes", "chord-edits", "practice").any { f.name.startsWith(it) }
        }?.toList().orEmpty()

        /**
         * Obično ceo folder, ali ako je pesma već bila tu (stemovi nepotpuni) i
         * ima beleške, petlju ili ispravke, one ostaju za sledeće razdvajanje.
         */
        internal fun discard(dir: File) {
            val keep = userFiles(dir).toSet()
            if (keep.isEmpty()) { dir.deleteRecursively(); return }
            dir.listFiles()?.filter { it !in keep && it.name != "meta.json" && it.name != "cover.jpg" }
                ?.forEach { it.deleteRecursively() }
        }
    }

    fun clear(hash: String) {
        dirFor(hash).deleteRecursively()
    }

    /** Koren keša (pravi ga ako ne postoji) — lista pesama ga obilazi. */
    fun rootDir(): File = root.apply { mkdirs() }

    /**
     * Šest fajlova ako su svi prisutni i neprazni, inače null — iOS
     * `StemCache.stems(for:)`. Gleda `.m4a`, pa `.wav` (dijagnostički put), ali
     * ne meša formate: svih šest mora biti iz istog razdvajanja.
     */
    fun completeStems(hash: String): List<File>? {
        for (ext in listOf("m4a", "wav")) {
            if (isComplete(hash, ext)) {
                return NativeSeparator.STEM_NAMES.indices.map { stemFile(hash, it, ext) }
            }
        }
        return null
    }
}
