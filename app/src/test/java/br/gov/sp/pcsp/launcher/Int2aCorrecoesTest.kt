package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveRouteReferenceCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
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
import java.util.concurrent.atomic.AtomicReference

/**
 * INT-2A §3.1 — provas dos itens 5, 7, 11 e 12 da ordem (defeitos que os nove
 * testes do revisor não cobrem): reserva da abertura, admissão do Streaming
 * emulado no produto, cancelamento não bloqueante e recibos/logs iguais aos do
 * original. Decodificadores simulados; nenhum aparelho.
 */
class Int2aCorrecoesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun root() = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private fun source(name: String) =
        File(root(), "java/br/gov/sp/pcsp/launcher/$name").readText()

    private class Sink : PreviewSink {
        val ev = CopyOnWriteArrayList<String>()
        override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) { ev += "display" }
        override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {
            ev += "block:$blockId:$terminal"
        }
        override fun onConclusionPending(t1: TranscriptionOutcome) { ev += "T1:${t1.status}" }
        override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
            ev += "T2:${outcome.status}"
        }
    }

    private class Dec(
        val blockMs: Long = 0L,
        val windowFail: Throwable? = null,
        override val windowRoute: String = "ORT",
        val onBlock: (() -> Unit)? = null,
        val blockText: (Int) -> String = { "b$it" },
    ) : WhisperLiveDecoder {
        override val blockRoute: String = if (windowRoute == "ORT") "ORT/arquivo" else "cpp/arquivo"
        override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
            windowFail?.let { throw it }
            return LiveChunkResult.Success("previa")
        }
        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            onBlock?.invoke()
            if (blockMs > 0L) Thread.sleep(blockMs)
            return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, blockText(blockIndex), route = blockRoute)
        }
    }

    private fun settings() = LiveJobSettings("pt", "teste", "teste", 1, 1, false, false, "")

    private class Built(
        val session: WhisperLiveSession,
        val sink: Sink,
        val events: CopyOnWriteArrayList<String>,
        val logs: CopyOnWriteArrayList<String>,
    )

    private fun build(
        dir: File,
        blocos: Boolean,
        dec: WhisperLiveDecoder,
        wallClockMs: () -> Long = { 424242L },
        shouldCapture: () -> Boolean = { true },
        onEvent: (String, String) -> Unit = { _, _ -> },
    ): Built {
        val sink = Sink()
        val events = CopyOnWriteArrayList<String>()
        val logs = CopyOnWriteArrayList<String>()
        val clock: () -> Long = { System.nanoTime() / 1_000_000L }
        val session = WhisperLiveSession(
            source = OfferPcmSource(), lease = null, clock = clock, startImmediately = false,
            buildController = { src, hooks ->
                WhisperLiveController(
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
                    decoder = dec,
                    previewBlocksMode = blocos,
                    event = { n, i, f ->
                        events += "$n|$i|$f"
                        onEvent(n, f)
                    },
                    hooks = hooks,
                    shouldCapture = shouldCapture,
                    wallClockMs = wallClockMs,
                    logInfo = { logs += "I:$it" },
                    logWarn = { logs += "W:$it" },
                    logError = { m, t -> logs += "E:$m:${t.javaClass.simpleName}" },
                )
            },
        )
        session.setPreviewSink(sink)
        return Built(session, sink, events, logs)
    }

    private fun fala(frames: Int): ShortArray {
        val o = ShortArray(frames * 320)
        for (f in 0 until frames) {
            val a = if (f % 4 == 3) 100 else 6000
            for (i in 0 until 320) o[f * 320 + i] = (if (i % 2 == 0) a else -a).toShort()
        }
        return o
    }
    private fun silencio(frames: Int) = ShortArray(frames * 320)
    private fun feed(s: WhisperLiveSession, x: ShortArray) {
        var o = 0
        while (o < x.size) {
            val n = minOf(320, x.size - o)
            if (!s.offer(x.copyOfRange(o, o + n))) break
            o += n
        }
    }
    private fun ate(ms: Long, c: () -> Boolean): Boolean {
        val d = System.nanoTime() + ms * 1_000_000L
        while (System.nanoTime() < d) { if (c()) return true; Thread.sleep(3) }
        return c()
    }

    private fun refl(c: WhisperLiveController): String = ""


    private fun codeOnly(src: String): String =
        src.replace(Regex("/\\*[\\s\\S]*?\\*/"), " ").replace(Regex("(?m)//.*$"), " ")

    @Test
    fun item13_controladorESessaoNaoSeguramATela() {
        val ctl = codeOnly(source("WhisperLiveController.kt"))
        assertFalse("controlador sem Android/Activity", ctl.contains("android.app.Activity") || ctl.contains("Activity"))
        assertFalse("controlador sem Context", ctl.contains("android.content.Context") || Regex("\\bContext\\b").containsMatchIn(ctl))
        assertFalse("controlador sem View", ctl.contains("android.view.") || Regex("\\bView\\b").containsMatchIn(ctl))
        assertFalse("controlador sem Toast", Regex("\\bToast\\b").containsMatchIn(ctl))
        val sess = codeOnly(source("WhisperLiveSession.kt"))
        assertFalse("sessão sem Activity", sess.contains("Activity"))
        assertFalse("sessão sem View", sess.contains("android.view.") || Regex("\\bView\\b").containsMatchIn(sess))
        assertFalse("sessão sem Toast", Regex("\\bToast\\b").containsMatchIn(sess))
        assertFalse(
            "sessão não guarda Context em campo",
            Regex("(private|internal|public)?\\s*(val|var)\\s+\\w+\\s*:\\s*Context\\b").containsMatchIn(sess),
        )
    }

    @Test(timeout = 30_000)
    fun item4_pararAntesDeASessaoExistirECumpridoQuandoElaNasce() {
        val dir = temp.newFolder("parar-antes")
        val clock: () -> Long = { 1_000_000L }
        val audio = ByteArray(16_000 * 2) // 0,5 s de silêncio
        val source = object : LivePcmSource {
            private var pos = 0
            override fun read(buffer: ByteArray): Int {
                if (pos >= audio.size) return 0
                val n = minOf(buffer.size, audio.size - pos)
                System.arraycopy(audio, pos, buffer, 0, n)
                pos += n
                return n
            }
            override fun close() {}
        }
        val ctl = WhisperLiveController(
            source = source,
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
            decoder = Dec(),
            previewBlocksMode = false,
            event = { _, _, _ -> },
            hooks = object : WhisperLiveController.Hooks() {},
            blockReadFailure = { false },
            shouldCapture = { true },
            externallyCancelled = { false },
            preemptNative = null,
            schedulePreempt = { _, _ -> },
            streamingFlags = WhisperLiveController.StreamingFlags(
                pedido = false, liberado = false, bloqueadoPelaRota = false, motivo = "",
            ),
            streamingKey = "desligada",
            blockStartupError = null,
            publishFinal = { _, _, _ -> WhisperLivePublishInfo() },
            jobStartedAtMs = 0L,
        )
        assertTrue("antes de executar não há sessão", ctl.session == null)
        ctl.requestStop(clock())
        var terminou = false
        val runner = Thread({ ctl.execute(); terminou = true }, "parar-antes")
        runner.start()
        try {
            assertTrue("sessão nasceu", ate(8_000) { ctl.session != null })
            assertTrue(
                "Parar anterior aplicado na sessão nascente",
                ate(8_000) { ctl.session?.isStopRequested() == true },
            )
            assertTrue("terminal sem cancelar", ate(10_000) { terminou })
            assertTrue("T1 emitido", ctl.t1 != null)
            assertTrue("T2 emitido", ctl.t2 != null)
        } finally {
            ctl.cancel()
            runner.join(3_000)
        }
    }

    @Test(timeout = 40_000)
    fun item5_reservaVoltaEmQualquerSaidaDeOpenEAEsperaAceitaCancelamento() {
        // Guarda: release devolve o lease uma vez; transfer deixa com a sessão.
        val lease = LocalAsrOperations.reserve()
        val guard = ReservationGuard(lease)
        assertTrue("release fecha o lease da abertura", guard.release())
        assertFalse("release é idempotente", guard.release())
        LocalAsrOperations.reserve().close()

        val lease2 = LocalAsrOperations.reserve()
        val guard2 = ReservationGuard(lease2)
        guard2.transfer()
        assertFalse("transferido para a sessão não volta", guard2.release())
        val pegou = AtomicBoolean(false)
        val t = Thread { val l = LocalAsrOperations.reserve(); pegou.set(true); l.close() }
        t.isDaemon = true
        t.start()
        t.join(300)
        assertFalse("lease transferido continua preso até a sessão fechar", pegou.get())
        lease2.close()
        t.join(3_000)
        assertTrue("lease volta depois de fechado", pegou.get())

        // A espera pela reserva aceita cancelamento.
        val preso = LocalAsrOperations.reserve()
        val cancelar = AtomicBoolean(false)
        val erro = AtomicReference<Throwable?>(null)
        val espera = Thread {
            try { LocalAsrOperations.reserve { cancelar.get() } } catch (e: Throwable) { erro.set(e) }
        }
        espera.isDaemon = true
        espera.start()
        Thread.sleep(100)
        cancelar.set(true)
        espera.join(3_000)
        assertTrue("espera cancelada: ${erro.get()}", erro.get() is java.util.concurrent.CancellationException)
        preso.close()

        // Fonte: `open` passa o cancelamento ao reserve e devolve o lease no finally.
        val src = source("WhisperLiveSession.kt")
        assertTrue("reserve aceita cancelamento no open", src.contains("LocalAsrOperations.reserve(cancelled)"))
        assertTrue("open guarda o lease", src.contains("val guard = ReservationGuard(lease)"))
        assertTrue("open transfere o lease só ao devolver a sessão", src.contains("guard.transfer()"))
        val fim = src.indexOf("if (guard.release())")
        assertTrue("finally devolve o lease em toda saída", fim >= 0)
        val cauda = src.substring(fim, minOf(src.length, fim + 900))
        assertTrue("saída de falha fecha o pacote", cauda.contains("packageHandle?.close()"))
        // INT-2B §4: a saída de falha também solta o modelo nativo e o agendador.
        assertTrue("saída de falha solta o modelo nativo", cauda.contains("WhisperProductNative.release"))
        assertTrue("saída de falha desliga o agendador", cauda.contains("scheduler?.shutdownNow()"))
    }

    @Test(timeout = 30_000)
    fun item7_admissaoDaRotaDecideOStreamingEmuladoNoProduto() {
        // Rota NÃO admitida (sem medição para Tiny × ORT HYBRID): pedido fica
        // registrado, liberação não.
        val bloqueada = WhisperLiveSessions.planFor(
            WhisperLocalModel.TINY, PreviewBlockRoute.ORT_HYBRID, storedPreference = true,
        )
        assertTrue("pedido mantido: ${bloqueada.decision}", bloqueada.decision.pedido)
        assertFalse("não libera em rota não admitida: ${bloqueada.decision}", bloqueada.decision.liberado)
        assertTrue("marcado como bloqueado pela rota", bloqueada.decision.bloqueadoPelaRota)
        assertTrue("motivo não vazio: '${bloqueada.decision.motivo}'", bloqueada.decision.motivo.isNotBlank())

        // Turbo + ORT NPU é a rota medida: libera.
        val liberada = WhisperLiveSessions.planFor(
            WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU, storedPreference = true,
        )
        assertTrue("liberado na rota admitida: ${liberada.decision}", liberada.decision.liberado)
        assertFalse(liberada.decision.bloqueadoPelaRota)

        // Preferência gravada false vence o default: não pede nem libera.
        val desmarcada = WhisperLiveSessions.planFor(
            WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU, storedPreference = false,
        )
        assertFalse(desmarcada.decision.pedido)
        assertFalse(desmarcada.decision.liberado)

        // Turbo + ORT CPU também não é admitida.
        val cpu = WhisperLiveSessions.planFor(
            WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_CPU, storedPreference = true,
        )
        assertFalse("Turbo CPU não libera emulado", cpu.decision.liberado)

        // O produto usa a decisão, não a preferência crua.
        val src = source("WhisperLiveSession.kt")
        assertTrue(src.contains("val previewBlocksMode = plan.decision.liberado"))
        assertTrue(src.contains("pedido = plan.decision.pedido"))
        assertTrue(src.contains("liberado = plan.decision.liberado"))
        assertTrue(src.contains("bloqueadoPelaRota = plan.decision.bloqueadoPelaRota"))
        assertTrue(src.contains("motivo = plan.decision.motivo"))
    }

    @Test(timeout = 30_000)
    fun item8_custoEPendenciaDeBenchmarkSaoPorModeloERota() {
        val tela = LiveRouteReferenceCost.resolve("Large V3 Turbo", PreviewBlockRoute.ORT_NPU.id)
        val curto = LiveRouteReferenceCost.resolve("v3Turbo", "NPU W8A16")
        assertEquals("1.131 ms da tabela", 1_131L, tela.decodeMsPerWindow)
        assertEquals("nome de tela não muda o custo", curto.decodeMsPerWindow, tela.decodeMsPerWindow)
        assertEquals(
            "benchmark do Nemotron não vale para o Whisper",
            false,
            LiveRouteReferenceCost.benchmarkMatches(
                "local.n560", "local.n560",
                LiveRouteReferenceCost.modelKey("Large V3 Turbo"),
                LiveRouteReferenceCost.routeKey("ort-npu"),
            ),
        )
        assertTrue(
            "benchmark do mesmo modelo e rota vale",
            LiveRouteReferenceCost.benchmarkMatches(
                "local.whisper-v3turbo-stream", "ort-npu",
                LiveRouteReferenceCost.modelKey("Large V3 Turbo"),
                LiveRouteReferenceCost.routeKey("ort-npu"),
            ),
        )
        assertTrue(
            "benchmark de outra rota não vale",
            !LiveRouteReferenceCost.benchmarkMatches(
                "local.whisper-v3turbo-stream", "ort-cpu",
                LiveRouteReferenceCost.modelKey("Large V3 Turbo"),
                LiveRouteReferenceCost.routeKey("ort-npu"),
            ),
        )
    }

    @Test(timeout = 30_000)
    fun item11_requestCancelNaoBloqueiaNaThreadDaTela() {
        val entrou = CountDownLatch(1)
        val liberar = CountDownLatch(1)
        val dec = Dec(onBlock = { entrou.countDown(); liberar.await(10, TimeUnit.SECONDS) })
        val b = build(temp.newFolder(), true, dec)
        b.session.start()
        try {
            feed(b.session, silencio(20) + fala(200) + silencio(50) + fala(100))
            assertTrue("decode de bloco em voo", entrou.await(8, TimeUnit.SECONDS))
            val live: LocalAsrLive = b.session
            val t0 = System.nanoTime()
            live.requestCancel()
            val ms = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("requestCancel não pode bloquear (levou ${ms}ms)", ms < 1_000L)
            assertTrue("cancelamento registrado no controlador", b.session.terminal.cancelled)
            liberar.countDown()
            assertTrue(
                "terminal chega depois do cancelamento; sink=${b.sink.ev}",
                ate(8_000) { b.sink.ev.any { it.startsWith("T2:") } },
            )
        } finally {
            liberar.countDown()
            b.session.close()
        }
    }

    @Test(timeout = 30_000)
    fun item11_requestCancelDoNemotronNaoBloqueiaComMotorEmVoo() {
        val entrou = CountDownLatch(1)
        val liberar = CountDownLatch(1)
        val backend = object : NemotronEngine.StreamingBackend {
            override fun accept(pcm: FloatArray) { entrou.countDown(); liberar.await(10, TimeUnit.SECONDS) }
            override fun drainPartial() = ""
            override fun finishNative() = "ok"
            override fun newStream() = Unit
            override fun closeStream() = Unit
            override fun closeAll() = Unit
        }
        val engine = NemotronEngine({ backend }, chunkMs = 560, threads = 1)
        engine.start()
        val session = LocalAsrLiveSession(engine, temp.newFolder())
        try {
            session.offer(ShortArray(16_000) { 100 })
            assertTrue("motor aceitando em voo", entrou.await(8, TimeUnit.SECONDS))
            val live: LocalAsrLive = session
            val t0 = System.nanoTime()
            live.requestCancel()
            val ms = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("requestCancel do Nemotron não pode bloquear (${ms}ms)", ms < 1_000L)
        } finally {
            liberar.countDown()
            session.close()
        }
    }

    @Test(timeout = 60_000)
    fun item12_rotaDaConclusaoEhADoWavDaSessao() {
        val dec = Dec(blockMs = 1_200L)
        val b = build(temp.newFolder(), true, dec)
        b.session.start()
        try {
            feed(
                b.session,
                silencio(20) + fala(850) + silencio(50) + fala(850) + silencio(50) + fala(850) + silencio(50) + fala(500),
            )
            assertTrue(
                "blocos/pendências",
                ate(8_000) { (b.session.terminal.blocks?.track?.blocks?.size ?: 0) >= 3 },
            )
            b.session.stop()
            assertTrue(
                "conclusão decodificou do WAV: ${b.events}",
                ate(30_000) {
                    b.events.any { it.startsWith("live_preview_block_conclusao|") && it.contains("\"route\":\"ORT/sessao-wav\"") }
                },
            )
        } finally {
            b.session.close()
        }
        assertEquals("ORT usa ORT/sessao-wav", "ORT/sessao-wav", dec.conclusionRoute)
        val cpp = object : WhisperLiveDecoder {
            override val windowRoute = "cpp"
            override val blockRoute = "cpp/arquivo"
            override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean) =
                LiveChunkResult.NoSpeech("silencio")
            override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean) =
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = blockRoute)
        }
        assertEquals("cpp usa cpp/arquivo", "cpp/arquivo", cpp.conclusionRoute)
    }

    @Test(timeout = 30_000)
    fun item12_falhaDeDecodePreservaTipoEFase() {
        val b = build(
            temp.newFolder(),
            false,
            Dec(windowFail = IllegalArgumentException("encoder mel falhou")),
        )
        b.session.start()
        try {
            feed(b.session, silencio(10) + fala(500))
            assertTrue(
                "falha registrada com tipo e fase: ${b.events}",
                ate(10_000) {
                    b.events.any {
                        it.startsWith("live_stream_decode_failure|") &&
                            it.contains("\"exception_type\":\"IllegalArgumentException\"") &&
                            it.contains("\"phase\":\"encoder\"")
                    }
                },
            )
        } finally {
            b.session.stop()
            b.session.close()
        }
    }

    @Test(timeout = 30_000)
    fun item12_logsDoOriginalErelogioDoNomeDoWav() {
        // O nome do WAV da sessão usa o relógio de parede (System.currentTimeMillis),
        // injetado aqui para prova: gen1-424242.
        val dir = temp.newFolder("wav")
        val b = build(dir, true, Dec(), wallClockMs = { 424242L })
        b.session.start()
        try {
            feed(b.session, silencio(10) + fala(150) + silencio(20))
            val wav = File(dir, "whisper_sessoes/gen1-424242/sessao-gen1-424242.wav")
            assertTrue("WAV da sessão com o relógio de parede: ${wav.path}", ate(5_000) { wav.isFile })
        } finally {
            b.session.stop()
            b.session.close()
        }

        // Falha ao abrir a sessão de blocos continua indo ao log (W), como Log.w.
        val arquivo = temp.newFile("cache-que-e-arquivo")
        val falhou = build(arquivo, true, Dec())
        falhou.session.start()
        try {
            // INT-40 — a espera começa quando o worker da segunda sessão
            // demonstra que começou a rodar (primeiro log do controller). Sob
            // carga da CI, o thread pode demorar mais de 8 s só para ser
            // agendado; o aviso da falha é emitido logo em seguida. A
            // verificação continua sendo a mensagem exata abaixo.
            assertTrue(
                "worker da segunda sessão iniciou: ${falhou.logs}",
                ate(15_000) { falhou.logs.any { it.startsWith("I:live_spool_orphans origem=sessao") } },
            )
            assertTrue(
                "log da falha de abertura dos blocos: ${falhou.logs}",
                ate(8_000) { falhou.logs.any { it.startsWith("W:ASW7A: não foi possível abrir a sessão de blocos") } },
            )
        } finally {
            falhou.session.stop()
            falhou.session.close()
        }

        // Exceção no laço continua indo ao log (E), como Log.e do original.
        val quebrado = build(
            temp.newFolder("erro"),
            false,
            Dec(),
            onEvent = { name, _ -> if (name == "live_stream_pass_request") error("exceção simulada no laço") },
        )
        quebrado.session.start()
        try {
            feed(quebrado.session, silencio(10) + fala(200))
            assertTrue(
                "exceção do laço no log: ${quebrado.logs}",
                ate(10_000) { quebrado.logs.any { it.startsWith("E:ASW4B: sessão ao vivo falhou") } },
            )
        } finally {
            quebrado.session.close()
        }
    }
}
