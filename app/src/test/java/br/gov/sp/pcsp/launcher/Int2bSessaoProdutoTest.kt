package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-2B §2.7/§2.8 — contrato de produto para a rota NPU e ordem de liberação
 * de recursos. Decodificadores simulados; nenhum aparelho.
 */
class Int2bSessaoProdutoTest {
    @get:Rule val temp = TemporaryFolder()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(b).joinToString("") { "%02x".format(it) }

    private fun pacoteValido(): WhisperOrtPackageInstaller.Validated {
        val base = arrayOf(
            "encoder_model_int8.onnx" to ByteArray(32) { 1 },
            "decoder_model_int8.onnx" to ByteArray(24) { 2 },
            "decoder_with_past_model_int8.onnx" to ByteArray(16) { 3 },
            "vocab.json" to """{"a":65}""".toByteArray(),
            "generation_config.json" to """{"max_length":448}""".toByteArray(),
        )
        val cat = base.map { (n, b) ->
            WhisperOrtModelCatalog.Entry(n, b.size.toLong(), sha(b), when {
                n.contains("with_past") -> WhisperOrtModelPackage.Role.DECODER_WITH_PAST
                n.contains("encoder") -> WhisperOrtModelPackage.Role.ENCODER
                n.contains("decoder") -> WhisperOrtModelPackage.Role.DECODER
                n.startsWith("vocab") -> WhisperOrtModelPackage.Role.TOKENIZER
                else -> WhisperOrtModelPackage.Role.CONFIG
            })
        }
        val staging = temp.newFolder("stg")
        base.forEach { (n, b) -> File(staging, n).writeBytes(b) }
        val id = WhisperOrtModelPackage.Identity("m", "r", "int8", "CPU", 14)
        val r = WhisperOrtPackageInstaller.install(staging, File(temp.root, "pkg"), id, cat)
        return (r as WhisperOrtPackageInstaller.Outcome.Ready).validated
    }

    private open class Fake(private val rotaInterna: String) : WhisperOrtBackend {
        override fun encode(logMel: FloatArray) = FloatArray(1_500 * 1_280)
        override fun start(hidden: FloatArray, prompt: IntArray) = FloatArray(51_866) { -1f }
        override fun step(token: Int) = FloatArray(51_866) { -1f }
        override fun close() = Unit
        override val rota: String get() = rotaInterna
    }

    private class HtpQuebrado : Fake("htp") {
        override fun encode(logMel: FloatArray): FloatArray =
            throw WhisperOrtHtpFalha("encoder: OrtException: falha simulada")
    }

    private class HtpCapacidade : Fake("htp") {
        override fun encode(logMel: FloatArray): FloatArray =
            throw WhisperOrtCapacidadeExcedida("posicao 199 do cache")
    }

    private fun tokenizer() = WhisperOrtTokenizer.fromSubset(mapOf("a" to 65, "z" to 51_865))

    private fun request(id: String, permitirFallback: Boolean) =
        WhisperOrtTranscriptionProducer.Request(
            jobId = id,
            attempt = 7L,
            pcm = FloatArray(16_000) { 0.1f },
            policy = WhisperOrtGenerationPolicy(),
            rota = WhisperOrtHtpAdmissao.ROTA_HTP,
            permitirReplayCpuPorFalhaHtp = permitirFallback,
            permitirReplayCpuPorReplanejado = permitirFallback,
        )

    @Test
    fun `produto nao refaz na CPU quando a NPU falha`() {
        val aberturas = mutableListOf<String>()
        val cache = WhisperOrtSessionCache(
            abrirPorRota = { rota, _, _, _, _ ->
                aberturas += rota
                if (rota == WhisperOrtHtpAdmissao.ROTA_HTP) HtpQuebrado() else Fake("cpu")
            },
            open = { },
        )
        val producer = WhisperOrtTranscriptionProducer(cache = cache, tokenizer = tokenizer())
        val desfecho = producer.transcribe(pacoteValido(), request("prod-falha", permitirFallback = false))
        assertTrue("esperava Failed, veio $desfecho", desfecho is WhisperOrtTranscriptionProducer.Outcome.Failed)
        assertEquals("não pode abrir a CPU", listOf(WhisperOrtHtpAdmissao.ROTA_HTP), aberturas)
    }

    @Test
    fun `produto recusa pacote trocado sem refazer na CPU`() {
        val aberturas = mutableListOf<String>()
        val cache = WhisperOrtSessionCache(
            abrirPorRota = { rota, _, _, _, _ ->
                aberturas += rota
                if (rota == WhisperOrtHtpAdmissao.ROTA_HTP) {
                    throw IllegalStateException("RecusaIdentidade: snapshot mudou")
                }
                Fake("cpu")
            },
            open = { },
        )
        val producer = WhisperOrtTranscriptionProducer(cache = cache, tokenizer = tokenizer())
        val desfecho = producer.transcribe(pacoteValido(), request("prod-replanejado", permitirFallback = false))
        assertTrue("esperava Replanejado, veio $desfecho", desfecho is WhisperOrtTranscriptionProducer.Outcome.Replanejado)
        assertEquals("não pode abrir a CPU", listOf(WhisperOrtHtpAdmissao.ROTA_HTP), aberturas)
    }

