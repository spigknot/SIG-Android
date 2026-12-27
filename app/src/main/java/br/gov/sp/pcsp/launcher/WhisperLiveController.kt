package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveDecodeFailure
import br.gov.sp.pcsp.launcher.livestream.LiveDecodePhase
import br.gov.sp.pcsp.launcher.livestream.LivePassOutcome
import br.gov.sp.pcsp.launcher.livestream.LivePassPlan
import br.gov.sp.pcsp.launcher.livestream.LivePassStallGuard
import br.gov.sp.pcsp.launcher.livestream.LivePcmWindowGate
import br.gov.sp.pcsp.launcher.livestream.LivePcmWindowRead
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveSpoolOrphans
import br.gov.sp.pcsp.launcher.livestream.LiveStopReceipt
import br.gov.sp.pcsp.launcher.livestream.LiveStreamClock
import br.gov.sp.pcsp.launcher.livestream.LiveStreamSession
import br.gov.sp.pcsp.launcher.livestream.LiveStreamTrace
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode
import br.gov.sp.pcsp.launcher.livestream.LiveWindowDecoder
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockEngine
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockOpenPreview
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockStopPolicy
import br.gov.sp.pcsp.launcher.livestream.PreviewPassDecode
import br.gov.sp.pcsp.launcher.livestream.Reason
import br.gov.sp.pcsp.launcher.livestream.SegmentTime
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * INT-2 §2.3 — decodificadores injetados no controlador ao vivo do Whisper.
 *
 * O controlador NÃO conhece ORT nem whisper.cpp: lê as janelas/blocos do
 * áudio e chama o decoder da rota explícita. A bancada injeta os caminhos
 * existentes (`ortDecoder`/`transcribeLiveChunk`/`decodeBlock*`); o produto
 * injeta a rota resolvida por [WhisperLocalRoutes] (`openVersion` no ORT).
 */
interface WhisperLiveDecoder {
    /** Rótulo da rota para os recibos: `ORT` ou `cpp`. */
    val windowRoute: String
    /** Rótulo do decode de bloco/arquivo: `ORT/arquivo` ou `cpp/arquivo`. */
    val blockRoute: String
    /**
     * INT-2A §2.1/§2.12 — rota do bloco decodificado na CONCLUSÃO, que lê o
     * WAV da sessão. No original: `ORT/sessao-wav` no ORT e `cpp/arquivo` no
     * whisper.cpp.
     */
    val conclusionRoute: String
        get() = if (windowRoute == "ORT") "ORT/sessao-wav" else blockRoute
    fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult
    fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean): PreviewBlockDecode
}

/** Resultado terminal publicado pelo controlador (T1 e T2). */
data class WhisperLiveTerminal(
    val terminal: JobTerminalState,
    val outcome: TranscriptionOutcome,
    val finalText: String,
    val pendingConclusion: Boolean,
    val capturedSamples: Long,
    val durationMs: Long,
)

/** Campos do recibo do terminal que dependem do ledger/camada externa. */
data class WhisperLivePublishInfo(
    val publicado: Boolean = false,
    val auditVazio: Boolean = false,
    val werElegivel: Boolean = false,
)

/**
 * INT-2 §2.3 — controlador ao vivo do Whisper, extraído de
 * `WhisperActivity.runLiveStreamLabPath` (página do laboratório, hoje em
 * `src/whisperlab`) sem `Activity`, `View`, `Toast` nem texto de tela.
 *
 * A bancada e o produto usam ESTA classe: a bancada injeta a fonte de captura,
 * o relógio monotônico, a leitura térmica, os decodificadores e a porta de fala
 * já usados no caminho atual; o produto injeta os mesmos parâmetros através de
 * [WhisperLiveSession]. Eventos de recibo e atualizações de tela saem por
 * [Hooks]/[event]; nenhuma decisão de UI vive aqui.
 */
