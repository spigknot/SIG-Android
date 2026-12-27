package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import br.gov.sp.pcsp.launcher.PreviewBlockSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-6C §2 — contraprovas da preservação de fala.
 *
 * A regra de energia só organiza cortes/prioridade: NÃO pode dar baixa
 * definitiva em áudio incerto. Só PCM integralmente zerado (inclusive as
 * amostras fora do último quadro completo) pode nascer NO_SPEECH sem porta.
 * Os estímulos sintéticos provam a DECISÃO; a fala real com referência e
 * controle Silero é medida no replay de motor real (INT6C).
 */
class Int6CPreservacaoFalaTest {

    private fun tmp(): File = Files.createTempDirectory("int6c-").toFile()

    private fun pcmBytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Sinal de RMS constante (alterna +amp/-amp): dBFS igual ao piso ⇒ energia não vê fala. */
    private fun constRms(frames: Int, amp: Int): ShortArray =
        ShortArray(frames * 320) { i -> if (i % 2 == 0) amp.toShort() else (-amp).toShort() }

    private fun silence(frames: Int): ShortArray = ShortArray(frames * 320)

    /** Fala sintética com quedas a cada 4º quadro (mesma do Asw7e2SessaoInteiraTest). */
    private fun speechLike(frames: Int, amp: Int = 6_000, low: Int = 100): ShortArray =
        ShortArray(frames * 320) { i ->
            val f = i / 320
            val a = if (f % 4 == 3) low else amp
            (if (i % 2 == 0) a else -a).toShort()
        }

