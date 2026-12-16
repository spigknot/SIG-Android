package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW4 — testes dos seams novos (`LiveStreamCommitter`, passada em voo de
 * 250 ms, terminais tipados e recibo do Parar).
 *
 * Os casos de CONTEÚDO (regras, limiares, mutantes) são os da suíte portada
 * (`LiveStreamReferenceSuiteTest`); aqui se prova a fachada: terminal tipado,
 * recibo com os fatos da ESPEC §3.3/§3.5 e a política do clique.
 */
class LiveStreamCommitterTest {

    /** Um `FINAL_STOP` curto com pad confirma a fala inteira (caso F4 da referência). */
    private fun finalStopShort(): LiveStreamCommitter {
        val c = LiveStreamCommitter(generation = 7)
        val words = listOf("ultima", "palavra", "fim")
        c.onPass(
            inp(
                words, 5000, 9000, Reason.FINAL_STOP, "SEGMENT",
                gen = 7, decodeEndMs = 9000, pad = true,
            ),
        )
        return c
    }

    @Test
    fun finalizeDevolveTerminalTipadoEIntegral() {
        val c = finalStopShort()
        assertEquals(JobTerminalState.SUCCESS, c.finalize())
        assertEquals("ultima palavra fim", c.committedText())
        assertEquals(3, c.committedWords().size)
    }

    @Test
    fun loopRetidoProduzPartialHonestoNoRecibo() {
        // Mesmo caso F2 da referência: raw "oi ruido x4" no FINAL_STOP com a guarda ligada.
        val words = listOf("oi", "ruido", "ruido", "ruido", "ruido")
        val c = LiveStreamCommitter(generation = 1)
        c.onPass(
            PassInput(
                generation = 1,
                wsSample = 0L,
                weSample = 3000L * 16,
                words = words,
                segments = listOf(SegmentTime(words.joinToString(" "), 0.0, 2900.0)),
                reason = Reason.FINAL_STOP,
                declaredLevel = "SEGMENT",
                decodeEndSample = 3000L * 16,
                decodeHadPad = true,
            ),
        )
        val terminal = c.finalize()
        assertEquals(JobTerminalState.PARTIAL, terminal)
        val receipt = c.receipt()
        assertEquals(JobTerminalState.PARTIAL, receipt.terminal)
        assertEquals(1, receipt.terminalCount)
        assertEquals("", receipt.provisionalAtExport)
        assertEquals(1, receipt.committedWords)
        assertEquals(4, receipt.unresolvedDropped)
        assertEquals("oi", receipt.committedText)
    }

    @Test
    fun reciboRegistraGeometriaDaPassadaFinal() {
        val c = finalStopShort()
        val terminal = c.finalize()
        val receipt = c.receipt(
            clickToTerminalS = 1.234,
            finalPass = LiveFinalPassInfo(
                audioEndSample = 9000L * 16,
                windowEndSampleExact = 9000L * 16,
                padMs = 300,
                committedPrefixCut = 2,
                seq = 11,
            ),
        )
        assertEquals(terminal, receipt.terminal)
        assertEquals(9000L * 16, receipt.finalAudioEndSample)
        assertEquals(300L, receipt.finalPassPadMs)
        assertEquals(2, receipt.finalCommittedPrefixCut)
        assertEquals(11, receipt.finalPassSeq)
        assertEquals("FINAL_STOP", receipt.finalPassReason)
        assertTrue(receipt.stopFinalReasonOk)
        assertEquals(1.234, receipt.clickToTerminalS, 1e-9)
        assertFalse(receipt.inflightAtClick)
        assertEquals("SEM_PASSADA_EM_VOO", receipt.inflightReason)
    }

    @Test
    fun cancelamentoViraCancelledSemConfirmarTextoNovo() {
        val c = finalStopShort()
        assertEquals(JobTerminalState.CANCELLED, c.cancel())
        assertEquals(JobTerminalState.CANCELLED, c.terminalOrNull())
        // Cancelar depois de finalizado não troca o terminal (I5).
        assertEquals(JobTerminalState.CANCELLED, c.cancel())
        assertEquals(1, c.receipt().terminalCount)
    }

    @Test
    fun perdaDeAmostrasViraErrorNuncaSucesso() {
        val c = finalStopShort()
        assertEquals(JobTerminalState.ERROR, c.finalize(lostSamples = 320L))
        assertEquals(JobTerminalState.ERROR, c.receipt().terminal)
    }

    @Test
    fun terminalAntesDeFinalizarEhNulo() {
        val c = LiveStreamCommitter()
        assertNull(c.terminalOrNull())
        // Sessão vazia sem fala é NO_SPEECH honesto (não SUCCESS nem null).
        assertEquals(JobTerminalState.NO_SPEECH, c.finalize())
        assertEquals(JobTerminalState.NO_SPEECH, c.receipt().terminal)
    }

    // ---------------- passada em voo no clique (250 ms) ----------------

