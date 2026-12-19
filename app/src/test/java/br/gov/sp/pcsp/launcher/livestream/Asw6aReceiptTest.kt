package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW6A §5.4 — recibo do Parar: o prefixo confirmado cortado na `FINAL_STOP`
 * chega ao recibo de produção e o `pendingSpool` vem do histórico em arquivo
 * (amostras não analisadas), não do contador legado `spool.bytes`.
 */
class Asw6aReceiptTest {

    private class Relogio(var ms: Long = 0L) : LiveStreamClock {
        override fun nowMs(): Long = ms
    }

    private fun pcmBytes(samples: Int): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = if (i % 2 == 0) 1000 else -1000
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sessao(relogio: Relogio): LiveStreamSession {
        val s = LiveStreamSession(
            generation = 1,
            profile = LiveCadenceProfile.BALANCED,
            route = LiveRouteCost(900L, "R1"),
            agenda = LiveStreamAgenda.G1,
            level = "SEGMENT",
            phaseMs = 0L,
            tailPadMs = 300L,
            initialTdecHatS = 0.55,
        )
        s.attach(relogio)
        return s
    }

    @Test
    fun finalPrefixCutDoContratoChegaAoReciboDeProducao() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(20_000)) // 1,25 s
        val relogio2 = Relogio(1_250L)
        s.attach(relogio2)
        val w = Word("oi", "oi", 0, 0L, 20_000L)
        s.committer.state.committed.add(w)
        s.committer.state.committedInWindow.add(w)
        s.requestStop(1_250L)
        relogio2.ms = 1_350L
        val final = s.onTick()!!
        assertEquals(Reason.FINAL_STOP, final.reason)
        relogio2.ms = 1_450L
        s.onPassCompleted(final, LiveWindowDecode(
            words = listOf("oi"),
            segments = listOf(SegmentTime("oi", 0.0, 1_000.0)),
        ))
        val rec = s.finalize()
        assertEquals("prefixo confirmado reemitido e cortado", 1, rec.finalCommittedPrefixCut)
    }

    @Test
    fun pendingSpoolVemDoHistoricoEmArquivoENaoDoSpoolLegado() {
        val buffer = LiveRollingAudioBuffer()
        buffer.writePcm16(pcmBytes(40 * 16_000)) // 10 s saem do anel para o histórico
        assertEquals("o contador legado não é alimentado", 0L, buffer.spool.bytes)
        assertEquals("pendente = histórico ainda não analisado", 10L * 16_000L, buffer.pendingHistorySamples())
        buffer.coverage.addAnalysed(0L, 40L * 16_000L)
        assertEquals("análise cobre o histórico", 0L, buffer.pendingHistorySamples())
    }

    @Test
    fun sessaoComAudioNoHistoricoSemAnaliseViraErrorHonesto() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(40 * 16_000))
        val rec = s.finalize()
        assertEquals("há 10 s no histórico sem análise: ERROR", JobTerminalState.ERROR, rec.terminal)
        assertTrue(rec.coverageGap + rec.lostSamples >= 0L)
    }
}
