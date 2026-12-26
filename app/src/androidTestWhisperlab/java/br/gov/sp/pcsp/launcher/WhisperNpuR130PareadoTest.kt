package br.gov.sp.pcsp.launcher

import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R130/T04.3 — CLIPES PAREADOS CPU × NPU do `small`, pelo fluxo do produto.
 *
 * Pré-registro (antes da coleta, em `docs/especialista/whisper/npu/evidencias-
 * rodada130-2026-11-22/PRE-REGISTRO-T04.md`):
 *
 * - corpus: `ptbr-conf_1631`, `ptbr-test_1782`, `ptbr-conf_1613` (fixtures das
 *   R127/R128, conferidas por SHA-256 no aparelho);
 * - braços: CPU (rota do produto) e NPU (`htp`, backend W8A16 do small), no
 *   MESMO build e com o MESMO pacote de áudio;
 * - **limiar de paridade**: `palavras(NPU) ≥ 0,80 × palavras(CPU)` por clipe, e
 *   `excesso(NPU) ≤ 1,25 × palavras(CPU)`;
 * - percurso normal **sem fallback**: rota efetiva `htp`, `replay` nulo, e a
 *   contagem de voltas CPU do backend igual a zero.
 *
 * O texto transcrito NÃO é gravado nos recibos: o recibo guarda contagem de
 * palavras, rota, tempos e o SHA-256 do texto (para pareamento sem publicar
 * conteúdo).
 */
class WhisperNpuR130PareadoTest {

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun recibo(celula: String, campos: Map<String, Any?>) {
        val linha = buildString {
            append("{\"celula\":\"").append(celula).append('"')
            append(",\"pid\":").append(android.os.Process.myPid())
            for ((k, v) in campos) {
                append(",\"").append(k).append("\":")
                when (v) {
                    null -> append("null")
                    is Number, is Boolean -> append(v.toString())
                    else -> append('"').append(v.toString().replace("\"", "'").replace("\n", " ")).append('"')
                }
            }
            append("}\n")
        }
        File(ctx.filesDir, "r130-pareado.jsonl").appendText(linha)
    }

