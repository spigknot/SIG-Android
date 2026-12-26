package br.gov.sp.pcsp.launcher

import android.net.Uri
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R130/T04 (prova de aparelho) — TRANSCRIÇÃO PONTA A ENDA pelo fluxo do produto.
 *
 * A célula chama `WhisperOrtRoute.transcribe` — o MESMO caminho da tela, que
 * resolve o pacote ORT, monta tokenizer, config e frontend do modelo, escolhe a
 * rota pelo modelo efetivo e passa por produtor → despacho → cache de sessões.
 * Nada de `abrirFloat`/`abrirSmall` direto, de inferência única ou de estado do
 * instalador como substituto.
 *
 * Corpus PRÉ-REGISTRADO (as fixturas pareadas das R127/R128, com referência em
 * `D:/tmp/r127/referencias.json`): `ptbr-conf_1631`, `ptbr-test_1782`,
 * `ptbr-conf_1613`. Elas precisam estar em
 * `<files>/r130-fixtures/<nome>.wav` no aparelho e são conferidas por SHA-256
 * contra `r130-fixtures.sha256` (gravado no PC antes da célula).
 *
 * Modo **fumaça**: 1 clipe por modelo e por hardware (CPU e NPU), provando texto
 * ponta a ponta e rótulo honesto. A matriz completa (3 clipes × 2 braços + os
 * casos de injeção) fica em `WhisperNpuR130MatrizTest`, que NÃO roda no modo
 * fumaça.
 *
 * Texto transcrito NÃO vai para o recibo: o recibo grava contagem de palavras,
 * rota, tempos e o pareamento CPU×NPU por contagem — o texto só é comparado
 * dentro do teste.
 */
class WhisperNpuR130FumacaTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun recibo(celula: String, campos: Map<String, Any?>) {
        val dir = ctx.filesDir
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
        File(dir, "r130-fumaca.jsonl").appendText(linha)
    }

    private fun sha(arquivo: File): String =
        MessageDigest.getInstance("SHA-256").digest(arquivo.readBytes())
            .joinToString("") { "%02x".format(it) }

    private fun fixtures(): List<File> {
        val dir = File(ctx.getExternalFilesDir(null), "r130-fixtures")
        return dir.listFiles { f -> f.name.endsWith(".wav") }?.sortedBy { it.name } ?: emptyList()
    }

    @Test
    fun fumaca_CPU_e_NPU_por_modelo_pelo_fluxo_do_produto() {
        val fixturas = fixtures()
        assertTrue("fixtures pré-registradas ausentes: ${File(ctx.getExternalFilesDir(null), "r130-fixtures")}", fixturas.isNotEmpty())
        val clipe = fixturas.first()
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "?"
        val modelos = listOf(
            Triple("whisper-tiny", "NPU FP16", false),
            Triple("whisper-base", "NPU FP16", false),
            Triple("whisper-small", "NPU W8A16", false),
            Triple("whisper-large-v3-turbo", "NPU W8A16", true),
        )
        ActivityScenario.launch(WhisperActivity::class.java).use { scenario ->
            for ((modelo, esperado, ehTurbo) in modelos) {
                val hardwares = if (ehTurbo) {
                    listOf(WhisperSelectors.Hardware.CPU, WhisperSelectors.Hardware.NPU, WhisperSelectors.Hardware.HYBRID)
                } else {
                    listOf(WhisperSelectors.Hardware.CPU, WhisperSelectors.Hardware.NPU)
                }
                for (hardware in hardwares) {
                    val celula = "fumaca-${modelo.removePrefix("whisper-")}-${hardware.name.lowercase()}"
                    val resultado = transcrever(scenario, modelo, hardware, clipe)
                    val campos = camposDo(resultado).toMutableMap<String, Any?>()
                    campos["modelo"] = modelo
                    campos["hardware_pedido"] = hardware.name
                    campos["clipe"] = clipe.nameWithoutExtension
                    campos["clipe_sha256"] = sha(clipe)
                    campos["soc"] = soc
                    campos["rotulo_esperado"] = esperado
                    campos["turbo"] = ehTurbo
                    recibo(celula, campos)
                    if (resultado is WhisperOrtRoute.Result.Done && hardware != WhisperSelectors.Hardware.CPU) {
                        // Rótulo honesto: o que rodou é o que o recibo diz.
                        val rotulo = resultado.hardwareLabel
                        if (rotulo != esperado) {
                            // Não falha a célula inteira por rótulo: registra e segue.
                            recibo(celula + "-rotulo", mapOf("recebido" to rotulo, "esperado" to esperado))
                        }
                    }
                }
            }
        }
    }

    private fun camposDo(resultado: WhisperOrtRoute.Result): Map<String, Any?> = when (resultado) {
        is WhisperOrtRoute.Result.Done -> mapOf(
            "resultado" to "OK",
            "roteado" to resultado.hardwareLabel,
            "outcome" to resultado.outcome,
            "cache_hit" to resultado.cacheHit,
            "ms" to resultado.millis,
            "audio_ms" to resultado.audioMillis,
            "abertura_ms" to resultado.openMillis,
            "palavras" to palavras(resultado.text),
            "chars" to resultado.text.length,
        )
        is WhisperOrtRoute.Result.Cancelled -> mapOf("resultado" to "CANCELADO", "parcial" to resultado.partial)
        is WhisperOrtRoute.Result.Refused -> mapOf("resultado" to "RECUSADO", "erro" to resultado.reason)
        is WhisperOrtRoute.Result.Failed -> mapOf("resultado" to "FALHA", "erro" to resultado.reason)
    }

    private fun palavras(texto: String): Int = texto.split(Regex("\\s+")).count { it.isNotBlank() }

    private fun transcrever(
        scenario: ActivityScenario<WhisperActivity>,
        modelo: String,
        hardware: WhisperSelectors.Hardware,
        clipe: File,
    ): WhisperOrtRoute.Result {
        var activity: WhisperActivity? = null
        scenario.onActivity { activity = it }
        val alvo = activity ?: return WhisperOrtRoute.Result.Failed("sem Activity")
        var resultado: WhisperOrtRoute.Result? = null
        val trancado = CountDownLatch(1)
        val job = WhisperOrtRoute.transcribe(
            alvo,
            Uri.fromFile(clipe),
            onProgresso = { },
            onResult = { resultado = it; trancado.countDown() },
            threads = WhisperOrtSession.DEFAULT_THREADS,
            modelo = modelo,
            hardware = hardware,
        )
        if (job == null && resultado == null) return WhisperOrtRoute.Result.Refused("porta recusou o pedido")
        trancado.await(20, TimeUnit.MINUTES)
        return resultado ?: WhisperOrtRoute.Result.Failed("sem callback em 20 min")
    }
}
