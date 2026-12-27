package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-2 §2.2/§2.4/§3.3-3.5 — contrato da sessão ao vivo do Whisper: ordem das
 * atualizações, T1/T2 uma única vez, prévia fora do texto final, blocos em
 * ordem de áudio, reserva até o T2, pausa e cancelamento.
 */
class WhisperLiveSessionTest {

    @get:Rule val temp = TemporaryFolder()

    private class RecordingSink : PreviewSink {
        val events = CopyOnWriteArrayList<String>()
        override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {
            events += "display:${display.fullText}:$inConclusion"
        }
        override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {
            events += "block:$blockId:$terminal:$startMs-$endMs:$text"
        }
        override fun onConclusionPending(t1: TranscriptionOutcome) {
            events += "T1:${t1.status}:${t1.text}"
        }
        override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
            events += "T2:${outcome.status}:$finalText"
        }
    }

    private class FakeDecoder(
        private val windowText: String = "previa",
        private val blockText: (Int) -> String = { "b$it" },
        val windowCalls: AtomicInteger = AtomicInteger(),
        val blockCalls: AtomicInteger = AtomicInteger(),
        private val failBlock: Boolean = false,
        val blockFailures: AtomicInteger = AtomicInteger(),
        private val slowBlockMs: Long = 0L,
    ) : WhisperLiveDecoder {
        @Volatile var closed = false
        @Volatile var controller: WhisperLiveController? = null
        @Volatile var sinkRef: RecordingSink? = null
        @Volatile var deferredGate: CountDownLatch? = null
        @Volatile var failWindowAfter: Int = -1
        override val windowRoute = "cpp"
        override val blockRoute = "cpp/arquivo"
        override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
            windowCalls.incrementAndGet()
            if (failWindowAfter >= 0 && windowCalls.get() > failWindowAfter) {
                return LiveChunkResult.Failed("falha simulada")
            }
            return LiveChunkResult.Success(windowText)
        }
        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            blockCalls.incrementAndGet()
            if (slowBlockMs > 0L) {
                try {
                    Thread.sleep(slowBlockMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (failBlock) {
                blockFailures.incrementAndGet()
                return PreviewBlockDecode(PreviewBlockDecodeKind.FAILED, "falha simulada", route = blockRoute)
            }
            val deferred = controller?.blocks?.track?.blocks?.firstOrNull { it.index == blockIndex }?.deferred == true
            val afterT1 = sinkRef?.events?.any { it.startsWith("T1:") } == true
            if ((deferred || afterT1) && deferredGate != null) {
                try {
                    deferredGate!!.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                if (cancel()) {
                    return PreviewBlockDecode(PreviewBlockDecodeKind.CANCELLED, "cancelado", route = blockRoute)
                }
            } else if (deferredGate != null && !deferred) {
                // gate só para os blocos adiados da conclusão
            }
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, blockText(blockIndex), route = blockRoute)
        }
    }

    private fun settings() = LiveJobSettings(
        language = "pt",
        modelLabel = "teste",
        backendLabel = "cpp",
        beamSize = 1,
        bestOf = 1,
        wordTimestamps = false,
        vadFilter = false,
        vadModelPath = "",
    )

    private class Built(
        val session: WhisperLiveSession,
        val source: OfferPcmSource,
        val sink: RecordingSink,
        val decoder: FakeDecoder,
        val controller: () -> WhisperLiveController,
    )

    private fun build(
        dir: File,
        previewBlocksMode: Boolean,
        decoder: FakeDecoder = FakeDecoder(),
        lease: LocalAsrOperations.Lease? = null,
        t1TimeoutMs: Long = 5_000L,
        t2TimeoutMs: Long = 10_000L,
        blockPreviewEnabled: Boolean = true,
        onEvent: (String) -> Unit = {},
    ): Built {
        val source = OfferPcmSource()
        val sink = RecordingSink()
        var ctl: WhisperLiveController? = null
        val clock: () -> Long = { System.nanoTime() / 1_000_000L }
        val session = WhisperLiveSession(
            source = source,
            lease = lease,
            clock = clock,
            t1TimeoutMs = t1TimeoutMs,
            t2TimeoutMs = t2TimeoutMs,
            startImmediately = false,
            buildController = { src, hooks ->
                val c = WhisperLiveController(
                    source = src,
                    liveSettings = settings(),
                    sessionGeneration = 1L,
                    tokenReserva = 0L,
                    clockMs = clock,
                    thermal = { LiveThermalReading.unavailable() },
                    routeCost = LiveRouteCost(400L, "teste"),
                    profile = LiveCadenceProfile.DEFAULT,
                    previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null,
                    workDir = dir,
                    decoder = decoder,
                    previewBlocksMode = previewBlocksMode,
                    blockPreviewEnabled = blockPreviewEnabled,
                    event = { name, _, _ -> onEvent(name) },
                    hooks = hooks,
                    blockReadFailure = { false },
                    shouldCapture = { true },
                    externallyCancelled = { false },
                    preemptNative = null,
                    schedulePreempt = { _, _ -> },
                    streamingFlags = WhisperLiveController.StreamingFlags(),
                    streamingKey = "TESTE",
                    blockStartupError = null,
                    publishFinal = { _, _, _ -> WhisperLivePublishInfo() },
                    jobStartedAtMs = clock(),
                )
                ctl = c
                decoder.controller = c
                decoder.sinkRef = sink
                c
            },
            closeResources = { decoder.closed = true },
        )
        session.setPreviewSink(sink)
        return Built(session, source, sink, decoder) { requireNotNull(ctl) }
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

    private fun feed(session: WhisperLiveSession, samples: ShortArray, chunk: Int = 320): Int {
        var accepted = 0
        var off = 0
        while (off < samples.size) {
            val n = minOf(chunk, samples.size - off)
            if (session.offer(samples.copyOfRange(off, off + n))) accepted += n
            off += n
        }
        return accepted
    }

    private fun waitUntil(timeoutMs: Long = 8_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(2)
        }
        return condition()
    }

    /**
     * INT-6C §2 — oráculo pela AMOSTRA ESPERADA (não pelo estado produzido):
     * bloco com qualquer amostra não nula tem de ser SUCCESS com o texto do
     * decodificador (`b<índice>`); bloco todo zero tem de ser NO_SPEECH; o
     * texto final tem de terminar pela palavra do último bloco com fala.
     */
    private fun violacoesDeFala(
        entrada: ShortArray,
        blocos: List<PreviewBlockRecord>,
        finalText: String,
    ): List<String> {
        val out = ArrayList<String>()
        if (blocos.isEmpty()) return listOf("sem blocos")
        if (blocos.first().wsSample != 0L) out.add("primeiro bloco não começa em 0")
        if (blocos.last().weSample != entrada.size.toLong()) out.add("fim != áudio esperado")
        for (i in 1 until blocos.size) {
            if (blocos[i].wsSample != blocos[i - 1].weSample) out.add("partição não contígua em $i")
        }
        val comFala = ArrayList<PreviewBlockRecord>()
        for (b in blocos) {
            val ini = b.wsSample.coerceIn(0L, entrada.size.toLong()).toInt()
            val fim = b.weSample.coerceIn(0L, entrada.size.toLong()).toInt()
            var temFala = false
            for (i in ini until fim) if (entrada[i].toInt() != 0) { temFala = true; break }
            if (temFala) {
                comFala.add(b)
                if (b.state != PreviewBlockState.SUCCESS) {
                    out.add("bloco ${b.index} [$ini,$fim) tem amostra não nula mas estado=${b.state}")
                } else if (b.text.trim() != "b${b.index}") {
                    out.add("bloco ${b.index} tem fala mas texto='${b.text}'")
                }
            } else if (b.state != PreviewBlockState.NO_SPEECH) {
                out.add("bloco ${b.index} [$ini,$fim) é zeros mas estado=${b.state}")
            }
        }
        if (comFala.isEmpty()) out.add("nenhum bloco com fala")
        val esperado = comFala.joinToString(" ") { "b${it.index}" }
        if (!finalText.trim().endsWith(esperado)) {
            out.add("texto final '$finalText' não termina com '$esperado' (última palavra)")
        }
        return out
    }

    @Test(timeout = 20_000)
    fun streamingDireto_T1T2UmaVezComMesmoTextoEAtualizacoesEmOrdem() {
        val dir = temp.newFolder("direto")
        val b = build(dir, previewBlocksMode = false)
        b.session.start()
        try {
            feed(b.session, speechSamples(150))
            assertTrue("passada direta", waitUntil { b.decoder.windowCalls.get() >= 1 })
            val t1 = b.session.stop()
            assertTrue("T2 chegou", waitUntil { b.sink.events.any { it.startsWith("T2:") } })
            assertEquals("T1 sucesso", TranscriptionOutcome.Status.SUCCESS, t1.status)
            assertFalse("texto final não vazio", t1.text.isBlank())
            val t1s = b.sink.events.filter { it.startsWith("T1:") }
            val t2s = b.sink.events.filter { it.startsWith("T2:") }
            assertEquals("T1 uma vez", 1, t1s.size)
            assertEquals("T2 uma vez", 1, t2s.size)
            assertEquals("T1 e T2 mesmo texto sem pendência", t1s[0].removePrefix("T1:"), t2s[0].removePrefix("T2:"))
            val i1 = b.sink.events.indexOf(t1s[0])
            val i2 = b.sink.events.indexOf(t2s[0])
            assertTrue("T1 antes de T2", i1 < i2)
            assertTrue("display antes de T1", b.sink.events.take(i1).any { it.startsWith("display:") })
            assertTrue("nada depois do T2", b.sink.events.drop(i2 + 1).none { it.startsWith("T1:") || it.startsWith("T2:") })
        } finally {
            b.session.close()
        }
    }

    @Test(timeout = 25_000)
    fun streamingEmulado_Contrato_TextoFinalSemPreviaBlocosEmOrdemET1T2() {
        val dir = temp.newFolder("blocos")
        val decoder = FakeDecoder(windowText = "previa")
        val b = build(dir, previewBlocksMode = true, decoder = decoder)
        b.session.start()
        try {
            val entrada = silenceSamples(100) + speechSamples(100) + silenceSamples(50)
            feed(b.session, entrada)
            assertTrue(
                "bloco 0 resolvido",
                waitUntil {
                    b.controller().blocks?.track?.blocks?.any { it.state.name == "SUCCESS" } == true
                },
            )
            val t1 = b.session.stop()
            assertTrue("T2 chegou", waitUntil { b.sink.events.any { it.startsWith("T2:") } })
            assertEquals(TranscriptionOutcome.Status.SUCCESS, t1.status)
            val t1s = b.sink.events.filter { it.startsWith("T1:") }
            val t2s = b.sink.events.filter { it.startsWith("T2:") }
            assertEquals("T1 uma vez", 1, t1s.size)
            assertEquals("T2 uma vez", 1, t2s.size)
            val finalText = b.controller().finalText
            assertTrue("texto final tem bloco: $finalText", finalText.contains("b0"))
            assertFalse("prévia fora do texto final: $finalText", finalText.contains("previa"))
            val blocks = b.sink.events.filter { it.startsWith("block:") }
            assertTrue("bloco final publicado", blocks.any { it.contains(":SUCCESS:") })
            assertTrue("blocos em ordem de áudio", blocks.mapNotNull { it.split(":").getOrNull(1)?.toLongOrNull() }
                .zipWithNext().all { (a, b2) -> a <= b2 })
            val i1 = b.sink.events.indexOf(t1s[0])
            val i2 = b.sink.events.indexOf(t2s[0])
            assertTrue("display antes do T1", b.sink.events.take(i1).any { it.startsWith("display:") })
            assertTrue("T1 antes do T2", i1 < i2)
            assertTrue("nada depois do T2", b.sink.events.drop(i2 + 1).isEmpty())
            assertFalse("prévia não entra no texto de bloco", blocks.any { it.contains("previa") })
        } finally {
            b.session.close()
        }
    }

    @Test(timeout = 25_000)
    fun streamingEmuladoSemPrevia_SoBlocosInteirosSemPassadaDePrevia() {
        // INT-3A §2.1 — variante C escolhida: nenhuma passada de prévia, e cada
        // bloco fechado é decodificado UMA vez (sem fatia de 2 s).
        val dir = temp.newFolder("blocos-sem-previa")
        val decoder = FakeDecoder(windowText = "previa")
        val b = build(dir, previewBlocksMode = true, decoder = decoder, blockPreviewEnabled = false)
        b.session.start()
        try {
            val entrada = silenceSamples(100) + speechSamples(100) + silenceSamples(50)
            feed(b.session, entrada)
            assertTrue(
                "bloco 0 resolvido",
                waitUntil {
                    b.controller().blocks?.track?.blocks?.any { it.state.name == "SUCCESS" } == true
                },
            )
            val t1 = b.session.stop()
            assertTrue("T2 chegou", waitUntil { b.sink.events.any { it.startsWith("T2:") } })
            assertEquals(TranscriptionOutcome.Status.SUCCESS, t1.status)
            assertEquals("variante C não chama a prévia", 0, decoder.windowCalls.get())
            assertTrue("blocos decodificados", decoder.blockCalls.get() > 0)
            val blocks = b.controller().blocks!!.track.blocks
            val comFala = blocks.filter { bl ->
                (bl.wsSample until bl.weSample).any { i -> i < entrada.size && entrada[i.toInt()].toInt() != 0 }
            }
            val finalText = b.controller().finalText
            val violacoes = violacoesDeFala(entrada, blocks, finalText)
            assertEquals(
                "cada bloco fechado com fala decodifica uma única vez (sem fatia de 2 s)",
                comFala.size, decoder.blockCalls.get(),
            )
            assertTrue(
                "oráculo de fala (intervalos+texto+última palavra): ${violacoes.joinToString("; ")}",
                violacoes.isEmpty(),
            )
            assertFalse("prévia fora do texto final: $finalText", finalText.contains("previa"))
            assertTrue("T1 antes do T2", b.sink.events.indexOfFirst { it.startsWith("T1:") } <
                b.sink.events.indexOfFirst { it.startsWith("T2:") })
        } finally {
            b.session.close()
        }
    }

    /** INT-6C §2 — suprimir um bloco com fala tem de matar o oráculo desta suíte. */
    @Test(timeout = 25_000)
    fun oraculoDeFalaMataBlocoSuprimido() {
        val dir = temp.newFolder("oraculo")
        val decoder = FakeDecoder()
        val b = build(dir, previewBlocksMode = true, decoder = decoder, blockPreviewEnabled = false)
        b.session.start()
        try {
            val entrada = silenceSamples(20) + speechSamples(100) + silenceSamples(50)
            feed(b.session, entrada)
            assertTrue("áudio consumido", waitUntil(5_000L) {
                (b.controller().session?.capturedSamples() ?: 0L) == entrada.size.toLong()
            })
            b.session.stop()
            assertTrue("T2", waitUntil(8_000L) { b.sink.events.any { it.startsWith("T2:") } })
            val blocos = b.controller().blocks!!.track.blocks.toList()
            val finalText = b.controller().finalText
            val limpo = violacoesDeFala(entrada, blocos, finalText)
            assertTrue("linha de base sem violação: ${limpo.joinToString("; ")}", limpo.isEmpty())
            val alvo = blocos.first { bl ->
                (bl.wsSample until bl.weSample).any { i -> i < entrada.size && entrada[i.toInt()].toInt() != 0 }
            }
            val suprimido = blocos.map {
                if (it.index == alvo.index) it.copy(state = PreviewBlockState.NO_SPEECH, text = "") else it
            }
            assertTrue(
                "suprimir o bloco ${alvo.index} com fala tem de matar a prova",
                violacoesDeFala(entrada, suprimido, finalText).isNotEmpty(),
            )
        } finally {
            b.session.close()
        }
    }

    @Test(timeout = 30_000)
    fun reservaFicaAteT2EMotorNaoFechaAntesDaConclusao() {
        val dir = temp.newFolder("lease")
        val lease = LocalAsrOperations.reserve()
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val decoder = FakeDecoder()
        // O recibo `live_stream_terminal` sai DEPOIS do T1 e ANTES do T2/conclusão:
        // segurar aqui prova que a reserva e o motor continuam com a sessão.
        val b = build(dir, previewBlocksMode = true, decoder = decoder, lease = lease) { name ->
            if (name == "live_stream_terminal") {
                entered.countDown()
                try {
                    gate.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        b.session.start()
        try {
            feed(b.session, speechSamples(100))
            Thread.sleep(100)
            val t1 = b.session.stop()
            assertEquals(TranscriptionOutcome.Status.SUCCESS, t1.status)
            // T1 já saiu, mas o recibo ainda segura o worker antes do T2: a
            // reserva e o motor NÃO podem ter sido liberados.
            assertTrue("T1 chegou", waitUntil { b.sink.events.any { it.startsWith("T1:") } })
            assertTrue("worker segura no recibo terminal", entered.await(5, TimeUnit.SECONDS))
            assertFalse("conclusão ainda não terminou", b.sink.events.any { it.startsWith("T2:") })
            assertFalse("motor não fechou antes do T2", decoder.closed)
            val adquiriu = CountDownLatch(1)
            val outra = Thread {
                val l2 = LocalAsrOperations.reserve()
                l2.close()
                adquiriu.countDown()
            }
            outra.isDaemon = true
            outra.start()
            assertFalse("nova sessão espera a anterior", adquiriu.await(200, TimeUnit.MILLISECONDS))
            gate.countDown()
            assertTrue("T2 chegou", waitUntil { b.sink.events.any { it.startsWith("T2:") } })
            assertTrue("reserva liberada depois do T2", adquiriu.await(5, TimeUnit.SECONDS))
            assertTrue("motor fechou depois do T2", waitUntil { decoder.closed })
            val t2s = b.sink.events.filter { it.startsWith("T2:") }
            assertEquals("T2 único", 1, t2s.size)
        } finally {
            gate.countDown()
            b.session.close()
        }
    }

    @Test(timeout = 10_000)
    fun sessaoAtualNemotronFechaMotorAntesDeRetornar() {
        // A sessão atual (Nemotron) tem T1 = terminal único: o backend fecha
        // antes de stopAndFinish devolver — o teste documenta por que a sessão
        // do Whisper precisou segurar motor/reserva até o T2.
        val dir = temp.newFolder("nemotron")
        val closed = AtomicBoolean(false)
        val backend = object : NemotronEngine.StreamingBackend {
            override fun accept(pcm: FloatArray) {}
            override fun drainPartial(): String = ""
            override fun finishNative(): String = "ok"
            override fun newStream() = Unit
            override fun closeStream() = Unit
            override fun closeAll() { closed.set(true) }
        }
        val engine = NemotronEngine({ backend }, chunkMs = 560, threads = 1)
        engine.start()
        val session = LocalAsrLiveSession(engine, dir, startThread = false)
        try {
            session.offer(ShortArray(320) { 100 })
            session.pumpOnce()
            val outcome = session.stop()
            assertEquals(TranscriptionOutcome.Status.SUCCESS, outcome.status)
            assertTrue("backend fechou antes do retorno do T1", closed.get())
        } finally {
            runCatching { session.close() }
        }
    }

    @Test(timeout = 25_000)
    fun pausaRecusaAudioPausadoEBlocosSeguemContiguos() {
        val dir = temp.newFolder("pausa")
        val b = build(dir, previewBlocksMode = true)
        b.session.start()
        try {
            assertTrue("fala aceita", feed(b.session, speechSamples(100)) > 0)
            b.session.setPaused(true)
            val pausado = feed(b.session, speechSamples(100))
            assertEquals("áudio pausado não entra", 0, pausado)
            b.session.setPaused(false)
            assertTrue("fala após retomar aceita", feed(b.session, speechSamples(50)) > 0)
            // silêncio fecha o bloco aberto
            feed(b.session, silenceSamples(50))
            assertTrue(
                "bloco resolvido",
                waitUntil {
                    b.controller().blocks?.track?.blocks?.any { it.state.name == "SUCCESS" } == true
                },
            )
            val t1 = b.session.stop()
            assertTrue("T2", waitUntil { b.sink.events.any { it.startsWith("T2:") } })
            assertEquals(TranscriptionOutcome.Status.SUCCESS, t1.status)
            val blocks = b.controller().blocks?.track?.blocks.orEmpty()
            assertTrue("há bloco final", blocks.isNotEmpty())
            // Blocos contíguos em amostras (pausa não abre lacuna).
            for (i in 1 until blocks.size) {
                assertEquals("bloco $i contíguo", blocks[i - 1].weSample, blocks[i].wsSample)
            }
        } finally {
            b.session.close()
        }
    }

    @Test(timeout = 15_000)
    fun cancelarEntregaTerminalHonestoELiberaReserva() {
        val dir = temp.newFolder("cancel")
        val lease = LocalAsrOperations.reserve()
        val b = build(dir, previewBlocksMode = true, lease = lease)
        b.session.start()
        try {
            feed(b.session, speechSamples(80))
            Thread.sleep(50)
            val outcome = b.session.cancel()
            assertEquals(TranscriptionOutcome.Status.CANCELLED, outcome.status)
            assertTrue("T2 cancelado", waitUntil { b.sink.events.any { it.startsWith("T2:CANCELLED") } })
            val t1s = b.sink.events.filter { it.startsWith("T1:") }
            assertEquals("T1 único", 1, t1s.size)
            val outro = LocalAsrOperations.reserve()
            outro.close()
        } finally {
            b.session.close()
        }
    }

    @Test(timeout = 10_000)
    fun falhaAoAbrirNaoReservaNemGrava() {
        val dir = temp.newFolder("abrir")
        val b = build(dir, previewBlocksMode = false)
        // Sem start: a sessão não iniciou captura nem criou arquivos.
        assertFalse(b.session.offer(ShortArray(320) { 1 }))
        assertTrue("pasta vazia", dir.listFiles().orEmpty().isEmpty())
        b.session.close()
    }

    @Test(timeout = 25_000)
    fun decodeLentoNaoPerdeNenhumaAmostraAceita() {
        val dir = temp.newFolder("lento")
        val decoder = FakeDecoder(slowBlockMs = 120L)
        val b = build(dir, previewBlocksMode = true, decoder = decoder)
        b.session.start()
        try {
            // O decode de bloco demora 120 ms; o restante do áudio continua
            // chegando e precisa ficar retido (nenhuma amostra perdida).
            val accepted = feed(b.session, silenceSamples(100) + speechSamples(100) + silenceSamples(50) + speechSamples(50) + silenceSamples(50))
            assertTrue("áudio aceito", accepted > 0)
            assertTrue(
                "blocos resolvidos",
                waitUntil(8_000L) {
                    b.controller().blocks?.track?.blocks?.let { bl -> bl.isNotEmpty() && bl.all { it.state.name == "SUCCESS" } } == true
                },
            )
            val t1 = b.session.stop()
            assertTrue("T2", waitUntil { b.sink.events.any { it.startsWith("T2:") } })
            assertEquals(TranscriptionOutcome.Status.SUCCESS, t1.status)
            val captured = b.controller().session?.capturedSamples() ?: 0L
            assertEquals("todas as amostras aceitas preservadas", accepted.toLong(), captured)
            val blocks = b.controller().blocks?.track?.blocks.orEmpty()
            for (i in 1 until blocks.size) {
                assertEquals("bloco $i contíguo", blocks[i - 1].weSample, blocks[i].wsSample)
            }
            assertEquals("fim da trilha = áudio capturado", captured, blocks.last().weSample)
        } finally {
            b.session.close()
        }
    }

    @Test(timeout = 120_000)
    fun duzentosCiclosSemExcecaoThreadVivaOuArquivoEsquecido() {
        val dir = temp.newFolder("ciclos")
        val decoder = FakeDecoder()
        repeat(200) { i ->
            val b = build(dir, previewBlocksMode = false, decoder = decoder, t1TimeoutMs = 2_000L, t2TimeoutMs = 2_000L)
            b.session.start()
            try {
                assertTrue("aceita no ciclo $i", b.session.offer(ShortArray(320) { 100 }))
                val out = b.session.stop()
                assertTrue(
                    "terminal no ciclo $i: ${out.status}",
                    out.status == TranscriptionOutcome.Status.SUCCESS || out.status == TranscriptionOutcome.Status.NO_SPEECH
                )
                assertTrue("T2 no ciclo $i", waitUntil(2_000L) { b.sink.events.any { it.startsWith("T2:") } })
            } finally {
                b.session.close()
            }
            val vivos = Thread.getAllStackTraces().keys.count { it.isAlive && it.name == "whisper-live-session" }
            assertEquals("nenhuma thread viva no ciclo $i", 0, vivos)
        }
        val restos = dir.listFiles().orEmpty().filter { it.isFile }
        assertTrue("nenhum arquivo esquecido: $restos", restos.isEmpty())
    }
}