    private fun reuseOk() = ReuseDecision(
        allowed = true, deny = emptyList(), residualSamples = 0L,
        coverageStart = 0L, coverageEnd = 9000L * 16, padSamples = 300L * 16,
    )

    private fun reuseDenied() = ReuseDecision(
        allowed = false, deny = listOf("RESIDUAL_NAO_ZERO:320"), residualSamples = 320L,
        coverageStart = 0L, coverageEnd = 8000L * 16, padSamples = 0L,
    )

    @Test
    fun semPassadaEmVooNaoEsperaENaoDescarta() {
        val plan = planStopClick(inflightPresent = false, inflightElapsedMs = null)
        assertEquals(0L, plan.waitMs)
        assertFalse(plan.reuseInflight)
        assertFalse(plan.discardInflight)
        assertEquals("SEM_PASSADA_EM_VOO", plan.reason)
        assertEquals(LiveInflightReceipt.absent(), plan.receipt)
    }

    @Test
    fun passadaEmVooQueTerminaDentroDe250msEReutilizada() {
        val plan = planStopClick(inflightPresent = true, inflightElapsedMs = 120L, reuseDecision = reuseOk())
        assertTrue(plan.reuseInflight)
        assertFalse(plan.discardInflight)
        assertEquals(130L, plan.waitMs)
        assertEquals("REUSO_OK", plan.reason)
        assertTrue(plan.receipt.atClick)
        assertTrue(plan.receipt.reused)
    }

    @Test
    fun passadaEmVooComConteudoRecusadoNaoEhPromovida() {
        val plan = planStopClick(inflightPresent = true, inflightElapsedMs = 50L, reuseDecision = reuseDenied())
        assertFalse(plan.reuseInflight)
        assertTrue(plan.discardInflight)
        assertTrue(plan.reason.startsWith("REUSO_RECUSADO:"))
        assertTrue(plan.reason.contains("RESIDUAL_NAO_ZERO"))
    }

    @Test
    fun passadaEmVooQuePassaDe250msEhDescartada() {
        val plan = planStopClick(inflightPresent = true, inflightElapsedMs = 251L, reuseDecision = reuseOk())
        assertFalse(plan.reuseInflight)
        assertTrue(plan.discardInflight)
        assertEquals(LIVE_INFLIGHT_WAIT_MS, plan.waitMs)
        assertEquals("NAO_CONCLUIU_EM_250MS", plan.reason)
        assertFalse(plan.receipt.reused)
    }

    @Test
    fun passadaEmVooSemDecisaoDeConteudoEhDescartada() {
        val plan = planStopClick(inflightPresent = true, inflightElapsedMs = 10L, reuseDecision = null)
        assertFalse(plan.reuseInflight)
        assertTrue(plan.discardInflight)
        assertEquals("SEM_EQUIVALENCIA_FECHAMENTO", plan.reason)
    }

    @Test
    fun limiteDe250msEhExatamente250() {
        val dentro = planStopClick(true, LIVE_INFLIGHT_WAIT_MS, reuseOk())
        assertTrue(dentro.reuseInflight)
        assertEquals(0L, dentro.waitMs)
    }

    // ---------------- decodificador de janela e terminal ----------------

    @Test
    fun passInputDoDecoderPreservaGeometriaETempos() {
        val decode = LiveWindowDecode(
            words = listOf("A", "viatura"),
            segments = listOf(SegmentTime("A viatura", 0.0, 900.0)),
            wordTimes = listOf(SegmentTime("A", 0.0, 200.0), SegmentTime("viatura", 300.0, 900.0)),
        )
        val input = livePassInput(decode, wsSample = 1000L * 16, weSample = 2000L * 16, level = "WORD")
        assertEquals(1000L * 16, input.wsSample)
        assertEquals(2000L * 16, input.weSample)
        assertEquals(listOf("A", "viatura"), input.words)
        assertEquals(2, input.wordTimes.size)
        assertEquals("WORD", input.declaredLevel)
        assertEquals(Reason.STREAMING, input.reason)
    }

    @Test
    fun mapeamentoDeTerminalCobreOsCincoEstadosSemMagia() {
        assertEquals(JobTerminalState.SUCCESS, LiveTerminalMap.fromWire("SUCCESS"))
        assertEquals(JobTerminalState.PARTIAL, LiveTerminalMap.fromWire("PARTIAL"))
        assertEquals(JobTerminalState.NO_SPEECH, LiveTerminalMap.fromWire("no_speech"))
        assertEquals(JobTerminalState.CANCELLED, LiveTerminalMap.fromWire("CANCELLED"))
        assertEquals(JobTerminalState.ERROR, LiveTerminalMap.fromWire("ERROR"))
        assertNull(LiveTerminalMap.fromWire("algo-desconhecido"))
        assertNull(LiveTerminalMap.fromWire(null))
    }

    @Test
    fun terminalDoProdutoConhecePartial() {
        assertNotNull(JobTerminalState.fromWire("PARTIAL"))
        assertEquals(JobTerminalState.PARTIAL, JobTerminalState.fromWire("partial"))
    }
}
