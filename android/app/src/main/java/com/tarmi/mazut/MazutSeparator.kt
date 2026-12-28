package com.tarmi.mazut

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Orkestracija razdvajanja — ekvivalent `DemucsSeparator.separate(url:)`:
 * keš → dekodiranje → native pipeline → šest AAC fajlova.
 *
 * Blokira; pozivati sa pozadinske niti.
 *
 * Razlika prema iOS-u koja je NAMERNA: nema preklapanja GPU inferencije sa CPU
 * DSP-om, jer na Androidu inferencija radi na CPU-u (vidi `pipeline.h`).
 */
class MazutSeparator(private val context: Context) {

    sealed interface Result {
        data class Done(
            val hash: String,
            val files: List<File>,
            val fromCache: Boolean,
            val elapsedMs: Long,
        ) : Result

        data class Failed(val message: String) : Result

        /** Korisnik je prekinuo; delimični fajlovi su obrisani. */
        data object Cancelled : Result
    }

    private val cache = StemCache(context)

    /**
     * Model se čita iz privatnog foldera app-a, ne iz APK-a: 109 MB u APK-u bi
     * svaki build činio neupotrebljivo sporim za prenos.
     *
     * Za razvoj:
     * `adb push conversion/HTDemucs6sCore.onnx /sdcard/Android/data/com.tarmi.mazut/files/`
     */
    fun modelFile(): File = File(context.getExternalFilesDir(null), MODEL_NAME)

    fun modelMissingMessage(): String =
        "No model. Push it with:\n" +
            "adb push conversion/HTDemucs6sCore.onnx ${modelFile().absolutePath}"

