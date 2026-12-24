package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveStreamSession
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateEvaluation
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
 * INT-2A §3.2/§3.3 — RETRATO e IGUALDADE do caminho antigo (`402506a98`) contra
 * o controlador novo. O antigo roda pela cópia só de teste
 * [LegacyLivePathHarness] (corpo de `runLiveStreamLabPath` com dependências da
 * Activity trocadas por parâmetros); o novo, por [WhisperLiveController], com
 * o MESMO áudio, os MESMOS decodificadores simulados, a MESMA porta e um
 * relógio fixo (os dois veem o mesmo áudio no mesmo instante). Só podem mudar
 * horários (normalizados) e identificadores.
 */
class Int2aEqualidadeTest {
    @get:Rule val temp = TemporaryFolder()

    private val longPcm: ByteArray by lazy {
        File("E:/SIG-whisper-testes/ASW5I/fixtures/asw5i-LONG-300S.pcm").readBytes()
    }
    private val micPcm: ByteArray by lazy {
        wavData(File("E:/SIG-whisper-testes/ASW7C/aparelho/wav/asw7c-m-microfone.wav"))
    }
    private val silencioPcm: ByteArray by lazy { ByteArray(16_000 * 2 * 30) }

    /** 30 s de ruído determinístico: o cenário de silêncio/ruído entrega áudio de verdade. */
    private val ruidoPcm: ByteArray by lazy {
        val rnd = java.util.Random(20261224L)
        val out = ByteArray(16_000 * 2 * 30)
        var o = 0
        repeat(16_000 * 30) {
            val v = rnd.nextInt(2401) - 1200
            out[o++] = (v and 0xff).toByte()
            out[o++] = ((v shr 8) and 0xff).toByte()
        }
        out
    }

    /** Áudio sintético da versão padrão: 4 s de "fala" sem depender de E:. */
    private val curtoPcm: ByteArray by lazy {
        val frames = 4 * 50
        val out = ByteArray(frames * 320 * 2)
        var o = 0
        for (f in 0 until frames) {
            val a = if (f % 4 == 3) 100 else 6000
            for (i in 0 until 320) {
                val v = if (i % 2 == 0) a else -a
                out[o++] = (v and 0xff).toByte()
                out[o++] = ((v shr 8) and 0xff).toByte()
            }
        }
        out
    }

    private enum class GateMode { SPEECH, NO_SPEECH, FAILURE }