class WhisperLiveController(
    private val source: LivePcmSource,
    private val liveSettings: LiveJobSettings,
    private val sessionGeneration: Long,
    private val tokenReserva: Long,
    private val clockMs: () -> Long,
    private val thermal: () -> LiveThermalReading,
    private val routeCost: LiveRouteCost,
    private val profile: LiveCadenceProfile,
    private val previewSpeechRule: PreviewBlockSpeechRule,
    private val speechGate: PreviewBlockSpeechGate?,
    private val workDir: File,
    private val decoder: WhisperLiveDecoder,
    private val previewBlocksMode: Boolean,
    /**
     * INT-3A §2.1 — variantes do modo emulado no `whisper.cpp`:
     * - B: `blockPreviewEnabled=true`, `blockPreviewOnlyWhenIdle=true`
     *   (prévia só quando nenhum bloco fechado espera);
     * - C: `blockPreviewEnabled=false` (só blocos, sem sonda de prévia).
     * Default preserva o comportamento anterior (prévia ligada, regra ASW7).
     */
    private val blockPreviewEnabled: Boolean = true,
    private val blockPreviewOnlyWhenIdle: Boolean = false,
    /**
     * INT-4 §3 (variante D) — a prévia descartável em voo é interrompida no
     * nativo quando um bloco fecha ou quando o usuário toca em Parar. O texto
     * final não muda (a prévia nunca é texto final).
     */
    private val preemptPreviewOnBlockClose: Boolean = false,
    /** INT-6C §3 — candidato E: barra prévia sem orçamento de tempo até o próximo corte. */
    private val blockPreviewAdmissionGuard: Boolean = false,
    private val event: (String, Int, String) -> Unit = { _, _, _ -> },
    private val hooks: Hooks = Hooks(),
    private val blockReadFailure: (Int) -> Boolean = { false },
    private val shouldCapture: () -> Boolean = { true },
    private val externallyCancelled: () -> Boolean = { false },
    private val preemptNative: (() -> Unit)? = null,
    private val schedulePreempt: (Long, () -> Unit) -> Unit = { _, _ -> },
    private val streamingFlags: StreamingFlags = StreamingFlags(),
    private val streamingKey: String = br.gov.sp.pcsp.launcher.livestream.LiveStreamingLab.stateLabel(false),
    private val blockStartupError: String? = null,
    private val publishFinal: (String, JobTerminalState, String) -> WhisperLivePublishInfo =
        { _, _, _ -> WhisperLivePublishInfo() },
    private val jobStartedAtMs: Long = clockMs(),
    /** INT-2A §2.3 — a tela saiu (Destroy/Finish); encerra também a conclusão. */
    private val isScreenExit: () -> Boolean = { false },    /** INT-2A §2.12 — logs do original (`Log.i/w/e`), injetados pelo chamador. */
    private val logInfo: (String) -> Unit = {},
    private val logWarn: (String) -> Unit = {},
    private val logError: (String, Throwable) -> Unit = { _, _ -> },
    /** INT-2A §2.12 — relógio de parede do nome do WAV da sessão. */
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
) {
    data class StreamingFlags(
        val pedido: Boolean = false,
        val liberado: Boolean = false,
        val bloqueadoPelaRota: Boolean = false,
        val motivo: String = "",
    )

    open class Hooks {
        /** Texto da tela composto por [PreviewModeDisplay] (modo blocos). */
        open fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {}
        /** Texto da tela do contrato ASW-LA2 (modo direto). */
        open fun onDirectText(session: LiveStreamSession, composed: PreviewModeDisplay.Composed) {}
        /** Bloco final (resolvido), em ordem de áudio. */
        open fun onFinalBlock(record: PreviewBlockRecord, terminal: BlockTerminal) {}
        /** T1: uma vez ao parar, antes da conclusão. */
        open fun onT1(terminal: WhisperLiveTerminal) {}
        /** Texto final da trilha final (terminal T1/T2) para a tela. */
        open fun onFinalText(text: String, concluded: Boolean) {}
        /** Depois de `live_stream_terminal`, antes da conclusão: recibo terminal do chamador. */
        open fun onTerminalSummary(session: LiveStreamSession, terminal: WhisperLiveTerminal) {}
        /** T2: uma vez com o texto final completo. */
        open fun onT2(terminal: WhisperLiveTerminal) {}
        /** INT-2B §2.7 — falha imediata da rota (NPU) num trecho. */
        open fun onRouteFailure(route: String, reason: String) {}
        /** Aviso distinto de falha: trecho refeito na CPU por limite do modelo. */
        open fun onRouteNotice(route: String, reason: String) {}
    }

    private val startedAt = jobStartedAtMs
    private val previewLagGuard = br.gov.sp.pcsp.launcher.livestream.PreviewBlockLagGuard()
    private val chunkIndexSeq = AtomicInteger(0)
    private val falhaDecode = AtomicReference<LiveDecodeFailure?>(null)
    private val preemptado = AtomicBoolean(false)
    /** INT-3 §2.2 — passada presa: o vigia pediu cancelamento nativo fora do Parar. */
    private val stallPreempt = AtomicBoolean(false)
    // INT-4 §3 (D) — prévia em voo interrompida no nativo por bloco/Parar.
    private val previewLock = Any()
    private var previewDecodeInFlight = false
    private val previewPreempt = AtomicBoolean(false)
    private val passStall = LivePassStallGuard()
    private data class DirectPassDecode(
        val decode: br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode,
        val stallPreempted: Boolean,
        val elapsedMs: Long,
        val startedAtMs: Long,
    )
    private var eofDrained = false
    private var previewBlocksStopped = false
    private var previewBlocksEndSample = 0L

    @Volatile var stopClickAtMs: Long = -1L
        private set
    @Volatile var stopEndSample: Long = -1L
        private set
    @Volatile var stopRemainingMs: Double = 0.0
        private set
    @Volatile var inFlightStartedAtMs: Long = 0L
        private set
    @Volatile var inFlightEstimateMs: Double = 0.0
        private set

    @Volatile var session: LiveStreamSession? = null
        private set
    @Volatile var blocks: PreviewBlockSession? = null
        private set
    @Volatile var previewEngine: PreviewBlockOpenPreview? = null
        private set
    @Volatile var orchestrator: PreviewBlockOrchestrator? = null
        private set
    @Volatile var cancelled: Boolean = false
        private set
    @Volatile var stopRequested: Boolean = false
        private set
    @Volatile var finalText: String = ""
        private set
    @Volatile var t1: WhisperLiveTerminal? = null
        private set
    @Volatile var t2: WhisperLiveTerminal? = null
        private set
    @Volatile var readerReason: String = "stopped"
        private set
    @Volatile var decodeWindowsCount: Int = 0
        private set

    private var captureThread: Thread? = null
    private var blockDecoderError: String? = null
    private val emittedBlocks = HashSet<Int>()
    /** Avisos de trecho refeito na CPU (sem texto); distintos das falhas de rota. */
    private val routeNotices = java.util.concurrent.CopyOnWriteArrayList<String>()
    private fun avisoDeReplay(rota: String, trecho: String, motivo: String) {
        val aviso = "trecho $trecho refeito na CPU: $motivo"
        if (routeNotices.add(aviso)) hooks.onRouteNotice(rota, aviso)
    }
    /** INT-2A §2.4 — Parar pedido antes de a sessão existir; aplicado ao nascer. */
    @Volatile private var pendingStopAtMs: Long = -1L

    /** Pede o Parar (mesma lógica do botão na bancada). */
    fun requestStop(nowMs: Long) {
        stopRequested = true
        val sessao = session
        if (sessao == null) {
            pendingStopAtMs = nowMs
            return
        }
        applyStop(sessao, nowMs)
    }

    /**
     * INT-6C §3 — registra a solicitação e a efetivação da interrupção nativa
     * da prévia (o [preemptNative] é síncrono na chamada).
     */
    private fun preemptarPrevia(origem: String) {
        val t0 = clockMs()
        event("int6c_interrupcao_solicitada", -1, "\"origem\":\"$origem\",\"t_ms\":$t0")
        runCatching { preemptNative?.invoke() }
        val t1 = clockMs()
        event("int6c_interrupcao_efetivada", -1, "\"origem\":\"$origem\",\"t_ms\":$t1,\"duracao_ms\":${t1 - t0}")
    }

    private fun applyStop(sessao: LiveStreamSession, nowMs: Long) {
        val stopRes = sessao.requestStop(nowMs)
        stopClickAtMs = nowMs
        event(
            "int6c_toque", -1,
            "\"t_ms\":$nowMs,\"capturadas\":${sessao.capturedSamples()}," +
                "\"fim_amostra\":${stopRes.finalAudioEndSample}",
        )
        if (previewBlocksMode) {
            stopEndSample = stopRes.finalAudioEndSample
            // INT-4 §3 (D) — Parar com prévia em voo: interrompe no nativo
            // agora, em vez de esperar a prévia descartável terminar.
            if (preemptPreviewOnBlockClose) {
                synchronized(previewLock) {
                    if (previewDecodeInFlight && previewPreempt.compareAndSet(false, true)) {
                        preemptarPrevia("parar")
                    }
                }
            }
            val emVoo = inFlightStartedAtMs > 0L
            stopRemainingMs = if (emVoo) {
                (inFlightEstimateMs - (nowMs - inFlightStartedAtMs)).coerceAtLeast(0.0)
            } else 0.0
            if (preemptNative != null && !emVoo) {
                schedulePreempt(260L) {
                    val s = session
                    if (s != null && s.shouldPreempt(clockMs()) && !s.isFinalApplied() && inFlightStartedAtMs <= 0L) {
                        preemptarPrevia("parar_agendado")
                    }
                }
            }
        } else if (preemptNative != null) {
            schedulePreempt(260L) {
                val s = session
                if (s != null && s.shouldPreempt(clockMs()) && !s.isFinalApplied()) {
                    preemptarPrevia("parar_direto_agendado")
                }
            }
        }
    }

    /** Cancelamento explícito (usuário/tela): interrompe captura e conclusão. */
    fun cancel() {
        cancelled = true
        blocks?.markCancelled()
        session?.cancel()
        // INT-2B §2.3 — o nativo não consulta a lambda de cancelamento: o
        // cancelamento explícito precisa chegar até ele (cancelamento por dono).
        preemptarPrevia("cancelar")
    }

    /** INT-2A §2.11 — mesma sinalização, com o nome não bloqueante da interface. */
    fun requestCancel() = cancel()

    /**
     * INT-2A §2.3 — saída da tela: `isScreenExit` explícito (Destroy/Finish) OU
     * a captura desligada sem Parar/Cancelar pedido. O Parar fecha a entrada de
     * áudio marcando `stopRequested`, então não é confundido com saída de tela.
     */
    private fun screenLeft(): Boolean =
        isScreenExit() || (!shouldCapture() && !stopRequested && !cancelled && !externallyCancelled())

    /**
     * INT-2A §2.2 — estado atual para o `stop()` que estourou o limite do T1:
     * devolve o texto pronto até aqui, sem cancelar nada; o T2 continua vindo.
     */
    fun currentOutcome(pendingConclusion: Boolean): TranscriptionOutcome {
        val pb = blocks
        if (pb != null) {
            val end = previewBlocksEndSample.takeIf { it > 0L } ?: (session?.capturedSamples() ?: 0L)
            val texto = runCatching { pb.exportText(end) }.getOrDefault(finalText)
            val estado = runCatching {
                pb.terminal(end, stopPending = pendingConclusion || stopRequested)
            }.getOrNull() ?: JobTerminalState.PARTIAL
            return outcomeOf(estado, texto, pendingConclusion, routeNotices.joinToString("; "))
        }
        // INT-2B §2.2 — no streaming direto o texto que já está na tela precisa
        // voltar no Parar; `finalText` só é preenchido no fim da sessão.
        val texto = runCatching { session?.displayText() }.getOrNull().orEmpty()
            .ifBlank { finalText }
        val estado = t1?.terminal ?: JobTerminalState.PARTIAL
        return outcomeOf(estado, texto, pendingConclusion, routeNotices.joinToString("; "))
    }

    /** Executa a sessão inteira (captura, blocos, T1 e conclusão/T2). */
    fun execute(): WhisperLiveResult {
        if (!liveSessionGate.claim()) {
            val text = "Sessão anterior ainda decodificando (sem segundo decodificador)."
            logWarn("ASW4B: já existe sessão do contrato decodificando; recusando a nova.")
            event("live_stream_refused", -1, "\"reason\":\"${jsonEscape(text)}\"")
            val t = WhisperLiveTerminal(
                terminal = JobTerminalState.ERROR,
                outcome = TranscriptionOutcome.failure("sessao", text),
                finalText = "",
                pendingConclusion = false,
                capturedSamples = 0L,
                durationMs = 0L,
            )
            t1 = t
            t2 = t
            hooks.onT1(t)
            hooks.onT2(t)
            return WhisperLiveResult(t, t, 0L)
        }
        try {
            return executeClaimed()
        } finally {
            liveSessionGate.release()
        }
    }

    private fun executeClaimed(): WhisperLiveResult {
        val spoolOrfaos = LiveSpoolOrphans.sweep(workDir)
        logInfo(
            "live_spool_orphans origem=sessao removidos=${spoolOrfaos.removed.size} " +
                "falhas=${spoolOrfaos.failed.size} nomes=${spoolOrfaos.removed}"
        )
        val sessao = LiveStreamSession(
            generation = sessionGeneration.toInt().coerceAtLeast(1),
            profile = profile,
            route = routeCost,
            agenda = br.gov.sp.pcsp.launcher.livestream.LiveStreamAgenda.PROFILE,
            level = "SEGMENT",
            phaseMs = 0L,
            tailPadMs = 300L,
            buffer = br.gov.sp.pcsp.launcher.livestream.LiveRollingAudioBuffer(spoolDir = workDir),
            initialTdecHatS = if (routeCost.decodeMsPerWindow > 0L) routeCost.decodeMsPerWindow / 1000.0 else 0.55,
        )
        sessao.attach(LiveStreamClock { clockMs() }, thermal)
        session = sessao
        val previewBlocks: PreviewBlockSession? = if (previewBlocksMode) {
            runCatching {
                PreviewBlockSession(
                    cacheDir = workDir,
                    sessionId = "gen${sessionGeneration}-${wallClockMs()}",
                    speechRule = previewSpeechRule,
                    gate = speechGate,
                    previewProbesEnabled = blockPreviewEnabled,
                    onBlockClosed = {
                        if (preemptPreviewOnBlockClose) {
                            synchronized(previewLock) {
                                if (previewDecodeInFlight &&
                                    previewPreempt.compareAndSet(false, true)
                                ) {
                                    preemptarPrevia("bloco_fechado")
                                }
                            }
                        }
                    },
                    // INT-6C §3 — trilha monotônica do fechamento e da porta.
                    onBlockWindow = { w ->
                        event(
                            "int6c_bloco_fechado", w.index,
                            "\"ws\":${w.wsSample / 16},\"we\":${w.weSample / 16}," +
                                "\"close\":\"${w.close.name}\",\"has_speech\":${w.hasSpeech}",
                        )
                    },
                    onGateEvent = { kind, ws, we, outcome, elapsedS ->
                        event(
                            "int6c_porta_$kind", -1,
                            "\"ws\":${ws / 16},\"we\":${we / 16}," +
                                "\"outcome\":\"$outcome\",\"elapsed_s\":$elapsedS",
                        )
                    },
                )
            }.getOrElse { t ->
                logWarn("ASW7A: não foi possível abrir a sessão de blocos: ${t.message}")
                null
            }
        } else null
        blocks = previewBlocks
        previewBlocksStopped = false
        previewBlocksEndSample = 0L
        stopEndSample = -1L
        stopRemainingMs = 0.0
        inFlightStartedAtMs = 0L
        inFlightEstimateMs = 0.0
        stopClickAtMs = -1L
        blockDecoderError = blockStartupError
        // INT-2A §2.4 — Parar/Cancelar pedidos antes de a sessão nascer são
        // cumpridos aqui: o áudio já aceito continua entrando, o que vier depois
        // não entra, e o cancelamento encerra a captura.
        if (stopRequested) {
            val at = pendingStopAtMs.takeIf { it >= 0L } ?: clockMs()
            pendingStopAtMs = -1L
            applyStop(sessao, at)
        }

        event(
            "live_stream_session_start", -1,
            "\"agenda\":\"PROFILE\",\"perfil\":\"${profile.wire}\"," +
                "\"rota\":\"${if (decoder.windowRoute == "ORT") "ORT" else "cpp"}\"," +
                "\"rota_ms\":${routeCost.decodeMsPerWindow},\"origem_rota\":\"${routeCost.source}\"," +
                "\"chave\":\"${jsonEscape(streamingKey)}\""
        )
        event(
            "live_spool_orphans_removed", -1,
            "\"origem\":\"sessao\",\"removidos\":${spoolOrfaos.removed.size}," +
                "\"falhas\":${spoolOrfaos.failed.size}"
        )

        val captureActive = AtomicBoolean(true)
        val sourceEof = AtomicBoolean(false)
        val sourceFailed = AtomicBoolean(false)
        val readerReasonRef = AtomicReference("stopped")
        readerReason = "stopped"
        val decoderRoute = decoder.windowRoute
        val blockRoute = decoder.blockRoute

        val decodificador = LiveWindowDecoder { wsSample, weSample, _level, padSamples ->
            decodeWindow(sessao, wsSample, weSample, padSamples, decoderRoute, decoder)
        }

        fun registrarFalha(f: LiveDecodeFailure) {
            event("live_stream_decode_failure", -1, f.toJson().toString())
        }

        fun registrarReciboPassada(trace: LiveStreamTrace) {
            event("live_stream_pass_receipt", trace.passIndex, trace.toJson().toString())
        }

        fun falhasJson(s: LiveStreamSession): String =
            s.decodeFailures().joinToString(",", "[", "]") { it.toJson().toString() }

        var previewBlocksEngine: PreviewBlockOpenPreview? = null
        var previewOrchestrator: PreviewBlockOrchestrator? = null
        val previewBlocksOpenFailed = previewBlocksMode && previewBlocks == null

        captureThread = Thread {
            val buf = ByteArray(8192)
            var carried = -1
            var bytesLidos = 0L
            var ultimoEventoMs = clockMs()
            try {
                while (captureActive.get() && shouldCapture() && !isScreenExit() && !cancelled && !externallyCancelled()) {
                    val n = try {
                        source.read(buf)
                    } catch (t: Throwable) {
                        readerReasonRef.set("source-error")
                        sourceFailed.set(true)
                        break
                    }
                    if (n < 0) {
                        readerReasonRef.set("eof")
                        sourceEof.set(true)
                        break
                    }
                    if (n == 0) {
                        Thread.yield()
                        continue
                    }
                    var data: ByteArray = buf
                    var total: Int = n
                    if (carried >= 0) {
                        val merged = ByteArray(n + 1)
                        merged[0] = carried.toByte()
                        System.arraycopy(buf, 0, merged, 1, n)
                        data = merged
                        total = n + 1
                    }
                    carried = if (total % 2 != 0) data[total - 1].toInt() and 0xFF else -1
                    val even = total - (total % 2)
                    if (even > 0) {
                        val evenBytes = data.copyOf(even)
                        runCatching { sessao.writePcm16(evenBytes) }
                        previewBlocks?.onCapturePcm(evenBytes)
                        bytesLidos += even
                        if (clockMs() - ultimoEventoMs >= 250L) {
                            ultimoEventoMs = clockMs()
                            event("int6c_captura", -1, "\"amostras\":${bytesLidos / 2}")
                        }
                    }
                }
            } finally {
                readerReason = readerReasonRef.get()
                event(
                    "int6c_captura_fim", -1,
                    "\"amostras\":${bytesLidos / 2},\"motivo\":\"$readerReason\"",
                )
                runCatching { source.close() }
            }
        }.also { it.start() }
        event("int6c_captura_inicio", -1, "\"t_ms\":${clockMs()}")

        try {
            if (previewBlocks != null) {
                val pb = previewBlocks
                val blockEngine = object : PreviewBlockEngine {
                    override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode {
                        val rec = record
                        val from = rec.decodedUntilSample
                        val upTo = rec.inFlightEndSample.takeIf { it > from && it <= rec.weSample } ?: rec.weSample
                        val pad = if (upTo == rec.weSample) rec.padSamples else 0L
                        return decodeBlock(sessao, rec, decoder, blockRoute, from, upTo, pad)
                    }

                    override fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode {
                        val rec = record
                        val from = rec.decodedUntilSample
                        val to = rec.inFlightEndSample.takeIf { it > from && it <= rec.weSample } ?: rec.weSample
                        val pad = if (to == rec.weSample) rec.padSamples else 0L
                        return decodeStoredBlock(pb, rec, decoder, from, to, pad)
                    }
                }
                val previewEngine = PreviewBlockOpenPreview(
                    session = pb,
                    capture = sessao,
                    cadenceStepMs = { sessao.previewStepMs() },
                    clockMs = { clockMs() },
                )
                previewBlocksEngine = previewEngine
                this.previewEngine = previewEngine
                val hooksOrch = object : PreviewBlockOrchestrator.Hooks() {
                    override fun onPreviewRequested(plan: LivePassPlan) {
                        event(
                            "live_stream_pass_request", plan.passIndex,
                            "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                "\"reason\":\"${plan.reason.name}\",\"scheduled_ms\":${plan.scheduledMs}," +
                                "\"pad_samples\":${plan.padSamples}," +
                                "\"fila_aberta\":${pb.unresolvedCount()},\"fila_pendente\":${pb.pendingCount()}"
                        )
                    }
                    override fun onPreviewFailure(failure: LiveDecodeFailure) { registrarFalha(failure) }
                    override fun onPreviewTrace(trace: LiveStreamTrace) { registrarReciboPassada(trace) }
                    override fun onPreviewOutcome(plan: LivePassPlan, outcome: LivePassOutcome?) {
                        if (outcome?.applied == true) {
                            decodeWindowsCount += 1
                            event(
                                "live_stream_pass", plan.passIndex,
                                "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                    "\"reason\":\"${plan.reason.name}\",\"k_commit\":${outcome.result?.kCommit ?: 0}," +
                                    "\"forced\":${outcome.result?.forced ?: false}," +
                                    "\"partial\":${outcome.result?.partial ?: false}," +
                                    "\"committed_chars\":0," +
                                    "\"provisional_chars\":${outcome.previewHypothesis.length}," +
                                    "\"preview_aceita\":${outcome.previewAccepted}," +
                                    "\"preview_motivo\":\"${jsonEscape(outcome.previewReason ?: "")}\"," +
                                    "\"preview_hipotese_chars\":${outcome.previewHypothesis.length}," +
                                    "\"reused_inflight\":${outcome.reusedInflight}"
                            )
                        } else if (outcome?.previewAccepted == false) {
                            event(
                                "live_preview_pass_ruim", plan.passIndex,
                                "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                    "\"reason\":\"${plan.reason.name}\"," +
                                    "\"motivo\":\"${jsonEscape(outcome.previewReason ?: "")}\"," +
                                    "\"hipotese_chars\":${outcome.previewHypothesis.length}"
                            )
                        }
                    }
                    override fun onPreviewAdmissionDenied(
                        decision: br.gov.sp.pcsp.launcher.livestream.PreviewBlockPreviewAdmission.Decision,
                    ) {
                        event(
                            "int6c_previa_barrada_admissao", -1,
                            "\"motivo\":\"${decision.reason}\",\"idade_ms\":${decision.ageMs}," +
                                "\"esperado_ms\":${decision.expectedBlockMs ?: -1}," +
                                "\"restante_ms\":${decision.remainingMs ?: -1}," +
                                "\"estimativa_ms\":${decision.estimatedPassMs ?: -1}",
                        )
                    }
                    override fun onBlockStart(rec: PreviewBlockRecord, from: Long, upTo: Long, estimateMs: Double) {
                        inFlightEstimateMs = estimateMs
                        inFlightStartedAtMs = clockMs()
                        event(
                            "int6c_bloco_inicio", rec.index,
                            "\"from\":${from / 16},\"upTo\":${upTo / 16},\"estimativa_ms\":$estimateMs",
                        )
                    }
                    override fun onBlockEnd() {
                        inFlightStartedAtMs = 0L
                        inFlightEstimateMs = 0.0
                    }
                    override fun onBlockDecoded(
                        rec: PreviewBlockRecord,
                        from: Long, upTo: Long,
                        decode: PreviewBlockDecode,
                        after: PreviewBlockRecord,
                        gate: PreviewBlockGateOutcome?,
                        wallMs: Long,
                    ) {
                        val agora = clockMs()
                        val gateLabel = when (gate) {
                            is PreviewBlockGateOutcome.Speech -> "Speech"
                            is PreviewBlockGateOutcome.NoSpeech -> "NoSpeech"
                            is PreviewBlockGateOutcome.Failure -> "Failure"
                            null -> "-"
                        }
                        event(
                            "live_preview_block", rec.index,
                            "\"ws\":${from / 16},\"we\":${upTo / 16}," +
                                "\"bloco_ws\":${rec.wsSample / 16},\"bloco_we\":${rec.weSample / 16}," +
                                "\"fatiado\":${upTo < rec.weSample}," +
                                "\"close\":\"${rec.close.name}\",\"state\":\"${after.state.name}\"," +
                            "\"attempts\":${after.attempts},\"decode_s\":${after.decodeS}," +
                                "\"wall_ms\":$wallMs,\"inicio_ms\":${agora - wallMs},\"fim_ms\":$agora," +
                                "\"route\":\"${decode.route ?: "-"}\"," +
                                "\"gate\":\"$gateLabel\"," +
                                "\"loop_abortado\":${after.loopAborted},\"truncado\":${after.truncado}," +
                                "\"fila_aberta\":${pb.unresolvedCount()},\"fila_pendente\":${pb.pendingCount()}," +
                                "\"error\":\"${jsonEscape(after.error ?: "")}\""
                        )
                        publishResolvedBlocks(pb)
                    }
                    override fun onConclusionBlockDecoded(
                        rec: PreviewBlockRecord,
                        from: Long, to: Long,
                        decode: PreviewBlockDecode,
                        after: PreviewBlockRecord,
                        wallMs: Long,
                    ) {
                        val agora = clockMs()
                        event(
                            "live_preview_block_conclusao", rec.index,
                            "\"ws\":${from / 16},\"we\":${to / 16}," +
                                "\"state\":\"${after.state.name}\",\"decode_s\":${after.decodeS}," +
                                "\"route\":\"${decode.route ?: "-"}\"," +
                                "\"wall_ms\":$wallMs,\"inicio_ms\":${agora - wallMs},\"fim_ms\":$agora," +
                                "\"fila_aberta\":${pb.unresolvedCount()},\"fila_pendente\":${pb.pendingCount()}," +
                                "\"error\":\"${jsonEscape(after.error ?: "")}\""
                        )
                        publishResolvedBlocks(pb)
                    }
                    override fun onPublishBlocksText() {
                        val display = previewEngine.composeDisplay()
                        event("int6c_texto_visivel", -1, "\"chars\":${display.fullText.length},\"conclusao\":false")
                        hooks.onDisplayText(display, false)
                    }
                    override fun onPublishConclusionText() {
                        val display = previewEngine.composeDisplay(inConclusion = true)
                        event("int6c_texto_visivel", -1, "\"chars\":${display.fullText.length},\"conclusao\":true")
                        hooks.onDisplayText(display, true)
                    }
                }
                val orchestrator = PreviewBlockOrchestrator(
                    session = pb,
                    preview = previewEngine,
                    blockEngine = blockEngine,
                    previewDecoder = { plan, _ ->
                        val tPrevia = clockMs()
                        event(
                            "int6c_previa_inicio", plan.passIndex,
                            "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                "\"programada_ms\":${plan.scheduledMs}",
                        )
                        // INT-4 §3 (D) — prévia descartável: se um bloco já
                        // fechou (ou o Parar chegou) antes de começar, não
                        // decodifica; em voo, o nativo é interrompido no evento.
                        val skip = synchronized(previewLock) {
                            if (preemptPreviewOnBlockClose &&
                                (pb.pendingCount() > 0 || stopRequested)
                            ) {
                                true
                            } else {
                                previewPreempt.set(false)
                                previewDecodeInFlight = true
                                false
                            }
                        }
                        if (skip) {
                            event(
                                "int6c_previa_fim", plan.passIndex,
                                "\"duracao_ms\":${clockMs() - tPrevia},\"skip\":true," +
                                    "\"preempted\":true,\"failure\":false",
                            )
                            PreviewPassDecode(
                                decode = br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode(),
                                failure = null,
                                preempted = true,
                                skipped = true,
                            )
                        } else {
                            try {
                                val decode = decodificador.decode(
                                    plan.wsSample, plan.weSample, plan.level, plan.padSamples,
                                )
                                val falha = falhaDecode.getAndSet(null)
                                val preempt = preemptado.getAndSet(false) ||
                                    previewPreempt.getAndSet(false)
                                event(
                                    "int6c_previa_fim", plan.passIndex,
                                    "\"duracao_ms\":${clockMs() - tPrevia},\"skip\":false," +
                                        "\"preempted\":$preempt,\"failure\":${falha != null}",
                                )
                                PreviewPassDecode(decode = decode, failure = falha, preempted = preempt)
                            } catch (t: Throwable) {
                                event(
                                    "int6c_previa_fim", plan.passIndex,
                                    "\"duracao_ms\":${clockMs() - tPrevia},\"skip\":false," +
                                        "\"failure\":true,\"excecao\":\"${t.javaClass.simpleName}\"",
                                )
                                throw t
                            } finally {
                                synchronized(previewLock) { previewDecodeInFlight = false }
                            }
                        }
                    },
                    clockMs = { clockMs() },
                    hooks = hooksOrch,
                    sourceEof = { sourceEof.get() },
                    sourceFailed = { sourceFailed.get() },
                    isUserCancelled = { cancelled || externallyCancelled() },
                    isScreenExit = { screenLeft() },
                    stopEndSample = { stopEndSample.takeIf { it >= 0L } },
                    stopRemainingMs = { stopRemainingMs },
                    startupError = blockDecoderError,
                    previewEnabled = blockPreviewEnabled,
                    previewOnlyWhenIdle = blockPreviewOnlyWhenIdle,
                    lagGuard = previewLagGuard,
                    previewAdmissionGuard = blockPreviewAdmissionGuard,
                )
                previewOrchestrator = orchestrator
                this.orchestrator = orchestrator
                orchestrator.runLoop()
                previewBlocksStopped = orchestrator.stopped
                previewBlocksEndSample = orchestrator.endSample
            } else if (previewBlocksMode && previewBlocksOpenFailed) {
                previewBlocksStopped = true
                previewBlocksEndSample = sessao.capturedSamples()
                sessao.cancel()
            } else {
                while (!sessao.isFinalized()) {
                    if (cancelled || externallyCancelled() || screenLeft()) {
                        sessao.cancel()
                        break
                    }
                    if (sourceFailed.get() && !sessao.isStopRequested()) {
                        sessao.noteSourceFailure()
                        sessao.requestStop(clockMs())
                    }
                    val plan = sessao.onTick()
                    if (plan != null) {
                        event(
                            "live_stream_pass_request", plan.passIndex,
                            "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                "\"reason\":\"${plan.reason.name}\",\"scheduled_ms\":${plan.scheduledMs}," +
                                "\"pad_samples\":${plan.padSamples}"
                        )
                        val tracesAntes = sessao.traces.size
                        val pass = decodeDirectPass(sessao, plan, decodificador)
                        val decode = pass.decode
                        val decodeStart = pass.startedAtMs
                        val falha = falhaDecode.getAndSet(null)
                        val passPreempted = preemptado.getAndSet(false) || pass.stallPreempted
                        // INT-3 §2.2 — passada presa interrompida no nativo:
                        // descarta sem aplicar nem avançar; a próxima cobre o
                        // mesmo trecho com mais áudio.
                        if (pass.stallPreempted && falha == null &&
                            decode.words.isEmpty() && decode.segments.isEmpty() &&
                            !sessao.isStopRequested() && sessao.discardPreemptedPass(plan)
                        ) {
                            event(
                                "live_stream_pass_preempted", plan.passIndex,
                                "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                    "\"reason\":\"${plan.reason.name}\",\"elapsed_ms\":${pass.elapsedMs}," +
                                    "\"budget_ms\":${passStall.orcamentoMs((plan.weSample - plan.wsSample).coerceAtLeast(0L))}," +
                                    "\"razao_medida\":${passStall.razaoMedida() ?: -1.0}"
                            )
                            publishDirect(sessao)
                            continue
                        }
                        if (!passPreempted && falha == null) {
                            passStall.registrar((plan.weSample - plan.wsSample).coerceAtLeast(0L), pass.elapsedMs)
                        }
                        val outcome = if (falha != null) {
                            registrarFalha(falha)
                            sessao.onPassFailed(plan, falha)
                        } else {
                            sessao.onPassCompleted(
                                plan, decode,
                                preempted = passPreempted,
                                decodeStartedAtMs = decodeStart,
                            )
                        }
                        for (i in tracesAntes until sessao.traces.size) registrarReciboPassada(sessao.traces[i])
                        if (outcome?.applied == true) {
                            decodeWindowsCount += 1
                            publishDirect(sessao)
                            event(
                                "live_stream_pass", plan.passIndex,
                                "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                    "\"reason\":\"${plan.reason.name}\",\"k_commit\":${outcome.result?.kCommit ?: 0}," +
                                    "\"forced\":${outcome.result?.forced ?: false}," +
                                    "\"partial\":${outcome.result?.partial ?: false}," +
                                    "\"committed_chars\":${sessao.committedText().length}," +
                                    "\"provisional_chars\":${sessao.provisionalText().length}," +
                                    "\"reused_inflight\":${outcome.reusedInflight}"
                            )
                        }
                        continue
                    }
                    if (sessao.isStopRequested() && sessao.isFinalApplied()) break
                    if (sourceEof.get() && !sessao.isStopRequested() && !eofDrained) {
                        eofDrained = true
                        sessao.beginEofDrain()
                        var guard = 0
                        while (guard++ < 2000 && !sessao.isStopRequested()) {
                            val dp = sessao.nextDrainPlan() ?: break
                            val tracesAntes = sessao.traces.size
                            val pass = decodeDirectPass(sessao, dp, decodificador)
                            val decode = pass.decode
                            val falha = falhaDecode.getAndSet(null)
                            val passPreempted = preemptado.getAndSet(false) || pass.stallPreempted
                            if (pass.stallPreempted && falha == null &&
                                decode.words.isEmpty() && decode.segments.isEmpty() &&
                                !sessao.isStopRequested() && sessao.discardPreemptedPass(dp)
                            ) {
                                continue
                            }
                            if (!passPreempted && falha == null) {
                                passStall.registrar((dp.weSample - dp.wsSample).coerceAtLeast(0L), pass.elapsedMs)
                            }
                            if (falha != null) {
                                registrarFalha(falha)
                                sessao.failDrain(dp, falha)
                            } else {
                                sessao.completeDrain(dp, decode, decodeStartedAtMs = pass.startedAtMs)
                            }
                            for (i in tracesAntes until sessao.traces.size) registrarReciboPassada(sessao.traces[i])
                            publishDirect(sessao)
                        }
                        if (sessao.isStopRequested() && !sessao.isFinalApplied()) continue
                        break
                    }
                    Thread.sleep(50)
                }
            }
        } catch (t: Throwable) {
            logError("ASW4B: sessão ao vivo falhou", t)
            sessao.noteSourceFailure()
        } finally {
            captureActive.set(false)
            runCatching { captureThread?.join(1500) }
            captureThread = null
        }

        try {
            val receipt = sessao.finalize()
            val terminalPrevioContrato = sessao.terminalOrNull() ?: JobTerminalState.ERROR
            val terminal: JobTerminalState
            val textoFinal: String
            val previewBlocksConclusaoPendente: Boolean
            if (previewBlocks != null) {
                if (!previewBlocksStopped) previewBlocks.markCancelled()
                if (previewBlocksEndSample <= 0L) previewBlocksEndSample = sessao.capturedSamples()
                val end = previewBlocksEndSample
                terminal = previewBlocks.terminal(end)
                textoFinal = previewBlocks.exportText(end)
                previewBlocksConclusaoPendente = previewBlocks.conclusionPending()
                finalText = textoFinal
                if (previewBlocksConclusaoPendente) {
                    previewBlocksEngine?.let {
                        val display = it.composeDisplay(inConclusion = true)
                        event("int6c_texto_visivel", -1, "\"chars\":${display.fullText.length},\"conclusao\":true")
                        hooks.onDisplayText(display, true)
                    }
                } else {
                    publishBlocksTerminal(previewBlocks, textoFinal)
                }
            } else {
                terminal = terminalPrevioContrato
                textoFinal = if (terminal == JobTerminalState.CANCELLED) sessao.committedText() else sessao.finalText()
                previewBlocksConclusaoPendente = false
                finalText = textoFinal
                publishDirect(sessao)
            }
            if (textoFinal.isNotBlank() && tokenReserva > 0L) {
                // O ledger pode ser no-op quando o chamador não o informa.
            }
            val statusNativo = when (terminal) {
                JobTerminalState.SUCCESS, JobTerminalState.PARTIAL, JobTerminalState.NO_SPEECH -> "ok"
                JobTerminalState.CANCELLED -> "cancelled"
                JobTerminalState.ERROR -> "error"
            }
            val pub = runCatching { publishFinal(textoFinal, terminal, statusNativo) }
                .getOrElse { WhisperLivePublishInfo() }
            val statusResumo = when (terminal) {
                JobTerminalState.SUCCESS -> WhisperResumoStatus.CONCLUIDO
                JobTerminalState.PARTIAL, JobTerminalState.NO_SPEECH -> WhisperResumoStatus.PARCIAL
                JobTerminalState.CANCELLED -> WhisperResumoStatus.CANCELADO
                JobTerminalState.ERROR -> WhisperResumoStatus.ERRO
            }
            val capturaMs = sessao.capturedSamples() * 1000L / 16_000L
            // INT-3 §2.6 — no streaming direto o parcial precisa dizer o
            // motivo (forçadas, descartadas, teto, laço, cobertura...). Sem
            // isto a tela/resultado mostrava PARTIAL sem explicação.
            val motivoParcial = if (previewBlocks == null) {
                WhisperLiveDirectReason.parcial(receipt)
            } else ""
            val mensagemT1 = listOf(
                routeNotices.joinToString("; "),
                motivoParcial,
            ).filter { it.isNotBlank() }.joinToString("; ")
            val t1Terminal = WhisperLiveTerminal(
                terminal = terminal,
                outcome = outcomeOf(terminal, textoFinal, previewBlocksConclusaoPendente, mensagemT1),
                finalText = textoFinal,
                pendingConclusion = previewBlocksConclusaoPendente,
                capturedSamples = sessao.capturedSamples(),
                durationMs = clockMs() - startedAt,
            )
            t1 = t1Terminal
            // publica blocos já resolvidos antes de T1 (ordem de áudio)
            previewBlocks?.let { publishResolvedBlocks(it) }
            hooks.onT1(t1Terminal)
            event(
                "int6c_t1", -1,
                "\"terminal\":\"${terminal.wire}\",\"pendente\":$previewBlocksConclusaoPendente," +
                    "\"texto_chars\":${textoFinal.length}",
            )
            publishBlocksOrTerminalReceipts(
                sessao, previewBlocks, terminal, textoFinal, previewBlocksConclusaoPendente,
                receipt, pub, statusResumo, t1Terminal, terminalPrevioContrato,
            )
            if (previewBlocks != null) {
                val pb = previewBlocks
                val end = previewBlocksEndSample
                var concluidos = 0
                var interrupcao: String? = null
                var conclusaoErro: String? = null
                if (pb.conclusionPending()) {
                    event("int6c_conclusao_inicio", -1, "\"pendente\":${pb.unresolvedCount()}")
                    val conclusion = previewOrchestrator?.runConclusion()
                        ?: PreviewBlockOrchestrator.ConclusionResult(0, null, null)
                    concluidos = conclusion.decodes
                    interrupcao = conclusion.interruption
                    conclusaoErro = conclusion.error
                    event(
                        "int6c_conclusao_fim", -1,
                        "\"decodes\":$concluidos,\"interrompido\":\"${jsonEscape(interrupcao ?: "")}\"," +
                            "\"erro\":\"${jsonEscape(conclusaoErro ?: "")}\"",
                    )
                }
                if (pb.conclusionPending()) {
                    val motivo = interrupcao ?: conclusaoErro ?: "conclusão interrompida"
                    pb.abortConclusion(motivo, cancelled = interrupcao != null || conclusaoErro == null)
                }
                val terminalReal = pb.terminal(end)
                val textoReal = pb.exportText(end)
                finalText = textoReal
                publishResolvedBlocks(pb)
                publishBlocksTerminal(pb, textoReal)
                val t2Ms = if (stopClickAtMs > 0L) clockMs() - stopClickAtMs else 0L
                if (pb.track.takeFinalComplete()) {
                    event(
                        "preview_final_completo", -1,
                        "\"terminal_real\":\"${terminalReal.wire}\",\"texto_chars\":${textoReal.length}," +
                            "\"t2_ms\":$t2Ms,\"conclusao_decodes\":$concluidos," +
                            "\"interrompido\":\"${jsonEscape(interrupcao ?: "")}\"," +
                            "\"erro_conclusao\":\"${jsonEscape(conclusaoErro ?: "")}\"," +
                            "\"terminal_t1\":\"${terminal.wire}\",\"conclusao_pendente_t1\":$previewBlocksConclusaoPendente"
                    )
                }
                val t2Terminal = WhisperLiveTerminal(
                    terminal = terminalReal,
                    outcome = outcomeOf(terminalReal, textoReal, pendingConclusion = false, message = routeNotices.joinToString("; ")),
                    finalText = textoReal,
                    pendingConclusion = false,
                    capturedSamples = sessao.capturedSamples(),
                    // INT-2B §2.3 — do Parar até o texto completo, não a duração
                    // total da sessão.
                    durationMs = t2Ms,
                )
                t2 = t2Terminal
                hooks.onT2(t2Terminal)
                event(
                    "int6c_t2", -1,
                    "\"terminal\":\"${terminalReal.wire}\",\"t2_ms\":$t2Ms," +
                        "\"texto_chars\":${textoReal.length}",
                )
                return WhisperLiveResult(t1Terminal, t2Terminal, capturaMs)
            } else {
                val t2Ms = if (stopClickAtMs > 0L) clockMs() - stopClickAtMs else 0L
                val t2Terminal = t1Terminal.copy(pendingConclusion = false, durationMs = t2Ms)
                t2 = t2Terminal
                hooks.onT2(t2Terminal)
                return WhisperLiveResult(t1Terminal, t2Terminal, capturaMs)
            }
        } finally {
            runCatching { previewBlocks?.close() }
        }
    }

    private fun publishResolvedBlocks(pb: PreviewBlockSession) {
        val resolved = pb.track.blocks.filter { PreviewModeDisplay.isResolved(it.state) }
        for (b in resolved.sortedBy { it.wsSample }) {
            if (!emittedBlocks.add(b.index)) continue
            val terminal = when (b.state) {
                PreviewBlockState.SUCCESS -> BlockTerminal.SUCCESS
                PreviewBlockState.NO_SPEECH -> BlockTerminal.NO_SPEECH
                PreviewBlockState.PARTIAL -> BlockTerminal.PARTIAL
                PreviewBlockState.FAILED -> BlockTerminal.FAILED
                PreviewBlockState.CANCELLED -> BlockTerminal.CANCELLED
                else -> continue
            }
            hooks.onFinalBlock(b, terminal)
        }
    }

    private fun publishBlocksTerminal(pb: PreviewBlockSession, textoFinal: String) {
        event("int6c_texto_final", -1, "\"chars\":${textoFinal.length}")
        hooks.onFinalText(textoFinal, false)
    }

    private fun publishDirect(sessao: LiveStreamSession) {
        val display = sessao.displayText()
        val committed = runCatching { sessao.committedText() }.getOrDefault("")
        val provisional = runCatching { sessao.provisionalText() }.getOrDefault("")
        val composed = PreviewModeDisplay.Composed(
            fullText = display,
            finalText = committed,
            provisionalText = provisional,
            finalEndOffset = committed.length.coerceAtMost(display.length),
            provisionalStartOffset = if (provisional.isEmpty()) display.length else
                (committed.length.coerceAtMost(display.length)),
            provisionalEndOffset = display.length,
        )
        hooks.onDirectText(sessao, composed)
    }

    private fun outcomeOf(
        terminal: JobTerminalState,
        text: String,
        pendingConclusion: Boolean = false,
        message: String = "",
    ): TranscriptionOutcome {
        val base = when (terminal) {
            JobTerminalState.SUCCESS -> TranscriptionOutcome.success(text, pendingConclusion)
            JobTerminalState.PARTIAL -> TranscriptionOutcome.partial(text, pendingConclusion)
            JobTerminalState.NO_SPEECH -> TranscriptionOutcome.noSpeech(pendingConclusion)
            JobTerminalState.CANCELLED -> TranscriptionOutcome.cancelled()
            JobTerminalState.ERROR -> TranscriptionOutcome.failure("terminal", "erro no terminal")
        }
        return if (message.isBlank()) base else base.copy(message = message)
    }

    /**
     * INT-3 §2.2 — decodifica uma passada do streaming direto com o vigia de
     * passada presa. O orçamento é adaptativo (tamanho da janela × velocidade
     * medida); a passada FINAL do Parar nunca agenda o vigia. O cancelamento
     * nativo chega pelo callback do decodificador/controller; se a passada
     * concluir antes do vigia, a marca [`stallPreempt`] é consumida aqui.
     */
    private fun decodeDirectPass(
        sessao: LiveStreamSession,
        plan: LivePassPlan,
        decodificador: LiveWindowDecoder,
    ): DirectPassDecode {
        val windowSamples = (plan.weSample - plan.wsSample).coerceAtLeast(0L)
        val finalPass = plan.reason == Reason.FINAL_STOP
        val budget = if (finalPass) null else passStall.orcamentoMs(windowSamples)
        val preempt = preemptNative
        if (budget != null && preempt != null) {
            schedulePreempt(budget) {
                if (sessao.isActivePlan(plan) && !sessao.isStopRequested() &&
                    !sessao.isFinalized() && !sessao.isCancelled() &&
                    !cancelled && !externallyCancelled()
                ) {
                    if (stallPreempt.compareAndSet(false, true)) {
                        runCatching { preempt.invoke() }
                    }
                }
            }
        }
        val start = clockMs()
        inFlightStartedAtMs = start
        inFlightEstimateMs = budget?.toDouble() ?: 0.0
        val decode = decodificador.decode(plan.wsSample, plan.weSample, plan.level, plan.padSamples)
        val elapsed = (clockMs() - start).coerceAtLeast(0L)
        inFlightStartedAtMs = 0L
        inFlightEstimateMs = 0.0
        val stall = stallPreempt.getAndSet(false)
        return DirectPassDecode(decode, stall, elapsed, start)
    }

    private fun decodeWindow(
        sessao: LiveStreamSession,
        wsSample: Long,
        weSample: Long,
        padSamples: Long,
        rotaDecode: String,
        decoder: WhisperLiveDecoder,
    ): br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode {
        falhaDecode.set(null)
        preemptado.set(false)
        val leitura = sessao.readWindowPcmDetailed(wsSample, weSample, padSamples)
        val pcmBytes = leitura.bytes
        if (!LivePcmWindowGate.usable(leitura)) {
            val msg = LivePcmWindowGate.failureMessage(leitura)
            falhaDecode.set(
                LiveDecodeFailure(
                    exceptionType = "PcmWindowUnavailable",
                    phase = LiveDecodePhase.PCM,
                    route = rotaDecode,
                    message = msg,
                    windowStartSample = wsSample,
                    windowEndSample = weSample,
                    padSamples = padSamples,
                    recoverable = true,
                ).withPcmRead(leitura)
            )
            return br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode(pcmRead = leitura)
        }
        val cancelar = {
            val p = (sessao.isStopRequested() &&
                (cancelled || externallyCancelled() || sessao.shouldPreempt(clockMs()))) ||
                (preemptPreviewOnBlockClose && previewPreempt.get())
            if (p && !(cancelled || externallyCancelled()) && !previewPreempt.get()) {
                preemptado.set(true)
            }
            p
        }
        val result: LiveChunkResult = try {
            decoder.decodeWindow(pcmBytes, wsSample, weSample, cancelar)
        } catch (t: Throwable) {
            falhaDecode.set(
                LiveDecodeFailure(
                    exceptionType = t::class.java.simpleName,
                    phase = LiveDecodePhase.infer(t),
                    route = rotaDecode,
                    message = t.message ?: "",
                    windowStartSample = wsSample,
                    windowEndSample = weSample,
                    padSamples = padSamples,
                ).withPcmRead(leitura)
            )
            LiveChunkResult.Failed(t.message ?: "erro no decoder")
        }
        return when (result) {
            is LiveChunkResult.Success -> {
                result.replay?.let { motivo ->
                    avisoDeReplay(rotaDecode, "janela ${wsSample / 16}-${weSample / 16} ms", motivo)
                }
                val words = result.text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode(
                    words = words,
                    segments = result.segments.map { SegmentTime(it.text, it.t0Ms.toDouble(), it.t1Ms.toDouble()) },
                    wordTimes = emptyList(),
                    telemetry = result.telemetry,
                    pcmRead = leitura,
                )
            }
            is LiveChunkResult.NoSpeech -> br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode(
                telemetry = result.telemetry, pcmRead = leitura,
            )
            is LiveChunkResult.Cancelled -> {
                // INT-3 §2.2 — cancelamento pelo vigia de passada presa não é
                // falha de rota: o laço do streaming direto descarta a passada.
                // INT-4 §3 (D) — a prévia interrompida por bloco/Parar também
                // é descarte, nunca falha do decodificador.
                if (!preemptado.get() && !stallPreempt.get() && !previewPreempt.get()) {
                    falhaDecode.set(
                        LiveDecodeFailure(
                            exceptionType = "LiveChunkResult.Cancelled",
                            phase = LiveDecodePhase.DECODER,
                            route = rotaDecode,
                            message = result.reason,
                            windowStartSample = wsSample,
                            windowEndSample = weSample,
                            padSamples = padSamples,
                            recoverable = true,
                        ).withPcmRead(leitura)
                    )
                }
                br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode(pcmRead = leitura)
            }
            is LiveChunkResult.Failed -> {
                // INT-2B §2.7 — falha da NPU avisa a tela na hora; o trecho
                // fica parcial e a sessão permanece na mesma rota.
                if (result.origemHtp) hooks.onRouteFailure(rotaDecode, result.reason)
                if (falhaDecode.get() == null) {
                    falhaDecode.set(
                        LiveDecodeFailure(
                            exceptionType = "LiveChunkResult.Failed",
                            phase = LiveDecodePhase.infer(result.reason),
                            route = rotaDecode,
                            message = result.reason,
                            windowStartSample = wsSample,
                            windowEndSample = weSample,
                            padSamples = padSamples,
                        ).withPcmRead(leitura)
                    )
                }
                br.gov.sp.pcsp.launcher.livestream.LiveWindowDecode(pcmRead = leitura)
            }
        }
    }

    private fun decodeBlock(
        sessao: LiveStreamSession,
        block: PreviewBlockRecord,
        decoder: WhisperLiveDecoder,
        blockRoute: String,
        fromSample: Long,
        toSample: Long,
        padSamples: Long,
    ): PreviewBlockDecode {
        val t0 = clockMs()
        val pcm = try {
            readBlockPcm(sessao, fromSample, toSample, padSamples, block.index)
        } catch (io: IOException) {
            return PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED,
                error = io.message ?: io.javaClass.simpleName,
                decodeS = (clockMs() - t0) / 1000.0,
                route = blockRoute,
            )
        }
        return decodeBlockPcm(
            pcm, block.index, decoder, blockRoute, forceRoute = false, t0 = t0,
            fromSample = fromSample, toSample = toSample,
        )
    }

    /**
     * INT-2A §2.1 — bloco da CONCLUSÃO lido do WAV da sessão, como no
     * original (`pb.readSessionAudioPcm`), e não do buffer de histórico que
     * `finalize()` já descartou. Falha de leitura vira `IO_FAILED` em
     * `wav-sessao`; a rota vem do decoder (`ORT/sessao-wav` ou `cpp/arquivo`).
     */
    private fun decodeStoredBlock(
        pb: PreviewBlockSession,
        block: PreviewBlockRecord,
        decoder: WhisperLiveDecoder,
        fromSample: Long,
        toSample: Long,
        padSamples: Long,
    ): PreviewBlockDecode {
        val t0 = clockMs()
        val pcm = pb.readSessionAudioPcm(fromSample, toSample, padSamples)
            ?: return PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED,
                error = "PCM da sessão indisponível [$fromSample,$toSample)",
                route = "wav-sessao",
            )
        return decodeBlockPcm(
            pcm, block.index, decoder, decoder.conclusionRoute, forceRoute = true, t0 = t0,
            fromSample = fromSample, toSample = toSample,
        )
    }

    private fun decodeBlockPcm(
        pcm: ByteArray,
        blockIndex: Int,
        decoder: WhisperLiveDecoder,
        route: String,
        forceRoute: Boolean,
        t0: Long,
        fromSample: Long,
        toSample: Long,
    ): PreviewBlockDecode {
        return try {
            var tentativa = 0
            var r: PreviewBlockDecode
            while (true) {
                r = decoder.decodeBlock(pcm, blockIndex) {
                    cancelled || externallyCancelled() || isScreenExit()
                }
                // INT-4A §2.3 — corrida a fechar: se o pedido de interromper a
                // prévia chegar logo depois que ela terminou, o nativo pode
                // aplicá-lo à transcrição seguinte, que é este bloco de texto
                // final. Bloco cancelado SEM pedido do usuário é refeito uma vez.
                val canceladoPeloUsuario = cancelled || externallyCancelled() || isScreenExit()
                if (r.kind == PreviewBlockDecodeKind.CANCELLED && tentativa == 0 &&
                    preemptPreviewOnBlockClose && !canceladoPeloUsuario
                ) {
                    tentativa += 1
                    event("live_block_cancel_retry", blockIndex, "\"motivo\":\"preempt_atrasado_da_previa\"")
                    continue
                }
                break
            }
            if (r.kind == PreviewBlockDecodeKind.FAILED && r.origemHtp) {
                hooks.onRouteFailure(route, r.error ?: "falha da rota")
            }
            r.replay?.let { motivo ->
                avisoDeReplay(route, "bloco $blockIndex (${fromSample / 16}-${toSample / 16} ms)", motivo)
            }
            val s = (clockMs() - t0) / 1000.0
            when {
                forceRoute -> r.copy(route = route, decodeS = s)
                r.route.isNullOrBlank() -> r.copy(route = route, decodeS = s)
                else -> r.copy(decodeS = s)
            }
        } catch (io: IOException) {
            PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED, error = io.message ?: io.javaClass.simpleName,
                decodeS = (clockMs() - t0) / 1000.0, route = route,
            )
        } catch (t: Throwable) {
            PreviewBlockDecode(
                PreviewBlockDecodeKind.FAILED, error = "${t.javaClass.simpleName}: ${t.message}",
                decodeS = (clockMs() - t0) / 1000.0, route = route,
            )
        }
    }

    private fun readBlockPcm(
        sessao: LiveStreamSession,
        fromSample: Long,
        toSample: Long,
        padSamples: Long,
        blockIndex: Int,
    ): ByteArray {
        if (blockReadFailure(blockIndex)) {
            throw IOException("falha de I/O injetada no bloco $blockIndex (lab)")
        }
        val leitura = sessao.readWindowPcmDetailed(fromSample, toSample, padSamples)
        if (!LivePcmWindowGate.usable(leitura)) {
            throw IOException(
                "PCM do bloco indisponível: " + LivePcmWindowGate.failureMessage(leitura)
            )
        }
        return leitura.bytes
    }

    private fun publishBlocksOrTerminalReceipts(
        sessao: LiveStreamSession,
        previewBlocks: PreviewBlockSession?,
        terminal: JobTerminalState,
        textoFinal: String,
        previewBlocksConclusaoPendente: Boolean,
        receipt: LiveStopReceipt,
        pub: WhisperLivePublishInfo,
        statusResumo: WhisperResumoStatus,
        t1Terminal: WhisperLiveTerminal,
        terminalPrevioContrato: JobTerminalState,
    ) {
        val liveSettings = liveSettings
        if (previewBlocks != null) {
            val pb = previewBlocks
            val t1Ms = if (stopClickAtMs > 0L) clockMs() - stopClickAtMs else 0L
            val parcial = pb.track.blocks.count {
                it.state == PreviewBlockState.PARTIAL || it.state == PreviewBlockState.FAILED
            }
            val blocosJson = pb.track.blocks.joinToString(",", "[", "]") { b ->
                "{" +
                    "\"i\":${b.index},\"ws\":${b.wsSample},\"we\":${b.weSample}," +
                    "\"close\":\"${b.close.name}\",\"state\":\"${b.state.name}\"," +
                    "\"attempts\":${b.attempts},\"pad_samples\":${b.padSamples}," +
                    "\"decode_s\":${b.decodeS},\"route\":\"${jsonEscape(b.route ?: "")}\"," +
                    "\"loop_abortado\":${b.loopAborted},\"truncado\":${b.truncado}," +
                    "\"text_chars\":${b.text.length},\"error\":\"${jsonEscape(b.error ?: "")}\"}"
            }
            val detectorJson = PreviewDetectorReceipt.fields(pb.detectorFailures())
            val gateJson = pb.gateInfos().joinToString(",", "[", "]") { g ->
                "{" +
                    "\"ws\":${g.wsSample / 16L},\"we\":${g.weSample / 16L}," +
                    "\"outcome\":\"${g.outcome}\",\"ms\":${g.elapsedS * 1000.0}," +
                    "\"reason\":\"${jsonEscape(g.reason ?: "")}\"}"
            }
            pb.agenda.finishScreen()
            val previaInfos = previewEngine?.passInfos().orEmpty()
            val previaInfosJson = previaInfos.joinToString(",", "[", "]") { p ->
                "{" +
                    "\"pass\":${p.pass},\"ws\":${p.wsSample / 16},\"we\":${p.weSample / 16}," +
                    "\"bloco_ws\":${p.blockStartSample / 16},\"aceita\":${p.accepted}," +
                    "\"motivo\":\"${jsonEscape(p.reason)}\",\"text_chars\":${p.textChars}," +
                    "\"hipotese_chars\":${p.hypothesisChars},\"decode_s\":${p.decodeS}}"
            }
            val previaAceitas = previaInfos.count { it.accepted }
            val sondaInfos = pb.previewProbeInfos()
            val sondaJson = sondaInfos.joinToString(",", "[", "]") { s ->
                "{" +
                    "\"sonda\":${s.probe},\"bloco_ws\":${s.blockStartSample / 16L}," +
                    "\"ws\":${s.wsSample / 16L},\"we\":${s.weSample / 16L}," +
                    "\"pedida_ms\":${s.requestedAtMs}," +
                    "\"concluida_ms\":${s.completedAtMs ?: -1L}," +
                    "\"ms\":${s.elapsedS ?: -1.0}," +
                    "\"resultado\":\"${jsonEscape(s.outcome ?: "Pendente")}\"," +
                    "\"motivo\":\"${jsonEscape(s.reason ?: "")}\"," +
                    "\"timeout_ms\":${s.timeoutMs ?: -1L}," +
                    "\"timeout_em_ms\":${s.timeoutAtMs ?: -1L}}"
            }
            val confirmJson = pb.previewConfirmations().joinToString(",", "[", "]") { c ->
                "{" +
                    "\"bloco_ws\":${c.blockStartSample / 16L},\"confirmado_ms\":${c.atMs}," +
                    "\"como\":\"${c.how}\",\"sondas\":${c.probes}," +
                    "\"motivo\":\"${jsonEscape(c.reason ?: "")}\"}"
            }
            event(
                "live_preview_blocks_terminal", -1,
                "\"terminal\":\"${terminal.wire}\",\"regra_fala\":\"${pb.rule.name}\"," +
                    "$detectorJson,\"porta\":$gateJson,\"blocos\":${pb.track.blocks.size}," +
                    "\"parciais\":$parcial,\"t1_ms\":$t1Ms," +
                    "\"fase_previa\":\"${terminalPrevioContrato.wire}\"," +
                    "\"fila_max\":${pb.agenda.maxPendingQueue}," +
                    "\"previas_puladas\":${pb.agenda.skippedPreviewCount}," +
                    "\"intervalo_max_tela_ms\":${pb.agenda.maxScreenGapMs}," +
                    "\"intervalo_max_tela_com_fala_ms\":${pb.agenda.maxScreenSpeechGapMs}," +
                    "\"tela_encolheu_n\":${pb.agenda.screenShrinkCount}," +
                    "\"tela_encolhida_ms\":${pb.agenda.screenShrinkTotalMs}," +
                    "\"tela_encolhida_max_ms\":${pb.agenda.screenShrinkMaxMs}," +
                    "\"previa_passadas\":${previaInfos.size}," +
                    "\"previa_aceitas\":$previaAceitas," +
                    "\"previa_ruins\":${previaInfos.size - previaAceitas}," +
                    "\"previa_decode_ms\":${pb.agenda.previewDecodeTotalMs}," +
                    "\"previa_infos\":$previaInfosJson," +
                    "\"previa_sondas\":${sondaInfos.size}," +
                    "\"previa_sonda_falhas\":${sondaInfos.count { it.outcome == "Failure" }}," +
                    "\"previa_sonda_timeouts\":${sondaInfos.count { it.timeoutMs != null }}," +
                    "\"previa_sonda_infos\":$sondaJson," +
                    "\"previa_confirmacoes\":$confirmJson," +
                    "\"previa_passadas_evitadas\":${previewEngine?.avoidedPassCount() ?: 0}," +
                    "\"overlap_decodes\":${pb.agenda.overlapDetected}," +
                    "\"audio_error\":\"${jsonEscape(pb.audioErrorOrNull ?: "")}\"," +
                    "\"texto_chars\":${textoFinal.length}," +
                    "\"stop_plan_split\":${pb.stopPlan?.split ?: false}," +
                    "\"conclusao_pendente\":$previewBlocksConclusaoPendente," +
                    "\"abertos_t1\":${pb.track.unresolvedCount()}," +
                    "\"guarda_atraso_episodios\":${previewLagGuard.lagEpisodes}," +
                    "\"atraso_max_ms\":${previewLagGuard.maxObservedLagMs}," +
                    "\"previas_por_alternancia\":${previewLagGuard.previewTurnsByGuard}," +
                    "\"turnos_fatiados\":${previewLagGuard.slicedBlockTurns}," +
                    "\"blocos_detalhe\":$blocosJson"
            )
        }
        val cadenciaJson = sessao.cadence.entries.joinToString(",", "[", "]") { e ->
            val o = org.json.JSONObject()
            o.put("pass", e.passIndex)
            o.put("profile", e.profile)
            o.put("step_ms", e.stepMs)
            o.put("adjusted_by", e.adjustedBy ?: org.json.JSONObject.NULL)
            o.put("reason", e.reason)
            o.put("skin_c", e.skinC ?: org.json.JSONObject.NULL)
            o.put("thermal_status", e.thermalStatus)
            o.put("headroom", e.headroom ?: org.json.JSONObject.NULL)
            o.toString()
        }
        val detectorTerminalJson = PreviewDetectorReceipt.fields(
            previewBlocks?.detectorFailures() ?: emptyList()
        )
        event(
            "live_stream_terminal", -1,
            "\"terminal\":\"${terminal.wire}\",\"terminal_count\":${receipt.terminalCount}," +
                "$detectorTerminalJson," +
                "\"streaming_emulado_pedido\":${streamingFlags.pedido}," +
                "\"streaming_emulado_liberado\":${streamingFlags.liberado}," +
                "\"streaming_emulado_bloqueado_pela_rota\":${streamingFlags.bloqueadoPelaRota}," +
                "\"streaming_emulado_motivo\":\"${jsonEscape(streamingFlags.motivo)}\"," +
                "\"committed_words\":${receipt.committedWords},\"forced_words\":${receipt.forcedWords}," +
                "\"unresolved\":${receipt.unresolvedDropped},\"loop_held\":${receipt.loopHeld}," +
                "\"presence_held\":${receipt.presenceHeld},\"ceiling_separated\":${receipt.ceilingSeparated}," +
                "\"closure_tail\":${receipt.closureTail},\"coverage_gaps\":${receipt.coverageGap}," +
                "\"lost_samples\":${receipt.lostSamples},\"inflight_at_click\":${receipt.inflightAtClick}," +
                "\"inflight_reused\":${receipt.inflightReused},\"inflight_reason\":\"${receipt.inflightReason}\"," +
                "\"click_wait_ms\":${receipt.clickWaitMs}," +
                "\"click_wait_real_ms\":${receipt.clickWaitRealMs ?: -1L}," +
                "\"final_reason\":\"${receipt.finalPassReason}\"," +
                "\"pad_ms\":${receipt.finalPassPadMs},\"final_pass_seq\":${receipt.finalPassSeq}," +
                "\"final_prefix_cut\":${receipt.finalCommittedPrefixCut}," +
                "\"final_prefix_reemit_dropped\":${receipt.finalPrefixReemitDropped}," +
                "\"stop_final_ok\":${receipt.stopFinalReasonOk}," +
                "\"final_audio_end_s\":${receipt.finalAudioEndSample / 16000.0}," +
                "\"final_window_end_s\":${receipt.finalWindowEndSampleExact / 16000.0}," +
                "\"discarded_over_silence\":${receipt.discardedOverSilence}," +
                "\"loop_legit_repeated\":${receipt.loopLegitRepeated}," +
                "\"provisional_at_export_empty\":${receipt.provisionalAtExport.isEmpty()}," +
                "\"click_to_terminal_s\":${receipt.clickToTerminalS}," +
                "\"ledger_publicado\":${pub.publicado},\"audit_vazio\":${pub.auditVazio}," +
                "\"wer_elegivel\":${pub.werElegivel},\"chars\":${textoFinal.length}," +
                "\"cadence\":$cadenciaJson,\"reader\":\"$readerReason\"," +
                "\"decode_failures\":${sessao.decodeFailureCount()}," +
                "\"decode_failed_samples\":${sessao.decodeFailedSamples()}," +
                "\"uncovered_samples\":${sessao.uncoveredSamples()}," +
                "\"preemptions\":${sessao.preemptionCount()}," +
                "\"avisos_rota\":${routeNotices.joinToString(",", "[", "]") { "\"${jsonEscape(it)}\"" }}," +
                "\"decode_failure_log\":${sessao.decodeFailures().joinToString(",", "[", "]") { it.toJson().toString() }}"
        )
        hooks.onTerminalSummary(sessao, t1Terminal)
    }

    private fun jsonEscape(v: String): String =
        v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")

    companion object {
        /** Gate de uma sessão por vez (o mesmo da bancada). */
        private val liveSessionGate = br.gov.sp.pcsp.launcher.livestream.LiveStreamSessionGate()
    }
}

