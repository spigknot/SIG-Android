package br.gov.sp.pcsp.launcher

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * INT-32 — instrumento de medição no APARELHO pelo motor REAL de arquivo.
 *
 * Diferente do instrumento da INT-31 (que chamava o produtor por bloco e
 * replicava o laço), aqui a chamada é a de produção, do WAV ao texto final:
 * `WhisperOfflineEngines.open` -> `WhisperOfflineEngine.transcribe` (corte de
 * bloco de 20 min, parcial, retomada, aviso e texto final), com fechamento pelo
 * `close()`. Cada arquivo grava um recibo JSON com o resultado tipado
 * (status, partial, message=aviso, text) e o `lastReport` (blocos, tempos,
 * cortes). Nada do laço é copiado aqui.
 *
 * Argumentos (`am instrument -e`): int32_model tiny|base|small|v3turbo,
 * int32_hw npu|cpu, int32_tag <rótulo dos arquivos>, int32_sids ALL|lista.
 */
@RunWith(AndroidJUnit4::class)
class Int32RetomadaTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext

    private fun modelByKey(k: String): WhisperLocalModel = when (k.lowercase()) {
        "tiny" -> WhisperLocalModel.TINY
        "base" -> WhisperLocalModel.BASE
        "small" -> WhisperLocalModel.SMALL
        "turbo", "v3turbo" -> WhisperLocalModel.V3TURBO
        else -> error("modelo desconhecido: $k")
    }

    private val allSids = listOf(
        "N1", "N2", "N3", "N4", "S1", "S2", "S1r", "S2r",
        "T1", "T2", "T3", "T4", "T5", "T6", "LONGA", "RES-A", "RES-B",
    )

    @Test(timeout = 86_400_000)
    fun medir() {
        check(app.packageName.endsWith(".asracceptance")) { "somente a variante .asracceptance: ${app.packageName}" }
        // ColorOS (PJA110) com o processo em segundo plano deixa o HTP ~20x mais
        // lento; a produção roda com a tela do app visível. Mesmo cuidado da INT-31.
        try {
            inst.startActivitySync(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "MainActivity nao abriu: ${t.javaClass.simpleName}: ${t.message}")
        }
        val args = InstrumentationRegistry.getArguments()
        val modelo = modelByKey(args.getString("int32_model") ?: "v3turbo")
        val hwName = (args.getString("int32_hw") ?: "npu").lowercase()
        val route = when (hwName) {
            "cpu" -> PreviewBlockRoute.ORT_CPU
            "npu" -> PreviewBlockRoute.ORT_NPU
            else -> error("int32_hw inválido: $hwName")
        }
        val sidsArg = args.getString("int32_sids")
        val sids = if (sidsArg.isNullOrBlank() || sidsArg == "ALL") allSids
        else sidsArg.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val tag = args.getString("int32_tag")
            ?: ((Build.SOC_MODEL ?: "soc").lowercase() + "-" + hwName + "-" + modelo.key)
        // PJA110 (Android 13): uma pasta criada por `adb shell` no Android/data
        // fica com owner shell e o app NÃO a lê (EACCES). Se a pasta externa
        // não for legível pelo app, usa a interna (files/int32), alimentada por
        // `run-as`; CPH2747 continua na externa (compatível com a INT-31).
        val rootExt = app.getExternalFilesDir(null)
        val extBase = rootExt?.let { File(it, "int32") }
        val base = if (extBase != null && File(extBase, "audio").isDirectory &&
            File(extBase, "audio").canRead()
        ) extBase else File(app.filesDir, "int32").apply { mkdirs() }
        val audioDir = File(base, "audio")
        val outDir = File(base, "resultados").apply { mkdirs() }
        val threads = WhisperOrtRoute.threadsEfetivos(app)
        Log.i(TAG, "INICIO tag=$tag modelo=${modelo.key} hw=$hwName rota=${route.id} threads=$threads base=$base sids=${sids.joinToString(",")}")

        WhisperOrtRoute.setEnabled(app, true)
        val resumo = JSONObject()
            .put("tag", tag).put("modelo", modelo.offlineId).put("modelo_key", modelo.key)
            .put("hw", hwName).put("rota", route.id).put("threads", threads)
            .put("soc", Build.SOC_MODEL ?: "").put("modelo_aparelho", Build.MODEL)
            .put("sdk", Build.VERSION.SDK_INT).put("pid", android.os.Process.myPid())
            .put("pacote", app.packageName)
        var feitos = 0
        var pulados = 0
        var falhas = 0
        for (sid in sids) {
            val wav = File(audioDir, "$sid.wav")
            val out = File(outDir, "resultado-$tag-$sid.json")
            if (!wav.isFile) {
                Log.w(TAG, "AUSENTE $sid $wav")
                falhas++
                continue
            }
            if (out.isFile) {
                val ok = runCatching {
                    val j = JSONObject(out.readText(Charsets.UTF_8))
                    j.optString("status") == "DONE" && j.optString("tag") == tag &&
                        j.optLong("wav_bytes") == wav.length()
                }.getOrDefault(false)
                if (ok) {
                    pulados++
                    Log.i(TAG, "SKIP $sid (resultado DONE existente)")
                    continue
                }
            }
            val parede0 = System.nanoTime()
            val recibo = JSONObject()
                .put("schema", "sig-whisper-int32-medicao/v1")
                .put("sid", sid).put("tag", tag)
                .put("modelo", modelo.offlineId).put("modelo_key", modelo.key)
                .put("hw", hwName).put("rota", route.id)
                .put("soc", Build.SOC_MODEL ?: "").put("modelo_aparelho", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT).put("pid", android.os.Process.myPid())
                .put("threads", threads).put("wav", wav.name).put("wav_bytes", wav.length())
            var engine: WhisperOfflineEngine? = null
            try {
                val aberto = WhisperOfflineEngines.open(
                    app, modelo.offlineId, route, "pt", threads,
                )
                val ready = aberto as? WhisperOfflineEngines.Open.Ready
                    ?: error("motor recusado: ${(aberto as WhisperOfflineEngines.Open.Refused).reason}")
                val eng = ready.engine
                engine = eng
                val t0 = System.nanoTime()
                val progresso = ArrayList<Int>()
                val res = eng.transcribe(wav, { false }, { p -> progresso.add(p) }, { })
                val ms = (System.nanoTime() - t0) / 1_000_000
                val rep = eng.lastReport
                val oj = JSONObject()
                    .put("status", res.status.name)
                    .put("partial", res.partial)
                    .put("phase", res.phase)
                    .put("message", res.message)
                    .put("text", res.text)
                    .put("pendingConclusion", res.pendingConclusion)
                recibo.put("outcome", oj)
                    .put("outcome_status", res.status.name)
                    .put("partial", res.partial)
                    .put("message", res.message)
                    .put("text", res.text)
                    .put("transcricao_ms", ms)
                    .put("progresso_final", progresso.lastOrNull() ?: -1)
                if (rep != null) {
                    val chunks = JSONArray()
                    for (c in rep.chunks) {
                        chunks.put(
                            JSONObject().put("index", c.index).put("route", c.route)
                                .put("replay", c.replay ?: JSONObject.NULL),
                        )
                    }
                    val params = JSONObject()
                    for ((k, v) in rep.params) params.put(k, v ?: JSONObject.NULL)
                    val descartes = JSONArray()
                    for (d in rep.dedupeDescartes) {
                        descartes.put(JSONObject().put("trecho", d.trecho).put("palavras", d.palavras))
                    }
                    recibo.put("report", JSONObject()
                        .put("modelId", rep.modelId).put("routeId", rep.routeId)
                        .put("language", rep.language).put("elapsedMs", rep.elapsedMs)
                        .put("forcedCuts", rep.forcedCuts).put("partialShrank", rep.partialShrank)
                        .put("capacityNotes", JSONArray(rep.capacityNotes))
                        .put("cutNotes", JSONArray(rep.cutNotes))
                        .put("params", params)
                        .put("chunks", chunks)
                        .put("segments", rep.segments.size).put("gaps", rep.gaps.size)
                        .put("redone", rep.redone.size)
                        .put("dedupeDescartes", descartes))
                }
                recibo.put("status", "DONE")
            } catch (t: Throwable) {
                recibo.put("status", "FAILED")
                    .put("erro", "${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { engine?.close() }
            }
            recibo.put("parede_ms", (System.nanoTime() - parede0) / 1_000_000)
            out.writeText(recibo.toString(2), Charsets.UTF_8)
            if (recibo.optString("status") == "DONE") feitos++ else falhas++
            Log.i(TAG, "ARQUIVO $sid fim status=${recibo.optString("status")} " +
                "parcial=${recibo.optBoolean("partial")} ms=${recibo.optLong("transcricao_ms")} " +
                "msg=${recibo.optString("message").take(160)}")
            System.gc()
        }
        resumo.put("feitos", feitos).put("pulados", pulados).put("falhas", falhas)
        resumo.put("roteiro", JSONArray(sids))
        File(outDir, "resumo-$tag.json").writeText(resumo.toString(2), Charsets.UTF_8)
        Log.i(TAG, "FIM tag=$tag feitos=$feitos pulados=$pulados falhas=$falhas")
        check(falhas == 0) { "medição com $falhas falhas; ver resultados em $outDir" }
    }

    companion object {
        private const val TAG = "Int32Retomada"
    }
}