    @Test
    fun `reserva so e devolvida depois de fechar os recursos`() {
        val sem = Semaphore(1)
        sem.acquire()
        val permitAtCloseResources = AtomicInteger(-1)
        val decoder = object : WhisperLiveDecoder {
            override val windowRoute = "ORT"
            override val blockRoute = "ORT/arquivo"
            override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean) =
                LiveChunkResult.NoSpeech("vazio")
            override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean) =
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH)
        }
        val source = OfferPcmSource()
        val session = WhisperLiveSession(
            source = source,
            lease = LocalAsrOperations.Lease(sem),
            startImmediately = false,
            buildController = { src, hooks ->
                WhisperLiveController(
                    source = src,
                    liveSettings = LiveJobSettings("pt", "teste", "teste", 1, 1, false, false, ""),
                    sessionGeneration = 1L,
                    tokenReserva = 0L,
                    clockMs = { System.nanoTime() / 1_000_000L },
                    thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(400L, "teste"),
                    profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null,
                    workDir = temp.newFolder(),
                    decoder = decoder,
                    previewBlocksMode = false,
                    hooks = hooks,
                )
            },
            closeResources = { permitAtCloseResources.set(sem.availablePermits()) },
        )
        session.start()
        assertTrue(session.offer(ShortArray(3200) { 6000 }))
        session.stop()
        session.close()
        assertEquals("closeResources precisa ver a reserva ainda presa", 0, permitAtCloseResources.get())
        assertEquals("a reserva volta no fim", 1, sem.availablePermits())
    }

    @Test
    fun `capacidade ainda pode refazer o trecho na CPU com recibo`() {
        val cache = WhisperOrtSessionCache(
            abrirPorRota = { rota, _, _, _, _ ->
                if (rota == WhisperOrtHtpAdmissao.ROTA_HTP) HtpCapacidade() else Fake("cpu")
            },
            open = { },
        )
        val producer = WhisperOrtTranscriptionProducer(cache = cache, tokenizer = tokenizer())
        val desfecho = producer.transcribe(pacoteValido(), request("prod-capacidade", permitirFallback = false))
        val done = desfecho as WhisperOrtTranscriptionProducer.Outcome.Done
        assertEquals(WhisperOrtHtpAdmissao.ROTA_CPU, done.rotaEfetiva)
        assertNotNull("o motivo do replay na CPU precisa viajar", done.replay)
    }

    private class Sink : PreviewSink {
        val notices = CopyOnWriteArrayList<String>()
        val t2 = java.util.concurrent.atomic.AtomicReference<TranscriptionOutcome?>(null)
        val t2Latch = CountDownLatch(1)
        override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
        override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
            t2.set(outcome)
            t2Latch.countDown()
        }
        override fun onRouteFailure(route: String, reason: String) {
            notices += "$route|$reason"
        }
    }

    private class BlockingDecoder(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : WhisperLiveDecoder {
        override val windowRoute = "ORT"
        override val blockRoute = "ORT/arquivo"
        override fun decodeWindow(
            pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean,
        ): LiveChunkResult {
            entered.countDown()
            try {
                release.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return LiveChunkResult.Success("previa")
        }
        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            entered.countDown()
            try {
                release.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b$blockIndex", route = blockRoute)
        }
    }

    private fun fala(frames: Int): ShortArray {
        val o = ShortArray(frames * 320)
        for (f in 0 until frames) {
            val a = if (f % 4 == 3) 100 else 6000
            for (i in 0 until 320) o[f * 320 + i] = (if (i % 2 == 0) a else -a).toShort()
        }
        return o
    }

    private fun feed(session: WhisperLiveSession, x: ShortArray) {
        var o = 0
        while (o < x.size) {
            val n = minOf(320, x.size - o)
            session.offer(x.copyOfRange(o, o + n))
            o += n
        }
    }

    private fun ate(ms: Long, c: () -> Boolean): Boolean {
        val d = System.nanoTime() + ms * 1_000_000L
        while (System.nanoTime() < d) {
            if (c()) return true
            Thread.sleep(2)
        }
        return c()
    }

    private fun sessaoComPreempt(
        entered: CountDownLatch,
        release: CountDownLatch,
        preempt: AtomicInteger,
    ): WhisperLiveSession {
        val source = OfferPcmSource()
        return WhisperLiveSession(
            source = source,
            lease = null,
            startImmediately = false,
            t1TimeoutMs = 1L,
            buildController = { src, hooks ->
                WhisperLiveController(
                    source = src,
                    liveSettings = LiveJobSettings("pt", "teste", "ORT NPU", 1, 1, false, false, ""),
                    sessionGeneration = 1L,
                    tokenReserva = 0L,
                    clockMs = { System.nanoTime() / 1_000_000L },
                    thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(400L, "teste"),
                    profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null,
                    workDir = temp.newFolder("preempt-${System.nanoTime()}"),
                    decoder = BlockingDecoder(entered, release),
                    previewBlocksMode = false,
                    event = { _, _, _ -> },
                    hooks = hooks,
                    shouldCapture = { true },
                    externallyCancelled = { false },
                    preemptNative = { preempt.incrementAndGet() },
                    schedulePreempt = { delay, action ->
                        Thread {
                            try {
                                Thread.sleep(delay)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                            action()
                        }.apply { isDaemon = true }.start()
                    },
                    streamingFlags = WhisperLiveController.StreamingFlags(
                        pedido = false, liberado = false, bloqueadoPelaRota = false, motivo = "",
                    ),
                    streamingKey = "produto",
                    blockStartupError = null,
                    publishFinal = { _, _, _ -> WhisperLivePublishInfo() },
                    jobStartedAtMs = 0L,
                    isScreenExit = { false },
                    wallClockMs = { 1L },
                    logInfo = {}, logWarn = {}, logError = { _, _ -> },
                )
            },
            closeResources = {},
        )
    }

    @Test(timeout = 40_000)
    fun `parar e cancelar chamam o preempt nativo`() {
        val preemptParar = AtomicInteger(0)
        val entradaParar = CountDownLatch(1)
        val liberaParar = CountDownLatch(1)
        val sessaoParar = sessaoComPreempt(entradaParar, liberaParar, preemptParar)
        val sinkParar = Sink()
        sessaoParar.setPreviewSink(sinkParar)
        sessaoParar.start()
        feed(sessaoParar, ShortArray(50 * 320) { 6000 })
        assertTrue("decode do Parar entrou", entradaParar.await(5, TimeUnit.SECONDS))
        sessaoParar.stop()
        assertTrue("Parar precisa agendar o preempt nativo", ate(2_000) { preemptParar.get() > 0 })
        assertEquals("um preempt no Parar", 1, preemptParar.get())
        liberaParar.countDown()
        assertTrue("T2 do Parar", ate(10_000) { sinkParar.t2.get() != null })
        sessaoParar.close()

        val preemptCancelar = AtomicInteger(0)
        val entradaCancelar = CountDownLatch(1)
        val liberaCancelar = CountDownLatch(1)
        val sessaoCancelar = sessaoComPreempt(entradaCancelar, liberaCancelar, preemptCancelar)
        val sinkCancelar = Sink()
        sessaoCancelar.setPreviewSink(sinkCancelar)
        sessaoCancelar.start()
        feed(sessaoCancelar, ShortArray(50 * 320) { 6000 })
        assertTrue("decode do cancelar entrou", entradaCancelar.await(5, TimeUnit.SECONDS))
        sessaoCancelar.requestCancel()
        assertEquals("cancelar chega ao nativo na hora", 1, preemptCancelar.get())
        liberaCancelar.countDown()
        assertTrue("T2 do cancelar", ate(10_000) { sinkCancelar.t2.get() != null })
        sessaoCancelar.close()
    }

    @Test(timeout = 30_000)
    fun `falha da NPU no bloco avisa a tela e o trecho sai parcial`() {
        val sink = Sink()
        val source = OfferPcmSource()
        val decoder = object : WhisperLiveDecoder {
            override val windowRoute = "ORT"
            override val blockRoute = "ORT/arquivo"
            override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean) =
                LiveChunkResult.Success("previa")
            override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean) =
                PreviewBlockDecode(
                    PreviewBlockDecodeKind.FAILED,
                    error = "npu quebrou no bloco",
                    route = blockRoute,
                    origemHtp = true,
                )
        }
        val session = WhisperLiveSession(
            source = source,
            lease = null,
            startImmediately = false,
            buildController = { src, hooks ->
                WhisperLiveController(
                    source = src,
                    liveSettings = LiveJobSettings("pt", "teste", "ORT NPU", 5, 5, false, false, ""),
                    sessionGeneration = 1L,
                    tokenReserva = 0L,
                    clockMs = { System.nanoTime() / 1_000_000L },
                    thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(400L, "teste"),
                    profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null,
                    workDir = temp.newFolder("blocos"),
                    decoder = decoder,
                    previewBlocksMode = true,
                    hooks = hooks,
                )
            },
        )
        session.setPreviewSink(sink)
        session.start()
        feed(session, ShortArray(20 * 320) + fala(200) + ShortArray(70 * 320) + fala(60))
        assertTrue("o bloco em voo precisa falhar", ate(10_000) { sink.notices.isNotEmpty() })
        val r = session.stop()
        assertTrue("T2 precisa chegar", ate(15_000) { sink.t2.get() != null })
        val t2 = sink.t2.get()!!
        session.close()
        assertEquals("uma falha de rota avisa uma vez", 1, sink.notices.size)
        assertTrue("aviso deve citar a rota: ${sink.notices[0]}", sink.notices[0].contains("ORT"))
        assertTrue("o trecho fica parcial: $t2 status=${t2.status}", t2.partial || t2.pendingConclusion)
        assertTrue("Parar não pode devolver erro: $r", r.status != TranscriptionOutcome.Status.FAILURE)
    }
}
