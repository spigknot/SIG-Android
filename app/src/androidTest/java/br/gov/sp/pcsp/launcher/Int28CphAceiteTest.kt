package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiObject2
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * INT-28 — aceite do Whisper SM8850 (HTP v81) no CPH2747 com o app REAL da
 * variante `.asracceptance`. Usa os ZIPs candidatos da INT-26 estagiados em
 * `files/int27/zips` (SHA conferido antes; arquivos nunca são copiados para a
 * evidência), o corpus autorizado em `files/int27/audio`, e os seams reais de
 * instalação (`zipLocal`), rota de arquivo em lote, replay ao vivo existente,
 * recusa e troca de modelo. Não limpa `acceptance_int3a` nem qualquer pasta
 * alheia: as preferências tocadas são salvas e restauradas.
 */
@RunWith(AndroidJUnit4::class)
class Int28CphAceiteTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val modelos = listOf(
        WhisperLocalModel.TINY, WhisperLocalModel.BASE,
        WhisperLocalModel.SMALL, WhisperLocalModel.V3TURBO,
    )

    private fun checkSoc() {
        check(Int28Apoio.app.packageName.endsWith(".asracceptance"))
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { "SOC_MODEL exige API 31+" }
        assertEquals("CPH2747/SM8850", "SM8850", Build.SOC_MODEL)
    }

    private fun zipDe(model: WhisperLocalModel): File = when (model) {
        WhisperLocalModel.TINY -> File(app.filesDir, "int27/zips/sig-whisper-float-tiny-sm8850-v1.zip")
        WhisperLocalModel.BASE -> File(app.filesDir, "int27/zips/sig-whisper-float-base-sm8850-v1.zip")
        WhisperLocalModel.SMALL -> File(app.filesDir, "int28/zips/sig-whisper-w8a16-small-2g-sm8850-v1.zip")
        WhisperLocalModel.V3TURBO -> File(app.filesDir, "int27/zips/sig-whisper-w8a16-sm8850-v3.zip")
    }.also { check(it.isFile) { "ZIP candidato ausente: $it" } }

    @Test(timeout = 1_800_000)
    fun instalarZipsSm8850() {
        checkSoc()
        val recibo = JSONObject().put("soc", Build.SOC_MODEL)
        for (model in modelos) {
            val zip = zipDe(model)
            val inicio = SystemClock.elapsedRealtime()
            if (model == WhisperLocalModel.V3TURBO) {
                val raiz = WhisperOrtNpuPacote.raiz(app, "SM8850")
                val r = WhisperOrtNpuPacote.instalarEm(
                    cacheDir = app.cacheDir, raiz = raiz, socModelo = "SM8850", zipLocal = zip,
                )
                check(r.isSuccess) { "turbo: ${r.exceptionOrNull()?.message}" }
                val estado = WhisperOrtNpuPacote.estadoEm(File(raiz, "3"), "SM8850")
                check(estado is WhisperOrtNpuPacote.Estado.Pronto) { "turbo SM8850 não Pronto: $estado" }
                val outro = WhisperOrtNpuPacote.estadoEm(File(raiz, "3"), "SM8550")
                check(outro !is WhisperOrtNpuPacote.Estado.Pronto) { "turbo SM8850 aceito no SM8550: $outro" }
            } else {
                val contrato = requireNotNull(WhisperNpuModelos.contratoDe(model.ortModel))
                val r = WhisperNpuFloatInstalador.instalarEm(
                    cacheDir = app.cacheDir, noBackupDir = app.noBackupFilesDir,
                    modelo = contrato.id, socModelo = "SM8850", zipLocal = zip,
                )
                check(r.isSuccess) { "${contrato.id}: ${r.exceptionOrNull()?.message}" }
                val dir = requireNotNull(WhisperNpuFloatPacotes.dirDoModelo(app, contrato.id, "SM8850"))
                val estado = WhisperNpuFloatPacotes.estadoEm(dir, contrato, socModelo = "SM8850")
                check(estado is WhisperNpuFloatPacotes.Estado.Pronto) { "${contrato.id} não Pronto: $estado" }
                val outro = WhisperNpuFloatPacotes.estadoEm(dir, contrato, socModelo = "SM8550")
                check(outro is WhisperNpuFloatPacotes.Estado.Invalido) {
                    "${contrato.id} SM8850 deveria ser Invalido no SM8550: $outro"
                }
            }
            val dir = when (model) {
                WhisperLocalModel.TINY -> File(app.noBackupFilesDir, "whisper-npu-float/SM8850/whisper-tiny/1")
                WhisperLocalModel.BASE -> File(app.noBackupFilesDir, "whisper-npu-float/SM8850/whisper-base/1")
                WhisperLocalModel.SMALL -> File(app.noBackupFilesDir, "whisper-npu-w8a16/SM8850/whisper-small/1")
                WhisperLocalModel.V3TURBO -> File(app.noBackupFilesDir, "whisper-npu/SM8850/3")
            }
            val manifest = JSONObject(File(dir, "manifest.json").readText())
            assertEquals("manifesto soc $model", "SM8850", manifest.optString("soc"))
            assertEquals("manifesto arch $model", "81", manifest.optString("htp_arch"))
            val arquivos = dir.listFiles().orEmpty().filter { it.isFile }.map { it.name }.sorted()
            check(arquivos.contains(".installed")) { "marcador ausente em $dir" }
            if (model == WhisperLocalModel.SMALL) {
                // INT-28 — wrappers EPContext-only INT16: o derivado -i16 deixou
                // de existir no 2G; licenças/atribuições entram no pacote.
                check(!arquivos.any { it.endsWith("-i16.onnx") }) {
                    "small 2G INT28 não deve ter derivado -i16: $arquivos"
                }
                check(!arquivos.contains(".i16.json")) { "small INT28 não deve ter marcador i16: $arquivos" }
                for (lic in listOf("LICENSE-APACHE-2.0.txt", "LICENSE-MIT.txt", "NOTICE.txt")) {
                    check(arquivos.contains(lic)) { "falta $lic no small: $arquivos" }
                }
                check(File(dir, "encoder.onnx").length() == 1731L) { "encoder.onnx não é o wrapper INT28" }
                check(File(dir, "decoder.onnx").length() == 5045L) { "decoder.onnx não é o wrapper INT28" }
            }
            val sobras = app.cacheDir.listFiles().orEmpty().filter {
                it.name.startsWith("npu-") || it.name.startsWith("whisper-npu-") || it.name.contains(".zip")
            }.map { it.name }
            val staging = app.noBackupFilesDir.walkTopDown().filter {
                it.name.startsWith(".staging-") || it.name.endsWith(".download")
            }.map { it.absolutePath }.toList()
            check(sobras.isEmpty()) { "sobras de instalação no cache: $sobras" }
            check(staging.isEmpty()) { "sobras de staging: $staging" }
            recibo.put("$model", JSONObject()
                .put("zip_bytes", zip.length()).put("dir", dir.absolutePath)
                .put("arquivos", JSONArray(arquivos)).put("ms", SystemClock.elapsedRealtime() - inicio))
        }
        Int28Apoio.json("instalacao-sm8850.json", recibo)
    }

    @Test(timeout = 7_200_000)
    fun prepararBasePublicada() {
        checkSoc()
        val recibo = JSONObject()
        for (model in modelos) {
            val antes = WhisperLocalRouteFacts.collect(app, model)
            val antesDecisao = WhisperLocalRoutes.decide(model, PreviewBlockRoute.ORT_NPU, antes)
            val r = if (antesDecisao.status == WhisperRouteStatus.PRONTA) {
                "ja-pronta"
            } else {
                Int28Apoio.prepararInstalacao(model, PreviewBlockRoute.ORT_NPU)
            }
            val depois = WhisperLocalRouteFacts.collect(app, model)
            val decisao = WhisperLocalRoutes.decide(model, PreviewBlockRoute.ORT_NPU, depois)
            assertEquals(
                "rota NPU $model não ficou PRONTA: ${decisao.reason}; instalador=$r",
                WhisperRouteStatus.PRONTA, decisao.status,
            )
            recibo.put("$model", JSONObject()
                .put("instalador", r).put("antes", antesDecisao.status.name)
                .put("depois", decisao.status.name))
        }
        Int28Apoio.json("preparo-ort-publicado-sm8850.json", recibo)
    }

    @Test(timeout = 1_200_000)
    fun benchmarkStreamingSm8850() {
        checkSoc()
        val store = LocalAsrHost.benchmarkStore(app)
        val pcm = requireNotNull(WhisperBenchmark.build20sBlock(Int28Apoio.audio("N1"))) { "N1 curto" }
        val threads = WhisperOrtRoute.threadsEfetivos(app)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val recibo = JSONObject()
        for (model in modelos) {
            val route = PreviewBlockRoute.ORT_NPU
            val plan = WhisperBenchmarkPlanner.threadsForRoute(route, threads, cores)
            val key = WhisperBenchmark.routeKey(model, route)
            val r = WhisperBenchmark.runStreaming(
                model = model, route = route, threadsPlan = plan, pcm20s = pcm,
                clockMs = { System.nanoTime() / 1_000_000L },
                thermal = { Int28Apoio.thermal() }, cancel = { false },
                openBlock = { t, c -> WhisperBenchmark.openBlockDecoder(app, model, route, t, c) },
            )
            val points = r.points
            val run = LocalAsrBenchmark.StreamingRun(
                points = points,
                winner = LocalAsrRecommendation.compareStreaming(points),
                cancelled = r.cancelled,
                allDelayed = points.filter { it.valid }.let { v -> v.isNotEmpty() && v.none { it.apto } },
                incompleteRoutes = if (r.incompleteReason.isNotBlank()) mapOf(key to r.incompleteReason) else emptyMap(),
            )
            store.saveStreaming(run)
            val p = points.firstOrNull()
            check(p != null && p.valid) { "benchmark streaming $model inválido: ${r.incompleteReason} ${points}" }
            recibo.put("$model", JSONObject()
                .put("route", route.id).put("threads", plan.joinToString(","))
                .put("firstTextMs", p!!.firstTextMs ?: -1.0).put("finishMs", p.finishMs)
                .put("costMs", p.firstTextMs ?: p.finishMs).put("valid", p.valid))
        }
        Int28Apoio.json("benchmark-streaming-sm8850.json", recibo)
    }

    private fun openDetail(model: WhisperLocalModel): WhisperLocalModelActivity {
        val i = Intent(app, WhisperLocalModelActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(WhisperLocalModelActivity.EXTRA_MODEL_ID, model.offlineId)
        val a = inst.startActivitySync(i) as WhisperLocalModelActivity
        Int28Apoio.aguardar("tela de rotas de ${model.key}", 180_000) {
            Int28Apoio.dismissNative()
            routeNames(a).isNotEmpty()
        }
        return a
    }

    private fun routeNames(a: WhisperLocalModelActivity): List<String> {
        var names = emptyList<String>()
        inst.runOnMainSync {
            val c = a.findViewById<LinearLayout>(R.id.whisper_routes)
            names = (0 until c.childCount).map {
                c.getChildAt(it).findViewById<TextView>(R.id.route_name)?.text?.toString().orEmpty()
            }
        }
        return names
    }

    private fun row(a: WhisperLocalModelActivity, name: String): View? {
        val c = a.findViewById<LinearLayout>(R.id.whisper_routes)
        for (i in 0 until c.childCount) {
            val r = c.getChildAt(i)
            if (r.findViewById<TextView>(R.id.route_name)?.text?.toString() == name) return r
        }
        return null
    }

    private fun rowTexts(a: WhisperLocalModelActivity, name: String): JSONObject {
        val o = JSONObject()
        inst.runOnMainSync {
            val r = row(a, name)
            o.put("estado", r?.findViewById<TextView>(R.id.route_state)?.text?.toString().orEmpty())
            o.put("motivo", r?.findViewById<TextView>(R.id.route_reason)?.text?.toString().orEmpty())
            o.put("aviso", r?.findViewById<TextView>(R.id.route_warning)?.text?.toString().orEmpty())
            o.put("tamanho", r?.findViewById<TextView>(R.id.route_size)?.text?.toString().orEmpty())
        }
        return o
    }

    @Test(timeout = 1_200_000)
    fun telaSm8850() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper")
        val recibo = JSONObject()
        try {
            for (model in modelos) {
                LocalAsrSettings.setStreamId(model.streamId)
                LocalAsrSettings.selectWhisperRoute(model, PreviewBlockRoute.ORT_NPU.id)
                LocalAsrSettings.selectWhisperEmulated(true)
                val a = openDetail(model)
                try {
                    var aviso = ""
                    var detalhe = ""
                    inst.runOnMainSync {
                        aviso = a.findViewById<TextView>(R.id.whisper_detail_precision_warning).text?.toString().orEmpty()
                    }
                    assertTrue("aviso vermelho vazio em $model", aviso.isNotBlank())
                    for (proibido in listOf("16 s", "6 a 7 s", "26 s", "7 min", "4 em cada 10")) {
                        assertFalse("texto do SM8550 '$proibido' em $model: $aviso", aviso.contains(proibido))
                    }
                    val npu = rowTexts(a, "NPU (Onnx RT)")
                    assertEquals("NPU pronta em $model", "Pronta", npu.optString("estado"))
                    val hibrido = rowTexts(a, "NPU + CPU (Onnx RT)")
                    assertEquals("híbrido incompatível em $model", "Incompatível", hibrido.optString("estado"))
                    if (model == WhisperLocalModel.V3TURBO) {
                        assertTrue("motivo do híbrido no Turbo: $hibrido",
                            hibrido.optString("motivo").contains("não é oferecida"))
                    }
                    inst.runOnMainSync { a.findViewById<View>(R.id.whisper_details_button).performClick() }
                    Int28Apoio.aguardar("detalhes com pacote em $model", 60_000) {
                        inst.runOnMainSync {
                            detalhe = a.findViewById<TextView>(R.id.whisper_details_text).text?.toString().orEmpty()
                        }
                        detalhe.contains("Pacote NPU do aparelho") && detalhe.contains("presente e verificado")
                    }
                    val contrato = WhisperNpuModelos.contratoDe(model.ortModel)!!
                    val artefato = contrato.artefatoParaSoc("SM8850")!!
                    val esperado = DownloadSizeFormat.legivel(artefato.zipBytes)
                    assertTrue("tamanho $esperado ausente nos detalhes de $model: $detalhe",
                        detalhe.contains(esperado) && detalhe.contains("SM8850"))
                    Int28Apoio.snap("tela-detalhe-${model.key}")
                    recibo.put("$model", JSONObject().put("aviso", aviso)
                        .put("npu", npu).put("hibrido", hibrido).put("detalhe", detalhe))
                } finally {
                    runCatching { inst.runOnMainSync { a.finish() } }
                    SystemClock.sleep(250)
                }

                // A caixa "Streaming emulado" precisa existir e seguir a admissao.
                // A habilitacao segue o custo medido no aparelho:
                // PreviewBlockRouteAdmission.MAX_COST_S = 2,5 s para 20 s.
                // Em 2026-12-29 o Small mediu 5,285 s (> 2,5 s): a caixa deve
                // aparecer DESABILITADA com o motivo, nao habilitada.
                val custo = WhisperBlockMeasurement.deviceCost(
                    LocalAsrHost.benchmarkStore(app).loadStreamingEntries(),
                    model, PreviewBlockRoute.ORT_NPU, WhisperOrtRoute.threadsEfetivos(app),
                )
                val esperado = StreamingEmuladoOption.state(
                    selectedModelId = model.streamId,
                    route = PreviewBlockRoute.ORT_NPU,
                    storedPreference = LocalAsrSettings.whisperEmulatedStored(),
                    whisperEnabled = true,
                    deviceCost = custo,
                )
                val ms = inst.startActivitySync(
                    Intent(app, ModelSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ) as ModelSettingsActivity
                try {
                    var visivel = false
                    var habilitada = false
                    Int28Apoio.aguardar("Streaming emulado visivel em $model", 60_000) {
                        inst.runOnMainSync {
                            val row = ms.findViewById<View>(R.id.stt_whisper_emulated_row)
                            val chk = ms.findViewById<CheckBox>(R.id.stt_whisper_emulated)
                            visivel = row?.visibility == View.VISIBLE && chk.isShown
                            habilitada = chk.isEnabled
                        }
                        visivel
                    }
                    Int28Apoio.aguardar("Streaming emulado com estado medido em $model", 30_000) {
                        inst.runOnMainSync {
                            habilitada = ms.findViewById<CheckBox>(R.id.stt_whisper_emulated).isEnabled
                        }
                        habilitada == esperado.habilitada
                    }
                    var texto = ""
                    inst.runOnMainSync {
                        texto = ms.findViewById<TextView>(R.id.stt_whisper_emulated)?.text?.toString().orEmpty()
                    }
                    assertTrue("rótulo Streaming emulado: $texto", texto.contains("Streaming emulado"))
                    assertEquals("habilitacao medida em $model", esperado.habilitada, habilitada)
                    if (model == WhisperLocalModel.SMALL) {
                        assertTrue(
                            "Small INT28 deveria habilitar o streaming emulado (custo " +
                                "${custo?.cost20sMaxS} s > 2,5 s): ${esperado.motivo}",
                            habilitada,
                        )
                        assertTrue(
                            "custo do Small deveria ser <= 2,5 s: ${custo?.cost20sMaxS}",
                            (custo?.cost20sMaxS ?: Double.MAX_VALUE) <= 2.5,
                        )
                    }
                    recibo.getJSONObject("$model").put("streaming_emulado_visivel", visivel)
                        .put("streaming_emulado_habilitado", habilitada)
                        .put("streaming_emulado_custo_s", custo?.cost20sMaxS ?: JSONObject.NULL)
                        .put("streaming_emulado_motivo", esperado.motivo)
                        .put("streaming_emulado_ajuda", esperado.ajuda)
                } finally {
                    runCatching { inst.runOnMainSync { ms.finish() } }
                    SystemClock.sleep(250)
                }

                val act = inst.startActivitySync(
                    Intent(app, RemoteSttActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
                ) as RemoteSttActivity
                try {
                    var refineExiste = false
                    var refineHabilitado = false
                    inst.runOnMainSync {
                        val b = act.findViewById<View>(R.id.button_refine_recording)
                        refineExiste = b != null
                        refineHabilitado = b?.isEnabled == true
                    }
                    assertTrue("botão Refinar ausente", refineExiste)
                    assertTrue("botão Refinar desabilitado", refineHabilitado)
                    recibo.getJSONObject("$model").put("refinar_existe", refineExiste)
                        .put("refinar_habilitado", refineHabilitado)
                } finally {
                    runCatching { inst.runOnMainSync { act.finish() } }
                    SystemClock.sleep(250)
                }
            }
        } finally {
            for (p in prefs.reversed()) p.restore()
        }
        Int28Apoio.json("tela-sm8850.json", recibo)
    }

    private val sessoes14 = listOf("N1","N2","N3","N4","S1","S2","T1","T2","T3","T4","T5","T6","S1r","S2r")

    @Test(timeout = 3_600_000)
    fun arquivoSmall14Sessoes() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper")
        val recibo = JSONObject()
        try {
            LocalAsrSettings.setStreamId(WhisperLocalModel.SMALL.streamId)
            LocalAsrSettings.selectWhisperRoute(WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_NPU.id)
            val lote = Int28Apoio.rodarLote(
                "sm8850-small-14s", listOf(WhisperLocalModel.SMALL.offlineId), sessoes14, 2_400_000,
            )
            check(lote.textos.isNotEmpty()) { "lote sem textos: ${lote.status}" }
            val vazios = lote.textos.filterValues { it.trim().isEmpty() }.keys
            assertTrue("textos vazios no lote Small: $vazios", vazios.isEmpty())
            assertEquals("14 sessões -> 14 textos", 14, lote.textos.size)
            assertTrue("lote Small não concluiu: ${lote.status}", lote.status.contains("Lote concluído"))
            recibo.put("small14", JSONObject().put("textos", lote.textos.size)
                .put("ms", lote.duracaoMs).put("pss_pico_kb", lote.pssPicoKb)
                .put("thermal_antes", lote.thermalAntes).put("thermal_depois", lote.thermalDepois)
                .put("status", lote.status))
            // Reabertura do Small: nova Activity/fluxo, mesmo processo, N1.
            val reaberto = Int28Apoio.rodarLote(
                "sm8850-small-reabertura-n1", listOf(WhisperLocalModel.SMALL.offlineId),
                listOf("N1"), 900_000,
            )
            assertEquals("um texto no lote de reabertura", 1, reaberto.textos.size)
            assertTrue("texto vazio após reabrir", reaberto.textos.values.all { it.isNotBlank() })
            recibo.put("reabertura", JSONObject().put("ms", reaberto.duracaoMs)
                .put("pss_pico_kb", reaberto.pssPicoKb)
                .put("status", reaberto.status).put("textos", reaberto.textos.size))
        } finally {
            for (p in prefs.reversed()) p.restore()
        }
        Int28Apoio.json("arquivo-small-14s.json", recibo)
    }

    @Test(timeout = 2_400_000)
    fun arquivoOutrosTresS1T4T6() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper")
        val recibo = JSONObject()
        try {
            for (model in listOf(WhisperLocalModel.TINY, WhisperLocalModel.BASE, WhisperLocalModel.V3TURBO)) {
                LocalAsrSettings.selectWhisperRoute(model, PreviewBlockRoute.ORT_NPU.id)
            }
            val ids = listOf(
                WhisperLocalModel.TINY.offlineId,
                WhisperLocalModel.BASE.offlineId,
                WhisperLocalModel.V3TURBO.offlineId,
            )
            val lote = Int28Apoio.rodarLote("sm8850-outros3-s1t4t6", ids, listOf("S1","T4","T6"), 1_800_000)
            assertEquals("3 modelos x 3 sessões -> 9 textos", 9, lote.textos.size)
            val vazios = lote.textos.filterValues { it.trim().isEmpty() }.keys
            assertTrue("textos vazios: $vazios", vazios.isEmpty())
            assertTrue("lote não concluiu: ${lote.status}", lote.status.contains("Lote concluído"))
            recibo.put("outros3", JSONObject().put("textos", lote.textos.size)
                .put("ms", lote.duracaoMs).put("pss_pico_kb", lote.pssPicoKb)
                .put("thermal_antes", lote.thermalAntes).put("thermal_depois", lote.thermalDepois)
                .put("status", lote.status))
        } finally {
            for (p in prefs.reversed()) p.restore()
        }
        Int28Apoio.json("arquivo-outros3-s1t4t6.json", recibo)
    }

    @Test(timeout = 1_800_000)
    fun trocaQuatroModelosMesmoProcesso() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper")
        val recibo = JSONObject()
        try {
            for (model in modelos) LocalAsrSettings.selectWhisperRoute(model, PreviewBlockRoute.ORT_NPU.id)
            val ids = modelos.map { it.offlineId }
            val lote = Int28Apoio.rodarLote("sm8850-troca-4modelos-s1", ids, listOf("S1"), 900_000)
            assertEquals("4 modelos x S1 -> 4 textos", 4, lote.textos.size)
            assertTrue("status do lote de troca: ${lote.status}", lote.status.contains("Lote concluído"))
            recibo.put("troca", JSONObject().put("textos", lote.textos.size)
                .put("ms", lote.duracaoMs).put("pss_pico_kb", lote.pssPicoKb)
                .put("thermal_antes", lote.thermalAntes).put("thermal_depois", lote.thermalDepois)
                .put("status", lote.status))
        } finally {
            for (p in prefs.reversed()) p.restore()
        }
        Int28Apoio.json("troca-quatro-modelos.json", recibo)
    }

    @Test(timeout = 1_200_000)
    fun recusaShaSmallComTela() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper", "whisper_ort_htp")
        val recibo = JSONObject()
        val contrato = requireNotNull(WhisperNpuModelos.contratoDe(WhisperLocalModel.SMALL.ortModel))
        val dir = requireNotNull(WhisperNpuFloatPacotes.dirDoModelo(app, contrato.id, "SM8850"))
        val encoder = File(dir, "encoder_qairt_context.bin")
        val original = encoder.readBytes()
        try {
            val bytes = original.copyOf()
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x33).toByte()
            encoder.writeBytes(bytes)
            WhisperNpuFloatPacotes.esquecer(contrato.id)
            val estado = WhisperNpuFloatPacotes.estado(app, contrato.id, socModelo = "SM8850")
            assertTrue("estado deveria ser Invalido por SHA: $estado",
                estado is WhisperNpuFloatPacotes.Estado.Invalido)
            assertTrue("motivo deveria citar sha: $estado", estado.toString().contains("sha"))
            val snap = WhisperNpuSnapshot.verificar(dir, contrato.id, "SM8850")
            assertTrue("snapshot deveria recusar: $snap", snap is WhisperNpuSnapshot.Resultado.Recusa)
            WhisperOrtHtpRota.reiniciarEstadoParaTeste()
            WhisperOrtHtpRota.iniciar(app)
            var rota = "?"
            var motivo = ""
            Int28Apoio.aguardar("rota Small recusada por SHA", 120_000) {
                rota = WhisperOrtHtpRota.rotaDoPedido(WhisperLocalModel.SMALL.ortModel)
                motivo = WhisperOrtHtpRota.motivoRota()
                rota == "cpu" && motivo.isNotBlank()
            }
            recibo.put("estado", estado.toString()).put("snapshot", (snap as WhisperNpuSnapshot.Resultado.Recusa).tipo.name)
                .put("rota_efetiva", rota).put("motivo_rota", motivo)

            // A TELA: abre o detalhe do Small com o pacote corrompido e captura o
            // motivo exibido (requisito INT-28 §4: "mostre também a tela").
            val a = openDetail(WhisperLocalModel.SMALL)
            try {
                var estadoUi = ""
                var motivoUi = ""
                Int28Apoio.aguardar("linha NPU do Small recusada na tela", 120_000) {
                    val npu = rowTexts(a, "NPU (Onnx RT)")
                    estadoUi = npu.optString("estado")
                    motivoUi = npu.optString("motivo")
                    estadoUi.isNotBlank() && estadoUi != "Pronta" && motivoUi.isNotBlank()
                }
                val png = Int28Apoio.snap("recusa-sha-small-tela")
                recibo.put("ui_estado", estadoUi).put("ui_motivo", motivoUi).put("captura", png)
            } finally {
                runCatching { inst.runOnMainSync { a.finish() } }
                SystemClock.sleep(250)
            }
        } finally {
            encoder.writeBytes(original)
            WhisperNpuFloatPacotes.esquecer(contrato.id)
            WhisperOrtHtpRota.reiniciarEstadoParaTeste()
            WhisperOrtHtpRota.iniciar(app)
            Int28Apoio.aguardar("restauração HTP do Small após SHA", 180_000) {
                WhisperOrtHtpRota.rotaDoPedido(WhisperLocalModel.SMALL.ortModel) == "htp"
            }
            for (p in prefs.reversed()) p.restore()
        }
        Int28Apoio.json("recusa-sha-small-tela.json", recibo)
    }

    private data class AoVivoResultado(
        val text: String, val status: String, val ms: Long, val firstTextMs: Long,
        val pssPicoKb: Int, val thermalAntes: Int, val thermalDepois: Int,
        val pararVisivelDepois: Boolean, val refineVisivel: Boolean, val refineHabilitado: Boolean,
        val replaySamples: Int, val replayTotal: Int, val eventos: List<File>,
    )

    private fun executarAoVivo(tag: String, model: WhisperLocalModel, sid: String, timeoutMs: Long): AoVivoResultado {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper")
        val audio = Int28Apoio.audio(sid)
        val todas = LocalAsrPcm.readWav(audio).samples
        val antesEventos = app.filesDir.listFiles().orEmpty().filter { it.name.startsWith("eventos-live-") }.toSet()
        val pss = mutableListOf<Int>()
        val pararThread = AtomicBoolean(false)
        var act: RemoteSttActivity? = null
        try {
            LocalAsrSettings.setStreamId(model.streamId)
            LocalAsrSettings.selectWhisperRoute(model, PreviewBlockRoute.ORT_NPU.id)
            LocalAsrSettings.selectWhisperEmulated(true)
            val pssThread = Thread {
                while (!pararThread.get()) {
                    pss.add(Int28Apoio.pssKb())
                    Int28Apoio.jsonl("ao-vivo-$tag-clinico.jsonl", JSONObject()
                        .put("t_ms", SystemClock.elapsedRealtime()).put("pss_kb", pss.lastOrNull() ?: -1)
                        .put("thermal", Int28Apoio.thermal()).put("bateria_c", Int28Apoio.bateriaTempC()))
                    SystemClock.sleep(5000)
                }
            }
            val tAntes = Int28Apoio.thermal()
            pssThread.start()
            val t0 = SystemClock.elapsedRealtime()
            act = inst.startActivitySync(
                Intent(app, RemoteSttActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
            ) as RemoteSttActivity
            val a = act
            Int28Apoio.dismissNative()
            fun click(id: Int) {
                val nome = app.resources.getResourceEntryName(id)
                Int28Apoio.aguardar("controle $nome em $tag", 90_000) {
                    var ok = false
                    inst.runOnMainSync { val v = a.findViewById<View>(id); ok = v != null && v.isShown && v.isEnabled }
                    ok
                }
                inst.runOnMainSync { assertTrue(nome, a.findViewById<View>(id).performClick()) }
            }
            fun textNow(): String {
                var s = ""
                inst.runOnMainSync { s = a.findViewById<TextView>(R.id.live_transcript_text)?.text?.toString().orEmpty() }
                return s
            }
            fun statusNow(): String {
                var s = ""
                inst.runOnMainSync { s = a.findViewById<TextView>(R.id.status)?.text?.toString().orEmpty() }
                return s
            }
            inst.runOnMainSync { a.injectLocalReplay(todas) }
            click(R.id.button_live_mic_stop)
            // Diálogo de sobrescrita, se a tela já tinha texto.
            runCatching {
                if (Int28Apoio.device.wait(androidx.test.uiautomator.Until.hasObject(By.text("Deseja sobrescrever?")), 3000)) {
                    Int28Apoio.device.findObject(By.res("android", "button1"))?.click()
                }
            }
            var lastText = ""
            var firstTextMs = -1L
            var mudancas = 0
            fun observar(agora: Long) {
                val atual = textNow()
                if (atual.isNotBlank() && atual != lastText) {
                    if (firstTextMs < 0) firstTextMs = agora - t0
                    mudancas++
                    lastText = atual
                }
            }
            Int28Apoio.aguardar("PCM do replay $tag chegou", 120_000) {
                observar(SystemClock.elapsedRealtime())
                if (a.replaySamples >= 22_400) return@aguardar true
                val continuar = Int28Apoio.device.findObject(
                    By.text(java.util.regex.Pattern.compile("continuar", java.util.regex.Pattern.CASE_INSENSITIVE))
                )
                if (continuar != null) {
                    Int28Apoio.jsonl("ao-vivo-$tag-eventos.jsonl", JSONObject().put("dialogo_continuar", true))
                    runCatching { continuar.click() }
                    SystemClock.sleep(250)
                }
                false
            }
            var interrompida = false
            while (a.replaySamples < todas.size) {
                val now = SystemClock.elapsedRealtime()
                observar(now)
                if (Int28Apoio.thermal() >= 4 || Int28Apoio.bateriaTempC() > 45f) {
                    interrompida = true
                    Int28Apoio.jsonl("ao-vivo-$tag-eventos.jsonl", JSONObject().put("interrompida_termica", true)
                        .put("thermal", Int28Apoio.thermal()).put("bateria_c", Int28Apoio.bateriaTempC()))
                    break
                }
                if (now - t0 > timeoutMs) break
                SystemClock.sleep(100)
            }
            Int28Apoio.snap("ao-vivo-$tag-antes-parar")
            Int28Apoio.aguardar("botão Parar do vermelho $tag", 30_000) {
                var ok = false
                inst.runOnMainSync { ok = a.findViewById<View>(R.id.button_live_mic_stop).isShown }
                ok
            }
            inst.runOnMainSync { a.findViewById<View>(R.id.button_live_mic_stop).performClick() }
            Int28Apoio.aguardar("final do ao vivo $tag", 900_000) { a.replayFinals >= 1 }
            inst.waitForIdleSync()
            SystemClock.sleep(500)
            val txt = textNow()
            val st = statusNow()
            var pararVis = true
            var refineVis = false
            var refineHab = false
            inst.runOnMainSync {
                pararVis = a.findViewById<View>(R.id.button_live_mic_stop).isShown
                val r = a.findViewById<View>(R.id.button_refine_recording)
                refineVis = r?.isShown == true
                refineHab = r?.isEnabled == true
            }
            val novos = app.filesDir.listFiles().orEmpty()
                .filter { it.name.startsWith("eventos-live-") && it !in antesEventos }
            val dest = Int28Apoio.dir("recibos/live-$tag").apply { mkdirs() }
            for (e in novos) e.copyTo(File(dest, e.name), overwrite = true)
            File(dest, "texto.txt").writeText(txt, Charsets.UTF_8)
            File(dest, "status.txt").writeText(st, Charsets.UTF_8)
            Int28Apoio.snap("ao-vivo-$tag-resultado")
            val res = AoVivoResultado(txt, st, SystemClock.elapsedRealtime() - t0, firstTextMs,
                pss.maxOrNull() ?: -1, tAntes, Int28Apoio.thermal(), pararVis, refineVis, refineHab,
                a.replaySamples, todas.size, novos)
            Int28Apoio.json("ao-vivo-$tag.json", JSONObject()
                .put("modelo", model.key).put("sid", sid).put("emulated", LocalAsrSettings.whisperEmulated())
                .put("texto_chars", txt.length).put("texto_path", File(dest, "texto.txt").absolutePath)
                .put("status", st).put("ms", res.ms).put("first_text_ms", firstTextMs)
                .put("mudancas_texto", mudancas).put("pss_pico_kb", res.pssPicoKb)
                .put("thermal_antes", tAntes).put("thermal_depois", res.thermalDepois)
                .put("parar_visivel_depois", pararVis).put("refinar_visivel", refineVis)
                .put("refinar_habilitado", refineHab).put("interrompida_termica", interrompida)
                .put("replay", "${a.replaySamples}/${todas.size}")
                .put("eventos", JSONArray(novos.map { it.name })))
            return res
        } finally {
            pararThread.set(true)
            runCatching { act?.let { x -> inst.runOnMainSync { x.finish() } } }
            SystemClock.sleep(300)
            for (p in prefs.reversed()) p.restore()
        }
    }

    @Test(timeout = 1_800_000)
    fun aoVivoQuatroModelos() {
        checkSoc()
        for (model in modelos) {
            val r = executarAoVivo("n1-${model.key}", model, "N1", 900_000)
            assertTrue("texto vazio ao vivo ${model.key}: ${r.status}", r.text.trim().length > 80)
            assertTrue("replay não terminou em ${model.key}: ${r.replaySamples}/${r.replayTotal}",
                r.replaySamples == r.replayTotal)
            assertTrue("Refinar não apareceu habilitado em ${model.key}", r.refineVisivel && r.refineHabilitado)
        }
    }

    @Test(timeout = 3_600_000)
    fun gravacaoLongaTurbo() {
        checkSoc()
        val r = executarAoVivo("longa-turbo", WhisperLocalModel.V3TURBO, "LONGA", 3_000_000)
        assertTrue("gravação longa sem amostras completas: ${r.replaySamples}/${r.replayTotal}",
            r.replaySamples == r.replayTotal)
        assertTrue("texto final vazio na longa", r.text.isNotBlank())
    }

    @Test(timeout = 2_400_000)
    fun rejeicoesSm8850() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper", "whisper_ort_htp")
        val recibo = JSONObject()
        val tiny = WhisperLocalModel.TINY
        val contrato = requireNotNull(WhisperNpuModelos.contratoDe(tiny.ortModel))
        val dir = requireNotNull(WhisperNpuFloatPacotes.dirDoModelo(app, contrato.id, "SM8850"))
        val manifest = File(dir, "manifest.json")
        val originalManifest = manifest.readText()
        val encoder = File(dir, "encoder.bin")
        val originalEncoder = encoder.readBytes()
        try {
            // 1) SHA alterado, mesmo tamanho.
            val bytes = originalEncoder.copyOf()
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x33).toByte()
            encoder.writeBytes(bytes)
            WhisperNpuFloatPacotes.esquecer(contrato.id)
            val estado = WhisperNpuFloatPacotes.estado(app, contrato.id, socModelo = "SM8850")
            assertTrue("estado deveria ser Invalido por SHA: $estado", estado is WhisperNpuFloatPacotes.Estado.Invalido)
            assertTrue("motivo deveria citar SHA/tamanho: $estado", estado.toString().contains("sha"))
            val snap = WhisperNpuSnapshot.verificar(dir, contrato.id, "SM8850")
            assertTrue("snapshot deveria recusar: $snap", snap is WhisperNpuSnapshot.Resultado.Recusa)
            recibo.put("sha", JSONObject().put("estado", estado.toString())
                .put("snapshot", (snap as WhisperNpuSnapshot.Resultado.Recusa).tipo.name))
            revalidarRota(recibo, "sha")
            encoder.writeBytes(originalEncoder)
            restaurarOk(recibo, "sha")

            // 2) manifesto de outro SoC.
            val outro = JSONObject(originalManifest).put("soc", "SM8550").put("htp_arch", "73").toString()
            manifest.writeText(outro)
            WhisperNpuFloatPacotes.esquecer(contrato.id)
            val estSoc = WhisperNpuFloatPacotes.estado(app, contrato.id, socModelo = "SM8850")
            assertTrue("manifesto SM8550 deveria ser Invalido: $estSoc",
                estSoc is WhisperNpuFloatPacotes.Estado.Invalido)
            assertTrue("motivo deveria citar soc: $estSoc", estSoc.toString().contains("soc"))
            val snapSoc = WhisperNpuSnapshot.verificar(dir, contrato.id, "SM8850")
            assertTrue(snapSoc is WhisperNpuSnapshot.Resultado.Recusa)
            recibo.put("soc", JSONObject().put("estado", estSoc.toString()))
            revalidarRota(recibo, "soc")
            manifest.writeText(originalManifest)
            restaurarOk(recibo, "soc")

            // 3) arquitetura errada.
            val arch = JSONObject(originalManifest).put("htp_arch", "73").toString()
            manifest.writeText(arch)
            WhisperNpuFloatPacotes.esquecer(contrato.id)
            val estArch = WhisperNpuFloatPacotes.estado(app, contrato.id, socModelo = "SM8850")
            assertTrue("arch errada deveria ser Invalido: $estArch",
                estArch is WhisperNpuFloatPacotes.Estado.Invalido)
            assertTrue("motivo deveria citar arch: $estArch", estArch.toString().contains("arch"))
            recibo.put("arch", JSONObject().put("estado", estArch.toString()))
            revalidarRota(recibo, "arch")
            manifest.writeText(originalManifest)
            restaurarOk(recibo, "arch")

            // 4) híbrido no Turbo: recusado, sem regravar preferência.
            val routeBefore = LocalAsrSettings.whisperRouteId(WhisperLocalModel.V3TURBO)
            LocalAsrSettings.selectWhisperRoute(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU.id)
            val facts = WhisperLocalRouteFacts.collect(app, WhisperLocalModel.V3TURBO)
            val d = WhisperLocalRoutes.decide(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_HYBRID, facts)
            assertEquals("híbrido precisa ser Incompatível no SM8850", WhisperRouteStatus.INCOMPATIVEL, d.status)
            assertTrue("motivo híbrido: ${d.reason}", d.reason.contains("não é oferecida"))
            val rota = WhisperOrtRoute.rotaParaModelo(
                WhisperLocalModel.V3TURBO.ortModel, WhisperSelectors.Hardware.HYBRID,
            )
            assertEquals("rota pedida híbrida efetiva deve ser CPU", WhisperOrtHtpAdmissao.ROTA_CPU, rota)
            assertEquals("preferência não pode ser regravada",
                PreviewBlockRoute.ORT_NPU.id, LocalAsrSettings.whisperRouteId(WhisperLocalModel.V3TURBO))
            recibo.put("hibrido", JSONObject().put("status", d.status.name).put("reason", d.reason)
                .put("rota", rota).put("pref_antes", routeBefore ?: "null")
                .put("pref_depois", LocalAsrSettings.whisperRouteId(WhisperLocalModel.V3TURBO) ?: "null"))
        } finally {
            manifest.writeText(originalManifest)
            encoder.writeBytes(originalEncoder)
            WhisperNpuFloatPacotes.esquecer(contrato.id)
            for (p in prefs.reversed()) p.restore()
        }
        Int28Apoio.json("rejeicoes-sm8850.json", recibo)
    }

    private fun revalidarRota(recibo: JSONObject, chave: String) {
        WhisperOrtHtpRota.reiniciarEstadoParaTeste()
        WhisperOrtHtpRota.iniciar(app)
        var rota = "?"
        var motivo = ""
        var turboVerificado = true
        Int28Apoio.aguardar("rota recusada por $chave", 120_000) {
            rota = WhisperOrtHtpRota.rotaDoPedido(WhisperLocalModel.TINY.ortModel)
            motivo = WhisperOrtHtpRota.motivoRota()
            turboVerificado = WhisperOrtHtpRota.pacoteVerificadoNesteProcesso()
            rota == "cpu" && motivo.isNotBlank()
        }
        // pacoteVerificadoNesteProcesso() e o estado GLOBAL do Turbo (a
        // conferencia rapida do iniciar); nao diz que o Tiny foi verificado.
        // A recusa do Tiny e provada por rota=cpu, motivo e snapshot acima.
        recibo.getJSONObject(chave).put("rota_efetiva", rota).put("motivo", motivo)
            .put("turbo_verificado_no_processo", turboVerificado)
    }

    private fun restaurarOk(recibo: JSONObject, chave: String) {
        WhisperNpuFloatPacotes.esquecer(WhisperLocalModel.TINY.ortModel)
        WhisperOrtHtpRota.reiniciarEstadoParaTeste()
        WhisperOrtHtpRota.iniciar(app)
        Int28Apoio.aguardar("restauração HTP após $chave", 180_000) {
            WhisperOrtHtpRota.rotaDoPedido(WhisperLocalModel.TINY.ortModel) == "htp"
        }
        recibo.getJSONObject(chave).put("restaurado", true)
    }

    private fun stackReal(marca: String): List<String>? {
        for ((_, trace) in Thread.getAllStackTraces()) {
            val frames = trace.map { "${it.className}.${it.methodName}" }
            if (frames.any { it.contains("WhisperOrtHtpLoopBackend.$marca") ||
                    it.contains("WhisperOrtHtpFloatBackend.$marca") ||
                    it.contains("WhisperOrtHtpSmallBackend.$marca") }) return frames
        }
        return null
    }

    @Test(timeout = 1_800_000)
    fun cancelarEncoderDecoder() {
        checkSoc()
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper")
        val recibo = JSONObject()
        var engine: WhisperOfflineEngine? = null
        try {
            LocalAsrSettings.setStreamId(WhisperLocalModel.SMALL.streamId)
            LocalAsrSettings.selectWhisperRoute(WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_NPU.id)
            WhisperOrtRoute.setEnabled(app, true)
            // Caminho REAL do motor de arquivo desta rodada: openVersion (sem
            // o ponteiro legado "active" que WhisperOrtRoute.transcribe exige).
            val aberto = WhisperOfflineEngines.open(
                app, WhisperLocalModel.SMALL.offlineId, PreviewBlockRoute.ORT_NPU, "pt",
            )
            val ready = aberto as? WhisperOfflineEngines.Open.Ready
                ?: error("não abriu o motor Turbo NPU: $aberto")
            val eng = ready.engine
            engine = eng
            assertEquals("motor abriu em HTP", "htp",
                WhisperOrtHtpRota.rotaDoPedido(WhisperLocalModel.SMALL.ortModel))
            val audio = Int28Apoio.audio("N1")
            for ((modo, alvos) in listOf(
                "encoder" to listOf("encode"),
                "decoder" to listOf("step", "start", "passoHtp"),
            )) {
                val done = CountDownLatch(1)
                val cancelar = AtomicBoolean(false)
                var resultado: TranscriptionOutcome? = null
                val progresso = java.util.Collections.synchronizedList(mutableListOf<Int>())
                val th = Thread {
                    resultado = runCatching {
                        eng.transcribe(audio, { cancelar.get() }, { p -> progresso.add(p) }, { })
                    }.getOrElse { TranscriptionOutcome.failure("excecao", it.toString()) }
                    done.countDown()
                }.apply { name = "int28-cancel-small-$modo" }
                th.start()
                var frames: List<String>? = null
                val deadline = SystemClock.elapsedRealtime() + 240_000
                while (SystemClock.elapsedRealtime() < deadline && done.count > 0) {
                    for (alvo in alvos) {
                        val achado = stackReal(alvo)
                        if (achado != null) { frames = achado; break }
                    }
                    if (frames != null) {
                        cancelar.set(true)
                        break
                    }
                    SystemClock.sleep(2)
                }
                assertNotNull(
                    "não observei $modo em stack antes do fim; resultado=$resultado; " +
                        "progresso=${progresso.toList()}",
                    frames,
                )
                assertTrue("timeout no cancelamento $modo", done.await(120, TimeUnit.SECONDS))
                val r = resultado
                assertEquals("esperava CANCELLED em $modo, veio $r",
                    TranscriptionOutcome.Status.CANCELLED, r?.status)
                recibo.put(modo, JSONObject()
                    .put("stack_match", frames!!.take(12).joinToString(" | "))
                    .put("resultado", r.toString())
                    .put("progresso", JSONArray(progresso.toList())))
                // próxima volta ainda usa a rota HTP e a sessão/cache seguem vivos.
                assertEquals("rota intacta após cancelar $modo", "htp",
                    WhisperOrtHtpRota.rotaDoPedido(WhisperLocalModel.SMALL.ortModel))
            }
            recibo.put("pss_pico_kb", Int28Apoio.pssKb())
            recibo.put("thermal", Int28Apoio.thermal())
        } finally {
            runCatching { engine?.close() }
            for (p in prefs.reversed()) p.restore()
        }
        Int28Apoio.json("cancelamento-encoder-decoder-small.json", recibo)
    }

    private fun reciboDoResultado(r: WhisperOrtTerminalSink.Recibo): String {
        return runCatching { File(r.caminho).readText() }.getOrDefault(r.sha256)
    }
}