    private fun concat(vararg parts: ShortArray): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var off = 0
        for (p in parts) { System.arraycopy(p, 0, out, off, p.size); off += p.size }
        return out
    }

    /** Estimulo 2: ruído estável (±1000) com 6 quadros (120 ms) só 5 dB acima. */
    private fun stableNoiseWithShortSpeech(frames: Int = 1000): ShortArray {
        val noise = constRms(frames, 1000)
        val speech = constRms(6, 1800)
        System.arraycopy(speech, 0, noise, 500 * 320, speech.size)
        return noise
    }

    private class CountingGate(private val outcome: PreviewBlockGateOutcome) : PreviewBlockSpeechGate {
        val calls = AtomicInteger()
        val keys: MutableList<Pair<Long, Long>> = java.util.Collections.synchronizedList(ArrayList())
        override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation {
            keys.add(wsSample to weSample)
            calls.incrementAndGet()
            return PreviewBlockGateEvaluation(outcome, 0.01)
        }
    }

    private class ScriptedEngine(private val script: List<PreviewBlockDecode>) : PreviewBlockEngine {
        val calls = AtomicInteger()
        override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode {
            val n = calls.incrementAndGet()
            return script.getOrElse(n - 1) { script.last() }
        }
        override fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode = decodeLiveBlock(record)
    }

    private class IndexEngine : PreviewBlockEngine {
        val calls = AtomicInteger()
        override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode {
            calls.incrementAndGet()
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${record.index}", route = "mesma-rota")
        }
        override fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode = decodeLiveBlock(record)
    }

    private class StubPreview : PreviewBlockPreviewEngine {
        override fun isFinalized(): Boolean = false
        override fun isStopRequested(): Boolean = false
        override fun isFinalApplied(): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun capturedSamples(): Long = 0L
        override fun onTick(): LivePassPlan? = null
        override fun traces(): List<LiveStreamTrace> = emptyList()
        override fun onPassCompleted(
            plan: LivePassPlan,
            decode: LiveWindowDecode,
            preempted: Boolean,
            decodeStartedAtMs: Long?,
        ): LivePassOutcome? = null
        override fun onPassFailed(plan: LivePassPlan, failure: LiveDecodeFailure): LivePassOutcome? = null
        override fun requestStop(atMs: Long) {}
        override fun noteSourceFailure() {}
        override fun cancel() {}
        override fun readWindowPcmDetailed(
            wsSample: Long,
            weSample: Long,
            padSamples: Long,
        ): LivePcmWindowRead = LivePcmWindowRead(
            bytes = ByteArray(0), requestedBytes = 0L, deliveredBytes = 0L,
            requestedSamples = 0L, deliveredSamples = 0L, padSamples = 0L,
            origin = "teste", alignment = "ok", audioCompleto = false,
            retainedFromSample = 0L, retainedToSample = 0L,
        )
    }

    private fun orchestrator(
        session: PreviewBlockSession,
        engine: PreviewBlockEngine,
        stopGateTimeoutMs: Long = PreviewBlockSession.STOP_GATE_TIMEOUT_MS,
    ): PreviewBlockOrchestrator = PreviewBlockOrchestrator(
        session = session,
        preview = StubPreview(),
        blockEngine = engine,
        previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
        clockMs = { System.nanoTime() / 1_000_000L },
        idleSleepMs = 0L,
        stopGateTimeoutMs = stopGateTimeoutMs,
    )

    private fun session(cache: File, id: String, gate: PreviewBlockSpeechGate?): PreviewBlockSession =
        PreviewBlockSession(
            cache, id,
            speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
            gate = gate,
            previewProbesEnabled = false,
        )

    /** 1) RMS constante desde a amostra 0 + porta injetada Speech não pode virar NO_SPEECH. */
    @Test(timeout = 30_000)
    fun rmsConstanteDesdeOInicioVaiAPortaENaoViraNoSpeechSemConfirmacao() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Speech)
        val s = session(cache, "int6c-rms-constante", gate)
        try {
            val pcm = constRms(1000, 1500) // 20 s: teto de 20 s corta o bloco
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val bloquim = s.blocksSnapshot()
            assertTrue("o teto deve emitir bloco: ${bloquim.map { it.index to it.state }}", bloquim.isNotEmpty())
            val b = bloquim.first()
            assertTrue("RMS constante não é silêncio provável", b.state != PreviewBlockState.NO_SPEECH)
            assertEquals("o teto fecha em [0, 288000): veio ${b.wsSample}-${b.weSample}", 0L, b.wsSample)
            assertEquals(288_000L, b.weSample)
            val rec = s.nextPending(waitForGate = true, waitTimeoutMs = 5_000L)
            assertNotNull("bloco com porta Speech tem de ir ao motor", rec)
            assertTrue("porta chamada no intervalo certo: ${gate.keys}", gate.keys.contains(0L to 288_000L))
            val after = s.completeDecode(
                rec!!.index,
                PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "texto-rms", route = "mesma-rota"),
            )
            assertEquals(PreviewBlockState.SUCCESS, after.state)
            assertEquals("texto-rms", after.text)
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** 2) Fala curta em ruído estável não pode ser descartada por ausência de contraste de energia. */
    @Test(timeout = 30_000)
    fun falaCurtaEmRuidoEstavelNaoViraNoSpeechSemConfirmacao() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Speech)
        val s = session(cache, "int6c-curta-ruido", gate)
        try {
            val pcm = stableNoiseWithShortSpeech()
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val b = s.blocksSnapshot().first()
            assertTrue("ruído/fala curta não é silêncio provável", b.state != PreviewBlockState.NO_SPEECH)
            assertEquals(288_000L, b.weSample)
            val rec = s.nextPending(waitForGate = true, waitTimeoutMs = 5_000L)
            assertNotNull("bloco ruído+fala curta tem de ir ao motor", rec)
            assertTrue("porta chamada no intervalo certo: ${gate.keys}", gate.keys.contains(0L to 288_000L))
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** 3) Cauda com amostras não nulas FORA do último quadro completo não é silêncio. */
    @Test(timeout = 30_000)
    fun caudaComAmostrasNaoNulasForaDoUltimoQuadroCompletoVaiAPorta() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Speech)
        val engine = IndexEngine()
        val s = session(cache, "int6c-cauda-fora-quadro", gate)
        try {
            // 2 s de zeros (100 quadros completos) + 100 amostras não nulas (fora de quadro).
            val pcm = concat(silence(100), constRms(1, 300).copyOf(100))
            val total = pcm.size.toLong()
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val plan = s.onStop(total, inFlightRemainingMs = 0.0)
            assertNotNull(plan)
            val b = s.blocksSnapshot().last()
            assertTrue("amostra não nula fora do quadro completo não é silêncio", b.state != PreviewBlockState.NO_SPEECH)
            assertEquals(total, b.weSample)
            val orch = orchestrator(s, engine)
            orch.drainStopTail()
            if (s.conclusionPending()) orch.runConclusion()
            assertTrue("porta chamada na cauda correta: ${gate.keys}", gate.keys.contains(0L to total))
            assertEquals("cauda com fala decodifica uma vez", 1, engine.calls.get())
            assertEquals(PreviewBlockState.SUCCESS, s.blocksSnapshot().last().state)
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** Controle: silêncio digital integral (inclusive sobras) continua sem porta e sem motor. */
    @Test(timeout = 30_000)
    fun silencioDigitalIntegralInclusiveSobraNasceNoSpeechSemPortaNemMotor() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Speech)
        val engine = IndexEngine()
        val s = session(cache, "int6c-silencio-digital", gate)
        try {
            val pcm = concat(silence(100), silence(1).copyOf(100))
            val total = pcm.size.toLong()
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val plan = s.onStop(total, inFlightRemainingMs = 0.0)
            assertNotNull(plan)
            val b = s.blocksSnapshot().last()
            assertEquals("PCM integral zerado é silêncio provável", PreviewBlockState.NO_SPEECH, b.state)
            assertEquals(PreviewBlockState.NO_SPEECH, b.state)
            orchestrator(s, engine).drainStopTail()
            assertEquals("porta não é chamada para silêncio digital", 0, gate.calls.get())
            assertEquals("motor não é chamado para silêncio digital", 0, engine.calls.get())
            assertNull(s.nextStopTailPending())
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** Controle: silêncio digital por EOF e por teto também não chama porta nem motor. */
    @Test(timeout = 30_000)
    fun silencioDigitalNoEofETetoNaoChamaPortaNemMotor() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Speech)
        val engine = IndexEngine()
        val s = session(cache, "int6c-silencio-eof-teto", gate)
        try {
            val pcm = silence(1050) // 21 s: teto emite um bloco e o EOF fecha o resto
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            s.onEof(pcm.size.toLong())
            val blocks = s.blocksSnapshot()
            assertTrue("teto + EOF emitem blocos", blocks.isNotEmpty())
            assertTrue("todo silêncio digital é NO_SPEECH", blocks.all { it.state == PreviewBlockState.NO_SPEECH })
            orchestrator(s, engine).drainEofBlocks()
            assertEquals(0, gate.calls.get())
            assertEquals(0, engine.calls.get())
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** 4) Bloco repartido no Parar (ruído plano sem contraste): todas as partes preservadas. */
    @Test(timeout = 60_000)
    fun blocoRepartidoNoPararPreservaTodasAsPartesEConfereParticaoPorAmostras() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Speech)
        val engine = IndexEngine()
        val s = session(cache, "int6c-parar-repartido", gate)
        try {
            // 36 s de ruído plano de RMS constante: a energia nunca vê fala desde
            // a amostra 0. O teto de 20 s fecha [0,288000) com piso 900 (2 s
            // finais empatados) e deixa o bloco aberto [288000,576000) (18 s).
            val total = 576_000L
            assertTrue(s.onCapturePcm(pcmBytes(constRms(1800, 1000))))
            val antes = s.blocksSnapshot()
            assertEquals("só o teto emitiu antes do Parar", 1, antes.size)
            assertEquals(288_000L, antes.first().weSample)
            assertEquals(PreviewBlockClose.CEILING, antes.first().close)
            val plan = s.onStop(total, inFlightRemainingMs = 1_500.0)
            assertNotNull(plan)
            assertTrue("pré-condição: o plano reparte o bloco (${plan!!.parts.size} partes)", plan.split && plan.parts.size > 1)
            // Partição esperada pelo ÁUDIO: as partes tileiam exatamente [288000,576000).
            assertEquals(288_000L, plan.parts.first().wsSample)
            assertEquals(total, plan.parts.last().weSample)
            for (i in 1 until plan.parts.size) assertEquals(plan.parts[i - 1].weSample, plan.parts[i].wsSample)
            assertTrue("todas as partes têm áudio não nulo", plan.parts.all { it.weSample > it.wsSample })
            val orch = orchestrator(s, engine)
            orch.drainStopTail()
            if (s.conclusionPending()) orch.runConclusion()
            val fim = s.blocksSnapshot().filter { it.wsSample >= 288_000L }
            assertEquals("uma trilha por parte do plano", plan.parts.size, fim.size)
            for ((p, b) in plan.parts.zip(fim)) {
                assertEquals(p.wsSample, b.wsSample)
                assertEquals(p.weSample, b.weSample)
                assertEquals("parte ${b.index} resolvida", PreviewBlockState.SUCCESS, b.state)
                assertEquals("b${b.index}", b.text)
            }
            assertEquals("bloco do teto + cada parte decodificados uma vez", 1 + plan.parts.size, engine.calls.get())
            assertTrue("porta avaliada no bloco aberto inteiro: ${gate.keys}", gate.keys.contains(288_000L to total))
            assertTrue("o bloco de fala anterior também foi decodificado", s.blocksSnapshot().first().state == PreviewBlockState.SUCCESS)
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** 5) Porta Failure com decodificação vazia: retenta na mesma rota e termina PARTIAL com intervalo. */
    @Test(timeout = 30_000)
    fun portaFalhaDecodeVazioRetentaNaMesmaRotaEDepoisParcialComIntervalo() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Failure("Silero indisponível"))
        val engine = ScriptedEngine(
            listOf(
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = "mesma-rota"),
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = "mesma-rota"),
            ),
        )
        val s = session(cache, "int6c-porta-falha", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            val orch = orchestrator(s, engine)
            orch.drainStopTail()
            if (s.conclusionPending()) orch.runConclusion()
            assertEquals("retenta uma vez na mesma rota", 2, engine.calls.get())
            assertEquals("INT-6D §2: porta falha -> nova consulta antes da retentativa", 2, gate.calls.get())
            val terminal = s.terminal(total)
            assertEquals(JobTerminalState.PARTIAL, terminal)
            val texto = s.exportText(total)
            assertTrue("terminal parcial com intervalo: $texto", texto.contains("[PARCIAL 00:00-00:00]"))
            assertTrue("não há falso sucesso", terminal != JobTerminalState.SUCCESS)
            assertEquals(2, s.blocksSnapshot().last().attempts)
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** 5b) A retentativa na mesma rota pode recuperar o texto. */
    @Test(timeout = 30_000)
    fun portaFalhaComDecodeVazioRetentaERecuperaTextoNaMesmaRota() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Failure("Silero indisponível"))
        val engine = ScriptedEngine(
            listOf(
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = "mesma-rota"),
                PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "texto recuperado", route = "mesma-rota"),
            ),
        )
        val s = session(cache, "int6c-porta-falha-recupera", gate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            val orch = orchestrator(s, engine)
            orch.drainStopTail()
            if (s.conclusionPending()) orch.runConclusion()
            assertEquals(2, engine.calls.get())
            assertEquals(JobTerminalState.SUCCESS, s.terminal(total))
            assertTrue(s.exportText(total).contains("texto recuperado"))
            assertEquals("mesma-rota", s.blocksSnapshot().last().route)
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** 5c) Timeout da porta nunca vira NoSpeech: retenta e o terminal não é sucesso vazio. */
    @Test(timeout = 30_000)
    fun timeoutDaPortaNaoViraNoSpeechERetentaNaMesmaRota() {
        val cache = tmp()
        val slowGate = object : PreviewBlockSpeechGate {
            val calls = AtomicInteger()
            override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation {
                calls.incrementAndGet()
                Thread.sleep(250)
                return PreviewBlockGateEvaluation(PreviewBlockGateOutcome.Speech, 0.25)
            }
        }
        val engine = ScriptedEngine(
            listOf(
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = "mesma-rota"),
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = "mesma-rota"),
            ),
        )
        val s = session(cache, "int6c-porta-timeout", slowGate)
        try {
            val pcm = speechLike(20)
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            val orch = orchestrator(s, engine, stopGateTimeoutMs = 60L)
            orch.drainStopTail()
            if (s.conclusionPending()) orch.runConclusion()
            assertTrue("timeout registrado como falha: ${s.detectorFailures()}", s.detectorFailures().any { it.reason.contains("tempo esgotado") })
            assertEquals("retenta na mesma rota após timeout", 2, engine.calls.get())
            assertEquals("terminal parcial, nunca sucesso", JobTerminalState.PARTIAL, s.terminal(total))
            assertTrue("terminal parcial com intervalo", s.exportText(total).contains("[PARCIAL"))
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }

    /** 5d) NoSpeech CONFIRMADO pela porta não decodifica (nem retenta). */
    @Test(timeout = 30_000)
    fun portaNoSpeechConfirmadoNaoDecodificaNemRetenta() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.NoSpeech)
        val engine = IndexEngine()
        val s = session(cache, "int6c-porta-nospeech", gate)
        try {
            val pcm = constRms(50, 1000) // ruído plano: energia não vê fala, mas há PCM não nulo
            assertTrue(s.onCapturePcm(pcmBytes(pcm)))
            val total = pcm.size.toLong()
            assertNotNull(s.onStop(total, inFlightRemainingMs = 0.0))
            // "NoSpeech confirmado" = a porta já decidiu (a cauda do Parar
            // normalmente corre em paralelo com o decode; aqui esperamos o veredito).
            val idx = s.blocksSnapshot().last().index
            s.awaitGateOutcome(idx, 5_000L)
            val orch = orchestrator(s, engine)
            orch.drainStopTail()
            if (s.conclusionPending()) orch.runConclusion()
            assertEquals("porta consultada para o áudio incerto", 1, gate.calls.get())
            assertEquals("o NoSpeech confirmado não decodifica nem retenta", 0, engine.calls.get())
            assertEquals(PreviewBlockState.NO_SPEECH, s.blocksSnapshot().last().state)
        } finally {
            runCatching { s.close() }
            cache.deleteRecursively()
        }
    }
}
