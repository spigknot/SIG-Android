package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockClose
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7E3 §2.1/§2.4 — composição da tela por ESTADO DE BLOCO, sem contagem de
 * palavras: texto final dos blocos resolvidos, depois a última hipótese dos
 * blocos fechados que esperam transcrição e a hipótese do bloco aberto.
 */
class PreviewModeDisplayTest {

    private fun block(
        index: Int,
        ws: Long,
        we: Long,
        state: PreviewBlockState,
        text: String = "",
        decodedUntil: Long = ws,
        done: Boolean = state == PreviewBlockState.SUCCESS || state == PreviewBlockState.NO_SPEECH ||
            state == PreviewBlockState.PARTIAL || state == PreviewBlockState.FAILED ||
            state == PreviewBlockState.CANCELLED,
    ): PreviewBlockRecord = PreviewBlockRecord(
        index = index,
        wsSample = ws,
        weSample = we,
        close = PreviewBlockClose.PAUSE,
        state = state,
        text = text,
        done = done,
        decodedUntilSample = decodedUntil,
    )

    @Test
    fun ordemPorEstadoDeBlocoSemContagemDePalavras() {
        val blocks = listOf(
            block(0, 0, 16_000, PreviewBlockState.SUCCESS, "ola mundo"),
            block(1, 16_000, 32_000, PreviewBlockState.PENDING),
        )
        val c = PreviewModeDisplay.compose(
            blocks = blocks,
            hypotheses = mapOf(
                16_000L to "fechado como vai",
                32_000L to "aberto agora sim",
            ),
            openBlockStart = 32_000L,
        )
        assertEquals("ola mundo", c.finalText)
        assertEquals("fechado como vai aberto agora sim", c.provisionalText)
        assertEquals("ola mundo fechado como vai aberto agora sim", c.fullText)
        assertEquals("ola mundo".length, c.finalEndOffset)
        assertEquals("ola mundo".length + 1, c.provisionalStartOffset)
        assertTrue(c.hasProvisional)
    }

    @Test
    fun blocoResolvidoIgnoraHipoteseAnterior() {
        val blocks = listOf(block(0, 0, 16_000, PreviewBlockState.SUCCESS, "texto final"))
        val c = PreviewModeDisplay.compose(blocks, mapOf(0L to "hipotese velha"))
        assertEquals("texto final", c.fullText)
        assertEquals("texto final", c.finalText)
        assertEquals("", c.provisionalText)
        assertFalse(c.hasProvisional)
    }

    @Test
    fun marcadorDeParcialVemDoBlocoResolvido() {
        val blocks = listOf(block(0, 0, 16_000, PreviewBlockState.PARTIAL, "ola"))
        val c = PreviewModeDisplay.compose(blocks, emptyMap())
        assertEquals("ola [PARCIAL 00:00-00:01]", c.finalText)
        assertEquals("ola [PARCIAL 00:00-00:01]", c.fullText)
        assertEquals("", c.provisionalText)
    }

    @Test
    fun blocoFechadoEmVooUsaTextoParcialQuandoNaoHaHipotese() {
        val blocks = listOf(
            block(0, 0, 16_000, PreviewBlockState.SUCCESS, "um"),
            block(1, 16_000, 32_000, PreviewBlockState.IN_FLIGHT, "dois", decodedUntil = 24_000),
        )
        val c = PreviewModeDisplay.compose(blocks, emptyMap())
        assertEquals("um", c.finalText)
        assertEquals("dois", c.provisionalText)
        assertEquals("um dois", c.fullText)
    }

    @Test
    fun avisoDeTextoFinalEmConclusao() {
        val blocks = listOf(block(0, 0, 16_000, PreviewBlockState.PARTIAL, "ola"))
        val c = PreviewModeDisplay.compose(
            blocks = blocks,
            hypotheses = emptyMap(),
            inConclusion = true,
        )
        assertEquals("ola [PARCIAL 00:00-00:01]", c.fullText)
        assertEquals("texto final em conclusão", c.notice)
        assertEquals(PreviewModeDisplay.CONCLUSION_NOTICE, c.notice)
        assertNull(
            "fora da conclusão não há aviso",
            PreviewModeDisplay.compose(blocks, emptyMap()).notice,
        )
    }

    @Test
    fun previaNuncaEntraNoTextoFinal() {
        val blocks = listOf(block(0, 0, 16_000, PreviewBlockState.SUCCESS, "ola mundo"))
        val c = PreviewModeDisplay.compose(blocks, mapOf(16_000L to "como vai"), 16_000L)
        assertEquals("ola mundo", c.finalText)
        assertEquals("como vai", c.provisionalText)
        assertTrue(c.fullText.contains("como vai"))
        assertFalse("finalText só tem a trilha final", c.finalText.contains("como vai"))
    }
}
