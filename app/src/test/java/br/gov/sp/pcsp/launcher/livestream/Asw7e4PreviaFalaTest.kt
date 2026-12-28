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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ASW7E4 §2.1 — a prévia do bloco aberto só roda depois que o Silero confirma
 * fala NAQUELE bloco; a sonda usa os últimos 4 s, a cada 500 ms, só com quadro
 * de energia novo, roda na thread da porta atrás dos blocos fechados e
 * falha/demora de 1 s conta como fala. A hipótese só com pontuação é vazia.
 */
class Asw7e4PreviaFalaTest {

    private fun tmp(): File = Files.createTempDirectory("asw7e4-").toFile()

    private fun frames(n: Int, amp: Int): ByteArray {
        val out = ByteArray(n * 320 * 2)
        var f = 0
        repeat(n) {
            for (i in 0 until 320) {
                val v = when {
                    amp == 0 -> 0
                    i % 2 == 0 -> amp
                    else -> -amp
                }
                val idx = (f * 320 + i) * 2
                out[idx] = (v and 0xFF).toByte()
                out[idx + 1] = ((v shr 8) and 0xFF).toByte()
            }
            f++
        }
        return out
    }

    private fun speechLike(n: Int, amp: Int = 6_000, low: Int = 100): ByteArray {
        val out = ByteArray(n * 320 * 2)
        for (f in 0 until n) {
            val a = if (f % 4 == 3) low else amp
            for (i in 0 until 320) {
                val v = if (i % 2 == 0) a else -a
                val idx = (f * 320 + i) * 2
                out[idx] = (v and 0xFF).toByte()
                out[idx + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var off = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(1)
        }
        return condition()
    }

    /** Sonda sintética: fala se o PCM da janela tem energia (silêncio digital = NoSpeech). */
    private class EnergyGate(
        private val evaluate: (ByteArray, Long, Long, Int) -> PreviewBlockGateEvaluation,
    ) : PreviewBlockSpeechGate {
        val calls = AtomicInteger()
        val keys: MutableList<Pair<Long, Long>> = java.util.Collections.synchronizedList(ArrayList())
        override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation {
            keys.add(wsSample to weSample)
            return evaluate(pcm16le, wsSample, weSample, calls.incrementAndGet())
        }
    }

    private fun energyGate(
        onSpeech: () -> PreviewBlockGateOutcome = { PreviewBlockGateOutcome.Speech },
        onSilence: () -> PreviewBlockGateOutcome = { PreviewBlockGateOutcome.NoSpeech },
    ): EnergyGate = EnergyGate { pcm, ws, we, call ->
        val hasEnergy = pcm.any { it.toInt() != 0 }
        PreviewBlockGateEvaluation(
            if (hasEnergy) onSpeech() else onSilence(),
            0.01,
        )
    }

    private class EngineUnderTest(session: PreviewBlockSession, stepMs: Long = 1_250L) {
        val capture = LiveStreamSession()
        val engine = PreviewBlockOpenPreview(
            session = session,
            capture = capture,
            cadenceStepMs = { stepMs },
            clockMs = { 0L },
        )
    }

    /**
     * Alimenta o PCM em quadros de 20 ms com relógio virtual e espera a sonda
     * pendente terminar entre quadros (para o teste não depender de tempo real).
     */
    private fun feedVirtual(
        session: PreviewBlockSession,
        clock: AtomicLong,
        bytes: ByteArray,
        capture: LiveStreamSession? = null,
        settle: Boolean = true,
        chunkBytes: Int = 640,
        stepMs: Long = 20L,
    ) {
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunkBytes, bytes.size - off)
            val slice = bytes.copyOfRange(off, off + n)
            clock.addAndGet(stepMs)
            assertTrue("captura aceita", session.onCapturePcm(slice))
            capture?.writePcm16(slice)
            off += n
            if (settle) {
                assertTrue(
                    "sonda da prévia terminou",
                    waitUntil(3_000L) {
                        session.previewProbeInfos().all {
                            it.completedAtMs != null || it.timeoutMs != null
                        }
                    },
                )
            }
        }
    }