    /**
     * @param fresh briše keš za ovu pesmu pre razdvajanja. Za merenja: na
     *   HyperOS-u je `adb shell pm clear` zabranjen
     *   (`SecurityException: ... CLEAR_APP_USER_DATA`), pa je ovo jedini način
     *   da se isti komad ponovo razdvoji bez reinstalacije.
     */
    fun separate(
        source: AudioSource,
        fresh: Boolean = false,
        wav: Boolean = false,
        dumpMix: Boolean = false,
        tuning: OrtTuning = OrtTuning(),
        isCancelled: () -> Boolean = { false },
        onProgress: (stage: String, fraction: Double) -> Unit,
    ): Result {
        val model = modelFile()
        if (!model.isFile || model.length() == 0L) return Result.Failed(modelMissingMessage())

        val started = System.currentTimeMillis()
        try {
            onProgress("hashing", 0.0)
            val tHash = System.currentTimeMillis()
            val hash = cache.hashOf(source)
            Log.i(TAG, "hash za ${System.currentTimeMillis() - tHash} ms")
            // I pre keš-pogotka: korisnik je mogao prekinuti za vreme heširanja,
            // a ne očekuje da mu se pesma posle toga otvori.
            if (isCancelled()) return Result.Cancelled

            if (fresh) {
                Log.i(TAG, "brišem keš za $hash")
                cache.clear(hash)
            }

            val ext = if (wav) "wav" else "m4a"
            if (cache.isComplete(hash, ext)) {
                Log.i(TAG, "keš: $hash")
                // Pesma razdvojena pre nego što je lista postojala nema
                // `meta.json`, pa bi u listi stajala kao kratak heš. Keš-pogodak
                // je jedini trenutak kad se ime izvornog fajla ponovo vidi —
                // zato se tu dopisuje, ali bez pregaženja (datum prvog
                // razdvajanja ostaje).
                SongLibrary.saveMeta(
                    context, hash, source, durationSeconds = 0.0, onlyIfMissing = true
                )
                return Result.Done(
                    hash = hash,
                    files = NativeSeparator.STEM_NAMES.indices.map { cache.stemFile(hash, it, ext) },
                    fromCache = true,
                    elapsedMs = System.currentTimeMillis() - started,
                )
            }

            if (isCancelled()) return Result.Cancelled
            onProgress("decoding", 0.0)
            val tDecode = System.currentTimeMillis()
            val audio = AudioDecoder.decode(context, source)
            Log.i(
                TAG,
                "dekodirano: %.1f s, %d Hz, %d semplova (za %d ms)".format(
                    audio.seconds, audio.sampleRate, audio.frames,
                    System.currentTimeMillis() - tDecode
                ),
            )

            if (dumpMix) dumpDecodedMix(audio)
            // Dekodiranje se ne da prekinuti iznutra, pa se proverava posle.
            if (isCancelled()) return Result.Cancelled

            cache.prepare(hash)
            // WAV put je dijagnostika: ista konverzija u int16, bez enkodera.
            val files = NativeSeparator.STEM_NAMES.map {
                File(cache.dirFor(hash), "$it.$ext")
            }

            var cancelled = false
            NativeSeparator().use { native ->
                native.open(
                    model.absolutePath,
                    tuning.threads.takeIf { it > 0 } ?: threads(),
                    tuning.spin ?: SPIN,
                )?.let { return Result.Failed(it) }

                val writer: StemSink = if (wav) WavStemWriter(files) else AacStemWriter(files)
                // Prekid ide kroz sink: native pipeline staje čim `write`
                // vrati false (isto kao kad enkoder pukne), a ovo se poziva
                // posle svakog segmenta. Zato nema posebnog JNI puta za prekid.
                val sink = object : StemSink {
                    override fun write(stem: Int, left: java.nio.ByteBuffer,
                                       right: java.nio.ByteBuffer, count: Int): Boolean {
                        if (isCancelled()) {
                            cancelled = true
                            return false
                        }
                        return writer.write(stem, left, right, count)
                    }
                }
                try {
                    onProgress("separating", 0.0)
                    val error = native.separate(
                        left = audio.left,
                        right = audio.right,
                        frames = audio.frames,
                        inputRate = audio.sampleRate,
                        sink = sink,
                        progress = object : ProgressListener {
                            override fun onProgress(fraction: Double) {
                                onProgress("separating", fraction)
                            }
                        },
                    )
                    val writerError = when (writer) {
                        is AacStemWriter -> writer.lastError
                        is WavStemWriter -> writer.lastError
                        else -> null
                    }
                    // Prekinuto: bez finish() i bez provere grešaka — enkoderi
                    // se prekidaju u `finally`, a fajlovi se brišu tek posle
                    // toga (ispod), da ih radne niti ne bi ponovo napravile.
                    if (!cancelled) {
                        if (error != null) {
                            cache.discardSeparation(hash)
                            return Result.Failed(writerError ?: error)
                        }
                        // finish() pre provere: dok se dužine ne upišu (moov atom
                        // za AAC, RIFF zaglavlje za WAV), fajlovi su nepotpuni.
                        when (writer) {
                            is AacStemWriter -> writer.finish()
                            is WavStemWriter -> writer.finish()
                        }
                        // finish() prijavljuje greske preko lastError, pa se MORA
                        // procitati POSLE njega. Muxer koji je stigao do start()
                        // ali ne do stop() ostavi fajl bez moov atoma: duzina je
                        // > 0, pa bi provera po duzini rekla da je kes potpun i
                        // neodsvirljiv fajl bi ostao zakesiran zauvek.
                        val afterFinish = when (writer) {
                            is AacStemWriter -> writer.lastError
                            is WavStemWriter -> writer.lastError
                            else -> null
                        }
                        if (afterFinish != null) {
                            cache.discardSeparation(hash)
                            return Result.Failed(afterFinish)
                        }
                    }
                } finally {
                    (writer as? java.io.Closeable)?.close()
                }
            }
            // `isCancelled()` i ovde: prekid koji stigne posle poslednjeg
            // `write` (dok se enkoderi zatvaraju) sink više ne vidi, a UI već
            // piše „Cancelling…" — zato se poštuje do poslednjeg trenutka pre
            // nego što keš postane potpun.
            if (cancelled || isCancelled()) {
                cache.discardSeparation(hash)
                Log.i(TAG, "prekinuto posle ${(System.currentTimeMillis() - started) / 1000} s")
                return Result.Cancelled
            }

            if (files.any { it.length() == 0L }) {
                cache.discardSeparation(hash)
                return Result.Failed("separation finished but the files are incomplete")
            }
            // Tek sad je keš potpun — vidi `StemCache.isComplete`.
            cache.markComplete(hash, ext)

            // Ime, datum, trajanje, izvođač i slika albuma za listu pesama;
            // talasna forma za liniju vremena u plejeru. Oboje se računa dok je
            // izvor još dekodiran — posle razdvajanja ga više nema, a iz stemova
            // je šest dekodiranja (vidi `Waveform.fromStems`).
            SongLibrary.saveMeta(
                context, hash, source, durationSeconds = audio.seconds, onlyIfMissing = false
            )
            runCatching {
                Waveform.save(
                    cache.dirFor(hash),
                    Waveform.fromMix(audio.left, audio.right, audio.frames, audio.sampleRate),
                )
            }.onFailure { Log.w(TAG, "talasna forma nije napravljena: ${it.message}") }

            val elapsed = System.currentTimeMillis() - started
            Log.i(TAG, "gotovo za ${elapsed / 1000} s: ${cache.dirFor(hash)}")
            return Result.Done(hash, files, fromCache = false, elapsedMs = elapsed)
        } catch (e: SecurityException) {
            Log.e(TAG, "nema dozvole za fajl", e)
            return Result.Failed("Mazut no longer has access to this file. Choose or share it again.")
        } catch (e: Exception) {
            Log.e(TAG, "razdvajanje je puklo", e)
            return Result.Failed(e.message ?: e.toString())
        }
    }

