package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveDecodeTelemetry
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveStreamAgenda
import br.gov.sp.pcsp.launcher.livestream.LiveStreamClock
import br.gov.sp.pcsp.launcher.livestream.LiveStreamSession
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5F §2.2 — no caminho AO VIVO, a repetição degenerada do decoder na NPU
 * (classe DEF-ORT-004) é abortada em ≤4 repetições pelo detector, SEM refazer
 * a janela na CPU; o Parar fecha em ≤3 s no relógio virtual. O estouro do
 * cache que acontece sem loop detectado (texto legítimo longo) mantém a volta
 * para a CPU, com contagem própria.
 */
class WhisperOrtHtpLiveLoopTest {

    private val vocab = 51_866

    private class EncoderFake : WhisperOrtHtpSessao {
        override fun rodar(entrada: ByteArray): ByteArray = ByteArray(8)
        override fun close() {}
    }

    private class ProjetorFake : WhisperOrtHtpProjetorSessao {
        override fun rodar(codigos: ByteArray): Map<String, ByteArray> =
            (0 until 4).flatMap { listOf("k_cache_cross_$it", "v_cache_cross_$it") }
                .associateWith { ByteArray(4) }
        override fun close() {}
    }

    /** Decoder HTP cujos logits (uint16) têm pico em nextFor(token). */
    private class DecoderHtp(private val nextFor: (Int) -> Int) : WhisperOrtHtpDecoderSessao {
        var passos = 0
        override fun abrir(cruzadas: Map<String, ByteArray>) {}
        override fun passo(token: Int, posicao: Int): ByteArray {
            passos += 1
            val pico = nextFor(token)
            val bytes = ByteArray(51_866 * 2)
            bytes[2 * pico] = (0xFFFF and 0xFF).toByte()
            bytes[2 * pico + 1] = ((0xFFFF ushr 8) and 0xFF).toByte()
            return bytes
        }
        override fun close() {}
    }

    /** Backend CPU falso: só devolve EOS e conta a carga/uso. */
    private class CpuFake : WhisperOrtBackend {
        var aberturas = 0
        override fun encode(logMel: FloatArray): FloatArray = FloatArray(0)
        override fun start(hidden: FloatArray, prompt: IntArray): FloatArray {
            aberturas += 1
            val l = FloatArray(51_866)
            l[WhisperOrtPrompt.END_OF_TEXT] = 10f
            return l
        }
        override fun step(token: Int): FloatArray {
            val l = FloatArray(51_866)
            l[WhisperOrtPrompt.END_OF_TEXT] = 10f
            return l
        }
        override fun close() {}
    }

    private fun tokenizerLive(): WhisperOrtTokenizer = WhisperOrtTokenizer.fromSubset(
        mapOf("o" to 1, "que" to 2, "e" to 3, "inicio" to 4, "do" to 5, "uso" to 6),
        specialIds = (50257 until 51866).toSet(),
        eosId = WhisperOrtPrompt.END_OF_TEXT,
    )

    private fun policyLive() = WhisperOrtGenerationPolicy(
        prompt = WhisperOrtPrompt.portugueseWithTimestamps(),
        transcribeTokenId = WhisperOrtPrompt.TRANSCRIBE,
        translateTokenId = WhisperOrtPrompt.TRANSLATE,
        timestampMode = true,
        config = WhisperOrtGenerationConfig(
            suppressTokens = emptySet(),
            beginSuppressTokens = emptySet(),
            maxLength = 448,
            eosTokenId = WhisperOrtPrompt.END_OF_TEXT,
            decoderStartTokenId = WhisperOrtPrompt.START_OF_TRANSCRIPT,
        ),
    )

    /** Loop DEF-ORT-004: "inicio do uso" + "o que é" repetido sem fim. */
    private fun nextLoop(token: Int): Int = when (token) {
        WhisperOrtPrompt.TRANSCRIBE -> 50_365 // <|0.00|> (primeiro token em timestampMode)
        50_365 -> 4
        4 -> 5
        5 -> 6
        6 -> 1
        1 -> 2
        2 -> 3
        3 -> 1
        else -> 1
    }

