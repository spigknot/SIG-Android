package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5B §2.1 — **Parar medido a partir do clique**.
 *
 * Contraexemplo do aparelho (`asw5-n1a-voo-fim-1`, 16/12/2026):
 * clique em `368977033`; passada iniciada em `368976488` (545 ms ANTES do
 * clique) e concluída em `368977038` (5 ms DEPOIS); `inflight_at_click=true`,
 * `inflight_reused=false`, razão `NAO_CONCLUIU_EM_250MS` — a espera de até
 * 250 ms virou 5 ms porque `requestStop`/`shouldPreempt` comparavam com
 * `inflight.scheduledMs` (início da passada).
 *
 * A regra corrigida:
 * - no clique, o orçamento é cheio (250 ms) — não o que sobrou do início;
 * - a passada é promovida se **concluir até 250 ms depois do clique**;
 * - só depois disso entra a preempção cooperativa;
 * - o recibo registra `click_wait_ms` (orçamento) **e** `click_wait_real_ms`
 *   (espera medida) — o validador da ASW5 só via o primeiro.
 */
class LiveStreamStopClickWaitTest {

    private class Relogio(var ms: Long = 0L) : LiveStreamClock {
        override fun nowMs(): Long = ms
    }

    private fun pcmBytes(samples: Int, amplitude: Int = 1000): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = if (i % 2 == 0) amplitude else -amplitude
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun decode(vararg palavras: String) = LiveWindowDecode(
        words = palavras.toList(),
        segments = listOf(SegmentTime(palavras.joinToString(" "), 0.0, 1000.0)),
        wordTimes = emptyList(),
    )

    private fun sessao(relogio: Relogio): LiveStreamSession {
        val s = LiveStreamSession(
            generation = 1,
            profile = LiveCadenceProfile.BALANCED,
            route = LiveRouteCost(900L, "R1"),
            agenda = LiveStreamAgenda.G1,
            level = "SEGMENT",
            tailPadMs = 300L,
            initialTdecHatS = 0.55,
        )
        s.attach(relogio)
        return s
    }

