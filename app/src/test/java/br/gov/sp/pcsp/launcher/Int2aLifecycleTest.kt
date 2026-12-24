package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveStreamSession
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * INT-2A §3.5 — ciclo de vida: 200 ciclos com Parar, cancelar e sair em
 * momentos sorteados (semente 20261223), nos dois modos. Ao fim, nenhuma
 * thread, nenhum arquivo temporário, nenhuma reserva e nenhuma trava (a posse
 * da sessão do controlador é provada pelo ciclo seguinte).
 */
class Int2aLifecycleTest {
    @get:Rule val temp = TemporaryFolder()

    private class Sink : PreviewSink {
        val ev = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) { ev += "display" }
        override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) { ev += "block" }
        override fun onConclusionPending(t1: TranscriptionOutcome) { ev += "T1:${t1.status}" }
        override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
            ev += "T2:${outcome.status}"
        }
    }

    private class Dec(private val blockDelayMs: Long) : WhisperLiveDecoder {
        override val windowRoute = "ORT"
        override val blockRoute = "ORT/arquivo"
        override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
            if (blockDelayMs > 0L) Thread.sleep(blockDelayMs)
            return LiveChunkResult.Success("previa")
        }
        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            if (blockDelayMs > 0L) Thread.sleep(blockDelayMs)
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b$blockIndex", route = blockRoute)
        }
    }

    private fun settings() = LiveJobSettings(
        language = "pt", modelLabel = "Teste", backendLabel = "ORT",
        beamSize = 1, bestOf = 1, wordTimestamps = false, vadFilter = false, vadModelPath = "",
    )

    @Test(timeout = 600_000)
    fun duzentosCiclosPararCancelarSairSemSobra() {
        val seed = 20261223L
        val rnd = Random(seed)
        val dir = temp.newFolder("ciclos")
        val modes = StringBuilder()
        repeat(200) { i ->
            val blocks = rnd.nextInt(2) == 0
            val action = rnd.nextInt(3) // 0 parar, 1 cancelar, 2 sair
            val frames = if (rnd.nextInt(3) == 0) 0 else 1 + rnd.nextInt(30)
            val delayMs = rnd.nextInt(4).toLong()
            val lease = LocalAsrOperations.reserve()
            val capture = AtomicBoolean(true)
            val screen = AtomicBoolean(false)
            val sink = Sink()
            val clock: () -> Long = { System.nanoTime() / 1_000_000L }
            val session = WhisperLiveSession(
                source = OfferPcmSource(),
                lease = lease,
                clock = clock,
                startImmediately = false,
                buildController = { src, hooks ->
                    WhisperLiveController(
                        source = src,
                        liveSettings = settings(),
                        sessionGeneration = i.toLong() + 1L,
                        tokenReserva = 0L,
                        clockMs = clock,
                        thermal = { LiveThermalReading.unavailable() },
                        routeCost = LiveRouteCost(400L, "ciclo"),
                        profile = LiveCadenceProfile.DEFAULT,
                        previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                        speechGate = null,
                        workDir = dir,
                        decoder = Dec(delayMs),
                        previewBlocksMode = blocks,
                        event = { _, _, _ -> },
                        hooks = hooks,
                        shouldCapture = { capture.get() },
                        externallyCancelled = { false },
                        preemptNative = null,
                        schedulePreempt = { _, _ -> },
                        streamingFlags = WhisperLiveController.StreamingFlags(
                            pedido = blocks, liberado = blocks, bloqueadoPelaRota = false, motivo = "",
                        ),
                        streamingKey = "desligada",
                        blockStartupError = null,
                        publishFinal = { _, _, _ -> WhisperLivePublishInfo() },
                        jobStartedAtMs = 0L,
                        isScreenExit = { screen.get() },
                        wallClockMs = { 424242L + i },
                        logInfo = {}, logWarn = {}, logError = { _, _ -> },
                    )
                },
            )
            session.setPreviewSink(sink)
            session.start()
            try {
                if (frames > 0) {
                    val pcm = ShortArray(frames * 320) { idx -> if ((idx / 320) % 3 == 2) 0 else 6000 }
                    var off = 0
                    while (off < pcm.size) {
                        val n = minOf(320, pcm.size - off)
                        if (!session.offer(pcm.copyOfRange(off, off + n))) break
                        off += n
                    }
                }
                if (delayMs > 0L) Thread.sleep(delayMs)
                when (action) {
                    0 -> {
                        val out = session.stop()
                        assertTrue(
                            "ciclo $i (modo=$blocks) Parar devolveu ${out.status}",
                            out.status == TranscriptionOutcome.Status.SUCCESS ||
                                out.status == TranscriptionOutcome.Status.NO_SPEECH,
                        )
                    }
                    1 -> {
                        val out = session.cancel()
                        assertEquals("ciclo $i cancelou", TranscriptionOutcome.Status.CANCELLED, out.status)
                    }
                    2 -> {
                        screen.set(true)
                        capture.set(false)
                        session.requestCancel()
                    }
                }
                capture.set(false)
                assertTrue(
                    "ciclo $i (modo=$blocks acao=$action) T2",
                    waitFor(15_000) { sink.ev.any { it == "T2:CANCELLED" || it.startsWith("T2:SUCCESS") || it.startsWith("T2:NO_SPEECH") || it.startsWith("T2:FAILURE") } },
                )
                if (action == 2) {
                    assertTrue("ciclo $i saiu como cancelado: ${sink.ev}", sink.ev.any { it == "T2:CANCELLED" })
                }
            } finally {
                session.close()
            }
            assertTrue(
                "ciclo $i: thread da sessão ainda viva",
                waitFor(3_000) { Thread.getAllStackTraces().keys.none { it.name == "whisper-live-session" && it.isAlive } },
            )
            // A reserva precisa estar livre depois do close (senao, a proxima
            // sessao nao abre). Sondagem com teto: CancellationException = presa.
            val prazo = System.nanoTime() + 2_000_000_000L
            var livre = false
            val sonda = try {
                LocalAsrOperations.reserve { System.nanoTime() > prazo }.also { livre = true }
            } catch (t: java.util.concurrent.CancellationException) { null }
            assertTrue("ciclo $i: reserva presa", livre)
            sonda?.close()
            modes.append(if (blocks) "E" else "D")
        }
        assertEquals("200 ciclos", 200, modes.length)
        val todos = dir.walkTopDown().filter { it.isFile }.toList()
        val restos = todos.filterNot { f ->
            f.name.endsWith(".wav") && f.parentFile?.name?.startsWith("gen") == true &&
                f.parentFile?.parentFile?.name == "whisper_sessoes"
        }
        assertTrue("arquivos temporários esquecidos: $restos", restos.isEmpty())
        assertTrue(
            "nenhum spool/gate restante",
            restos.none { it.name.startsWith("sig-live-pcm-") || it.parentFile?.name == "asw7e-porta" },
        )
        println(
            "INT2A_CICLO_200 semente=$seed ciclos=200 wavs_cache=${todos.size - restos.size} restos=${restos.size}"
        )
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(2)
        }
        return condition()
    }
}
