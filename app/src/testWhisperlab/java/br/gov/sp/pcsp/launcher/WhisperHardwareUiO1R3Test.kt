package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * O1-R3 — RED/GREEN dos resíduos da O1-R1 na UI (B3).
 *
 * 1. `ortHardware()` (rótulo e menu da tela): com `HYBRID` salvo e modelo
 *    MENOR, o rótulo mostrava `CPU` — a escolha do usuário sumia sem aviso
 *    (o `NPU→CPU` "virava" CPU). O estado real é "indisponível para o modelo":
 *    `NPU→CPU (indisponível para <modelo>)`. [WhisperHybridDecision] é a única
 *    fonte: o rótulo é derivado da MESMA decisão do despacho.
 * 2. Composição do hardware no cartão: ordem pela ROTA DOMINANTE com contagem
 *    de trechos (`NPU (HTP FP16) · 32 trechos + CPU · 1 trecho`), sem esconder
 *    fallback. Os rótulos WCPP (incluindo `GPU (QNN enc) + CPU (dec)`)
 *    continuam idênticos.
 */
class WhisperHardwareUiO1R3Test {

    private fun rotulo(modelo: String?, salvo: WhisperSelectors.Hardware?, floatPronto: Boolean = true) =
        WhisperHybridDecision.rotuloTela(
            modeloEfetivo = modelo,
            salvo = salvo,
            admitted = true,
            turboVerificado = 3,
            floatPronto = floatPronto,
        )

    // ------------------------------------------------------------------ B3.1

    @Test
    fun `b3 hybrid com modelo menor mostra o estado real e nao CPU`() {
        assertEquals(
            "NPU→CPU (indisponível para whisper-tiny)",
            rotulo("whisper-tiny", WhisperSelectors.Hardware.HYBRID),
        )
        assertEquals(
            "NPU→CPU (indisponível para whisper-base)",
            rotulo("whisper-base", WhisperSelectors.Hardware.HYBRID),
        )
        assertEquals(
            "NPU→CPU (indisponível para whisper-small)",
            rotulo("whisper-small", WhisperSelectors.Hardware.HYBRID),
        )
    }

    @Test
    fun `b3 hybrid com o turbo continua sendo NPU para CPU`() {
        assertEquals(
            "NPU→CPU",
            rotulo(WhisperSelectors.MODELO_TURBO, WhisperSelectors.Hardware.HYBRID),
        )
    }

    @Test
    fun `b3 escolhas validas continuam com o rotulo de sempre`() {
        assertEquals("CPU", rotulo("whisper-tiny", WhisperSelectors.Hardware.CPU))
        assertEquals("NPU", rotulo("whisper-tiny", WhisperSelectors.Hardware.NPU))
        assertEquals("NPU", rotulo(WhisperSelectors.MODELO_TURBO, WhisperSelectors.Hardware.NPU))
    }

    @Test
    fun `b3 smaller sem pacote float continua recusando o hybrid`() {
        // O estado inválido do HYBRID não depende do pacote estar pronto: o
        // que muda é a lista de opções do diálogo, não o diagnóstico.
        assertEquals(
            "NPU→CPU (indisponível para whisper-tiny)",
            rotulo("whisper-tiny", WhisperSelectors.Hardware.HYBRID, floatPronto = false),
        )
    }

    // ------------------------------------------------------------------ B3.2

    @Test
    fun `b3 composicao ordena pela rota dominante e conta trechos`() {
        assertEquals(
            "NPU (HTP FP16) · 2 trechos + CPU · 1 trecho",
            WhisperResumo.comporHardware(listOf("htp", "cpu", "htp"), "whisper-tiny", null),
        )
    }

    @Test
    fun `b3 composicao usa singular em um trecho`() {
        assertEquals(
            "CPU · 1 trecho",
            WhisperResumo.comporHardware(listOf("cpu"), "whisper-base", null),
        )
    }

    @Test
    fun `b3 composicao de fallback unico nao some do cartao`() {
        val composto = WhisperResumo.comporHardware(listOf("htp", "cpu"), "whisper-tiny", null)
        assertEquals("NPU (HTP FP16) · 1 trecho + CPU · 1 trecho", composto)
    }

    @Test
    fun `b3 empate de contagem mantem ordem estavel de aparicao`() {
        assertEquals(
            "CPU · 1 trecho + NPU (HTP FP16) · 1 trecho",
            WhisperResumo.comporHardware(listOf("cpu", "htp"), "whisper-tiny", null),
        )
    }

    @Test
    fun `b3 pedido continua como complemento do efetivo`() {
        assertEquals(
            "NPU (HTP FP16) · 1 trecho + CPU · 1 trecho (pedido NPU)",
            WhisperResumo.comporHardware(listOf("htp", "cpu"), "whisper-tiny", "NPU"),
        )
    }

    @Test
    fun `b3 rotulos wcpp continuam iguais`() {
        assertEquals("GPU (QNN enc) + CPU (dec)", WhisperResumo.hardwareDe("GPU (QNN enc) + CPU (dec)"))
        assertEquals("GPU (Vulkan)", WhisperResumo.hardwareDe("GPU+Vulkan"))
        assertEquals("GPU (OpenCL)", WhisperResumo.hardwareDe("GPU+OpenCL"))
        assertEquals("indisponível", WhisperResumo.comporHardware(emptyList(), "whisper-base", null))
    }
}
