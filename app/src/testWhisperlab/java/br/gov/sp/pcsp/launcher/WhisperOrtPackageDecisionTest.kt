package br.gov.sp.pcsp.launcher

import org.junit.Assert.*
import org.junit.Test

/**
 * O1-R1 B2 (DEF-ORT-001) — RED: decisão única Pronto/instalado-inativo/
 * ausente/inválido → ação, usada por arquivo, branco e vermelho.
 */
class WhisperOrtPackageDecisionTest {

    @Test
    fun prontoVaiDireto() {
        val acao = WhisperOrtPackageDecision.decidir(
            WhisperOrtPackageFlow.Estado.Pronto("abc123"),
            temVersaoInstalada = false,
        )
        assertEquals(WhisperOrtPackageDecision.Acao.Pronto, acao)
    }

    @Test
    fun ausenteComVersaoInstaladaOfereceAtivar() {
        val acao = WhisperOrtPackageDecision.decidir(
            WhisperOrtPackageFlow.Estado.Ausente("pacote ORT nao instalado em /x"),
            temVersaoInstalada = true,
        )
        assertEquals(WhisperOrtPackageDecision.Acao.Ativar, acao)
    }

    @Test
    fun ausenteSemVersaoInstaladaOfereceBaixar() {
        val acao = WhisperOrtPackageDecision.decidir(
            WhisperOrtPackageFlow.Estado.Ausente("pacote ORT nao instalado em /x"),
            temVersaoInstalada = false,
        )
        assertEquals(WhisperOrtPackageDecision.Acao.Baixar, acao)
    }

    @Test
    fun invalidoComVersaoInstaladaOfereceAtivar() {
        val motivo = "IDENTIDADE: versao ativa e ort/whisper-tiny/..., pedido ort/whisper-base/..."
        val acao = WhisperOrtPackageDecision.decidir(
            WhisperOrtPackageFlow.Estado.Invalido(motivo),
            temVersaoInstalada = true,
        )
        assertEquals(WhisperOrtPackageDecision.Acao.Ativar, acao)
    }

    @Test
    fun invalidoSemVersaoInstaladaBloqueiaComMotivoNomeado() {
        val motivo = "IDENTIDADE: versao ativa e ort/whisper-tiny/..., pedido ort/whisper-base/..."
        val acao = WhisperOrtPackageDecision.decidir(
            WhisperOrtPackageFlow.Estado.Invalido(motivo),
            temVersaoInstalada = false,
        )
        val bloqueada = acao as WhisperOrtPackageDecision.Acao.Bloquear
        assertTrue(bloqueada.motivo.contains("IDENTIDADE"))
    }

    @Test
    fun modeloNaoSuportadoBloqueiaComDetalhe() {
        val acao = WhisperOrtPackageDecision.decidir(
            WhisperOrtPackageFlow.Estado.ModeloNaoSuportado("tiny", "sem export ORT"),
            temVersaoInstalada = false,
        )
        val bloqueada = acao as WhisperOrtPackageDecision.Acao.Bloquear
        assertTrue(bloqueada.motivo.isNotBlank())
    }

    @Test
    fun prontoComVersaoInstaladaContinuaPronto() {
        val acao = WhisperOrtPackageDecision.decidir(
            WhisperOrtPackageFlow.Estado.Pronto("v"),
            temVersaoInstalada = true,
        )
        assertEquals(WhisperOrtPackageDecision.Acao.Pronto, acao)
    }
}