    /**
     * Upisuje dekodirani mix kao WAV, da se MediaCodec dekodiranje može
     * uporediti sa ffmpeg-ovim. MP3 dekoderi se razlikuju i po kašnjenju i po
     * sadržaju, a tiši stemovi su na to osetljivi.
     */
    private fun dumpDecodedMix(audio: DecodedAudio) {
        val dir = File(context.getExternalFilesDir(null), "stems-out")
        dir.mkdirs()
        val w = WavStemWriter(listOf(File(dir, "decoded-mix.wav")), audio.sampleRate)
        try {
            w.write(0, audio.left.duplicate(), audio.right.duplicate(), audio.frames)
            w.finish()
            Log.i(TAG, "dekodirani mix upisan u ${dir}/decoded-mix.wav")
        } finally {
            w.close()
        }
    }

    /**
     * Kopira stemove u spoljni folder app-a, da se mogu povući sa `adb pull` i
     * proveriti. Interni `filesDir` na release buildu nije dostupan
     * (`run-as` radi samo na debuggable paketu).
     */
    fun exportStems(files: List<File>): File {
        val dir = File(context.getExternalFilesDir(null), "stems-out")
        dir.deleteRecursively()
        dir.mkdirs()
        files.forEach { src -> src.copyTo(File(dir, src.name), overwrite = true) }
        Log.i(TAG, "izvezeno u $dir")
        return dir
    }

    /**
     * Osam niti je bilo najbolje izmereno (4→8 donosi samo 8 % jer su dodatna
     * jezgra A55, ali donosi). ORT bi i sam uzeo broj jezgara; ovo je
     * eksplicitno da se ne menja tiho sa verzijom.
     */
    private fun threads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

    /**
     * Preglasavanje niti/spinovanja iz adb-a (`--ei threads N`, `--ez spin
     * true|false`), da se varijante mere na pravoj pesmi bez novog builda.
     * 0 / null = podrazumevano.
     */
    data class OrtTuning(val threads: Int = 0, val spin: Boolean? = null)

    private companion object {
        // Bez spinovanja: na 8 Elite (android-bench, 2026-12-02) 8 niti SA
        // spinovanjem je u tri od cetiri merenja bilo ~2× sporije (4080–4954 ms
        // po segmentu) od 8 niti bez njega (1857/2595 ms) — niti koje se vrte
        // u cekanju otimaju jezgra onima koje racunaju. Na pravoj pesmi jos
        // nije potvrdjeno; adb: --ez spin true vraca staro ponasanje.
        const val SPIN = false
        const val TAG = "MazutSeparator"
        const val MODEL_NAME = "HTDemucs6sCore.onnx"
    }
}
