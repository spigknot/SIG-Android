package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW4B — testes focais da sessão dona do caminho novo:
 * - chave de laboratório ligada/desligada escolhe UM dono e a trava impede dois
 *   decodificadores;
 * - Parar com passada em voo abaixo e acima de 250 ms (reusa ou descarta);
 * - passada final acima do teto de 16 s, com pad de 300 ms;
 * - proteção térmica trocando a cadência do Equilibrado (G0→G2) com recibo;
 * - perfil indisponível na rota;
 * - cancelamento.
 */
class LiveStreamSessionTest {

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

    private fun sessao(
        agenda: LiveStreamAgenda,
        relogio: Relogio,
        profile: LiveCadenceProfile = LiveCadenceProfile.BALANCED,
        route: LiveRouteCost = LiveRouteCost(900L, "R1"),
        thermal: () -> LiveThermalReading = { LiveThermalReading.unavailable() },
        variant: Mutant = Mutant.NONE,
    ): LiveStreamSession {
        val s = LiveStreamSession(
            generation = 1,
            profile = profile,
            route = route,
            agenda = agenda,
            level = "SEGMENT",
            phaseMs = 0L,
            tailPadMs = 300L,
            initialTdecHatS = 0.55,
            variant = variant,
        )
        s.attach(relogio, thermal)
        return s
    }

    @Test
    fun chaveEscolheUmUnicoDonoENuncaDoisDecodificadores() {
        // desligada (ausente ou false) = pipeline antigo; ligada = sessão nova
        assertFalse(LiveStreamingLab.enabled(null))
        assertFalse(LiveStreamingLab.enabled(false))
        assertTrue(LiveStreamingLab.enabled(true))
        assertEquals(LiveStreamEngineOwner.LEGACY_PIPELINE, LiveStreamOwnership.owner(false))
        assertEquals(LiveStreamEngineOwner.CONTRACT_SESSION, LiveStreamOwnership.owner(true))
        for (ligada in listOf(false, true)) {
            val dono = LiveStreamOwnership.owner(ligada)
            val velho = LiveStreamOwnership.legacyPipelineAllowed(dono)
            val novo = LiveStreamOwnership.contractSessionAllowed(dono)
            assertTrue("exatamente um dono ativo", velho xor novo)
        }
        val trava = LiveStreamSessionGate()
        assertTrue(trava.claim())
        assertFalse("segunda sessão não começa com a primeira viva", trava.claim())
        trava.release()
        assertTrue(trava.claim())
        trava.release()
    }

    /**
     * ASW5B §2.1 — o referencial da espera é o CLIQUE: a passada iniciada em
     * 1250 ms e o clique em 1350 ms deixam o orçamento cheio (250 ms), e a
     * conclusão 100 ms depois do clique ainda é reusada. O recibo separa
     * orçamento (`click_wait_ms`) de espera real (`click_wait_real_ms`).
     */
    @Test
    fun pararComPassadaEmVooAbaixoDe250msReusaSemNovoDecode() {
        val relogio = Relogio(1250L)
        val s = sessao(LiveStreamAgenda.G1, relogio)
        s.writePcm16(pcmBytes(20000)) // 1,25 s
        val plano = s.onTick()!!
        assertEquals(0L, plano.wsSample)
        assertEquals(20000L, plano.weSample)
        relogio.ms = 1350L
        val parar = s.requestStop(1350L)
        assertTrue(parar.plan.reuseInflight)
        assertFalse(parar.plan.discardInflight)
        assertEquals("orçamento cheio medido do clique", LIVE_INFLIGHT_WAIT_MS, parar.plan.waitMs)
        assertEquals(20000L, parar.finalAudioEndSample)
        relogio.ms = 1450L // 100 ms depois do clique
        val out = s.onPassCompleted(plano, decode("oi"))
        assertNotNull(out)
        assertTrue(out!!.applied)
        assertTrue(out.reusedInflight)
        assertTrue(s.isFinalApplied())
        // Zero re-decode: o Parar foi fechado pela própria passada reusada.
        assertNull(s.onTick())
        val recibo = s.finalize()
        assertEquals(1, recibo.terminalCount)
        assertEquals("", recibo.provisionalAtExport)
        assertTrue(recibo.inflightAtClick)
        assertTrue(recibo.inflightReused)
        assertEquals(LIVE_INFLIGHT_WAIT_MS, recibo.clickWaitMs)
        assertEquals(100L, recibo.clickWaitRealMs ?: -1L)
        assertEquals(JobTerminalState.SUCCESS, recibo.terminal)
    }

