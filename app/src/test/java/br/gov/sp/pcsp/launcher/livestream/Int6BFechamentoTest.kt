package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.PreviewBlockSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-6B §2 — a cauda sem fala do Parar não pode chamar o decodificador.
 *
 * O segmentador já sabe, pelos próprios quadros de fala, que o bloco fechado
 * não tem fala; o Parar usa isso direto (NO_SPEECH, sem motor e sem esperar a
 * porta do Silero). Bloco com fala continua decodificado uma única vez.
 */
class Int6BFechamentoTest {

    private fun tmp(): File = Files.createTempDirectory("int6b-").toFile()

    /** Frames de 320 amostras; `amp` 0 = silêncio digital, >0 = alternância ±amp. */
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

    /** Fala sintética com quedas a cada 4º quadro (mesma do Asw7e2SessaoInteiraTest). */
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
        for (p in parts) { System.arraycopy(p, 0, out, off, p.size); off += p.size }
        return out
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

    private class CountingEngine : PreviewBlockEngine {
        val calls = AtomicInteger()
        override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode {
            calls.incrementAndGet()
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${record.index}")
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
            bytes = ByteArray(0),
            requestedBytes = 0L,
            deliveredBytes = 0L,
            requestedSamples = 0L,
            deliveredSamples = 0L,
            padSamples = 0L,
            origin = "teste",
            alignment = "ok",
            audioCompleto = false,
            retainedFromSample = 0L,
            retainedToSample = 0L,
        )
    }

    private fun orchestrator(
        session: PreviewBlockSession,
        engine: PreviewBlockEngine,
    ): PreviewBlockOrchestrator = PreviewBlockOrchestrator(
        session = session,
        preview = StubPreview(),
        blockEngine = engine,
        previewDecoder = { _, _ -> PreviewPassDecode(LiveWindowDecode()) },
        clockMs = { System.nanoTime() / 1_000_000L },
        idleSleepMs = 0L,
    )

    @Test(timeout = 30_000)
    fun caudaSemFalaDoPararNaoChamaODecodificadorNemAPorta() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Speech)
        val engine = CountingEngine()
        val session = PreviewBlockSession(
            cache,
            "int6b-cauda-sem-fala",
            speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
            gate = gate,
            previewProbesEnabled = false,
        )
        try {
            // 2 s de silêncio + 2 s de fala + 1 s de silêncio: a pausa (800 ms)
            // fecha o bloco com fala e deixa uma cauda aberta de ~1 s sem fala,
            // fechada pelo Parar.
            val pcm = concat(frames(100, 0), speechLike(100), frames(50, 0))
            assertTrue(session.onCapturePcm(pcm))
            assertEquals("bloco de fala fechado na pausa", 1, session.track.blocks.size)
            // Resolve o bloco com fala (o "bloco em voo" do T2) antes do Parar.
            val blocoFala = session.nextPending(waitForGate = true, waitTimeoutMs = 5_000)
            assertNotNull("bloco com fala pendente", blocoFala)
            session.completeDecode(
                blocoFala!!.index,
                PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${blocoFala.index}"),
            )
            val callsAntesDaCauda = engine.calls.get()
            val total = 250L * 320L
            val plan = session.onStop(total, inFlightRemainingMs = 0.0)
            assertNotNull(plan)
            val cauda = session.track.blocks.last()
            assertEquals(PreviewBlockClose.STOP, cauda.close)
            val orch = orchestrator(session, engine)
            orch.drainStopTail()
            if (session.conclusionPending()) orch.runConclusion()
            assertEquals(
                "cauda sem fala não chama o decodificador",
                callsAntesDaCauda,
                engine.calls.get(),
            )
            assertEquals(
                "cauda sem fala vira NO_SPEECH na sessão",
                PreviewBlockState.NO_SPEECH,
                cauda.state,
            )
            assertTrue("cauda sem fala não fica aberta", !session.conclusionPending())
            assertTrue(
                "porta do Silero não pode ser chamada para a cauda sem fala: ${gate.keys}",
                gate.keys.none { it.first == cauda.wsSample && it.second == cauda.weSample },
            )
            assertNull("não há cauda PENDING do Parar", session.nextStopTailPending())
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun caudaComFalaDoPararChamaODecodificadorUmaVez() {
        val cache = tmp()
        val gate = CountingGate(PreviewBlockGateOutcome.Speech)
        val engine = CountingEngine()
        val session = PreviewBlockSession(
            cache,
            "int6b-cauda-com-fala",
            speechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
            gate = gate,
            previewProbesEnabled = false,
        )
        try {
            // 400 ms de fala, sem pausa: o Parar fecha a cauda ainda aberta COM fala.
            val pcm = speechLike(20)
            assertTrue(session.onCapturePcm(pcm))
            assertEquals("nada fechado antes do Parar", 0, session.track.blocks.size)
            val total = 20L * 320L
            val plan = session.onStop(total, inFlightRemainingMs = 0.0)
            assertNotNull(plan)
            val cauda = session.track.blocks.last()
            assertEquals(PreviewBlockClose.STOP, cauda.close)
            assertTrue("cauda com fala continua PENDING", cauda.state == PreviewBlockState.PENDING)
            val orch = orchestrator(session, engine)
            orch.drainStopTail()
            if (session.conclusionPending()) orch.runConclusion()
            assertEquals(
                "cauda com fala decodifica uma única vez",
                1,
                engine.calls.get(),
            )
            assertEquals(
                "cauda com fala termina resolvida",
                PreviewBlockState.SUCCESS,
                session.track.blocks.last().state,
            )
        } finally {
            runCatching { session.close() }
            cache.deleteRecursively()
        }
    }
}
