package br.gov.sp.pcsp.launcher

import android.content.Context
import br.gov.sp.pcsp.launcher.livestream.LiveCadencePrefs
import br.gov.sp.pcsp.launcher.livestream.LiveRouteReferenceCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalAndroid
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * INT-6C §3 — contador de execuções para ISOLAR o log de eventos da variante
 * de aceite (`eventos-live-<run>.jsonl`: um arquivo por sessão, sem append).
 */
private val liveEventRunSeq = AtomicLong(0L)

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
    /** Total de bytes aceitos por `offerPcm` (nunca diminui). */
    private var offered = 0L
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
            offered += bytes.size
            lock.notifyAll()
            true
        }
    }

    fun setPaused(value: Boolean) = synchronized(lock) {
        paused = value
        lock.notifyAll()
    }

    fun pendingBytes(): Long = synchronized(lock) { pending }
    /** Bytes aceitos desde a abertura — alvo do Parar (INT-2B §2.5). */
    fun totalOfferedBytes(): Long = synchronized(lock) { offered }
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
            val head = queue.peekFirst() ?: return -1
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
    private val t1TimeoutMs: Long = 3_000L,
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
    /** Serializa `offer` com a transição para "não aceitar mais" do Parar. */
    private val acceptLock = Any()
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
    private var lastRouteFailure: Pair<String, String>? = null
    private val lastRouteNotices = ArrayList<Pair<String, String>>()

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

        override fun onRouteFailure(route: String, reason: String) {
            synchronized(sinkLock) {
                if (lastRouteFailure != null) return
                lastRouteFailure = route to reason
                deliverLocked { it.onRouteFailure(route, reason) }
            }
        }

        override fun onRouteNotice(route: String, reason: String) {
            synchronized(sinkLock) {
                if (lastRouteNotices.any { it.first == route && it.second == reason }) return
                lastRouteNotices += route to reason
                deliverLocked { it.onRouteNotice(route, reason) }
            }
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
        lastRouteFailure?.let { (route, reason) -> runCatching { target.onRouteFailure(route, reason) } }
        for ((route, reason) in lastRouteNotices) {
            runCatching { target.onRouteNotice(route, reason) }
        }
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
                // INT-2B §2.8 — o modelo sai da memória ANTES de a reserva
                // ser devolvida; o registro de uso só é liberado ao fechar.
                runCatching { closeResources() }
                runCatching { lease?.close() }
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

    override fun offer(pcm: ShortArray): Boolean = synchronized(acceptLock) {
        started && !closed && accepting && source.offerPcm(pcm)
    }

    override fun setPaused(paused: Boolean) = source.setPaused(paused)

    /**
     * INT-3 §3.3 — fim do produtor de entrada: só fecha a entrada (o áudio já
     * aceito continua na fonte para o Parar/conclusão); não finaliza a sessão.
     */
    override fun producerClose() {
        synchronized(acceptLock) { accepting = false }
    }

    /**
     * INT-3 §3.3 — falha do produtor: terminal tipado de falha para a tela
     * (não vira sucesso parcial); a reserva/modelo são liberados pelo worker.
     */
    override fun producerFailed(error: Exception) {
        val failure = TranscriptionOutcome.failure(
            "captura", error.message ?: error.javaClass.simpleName,
        )
        runCatching { recordT1(failure) }
        runCatching { recordT2(failure, "", 0L) }
        runCatching { requestCancel() }
    }

    override fun setPreviewSink(sink: PreviewSink?) = synchronized(sinkLock) {
        if (this.sink === sink && (sink == null || replayFor === sink)) return@synchronized
        this.sink = sink
        replayFor = sink
        if (sink != null) replayLocked(sink)
    }

    override fun stop(): TranscriptionOutcome {
        if (closed) return t1Result ?: TranscriptionOutcome.cancelled()
        // INT-2C §2.2 — o Parar responde em até 3 s (orçamento total, incluindo
        // a espera pelo áudio já aceito); o texto completo continua no T2.
        val stopStarted = clock()
        val deadline = stopStarted + t1TimeoutMs.coerceAtLeast(0L)
        // INT-2B §2.4/§2.5 — congela a entrada e o total aceito; só depois de
        // todo esse áudio estar GRAVADO na sessão o Parar fixa o fim lógico.
        val targetBytes = synchronized(acceptLock) {
            accepting = false
            source.totalOfferedBytes()
        }
        if (!started) start()
        if (targetBytes > 0L) {
            while (t2Latch.count > 0L) {
                val sessao = controller.session
                if (sessao != null && sessao.capturedSamples() * 2L >= targetBytes) break
                if (clock() >= deadline) break
                try {
                    Thread.sleep(1L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        // INT-2B §2.4 — primeiro marca o Parar, depois fecha a fonte: fechar
        // antes faz o leitor ver EOF e o controlador interpretar o clique como
        // fim natural do áudio.
        val at = clock()
        controller.requestStop(at)
        source.close()
        val restante = (deadline - clock()).coerceAtLeast(0L)
        val ok = try {
            t1Latch.await(restante, TimeUnit.MILLISECONDS)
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
        synchronized(acceptLock) { accepting = false }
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
        synchronized(acceptLock) { accepting = false }
        val w = worker
        if (w == null) {
            // INT-2B §2.8 — o mesmo cuidado do worker: recursos antes do lease.
            runCatching { closeResources() }
            runCatching { lease?.close() }
            return
        }
        // INT-2B §2.6 — chamado pela própria sessão (aviso final): não espera
        // por si mesmo; o finally do worker libera motor e reserva.
        if (w === Thread.currentThread()) return
        requestCancel()
        try {
            t2Latch.await(t2TimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        w.join(1_000L)
    }

    fun finalText(): String = t2FinalText

    /**
     * INT-2B §5 — espera o fim físico do worker (T2 + liberação do modelo e da
     * reserva) com teto. Uso de laboratório/diagnóstico; a tela sair usa
     * `requestCancel()` e não precisa chamar isto.
     */
    fun awaitFinished(timeoutMs: Long): Boolean {
        val w = worker ?: return true
        return try {
            w.join(timeoutMs)
            !w.isAlive
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}

/** Resolução pura da rota explícita do Whisper no produto. */
sealed class WhisperLiveRouteResolution {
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
    /**
     * INT-3A §2.2 — escolha medida para o `whisper.cpp`: hoje a variante D
     * (prévia descartável interrompida no nativo). Nas demais rotas o emulado
     * continua com prévia (true) e sem escopo de bloco.
     */
    val blockPreviewEnabled: Boolean = true,
    /** INT-4A §2.3 — variante D: no `whisper.cpp`, prévia só quando nenhum bloco espera. */
    val blockPreviewOnlyWhenIdle: Boolean = false,
    /** INT-4A §2.3 — variante D: no `whisper.cpp`, o fecho de bloco/Parar interrompe a prévia. */
    val preemptPreviewOnBlockClose: Boolean = false,
    /** INT-6C §3 — candidato E: no `whisper.cpp`, não inicia prévia sem folga para o próximo corte. */
    val blockPreviewAdmissionGuard: Boolean = false,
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

    /**
     * INT-6C §3 (P3) — o candidato E é o padrão do produto em whisper.cpp.
     * A variante de aceite pode desligar SÓ a barreira de admissão para
     * reproduzir o controle D no mesmo APK; o pacote de produção ignora esta
     * chave (`app.packageName.endsWith(".asracceptance")`).
     */
    @Volatile
    var acceptancePreviewAdmissionGuardOff: Boolean = false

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
            /** INT-3A §4: contrato LocalAsrLive também aceita sessão simulada da variante de aceite. */
            val session: LocalAsrLive,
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
        /** INT-4B §5.4 — custo do bloco de 20 s medido no aparelho. */
        deviceCost: br.gov.sp.pcsp.launcher.livestream.PreviewBlockCostMeasurement? = null,
    ): WhisperLiveOpenPlan {
        val admission = if (deviceCost != null) {
            br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission.decideWithCost(
                model.previewModel, route,
                deviceCost.cost20sMaxS, deviceCost.source,
                deviceCost.sessionMeasured, deviceCost.note,
            )
        } else {
            br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission.decide(
                model.previewModel, route,
            )
        }
        val decision = StreamingEmuladoDecision.decidir(
            storedPreference, model.previewModel.label, admission,
        )
        val routeCost = br.gov.sp.pcsp.launcher.livestream.LiveRouteReferenceCost.resolve(
            modelLabel = model.displayName,
            hardware = route.id,
            benchmarkMs = benchmarkMs,
            benchmarkSource = benchmarkSource,
        )
        val whisperCpp = route == br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.WHISPER_CPP
        return WhisperLiveOpenPlan(
            decision,
            routeCost,
            // INT-4A §2.3 — o whisper.cpp passa a usar a prévia (variante D):
            // só quando nenhum bloco espera e interrompida no nativo quando o
            // bloco fecha ou o usuário toca em Parar. As outras rotas não mudam.
            blockPreviewEnabled = true,
            blockPreviewOnlyWhenIdle = whisperCpp,
            preemptPreviewOnBlockClose = whisperCpp,
            // INT-6C §3 — candidato E NÃO promovido: nos replays PC e nos
            // 3 pares do PJA110 não houve ganho consistente (T2 piorou em
            // 11,2/12,0 s de 3 no aparelho; sem ganho de T2 no PC).
            // O default do produto permanece D (sem a barreira); a barreira
            // segue ligável explicitamente nos replays e testes.
            blockPreviewAdmissionGuard = false,
        )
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
        /** INT-3 §3.4 — rota forçada para esta sessão (retry na CPU), sem gravar preferência. */
        routeOverride: PreviewBlockRoute? = null,
    ): Open {
        val model = WhisperLocalCatalog.modelFor(modelId)
            ?: return Open.Refused("modelo Whisper local desconhecido: $modelId")
        if (!WhisperLanguages.supported(language)) {
            return Open.Refused("idioma não suportado pelo Whisper: $language (use pt, en ou es)")
        }
        // INT-3A §4 — sessão viva simulada apenas na variante de aceite.
        AcceptanceSeams.liveOpen(app, modelId, language, emulatedPreference, routeOverride, cancelled)
            ?.let { return it }
        val facts = WhisperLocalRouteFacts.collect(app, model)
        val resolved = if (routeOverride != null) {
            val decision = WhisperLocalRoutes.decide(model, routeOverride, facts)
            if (decision.status == WhisperRouteStatus.PRONTA) {
                WhisperLiveRouteResolution.Ready(
                    routeOverride,
                    WhisperLocalRoutes.screenName(routeOverride),
                    "rota forçada para esta sessão: ${WhisperLocalRoutes.screenName(routeOverride)}",
                )
            } else {
                WhisperLiveRouteResolution.Refused(
                    "rota ${WhisperLocalRoutes.screenName(routeOverride)} indisponível: ${decision.reason}",
                )
            }
        } else {
            resolveRoute(model, facts, LocalAsrSettings.whisperRouteId(model))
        }
        if (resolved is WhisperLiveRouteResolution.Refused) return Open.Refused(resolved.reason)
        val ready = resolved as WhisperLiveRouteResolution.Ready
        val lease = try {
            LocalAsrOperations.reserve(cancelled)
        } catch (t: java.util.concurrent.CancellationException) {
            return Open.Refused("abertura cancelada antes de obter a reserva")
        } catch (t: Throwable) {
            return Open.Refused("reserva indisponível: ${t.message ?: t.javaClass.simpleName}")
        }
        // INT-2B §2 — a guarda nasce imediatamente após a reserva, antes de
        // qualquer outro passo; todo caminho posterior devolve o lease.
        val guard = ReservationGuard(lease)
        val deviceCost = runCatching {
            WhisperBlockMeasurement.deviceCost(
                LocalAsrHost.benchmarkStore(app).loadStreamingEntries(),
                model, ready.route, threads,
            )
        }.getOrNull()
        val plan = planFor(model, ready.route, emulatedPreference, deviceCost = deviceCost)
        val previewBlocksMode = plan.decision.liberado
        var packageHandle: WhisperOrtPackageInstaller.Validated? = null
        var cppGeneration: Long? = null
        var scheduler: ScheduledExecutorService? = null
        // INT-6C §3 — só a variante de aceite constrói o log JSONL; no APK
        // normal `acceptanceLog` é nulo e o callback de eventos segue no-op.
        val acceptanceLog: WhisperAcceptanceEventLog? = if (app.packageName.endsWith(".asracceptance")) {
            val run = "int6c-" + System.currentTimeMillis() + "-" + liveEventRunSeq.incrementAndGet()
            runCatching {
                WhisperAcceptanceEventLog(File(app.filesDir, "eventos-live-$run.jsonl"), run)
            }.getOrNull()
        } else null
        try {
            val decoder: WhisperLiveDecoder = decoderOverride ?: when (ready.route) {
                br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.WHISPER_CPP -> {
                    val ggml = WhisperLocalRouteFacts.ggmlFile(app, model)
                        ?: return Open.Refused("modelo ggml não encontrado/íntegro para ${model.displayName}")
                    val opened = WhisperProductNative.open(
                        ggml.absolutePath, cancelled,
                    ) { msg -> android.util.Log.w("WhisperLiveSessions", msg) }
                    val generation = when (opened) {
                        is WhisperProductNative.Open.Ready -> opened.generation
                        is WhisperProductNative.Open.Refused ->
                            return Open.Refused("abertura do ${model.displayName} em whisper.cpp: ${opened.reason}")
                    }
                    cppGeneration = generation
                    if (cancelled()) {
                        return Open.Refused("abertura cancelada depois de carregar o modelo")
                    }
                    scheduler = Executors.newSingleThreadScheduledExecutor { r ->
                        Thread(r, "whisper-preempt-$generation").apply { isDaemon = true }
                    }
                    WhisperCppLiveDecoder(
                        generation = generation,
                        language = language,
                        beamSize = PRODUTO_BEAM_SIZE,
                        bestOf = PRODUTO_BEST_OF,
                        workDir = app.cacheDir,
                        threads = threads,
                    )
                }
                else -> {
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
                    if (cancelled()) {
                        return Open.Refused("abertura cancelada depois de abrir o pacote")
                    }
                    val hardware = when (ready.route) {
                        br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.ORT_CPU -> WhisperSelectors.Hardware.CPU
                        br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute.ORT_NPU -> WhisperSelectors.Hardware.NPU
                        else -> WhisperSelectors.Hardware.HYBRID
                    }
                    val selection = WhisperOrtRoute.LiveSelection(ortModel, language, hardware, threads)
                    // INT-2B §2.7 — produto: falha da NPU e pacote trocado não
                    // refazem o trecho na CPU em silêncio.
                    val window = WhisperOrtRoute.prepareLiveDecoder(
                        app, selection, pkg, aoVivo = true,
                        permitirReplayCpuPorFalhaHtp = false,
                        permitirReplayCpuPorReplanejado = false,
                    )
                    val block = WhisperOrtRoute.prepareLiveDecoder(
                        app, selection, pkg, aoVivo = false,
                        permitirReplayCpuPorFalhaHtp = false,
                        permitirReplayCpuPorReplanejado = false,
                    )
                    OrtLiveDecoder(window, block)
                }
            }
            if (cancelled()) {
                return Open.Refused("abertura cancelada depois de preparar o decodificador")
            }
            val nativeGeneration = cppGeneration
            val liveGeneration = nativeGeneration ?: 1L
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
                            beamSize = PRODUTO_BEAM_SIZE,
                            bestOf = PRODUTO_BEST_OF,
                            wordTimestamps = false,
                            vadFilter = false,
                            vadModelPath = "",
                        ),
                        sessionGeneration = liveGeneration,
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
                        blockPreviewEnabled = plan.blockPreviewEnabled,
                        blockPreviewOnlyWhenIdle = plan.blockPreviewOnlyWhenIdle,
                        preemptPreviewOnBlockClose = plan.preemptPreviewOnBlockClose,
                        blockPreviewAdmissionGuard = plan.blockPreviewAdmissionGuard &&
                            !(app.packageName.endsWith(".asracceptance") &&
                                acceptancePreviewAdmissionGuardOff),
                        // INT-6C §3 — na variante de aceite os recibos do
                        // controlador viram JSONL ESTRITO no filesDir, em
                        // arquivo próprio desta execução; no produto é no-op.
                        event = { name, index, fields ->
                            acceptanceLog?.append(name, index, fields)
                        },
                        hooks = hooks,
                        blockReadFailure = { false },
                        shouldCapture = { true },
                        externallyCancelled = { false },
                        // INT-2B §4.2 — Parar/cancelar do produto chegam ao
                        // nativo; o agendador é da sessão, fora da tela.
                        preemptNative = nativeGeneration?.let { gen ->
                            { WhisperProductNative.cancel(gen) }
                        },
                        schedulePreempt = { delay, action ->
                            scheduler?.schedule(action, delay, TimeUnit.MILLISECONDS)
                        },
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
                closeResources = {
                    // INT-2B §2.8 — nesta ordem: modelo sai da memória, registro
                    // de uso (ORT) e só então a reserva (fechada pela sessão).
                    val gen = cppGeneration
                    if (gen != null) {
                        WhisperProductNative.release(gen, 10_000L) { msg ->
                            android.util.Log.w("WhisperLiveSessions", msg)
                        }
                    } else if (packageHandle != null) {
                        val fechou = runCatching { WhisperOrtRoute.fecharSessoesOrtComEspera() }.getOrDefault(false)
                        if (fechou) {
                            runCatching { packageHandle?.close() }
                        } else {
                            android.util.Log.w(
                                "WhisperLiveSessions",
                                "fecharSessoesOrtComEspera recusou no teto; registro de uso preservado",
                            )
                        }
                    }
                    scheduler?.shutdownNow()
                    acceptanceLog?.close()
                },
            )
            sessionRef = session
            guard.transfer()
            return Open.Ready(session, ready.route)
        } catch (t: Throwable) {
            return Open.Refused("falha ao abrir sessão do Whisper: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            // INT-2A §2.5 — todo caminho de saída de `open` devolve o lease; só
            // a sessão devolvida o mantém (até o T2) e fecha recursos no close.
            if (guard.release()) {
                val gen = cppGeneration
                if (gen != null) {
                    WhisperProductNative.release(gen, 10_000L) { msg ->
                        android.util.Log.w("WhisperLiveSessions", msg)
                    }
                }
                runCatching { packageHandle?.close() }
                scheduler?.shutdownNow()
                acceptanceLog?.close()
            }
        }
    }

    /** Padrões da página atual para o decode do produto (beam/best_of 5, sem timestamps). */
    private const val PRODUTO_BEAM_SIZE = 5
    private const val PRODUTO_BEST_OF = 5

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
                            replay = r.replay,
                        )
                    }
                    is LiveChunkResult.NoSpeech -> PreviewBlockDecode(
                        PreviewBlockDecodeKind.NO_SPEECH,
                        decodeS = (System.nanoTime() / 1_000_000L - t0) / 1000.0, route = blockRoute,
                    )
                    is LiveChunkResult.Failed -> PreviewBlockDecode(
                        PreviewBlockDecodeKind.FAILED, error = r.reason,
                        decodeS = (System.nanoTime() / 1_000_000L - t0) / 1000.0, route = blockRoute,
                        origemHtp = r.origemHtp,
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