    /**
     * ASW5B §2.1 — a passada que conclui DEPOIS de 250 ms do clique é descartada
     * (a espera real vai no recibo) e a `FINAL_STOP` fecha o Parar.
     */
    @Test
    fun pararComPassadaEmVooAcimaDe250msDescartaEPedeFinal() {
        val relogio = Relogio(1250L)
        val s = sessao(LiveStreamAgenda.G1, relogio)
        s.writePcm16(pcmBytes(20000))
        val plano = s.onTick()!!
        relogio.ms = 1501L
        val parar = s.requestStop(1501L)
        // No clique a espera NÃO está gasta: o conteúdo permite reuso condicionado.
        assertTrue(parar.plan.reuseInflight)
        assertFalse(parar.plan.discardInflight)
        assertFalse("no clique ainda não preempta", s.shouldPreempt(1501L))
        // O decode só termina 299 ms depois do prazo: resultado obsoleto é descartado.
        relogio.ms = 1800L
        assertTrue("orçamento do clique estourado", s.shouldPreempt(1800L))
        val out = s.onPassCompleted(plano, decode("oi"))
        assertNotNull(out)
        assertFalse(out!!.applied)
        assertFalse(out.reusedInflight)
        assertFalse(s.isFinalApplied())
        // A passada FINAL_STOP é agendada, com o pad de 300 ms, até o fim áudio
        relogio.ms = 1800L
        val final = s.onTick()
        assertNotNull(final)
        assertEquals(Reason.FINAL_STOP, final!!.reason)
        assertEquals(20000L, final.weSample)
        assertEquals(4800L, final.padSamples)
        assertTrue(final.decodeHadPad)
        // e fecha o estado
        relogio.ms = 1900L
        val outFinal = s.onPassCompleted(final, decode("oi"))
        assertTrue(outFinal!!.applied)
        assertTrue(s.isFinalApplied())
        val recibo = s.finalize()
        assertEquals(1, recibo.terminalCount)
        assertTrue(recibo.inflightAtClick)
        assertFalse(recibo.inflightReused)
        assertEquals("NAO_CONCLUIU_EM_250MS", recibo.inflightReason)
        assertEquals(299L, recibo.clickWaitRealMs ?: -1L)
        assertEquals(Reason.FINAL_STOP.name, recibo.finalPassReason)
        assertEquals(300L, recibo.finalPassPadMs)
    }

    @Test
    fun passadaFinalAcimaDoTetoDe16sCobreTodoOAudioComPad() {
        val relogio = Relogio(0L)
        val s = sessao(LiveStreamAgenda.G1, relogio)
        // 20 s de áudio, sem nenhuma passada de streaming agendada antes
        s.writePcm16(pcmBytes(320000))
        relogio.ms = 20000L
        val parar = s.requestStop(20000L)
        assertEquals(320000L, parar.finalAudioEndSample)
        val plano = s.onTick()!!
        assertEquals(Reason.FINAL_STOP, plano.reason)
        assertEquals(0L, plano.wsSample)
        assertEquals(320000L, plano.weSample) // 20 s > teto de 16 s
        assertTrue(plano.weSample - plano.wsSample > Contract.HARD_WINDOW_CEILING_MS * 16L)
        assertEquals(4800L, plano.padSamples)
        assertTrue(plano.decodeHadPad)
        relogio.ms = 21000L
        val out = s.onPassCompleted(plano, decode("fim", "do", "audio"))
        assertTrue(out!!.applied)
        assertTrue(s.isFinalApplied())
        assertEquals(320000L, s.maxWindowSamples())
        val recibo = s.finalize()
        assertEquals(1, recibo.terminalCount)
        assertEquals(320000L, recibo.finalAudioEndSample)
        assertEquals(300L, recibo.finalPassPadMs)
        assertEquals("FINAL_STOP", recibo.finalPassReason)
    }

