package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O1-R4 — RED/GREEN do cartão de hardware do ao vivo (`DEF-ORT-009`).
 *
 * Provado no aparelho (K1 em vermelho, `base` + NPU): o motor registrou 9
 * trechos em `htp`, mas o cartão saiu `Hardware: indisponível`. A
 * instrumentação do lab mostrou as DUAS falhas no mesmo ponto:
 *
 * 1. `liveRotasEfetivas` era um `Set` na Activity → `rotas_n = 1` e o composto
 *    `NPU (HTP FP16) · 1 trecho` (a contagem real era 9);
 * 2. `mostrarResumo` re-normalizava o composto com `hardwareDe`, que não
 *    conhece o sufixo `· N trechos` → `indisponível`.
 *
 * Estes testes exercitam o CAMINHO DE VERDADE (acumulador + composição +
 * resolução do cartão), não `comporHardware` com lista pronta — a vacina
 * permanente contra a regressão que passou pelos testes da O1-R3.
 */
class LiveRotasAcumuladorO1R4Test {

    private val modeloBase = "whisper-base"
    private val modeloTiny = "whisper-tiny"
    private val modeloSmall = "whisper-small"

    /** Caminho real do cartão: acumula, compõe e resolve o que a UI exibe. */
    private fun cartaoDe(rotas: List<String>, modelo: String?): String {
        val acumulador = LiveRotasAcumulador()
        for (r in rotas) acumulador.registrar(r)
        val composto = WhisperResumo.comporHardware(acumulador.rotas(), modelo, null)
        return WhisperResumo.hardwareDoCartao(composto, null)
    }

    // ------------------------------------------------- B3.1 contagem real

    @Test
    fun `b3 cartao conta trechos por rota com a ordem da rota dominante`() {
        assertEquals(
            "NPU (HTP FP16) · 2 trechos + CPU · 1 trecho",
            cartaoDe(listOf("htp", "htp", "cpu"), modeloBase),
        )
    }

    @Test
    fun `b3 contagem sobrevive a dezenas de trechos`() {
        val rotas = List(32) { "htp" } + listOf("cpu")
        assertEquals(
            "NPU (HTP FP16) · 32 trechos + CPU · 1 trecho",
            cartaoDe(rotas, modeloBase),
        )
    }

    @Test
    fun `b3 rota dominante vem primeiro e empate preserva a primeira aparicao`() {
        // `cpu` aparece primeiro, mas `htp` domina: a ordem é pela contagem.
        assertEquals(
            "NPU (HTP FP16) · 2 trechos + CPU · 1 trecho",
            cartaoDe(listOf("cpu", "htp", "htp"), modeloBase),
        )
        // Empate: ordem de primeira aparição.
        assertEquals(
            "CPU · 1 trecho + NPU (HTP FP16) · 1 trecho",
            cartaoDe(listOf("cpu", "htp"), modeloBase),
        )
    }

    @Test
    fun `b3 modelo small usa o rotulo W8A16 e mantem a contagem`() {
        assertEquals(
            "NPU (HTP W8A16) · 3 trechos",
            cartaoDe(listOf("htp", "htp", "htp"), modeloSmall),
        )
    }

    @Test
    fun `b3 modelo tiny usa FP16`() {
        assertEquals(
            "NPU (HTP FP16) · 1 trecho",
            cartaoDe(listOf("htp"), modeloTiny),
        )
    }

    @Test
    fun `b3 fallback de rota aparece com a contagem`() {
        assertEquals(
            "NPU (HTP FP16) · 4 trechos + NPU→CPU · 1 trecho",
            cartaoDe(List(4) { "htp" } + listOf("htp-cpu"), modeloBase),
        )
    }

    // ------------------------------------------------- B3.2 negativos

    @Test
    fun `b3 sem registro o cartao e indisponivel`() {
        assertEquals("indisponível", cartaoDe(emptyList(), modeloBase))
    }

    @Test
    fun `b3 rota em branco nao entra no acumulador`() {
        val acumulador = LiveRotasAcumulador()
        acumulador.registrar("htp")
        acumulador.registrar("  ")
        acumulador.registrar("")
        assertEquals(listOf("htp"), acumulador.rotas())
        assertEquals(1, acumulador.total())
    }

    @Test
    fun `b3 limpar comeca um job novo`() {
        val acumulador = LiveRotasAcumulador()
        acumulador.registrar("htp")
        acumulador.limpar()
        acumulador.registrar("cpu")
        assertEquals(listOf("cpu"), acumulador.rotas())
    }

    @Test
    fun `b3 rotulos WCPP continuam identicos sem composicao`() {
        assertEquals("CPU", WhisperResumo.hardwareDoCartao(null, "CPU"))
        assertEquals("CPU (6 threads)", WhisperResumo.hardwareDoCartao(null, "CPU (6 threads)"))
        assertEquals("GPU (Vulkan)", WhisperResumo.hardwareDoCartao(null, "GPU+Vulkan"))
        assertEquals("GPU (OpenCL)", WhisperResumo.hardwareDoCartao(null, "GPU+OpenCL"))
        assertEquals("indisponível", WhisperResumo.hardwareDoCartao(null, null))
        // "pedido" não é efetivo: continua indisponível no cartão.
        assertEquals(
            "indisponível",
            WhisperResumo.hardwareDoCartao(null, "Onnx RT / NPU (pedido)"),
        )
    }

    @Test
    fun `b3 composto com rotulo desconhecido nao e ecoado`() {
        assertEquals("indisponível", WhisperResumo.hardwareDoCartao("Turbo Mágico · 3 trechos", null))
        assertEquals("indisponível", WhisperResumo.hardwareDoCartao("foo + CPU · 1 trecho", null))
    }

    @Test
    fun `b3 cartao nao perde o composto ao renormalizar`() {
        val composto = WhisperResumo.comporHardware(
            List(9) { "htp" },
            modeloBase,
            null,
        )
        assertTrue("composto base: $composto", composto.contains("· 9 trechos"))
        assertEquals(composto, WhisperResumo.hardwareDoCartao(composto, null))
    }
}
