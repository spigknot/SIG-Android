package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7A2 §2.3 — guarda de atraso: limiares (> 2 blocos ou > 40 s), alternância
 * bloco↔prévia, limite de turno em sessão forçada (2,0 s de áudio) e contadores
 * do recibo. O mutante "fila sem guarda" é exercitado na simulação de rota
 * lenta (`Asw7a2RotaLentaGuardaTest`).
 */
class PreviewBlockLagGuardTest {

    @Test
    fun limiaresEstritosDeBlocosETempo() {
        val g = PreviewBlockLagGuard()
        // 40 s exatos (640.000 amostras) e 2 blocos abertos: ainda não atrasa.
        val exato = g.decide(
            capturedSamples = 640_000L, resolvedEndSamples = 0L,
            unresolvedBlocks = 2, admissionAvailable = true,
        )
        assertFalse("40 s exatos não disparam", exato.lagging)
        assertFalse(exato.preferPreview)
        assertEquals(PreviewBlockLagGuard.MAX_LAG_MS, exato.lagMs)
        assertEquals(Long.MAX_VALUE, exato.maxTurnSamples)

        // 40,001 s (1 ms além) dispara.
        val tempo = g.decide(
            capturedSamples = 640_016L, resolvedEndSamples = 0L,
            unresolvedBlocks = 2, admissionAvailable = true,
        )
        assertTrue("> 40 s dispara", tempo.lagging)
        assertTrue("primeiro episódio", tempo.enteredLag)
        assertEquals(40_001L, tempo.lagMs)

        // 3 blocos abertos disparam mesmo sem tempo.
        val blocos = PreviewBlockLagGuard().decide(
            capturedSamples = 100L, resolvedEndSamples = 0L,
            unresolvedBlocks = 3, admissionAvailable = true,
        )
        assertTrue("> 2 blocos dispara", blocos.lagging)
        assertTrue(blocos.preferPreview)
    }

    @Test
    fun alternanciaBlocoEPreviaQuandoAtrasado() {
        val g = PreviewBlockLagGuard()
        val d1 = g.decide(3_200_000L, 0L, unresolvedBlocks = 1, admissionAvailable = true)
        assertTrue(d1.lagging)
        assertTrue("depois de bloco, prévia tem preferência", d1.preferPreview)
        g.noteBlockTurn(sliced = false)
        val d2 = g.decide(3_200_000L, 0L, unresolvedBlocks = 1, admissionAvailable = true)
        assertTrue("após turno de bloco, alterna para a prévia", d2.preferPreview)
        g.notePreviewTurn()
        val d3 = g.decide(3_200_000L, 0L, unresolvedBlocks = 1, admissionAvailable = true)
        assertFalse("após prévia, o bloco volta", d3.preferPreview)
        assertEquals(1, g.previewTurnsByGuard)
        assertEquals(1, g.lagEpisodes)
        assertFalse("não conta novo episódio sem sair do atraso", d3.enteredLag)
        assertEquals(200_000L, g.maxObservedLagMs)
    }

    @Test
    fun limiteDeTurnoSoEmSessaoForcada() {
        val g = PreviewBlockLagGuard()
        val admitida = g.decide(3_200_000L, 0L, unresolvedBlocks = 3, admissionAvailable = true)
        assertEquals("rota admitida: bloco inteiro", Long.MAX_VALUE, admitida.maxTurnSamples)
        val forcada = g.decide(3_200_000L, 0L, unresolvedBlocks = 3, admissionAvailable = false)
        assertEquals("rota forçada: 2,0 s de áudio", 2_000L * 16L, forcada.maxTurnSamples)
        val forcadaSemAtraso = PreviewBlockLagGuard().decide(
            100L, 0L, unresolvedBlocks = 0, admissionAvailable = false,
        )
        assertFalse(forcadaSemAtraso.lagging)
        assertEquals(
            "rota forçada fatia desde o primeiro turno (antes de atrasar)",
            2_000L * 16L, forcadaSemAtraso.maxTurnSamples,
        )
    }

    @Test
    fun turnoFatiadoEContadoresDoRecibo() {
        val g = PreviewBlockLagGuard()
        g.decide(3_200_000L, 0L, unresolvedBlocks = 3, admissionAvailable = false)
        g.noteBlockTurn(sliced = true)
        g.noteBlockTurn(sliced = false)
        g.notePreviewTurn()
        assertEquals(1, g.slicedBlockTurns)
        assertEquals(1, g.previewTurnsByGuard)
        val lag = g.maxObservedLagMs
        g.reset()
        assertEquals(0, g.lagEpisodes)
        assertEquals(0, g.slicedBlockTurns)
        assertEquals(0L, g.maxObservedLagMs)
        assertTrue(lag > 0L)
    }
}
