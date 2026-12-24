package br.gov.sp.pcsp.launcher

import android.content.Context
import br.gov.sp.pcsp.launcher.livestream.LiveCadencePrefs
import br.gov.sp.pcsp.launcher.livestream.LiveRouteReferenceCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalAndroid
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * INT-2 §2.2 — fonte de áudio da sessão que a tela alimenta por `offer`.
 *
 * A fila em RAM preserva TODAS as amostras aceitas (não descarta a mais
 * antiga quando o decode atrasa) e a pausa simplesmente recusa a entrada:
 * nada do que chega pausado entra na sessão, então os blocos seguem
 * contíguos. O microfone não é segurado pela sessão.
 */
class OfferPcmSource : LivePcmSource {
    private val lock = Object()
    private val queue = ArrayDeque<ByteArray>()
    private var headOffset = 0
    private var pending = 0L
    private var paused = false
    private var closed = false

    fun offerPcm(pcm: ShortArray): Boolean {
        if (pcm.isEmpty()) return false
        val bytes = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            val v = pcm[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return synchronized(lock) {
            if (paused || closed) return@synchronized false
            queue.addLast(bytes)
            pending += bytes.size
            lock.notifyAll()
            true
        }
    }

    fun setPaused(value: Boolean) = synchronized(lock) {
        paused = value
        lock.notifyAll()
    }

    fun pendingBytes(): Long = synchronized(lock) { pending }
    fun isPaused(): Boolean = synchronized(lock) { paused }

    override fun read(buffer: ByteArray): Int {
        synchronized(lock) {
            if (queue.isEmpty() && !closed) {
                try {
                    lock.wait(20L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return 0
                }
            }
            if (queue.isEmpty()) return if (closed) -1 else 0
            val head = queue.peekFirst()
            val available = head.size - headOffset
            val n = minOf(buffer.size, available)
            System.arraycopy(head, headOffset, buffer, 0, n)
            headOffset += n
            pending -= n
            if (headOffset >= head.size) {
                queue.removeFirst()
                headOffset = 0
            }
            return n
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
    }
}

/**
 * INT-2 §2.2/§2.4 — sessão ao vivo do Whisper atrás de [LocalAsrLive].
 *
 * O controlador roda na thread própria da sessão; a tela entrega áudio por
 * [offer] e recebe as atualizações pelo [PreviewSink] na MESMA thread do
 * controlador, em ordem: texto da tela, blocos finais, T1 e T2. A reserva de
 * uso (`lease`) só é liberada depois do T2; o `close`/`cancel` tem espera
 * limitada e libera a fonte para destravar a captura.
 */
class WhisperLiveSession internal constructor(
    private val source: OfferPcmSource,
    private val lease: LocalAsrOperations.Lease?,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    buildController: (OfferPcmSource, WhisperLiveController.Hooks) -> WhisperLiveController,
    private val t1TimeoutMs: Long = 5_000L,
    private val t2TimeoutMs: Long = 10_000L,
    private val startImmediately: Boolean = true,
    private val closeResources: () -> Unit = {},
) : LocalAsrLive {
    @Volatile private var sink: PreviewSink? = null
    @Volatile private var closed = false
    @Volatile private var started = false
    @Volatile private var accepting = true
    @Volatile private var t1Result: TranscriptionOutcome? = null
    @Volatile private var t2Result: TranscriptionOutcome? = null
    @Volatile private var t2FinalText: String = ""
    private val t1Latch = CountDownLatch(1)
    private val t2Latch = CountDownLatch(1)
    private val workerError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

    // INT-2A §2.10 — quem chega depois recebe o texto atual e os terminais que
    // já saíram, uma vez cada. Tudo na MESMA ordem: texto, blocos, T1, T2.
    private val sinkLock = Any()
    private var replayFor: PreviewSink? = null
    private data class ReplayBlock(
        val id: Long,
        val text: String,
        val startMs: Long,
        val endMs: Long,
        val terminal: BlockTerminal,
    )
    private var lastDisplay: PreviewModeDisplay.Composed? = null
    private var lastDisplayInConclusion = false
    private val lastBlocks = ArrayList<ReplayBlock>()
    private var lastT1: TranscriptionOutcome? = null
    private var lastT2: TranscriptionOutcome? = null
    private var lastT2Text: String = ""
    private var lastT2Ms: Long = 0L

    private val sessionHooks = object : WhisperLiveController.Hooks() {
        override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {
            emitDisplay(display, inConclusion)
        }

        override fun onDirectText(session: br.gov.sp.pcsp.launcher.livestream.LiveStreamSession, composed: PreviewModeDisplay.Composed) {
            emitDisplay(composed, false)
        }

        override fun onFinalBlock(record: br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord, terminal: BlockTerminal) {
            val text = record.text.trim()
            val startMs = record.wsSample / 16L
            val endMs = record.weSample / 16L
            synchronized(sinkLock) {
                lastBlocks += ReplayBlock(record.index.toLong(), text, startMs, endMs, terminal)
                deliverLocked { it.onFinalBlock(record.index.toLong(), text, startMs, endMs, terminal) }
            }
        }

        override fun onT1(terminal: WhisperLiveTerminal) {
            t1Result = terminal.outcome
            synchronized(sinkLock) {
                lastT1 = terminal.outcome
                deliverLocked { it.onConclusionPending(terminal.outcome) }
            }
            t1Latch.countDown()
        }

        override fun onT2(terminal: WhisperLiveTerminal) {
            t2Result = terminal.outcome
            t2FinalText = terminal.finalText
            synchronized(sinkLock) {
                lastT2 = terminal.outcome
                lastT2Text = terminal.finalText
                lastT2Ms = terminal.durationMs
                deliverLocked { it.onConclusionFinished(terminal.outcome, terminal.finalText, terminal.durationMs) }
            }
            t2Latch.countDown()
        }
    }

    private fun emitDisplay(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {
        synchronized(sinkLock) {
            lastDisplay = display
            lastDisplayInConclusion = inConclusion
            deliverLocked { it.onDisplayText(display, inConclusion) }
        }
    }

    private fun deliverLocked(action: (PreviewSink) -> Unit) {
        val s = sink ?: return
        if (replayFor !== s) return
        runCatching { action(s) }
    }

    private fun replayLocked(target: PreviewSink) {
        lastDisplay?.let { d -> runCatching { target.onDisplayText(d, lastDisplayInConclusion) } }
        for (b in lastBlocks) {
            runCatching { target.onFinalBlock(b.id, b.text, b.startMs, b.endMs, b.terminal) }
        }
        lastT1?.let { runCatching { target.onConclusionPending(it) } }
        lastT2?.let { runCatching { target.onConclusionFinished(it, lastT2Text, lastT2Ms) } }
    }

    private val controller: WhisperLiveController = buildController(source, sessionHooks)
    val terminal: WhisperLiveController get() = controller

    @Volatile private var worker: Thread? = null

    init {
        if (startImmediately) start()
    }

    fun start() {
        if (worker != null || closed) return
        started = true
        worker = Thread({
            try {
                controller.execute()
            } catch (t: Throwable) {
                workerError.set(t)
                val failure = TranscriptionOutcome.failure(
                    "sessao", t.message ?: t.javaClass.simpleName
                )
                recordT1(failure)
                recordT2(failure, "", 0L)
            } finally {
                if (t1Latch.count > 0) {
                    recordT1(t1Result ?: TranscriptionOutcome.failure("sessao", "sem T1"))
                }
                if (t2Latch.count > 0) {
                    val fallback = t1Result ?: TranscriptionOutcome.failure("sessao", "sem T2")
                    recordT2(fallback, fallback.text, 0L)
                }
                runCatching { lease?.close() }
                runCatching { closeResources() }
            }
        }, "whisper-live-session").also { it.start() }
    }

    private fun recordT1(outcome: TranscriptionOutcome) {
        if (t1Result == null) t1Result = outcome
        synchronized(sinkLock) {
            if (lastT1 == null) {
                lastT1 = outcome
                deliverLocked { it.onConclusionPending(outcome) }
            }
        }
        t1Latch.countDown()
    }

    private fun recordT2(outcome: TranscriptionOutcome, text: String, t2Ms: Long) {
        if (t2Result == null) t2Result = outcome
        if (text.isNotEmpty()) t2FinalText = text
        synchronized(sinkLock) {
            if (lastT2 == null) {
                lastT2 = outcome
                lastT2Text = text
                lastT2Ms = t2Ms
                deliverLocked { it.onConclusionFinished(outcome, text, t2Ms) }
            }
        }
        t2Latch.countDown()
    }

    override fun offer(pcm: ShortArray): Boolean =
        started && !closed && accepting && source.offerPcm(pcm)

    override fun setPaused(paused: Boolean) = source.setPaused(paused)

    override fun setPreviewSink(sink: PreviewSink?) = synchronized(sinkLock) {
        if (this.sink === sink && (sink == null || replayFor === sink)) return@synchronized
        this.sink = sink
        replayFor = sink
        if (sink != null) replayLocked(sink)
    }

    override fun stop(): TranscriptionOutcome {
        if (closed) return t1Result ?: TranscriptionOutcome.cancelled()
        accepting = false
        if (!started) start()
        // O áudio já aceito precisa entrar na sessão antes do Parar (teto
        // limitado; no uso real a entrega acompanha o relógio).
        val deadline = clock() + 10_000L
        while (source.pendingBytes() > 0 && clock() < deadline && t2Latch.count > 0) {
            try {
                Thread.sleep(1L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        source.close()
        controller.requestStop(clock())
        val ok = try {
            t1Latch.await(t1TimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (ok) return t1Result ?: TranscriptionOutcome.cancelled()
        // INT-2A §2.2 — o limite do T1 NÃO cancela nada: devolve o texto pronto
        // até aqui, marcado como em conclusão; o texto completo chega no T2.
        return controller.currentOutcome(pendingConclusion = true)
    }

    override fun requestCancel() {
        accepting = false
        controller.cancel()
        source.close()
    }

    override fun cancel(): TranscriptionOutcome {
        if (closed) return t2Result ?: t1Result ?: TranscriptionOutcome.cancelled()
        requestCancel()
        try {
            t2Latch.await(t2TimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return t2Result ?: t1Result ?: TranscriptionOutcome.cancelled()
    }

    override fun close() {
        if (closed) return
        closed = true
        accepting = false
        if (worker == null) {
            runCatching { lease?.close() }
            runCatching { closeResources() }
            return
        }
        requestCancel()
        try {
            t2Latch.await(t2TimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        worker?.join(1_000L)
    }

    fun finalText(): String = t2FinalText
}

/** Resolução pura da rota explícita do Whisper no produto. */sealed class WhisperLiveRouteResolution {
    data class Ready(
        val route: br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute,
        val displayName: String,
        val reason: String,
    ) : WhisperLiveRouteResolution()

    data class Refused(val reason: String) : WhisperLiveRouteResolution()
}

/**
 * INT-2A §2.7/§2.8 — plano puro da abertura do produto: decisão de admissão do
 * Streaming emulado (pedido/liberado/bloqueado/motivo) e custo da rota por
 * modelo e rota.
 */
internal data class WhisperLiveOpenPlan(
    val decision: StreamingEmuladoDecision,
    val routeCost: br.gov.sp.pcsp.launcher.livestream.LiveRouteCost,
)

/**
 * INT-2A §2.5 — posse temporária da reserva de uso na abertura da sessão do
 * produto. [release] devolve o lease em qualquer caminho de saída de `open`;
 * [transfer] passa a posse à sessão (que o fecha depois do T2). Idempotente:
 * só a primeira das duas fecha.
 */
internal class ReservationGuard(private val lease: LocalAsrOperations.Lease?) {
    private var owned = true

    /** A sessão criada passa a ser dona do lease (fechado no fim do worker). */
    fun transfer() {
        owned = false
    }

    /** Devolve o lease se ainda era da abertura; `true` quando fechou. */
    fun release(): Boolean {
        if (!owned) return false
        owned = false
        runCatching { lease?.close() }
        return true
    }
}

/**
 * INT-2 §2.3/§2.5 — porta de criação da sessão do produto.
 *
 * A rota vem SEMPRE de `LocalAsrSettings.whisperRoute(model)` decidida por
 * [WhisperLocalRoutes]: sem escolha ou não pronta, recusa com o motivo; nunca
 * troca a rota em silêncio. A abertura ORT usa [WhisperOrtPackageInstaller.openVersion]
 * (nunca o `active`), mantém a reserva (`LocalAsrOperations.Lease`) até o T2 e
 * é a única forma de criar a sessão do produto (alcançada pela bancada e pelos
 * testes; a trava `WHISPER_PRODUCT_ENABLED` continua `false`).
 */
object WhisperLiveSessions {

    /** Regra pura: escolha explícita entre as rotas decididas pelos fatos. */
    fun resolveRoute(
        model: WhisperLocalModel,
        facts: WhisperRouteFacts,
        storedRouteId: String?,
    ): WhisperLiveRouteResolution {
        val decisions = WhisperLocalRoutes.decideAll(model, facts)
        val choice = WhisperLocalRoutes.choose(model, decisions, storedRouteId)
        val route = choice.route
        return if (choice.status == WhisperRouteChoiceStatus.USAR && route != null) {
            WhisperLiveRouteResolution.Ready(route, choice.displayName ?: WhisperLocalRoutes.screenName(route), choice.reason)
        } else {
            WhisperLiveRouteResolution.Refused(choice.reason)
        }
    }

    sealed class Open {
        data class Ready(
            val session: WhisperLiveSession,
            val route: br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute,
        ) : Open()

        data class Refused(val reason: String) : Open()
    }

    /**
     * INT-2A §2.7/§2.8 — plano puro de abertura do produto: a admissão da rota
     * decide se o Streaming emulado está liberado ([WhisperLiveOpenPlan.decision]);
     * fora dela o streaming direto roda com o motivo no recibo. O custo da rota
     * é consultado por modelo e rota (nunca pelo nome de tela).
     */
    internal fun planFor(
        model: WhisperLocalModel,
        route: br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute,
        storedPreference: Boolean?,
        benchmarkMs: Long? = null,
        benchmarkSource: String? = null,
    ): WhisperLiveOpenPlan {
        val admission = br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission.decide(
            model.previewModel, route,
        )
        val decision = StreamingEmuladoDecision.decidir(
            storedPreference, model.previewModel.label, admission,
        )
        val routeCost = br.gov.sp.pcsp.launcher.livestream.LiveRouteReferenceCost.resolve(
            modelLabel = model.displayName,
            hardware = route.id,
            benchmarkMs = benchmarkMs,
            benchmarkSource = benchmarkSource,
        )
        return WhisperLiveOpenPlan(decision, routeCost)
    }

    /**
     * Abre a sessão do produto para [modelId] na rota explícita.
     * [decoderOverride] existe só para testes (decodificadores simulados).
     * [emulatedPreference] é a preferência gravada do "Streaming emulado"
     * (`null` = ausente/default); [cancelled] permite cancelar a espera pela
     * reserva de uso sem vazar o lease.
     */
    internal fun open(
        app: Context,
        modelId: String,
        language: String,
        emulatedPreference: Boolean? = LocalAsrSettings.whisperEmulatedStored(),
        threads: Int = WhisperOrtRoute.threadsEfetivos(app),
        decoderOverride: WhisperLiveDecoder? = null,
        cancelled: () -> Boolean = { false },
    ): Open {
        val model = WhisperLocalCatalog.modelFor(modelId)
            ?: return Open.Refused("modelo Whisper local desconhecido: $modelId")
        val facts = WhisperLocalRouteFacts.collect(app, model)
        val resolved = resolveRoute(model, facts, LocalAsrSettings.whisperRouteId(model))
        if (resolved is WhisperLiveRouteResolution.Refused) return Open.Refused(resolved.reason)
        val ready = resolved as WhisperLiveRouteResolution.Ready
        if (ready.route == br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.WHISPER_CPP && decoderOverride == null) {
            return Open.Refused("rota CPU (whisper.cpp) do produto pendente na INT-2 (ONNX Runtime pronto)")
        }
        val lease = try {
            LocalAsrOperations.reserve(cancelled)
        } catch (t: java.util.concurrent.CancellationException) {
            return Open.Refused("abertura cancelada antes de obter a reserva")
        } catch (t: Throwable) {
            return Open.Refused("reserva indisponível: ${t.message ?: t.javaClass.simpleName}")
        }
        val plan = planFor(model, ready.route, emulatedPreference)
        val previewBlocksMode = plan.decision.liberado
        var packageHandle: WhisperOrtPackageInstaller.Validated? = null
        val guard = ReservationGuard(lease)
        try {
            val decoder: WhisperLiveDecoder = decoderOverride ?: run {
                val root = File(app.filesDir, "ort-model")
                val ortModel = model.ortModel
                val opened = WhisperOrtPackageInstaller.openVersion(
                    root,
                    WhisperOrtModelCatalog.identity(ortModel),
                    WhisperOrtModelCatalog.conjuntoPara(ortModel),
                )
                val pkg = when (opened) {
                    is WhisperOrtPackageInstaller.Outcome.Ready -> opened.validated
                    is WhisperOrtPackageInstaller.Outcome.Refused ->
                        return Open.Refused("abertura da versão ${model.displayName}: ${opened.reason} — ${opened.detail}")
                }
                packageHandle = pkg
                val hardware = when (ready.route) {
                    br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.ORT_CPU -> WhisperSelectors.Hardware.CPU
                    br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.ORT_NPU -> WhisperSelectors.Hardware.NPU
                    else -> WhisperSelectors.Hardware.HYBRID
                }
                val selection = WhisperOrtRoute.LiveSelection(ortModel, language, hardware, threads)
                val window = WhisperOrtRoute.prepareLiveDecoder(app, selection, pkg, aoVivo = true)
                val block = WhisperOrtRoute.prepareLiveDecoder(app, selection, pkg, aoVivo = false)
                OrtLiveDecoder(window, block)
            }
            val profile = LiveCadencePrefs.read()
            val routeCost = plan.routeCost
            val workDir = app.cacheDir
            val source = OfferPcmSource()
            var sessionRef: WhisperLiveSession? = null
            val session = WhisperLiveSession(
                source = source,
                lease = lease,
                clock = { System.nanoTime() / 1_000_000L },
                buildController = { src, hooks ->
                    WhisperLiveController(
                        source = src,
                        liveSettings = LiveJobSettings(
                            language = language,
                            modelLabel = model.displayName,
                            backendLabel = WhisperLocalRoutes.screenName(ready.route),
                            beamSize = 1,
                            bestOf = 1,
                            wordTimestamps = false,
                            vadFilter = false,
                            vadModelPath = "",
                        ),
                        sessionGeneration = 1L,
                        tokenReserva = 0L,
                        clockMs = { System.nanoTime() / 1_000_000L },
                        thermal = { LiveThermalAndroid.read(app.applicationContext) },
                        routeCost = routeCost,
                        profile = profile,
                        previewSpeechRule = PreviewSpeechRuleSettings.SELECTED,
                        speechGate = if (previewBlocksMode && PreviewSpeechRuleSettings.usesBlockGate(PreviewSpeechRuleSettings.SELECTED)) {
                            runCatching {
                                val silero = NativeDependencyManager.sileroModelFile(app)
                                PreviewBlockFilterVadGate(
                                    modelPath = { silero.takeIf { it.isFile && it.length() > 100_000L }?.absolutePath },
                                    filterVad = { input, output, modelPath, mode, level ->
                                        WhisperNative.filterVad(input, output, modelPath, mode, level)
                                    },
                                    tempDir = File(workDir, "whisper-live-porta").also { it.mkdirs() },
                                )
                            }.getOrNull()
                        } else null,
                        workDir = workDir,
                        decoder = decoder,
                        previewBlocksMode = previewBlocksMode,
                        event = { _, _, _ -> },
                        hooks = hooks,
                        blockReadFailure = { false },
                        shouldCapture = { true },
                        externallyCancelled = { false },
                        preemptNative = null,
                        schedulePreempt = { _, _ -> },
                        streamingFlags = WhisperLiveController.StreamingFlags(
                            pedido = plan.decision.pedido,
                            liberado = plan.decision.liberado,
                            bloqueadoPelaRota = plan.decision.bloqueadoPelaRota,
                            motivo = plan.decision.motivo,
                        ),
                        streamingKey = "PRODUTO",
                        publishFinal = { _, _, _ -> WhisperLivePublishInfo() },
                        jobStartedAtMs = System.nanoTime() / 1_000_000L,
                    )
                },
                closeResources = { runCatching { packageHandle?.close() } },
            )
            sessionRef = session
            guard.transfer()
            return Open.Ready(session, ready.route)
        } catch (t: Throwable) {
            return Open.Refused("falha ao abrir sessão do Whisper: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            // INT-2A §2.5 — todo caminho de saída de `open` devolve o lease; só
            // a sessão devolvida o mantém (até o T2) e fecha o pacote no close.
            if (guard.release()) runCatching { packageHandle?.close() }
        }
    }

    private class OrtLiveDecoder(
        private val window: (ByteArray, () -> Boolean) -> LiveChunkResult,
        private val block: (ByteArray, () -> Boolean) -> LiveChunkResult,
    ) : WhisperLiveDecoder {
        override val windowRoute: String = "ORT"
        override val blockRoute: String = "ORT/arquivo"

        override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult =
            window(pcm, cancel)

        override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode {
            val t0 = System.nanoTime() / 1_000_000L
            return try {
                when (val r = block(pcm, cancel)) {
                    is LiveChunkResult.Success -> {
                        val s = (System.nanoTime() / 1_000_000L - t0) / 1000.0
                        if (r.text.isBlank()) PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, decodeS = s, route = blockRoute)
                        else PreviewBlockDecode(
                            PreviewBlockDecodeKind.SUCCESS, r.text.trim(),
                            loopAborted = r.telemetry?.loopAbortado ?: false,
                            truncated = r.telemetry?.truncado ?: false,
                            decodeS = s, route = blockRoute,
                        )
                    }
                    is LiveChunkResult.NoSpeech -> PreviewBlockDecode(
                        PreviewBlockDecodeKind.NO_SPEECH,
                        decodeS = (System.nanoTime() / 1_000_000L - t0) / 1000.0, route = blockRoute,
                    )
                    is LiveChunkResult.Failed -> PreviewBlockDecode(
                        PreviewBlockDecodeKind.FAILED, error = r.reason,
                        decodeS = (System.nanoTime() / 1_000_000L - t0) / 1000.0, route = blockRoute,
                    )
                    is LiveChunkResult.Cancelled -> PreviewBlockDecode(
                        PreviewBlockDecodeKind.CANCELLED, error = r.reason,
                        decodeS = (System.nanoTime() / 1_000_000L - t0) / 1000.0, route = blockRoute,
                    )
                }
            } catch (io: IOException) {
                PreviewBlockDecode(
                    PreviewBlockDecodeKind.IO_FAILED, error = io.message ?: io.javaClass.simpleName,
                    decodeS = (System.nanoTime() / 1_000_000L - t0) / 1000.0, route = blockRoute,
                )
            } catch (t: Throwable) {
                PreviewBlockDecode(
                    PreviewBlockDecodeKind.FAILED, error = "${t.javaClass.simpleName}: ${t.message}",
                    decodeS = (System.nanoTime() / 1_000_000L - t0) / 1000.0, route = blockRoute,
                )
            }
        }
    }
}
