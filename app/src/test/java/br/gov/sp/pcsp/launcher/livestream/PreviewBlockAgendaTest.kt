package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7A §2.4 — agenda de um motor: nunca dois decodes ao mesmo tempo; bloco
 * fechado consome a janela da prévia (que é pulada, não enfileirada); métricas
 * de fila e de intervalo sem atualização da tela.
 */
class PreviewBlockAgendaTest {

    @Test
    fun nuncaDoisDecodesSimultaneos() {
        var now = 0L
        val a = PreviewBlockAgenda { now }
        assertTrue(a.beginDecode(PreviewBlockAgenda.OWNER_PREVIEW))
        assertTrue("segundo decode recusado", !a.beginDecode(PreviewBlockAgenda.OWNER_BLOCK))
        assertEquals(1, a.overlapDetected)
        now = 500
        a.endDecode()
        assertEquals(500, a.previewDecodeTotalMs)
        assertFalse(a.isDecoding())
        assertTrue(a.beginDecode(PreviewBlockAgenda.OWNER_BLOCK))
        now = 1200
        a.endDecode()
        assertEquals(700, a.blockDecodeTotalMs)
        assertEquals(700, a.lastBlockMs())
    }

    @Test
    fun mutanteDoisDecodesSimultaneosEDetectado() {
        // Mutante obrigatório: iniciar um segundo decode sem encerrar o primeiro
        // fere o invariante de motor único. O próprio `beginDecode` o detecta.
        val a = PreviewBlockAgenda { 0L }
        assertTrue(a.beginDecode(PreviewBlockAgenda.OWNER_BLOCK))
        val segundo = a.beginDecode(PreviewBlockAgenda.OWNER_PREVIEW)
        assertFalse(segundo)
        assertEquals(1, a.overlapDetected)
    }

    @Test
    fun previaPuladaEmFavorDoBlocoNaoAgendaFila() {
        val a = PreviewBlockAgenda { 1_000L }
        a.noteQueue(0)
        a.notePreviewSkipped(blockIndex = 3, pending = 1)
        a.notePreviewSkipped(blockIndex = 4, pending = 1)
        assertEquals(2, a.skippedPreviewCount)
        assertEquals(1, a.maxPendingQueue)
        assertEquals(4, a.lastSkippedBlockIndex)
        a.noteQueue(2)
        assertEquals(2, a.maxPendingQueue)
    }

    @Test
    fun maiorIntervaloSemAtualizarATelaEOMaiorIntervaloEntrePublicacoes() {
        var now = 0L
        val a = PreviewBlockAgenda { now }
        a.noteScreenUpdate()
        now = 4_000
        a.noteScreenUpdate()
        now = 5_500
        a.noteScreenUpdate()
        now = 9_000
        a.noteScreenUpdate()
        assertEquals(4_000, a.maxScreenGapMs)
        assertEquals(4, a.screenUpdateCount)
    }
}