    @Test
    fun protecaoTermicaTrocaACadenciaDoEquilibradoERegistraNoRecibo() {
        val relogio = Relogio(0L)
        var quente = false
        val s = sessao(
            LiveStreamAgenda.PROFILE,
            relogio,
            profile = LiveCadenceProfile.BALANCED,
            route = LiveRouteCost(900L, "R1 12s ≈ 1,1 s"),
            thermal = {
                if (quente) LiveThermalReading(skinC = 47.0, thermalStatus = 4, source = "sensor")
                else LiveThermalReading.unavailable()
            },
        )
        // 1ª passada: Equilibrado sem térmica → base adaptativa G0 (1,0 s)
        s.writePcm16(pcmBytes(32000)) // 2 s
        relogio.ms = 2000L
        val p1 = s.onTick()!!
        assertEquals(0L, p1.wsSample)
        assertEquals(32000L, p1.weSample)
        relogio.ms = 2800L
        assertTrue(s.onPassCompleted(p1, LiveWindowDecode(), 0.8)!!.applied)
        assertEquals(1, s.cadence.entries.size)
        assertNull(s.cadence.entries[0].adjustedBy)
        assertEquals("BALANCED", s.cadence.entries[0].profile)
        // 2ª passada: térmica no limite → proteção acima do perfil vai a G2 (1,75 s)
        quente = true
        s.writePcm16(pcmBytes(32000)) // total 4 s (64000 amostras)
        relogio.ms = 4000L
        val p2 = s.onTick()
        assertNotNull("captured-analysed (2 s) cabe no passo protegido de 1,75 s", p2)
        assertEquals(2, s.cadence.entries.size)
        assertEquals("BALANCED", s.cadence.entries[1].profile)
        assertEquals("thermal_limite", s.cadence.entries[1].adjustedBy)
        assertEquals(1750L, s.cadence.entries[1].stepMs)
        assertEquals(47.0, s.cadence.entries[1].skinC!!, 1e-9)
        assertEquals(listOf("thermal_limite"), s.cadence.adjustReasons())
    }

    @Test
    fun perfilIndisponivelNaRotaEClaraComMotivo() {
        val rotaLenta = LiveRouteCost(2_700L, "Small NPU")
        val opcoes = LiveStreamingGovernor.options(rotaLenta)
        assertTrue(opcoes.none { it.available })
        assertTrue(opcoes.all { it.reason.contains("não cabe") })
        val decisao = LiveStreamingGovernor.decide(LiveCadenceProfile.FAST, rotaLenta)
        assertEquals("route", decisao.adjustedBy)
        assertTrue(decisao.reason.contains("nenhum perfil"))
        // Rota que não comporta FAST (1,25 s) ajusta com aviso, nunca em silêncio.
        val decisao2 = LiveStreamingGovernor.decide(LiveCadenceProfile.FAST, LiveRouteCost(1_500L, "tiny CPU"))
        assertEquals("route", decisao2.adjustedBy)
        assertEquals(LiveCadenceProfile.BALANCED, decisao2.effective)
    }

    private fun falha(rota: String = "ORT") = LiveDecodeFailure(
        exceptionType = "Teste",
        phase = LiveDecodePhase.DECODER,
        route = rota,
        message = "falha injetada",
        recoverable = true,
    )

    @Test
    fun finalStopEncadeadaRespeitaTetoDaRota() {
        val relogio = Relogio(0L)
        val s = sessao(
            LiveStreamAgenda.G1, relogio,
            route = LiveRouteCost(1_100L, "R1", maxWindowMs = 12_000L),
        )
        s.writePcm16(pcmBytes(30 * 16_000))
        s.requestStop(0L)
        val p1 = s.onTick()!!
        assertEquals(Reason.FINAL_STOP, p1.reason)
        assertEquals(0L, p1.wsSample)
        assertEquals(12L * 16_000, p1.weSample)
        assertEquals(0L, p1.padSamples)
        assertFalse(p1.decodeHadPad)
        assertNotNull(s.onPassCompleted(p1, decode("um")))

        val p2 = s.onTick()!!
        assertEquals(Reason.FINAL_STOP, p2.reason)
        assertEquals(12L * 16_000, p2.wsSample)
        assertEquals(24L * 16_000, p2.weSample)
        assertEquals(0L, p2.padSamples)
        assertNotNull(s.onPassCompleted(p2, decode("dois")))

        val p3 = s.onTick()!!
        assertEquals(Reason.FINAL_STOP, p3.reason)
        assertEquals(24L * 16_000, p3.wsSample)
        assertEquals(30L * 16_000, p3.weSample)
        assertEquals(4_800L, p3.padSamples)
        assertTrue(p3.decodeHadPad)
        assertNotNull(s.onPassCompleted(p3, decode("tres")))
        assertTrue(s.isFinalApplied())

        val rec = s.finalize()
        assertEquals("FINAL_STOP", rec.finalPassReason)
        assertEquals(p3.passIndex, rec.finalPassSeq)
        assertEquals(300L, rec.finalPassPadMs)
    }

