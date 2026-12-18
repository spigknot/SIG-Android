package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5E §2.6 — o clique de reuso usa a duração da passada anterior (do recibo)
 * e escolhe o instante para a passada terminar depois do clique, dentro de 250 ms.
 */
class LiveReuseClickTimingTest {

    @Test
    fun cliqueFica200msAntesDoFimEstimadoPeloRecibo() {
        for (dur in listOf(600L, 900L, 1_100L, 1_500L, 2_500L)) {
            val wait = LiveReuseClickTiming.waitBeforeClickMs(dur, fallbackMs = 900L)
            val restante = dur - wait
            assertEquals("alvo de 200 ms de folga", 200L, restante)
            assertTrue("termina depois do clique", restante > 0L)
            assertTrue("dentro do orçamento de 250 ms", restante <= LiveReuseClickTiming.MAX_CLICK_WAIT_MS)
        }
    }

    @Test
    fun semReciboUsaFallbackComAMesmaFolga() {
        assertEquals(700L, LiveReuseClickTiming.waitBeforeClickMs(null, fallbackMs = 900L))
        assertEquals(0L, LiveReuseClickTiming.waitBeforeClickMs(100L, fallbackMs = 900L))
    }
}
