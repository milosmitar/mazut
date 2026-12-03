package com.tarmi.mazutbench

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Random
import kotlin.math.ceil
import kotlin.math.log10

/**
 * Faza 0, kapija: koliko traje JEDAN segment htdemucs_6s jezgra na ovom telefonu.
 *
 * Bez UI-a, bez audija, bez DSP-a — samo ONNX Runtime nad tenzorima onih oblika
 * koje model sam prijavi. Ako je broj previsok, Android port nema smisla u ovom
 * obliku i nema potrebe napisati ni jednu liniju ostatka.
 *
 * Referenca sa iOS-a (iPhone 13 mini, Release, Core ML .cpuAndGPU):
 *   ~720 ms/segment  →  pesma od 3.5 min ≈ 22 s  (~9.5× realtime)
 *
 * Model se NE pakuje u APK. Pushuje se adb-om (bench.sh to radi):
 *   adb push conversion/HTDemucs6sCore.onnx \
 *     /sdcard/Android/data/com.tarmi.mazutbench/files/
 *
 * Intent extras:
 *   --ei iters N / --ei warmup N   broj iteracija
 *   --es only "CPU x4"            samo konfiguracije koje sadrze taj tekst
 *   --ez listConfigs true         ispisi imena konfiguracija i izadji
 *   --es set threads|qnn          koji skup konfiguracija (bez toga: osnovni)
 *
 * Oblici ulaza se citaju iz modela, pa isti APK meri i prozor 7.8 s (T=336,
 * N=343980) i 3.9 s (T=168, N=171990) bez prepravke.
 */
class MainActivity : Activity() {

    private val out = StringBuilder()
    private lateinit var view: TextView

    private var warmup = 1
    private var iters = 3
    private var only: String? = null
    private var listOnly = false
    private var set = "base"