    private fun newSession(
        cache: File,
        id: String,
        gate: PreviewBlockSpeechGate,
        clock: AtomicLong,
    ): PreviewBlockSession = PreviewBlockSession(
        cacheDir = cache,
        sessionId = id,
        nowMs = { clock.get() },
        speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
        gate = gate,
    )

    // ------------------------------------------------------------------ trava por bloco

    @Test(timeout = 20_000)
    fun travaAbreSoComSileroNoBlocoEBlocoNovoNasceTravado() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val gate = energyGate()
        val session = newSession(cache, "trava", gate, clock)
        val eng = EngineUnderTest(session).engine
        try {
            // 2 s de fala: a primeira sonda (0,5 s) confirma no Silero.
            feedVirtual(session, clock, speechLike(110))
            assertTrue("confirmação registrada", waitUntil {
                session.previewConfirmations().isNotEmpty()
            })
            assertEquals("Speech", session.previewConfirmations().first().how)
            val plan1 = eng.onTick()
            assertNotNull("trava aberta permite a prévia", plan1)
            eng.onPassCompleted(plan1!!, LiveWindowDecode(words = listOf("um")), false, 0L)

            // 1 s de silêncio fecha o bloco 0 (pausa mínima de 800 ms e piso de 2 s).
            feedVirtual(session, clock, frames(50, 0))
            assertTrue("bloco 0 fechou", session.blocksSnapshot().isNotEmpty())
            val open2 = session.openBlockStartSample()
            assertEquals("bloco 1 começa no fim do bloco 0", session.blocksSnapshot().last().weSample, open2)

            // Bloco 1 ainda só com silêncio: novas sondas do trecho sem fala não abrem a trava.
            val confirmsBefore = session.previewConfirmations().size
            feedVirtual(session, clock, frames(25, 0))
            assertNull("bloco novo começa travado", eng.onTick())
            assertEquals("silêncio não confirma fala", confirmsBefore, session.previewConfirmations().size)
            assertTrue("passadas barradas pela trava", eng.avoidedPassCount() > 0)

            // Fala no bloco 1: o Silero confirma e a janela nunca recua ao bloco anterior.
            feedVirtual(session, clock, speechLike(110))
            assertTrue("bloco 1 confirmou", waitUntil {
                session.previewConfirmations().any { it.blockStartSample == open2 }
            })
            val plan2 = eng.onTick()
            assertNotNull("prévia do bloco 1 depois da confirmação", plan2)
            assertTrue("janela no bloco aberto", plan2!!.wsSample >= open2)
            assertTrue("sem áudio de bloco fechado", plan2.wsSample == open2)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ janela e cadência

    @Test(timeout = 20_000)
    fun sondaUsaUltimos4sCadenciaDe500msESoComQuadroNovo() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val gate = energyGate(onSpeech = { PreviewBlockGateOutcome.NoSpeech })
        val session = newSession(cache, "janela", gate, clock)
        try {
            val bytes = speechLike(300) // 6 s de fala, sem fechar bloco
            var off = 0
            var chunks = 0
            while (off < bytes.size) {
                val n = minOf(640, bytes.size - off)
                clock.addAndGet(20L)
                assertTrue(session.onCapturePcm(bytes.copyOfRange(off, off + n)))
                off += n
                chunks++
                assertTrue(waitUntil(3_000L) {
                    session.previewProbeInfos().all {
                        it.completedAtMs != null || it.timeoutMs != null
                    }
                })
            }
            val infos = session.previewProbeInfos()
            assertTrue("houve sondas (${infos.size})", infos.size >= 8)
            var previousWe = Long.MIN_VALUE
            for (p in infos) {
                assertTrue("nunca antes do início do bloco", p.wsSample >= p.blockStartSample)
                assertTrue("janela ≤ 4 s", p.weSample - p.wsSample <= 4_000L * 16L)
                assertTrue("fim no áudio capturado", p.weSample <= 6_000L * 16L)
                if (previousWe != Long.MIN_VALUE) {
                    assertEquals("cadência de 500 ms", 8_000L, p.weSample - previousWe)
                }
                previousWe = p.weSample
            }

            // Sem relógio novo (nem quadro novo) não há outra sonda.
            val countBefore = session.previewProbeInfos().size
            clock.addAndGet(500L)
            // Sem PCM novo: a captura não chamou o agendador → nenhuma sonda.
            assertEquals("sem quadro novo não sonda", countBefore, session.previewProbeInfos().size)

            // Quadro novo e 500 ms depois: mais uma sonda.
            assertTrue(session.onCapturePcm(speechLike(1)))
            assertTrue("sonda nova com quadro novo", waitUntil {
                session.previewProbeInfos().size > countBefore
            })
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ falha / demora

    @Test(timeout = 20_000)
    fun sondaComErroValeComoFalaERegistraSemVirarFalhaDePortaDeBloco() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val gate = energyGate(
            onSpeech = { PreviewBlockGateOutcome.Failure("erro real da sonda") },
            onSilence = { PreviewBlockGateOutcome.Failure("erro real da sonda") },
        )
        val session = newSession(cache, "erro-sonda", gate, clock)
        val eng = EngineUnderTest(session).engine
        try {
            feedVirtual(session, clock, speechLike(50)) // 1 s de fala
            assertTrue("erro confirma fala", waitUntil {
                session.previewConfirmations().isNotEmpty()
            })
            assertEquals("Failure", session.previewConfirmations().first().how)
            assertTrue("motivo no recibo", session.previewConfirmations().first().reason!!.contains("erro real da sonda"))
            assertNotNull("prévia liberada pelo erro", eng.onTick())
            assertTrue("sonda não é falha de bloco", session.detectorFailures().isEmpty())
            val probes = session.previewProbeInfos()
            assertTrue(probes.isNotEmpty())
            assertEquals("Failure", probes.first().outcome)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 20_000)
    fun sondaTravadaApos1sValeComoFalaERegistraTimeout() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = EnergyGate { pcm, _, _, _ ->
            if (pcm.any { it.toInt() != 0 }) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            PreviewBlockGateEvaluation(PreviewBlockGateOutcome.Speech, 0.01)
        }
        val session = newSession(cache, "timeout-sonda", gate, clock)
        val eng = EngineUnderTest(session).engine
        try {
            // 0,5 s de fala: a sonda começa e fica presa na thread dela.
            feedVirtual(session, clock, speechLike(25), settle = false)
            assertTrue("sonda começou", started.await(3, TimeUnit.SECONDS))
            assertNull("trava fechada antes do limite", eng.onTick())
            assertTrue("passada barrada", eng.avoidedPassCount() > 0)

            // 1 s vencido sem resposta: vale como fala e a prévia libera.
            clock.addAndGet(1_000L)
            val plan = eng.onTick()
            assertNotNull("timeout libera a prévia", plan)
            assertTrue("confirmação por timeout", waitUntil {
                session.previewConfirmations().any { it.how == "Timeout" }
            })
            val probe = session.previewProbeInfos().first()
            assertEquals(1_000L, probe.timeoutMs)
            assertEquals(1_500L, probe.timeoutAtMs)
            // Invariante global: nenhuma sonda recua ao bloco anterior.
            for (p in session.previewProbeInfos()) {
                assertTrue("sonda recuou antes do bloco (${p.wsSample} < ${p.blockStartSample})",
                    p.wsSample >= p.blockStartSample)
            }
        } finally {
            release.countDown()
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 20_000)
    fun sondaLentaDentroDoLimiteConfirmaSemVirarFalha() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val gate = EnergyGate { pcm, _, _, _ ->
            Thread.sleep(150)
            PreviewBlockGateEvaluation(
                if (pcm.any { it.toInt() != 0 }) PreviewBlockGateOutcome.Speech
                else PreviewBlockGateOutcome.NoSpeech,
                0.15,
            )
        }
        val session = newSession(cache, "lenta", gate, clock)
        val eng = EngineUnderTest(session).engine
        try {
            feedVirtual(session, clock, speechLike(25))
            assertTrue("sonda lenta confirmou", waitUntil(3_000L) {
                session.previewConfirmations().isNotEmpty()
            })
            assertEquals("Speech", session.previewConfirmations().first().how)
            assertTrue("sem timeout dentro do limite", session.previewProbeInfos().all { it.timeoutMs == null })
            assertNotNull("prévia liberada depois da sonda rápida", eng.onTick())
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ prioridade / bloco fechado

    @Test(timeout = 20_000)
    fun sondaNaoPassaNaFrenteDeBlocoFechado() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val firstProbeStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = EnergyGate { pcm, _, _, call ->
            if (call == 1) {
                firstProbeStarted.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            val hasEnergy = pcm.any { it.toInt() != 0 }
            PreviewBlockGateEvaluation(
                if (hasEnergy) PreviewBlockGateOutcome.Speech else PreviewBlockGateOutcome.NoSpeech,
                0.01,
            )
        }
        val session = newSession(cache, "prioridade", gate, clock)
        try {
            // 2 s de fala + 1 s de silêncio: fecha o bloco 0 e abre o bloco 1.
            // A primeira sonda do bloco 0 fica presa na thread da porta.
            val pcm = concat(speechLike(110), frames(50, 0), frames(40, 0))
            feedVirtual(session, clock, pcm, settle = false)
            assertTrue("sonda presa começou", firstProbeStarted.await(3, TimeUnit.SECONDS))
            assertTrue("bloco 0 fechou", waitUntil { session.blocksSnapshot().isNotEmpty() })
            val block0 = session.blocksSnapshot().first()
            assertTrue("sonda do bloco 1 enfileirada atrás do bloco 0",
                session.previewProbeInfos().size >= 2)
            release.countDown()
            val blockReady = waitUntil(5_000L) {
                session.gateInfos().any { it.wsSample == block0.wsSample && it.weSample == block0.weSample }
            }
            assertTrue("porta do bloco 0 avaliada", blockReady)
            // A thread da porta ainda pode acrescentar sondas: copie sob o mesmo lock da lista.
            val keys = synchronized(gate.keys) { gate.keys.toList() }
            val positions = keys.mapIndexed { i, k -> (i + 1) to k }
            val blockPos = positions.firstOrNull { it.second == (block0.wsSample to block0.weSample) }?.first
            assertNotNull("bloco 0 passou pela porta", blockPos)
            val probeBlock1 = session.previewProbeInfos().filter { it.blockStartSample == block0.weSample }
            if (probeBlock1.isNotEmpty()) {
                val probeKey = probeBlock1.first().wsSample to probeBlock1.first().weSample
                val probePos = positions.firstOrNull { it.second == probeKey }?.first
                if (probePos != null) {
                    assertTrue(
                        "sonda do bloco 1 ($probePos) não pode passar o bloco 0 ($blockPos)",
                        probePos > blockPos!!,
                    )
                }
            }
            for (p in session.previewProbeInfos()) {
                assertTrue(
                    "sonda recuou antes do bloco (${p.wsSample} < ${p.blockStartSample})",
                    p.wsSample >= p.blockStartSample,
                )
            }
        } finally {
            release.countDown()
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ pontuação

    @Test(timeout = 20_000)
    fun hipoteseSoComPontuacaoEVaziaENaoAparece() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val gate = energyGate()
        val session = newSession(cache, "pontuacao", gate, clock)
        val eng = EngineUnderTest(session, stepMs = 1L).engine
        try {
            feedVirtual(session, clock, speechLike(30))
            assertTrue("confirmação", waitUntil { session.previewConfirmations().isNotEmpty() })
            val p1 = eng.onTick()!!
            val out1 = eng.onPassCompleted(p1, LiveWindowDecode(words = listOf(".")), false, 0L)!!
            assertFalse("pontuação é vazia com fala", out1.previewAccepted)
            assertEquals("nada na tela", "", eng.composeDisplay().fullText)
            assertTrue("não virou hipótese", eng.hypothesesSnapshot().values.all { it.isBlank() })

            feedVirtual(session, clock, speechLike(1))
            val p2 = eng.onTick()!!
            val out2 = eng.onPassCompleted(p2, LiveWindowDecode(words = listOf("E", "aí")), false, 0L)!!
            assertTrue(out2.previewAccepted)
            assertEquals("E aí", eng.composeDisplay().fullText)

            feedVirtual(session, clock, speechLike(1))
            val p3 = eng.onTick()!!
            val out3 = eng.onPassCompleted(p3, LiveWindowDecode(words = listOf(".")), false, 0L)!!
            assertFalse(out3.previewAccepted)
            assertEquals("hipótese anterior preservada", "E aí", eng.composeDisplay().fullText)
            assertFalse("ponto não aparece", eng.composeDisplay().fullText.contains("."))
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ Parar com sonda em voo

    @Test(timeout = 15_000)
    fun pararComSondaEmAndamentoNaoSeguraOTerminal() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val gate = EnergyGate { pcm, _, _, _ ->
            if (pcm.any { it.toInt() != 0 }) {
                probeStarted.countDown()
                releaseProbe.await(5, TimeUnit.SECONDS)
            }
            PreviewBlockGateEvaluation(PreviewBlockGateOutcome.Speech, 0.01)
        }
        val session = PreviewBlockSession(
            cacheDir = cache,
            sessionId = "parar-sonda",
            nowMs = { clock.get() },
            speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
            gate = gate,
        )
        val eng = EngineUnderTest(session)
        val preview = eng.engine
        val engine = object : PreviewBlockEngine {
            override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode =
                PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${record.index}")

            override fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode =
                PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${record.index}")
        }
        val eof = java.util.concurrent.atomic.AtomicBoolean(false)
        val orch = PreviewBlockOrchestrator(
            session = session,
            preview = preview,
            blockEngine = engine,
            previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
            clockMs = { System.nanoTime() / 1_000_000L },
            sourceEof = { eof.get() },
            idleSleepMs = 2L,
        )
        val thread = Thread { orch.runLoop() }.apply { isDaemon = true }
        try {
            // 0,6 s de fala ANTES do laço: a sonda começa e fica presa na thread da porta.
            var off = 0
            val bytes = speechLike(30)
            while (off < bytes.size) {
                val end = minOf(off + 640, bytes.size)
                val slice = bytes.copyOfRange(off, end)
                clock.addAndGet(20L)
                assertTrue(session.onCapturePcm(slice))
                eng.capture.writePcm16(slice)
                off = end
            }
            assertTrue("sonda começou", probeStarted.await(3, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            preview.requestStop(System.nanoTime() / 1_000_000L)
            thread.start()
            thread.join(3_000)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertFalse("Parar não espera a sonda presa", thread.isAlive)
            assertTrue("T1 ≤ 3 s (medido $elapsedMs ms)", elapsedMs <= 3_000.0)
            assertEquals("fala contou como fala no Parar", JobTerminalState.SUCCESS, session.terminal(orch.endSample))
            assertTrue("texto do bloco final presente", session.exportText(orch.endSample).contains("b0"))
        } finally {
            releaseProbe.countDown()
            runCatching { thread.join(2_000) }
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ modo sem porta

    @Test(timeout = 20_000)
    fun modoSemPortaNaoSondaEMantemRegraDeEnergia() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val session = PreviewBlockSession(
            cacheDir = cache,
            sessionId = "sem-porta",
            nowMs = { clock.get() },
            speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
            gate = null,
        )
        val eng = EngineUnderTest(session).engine
        try {
            feedVirtual(session, clock, speechLike(100))
            assertFalse("porta desligada", session.previewGateActive())
            assertTrue("nenhuma sonda no modo sem porta", session.previewProbeInfos().isEmpty())
            assertTrue("nenhuma confirmação", session.previewConfirmations().isEmpty())
            assertNotNull("regra anterior de energia segue valendo", eng.onTick())
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ no-speech

    @Test(timeout = 20_000)
    fun blocoSemFalaNuncaConfirma() {
        val cache = tmp()
        val clock = AtomicLong(0L)
        val gate = EnergyGate { _, _, _, _ ->
            PreviewBlockGateEvaluation(PreviewBlockGateOutcome.NoSpeech, 0.01)
        }
        val session = newSession(cache, "sem-fala", gate, clock)
        val eng = EngineUnderTest(session).engine
        try {
            feedVirtual(session, clock, concat(frames(150, 0), speechLike(50)))
            assertTrue("sondas rodaram", session.previewProbeInfos().isNotEmpty())
            assertTrue("nenhuma confirmação sem fala", session.previewConfirmations().isEmpty())
            assertNull("nenhuma prévia no silêncio", eng.onTick())
            assertTrue("passadas evitadas", eng.avoidedPassCount() > 0)
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }
}