    @Test
    fun pararSemTetoPassaDe3sComTetoFicaAbaixoDe3s() {
        fun tempoParar(cap: Long?): Double {
            val relogio = Relogio(20_000L)
            val s = sessao(
                LiveStreamAgenda.G1, relogio,
                route = LiveRouteCost(1_100L, "R1", maxWindowMs = cap),
            )
            s.writePcm16(pcmBytes(20 * 16_000))
            s.requestStop(20_000L)
            var guard = 0
            while (!s.isFinalApplied() && guard++ < 10) {
                val p = s.onTick() ?: break
                val winS = (p.weSample - p.wsSample) / 16_000.0
                val custo = if (winS > 12.0) 9.0 else 0.5 + 0.05 * winS
                relogio.ms += (custo * 1000.0).toLong()
                s.onPassCompleted(p, decode("x"), decodeSecondsOverride = custo)
            }
            assertTrue("a final precisa ter sido aplicada", s.isFinalApplied())
            return s.finalize().clickToTerminalS
        }
        val semTeto = tempoParar(null)
        val comTeto = tempoParar(12_000L)
        assertTrue("janela de 20 s sem teto custa 9 s: $semTeto", semTeto > 3.0)
        assertTrue("finais encadeadas ≤12 s fecham em ≤3 s: $comTeto", comTeto <= 3.0)
    }

    @Test
    fun finalExisteMesmoQuandoAFinalFalhaDuasVezes() {
        val relogio = Relogio(0L)
        val s = sessao(LiveStreamAgenda.G1, relogio)
        s.writePcm16(pcmBytes(4 * 16_000))
        s.requestStop(0L)
        val f1 = s.onTick()!!
        val o1 = s.onPassFailed(f1, falha())
        assertNotNull(o1)
        assertFalse("primeira falha ainda retenta", o1!!.applied)
        val f2 = s.onTick()!!
        assertEquals(Reason.FINAL_STOP, f2.reason)
        val o2 = s.onPassFailed(f2, falha())
        assertNotNull(o2)
        assertTrue("final vazia entra depois do teto", o2!!.applied)
        assertTrue(s.isFinalApplied())
        val rec = s.finalize()
        assertEquals("FINAL_STOP", rec.finalPassReason)
        assertEquals(300L, rec.finalPassPadMs)
    }

    @Test
    fun drenoDeEofRegistraAFinalStopNoRecibo() {
        val relogio = Relogio(0L)
        val s = sessao(LiveStreamAgenda.G1, relogio)
        s.writePcm16(pcmBytes(3 * 16_000))
        s.beginEofDrain(0L)
        var ultimo: LivePassPlan? = null
        while (true) {
            val p = s.nextDrainPlan() ?: break
            ultimo = p
            s.completeDrain(p, decode("x"))
        }
        assertNotNull(ultimo)
        assertEquals(Reason.FINAL_STOP, ultimo!!.reason)
        val rec = s.finalize()
        assertEquals("FINAL_STOP", rec.finalPassReason)
        assertEquals(300L, rec.finalPassPadMs)
    }

    @Test
    fun preempcaoContaUmaVezNoRecibo() {
        val relogio = Relogio(1_250L)
        val s = sessao(LiveStreamAgenda.G1, relogio)
        s.writePcm16(pcmBytes(20_000))
        val plano = s.onTick()!!
        s.requestStop(1_250L)
        relogio.ms = 1_550L
        val o = s.onPassCompleted(plano, decode("x"), preempted = true)
        assertNotNull(o)
        assertFalse(o!!.applied)
        assertEquals(1, s.preemptionCount())
    }