    /** Svaki N-ti element izlaza se cuva za SNR poredjenje (ceo izlaz je ~83 MB). */
    private val sampleStride = 101

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        iters = intent?.getIntExtra("iters", iters) ?: iters
        warmup = intent?.getIntExtra("warmup", warmup) ?: warmup
        only = intent?.getStringExtra("only")
        listOnly = intent?.getBooleanExtra("listConfigs", false) ?: false
        set = intent?.getStringExtra("set") ?: set
        // QNN HTP: DSP trazi *Skel.so po ADSP_LIBRARY_PATH-u, a sistem ga vec
        // postavlja na /odm/lib/rfsa/adsp — gde Xiaomi drzi SVOJ libQnnHtpV79Skel.so
        // druge QNN verzije. Stub iz APK-a (2.42) + tudji skel = "Failed to create
        // device: QNN_DEVICE_ERROR_INVALID_CONFIG". Nas folder mora biti prvi.
        val adsp = System.getenv("ADSP_LIBRARY_PATH")
        android.system.Os.setenv(
            "ADSP_LIBRARY_PATH",
            applicationInfo.nativeLibraryDir + (adsp?.let { ";$it" } ?: ""),
            true,
        )
        view = TextView(this).apply { textSize = 11f; setPadding(24, 24, 24, 24) }
        setContentView(ScrollView(this).apply { addView(view) })
        Thread { runCatching { bench() }.onFailure { log("\nPUKLO: ${it.stackTraceToString()}") } }.start()
    }

    private fun log(s: String) {
        Log.i(TAG, s)
        out.append(s).append('\n')
        runOnUiThread { view.text = out }
    }

    private fun bench() {
        val cores = Runtime.getRuntime().availableProcessors()

        if (listOnly) {
            // bench.sh ovim dobija listu, pa pokrece svaku konfiguraciju u SVEZEM
            // procesu — jedan izvor istine, bez duplirane liste u skriptu.
            for (c in configs(cores)) log("CONFIG: ${c.key}")
            log("=== KRAJ ===")
            return
        }

        log("=== Mazut faza 0 — ONNX benchmark ===")
        log("uredjaj: ${Build.MANUFACTURER} ${Build.MODEL}  (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        if (Build.VERSION.SDK_INT >= 31) log("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        log("ABI: ${Build.SUPPORTED_ABIS.joinToString()} | jezgara: $cores")
        log("warmup=$warmup iters=$iters" + (only?.let { " filter=\"$it\"" } ?: ""))
        if (isEmulator()) {
            log("")
            log("!! EMULATOR — brojevi ispod NE VREDE kao kapija faze 0.")
            log("   Racuna Mac-ov CPU kroz prevod; sluzi samo kao provera da ceo")
            log("   put radi (model se ucitava, izlaz nije NaN). Za pravi broj")
            log("   pokreni na fizickom telefonu.")
        }

        val dir = getExternalFilesDir(null)!!
        val models = dir.listFiles { f -> f.name.endsWith(".onnx") }?.sortedBy { it.name }
        if (models.isNullOrEmpty()) {
            log("\nNema .onnx modela u ${dir.absolutePath}")
            log("adb push conversion/HTDemucs6sCore.onnx ${dir.absolutePath}/")
            return
        }

        val env = OrtEnvironment.getEnvironment()
        for (model in models) {
            log("\n--- ${model.name}  (${model.length() / 1_000_000} MB) ---")
            val shapes = inputShapes(env, model)
            val window = windowSeconds(shapes)
            val segs = segmentsPerSong(window)
            log("    ulazi: " + shapes.entries.joinToString(", ") { "${it.key}${it.value.toList()}" })
            log("    prozor ${"%.1f".format(window)} s → pesma 3.5 min = $segs segmenata")
            val inputs = buildInputs(dir, shapes)
            for (cfg in configs(cores).filter { only == null || it.key == only }) {
                runCfg(env, model, cfg, inputs, dir, segs, window)
            }
        }

        log("\n=== KRAJ ===")
        log("iOS referenca: ~720 ms/segment → pesma 3.5 min ≈ 22 s")
    }

    private data class Cfg(val key: String, val name: String,
                           val apply: (OrtSession.SessionOptions) -> Unit)

    private fun configs(cores: Int): List<Cfg> = when (set) {
        "threads" -> threadConfigs(cores)
        "qnn" -> qnnConfigs(cores)
        else -> baseConfigs(cores)
    }

    /**
     * CPU EP sa svakim brojem niti od 1 do svih jezgara, plus sve niti bez
     * spinovanja. Aplikacija danas uzima min(jezgra, 8); 4→8 je na G99 dalo samo
     * 8 %, a na big.LITTLE manje niti ponekad bude brze (brza jezgra ne cekaju
     * spora na barijeri), i svaka nit dodaje memoriju u ORT arenu.
     */
    private fun threadConfigs(cores: Int): List<Cfg> {
        val list = (1..cores).map { t ->
            Cfg("cpu$t", "CPU x$t niti") { it.setIntraOpNumThreads(t) }
        }.toMutableList()
        // Spinovanje: niti cekaju posao vrteci se umesto da spavaju. Na telefonu
        // to moze da greje i da obori takt velikih jezgara.
        list += Cfg("cpu$cores-nospin", "CPU x$cores bez spin") {
            it.setIntraOpNumThreads(cores)
            it.addConfigEntry("session.intra_op.allow_spinning", "0")
        }
        return list
    }

    /**
     * QNN (Qualcomm): HTP = Hexagon NPU, GPU = Adreno. Radi samo na Snapdragon-u
     * i samo iz `-Pqnn` builda; drugde se ispise "nedostupno".
     *
     * Prvi je CPU, jer on upisuje SNR referencu (bench.sh je brise na startu).
     * SNR kolona je ovde presudna: HTP racuna u fp16/int8, kao iOS ANE koji je
     * za ovaj model davao djubre. Brz a netacan EP je bezvredan.
     */
    private fun qnnConfigs(cores: Int): List<Cfg> {
        val htp = mapOf(
            "backend_path" to "libQnnHtp.so",
            "enable_htp_fp16_precision" to "1",          // fp32 model → fp16 na NPU-u
            "htp_performance_mode" to "burst",
            "htp_graph_finalization_optimization_mode" to "3",
        )
        return listOf(
            Cfg("cpu$cores", "CPU x$cores niti") { it.setIntraOpNumThreads(cores) },
            // Sa CPU fallback-om: op-ovi koje HTP ne ume idu na CPU. Ako je ovo
            // jedva brze od CPU-a, graf je iscepkan — pogledaj qnn-htp-strict.
            Cfg("qnn-htp", "QNN HTP fp16") {
                it.setIntraOpNumThreads(cores)
                it.addQnn(htp)
            },
            // Bez fallback-a: pada ako ijedan op ne moze na NPU, a poruka kaze koji.
            Cfg("qnn-htp-strict", "QNN HTP strict") {
                it.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                it.addQnn(htp)
            },
            // "Failed to create device: QNN_DEVICE_ERROR_INVALID_CONFIG" na 8 Elite
            // sa opcijama iznad. Dve varijante da se suzi uzrok: samo backend, i
            // eksplicitno zadat cip (SM8750 = soc_model 69, Hexagon v79).
            Cfg("qnn-htp-min", "QNN HTP min") {
                it.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                it.addQnn(mapOf("backend_path" to "libQnnHtp.so"))
            },
            Cfg("qnn-htp-soc", "QNN HTP soc69") {
                it.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                it.addQnn(htp + mapOf("soc_model" to "69", "htp_arch" to "79"))
            },
            Cfg("qnn-gpu", "QNN GPU") {
                it.setIntraOpNumThreads(cores)
                it.addQnn(mapOf("backend_path" to "libQnnGpu.so"))
            },
        )
    }

    private fun baseConfigs(cores: Int): List<Cfg> {
        val list = mutableListOf<Cfg>()
        // CPU EP sa razlicitim brojem nitki: pokazuje da li se skalira (na
        // big.LITTLE retko linearno).
        for (t in listOf(1, 4, cores).distinct().filter { it in 1..cores }) {
            list += Cfg("cpu$t", "CPU x$t niti") { it.setIntraOpNumThreads(t) }
        }
        // XNNPACK: na Helio G99 je bio 1.75× SPORIJI od CPU EP-a i trazio
        // 3347 MB native memorije (CPU EP: 26 MB). Zbog toga je u istom procesu
        // posle CPU konfiguracija ubijao proces bez ikakvog zapisa. Meri se, ali
        // ne ocekuj nista — i zato svaka konfiguracija ide u svoj proces.
        list += Cfg("xnnpack", "XNNPACK x$cores") {
            it.setIntraOpNumThreads(1)
            it.addXnnpack(mapOf("intra_op_num_threads" to cores.toString()))
        }
        // NNAPI: deprecated od API 35. Pazi na SNR kolonu: na iOS-u je ANE davao
        // GARBAGE za ovaj model (spec -28 dB), pa je isti rizik realan i ovde.
        list += Cfg("nnapi", "NNAPI") { it.addNnapi() }
        return list
    }

    private fun inputShapes(env: OrtEnvironment, model: File): Map<String, LongArray> =
        env.createSession(model.absolutePath, OrtSession.SessionOptions()).use { s ->
            s.inputInfo.mapValues { (_, info) -> (info.info as TensorInfo).shape }
        }

    /** Duzina prozora u sekundama, iz `mix` ulaza (poslednja dimenzija = sempli). */
    private fun windowSeconds(shapes: Map<String, LongArray>): Double {
        val mix = shapes["mix"] ?: shapes.values.first()
        return mix.last().toDouble() / SAMPLE_RATE
    }

    /** Segmenata u pesmi od 3.5 min pri overlap-u 0.25 (isto kao pipeline.h i DemucsSeparator). */
    private fun segmentsPerSong(window: Double): Int = ceil(210.0 / (window * 0.75)).toInt()

    private fun runCfg(
        env: OrtEnvironment,
        model: File,
        cfg: Cfg,
        inputs: Map<String, FloatBuffer>,
        dir: File,
        segs: Int,
        window: Double,
    ) {
        val opts = OrtSession.SessionOptions()
        try {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            cfg.apply(opts)

            val tLoad = System.nanoTime()
            val session = env.createSession(model.absolutePath, opts)
            val loadMs = (System.nanoTime() - tLoad) / 1_000_000

            var sample: List<FloatArray>? = null
            var names: List<String> = emptyList()
            val times = mutableListOf<Long>()
            session.use { s ->
                names = s.outputNames.toList()
                repeat(warmup + iters) { i ->
                    val tensors = inputs.mapValues { (name, buf) ->
                        buf.rewind()
                        OnnxTensor.createTensor(env, buf, shapeOf(s, name))
                    }
                    val t0 = System.nanoTime()
                    val res = s.run(tensors)
                    val dt = (System.nanoTime() - t0) / 1_000_000
                    res.use { r -> if (i == warmup) sample = subsampleAll(r, names) }
                    tensors.values.forEach { it.close() }
                    if (i >= warmup) times += dt
                }
            }

            val med = times.sorted()[times.size / 2]
            val best = times.min()
            val songS = segs * med / 1000.0
            val rt = window / (med / 1000.0)
            val heapMb = Debug.getNativeHeapAllocatedSize() / 1_000_000

            log(
                "  %-16s load %4d ms | med %5d ms | min %5d ms | %.1f× RT | pesma 3.5min ≈ %4.0f s | native %d MB%s"
                    .format(cfg.name, loadMs, med, best, rt, songS, heapMb,
                        quality(sample, names, dir, model))
            )
            log("      iteracije: ${times.joinToString(", ")} ms")
        } catch (e: Throwable) {
            log("  %-16s nedostupno: %s".format(cfg.name, (e.message ?: e.toString()).take(110)))
        } finally {
            runCatching { opts.close() }
        }
    }

    private fun shapeOf(s: OrtSession, name: String): LongArray =
        (s.inputInfo[name]!!.info as TensorInfo).shape

    /** Subsample svih izlaza — dovoljno da se prepozna NaN ili djubre. */
    private fun subsampleAll(res: OrtSession.Result, names: List<String>): List<FloatArray> =
        names.indices.map { idx ->
            val buf = (res.get(idx) as OnnxTensor).floatBuffer
            val n = buf.capacity()
            val arr = FloatArray((n + sampleStride - 1) / sampleStride)
            var j = 0; var i = 0
            while (i < n) { arr[j++] = buf.get(i); i += sampleStride }
            arr
        }

    /**
     * NaN provera + SNR vs referenca.
     *
     * Referenca se CUVA NA DISK, jer bench.sh pokrece svaku konfiguraciju u svom
     * procesu (XNNPACK trazi 3.3 GB i u zajednickom procesu ubija ostale). Prva
     * konfiguracija koja prodje upisuje referencu, sledece se porede sa njom.
     */
    private fun quality(
        sample: List<FloatArray>?,
        names: List<String>,
        dir: File,
        model: File,
    ): String {
        if (sample == null) return ""
        if (sample.any { arr -> arr.any { !it.isFinite() } })
            return "  ✗ NaN/Inf u izlazu — NEUPOTREBLJIVO"

        val ref = File(dir, "ref_${model.name}.bin")
        if (!ref.exists()) {
            runCatching { writeRef(ref, sample) }
            return "  (referenca za SNR)"
        }
        val prev = runCatching { readRef(ref) }.getOrNull()
            ?: return "  (referenca necitljiva)"
        if (prev.size != sample.size) return "  (referenca drugog oblika)"

        val snrs = sample.indices.map { snr(prev[it], sample[it]) }
        val flag = if (snrs.min() < 30) "  ✗ DJUBRE" else ""
        return "  SNR vs ref: " + snrs.indices.joinToString(" / ") {
            "${names.getOrElse(it) { "out$it" }} %.0f".format(snrs[it])
        } + " dB$flag"
    }

    private fun writeRef(f: File, arrays: List<FloatArray>) =
        DataOutputStream(f.outputStream().buffered()).use { o ->
            o.writeInt(arrays.size)
            for (a in arrays) { o.writeInt(a.size); for (v in a) o.writeFloat(v) }
        }

    private fun readRef(f: File): List<FloatArray> =
        DataInputStream(f.inputStream().buffered()).use { i ->
            List(i.readInt()) { FloatArray(i.readInt()) { i.readFloat() } }
        }

    private fun snr(ref: FloatArray, est: FloatArray): Double {
        if (ref.size != est.size) return Double.NaN
        var sig = 0.0; var noise = 0.0
        for (i in ref.indices) {
            val r = ref[i].toDouble(); val d = r - est[i].toDouble()
            sig += r * r; noise += d * d
        }
        return if (noise == 0.0) 999.0 else 10 * log10(sig / noise)
    }

    /**
     * Ulaz po imenu i obliku iz modela. Ako postoji `<ime>.bin` TACNE velicine
     * (export_onnx.py --dump-inputs), koristi se — tada su brojevi poredivi
     * izmedju telefona i sa Python stranom. Inace deterministican sum.
     */
    private fun buildInputs(dir: File, shapes: Map<String, LongArray>): Map<String, FloatBuffer> =
        shapes.entries.associate { (name, shape) ->
            val count = shape.fold(1L) { a, b -> a * b }.toInt()
            val bin = File(dir, "$name.bin")
            if (bin.exists() && bin.length() == count * 4L) {
                log("    ulaz $name: $name.bin")
                name to ByteBuffer.wrap(bin.readBytes())
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            } else {
                if (bin.exists())
                    log("    ulaz $name: ${bin.name} je ${bin.length()} B, treba ${count * 4L} B → sum")
                else log("    ulaz $name: deterministican sum (seed 0)")
                name to noise(count, if (name == "mag") 0.05f else 0.1f)
            }
        }

    private fun noise(n: Int, scale: Float): FloatBuffer {
        val buf = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val rnd = Random(0)
        for (i in 0 until n) buf.put(i, (rnd.nextGaussian() * scale).toFloat())
        return buf
    }

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.contains("generic") || Build.FINGERPRINT.contains("emulator") ||
            Build.MODEL.contains("sdk_gphone") || Build.PRODUCT.contains("sdk")

    companion object {
        private const val TAG = "MazutBench"
        private const val SAMPLE_RATE = 44100.0
    }
}
