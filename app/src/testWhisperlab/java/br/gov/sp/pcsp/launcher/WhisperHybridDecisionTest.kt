package br.gov.sp.pcsp.launcher

import org.junit.Assert.*
import org.junit.Test

/**
 * O1-R1 B3 (DEF-ORT-003) — RED: HYBRID em modelo menor nunca vira CPU
 * sozinho; recusa explícita com escolha CPU/NPU.
 */
class WhisperHybridDecisionTest {

    private val executaveis = WhisperNpuModelos.EXECUTAVEIS

    @Test
    fun turboComHybridContinuaValido() {
        val saida = WhisperHybridDecision.resolver(
            modeloEfetivo = WhisperSelectors.MODELO_TURBO,
            salvo = WhisperSelectors.Hardware.HYBRID,
            admitted = true,
            turboVerificado = 3,
            floatPronto = false,
        )
        val efetivo = saida as WhisperHybridDecision.Saida.Efetivo
        assertEquals(WhisperSelectors.Hardware.HYBRID, efetivo.hardware)
    }

    @Test
    fun tinyComHybridRecusaComCpuENpuQuandoPacotePronto() {
        val saida = WhisperHybridDecision.resolver(
            modeloEfetivo = "whisper-tiny",
            salvo = WhisperSelectors.Hardware.HYBRID,
            admitted = true,
            turboVerificado = 3,
            floatPronto = true,
            executaveis = executaveis,
        )
        val recusa = saida as WhisperHybridDecision.Saida.Recusa
        assertTrue(recusa.opcoes.contains(WhisperSelectors.Hardware.CPU))
        assertTrue(recusa.opcoes.contains(WhisperSelectors.Hardware.NPU))
        assertTrue(recusa.mensagem.contains("whisper-tiny"))
        assertFalse(recusa.mensagem.contains("CPU sozinho", ignoreCase = true))
    }

    @Test
    fun tinyComHybridRecusaSohCpuSemPacote() {
        val saida = WhisperHybridDecision.resolver(
            modeloEfetivo = "whisper-tiny",
            salvo = WhisperSelectors.Hardware.HYBRID,
            admitted = true,
            turboVerificado = 3,
            floatPronto = false,
            executaveis = executaveis,
        )
        val recusa = saida as WhisperHybridDecision.Saida.Recusa
        assertEquals(listOf(WhisperSelectors.Hardware.CPU), recusa.opcoes)
    }

    @Test
    fun tinyComNpuSemPacoteMantemCpuAtualENomeado() {
        val saida = WhisperHybridDecision.resolver(
            modeloEfetivo = "whisper-tiny",
            salvo = WhisperSelectors.Hardware.NPU,
            admitted = true,
            turboVerificado = 3,
            floatPronto = false,
            executaveis = executaveis,
        )
        val efetivo = saida as WhisperHybridDecision.Saida.Efetivo
        assertEquals(WhisperSelectors.Hardware.CPU, efetivo.hardware)
    }

    @Test
    fun cpuInalteradoNosMenores() {
        for (modelo in listOf("whisper-tiny", "whisper-base", "whisper-small")) {
            val saida = WhisperHybridDecision.resolver(
                modeloEfetivo = modelo,
                salvo = WhisperSelectors.Hardware.CPU,
                admitted = true,
                turboVerificado = 3,
                floatPronto = true,
                executaveis = executaveis,
            )
            assertEquals(WhisperSelectors.Hardware.CPU, (saida as WhisperHybridDecision.Saida.Efetivo).hardware)
        }
    }

    @Test
    fun mensagemDeRecusaNomeiaModelo() {
        val saida = WhisperHybridDecision.resolver(
            modeloEfetivo = "whisper-base",
            salvo = WhisperSelectors.Hardware.HYBRID,
            admitted = true,
            turboVerificado = 3,
            floatPronto = true,
            executaveis = executaveis,
        )
        val recusa = saida as WhisperHybridDecision.Saida.Recusa
        assertTrue(recusa.mensagem.contains("NPU→CPU não existe para whisper-base"))
    }
}
