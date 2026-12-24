package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * INT-2B §6.5 — 200 ciclos misturando ao vivo (blocos/direto, 1 s de áudio e
 * 20 ms de decode) e arquivos nas quatro rotas. Parar, cancelar e sair são
 * exercitados durante o decode e durante a conclusão (T1 pendente). Semente
 * registrada; ao fim, nenhuma thread, reserva, trava, modelo ou temporário.
 */
class Int2bLifecycleTest {
    @get:Rule val temp = TemporaryFolder()

    private class Sink : PreviewSink {
        val t2 = AtomicReference<TranscriptionOutcome?>(null)
        val ev = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
        override fun onConclusionPending(t1: TranscriptionOutcome) { ev += "T1:${t1.status}" }
        override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
            t2.set(outcome)
            ev += "T2:${outcome.status}"
        }
    }

    private class Dec(
        private val delayMs: Long,
        private val route: PreviewBlockRoute,
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : WhisperLiveDecoder {
        override val windowRoute = if (route == PreviewBlockRoute.WHISPER_CPP) "cpp" else "ORT"
        override val blockRoute = if (windowRoute == "ORT") "ORT/arquivo" else "cpp/arquivo"

        private fun hold() {
            entered.countDown()
            try {
                release.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (delayMs > 0L) Thread.sleep(delayMs)
        }

        override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
            hold()
            return LiveChunkResult.Success("previa")
        }
        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            hold()
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b$blockIndex", route = blockRoute)
        }
    }

    private fun settings() = LiveJobSettings("pt", "Teste", "ORT", 1, 1, false, false, "")

    private data class FileFake(val closed: AtomicInteger = AtomicInteger(0)) : WhisperOfflineBackend {
        override val routeLabel = "fake"
        override val params: Map<String, Any?> = mapOf("rota" to "fake")
        override fun transcribeChunk(pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit) =
            WhisperOfflineChunk.Text("texto", "fake")
        override fun close() { closed.incrementAndGet() }
    }

    @Test(timeout = 900_000)
    fun duzentosCiclosMisturandoAoVivoEArquivos() {
        val seed = 20261224L
        val rnd = Random(seed)
        val dir = temp.newFolder("ciclos")
        val wav = File(dir, "curto.wav")
        WhisperPcm16Wav.write(wav, ByteArray(16_000 * 2) { i -> if (i % 2 == 0) 0x20 else 0x00 })
        val contagem = IntArray(7)
        val rotas = PreviewBlockRoute.entries
        repeat(200) { i ->
            val arquivo = i % 5 == 0
            val rota = rotas[i % rotas.size]
            val acao = rnd.nextInt(6)
            val blocks = rnd.nextBoolean()
            contagem[acao]++
            if (arquivo) {
                val lease = LocalAsrOperations.reserve()
                val fake = FileFake()
                try {
                    val engine = WhisperOfflineEngine("m", rota, "pt", fake, maxChunkSamples = 16_000)
                    val out = engine.transcribe(wav, { false }, {})
                    engine.close()
                    engine.close()
                    assertEquals("ciclo $i arquivo fechou o modelo", 1, fake.closed.get())
                    assertTrue("ciclo $i arquivo produziu texto", out.text.isNotBlank())
                } finally {
                    lease.close()
                }
            } else {
                val lease = LocalAsrOperations.reserve()
                val capture = AtomicBoolean(true)
                val screen = AtomicBoolean(false)
                val sink = Sink()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val clock: () -> Long = { System.nanoTime() / 1_000_000L }
                val decoder = Dec(20L, rota, entered, release)
                val session = WhisperLiveSession(
                    source = OfferPcmSource(),
                    lease = lease,
                    clock = clock,
                    t1TimeoutMs = 1L,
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
                            decoder = decoder,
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
                    // 1 s: 0,1 s de silêncio + 0,8 s de fala + 0,1 s de silêncio.
                    val pcm = ShortArray(50 * 320) { idx ->
                        val frame = idx / 320
                        if (frame < 5 || frame >= 45 || frame % 3 == 2) 0 else 6000
                    }
                    var off = 0
                    while (off < pcm.size) {
                        val n = minOf(320, pcm.size - off)
                        if (!session.offer(pcm.copyOfRange(off, off + n))) break
                        off += n
                    }
                    assertTrue("ciclo $i: decode entrou com áudio", entered.await(5, TimeUnit.SECONDS))
                    var t1: TranscriptionOutcome? = null
                    try {
                        when (acao) {
                            0 -> { // parar durante o decode
                                t1 = session.stop()
                            }
                            1 -> { // cancelar durante o decode
                                session.requestCancel()
                            }
                            2 -> { // sair durante o decode
                                screen.set(true)
                                capture.set(false)
                                session.requestCancel()
                            }
                            3 -> { // parar durante a conclusão (T1 pendente)
                                t1 = session.stop()
                            }
                            4 -> { // cancelar durante a conclusão
                                t1 = session.stop()
                                session.requestCancel()
                            }
                            5 -> { // sair durante a conclusão
                                t1 = session.stop()
                                screen.set(true)
                                capture.set(false)
                                session.requestCancel()
                            }
                        }
                    } finally {
                        // Solta o decode preso: o worker termina e emite o T2.
                        release.countDown()
                    }
                    awaitT2(sink, i)
                    when (acao) {
                        0, 3 -> {
                            assertTrue("ciclo $i parar T1=${t1?.status}", t1?.status != TranscriptionOutcome.Status.FAILURE)
                            assertTrue("ciclo $i parar T2=${sink.t2.get()?.status}", sink.t2.get()?.status != TranscriptionOutcome.Status.FAILURE)
                            assertTrue("ciclo $i T1 pendente no Parar", t1?.pendingConclusion == true)
                        }
                        1, 2 -> assertEquals("ciclo $i cancelou/saiu durante decode", TranscriptionOutcome.Status.CANCELLED, sink.t2.get()?.status)
                        4, 5 -> assertEquals("ciclo $i cancelou/saiu durante conclusao", TranscriptionOutcome.Status.CANCELLED, sink.t2.get()?.status)
                    }
                } finally {
                    session.close()
                    session.awaitFinished(10_000L)
                }
                assertTrue(
                    "ciclo $i: thread da sessão viva",
                    waitFor(3_000) { Thread.getAllStackTraces().keys.none { it.name == "whisper-live-session" && it.isAlive } },
                )
            }
            // Reserva livre a cada ciclo (sondagem com teto).
            val prazo = System.nanoTime() + 2_000_000_000L
            var livre = false
            val sonda = try {
                LocalAsrOperations.reserve { System.nanoTime() > prazo }.also { livre = true }
            } catch (_: java.util.concurrent.CancellationException) { null }
            assertTrue("ciclo $i: reserva presa", livre)
            sonda?.close()
        }
        val todos = dir.walkTopDown().filter { it.isFile }.toList()
        val restos = todos.filterNot { f ->
            f.name == "curto.wav" || (f.name.endsWith(".wav") && f.parentFile?.name?.startsWith("gen") == true &&
                f.parentFile?.parentFile?.name == "whisper_sessoes")
        }
        assertTrue("arquivos temporários esquecidos: $restos", restos.isEmpty())
        println(
            "INT2B_CICLO_200 semente=$seed ciclo=200 acoes=${contagem.contentToString()} " +
                "rotas=${rotas.size} arquivos=40 ao_vivo=160",
        )
    }

    private fun awaitT2(sink: Sink, ciclo: Int) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < deadline && sink.t2.get() == null) Thread.sleep(2)
        assertTrue("ciclo $ciclo: T2 não chegou (${sink.ev})", sink.t2.get() != null)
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