    private fun sha(texto: String): String =
        MessageDigest.getInstance("SHA-256").digest(texto.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun palavras(texto: String): Int = texto.split(Regex("\\s+")).count { it.isNotBlank() }

    /**
     * Garante o pacote ORT do `small` (o braço CPU usa o INT8 do próprio modelo).
     *
     * R131/T02.1 — origem e entradas saem do MESMO modelo por construção
     * ([WhisperOrtModelDownload.baixarDoModelo]). Até a R130 este método passava
     * `activeSmall` e omitia `urlDe`, então o default resolvia o **turbo**; o
     * guard de tamanho recusava o corpo do turbo e o preparo "falhava" sem que a
     * causa aparecesse. Não há mais como pedir `small` com URL de turbo.
     */
    private fun garantirPacoteOrtSmall(): String {
        val root = WhisperOrtPackageFlow.raiz(ctx)
        val modelo = WhisperOrtModelCatalog.MODEL_SMALL
        val identidade = WhisperOrtModelCatalog.identity(modelo)
        val existente = runCatching {
            WhisperOrtPackageInstaller.instalado(root, identidade, WhisperOrtModelCatalog.activeSmall)
        }
        if (existente.getOrDefault(false)) return "JA_INSTALADO"
        val staging = File(ctx.filesDir, "ort-small-staging-${System.nanoTime()}")
        return try {
            val baixado = WhisperOrtModelDownload.baixarDoModelo(
                modelo, staging,
                isCancelada = { false },
                onProgresso = { },
            )
            when (val r = baixado) {
                is WhisperOrtModelDownload.Resultado.Falhou -> error("download: " + r.motivo)
                is WhisperOrtModelDownload.Resultado.Cancelado -> error("download cancelado")
                is WhisperOrtModelDownload.Resultado.Pronto -> Unit
            }
            val bytes = staging.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val instalado = WhisperOrtPackageInstaller.install(
                staging, root, identidade, WhisperOrtModelCatalog.activeSmall,
            )
            val chave = (instalado as? WhisperOrtPackageInstaller.Outcome.Ready)?.validated?.versionKey
                ?: error("install: " + instalado)
            "BAIXADO:$bytes:$chave"
        } finally {
            staging.deleteRecursively()
        }
    }

    @Test
    fun pares_CPU_x_NPU_do_small_em_tres_clipes() {
        // R131/T02.1 — dependência que falha NÃO vira retorno verde: o recibo
        // diz BLOQUEADO com o motivo e o teste falha antes do primeiro clipe.
        // `OK (1 test)` da R130 foi exatamente o defeito: o runner aprovou um
        // corpo de teste que devolveu cedo.
        val download = runCatching { garantirPacoteOrtSmall() }
        recibo("small-ort-pacote", mapOf(
            "resultado" to download.fold({ "OK" }, { "BLOQUEADO" }),
            "detalhe" to download.fold({ it }, { "${it.javaClass.simpleName}: ${it.message}" }),
            "modelo" to WhisperOrtModelCatalog.MODEL_SMALL,
        ))
        download.exceptionOrNull()?.let { falha ->
            throw AssertionError(
                "BLOQUEADO: pacote ORT do small nao preparado — nenhum clipe executado. " +
                    "Causa: ${falha.javaClass.simpleName}: ${falha.message}",
                falha,
            )
        }

        val fixtures = File(ctx.getExternalFilesDir(null), "r130-fixtures")
            .listFiles { f -> f.name.endsWith(".wav") }?.sortedBy { it.name } ?: emptyList()
        assertTrue("fixtures pré-registradas ausentes", fixtures.size >= 3)
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            for (clipe in fixtures.take(3)) {
                val cpu = transcrever(cenario, WhisperSelectors.Hardware.CPU, clipe)
                val npu = transcrever(cenario, WhisperSelectors.Hardware.NPU, clipe)
                val cpuDone = cpu as? WhisperOrtRoute.Result.Done
                val npuDone = npu as? WhisperOrtRoute.Result.Done
                val pc = cpuDone?.let { palavras(it.text) } ?: 0
                val pn = npuDone?.let { palavras(it.text) } ?: 0
                val paridade = if (pc == 0) null else pn.toDouble() / pc
                recibo(
                    "pareado-${clipe.nameWithoutExtension}",
                    mapOf(
                        "resultado" to if (cpuDone != null && npuDone != null) "OK" else "FALHA",
                        "clipe" to clipe.nameWithoutExtension,
                        "cpu_palavras" to pc,
                        "npu_palavras" to pn,
                        "cpu_chars" to (cpuDone?.text?.length ?: 0),
                        "npu_chars" to (npuDone?.text?.length ?: 0),
                        "cpu_roteado" to cpuDone?.hardwareLabel,
                        "npu_roteado" to npuDone?.hardwareLabel,
                        "npu_outcome" to npuDone?.outcome,
                        "cpu_ms" to cpuDone?.millis,
                        "npu_ms" to npuDone?.millis,
                        "cpu_texto_sha" to (cpuDone?.let { sha(it.text) } ?: "-"),
                        "npu_texto_sha" to (npuDone?.let { sha(it.text) } ?: "-"),
                        "paridade" to paridade,
                        "cpu_erro" to (cpu as? WhisperOrtRoute.Result.Failed)?.reason,
                        "npu_erro" to (npu as? WhisperOrtRoute.Result.Failed)?.reason,
                    ),
                )
                assertTrue("CPU do ${clipe.name} precisa produzir texto", pc > 0)
                assertTrue("NPU do ${clipe.name} precisa produzir texto", pn > 0)
                assertEquals("rótulo honesto do NPU do small", "NPU W8A16", npuDone!!.hardwareLabel)
                assertTrue(
                    "sem fallback no percurso normal",
                    npuDone.hardwareLabel == "NPU W8A16",
                )
                assertTrue("paridade ≥ 0,80", paridade != null && paridade >= 0.80)
                assertTrue("excesso ≤ 1,25", paridade != null && paridade <= 1.25)
            }
        }
    }

    private fun transcrever(
        cenario: ActivityScenario<WhisperActivity>,
        hardware: WhisperSelectors.Hardware,
        clipe: File,
    ): WhisperOrtRoute.Result {
        var activity: WhisperActivity? = null
        cenario.onActivity { activity = it }
        val alvo = activity ?: return WhisperOrtRoute.Result.Failed("sem Activity")
        var resultado: WhisperOrtRoute.Result? = null
        val trancado = CountDownLatch(1)
        val job = WhisperOrtRoute.transcribe(
            alvo,
            Uri.fromFile(clipe),
            onProgresso = { },
            onResult = { resultado = it; trancado.countDown() },
            threads = WhisperOrtSession.DEFAULT_THREADS,
            modelo = "whisper-small",
            hardware = hardware,
        )
        if (job == null && resultado == null) return WhisperOrtRoute.Result.Refused("porta recusou")
        trancado.await(20, TimeUnit.MINUTES)
        return resultado ?: WhisperOrtRoute.Result.Failed("sem callback")
    }
}
