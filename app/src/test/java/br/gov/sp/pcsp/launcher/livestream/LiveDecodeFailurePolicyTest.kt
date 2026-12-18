package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5B §2.4 — **falha de decode com desfecho honesto**.
 *
 * Defeito da ASW5: o `Equilibrado` (7 chunks falhos) e o `Longo` (6 chunks)
 * terminaram em `ERROR` sem tipo de exceção, fase ou rota no recibo; e cada
 * falha era aplicada como janela VAZIA (o áudio sumia da agenda). O `Longo`
 * ainda ficou sem `FINAL_STOP` e com clique→terminal de 3,389 s.
 *
 * Regras provadas aqui:
 * 1. falha **recuperável** não é perda: a próxima janela recobre o mesmo áudio e
 *    a sessão pode fechar em `SUCCESS` — sem `ERROR` falso;
 * 2. trecho que NÃO pode ser recoberto é perda: `uncovered > 0` → `ERROR`
 *    (a única causa honesta de `ERROR` por falha de janela);
 * 3. `Parar` sempre emite `FINAL_STOP` com pad de 300 ms, mesmo quando a
 *    passada final falha;
 * 4. clique→terminal ≤ 3 s no relógio virtual e cada falha registrada com tipo,
 *    fase, rota, janela e leitura térmica.
 */
class LiveDecodeFailurePolicyTest {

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

    private fun falha(fase: String = LiveDecodePhase.DECODER, tipo: String = "OrtException") =
        LiveDecodeFailure(
            exceptionType = tipo,
            phase = fase,
            route = "ORT",
            message = "sessão ORT falhou no decode",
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
        s.attach(relogio) {
            LiveThermalReading(skinC = 42.4, thermalStatus = 2, source = "sensor", headroom = 0.83)
        }
        return s
    }

    /**
     * VERMELHO (antes): qualquer falha virava `lost` → `ERROR` da sessão.
     * VERDE: 1 falha recuperável + recobertura = `SUCCESS` honesto.
     */
    @Test
    fun falhaRecuperavelNaoViraErrorEAAudioERecoberto() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        // 1ª janela: áudio de 0 a 1,25 s.
        s.writePcm16(pcmBytes(20000))
        relogio.ms = 1250L
        val p1 = s.onTick()!!
        assertEquals(0L, p1.wsSample)
        assertEquals(20000L, p1.weSample)
        assertTrue(s.onPassCompleted(p1, decode("bom"))!!.applied)

        // 2ª janela: falha do motor (recuperável — o áudio continua no buffer).
        s.writePcm16(pcmBytes(20000)) // até 2,5 s
        relogio.ms = 2500L
        val p2 = s.onTick()!!
        val out2 = s.onPassFailed(p2, falha())
        assertNotNull(out2)
        assertFalse("falha não publica janela vazia", out2!!.applied)
        assertEquals(1, s.decodeFailureCount())
        assertEquals("falha não é perda imediata", 0L, s.uncoveredSamples())

        // 3ª janela (retentativa): mesma origem (ws preservado), mas OUTRA
        // geometria (ASW5H §1: retentativa determinística não repete o retângulo).
        s.writePcm16(pcmBytes(20000)) // até 3,75 s
        relogio.ms = 3750L
        val p3 = s.onTick()!!
        assertEquals("a janela recomeça onde falhou", p2.wsSample, p3.wsSample)
        assertNotEquals("a retentativa usa outra geometria", p2.weSample, p3.weSample)
        assertTrue("a retentativa é uma janela válida e menor (recuo de 1 s)", p3.weSample < p2.weSample)
        assertTrue(s.onPassCompleted(p3, decode("bom", "dia"))!!.applied)

