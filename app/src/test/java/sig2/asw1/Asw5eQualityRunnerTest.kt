package sig2.asw1

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ASW5E — runner local da qualidade da matriz ASW3E com o motor exato
 * (`whisper-cli.exe` 0a0671fc..., modelo 1fc70f77...). Lê um manifesto de
 * células, roda o harness de referência (com ou sem teto de rota) e grava o
 * texto confirmado/forçado e o terminal por célula. Ativado apenas por
 * variáveis de ambiente (fora do gate).
 */
class Asw5eQualityRunnerTest {

    @Test
    fun rodaManifesto() {
        val manifest = System.getenv("ASW5E_QUALITY_MANIFEST") ?: return
        val out = File(System.getenv("ASW5E_QUALITY_OUT") ?: error("out"))
        val cache = File(System.getenv("ASW5E_QUALITY_CACHE") ?: error("cache"))
        val pcmDir = File(System.getenv("ASW5E_QUALITY_PCM") ?: error("pcm"))
        val cli = System.getenv("ASW5E_QUALITY_CLI") ?: error("cli")
        val model = System.getenv("ASW5E_QUALITY_MODEL") ?: error("model")
        val threads = (System.getenv("ASW5E_QUALITY_THREADS") ?: "8").toInt()
        val cap = System.getenv("ASW5E_QUALITY_CAP")?.toLongOrNull()
        val workRoot = File(System.getenv("ASW5E_QUALITY_WORK") ?: (out.parentFile.absolutePath + "/work"))
        workRoot.mkdirs(); out.parentFile.mkdirs()
        val workers = (System.getenv("ASW5E_QUALITY_WORKERS") ?: "1").toInt().coerceAtLeast(1)
        val cells = JSONArray(File(manifest).readText(Charsets.UTF_8))
        val results = arrayOfNulls<JSONObject>(cells.length())
        val lock = Any()

        fun runCell(c: JSONObject, cacheDir: File): JSONObject {
            val id = c.getString("id")
            val audio = c.getString("audio")
            val phaseMs = c.optLong("phaseMs", 0L)
            val step = c.optDouble("stepOverrideS", 0.0)
            val level = c.optString("level", "SEGMENT")
            val profile = c.optString("profile", "FAST")
            val bytes = Files.readAllBytes(File(pcmDir, "$audio.pcm").toPath())
            val pcm = ShortArray(bytes.size / 2)
            for (k in pcm.indices) {
                pcm[k] = ((bytes[2 * k].toInt() and 0xFF) or ((bytes[2 * k + 1].toInt() and 0xFF) shl 8)).toShort()
            }
            val workDir = File(workRoot, id.replace('/', '_'))
            workDir.mkdirs()
            val inner = WhisperCliDecoder(pcm, cli, model, threads, workDir)
            val decoder = CacheDecoderY(
                inner, cacheDir, audio, "cpp-large", level,
                "0a0671fc5fc315cb", "1fc70f774d38eb16", "t8;nf=0;prompt=0", "B0", "", null,
            )
            val padDecode = makeFinalPadDecode(pcm, cli, model, threads, File(workDir, "pad"), 4800L)
            val res = asw3eReplay(
                pcmSamples = pcm.size.toLong(), profile = profile, declaredLevel = level,
                decoder = decoder, pcm = pcm, phaseMs = phaseMs, stepOverrideS = step,
                arm = "B0", stopAtS = null, clockMode = "R1",
                finalPadSamples = 4800L, finalPadDecode = padDecode, routeCapMs = cap,
            )
            val terminal = finalize(res.st, pendingSpool = 0)
            val exp = exportRecord(res.st, terminal)
            return JSONObject()
                .put("id", id).put("audio", audio).put("phaseMs", phaseMs)
                .put("stepOverrideS", step).put("capMs", cap ?: JSONObject.NULL)
                .put("terminal", terminal).put("committedWords", res.st.committed.size)
                .put("forcedWords", res.st.forced.size)
                .put("unresolved", res.st.unresolvedDropped)
                .put("committedText", exp.committedText)
                .put("forcedText", exp.unconfirmedForcedText)
                .put("passes", res.traces.size)
                .put("maxWindowS", res.traces.maxOfOrNull { it.windowS } ?: 0.0)
                .put("coverageGaps", res.ledger.gaps(0, pcm.size.toLong()).size)
                .put("finalPrefixReemitDropped", res.st.finalPrefixReemitDropped)
        }

        val threadsList = (0 until workers).map { w ->
            Thread {
                var i = w
                while (i < cells.length()) {
                    val cacheDir = if (workers == 1) cache
                    else File(cache.parentFile, cache.name + "-w$w").also { it.mkdirs() }
                    val o = runCell(cells.getJSONObject(i), cacheDir)
                    synchronized(lock) {
                        results[i] = o
                        val arr = JSONArray()
                        for (k in results.indices) results[k]?.let { arr.put(it) }
                        out.writeText(arr.toString(1), Charsets.UTF_8)
                    }
                    i += workers
                }
            }.also { it.start() }
        }
        threadsList.forEach { it.join() }
        val arr = JSONArray()
        for (k in results.indices) results[k]?.let { arr.put(it) }
        out.writeText(arr.toString(1), Charsets.UTF_8)
    }
}