    /**
     * VERMELHO (antes da correção) / VERDE (depois): passada começada 545 ms
     * antes do clique e concluída 5 ms depois DEVE ser reusada, com espera real
     * de 5 ms registrada.
     */
    @Test
    fun vooFim1DoAparelhoReusaPassadaComEsperaRealDe5ms() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(20000)) // 1,25 s de áudio
        val plano = s.onTick()!!
        assertEquals(0L, plano.scheduledMs)

        // Clique 545 ms depois do início da passada (o instante do aparelho).
        relogio.ms = 545L
        val parar = s.requestStop(545L)
        // Decisão de conteúdo: residual zero → reuso permitido.
        assertTrue("conteúdo permite reuso", parar.plan.reuseInflight)
        assertFalse(parar.plan.discardInflight)
        // Orçamento CHEIO a partir do clique (antes: 250 - 545 → descarte imediato).
        assertEquals(LIVE_INFLIGHT_WAIT_MS, parar.plan.waitMs)

        // Preempção só depois do orçamento medido do clique.
        assertFalse("no clique não há preempção", s.shouldPreempt(545L))
        assertFalse("249 ms depois do clique ainda não preempta", s.shouldPreempt(794L))
        assertTrue("250 ms depois do clique preempta", s.shouldPreempt(795L))

        // Conclusão 5 ms depois do clique.
        relogio.ms = 550L
        val out = s.onPassCompleted(plano, decode("oi"))
        assertNotNull(out)
        assertTrue("passada promovida, nada descartado", out!!.applied)
        assertTrue("FINAL_STOP pela própria passada (zero re-decode)", out.reusedInflight)
        assertTrue(s.isFinalApplied())
        assertNull("não há segunda passada final", s.onTick())

        val recibo = s.finalize()
        assertEquals(JobTerminalState.SUCCESS, recibo.terminal)
        assertTrue(recibo.inflightAtClick)
        assertTrue(recibo.inflightReused)
        assertEquals("REUSO_OK", recibo.inflightReason)
        assertEquals("orçamento", LIVE_INFLIGHT_WAIT_MS, recibo.clickWaitMs)
        assertEquals("espera REAL medida do clique", 5L, recibo.clickWaitRealMs ?: -1L)
        assertEquals(1, s.traces.size)
    }

    /**
     * A passada que conclui DEPOIS do orçamento é descartada; a espera real
     * (> 250 ms) vai no recibo e a `FINAL_STOP` fecha o Parar.
     */
    @Test
    fun vooQueConcluiDepoisDoOrcamentoEDescartadoComEsperaRealRegistrada() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(20000))
        val plano = s.onTick()!!
        relogio.ms = 900L // clique 900 ms depois do início da passada
        s.requestStop(900L)
        assertTrue(s.shouldPreempt(1150L))
        // Conclusão 300 ms depois do clique: fora do orçamento.
        relogio.ms = 1200L
        val out = s.onPassCompleted(plano, decode("oi"))
        assertNotNull(out)
        assertFalse(out!!.applied)
        assertFalse(out.reusedInflight)
        assertFalse(s.isFinalApplied())
        val final = s.onTick()
        assertNotNull("a passada final é agendada", final)
        assertEquals(Reason.FINAL_STOP, final!!.reason)
        assertEquals(4800L, final.padSamples)
        relogio.ms = 1400L
        assertTrue(s.onPassCompleted(final, decode("oi"))!!.applied)
        val recibo = s.finalize()
        assertTrue(recibo.inflightAtClick)
        assertFalse(recibo.inflightReused)
        assertEquals("NAO_CONCLUIU_EM_250MS", recibo.inflightReason)
        assertEquals(300L, recibo.clickWaitRealMs ?: -1L)
        assertEquals(Reason.FINAL_STOP.name, recibo.finalPassReason)
    }

    /**
     * MUTANTE (`referencial = início da passada`): o cálculo antigo reprova este
     * mesmo cenário. O teste fixa os DOIS lados — o mutante erra (250 ms já
     * gastos) e a regra corrigida reusa — para que a correção não possa ser
     * desfeita em silêncio.
     */
    @Test
    fun mutanteReferencialNoInicioDaPassadaReprovaOMesmoCenario() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(20000))
        val plano = s.onTick()!!
        val cliqueMs = 545L
        relogio.ms = cliqueMs
        s.requestStop(cliqueMs)
        relogio.ms = 550L
        val out = s.onPassCompleted(plano, decode("oi"))
        assertTrue("regra corrigida: reusa", out!!.reusedInflight)
        assertEquals(5L, s.finalize().clickWaitRealMs ?: -1L)

        // O cálculo do mutante (o que o código fazia): tempo desde o INÍCIO da passada.
        val elapsedMutante = 550L - plano.scheduledMs
        assertEquals(550L, elapsedMutante)
        assertTrue(
            "o mutante teria descartado uma passada que concluiu 5 ms depois do clique",
            elapsedMutante > LIVE_INFLIGHT_WAIT_MS
        )
        // E o mutante de `shouldPreempt` dispararia no próprio clique.
        val relogio2 = Relogio(0L)
        val s2 = sessao(relogio2)
        s2.writePcm16(pcmBytes(20000))
        s2.onTick()!!
        relogio2.ms = 545L
        s2.requestStop(545L)
        assertTrue("mutante: preempta no clique", 545L - 0L >= LIVE_INFLIGHT_WAIT_MS)
        assertFalse("corrigido: não preempta no clique", s2.shouldPreempt(545L))
    }

    /**
     * `requestStop` é idempotente: dois cliques não mudam a trava nem o recibo.
     */
    @Test
    fun segundoCliqueNaoMoveOReferencialDaEspera() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(20000))
        val plano = s.onTick()!!
        relogio.ms = 545L
        s.requestStop(545L)
        relogio.ms = 800L
        val segundo = s.requestStop(800L)
        assertEquals("o clique original manda", 545L, segundo.atMs)
        relogio.ms = 550L
        assertTrue(s.onPassCompleted(plano, decode("oi"))!!.reusedInflight)
        assertEquals(5L, s.finalize().clickWaitRealMs ?: -1L)
    }
}
