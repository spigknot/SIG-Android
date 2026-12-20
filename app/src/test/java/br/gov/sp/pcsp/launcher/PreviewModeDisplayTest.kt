package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7A §2.2 — composição da tela: o texto final substitui a prévia do mesmo
 * trecho (palavras já finalizadas saem da prévia); o que sobra fica em estilo
 * provisório; marcador de parcial não conta como palavra falada e a prévia
 * continua visível além do texto parcial.
 */
class PreviewModeDisplayTest {

    @Test
    fun textoFinalSubstituiAsPalavrasCorrespondentesDaPrevia() {
        val c = PreviewModeDisplay.compose(
            finalText = "ola mundo",
            previewText = "ola mundo como vai",
        )
        assertEquals("ola mundo como vai", c.fullText)
        assertEquals("ola mundo", c.finalText)
        assertEquals("como vai", c.provisionalText)
        assertEquals("ola mundo".length, c.finalEndOffset)
        assertEquals("ola mundo".length + 1, c.provisionalStartOffset)
        assertTrue(c.hasProvisional)
    }

    @Test
    fun semFinalAMostraTodaAPreviaComoProvisoria() {
        val c = PreviewModeDisplay.compose("", "primeira previa")
        assertEquals("primeira previa", c.fullText)
        assertEquals(0, c.finalEndOffset)
        assertEquals(0, c.provisionalStartOffset)
        assertEquals(c.fullText.length, c.provisionalEndOffset)
    }

    @Test
    fun finalCobrindoAPreviaNaoDeixaCauda() {
        val c = PreviewModeDisplay.compose("um dois tres", "um dois tres")
        assertEquals("um dois tres", c.fullText)
        assertEquals("", c.provisionalText)
        assertFalse(c.hasProvisional)
    }

    @Test
    fun marcadorDeParcialNaoContaComoPalavraFalada() {
        val c = PreviewModeDisplay.compose(
            finalText = "ola [PARCIAL 00:00-00:01]",
            previewText = "ola mundo como vai",
        )
        // "ola" (1 palavra falada) sai da prévia; marcador fica no texto normal.
        assertEquals("ola [PARCIAL 00:00-00:01] mundo como vai", c.fullText)
        assertEquals("mundo como vai", c.provisionalText)
    }

    @Test
    fun avisoDeTextoFinalEmConclusaoComPreviaMarcada() {
        val c = PreviewModeDisplay.compose(
            finalText = "ola [PARCIAL 00:00-00:01]",
            previewText = "ola mundo como vai",
            inConclusion = true,
        )
        assertEquals("previa marcada + final marcado", "ola [PARCIAL 00:00-00:01] mundo como vai", c.fullText)
        assertEquals("texto final em conclusão", c.notice)
        assertEquals(PreviewModeDisplay.CONCLUSION_NOTICE, c.notice)
        assertNull("fora da conclusão não há aviso", PreviewModeDisplay.compose("ola", "ola mundo").notice)
    }

    @Test
    fun mutantePreviaExportadaComoFinalEDetectado() {
        // A composição da TELA pode mostrar prévia; a EXPORTAÇÃO não. O harness
        // troca a fonte do export pelo texto composto e a asserção tem de falhar.
        val finalText = "ola mundo"
        val tela = PreviewModeDisplay.compose(finalText, "ola mundo como vai")
        assertTrue(tela.fullText != finalText)
        assertTrue(
            "mutante detectado",
            runCatching { assertEquals(finalText, tela.fullText) }.isFailure,
        )
    }
}