    @Test
    fun cadencia25sJanela32sEntregueInteiraSemDescobertoNemError() {
        // ASW5F §1 — Longo (2,5 s) com catch-up/teto adiado de 32 s: a janela
        // é entregue inteira (anel+spool), o decodificador recebe tudo e o
        // terminal não vira ERROR por PCM incompleto.
        val relogio = Relogio(0L)
        val s = sessao(
            LiveStreamAgenda.G3, relogio,
            route = LiveRouteCost(900L, "R1"),
        )
        // Cenário do Longo (passadas 49+): teto adiado / catch-up com janelas
        // acima do anel de 30 s.
        s.committer.state.ceilingDeferEpisode = 10
        val bloco = 40_000 // 2,5 s em amostras
        for (i in 0 until 40) s.writePcm16(pcmBytes(bloco)) // 100 s
        relogio.ms = 100_000L
        var viu32 = false
        var guard = 0
        while (guard++ < 40) {
            val p = s.onTick() ?: break
            val leitura = s.readWindowPcmDetailed(p.wsSample, p.weSample, p.padSamples)
            assertTrue(
                "janela ${p.wsSample / 16000.0}-${p.weSample / 16000.0}s inteira (origem=${leitura.origin})",
                leitura.audioCompleto,
            )
            assertEquals(0L, leitura.missingSamples)
            if (p.weSample - p.wsSample == 32L * 16_000L) viu32 = true
            s.onPassCompleted(p, decode("segmento"))
        }
        relogio.ms = 100_000L
        s.requestStop(100_000L)
        guard = 0
        while (!s.isFinalApplied() && guard++ < 20) {
            val p = s.onTick() ?: break
            val leitura = s.readWindowPcmDetailed(p.wsSample, p.weSample, p.padSamples)
            assertTrue("final inteira (origem=${leitura.origin})", leitura.audioCompleto)
            assertEquals(0L, leitura.missingSamples)
            s.onPassCompleted(p, decode("fim"))
        }
        assertTrue("o cenário precisa exercitar janela de 32 s", viu32)
        assertEquals("0 amostras descobertas", 0L, s.uncoveredSamples())
        val rec = s.finalize()
        assertNotEquals(JobTerminalState.ERROR, rec.terminal)
    }

    @Test
    fun varianteAsw6aCeiling28LimitaJanelaEEloFinalAbaixoDe30s() {
        // ASW6A §5.1 — a variante de 28 s cabe em uma passada de encoder de 30 s;
        // o default continua em 32 s (decisão VARIANTE por regressão no replay).
        val relogio = Relogio(0L)
        val s = sessao(
            LiveStreamAgenda.G3, relogio,
            route = LiveRouteCost(900L, "R1"),
            variant = Mutant.ASW6A_CEILING_28,
        )
        s.committer.state.ceilingDeferEpisode = 10
        for (i in 0 until 40) s.writePcm16(pcmBytes(40_000)) // 100 s
        relogio.ms = 100_000L
        var viu28 = false
        var guard = 0
        while (guard++ < 40) {
            val p = s.onTick() ?: break
            assertTrue("janela da variante <= 28 s", p.weSample - p.wsSample <= 28L * 16_000L)
            if (p.weSample - p.wsSample == 28L * 16_000L) viu28 = true
            s.onPassCompleted(p, decode("segmento"))
        }
        assertTrue("a variante precisa exercitar a janela de 28 s", viu28)
        s.requestStop(100_000L)
        guard = 0
        while (!s.isFinalApplied() && guard++ < 20) {
            val p = s.onTick() ?: break
            assertTrue("elo final da variante <= 30 s", p.weSample - p.wsSample <= 30L * 16_000L)
            s.onPassCompleted(p, decode("fim"))
        }
        val rec = s.finalize()
        assertNotEquals(JobTerminalState.ERROR, rec.terminal)
    }

    @Test
    fun cancelamentoViraCancelledSemConfirmarCaudaNemCriarNovoTerminal() {
        val relogio = Relogio(1250L)
        val s = sessao(LiveStreamAgenda.G1, relogio)
        s.writePcm16(pcmBytes(20000))
        val plano = s.onTick()!!
        relogio.ms = 1300L
        // simula o usuário cancelando com a passada ainda em voo
        assertEquals(JobTerminalState.CANCELLED, s.cancel())
        assertTrue(s.isFinalized())
        assertEquals(JobTerminalState.CANCELLED, s.terminalOrNull())
        // resultado atrasado da passada não altera estado/terminal
        assertNull(s.onPassCompleted(plano, decode("oi")))
        assertNull(s.onTick())
        val recibo = s.finalize()
        assertEquals(JobTerminalState.CANCELLED, recibo.terminal)
        assertEquals(1, recibo.terminalCount)
        assertEquals("", recibo.provisionalAtExport)
        assertFalse(s.isFinalApplied())
    }
}