/** Resultado do controlador (T1 e T2). */
data class WhisperLiveResult(
    val t1: WhisperLiveTerminal,
    val t2: WhisperLiveTerminal,
    val capturaMs: Long,
)

/**
 * INT-3 §2.6 — motivo legível do `PARTIAL` do streaming direto, derivado do
 * recibo terminal (sem texto nem áudio). Cobre todas as chaves que o contrato
 * usa para fechar parcial; se o contrato latchar parcial sem contador
 * conhecido, devolve motivo genérico (nunca vazio).
 */
internal object WhisperLiveDirectReason {
    fun parcial(receipt: LiveStopReceipt): String {
        if (receipt.terminal != JobTerminalState.PARTIAL) return ""
        val partes = ArrayList<String>()
        if (receipt.forcedWords > 0) {
            partes += "${receipt.forcedWords} palavra(s) forçada(s) sem confirmação"
        }
        if (receipt.unresolvedDropped > 0) {
            partes += "${receipt.unresolvedDropped} palavra(s) descartada(s) sem confirmação"
        }
        if (receipt.loopHeld > 0) partes += "laço retido (${receipt.loopHeld})"
        if (receipt.presenceHeld > 0) partes += "presença sem token (${receipt.presenceHeld})"
        if (receipt.ceilingSeparated > 0) partes += "teto separou ${receipt.ceilingSeparated} palavra(s)"
        if (receipt.coverageGap > 0) partes += "lacuna de cobertura (${receipt.coverageGap})"
        if (receipt.lostSamples > 0) partes += "áudio perdido (${receipt.lostSamples} amostra(s))"
        if (receipt.closureTail > 0) partes += "cauda não confirmada no fechamento (${receipt.closureTail})"
        if (partes.isEmpty()) partes += "resultado parcial sem detalhe do contrato"
        return "parcial: " + partes.joinToString(", ")
    }
}
