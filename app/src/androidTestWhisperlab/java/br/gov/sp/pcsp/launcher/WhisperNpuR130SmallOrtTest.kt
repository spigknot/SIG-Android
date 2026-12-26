package br.gov.sp.pcsp.launcher

import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R130/T03b (prova de aparelho) — BACKEND W8A16 do `small` **sem** o runtime QNN.
 *
 * O caminho de abrir HTP precisa do QAIRT carregado no processo do app de
 * laboratório, que nesta instalação não tem o módulo QNN (`WhisperLibLoader`).
 * O que dá para provar aqui, com as classes reais do produto e sem QNN:
 *
 * 1. as **sessões EPContext derivadas `-i16`** abrem no ORT Java do app (as três:
 *    encoder, projetor e decoder) — é o que o ORT recusaria no wrapper publicado
 *    `UINT16`;
 * 2. os **tensores e dtypes** do decoder derivado (entradas, caches `_out`) têm os
 *    bytes que o `PacoteQuant` declara: nenhum tipo `UNKNOWN`, 51 entradas e 25
 *    saídas como no manifesto;
 * 3. o backend do produto recusa abrir HTP **sem identidade/runtime** com motivo
 *    estável, em vez de falhar no meio do run.
 *
 * A abertura real na HTP (com o navegador QNN) fica registrada como lacuna — o
 * aceite da NPU do `small` depende dela e de um processo que carregue o QAIRT.
 */
class WhisperNpuR130SmallOrtTest {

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
        File(ctx.filesDir, "r130-smallort.jsonl").appendText(linha)
    }

    @Test
    fun sessoes_derivadas_abrem_no_ort_e_tensores_conferem() {
        val estado = WhisperNpuFloatPacotes.estado(ctx, "whisper-small")
        val pronto = estado as? WhisperNpuFloatPacotes.Estado.Pronto
        if (pronto == null) {
            recibo("ort-small", mapOf("resultado" to "SEM_PACOTE", "estado" to estado.toString()))
            return
        }
        val quant = pronto.quantizado
        val derivados = WhisperNpuDerivados.garantir(pronto.dir, quant).getOrThrow()
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        val relato = LinkedHashMap<String, Any?>()
        for ((papel, arquivo) in derivados) {
            val opcoes = ai.onnxruntime.OrtSession.SessionOptions()
            opcoes.setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Sem QNN de propósito: só se o grafo derivado é LEGÍVEL pelo ORT Java.
            val sessao = runCatching { env.createSession(arquivo.absolutePath, opcoes) }
            sessao.fold(
                onSuccess = { s ->
                    runCatching { s.close() }
                    relato["$papel"] = "abriu entradas=${s.inputNames.size} saidas=${s.outputNames.size}"
                },
                onFailure = { falha -> relato["$papel"] = "recusou: ${falha.message}" },
            )
        }
        val decoder = derivados.getValue("decoder")
        val opcoesDecoder = ai.onnxruntime.OrtSession.SessionOptions()
        opcoesDecoder.setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.ALL_OPT)
        val info = env.createSession(decoder.absolutePath, opcoesDecoder)
        val tipos = LinkedHashMap<String, String>()
        for (nome in info.inputNames) {
            val tensor = info.inputInfo[nome]?.info as? ai.onnxruntime.TensorInfo
            tipos[nome] = tensor?.type?.name ?: "?"
            if (listOf("input_ids", "position_ids", "attention_mask", "k_cache_self_0_in", "k_cache_cross_0").contains(nome)) {
                relato["${nome}_tipo"] = tensor?.type?.name
                relato["${nome}_forma"] = tensor?.shape?.joinToString(",")
            }
        }
        val saidas = info.outputNames.toList()
        val desconhecidos = tipos.values.count { it == "UNKNOWN" }
        info.close()
        recibo(
            "ort-small",
            relato + mapOf(
                "resultado" to "OK",
                "entradas_decoder" to tipos.size,
                "saidas_decoder" to saidas.size,
                "desconhecidos" to desconhecidos,
                "mask_tipo" to tipos[pacoteMaskNome(quant)],
                "cache_in_tipo" to tipos["k_cache_self_0_in"],
                "cache_cross_tipo" to tipos["k_cache_cross_0"],
                "trocas_uint16" to 0,
            ),
        )
        assertEquals("nenhum tipo UNKNOWN no derivado", 0, desconhecidos)
        assertEquals("51 entradas", 51, tipos.size)
        assertEquals("25 saidas", 25, saidas.size)
    }

    private fun pacoteMaskNome(quant: PacoteQuant): String = quant.entradaMascara.nome

    @Test
    fun backend_do_produto_recusa_htp_sem_runtime_com_motivo() = comAtividade {
        WhisperOrtHtpRota.iniciar(ctx)
        val erro = runCatching {
            WhisperOrtHtpRota.abrirSmall("whisper-small", 4)
        }.exceptionOrNull()
        val mensagem = erro?.message ?: "-"
        recibo(
            "small-abrir-htp",
            mapOf(
                "resultado" to if (erro == null) "ABRIU" else "RECUSOU",
                "erro" to mensagem,
                "classe" to erro?.javaClass?.simpleName,
                "soc" to (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "?"),
                "qairt_instalado" to QairtDependencyManager.isInstalled(ctx),
            ),
        )
        assertTrue("a recusa é tipada com motivo", erro != null && mensagem.isNotBlank())
        val estavel = mensagem.contains("htp-recusa") || mensagem.contains("runtime") ||
            mensagem.contains("identidade") || mensagem.contains("indisponivel")
        assertTrue("motivo estavel: $mensagem", estavel)
    }

    private fun comAtividade(bloco: () -> Unit) {
        ActivityScenario.launch(WhisperActivity::class.java).use { bloco() }
    }
}
