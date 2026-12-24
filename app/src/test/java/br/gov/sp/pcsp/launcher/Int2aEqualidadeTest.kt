package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveStreamSession
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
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
    )

    private fun scenarios(blocks: Boolean): List<Scenario> {
        val mode = if (blocks) "emulado" else "direto"
        fun sc(id: String, pcm: ByteArray, limit: Int, action: Action, recordar: Boolean = true): Scenario =
            Scenario("$mode-$id-${if (recordar) "L" else "D"}", blocks, pcm, limit, action)
        return listOf(
            Scenario("$mode-parar-cedo", blocks, silencioPcm, 0, Action.STOP_EARLY),
            Scenario("$mode-parar-meio", blocks, micPcm, (micPcm.size / 2) and -2, Action.STOP_HALF),
            Scenario("$mode-parar-tudo", blocks, longPcm, longPcm.size, Action.STOP_ALL),
            Scenario("$mode-parar-decode", blocks, longPcm, longPcm.size, Action.STOP_DECODE, holdDecode = true),
            Scenario("$mode-fila-30s", blocks, longPcm, longPcm.size, Action.STOP_ALL, holdDecode = true),
            Scenario("$mode-cancelar", blocks, micPcm, micPcm.size, Action.CANCEL),
            Scenario("$mode-sair", blocks, longPcm, longPcm.size, Action.EXIT),
            Scenario(
                "$mode-falha-leitura", blocks, longPcm, longPcm.size, Action.STOP_ALL,
                failReadBlock = if (blocks) 0 else null,
                sourceFailAfter = if (blocks) null else longPcm.size / 2,
            ),
            Scenario(
                "$mode-excecao-decode", blocks, longPcm, longPcm.size, Action.STOP_ALL,
                decoderThrows = true,
            ),
            Scenario("$mode-parar-conclusao", blocks, longPcm, longPcm.size, Action.STOP_CONCLUSION),
        )
    }

    private data class Obs(
        val events: List<String>,
        val displays: List<String>,
        val blocks: List<String>,
        val finalTexts: List<String>,
        val t1: String,
        val t2: String,
        val finished: Boolean,
    )

    private class GateSource(private val bytes: ByteArray, private val limit: Int, private val failAfter: Int) : LivePcmSource {
        @Volatile var eof = false
        @Volatile var allowSamples: Long = 0L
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
                if (failAfter >= 0 && pos >= failAfter) throw java.io.IOException("falha simulada na fonte")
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

        fun maybeHold(window: Boolean) {
            val hold = sc.holdDecode && (if (sc.blocks) !window else window)
            if (hold && held.compareAndSet(false, true)) {
                entered.countDown()
                release.await(15, TimeUnit.SECONDS)
            }
        }

        fun windowResult(): LiveChunkResult {
            decodeCalls.incrementAndGet()
            if (sc.decoderThrows && threw.compareAndSet(false, true)) {
                throw IllegalStateException("falha simulada no decoder")
            }
            return LiveChunkResult.Success("previa")
        }

        var sessionSamples: () -> Long = { 0L }
        var sessionReady: () -> Boolean = { false }
        var blocksRef: () -> List<PreviewBlockRecord> = { emptyList() }
        var doStop: (Long) -> Unit = {}
        var doCancel: () -> Unit = {}
        var doExit: () -> Unit = {}
        var ending: () -> Boolean = { false }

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
                previewGate = null,
                previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                ortDecode = { pcm, _ ->
                    maybeHold(window = true)
                    windowResult()
                },
                ortBlockDecode = { pcm, _ ->
                    decodeCalls.incrementAndGet()
                    maybeHold(window = false)
                    LiveChunkResult.Success(blockText(pcm))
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
            doStop = { now -> harness.requestStop(now); capture.set(false) }
            doCancel = { harness.cancel(); capture.set(false) }
            doExit = { screen.set(true); capture.set(false) }
            runner = Thread({ harness.run() }, "retrato-antigo")
        } else {
            val jobId = TranscriptionJobResults.ledger.beginJob("retrato", 7, 1L)
            val attempt = TranscriptionJobResults.ledger.beginAttempt(jobId, 1L, "live-pcm", "retrato", 7)
            val decoder = object : WhisperLiveDecoder {
                override val windowRoute = "ORT"
                override val blockRoute = "ORT/arquivo"
                override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
                    maybeHold(window = true)
                    return windowResult()
                }
                override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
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
                speechGate = null,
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
            doStop = { now -> controller.requestStop(now); capture.set(false) }
            doCancel = { controller.cancel(); capture.set(false) }
            doExit = { screen.set(true); capture.set(false) }
            runner = Thread({ controller.execute() }, "retrato-novo")
        }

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
                while (t < targetMs) {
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
                        awaitCaptured(sessionSamples, alvo)
                    }
                }
                if (sessionSamples() < targetSamples.toLong()) {
                    val antes = vclock.calls()
                    waitFor(1_000) { vclock.calls() > antes }
                    awaitIdle(vclock, decodeCalls)
                    vclock.publish(targetMs) {
                        source.allowUpTo(targetSamples.toLong())
                        awaitCaptured(sessionSamples, targetSamples.toLong())
                    }
                } else {
                    vclock.now = targetMs
                }
                source.allowUpTo(targetSamples.toLong())
                assertTrue(
                    "captura final em ${sc.id}: ${sessionSamples()} < $targetSamples",
                    waitFor(20_000) { sessionSamples() >= targetSamples.toLong() },
                )
                settle(decodeCalls)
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
            val finished = waitFor(30_000) { !runner.isAlive }
            if (!finished) {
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
        val finished = !runner.isAlive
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
    private fun awaitCaptured(samples: () -> Long, target: Long) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (samples() < target) {
            if (System.nanoTime() > deadline) {
                throw AssertionError("captura não chegou a $target (tem ${samples()})")
            }
            Thread.sleep(0, 200_000)
        }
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

    @Test(timeout = 900_000)
    fun retratoDoCaminhoAntigoIgualAoControladorNovo() {
        val outDir = (System.getenv("INT2A_EQ_OUT")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "E:/SIG-whisper-testes/INT2A/t1/eq-out").let { File(it).also { d -> d.mkdirs() } }
        val matriz = StringBuilder()
        val detalhe = StringBuilder()
        matriz.append("cenario | eventos | tela | blocos | T1 | T2 | final | termina | diferencas\n")
        var falhas = 0
        for (blocks in listOf(true, false)) {
            for (sc in scenarios(blocks)) {
                val old = runScenario(legacy = true, sc)
                val new = runScenario(legacy = false, sc)
                val oldEv = normalizeEvents(old.events)
                val newEv = normalizeEvents(new.events)
                val diffs = ArrayList<String>()
                if (oldEv != newEv) diffs += "eventos"
                if (old.displays != new.displays) diffs += "tela"
                if (old.blocks != new.blocks) diffs += "blocos"
                if (old.t1 != new.t1) diffs += "T1"
                if (old.t2 != new.t2) diffs += "T2"
                if (old.finalTexts != new.finalTexts) diffs += "final"
                if (old.finished != new.finished) diffs += "termina"
                matriz.append(listOf(
                    sc.id,
                    if (oldEv == newEv) "ok(${oldEv.size})" else "DIF",
                    if (old.displays == new.displays) "ok(${old.displays.size})" else "DIF",
                    if (old.blocks == new.blocks) "ok(${old.blocks.size})" else "DIF",
                    if (old.t1 == new.t1) "ok" else "DIF",
                    if (old.t2 == new.t2) "ok" else "DIF",
                    if (old.finalTexts == new.finalTexts) "ok(${old.finalTexts.size})" else "DIF",
                    if (old.finished == new.finished) "${old.finished}" else "DIF(${old.finished}/${new.finished})",
                    diffs.joinToString(",").ifEmpty { "-" },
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
                    detalhe.append("terminou antigo=${old.finished} novo=${new.finished}\n\n")
                }
            }
        }
        outDir.let { d ->
            File(d, "retrato-matriz.txt").writeText(matriz.toString(), Charsets.UTF_8)
            File(d, "retrato-eventos.txt").writeText(
                if (detalhe.isEmpty()) "IGUALDADE PLENA: nenhuma diferença fora de horários/identificadores.\n"
                else detalhe.toString(),
                Charsets.UTF_8,
            )
        }
        assertTrue(
            "diferenças em $falhas cenário(s) — ver $outDir/retrato-eventos.txt:\n" +
                detalhe.toString().take(4000),
            falhas == 0,
        )
    }
}
