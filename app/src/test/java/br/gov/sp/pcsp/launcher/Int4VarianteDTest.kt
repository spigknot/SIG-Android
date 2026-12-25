package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-4 §3 — variante D: a prévia descartável em voo é interrompida no
 * nativo quando um bloco fecha ou quando o usuário toca em Parar; o bloco
 * fechado é decodificado sem esperar a prévia terminar. O texto final nunca
 * depende da prévia.
 */
class Int4VarianteDTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeDecoder(
        val entered: CountDownLatch = CountDownLatch(1),
    ) : WhisperLiveDecoder {
        override val windowRoute = "cpp"
        override val blockRoute = "cpp/arquivo"
        override val conclusionRoute = "cpp/arquivo"

        @Volatile var blockCalls = 0

        override fun decodeWindow(
            pcm: ByteArray,
            wsSample: Long,
            weSample: Long,
            cancel: () -> Boolean,
        ): LiveChunkResult {
            entered.countDown()
            val deadline = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < deadline) {
                if (cancel()) return LiveChunkResult.Cancelled("preemptada")
                Thread.sleep(5)
            }
            return LiveChunkResult.Cancelled("preemptada por tempo")
        }

        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            blockCalls += 1
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "bloco $blockIndex")
        }
    }

    private fun speechSamples(frames: Int, amp: Int = 6000, low: Int = 100): ShortArray {
        val out = ShortArray(frames * 320)
        for (f in 0 until frames) {
            val a = if (f % 4 == 3) low else amp
            for (i in 0 until 320) out[f * 320 + i] = (if (i % 2 == 0) a else -a).toShort()
        }
        return out
    }

    private fun silenceSamples(frames: Int): ShortArray = ShortArray(frames * 320)

    private fun feed(session: WhisperLiveSession, samples: ShortArray) {
        var off = 0
        while (off < samples.size) {
            val n = minOf(320, samples.size - off)
            session.offer(samples.copyOfRange(off, off + n))
            off += n
        }
    }

    private fun sessao(
        dec: FakeDecoder,
        preempt: () -> Unit,
    ): Pair<WhisperLiveSession, CopyOnWriteArrayList<String>> {
        val clock = { System.nanoTime() / 1_000_000L }
        val blocos = CopyOnWriteArrayList<String>()
        val dir = temp.newFolder()
        val s = WhisperLiveSession(
            source = OfferPcmSource(), lease = null, clock = clock, startImmediately = false,
            buildController = { src, hooks ->
                WhisperLiveController(
                    source = src,
                    liveSettings = LiveJobSettings("pt", "Base", "whisper.cpp", 5, 5, false, false, ""),
                    sessionGeneration = 1L, tokenReserva = 0L, clockMs = clock,
                    thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(0L, "NAO_MEDIDO"),
                    profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null, workDir = dir, decoder = dec,
                    previewBlocksMode = true,
                    blockPreviewEnabled = true,
                    blockPreviewOnlyWhenIdle = true,
                    preemptPreviewOnBlockClose = true,
                    hooks = hooks,
                    preemptNative = preempt,
                    event = { _, _, _ -> },
                )
            },
        )
        s.setPreviewSink(object : PreviewSink {
            override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {}
            override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {
                blocos += text
            }
            override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {}
        })
        return s to blocos
    }

    @Test(timeout = 60_000)
    fun blocoFechadoInterrompePreviaEmVooEDecodificaSemEsperar() {
        val dec = FakeDecoder()
        val preemptCalls = AtomicInteger(0)
        val (s, blocos) = sessao(dec) { preemptCalls.incrementAndGet() }
        s.start()
        feed(s, speechSamples(50))
        assertTrue(
            "a prévia não entrou em voo",
            dec.entered.await(10, TimeUnit.SECONDS),
        )
        // Fala até passar do piso de 2 s e pausa de 800 ms: fecha o bloco.
        feed(s, speechSamples(100))
        feed(s, silenceSamples(50))
        val lim = System.nanoTime() + 10_000_000_000L
        while (blocos.isEmpty() && System.nanoTime() < lim) Thread.sleep(20)
        assertTrue("a prévia em voo não foi interrompida no nativo", preemptCalls.get() >= 1)
        assertTrue("o bloco fechado não foi decodificado antes do Parar: $blocos", blocos.contains("bloco 0"))
        assertTrue("o bloco fechado deve ter passado pelo motor", dec.blockCalls >= 1)
        s.close()
        s.awaitFinished(10_000L)
    }

    @Test(timeout = 60_000)
    fun pararInterrompePreviaEmVoo() {
        val dec = FakeDecoder()
        val preemptCalls = AtomicInteger(0)
        val (s, _) = sessao(dec) { preemptCalls.incrementAndGet() }
        s.start()
        feed(s, speechSamples(50))
        assertTrue("a prévia não entrou em voo", dec.entered.await(10, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        s.stop()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("o Parar não interrompeu a prévia no nativo", preemptCalls.get() >= 1)
        assertTrue("o Parar demorou ${elapsedMs}ms preso na prévia", elapsedMs < 5_000L)
        s.close()
        s.awaitFinished(10_000L)
    }
}