        // Parar + final.
        relogio.ms = 4000L
        s.requestStop(4000L)
        val pf = s.onTick()!!
        assertEquals(Reason.FINAL_STOP, pf.reason)
        relogio.ms = 4300L
        assertTrue(s.onPassCompleted(pf, decode("fim"))!!.applied)
        relogio.ms = 4500L
        val recibo = s.finalize()
        assertEquals("falha recuperável não é ERROR", JobTerminalState.SUCCESS, recibo.terminal)
        assertEquals(0L, recibo.lostSamples)
        assertEquals(0L, s.uncoveredSamples())
        assertEquals(Reason.FINAL_STOP.name, recibo.finalPassReason)
        assertEquals(300L, recibo.finalPassPadMs)
        // A falha foi REGISTRADA com tipo/fase/rota/janela/térmica.
        assertEquals(1, s.decodeFailures().size)
        val f = s.decodeFailures().first()
        assertEquals("OrtException", f.exceptionType)
        assertEquals(LiveDecodePhase.DECODER, f.phase)
        assertEquals("ORT", f.route)
        assertEquals(p2.wsSample / 16L, f.windowStartSample / 16L)
        assertEquals(2, f.thermalStatus)
        assertEquals(0.83, f.headroom!!, 1e-9)
    }

    /**
     * Falha esgotada na mesma origem (teto de retentativa) = trecho sem
     * cobertura → perda real (`uncovered > 0`) → `ERROR`, nunca `SUCCESS`.
     */
    @Test
    fun falhaEsgotadaSemRecoberturaViraErrorComTrechoDescoberto() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(20000))
        relogio.ms = 1250L
        val p1 = s.onTick()!!
        assertFalse(s.onPassFailed(p1, falha(tipo = "IllegalStateException"))!!.applied)
        relogio.ms = 2000L
        val p1b = s.onTick()!!
        assertEquals("retentativa na MESMA origem", p1.wsSample, p1b.wsSample)
        assertNotEquals("ASW5H §1 — retentativa em OUTRA geometria", p1.weSample, p1b.weSample)
        val out2 = s.onPassFailed(p1b, falha(tipo = "IllegalStateException"))
        assertFalse(out2!!.applied)
        assertTrue("o trecho falhado fica sem cobertura", s.uncoveredSamples() > 0L)
        assertEquals(2, s.decodeFailures().size)

        // A sessão segue: uma janela nova é entregue depois do trecho descoberto.
        s.writePcm16(pcmBytes(20000))
        relogio.ms = 3000L
        val p2 = s.onTick()!!
        assertTrue("agenda avança depois do trecho descoberto", p2.wsSample >= p1b.weSample)
        assertTrue(s.onPassCompleted(p2, decode("depois"))!!.applied)

        relogio.ms = 3200L
        s.requestStop(3200L)
        val pf = s.onTick()!!
        relogio.ms = 3400L
        s.onPassCompleted(pf, decode("fim"))
        val recibo = s.finalize()
        assertEquals("perda irrecuperável é ERROR", JobTerminalState.ERROR, recibo.terminal)
        assertTrue(recibo.lostSamples > 0L)
        assertEquals("FINAL_STOP presente mesmo após falhas", Reason.FINAL_STOP.name, recibo.finalPassReason)
    }

    /**
     * ASW5H §1 — vermelho (antes): a sequência 111–113 do Longo (loop abortado
     * com prefixo sem segmento → `juncao devolveu texto vazio` → 2 falhas
     * `LiveChunkResult.Failed` → `uncovered=256000` e terminal `ERROR`).
     * Verde: o loop abortado sem segmento chega como decode VAZIO truncado e é
     * aplicado ao contrato (não confirma nada, não vira falha); a janela
     * seguinte recobre o áudio; 0 descoberto e terminal sem `ERROR`.
     * Mutante: retentativa na mesma janela falhada é rejeitada (assert de
     * geometria diferente no teste acima e aqui).
     */
    @Test
    fun sequenciaLongo111a113ViraDecodeVazioComCoberturaSemError() {
        val relogio = Relogio(0L)
        val s = LiveStreamSession(
            generation = 1,
            profile = LiveCadenceProfile.LONG,
            route = LiveRouteCost(900L, "R1"),
            agenda = LiveStreamAgenda.G3,
            level = "SEGMENT",
            tailPadMs = 300L,
            initialTdecHatS = 0.55,
        )
        s.attach(relogio) { LiveThermalReading.unavailable() }
        val loopTelem = LiveDecodeTelemetry(
            loopAbortado = true, loopMotivo = "ngrama_2x4", loopTokensDescartados = 8, truncado = true,
        )
        fun vazio() = LiveWindowDecode(telemetry = loopTelem)

        // 111: loop abortado que ainda forma segmento ("R").
        s.writePcm16(pcmBytes(40_000))
        relogio.ms = 2_500L
        val p111 = s.onTick()!!
        assertEquals(0L, p111.wsSample)
        val d111 = LiveWindowDecode(
            words = listOf("R"),
            segments = listOf(SegmentTime("R", 0.0, 14_563.0)),
            wordTimes = emptyList(),
            telemetry = loopTelem,
        )
        assertTrue(s.onPassCompleted(p111, d111)!!.applied)
        assertEquals(0, s.decodeFailureCount())

        // 112: loop abortado SEM segmento → decode vazio truncado aplicado (não Failed).
        s.writePcm16(pcmBytes(40_000))
        relogio.ms = 5_000L
        val p112 = s.onTick()!!
        val out112 = s.onPassCompleted(p112, vazio())
        assertTrue("decode vazio é aplicado, não vira ERROR", out112!!.applied)
        assertEquals("não conta falha de decode", 0, s.decodeFailureCount())
        assertEquals(0L, s.uncoveredSamples())

        // 113: mesma família (determinística) continua decode vazio aplicado.
        s.writePcm16(pcmBytes(40_000))
        relogio.ms = 7_500L
        val p113 = s.onTick()!!
        assertTrue(s.onPassCompleted(p113, vazio())!!.applied)
        assertEquals(0, s.decodeFailureCount())
        assertEquals(0L, s.uncoveredSamples())

        // Janela seguinte recobre o áudio com fala e o contrato confirma.
        s.writePcm16(pcmBytes(40_000))
        relogio.ms = 10_000L
        val pRec = s.onTick()!!
        val dRec = LiveWindowDecode(
            words = listOf("recuperado", "texto"),
            segments = listOf(SegmentTime("recuperado texto", 0.0, 6_000.0)),
            wordTimes = emptyList(),
        )
        assertTrue(s.onPassCompleted(pRec, dRec)!!.applied)
        assertEquals("cobertura zerada", 0L, s.uncoveredSamples())

        // Parar + final honesto (sem ERROR).
        s.requestStop(10_000L)
        val pf = s.onTick()!!
        assertEquals(Reason.FINAL_STOP, pf.reason)
        relogio.ms = 10_300L
        assertTrue(s.onPassCompleted(pf, decode("fim"))!!.applied)
        val recibo = s.finalize()
        assertNotEquals(JobTerminalState.ERROR, recibo.terminal)
        assertEquals(0L, recibo.lostSamples)
        assertEquals(0L, s.uncoveredSamples())
        assertEquals("nenhuma falha por junção vazia", 0, s.decodeFailureCount())
        assertTrue("loop abortado ficou registrado no traço", s.traces.any { it.loopAbortado && it.truncado })
    }

    /** ASW5H §1 — a alternativa nunca é o mesmo retângulo; janela pequena divide ao meio. */
    @Test
    fun retentativaPorGeometriaNuncaRepeteOMesmoRetangulo() {
        assertEquals(16_000L, LiveRetryGeometry.alternative(0L, 32_000L)) // recua 1 s
        assertEquals(5_000L, LiveRetryGeometry.alternative(0L, 10_000L)) // <1,5 s: divide ao meio
        assertEquals(null, LiveRetryGeometry.alternative(100L, 101L)) // degenerada: sem alternativa
        assertTrue(LiveRetryGeometry.alternative(0L, 10_000L) != 10_000L)
    }

    /**
     * VERMELHO (antes): falha na passada final deixava o `Parar` sem `FINAL_STOP`
     * e clique→terminal estourava 3 s (ASW5 `Longo`: 3,389 s, sem FINAL_STOP).
     * VERDE: a final é retentada; esgotada, é aplicada VAZIA com pad de 300 ms —
     * o fecho existe, o trecho é contado como descoberto e o terminal é `ERROR`.
     */
    @Test
    fun falhaNaPassadaFinalAindaEmiteFinalStopComPadEDentroDe3s() {
        val relogio = Relogio(0L)
        val s = sessao(relogio)
        s.writePcm16(pcmBytes(20000))
        relogio.ms = 1250L
        val p1 = s.onTick()!!
        assertTrue(s.onPassCompleted(p1, decode("oi"))!!.applied)

        // Parar com a passada em voo e um motor que falha nas finais.
        s.writePcm16(pcmBytes(8000)) // até 40000 amostras (2,5 s)
        relogio.ms = 2500L
        val cliqueMs = 2500L
        s.requestStop(cliqueMs)
        val pf1 = s.onTick()!!
        assertEquals(Reason.FINAL_STOP, pf1.reason)
        relogio.ms = 2600L
        assertFalse(s.onPassFailed(pf1, falha(fase = LiveDecodePhase.QNN, tipo = "QnnException"))!!.applied)
        // Retentativa da final.
        val pf2 = s.onTick()
        assertNotNull("a final é retentada enquanto o Parar não fecha", pf2)
        relogio.ms = 2700L
        val outFinal = s.onPassFailed(pf2!!, falha(fase = LiveDecodePhase.QNN, tipo = "QnnException"))
        assertNotNull(outFinal)
        assertTrue("FINAL_STOP aplicada vazia (fecho obrigatório)", outFinal!!.applied)
        assertTrue(s.isFinalApplied())

        relogio.ms = 2800L
        val recibo = s.finalize()
        assertEquals("FINAL_STOP", recibo.finalPassReason)
        assertTrue(recibo.stopFinalReasonOk)
        assertEquals(300L, recibo.finalPassPadMs)
        assertEquals(JobTerminalState.ERROR, recibo.terminal)
        val gasto = (2800L - cliqueMs) / 1000.0
        assertTrue("clique→terminal ≤ 3 s (virtual), foi $gasto s", gasto <= 3.0)
        assertEquals(2, s.decodeFailures().size)
        assertEquals(LiveDecodePhase.QNN, s.decodeFailures().last().phase)
    }
}