    private data class Execucao(
        val geracao: WhisperOrtGeneration,
        val loop: WhisperOrtHtpLoopBackend,
        val cpu: CpuFake,
        val cpuLoads: Int,
        val custoS: Double,
    )

    private fun executar(
        guard: WhisperOrtLiveLoopGuard?,
        duracaoMs: Long = 20_000L,
        limiteHtp: Int = WhisperOrtHtpContrato.POSICOES_CACHE_SELF,
        nextFor: (Int) -> Int = ::nextLoop,
    ): Execucao {
        val cpu = CpuFake()
        var cargas = 0
        val loop = WhisperOrtHtpLoopBackend(
            encoder = EncoderFake(),
            projetor = ProjetorFake(),
            decoder = DecoderHtp(nextFor),
            decodersCpu = {
                cargas += 1
                cpu
            },
            limiteHtp = limiteHtp,
        )
        val gen = WhisperOrtGenerator(tokenizerLive(), policyLive())
        val r = gen.generate(
            loop, FloatArray(0),
            liveLoop = guard,
            duracaoJanelaMs = duracaoMs,
        )
        return Execucao(r, loop, cpu, cargas, if (cargas > 0 || cpu.aberturas > 0) 9.0 else 0.2)
    }

    @Test
    fun repeticaoDegeneradaAbortaEmQuatroRepeticoesSemCpu() {
        val ex = executar(WhisperOrtLiveLoopGuard(), duracaoMs = 20_000L)
        assertEquals(WhisperOrtStopReason.LOOP_ABORTED, ex.geracao.stopReason)
        assertNotNull(ex.geracao.loopAbort)
        assertEquals("aborto em ≤4 repetições", 4, ex.geracao.loopAbort!!.repeticoes)
        assertEquals(3, ex.geracao.loopAbort!!.nGrama)
        assertTrue("prefixo antes da repetição preservado", ex.geracao.tokens.isNotEmpty())
        assertEquals("sem volta à CPU", 0, ex.loop.voltasCpu)
        assertEquals("sem carga dos decoders CPU", 0, ex.cpuLoads)
        assertEquals(0, ex.cpu.aberturas)
        assertFalse(ex.loop.decodersCpuCarregados())
        assertTrue("custo baixo", ex.custoS < 1.0)
        val telem = ex.loop.telemetriaJanela
        assertFalse("sem estouro de cache", telem.voltasCpuLimiteSemLoop > 0)
    }

    @Test
    fun pararFechaEmAte3sNoRelogioVirtualComLoopAbortado() {
        val relogio = object : LiveStreamClock {
            var ms = 20_000L
            override fun nowMs(): Long = ms
        }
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
        s.attach(relogio, { LiveThermalReading.unavailable() })
        s.writePcm16(pcmBytes(20 * 16_000))
        s.requestStop(20_000L)
        val plano = s.onTick()!!
        val ex = executar(WhisperOrtLiveLoopGuard(), duracaoMs = 20_000L)
        val telem = ex.loop.telemetriaJanela.copy(
            loopAbortado = ex.geracao.loopAbort != null,
            loopMotivo = ex.geracao.loopAbort?.motivo,
            loopTokensDescartados = ex.geracao.loopAbort?.descartados ?: 0,
            truncado = ex.geracao.truncated,
        )
        val dec = LiveWindowDecode(
            words = ex.geracao.text.split(Regex("\\s+")).filter { it.isNotBlank() },
            segments = emptyList(),
            wordTimes = emptyList(),
            telemetry = telem,
        )
        relogio.ms += (ex.custoS * 1000).toLong()
        val out = s.onPassCompleted(plano, dec, decodeSecondsOverride = ex.custoS)
        assertNotNull(out)
        assertTrue(out!!.applied)
        val rec = s.finalize()
        assertTrue("Parar ≤3 s: ${rec.clickToTerminalS}", rec.clickToTerminalS <= 3.0)
        assertTrue("receipt registra loop abortado", dec.telemetry!!.loopAbortado)
        assertEquals(4, dec.telemetry!!.loopTokensDescartados / 3)
    }