    private class FakeGate(
        private val mode: GateMode,
        private val sleepMs: Long,
        val probes: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger(0),
        val outcomes: java.util.concurrent.CopyOnWriteArrayList<String> = java.util.concurrent.CopyOnWriteArrayList(),
    ) : PreviewBlockSpeechGate {
        override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation {
            probes.incrementAndGet()
            if (sleepMs > 0L) {
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            val outcome = when (mode) {
                GateMode.SPEECH -> PreviewBlockGateOutcome.Speech
                GateMode.NO_SPEECH -> PreviewBlockGateOutcome.NoSpeech
                GateMode.FAILURE -> PreviewBlockGateOutcome.Failure("porta simulada falhou")
            }
            outcomes += when (outcome) {
                PreviewBlockGateOutcome.Speech -> "Speech"
                PreviewBlockGateOutcome.NoSpeech -> "NoSpeech"
                is PreviewBlockGateOutcome.Failure -> "Failure"
            }
            return PreviewBlockGateEvaluation(outcome, sleepMs / 1000.0)
        }
    }

    private fun wavData(f: File): ByteArray {
        val b = f.readBytes()
        var i = 12
        while (i + 8 <= b.size) {
            val id = String(b, i, 4, Charsets.US_ASCII)
            val len = (b[i + 4].toInt() and 0xFF) or ((b[i + 5].toInt() and 0xFF) shl 8) or
                ((b[i + 6].toInt() and 0xFF) shl 16) or ((b[i + 7].toInt() and 0xFF) shl 24)
            if (id == "data") return b.copyOfRange(i + 8, minOf(b.size, i + 8 + len))
            i += 8 + len + (len and 1)
        }
        return b
    }

    private enum class Action { STOP_EARLY, STOP_HALF, STOP_ALL, STOP_DECODE, STOP_CONCLUSION, CANCEL, EXIT }

    private data class Scenario(
        val id: String,
        val blocks: Boolean,
        val pcm: ByteArray,
        val limitBytes: Int,
        val action: Action,
        val holdDecode: Boolean = false,
        val failReadBlock: Int? = null,
        val sourceFailAfter: Int? = null,
        val decoderThrows: Boolean = false,
        val gateMode: GateMode = GateMode.SPEECH,
        val gateSleepMs: Long = 0L,
        /** "cpp" para palavras posicionadas; "ort" para o caminho que captura exceções. */
        val route: String = "cpp",
    )

    private fun scenarios(blocks: Boolean, short: Boolean = false): List<Scenario> {
        val mode = if (blocks) "emulado" else "direto"
        if (short) {
            return listOf(
                Scenario("$mode-curto", blocks, curtoPcm, curtoPcm.size, Action.STOP_ALL),
            )
        }
        val base = mutableListOf(
            // Pontos 2/3 do §1: silêncio e ruído entregam 30 s reais, com a
            // porta ligada nos dois lados e "termina" medido antes do cancelamento.
            Scenario(
                "$mode-silencio30", blocks, silencioPcm, silencioPcm.size, Action.STOP_ALL,
                gateMode = GateMode.NO_SPEECH,
            ),
            Scenario(
                "$mode-ruido30", blocks, ruidoPcm, ruidoPcm.size, Action.STOP_ALL,
                gateMode = GateMode.NO_SPEECH,
            ),
            Scenario("$mode-mic", blocks, micPcm, micPcm.size, Action.STOP_ALL),
            Scenario("$mode-parar-meio", blocks, micPcm, (micPcm.size / 2) and -2, Action.STOP_HALF),
            Scenario("$mode-parar-tudo", blocks, longPcm, longPcm.size, Action.STOP_ALL),
            Scenario(
                "$mode-parar-decode", blocks, longPcm, longPcm.size, Action.STOP_DECODE,
                holdDecode = true, gateSleepMs = 20L,
            ),
            Scenario("$mode-cancelar", blocks, micPcm, micPcm.size, Action.CANCEL),
            Scenario("$mode-sair", blocks, longPcm, longPcm.size, Action.EXIT),
            Scenario(
                "$mode-falha-leitura", blocks, longPcm, longPcm.size, Action.STOP_ALL,
                failReadBlock = if (blocks) 0 else null,
                sourceFailAfter = if (blocks) null else longPcm.size / 2,
            ),
            Scenario("$mode-parar-conclusao", blocks, longPcm, longPcm.size, Action.STOP_CONCLUSION),
            Scenario(
                "$mode-porta-falha", blocks, longPcm, longPcm.size, Action.STOP_ALL,
                gateMode = GateMode.FAILURE,
            ),
        )
        // O revisor cobriu a exceção de decode no streaming direto; no modo
        // emulado o caminho antigo prende a captura no primeiro preview
        // decodificado (limitação do harness congelado, não do produto novo).
        if (!blocks) {
            base += Scenario(
                "$mode-excecao-decode", blocks, longPcm, longPcm.size, Action.STOP_ALL,
                decoderThrows = true, route = "ort",
            )
        }
        return base
    }

    private data class Obs(
        val events: List<String>,
        val displays: List<String>,
        val blocks: List<String>,
        val finalTexts: List<String>,
        val t1: String,
        val t2: String,
        val finished: Boolean,
        val gateProbes: Int,
        val gateOutcomes: List<String>,
        val previewProbes: Int,
        val previewConfirmations: Int,
    )

    private class GateSource(private val bytes: ByteArray, private val limit: Int, private val failAfter: Int) : LivePcmSource {
        @Volatile var eof = false
        @Volatile var allowSamples: Long = 0L
        @Volatile var failed = false
        private var pos = 0
        private val lock = Object()
        fun allowUpTo(samples: Long) {
            synchronized(lock) {
                allowSamples = samples
                lock.notifyAll()
            }
        }
        override fun read(buffer: ByteArray): Int {
            synchronized(lock) {
                if (failAfter >= 0 && pos >= failAfter) {
                    failed = true
                    throw java.io.IOException("falha simulada na fonte")
                }
                if (pos >= limit) {
                    if (eof) return -1
                    lock.wait(2)
                    return 0
                }
                val cap = minOf(limit.toLong(), allowSamples * 2L)
                if (pos >= cap) {
                    if (eof) return -1
                    lock.wait(2)
                    return 0
                }
                val n = minOf(buffer.size.toLong(), minOf(cap - pos, (limit - pos).toLong())).toInt()
                System.arraycopy(bytes, pos, buffer, 0, n)
                pos += n
                return n
            }
        }
        override fun close() { eof = true }
    }

    private class VirtualClock {
        @Volatile var now: Long = 0L
        private val calls = java.util.concurrent.atomic.AtomicLong(0)

        @Synchronized
        fun read(): Long {
            calls.incrementAndGet()
            return now
        }

        fun calls(): Long = calls.get()

        /**
         * Publica o passo de forma atômica para quem lê o relógio: enquanto o
         * áudio do passo entra e `now` é trocado, nenhum `onTick` vê o relógio
         * novo com o áudio antigo (nem o contrário).
         */
        fun publish(nowMs: Long, block: () -> Unit) {
            block()
            now = nowMs
        }
    }

    private fun settings() = LiveJobSettings(
        language = "pt", modelLabel = "Teste", backendLabel = "ORT",
        beamSize = 1, bestOf = 1, wordTimestamps = false, vadFilter = false, vadModelPath = "",
    )

    private fun blockText(pcm: ByteArray): String = "b-" + pcm.contentHashCode()
    private fun routeCost() = LiveRouteCost(400L, "retrato")
    private val CLOCK: Long = 1_000_000L

    private fun runScenario(legacy: Boolean, sc: Scenario): Obs {
        val dir = temp.newFolder("eq-" + sc.id + (if (legacy) "-antigo" else "-novo"))
        val source = GateSource(sc.pcm, sc.limitBytes, sc.sourceFailAfter ?: -1)
        val vclock = VirtualClock()
        val capture = AtomicBoolean(true)
        val screen = AtomicBoolean(false)
        val events = CopyOnWriteArrayList<String>()
        val displays = CopyOnWriteArrayList<String>()
        val finalTexts = CopyOnWriteArrayList<String>()
        val t1 = AtomicReference("")
        val t2 = AtomicReference("")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val held = AtomicBoolean(false)
        val threw = AtomicBoolean(false)
        val decodeCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val gate = FakeGate(sc.gateMode, sc.gateSleepMs)

        fun maybeHold(window: Boolean) {
            val hold = sc.holdDecode && (if (sc.blocks) !window else window)
            if (hold && held.compareAndSet(false, true)) {
                entered.countDown()
                release.await(15, TimeUnit.SECONDS)
            }
        }

        fun maybeThrowDecoder() {
            if (sc.decoderThrows && threw.compareAndSet(false, true)) {
                throw IllegalStateException("falha simulada no decoder")
            }
        }

        val useOrt = sc.route == "ort"

        fun windowResult(wsSample: Long, weSample: Long): LiveChunkResult {
            decodeCalls.incrementAndGet()
            maybeThrowDecoder()
            val ini = (wsSample / 16L).toInt()
            val fim = (weSample / 16L).toInt()
            val ks = ((ini + 399) / 400..fim / 400).filter { it * 400 + 350 <= fim }
            if (ks.isEmpty()) return LiveChunkResult.NoSpeech("vazio")
            val segs = ks.groupBy { it / 5 }.values.map { g ->
                LiveSegmentTime(
                    g.joinToString(" ") { "w$it" },
                    (g.first() * 400 - ini).toLong(),
                    (g.last() * 400 + 350 - ini).toLong(),
                )
            }
            return LiveChunkResult.Success(ks.joinToString(" ") { "w$it" }, segs)
        }

        var sessionSamples: () -> Long = { 0L }
        var sessionReady: () -> Boolean = { false }
        var blocksRef: () -> List<PreviewBlockRecord> = { emptyList() }
        var previewSessionRef: () -> PreviewBlockSession? = { null }
        var doStop: (Long) -> Unit = {}
        var doCancel: () -> Unit = {}
        var doExit: () -> Unit = {}

        val runner: Thread
        if (legacy) {
            val harness = LegacyLivePathHarness(
                source = source,
                liveSettings = settings(),
                sessionGeneration = 1L,
                tokenReserva = 0L,
                previewBlocksMode = sc.blocks,
                jobStartedAtMs = 0L,
                terminalEmitter = LiveJobTerminalEmitter(
                    LiveJobIdentity("retrato", 7, 1L, 1L), { _, _, _ -> },
                ),
                workDir = dir,
                clock = { vclock.read() },
                wallClockMs = { 424242L },
                routeCost = routeCost(),
                profile = LiveCadenceProfile.DEFAULT,
                previewGate = gate,
                previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                // INT-2B §1 — rota cpp nos dois lados: o decode direto recebe
                // posição (ws/we) e devolve palavras com tempos.
                ortDecode = if (useOrt) {
                    { _, _ ->
                        maybeThrowDecoder()
                        LiveChunkResult.NoSpeech("vazio")
                    }
                } else null,
                ortBlockDecode = null,
                cppWindowDecode = { _, ws, we, _ ->
                    maybeHold(window = true)
                    windowResult(ws, we)
                },
                cppBlockDecode = { pcm, _, _ ->
                    decodeCalls.incrementAndGet()
                    maybeHold(window = false)
                    PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, blockText(pcm), route = "cpp/arquivo")
                },
                blockReadFailure = { idx -> sc.failReadBlock == idx },
                shouldCapture = { capture.get() },
                screenExited = { screen.get() },
                streamingKey = "desligada",
                streamingEmuladoPedido = sc.blocks,
                streamingEmuladoLiberado = sc.blocks,
                streamingEmuladoBloqueadoPelaRota = false,
                streamingEmuladoMotivo = "",
                event = { n, i, f -> events += "$n|$i|$f" },
                onDisplayText = { d, inc -> displays += "$inc|$d" },
                onFinalText = { finalTexts += it },
            )
            harness.onT1Terminal = { st, text, pending -> t1.set("${st.wire}|$text|$pending") }
            harness.onT2Terminal = { st, text -> t2.set("${st.wire}|$text") }
            sessionReady = { harness.liveStreamSession != null }
            sessionSamples = { harness.liveStreamSession?.capturedSamples() ?: 0L }
            blocksRef = { harness.capturedPreviewBlocks?.track?.blocks.orEmpty() }
            previewSessionRef = { harness.capturedPreviewBlocks }
            doStop = { now -> harness.requestStop(now); capture.set(false) }
            doCancel = { harness.cancel(); capture.set(false) }
            doExit = { screen.set(true); capture.set(false) }
            runner = Thread({ harness.run() }, "retrato-antigo")
        } else {
            val jobId = TranscriptionJobResults.ledger.beginJob("retrato", 7, 1L)
            val attempt = TranscriptionJobResults.ledger.beginAttempt(jobId, 1L, "live-pcm", "retrato", 7)
            val decoder = object : WhisperLiveDecoder {
                override val windowRoute = if (useOrt) "ORT" else "cpp"
                override val blockRoute = if (useOrt) "ORT/arquivo" else "cpp/arquivo"
                override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
                    if (useOrt) {
                        maybeThrowDecoder()
                        return LiveChunkResult.NoSpeech("vazio")
                    }
                    maybeHold(window = true)
                    return windowResult(wsSample, weSample)
                }
                override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
                    if (useOrt) {
                        maybeThrowDecoder()
                        return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b$blockIndex", route = blockRoute)
                    }
                    decodeCalls.incrementAndGet()
                    maybeHold(window = false)
                    return PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, blockText(pcm), route = blockRoute)
                }
            }
            val controller = WhisperLiveController(
                source = source,
                liveSettings = settings(),
                sessionGeneration = 1L,
                tokenReserva = 0L,
                clockMs = { vclock.read() },
                thermal = { LiveThermalReading.unavailable() },
                routeCost = routeCost(),
                profile = LiveCadenceProfile.DEFAULT,
                previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                speechGate = gate,
                workDir = dir,
                decoder = decoder,
                previewBlocksMode = sc.blocks,
                event = { n, i, f -> events += "$n|$i|$f" },
                hooks = object : WhisperLiveController.Hooks() {
                    override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {
                        displays += "$inConclusion|$display"
                    }
                    override fun onDirectText(
                        session: LiveStreamSession,
                        composed: PreviewModeDisplay.Composed,
                    ) {
                        displays += "false|$composed"
                    }
                    override fun onT1(terminal: WhisperLiveTerminal) {
                        t1.set("${terminal.terminal.wire}|${terminal.finalText}|${terminal.pendingConclusion}")
                    }
                    override fun onT2(terminal: WhisperLiveTerminal) {
                        t2.set("${terminal.terminal.wire}|${terminal.finalText}")
                    }
                    override fun onFinalText(text: String, concluded: Boolean) { finalTexts += text }
                },
                blockReadFailure = { idx -> sc.failReadBlock == idx },
                shouldCapture = { capture.get() },
                externallyCancelled = { false },
                preemptNative = null,
                schedulePreempt = { _, _ -> },
                streamingFlags = WhisperLiveController.StreamingFlags(
                    pedido = sc.blocks, liberado = sc.blocks, bloqueadoPelaRota = false, motivo = "",
                ),
                streamingKey = "desligada",
                blockStartupError = null,
                publishFinal = { texto, terminal, statusNativo ->
                    if (attempt != null && texto.isNotBlank()) {
                        runCatching { TranscriptionJobResults.ledger.appendSegment(attempt, texto) }
                    }
                    val pub = runCatching {
                        TranscriptionJobResults.ledger.publishJob(jobId, 1L, terminal, statusNativo)
                    }.getOrNull()
                    WhisperLivePublishInfo(
                        publicado = pub != null,
                        auditVazio = pub?.audit()?.isEmpty() ?: false,
                        werElegivel = pub?.werEligible ?: false,
                    )
                },
                jobStartedAtMs = 0L,
                isScreenExit = { screen.get() },
                wallClockMs = { 424242L },
            )
            sessionReady = { controller.session != null }
            sessionSamples = { controller.session?.capturedSamples() ?: 0L }
            blocksRef = { controller.blocks?.track?.blocks.orEmpty() }
            previewSessionRef = { controller.blocks }
            doStop = { now -> controller.requestStop(now); capture.set(false) }
            doCancel = { controller.cancel(); capture.set(false) }
            doExit = { screen.set(true); capture.set(false) }
            runner = Thread({ controller.execute() }, "retrato-novo")
        }

        var terminouSozinho = false
        runner.start()
        try {
            assertTrue("sessão nasceu", waitFor(15_000) { sessionReady() })
            val targetSamples = (sc.sourceFailAfter ?: sc.limitBytes) / 2
            if (sc.action != Action.STOP_EARLY) {
                // Relógio virtual controlado pelo teste: a cada passo o áudio do
                // passo só é liberado quando o laço do orquestrador está ocioso
                // (entre dois `onTick`), para os dois caminhos verem o MESMO
                // trecho de áudio no MESMO instante do relógio.
                val targetMs = (targetSamples / 16L).toLong()
                var t = 0L
                fun aborted(): Boolean = threw.get() || !runner.isAlive || source.failed
                while (t < targetMs) {
                    // Caminho que termina sozinho (exceção de decode, fonte que
                    // falha) para a captura; não se pode exigir áudio depois do
                    // terminal. As observações continuam sendo comparadas.
                    if (aborted()) break
                    if (sc.holdDecode && entered.count == 0L) {
                        // Decode preso: enche o resto do áudio e avança o relógio
                        // ao valor final; o que decide o Parar já foi observado.
                        t = targetMs
                        vclock.publish(t) {
                            source.allowUpTo(targetSamples.toLong())
                            assertTrue("captura final (preso)", waitFor(20_000) { sessionSamples() >= targetSamples.toLong() })
                        }
                        break
                    }
                    val antes = vclock.calls()
                    waitFor(1_000) { vclock.calls() > antes }
                    awaitIdle(vclock, decodeCalls)
                    t = minOf(targetMs, t + 1_000L)
                    val alvo = minOf(targetSamples.toLong(), t * 16L)
                    // Áudio e relógio publicados juntos, com o laço dormindo:
                    // nenhum onTick vê o relógio do passo com o áudio anterior.
                    vclock.publish(t) {
                        source.allowUpTo(alvo)
                        awaitCaptured(sessionSamples, alvo) { aborted() }
                    }
                    if (aborted()) break
                }
                if (!aborted() && sessionSamples() < targetSamples.toLong()) {
                    val antes = vclock.calls()
                    waitFor(1_000) { vclock.calls() > antes }
                    awaitIdle(vclock, decodeCalls)
                    vclock.publish(targetMs) {
                        source.allowUpTo(targetSamples.toLong())
                        awaitCaptured(sessionSamples, targetSamples.toLong()) { aborted() }
                    }
                } else if (!aborted()) {
                    vclock.now = targetMs
                }
                if (!aborted()) {
                    source.allowUpTo(targetSamples.toLong())
                    assertTrue(
                        "captura final em ${sc.id}: ${sessionSamples()} < $targetSamples",
                        waitFor(20_000) { sessionSamples() >= targetSamples.toLong() },
                    )
                    settle(decodeCalls)
                }
            }
            if (sc.holdDecode) {
                assertTrue("decode em voo", entered.await(20, TimeUnit.SECONDS))
            }
            // Falha da fonte (modo direto) encerra sozinha; não há clique do usuário.
            if (sc.sourceFailAfter == null) {
                when (sc.action) {
                    Action.STOP_EARLY, Action.STOP_HALF, Action.STOP_ALL, Action.STOP_DECODE,
                    Action.STOP_CONCLUSION -> doStop(vclock.now)
                    Action.CANCEL -> doCancel()
                    Action.EXIT -> doExit()
                }
            }
            source.eof = true
            release.countDown()
            if (sc.action == Action.STOP_CONCLUSION) {
                assertTrue("T1 antes da conclusão", waitFor(20_000) { t1.get().isNotEmpty() })
                doStop(vclock.now)
                release.countDown()
            }
            // INT-2B §1 — mede o término ANTES de qualquer cancelamento forçado.
            terminouSozinho = waitFor(30_000) { !runner.isAlive }
            if (!terminouSozinho) {
                // Destrava caminhos antigos que não encerram (diferença declarada §2).
                capture.set(false)
                screen.set(true)
                source.eof = true
                release.countDown()
                doCancel()
                runner.join(5_000)
            }
        } finally {
            capture.set(false)
            source.eof = true
            release.countDown()
            if (runner.isAlive) {
                doCancel()
                runner.join(5_000)
            }
        }
        val finished = !runner.isAlive && terminouSozinho
        val previewSession = previewSessionRef()
        return Obs(
            events = events.toList(),
            displays = displays.toList(),
            blocks = blocksRef().map { b ->
                "${b.index}|${b.state}|${b.wsSample / 16}|${b.weSample / 16}|${b.text.trim()}"
            },
            finalTexts = finalTexts.toList(),
            t1 = t1.get(),
            t2 = t2.get(),
            finished = finished,
            gateProbes = gate.probes.get(),
            gateOutcomes = gate.outcomes.toList(),
            previewProbes = previewSession?.previewProbeInfos()?.size ?: 0,
            previewConfirmations = previewSession?.previewConfirmations()?.size ?: 0,
        )
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(3)
        }
        return condition()
    }

    /** Espera a captura do passo com laço curto (janela de sono do orquestrador). */
    private fun awaitCaptured(
        samples: () -> Long,
        target: Long,
        abort: () -> Boolean = { false },
    ): Boolean {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (samples() < target) {
            if (abort()) return false
            if (System.nanoTime() > deadline) {
                throw AssertionError("captura não chegou a $target (tem ${samples()})")
            }
            Thread.sleep(0, 200_000)
        }
        return true
    }

    /** Espera o decodificador sossegar: nenhuma chamada nova por 90 ms. */
    private fun settle(calls: java.util.concurrent.atomic.AtomicInteger) {
        var last = calls.get()
        var stable = System.nanoTime()
        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline) {
            Thread.sleep(5)
            val c = calls.get()
            if (c != last) {
                last = c
                stable = System.nanoTime()
            } else if (System.nanoTime() - stable >= 90_000_000L) {
                return
            }
        }
    }

    /**
     * Espera a janela ociosa do laço: 20 ms sem chamada ao relógio nem ao
     * decodificador. O orquestrador chama o relógio em `onTick()` e dorme 50 ms
     * quando não há passada nem bloco; soltar o áudio nessa janela garante que
     * ele veja o passo inteiro de uma vez.
     */
    private fun awaitIdle(clock: VirtualClock, calls: java.util.concurrent.atomic.AtomicInteger) {
        var lastClock = clock.calls()
        var lastDecode = calls.get()
        var stable = System.nanoTime()
        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline) {
            Thread.sleep(4)
            val c = clock.calls()
            val d = calls.get()
            if (c != lastClock || d != lastDecode) {
                lastClock = c
                lastDecode = d
                stable = System.nanoTime()
            } else if (System.nanoTime() - stable >= 25_000_000L) {
                return
            }
        }
    }

    private val timeField = Regex("\"([A-Za-z0-9_]+)\":(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)")

    private fun normalizeEvents(list: List<String>): List<String> = list.map { raw ->
        val p = raw.split("|", limit = 3)
        if (p.size < 3) return@map raw
        val fields = timeField.replace(p[2]) { m ->
            val k = m.groupValues[1]
            if (k.endsWith("_ms") || k == "ms" || k.endsWith("_s") || k == "s" || k.endsWith("_seconds")) {
                "\"$k\":<t>"
            } else m.value
        }
        "${p[0]}|${p[1]}|$fields"
    }

    private fun diffLine(kind: String, old: List<String>, new: List<String>): List<String> {
        val out = ArrayList<String>()
        if (old == new) return out
        out += "$kind: antigo=${old.size} novo=${new.size}"
        val n = maxOf(old.size, new.size)
        var shown = 0
        for (i in 0 until n) {
            val a = old.getOrNull(i)
            val b = new.getOrNull(i)
            if (a != b) {
                out += "  [$i] antigo=${a ?: "<ausente>"}"
                out += "  [$i] novo  =${b ?: "<ausente>"}"
                if (++shown >= 6) { out += "  ..."; break }
            }
        }
        return out
    }

    private fun runMatrix(short: Boolean, outDir: File) {
        val matriz = StringBuilder()
        val detalhe = StringBuilder()
        matriz.append("cenario | eventos | tela | blocos | T1 | T2 | final | termina | porta | requeridas | info\n")
        var falhas = 0
        var declaradas = 0
        var gateExercitada = false
        val infoCenarios = ArrayList<String>()
        val only = System.getenv("INT2A_EQ_ONLY")?.split(",")
            ?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        for (blocks in listOf(true, false)) {
            for (sc in scenarios(blocks, short)) {
                if (only.isNotEmpty() && sc.id !in only) continue
                println("EQ_INICIO ${sc.id} blocos=$blocks")
                val old = try {
                    runScenario(legacy = true, sc)
                } catch (t: Throwable) {
                    throw AssertionError("legado/${sc.id}: ${t.message}", t)
                }
                val new = try {
                    runScenario(legacy = false, sc)
                } catch (t: Throwable) {
                    throw AssertionError("novo/${sc.id}: ${t.message}", t)
                }
                if (old.gateProbes > 0 && new.gateProbes > 0) gateExercitada = true
                val oldEv = normalizeEvents(old.events)
                val newEv = normalizeEvents(new.events)
                // §1/§6.2 — o critério aceito pelo revisor é blocos, T1, T2 e
                // texto final (mais a saída direta declarada). Eventos/tela e
                // contagem de sondas são diagnóstico: o próprio controle
                // antigo×antigo do revisor diverge neles por temporização.
                val diffs = ArrayList<String>()
                if (old.blocks != new.blocks) diffs += "blocos"
                if (old.t1 != new.t1) diffs += "T1"
                if (old.t2 != new.t2) diffs += "T2"
                if (old.finalTexts != new.finalTexts) diffs += "final"
                // INT-2B §1 — sair da tela no streaming direto: o antigo não
                // terminava sozinho e o novo termina, como pedido. É a única
                // diferença de término declarada; o resto continua obrigatório.
                val saidaDireta = sc.id == "direto-sair" && !old.finished && new.finished
                if (old.finished != new.finished && !saidaDireta) diffs += "termina"
                if (saidaDireta) declaradas++
                val info = ArrayList<String>()
                if (oldEv != newEv) info += "eventos"
                if (old.displays != new.displays) info += "tela"
                if (info.isNotEmpty()) infoCenarios += "${sc.id}(${info.joinToString(",")})"
                val porta = "g=${old.gateProbes}/${new.gateProbes} " +
                    "sonda=${old.previewProbes}/${new.previewProbes} " +
                    "conf=${old.previewConfirmations}/${new.previewConfirmations} " +
                    "out=${old.gateOutcomes}/${new.gateOutcomes}"
                matriz.append(listOf(
                    sc.id,
                    if (oldEv == newEv) "ok(${oldEv.size})" else "DIF",
                    if (old.displays == new.displays) "ok(${old.displays.size})" else "DIF",
                    if (old.blocks == new.blocks) "ok(${old.blocks.size})" else "DIF",
                    if (old.t1 == new.t1) "ok" else "DIF",
                    if (old.t2 == new.t2) "ok" else "DIF",
                    if (old.finalTexts == new.finalTexts) "ok(${old.finalTexts.size})" else "DIF",
                    if (old.finished == new.finished) "${old.finished}"
                    else if (saidaDireta) "DIF(${old.finished}/${new.finished};declarada)"
                    else "DIF(${old.finished}/${new.finished})",
                    porta,
                    diffs.joinToString(",").ifEmpty { "-" },
                    info.joinToString(",").ifEmpty { "-" },
                ).joinToString(" | ")).append('\n')
                if (diffs.isNotEmpty()) {
                    falhas++
                    detalhe.append("=== ${sc.id} (${diffs.joinToString(",")}) ===\n")
                    detalhe.append(diffLine("eventos", oldEv, newEv).joinToString("\n")).append('\n')
                    detalhe.append(diffLine("tela", old.displays, new.displays).joinToString("\n")).append('\n')
                    detalhe.append(diffLine("blocos", old.blocks, new.blocks).joinToString("\n")).append('\n')
                    detalhe.append(diffLine("final", old.finalTexts, new.finalTexts).joinToString("\n")).append('\n')
                    detalhe.append("T1 antigo=${old.t1}\nT1 novo  =${new.t1}\n")
                    detalhe.append("T2 antigo=${old.t2}\nT2 novo  =${new.t2}\n")
                    detalhe.append("terminou antigo=${old.finished} novo=${new.finished}\n")
                    detalhe.append("porta $porta\n\n")
                }
            }
        }
        outDir.let { d ->
            d.mkdirs()
            File(d, "retrato-matriz.txt").writeText(matriz.toString(), Charsets.UTF_8)
            File(d, "retrato-eventos.txt").writeText(
                if (detalhe.isEmpty()) {
                    if (declaradas == 0) {
                        "IGUALDADE PLENA em blocos/T1/T2/texto final: nenhuma diferença requerida.\n"
                    } else {
                        "IGUALDADE PLENA em blocos/T1/T2/texto final fora $declaradas diferença(s) " +
                            "declarada(s) de término (direto-sair: antigo não terminava sozinho; novo termina).\n"
                    }
                } else detalhe.toString(),
                Charsets.UTF_8,
            )
            File(d, "retrato-info.txt").writeText(
                "eventos/tela e contagem de sondas: diagnóstico (temporização); não são condição de igualdade.\n" +
                    (if (infoCenarios.isEmpty()) "sem diferenças de eventos/tela.\n"
                    else infoCenarios.joinToString("\n") + "\n"),
                Charsets.UTF_8,
            )
        }
        assertTrue(
            "a porta de fala (sonda/trava) não foi exercitada nos dois lados",
            gateExercitada,
        )
        assertTrue(
            "diferenças em $falhas cenário(s) — ver $outDir/retrato-eventos.txt:\n" +
                detalhe.toString().take(4000),
            falhas == 0,
        )
    }

    /** Suíte padrão: curto, áudio gerado, sem E:, execução <= 30 s. */
    @Test(timeout = 30_000)
    fun retratoCurtoDoCaminhoAntigoIgualAoControladorNovo() {
        runMatrix(short = true, outDir = temp.newFolder("eq-curto-out"))
    }

    /** Versão completa: só sob comando (`INT2A_EQ_COMPLETO=1`). */
    @Test(timeout = 1_800_000)
    fun retratoCompletoDoCaminhoAntigoIgualAoControladorNovo() {
        assumeTrue(
            "rode com INT2A_EQ_COMPLETO=1 para a versão completa (usa audios de E:)",
            System.getenv("INT2A_EQ_COMPLETO") == "1",
        )
        val outDir = (System.getenv("INT2A_EQ_OUT")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "E:/SIG-whisper-testes/INT2A/t1/eq-out").let { File(it).also { d -> d.mkdirs() } }
        runMatrix(short = false, outDir)
    }
}
