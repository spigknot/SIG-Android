package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7A §2.4 + ASW7E3 §2.2 — agenda de um motor: nunca dois decodes ao mesmo
 * tempo; bloco fechado consome a janela da prévia (que é pulada, não
 * enfileirada); métricas de fila e de tela (só mudança do texto visível,
 * intervalo de fala e encolhimento).
 */
class PreviewBlockAgendaTest {

    @Test
    fun nuncaDoisDecodesSimultaneos() {
        var now = 0L
        val a = PreviewBlockAgenda(nowMs = { now })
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
        val a = PreviewBlockAgenda(nowMs = { 0L })
        assertTrue(a.beginDecode(PreviewBlockAgenda.OWNER_BLOCK))
        val segundo = a.beginDecode(PreviewBlockAgenda.OWNER_PREVIEW)
        assertFalse(segundo)
        assertEquals(1, a.overlapDetected)
    }

    @Test
    fun previaPuladaEmFavorDoBlocoNaoAgendaFila() {
        val a = PreviewBlockAgenda(nowMs = { 1_000L })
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
    fun medidaDaTelaSoContaMudancaDeTextoEIntervaloDeFala() {
        var now = 0L
        var speech = 0L
        val a = PreviewBlockAgenda({ now }, { speech })
        a.noteScreenStart()
        // 1,5 s de relógio, mas só 0,4 s de fala até o primeiro texto.
        now = 1_500
        speech = 400
        a.noteScreenUpdate("a")
        assertEquals(1_500, a.maxScreenGapMs)
        assertEquals(400, a.maxScreenSpeechGapMs)
        assertEquals(1, a.screenUpdateCount)
        // Publicação idêntica (inclusive de estilo) não conta nem zera o intervalo.
        now = 4_000
        speech = 1_400
        a.noteScreenUpdate("a")
        assertEquals(1_500, a.maxScreenGapMs)
        assertEquals(400, a.maxScreenSpeechGapMs)
        assertEquals(1, a.screenUpdateCount)
        // Próxima mudança: 4 s de relógio, 1 s de fala desde a última mudança.
        now = 5_500
        speech = 1_400
        a.noteScreenUpdate("a b")
        assertEquals(4_000, a.maxScreenGapMs)
        assertEquals(1_000, a.maxScreenSpeechGapMs)
        assertEquals(2, a.screenUpdateCount)
    }

    @Test
    fun encolhimentoDoTextoVisivelContaEventosEDuracaoAteRecuperar() {
        var now = 0L
        val a = PreviewBlockAgenda({ now }, { now })
        a.noteScreenStart()
        a.noteScreenUpdate("abcdef")
        now = 1_000
        a.noteScreenUpdate("abc") // encolheu de 6 para 3
        assertEquals(1, a.screenShrinkCount)
        assertEquals(0L, a.screenShrinkTotalMs)
        now = 2_000
        a.noteScreenUpdate("abcd") // ainda abaixo do tamanho anterior (6)
        assertEquals(1, a.screenShrinkCount)
        now = 3_000
        a.noteScreenUpdate("abcdef") // recuperou o tamanho anterior
        assertEquals(1, a.screenShrinkCount)
        assertEquals(2_000L, a.screenShrinkTotalMs)
        assertEquals(2_000L, a.screenShrinkMaxMs)
        // Encolhimento que fica aberto até o fim é fechado por finishScreen().
        now = 4_000
        a.noteScreenUpdate("ab")
        now = 5_500
        a.finishScreen()
        assertEquals(2, a.screenShrinkCount)
        assertEquals(3_500L, a.screenShrinkTotalMs)
        assertEquals(2_000L, a.screenShrinkMaxMs)
    }
}