    @Test
    fun pararLegadoSemGuardaPassaDe3sEPedeCpu() {
        // Vermelho da ASW5F: o MESMO fluxo de Parar, sem teto/detector, mantém
        // o loop de 444 palavras, refaz a janela na CPU (9 s) e o Parar passa
        // de 3 s no relógio virtual.
        val relogio = object : LiveStreamClock {
            var ms = 20_000L
            override fun nowMs(): Long = ms
        }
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
        s.attach(relogio, { LiveThermalReading.unavailable() })
        s.writePcm16(pcmBytes(20 * 16_000))
        s.requestStop(20_000L)
        val plano = s.onTick()!!
        val ex = executar(
            WhisperOrtLiveLoopGuard(limitarTeto = false, detectarLoop = false),
            duracaoMs = 20_000L,
        )
        val dec = LiveWindowDecode(
            words = ex.geracao.text.split(Regex("\\s+")).filter { it.isNotBlank() },
            segments = emptyList(),
            wordTimes = emptyList(),
            telemetry = ex.loop.telemetriaJanela,
        )
        relogio.ms += (ex.custoS * 1000).toLong()
        s.onPassCompleted(plano, dec, decodeSecondsOverride = ex.custoS)
        val rec = s.finalize()
        assertTrue("CPU chamada no legado", ex.cpu.aberturas > 0)
        assertTrue("Parar >3 s no legado: ${rec.clickToTerminalS}", rec.clickToTerminalS > 3.0)
    }

    private fun pcmBytes(samples: Int): ByteArray = ByteArray(samples * 2) { 1 }

    @Test
    fun semDetectorNaoAbortaCedo() {
        // Mutante "sem detector" (teto mantido): o loop NÃO é abortado em ≤4
        // repetições; para no teto de tokens (MAX_TOKENS).
        val ex = executar(WhisperOrtLiveLoopGuard(detectarLoop = false), duracaoMs = 20_000L)
        assertEquals(WhisperOrtStopReason.MAX_TOKENS, ex.geracao.stopReason)
        assertNull(ex.geracao.loopAbort)
        assertEquals(150, ex.geracao.tokens.size) // 20 s × 7,5
    }

    @Test
    fun semGuardaPelaHtpCaiNaCpuECustoDe9s() {
        // Vermelho (comportamento anterior à ASW5F): sem teto nem detector a
        // repetição estoura o cache de 199, refaz a janela na CPU e custa 9 s
        // (o Parar passaria de 3 s no relógio virtual).
        val ex = executar(
            WhisperOrtLiveLoopGuard(limitarTeto = false, detectarLoop = false),
            duracaoMs = 20_000L,
        )
        assertTrue("CPU chamada", ex.cpu.aberturas > 0)
        assertEquals("uma volta por janela", 1, ex.loop.voltasCpu)
        assertTrue("decoders CPU carregados", ex.cpuLoads > 0 || ex.loop.decodersCpuCarregados())
        assertEquals("custo de referência 9 s", 9.0, ex.custoS, 1e-9)
        assertTrue("Parar passaria de 3 s", ex.custoS > 3.0)
        assertTrue("contagem própria da volta por estouro", ex.loop.telemetriaJanela.voltasCpuLimiteSemLoop >= 1)
    }

    @Test
    fun estouroSemLoopDetectadoMantemCpuComContagemPropria() {
        // Texto legítimo longo (sem repetição): limite artificial de cache
        // menor que o teto de tokens → volta à CPU mantida e contada à parte.
        val nextDistinto = { token: Int ->
            when {
                token == WhisperOrtPrompt.TRANSCRIBE -> 50_365 // primeiro token: timestamp
                token == 50_365 -> 10
                token in 10..49 -> token + 1
                else -> WhisperOrtPrompt.END_OF_TEXT
            }
        }
        val ex = executar(WhisperOrtLiveLoopGuard(), duracaoMs = 20_000L, limiteHtp = 40, nextFor = nextDistinto)
        assertNull("texto legítimo não é loop", ex.geracao.loopAbort)
        assertTrue(ex.cpu.aberturas > 0)
        assertEquals(1, ex.loop.voltasCpu)
        val t = ex.loop.telemetriaJanela
        assertEquals("volta por limite sem loop contada à parte", 1, t.voltasCpuLimiteSemLoop)
        assertEquals(1, t.voltasCpu)
    }
}
