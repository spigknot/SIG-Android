package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-6A §3 — regras puras do encanamento do job de primeiro plano: terminal
 * por desfecho (ao vivo e lote) e aceite do cancelamento da notificação que
 * CHAMA o cancelamento real do trabalho.
 */
class Int6AJobWiringTest {

    @Test
    fun terminalDoAoVivoSegueODesfechoReal() {
        val ok = TranscriptionOutcome.success("texto")
        assertEquals("SUCCESS", WhisperJobWiring.liveTerminal(definitive = true, outcome = ok))
        assertEquals(
            "PARTIAL",
            WhisperJobWiring.liveTerminal(
                definitive = true,
                outcome = TranscriptionOutcome.partial("texto parcial"),
            ),
        )
        assertEquals(
            "NO_SPEECH",
            WhisperJobWiring.liveTerminal(
                definitive = true,
                outcome = TranscriptionOutcome(TranscriptionOutcome.Status.NO_SPEECH),
            ),
        )
        assertEquals(
            "CANCELLED",
            WhisperJobWiring.liveTerminal(
                definitive = true,
                outcome = TranscriptionOutcome.cancelled(),
            ),
        )
        assertEquals(
            "ERROR",
            WhisperJobWiring.liveTerminal(
                definitive = true,
                outcome = TranscriptionOutcome.failure("sessao", "falha"),
            ),
        )
        assertEquals(
            "cancelamento do pedido não definitivo vence o desfecho",
            "CANCELLED",
            WhisperJobWiring.liveTerminal(definitive = false, outcome = ok),
        )
    }

    @Test
    fun terminalDoLoteSegueODesfecho() {
        assertEquals("SUCCESS", WhisperJobWiring.batchTerminal(cancelRequested = false))
        assertEquals("CANCELLED", WhisperJobWiring.batchTerminal(cancelRequested = true))
        assertEquals("ERROR", WhisperJobWiring.batchTerminal(cancelRequested = false, failed = true))
        assertEquals(
            "falha vence cancelamento",
            "ERROR",
            WhisperJobWiring.batchTerminal(cancelRequested = true, failed = true),
        )
    }

    @Test
    fun cancelarDoAoVivoSoAceitaDonoAtivoEChamaOStopReal() {
        var stops = 0
        val aceito = WhisperJobWiring.liveCancel(generation = 9L, token = 9L, active = true) { stops++ }
        assertTrue("dono ativo aceita o cancelamento", aceito)
        assertEquals("o cancelamento aceito tem de chamar o stop real", 1, stops)

        assertFalse(
            "geração alheia não cancela",
            WhisperJobWiring.liveCancel(generation = 8L, token = 9L, active = true) { stops++ },
        )
        assertFalse(
            "sessão inativa não cancela",
            WhisperJobWiring.liveCancel(generation = 9L, token = 9L, active = false) { stops++ },
        )
        assertEquals("recusa não pode chamar o stop", 1, stops)
    }

    @Test
    fun cancelarDoLoteSoAceitaDonoEChamaOCancelamentoReal() {
        val cancelamentos = AtomicInteger(0)
        val aceito = WhisperJobWiring.batchCancel(generation = 7L, token = 7L) {
            cancelamentos.incrementAndGet()
        }
        assertTrue(aceito)
        assertEquals("o cancelamento aceito tem de marcar o cancelamento real", 1, cancelamentos.get())
        assertFalse(
            "geração alheia não cancela o lote",
            WhisperJobWiring.batchCancel(generation = 6L, token = 7L) {
                cancelamentos.incrementAndGet()
            },
        )
        assertEquals(1, cancelamentos.get())
    }
}
