package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7A §2.8 — o status do produto ao fim do ORT de arquivo nunca fica preso no
 * progresso ("ORT: lendo áudio…") e nunca promove parcial/erro a sucesso.
 */
class WhisperOrtStatusTextTest {

    @Test
    fun sucessoSubstituiOProgressoPorTextoTerminal() {
        val s = WhisperOrtStatusText.forDone("SUCCESS", 3_769)
        assertTrue(s.contains("sucesso"))
        assertTrue(s.contains("3769"))
        assertFalse(s.contains("lendo áudio"))
    }

    @Test
    fun parcialNaoEhApresentadoComoSucessoIntegral() {
        val s = WhisperOrtStatusText.forDone("PARTIAL", 100)
        assertTrue(s.contains("parcial"))
        assertFalse(s.contains("sucesso"))
    }

    @Test
    fun noSpeechCancelamentoRecusaEFalhaTemTextosProprios() {
        assertEquals("Sem fala detectada no áudio.", WhisperOrtStatusText.forDone("NO_SPEECH", 0))
        assertEquals("Transcrição cancelada.", WhisperOrtStatusText.forCancelled(false))
        assertEquals("Transcrição cancelada (parcial).", WhisperOrtStatusText.forCancelled(true))
        assertEquals("ORT recusado: BUSY", WhisperOrtStatusText.forRefused("BUSY"))
        assertEquals("ORT: erro: conjunto inválido", WhisperOrtStatusText.forFailed("conjunto inválido"))
        assertTrue(WhisperOrtStatusText.forFailed("").contains("falha na transcrição"))
    }

    @Test
    fun desfechoDesconhecidoNaoViraSucesso() {
        val s = WhisperOrtStatusText.forDone("WEIRD", 10)
        assertTrue(s.contains("WEIRD"))
        assertFalse(s.contains("sucesso"))
    }
}
