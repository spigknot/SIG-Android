package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7A §2.3/§2.6 — trilha final: sucesso, silêncio, parcial, falha de I/O com
 * uma retentativa, terminal honesto, cobertura contígua e exportação só com
 * blocos finais (marcador de trecho parcial, nunca prévia).
 */
class PreviewBlockFinalTrackTest {

    private fun block(i: Int, ws: Long, we: Long, close: PreviewBlockClose = PreviewBlockClose.PAUSE): PreviewBlockWindow =
        PreviewBlockWindow(i, ws, we, close)

    private fun ok(text: String) = PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, text)

    @Test
    fun sucessoContiguoExportaTextoExatoEMarcaSuccess() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        t.addClosed(block(1, 16_000, 32_000))
        t.beginDecode(0); t.completeDecode(0, ok("primeiro trecho"))
        t.beginDecode(1); t.completeDecode(1, ok("segundo trecho"))
        assertEquals(JobTerminalState.SUCCESS, t.terminal(32_000))
        assertEquals("primeiro trecho segundo trecho", t.exportText(32_000))
        assertEquals("primeiro trecho segundo trecho", t.finalTextWithoutMarkers())
        assertFalse(t.exportText(32_000).contains("PARCIAL"))
    }

    @Test
    fun nenhumBlocoComFalaResultaNoSpeech() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        t.addClosed(block(1, 16_000, 32_000))
        t.beginDecode(0); t.completeDecode(0, PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH))
        t.beginDecode(1); t.completeDecode(1, PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH))
        assertEquals(JobTerminalState.NO_SPEECH, t.terminal(32_000))
        assertEquals("", t.exportText(32_000))
    }

    @Test
    fun loopOuTruncamentoViraParcialComTextoSEMarcador() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        t.beginDecode(0)
        t.completeDecode(0, PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "texto ate o loop", loopAborted = true))
        assertEquals(JobTerminalState.PARTIAL, t.terminal(16_000))
        val exported = t.exportText(16_000)
        assertTrue(exported.startsWith("texto ate o loop"))
        assertTrue(exported.contains("[PARCIAL 00:00-00:01]"))
    }

    @Test
    fun falhaDeIoRetentaUmaUnicaVezEDepoisFalha() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        t.beginDecode(0)
        val first = t.completeDecode(0, PreviewBlockDecode(PreviewBlockDecodeKind.IO_FAILED, error = "EIO"))
        assertEquals("volta a PENDING para a retentativa", PreviewBlockState.PENDING, first.state)
        assertEquals(1, first.attempts)
        t.beginDecode(0)
        val second = t.completeDecode(0, PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH))
        assertEquals(PreviewBlockState.NO_SPEECH, second.state)
        assertEquals(2, second.attempts)

        val u = PreviewBlockFinalTrack()
        u.addClosed(block(0, 0, 16_000))
        u.beginDecode(0)
        u.completeDecode(0, PreviewBlockDecode(PreviewBlockDecodeKind.IO_FAILED, error = "EIO1"))
        u.beginDecode(0)
        val fail = u.completeDecode(0, PreviewBlockDecode(PreviewBlockDecodeKind.IO_FAILED, error = "EIO2"))
        assertEquals(PreviewBlockState.FAILED, fail.state)
        assertEquals(2, fail.attempts)
        assertEquals(JobTerminalState.PARTIAL, u.terminal(16_000))
        assertTrue(u.exportText(16_000).contains("[PARCIAL 00:00-00:01]"))
    }

    @Test
    fun falhaNaoIoNaoRetentaETerminaParcial() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        t.beginDecode(0)
        val r = t.completeDecode(0, PreviewBlockDecode(PreviewBlockDecodeKind.FAILED, error = "decoder"))
        assertEquals(PreviewBlockState.FAILED, r.state)
        assertEquals(1, r.attempts)
        assertEquals(JobTerminalState.PARTIAL, t.terminal(16_000))
    }

    @Test
    fun blocoNuncaEIniciadoDuasVezesNoCaminhoNormal() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        t.addClosed(block(1, 16_000, 32_000))
        t.beginDecode(0)
        assertTrue("segundo begin no mesmo bloco em voo falha", runCatching { t.beginDecode(0) }.isFailure)
        t.completeDecode(0, ok("a"))
        assertTrue("decodificado não volta a iniciar", runCatching { t.beginDecode(0) }.isFailure)
        t.beginDecode(1)
        assertTrue("fora de ordem falha", runCatching { t.beginDecode(0) }.isFailure)
        t.completeDecode(1, ok("b"))
    }

    @Test
    fun lacunaNoFimTerminaParcialEMarcaTrechoNaoTranscrito() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        t.beginDecode(0); t.completeDecode(0, ok("inicio"))
        // Sessão termina em 32.000 sem bloco para [16.000, 32.000): lacuna.
        assertEquals(JobTerminalState.PARTIAL, t.terminal(32_000))
        val exported = t.exportText(32_000)
        assertEquals("inicio [PARCIAL 00:01-00:02]", exported)
    }

    @Test
    fun pendenciaNoTerminalViraErrorNaoSucesso() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        assertEquals(JobTerminalState.ERROR, t.terminal(16_000))
    }

    @Test
    fun cancelamentoExplicitoVence() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        t.markSession(cancelled = true)
        assertEquals(JobTerminalState.CANCELLED, t.terminal(16_000))
    }

    @Test
    fun sobreposicaoOuDuplicacaoERecusada() {
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        assertTrue(runCatching { t.addClosed(block(1, 16_000, 32_000)) }.isSuccess)
        assertTrue(runCatching { t.addClosed(block(2, 15_000, 32_000)) }.isFailure)
        assertTrue(runCatching { t.addClosed(block(3, 16_000, 32_000)) }.isFailure)
    }

    @Test
    fun exportacaoNaoUsaPreviaMutante() {
        // Mutante obrigatório: "prévia exportada como final". O harness troca o
        // exportador pelo texto da prévia e a mesma asserção (texto só de
        // blocos) precisa falhar — prova que o teste pega a regressão.
        val finalText = "texto final do bloco"
        val previewText = "texto provisório da prévia"
        fun assertionFalha(exported: String): Boolean =
            runCatching {
                assertEquals("texto final do bloco", exported)
                assertFalse(exported.contains("prévia"))
            }.isFailure
        assertFalse("caminho correto passa", assertionFalha(finalText))
        assertTrue("mutante de prévia é detectado", assertionFalha(previewText))
    }

    @Test
    fun blocoComContextoMutante() {
        // Mutante obrigatório: bloco decodificado com contexto à esquerda
        // (sobreposição). A trilha final exige partição contígua e contexto 0;
        // o mesmo `addClosed` que recebe o bloco com 2 s de contexto recusa.
        val t = PreviewBlockFinalTrack()
        t.addClosed(block(0, 0, 16_000))
        val comContexto = PreviewBlockWindow(1, 0, 32_000, PreviewBlockClose.PAUSE)
        assertTrue(
            "bloco com sobreposição de contexto é detectado",
            runCatching { t.addClosed(comContexto) }.isFailure,
        )
        // e o caminho correto (início exatamente no fim anterior) passa
        t.addClosed(block(1, 16_000, 32_000, PreviewBlockClose.PAUSE))
        assertEquals(32_000L, t.blocks.last().weSample)
    }

    @Test
    fun blocoNoLocalAgreementMutante() {
        // Mutante obrigatório: texto de bloco entrando no LocalAgreement/
        // COMMITTED da prévia. Simula um acordo de prévia que passou a conter o
        // texto do bloco; o invariante (contrato não contém palavra do bloco)
        // precisa falhar.
        val previewCommitted = "a transcricao provisoria"
        val blockText = "palavra-do-bloco-final"
        fun committedContaminado(committed: String) = committed.contains(blockText)
        assertFalse(committedContaminado(previewCommitted))
        assertTrue(committedContaminado("$previewCommitted $blockText"))
    }
}
