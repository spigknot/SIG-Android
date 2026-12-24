package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * INT-2A §3.2 — CÓPIA SÓ DE TESTE do corpo de `runLiveStreamLabPath` do commit
 * `402506a98` (o caminho antigo), com apenas as dependências da Activity
 * trocadas por parâmetros (fonte, relógio, pasta, decodificadores, porta,
 * evento, tela, terminal e log). Nada de lógica nova de fluxo aqui: é o
 * retrato congelado para a prova de igualdade contra [WhisperLiveController].
 */
internal class LegacyLivePathHarness(
    private val source: LivePcmSource,
    private val liveSettings: LiveJobSettings,
    private val sessionGeneration: Long,
    private val tokenReserva: Long,
    private val previewBlocksMode: Boolean,
    private val jobStartedAtMs: Long,
    private val terminalEmitter: LiveJobTerminalEmitter,
    private val workDir: File,
    private val clock: () -> Long,
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val routeCost: LiveRouteCost,
    private val profile: LiveCadenceProfile,
    private val previewGate: PreviewBlockSpeechGate? = null,
    private val previewSpeechRule: PreviewBlockSpeechRule = PreviewSpeechRuleSettings.SELECTED,
    private val ortDecode: ((ByteArray, () -> Boolean) -> LiveChunkResult)? = null,
    private val ortBlockDecode: ((ByteArray, () -> Boolean) -> LiveChunkResult)? = null,
    private val cppWindowDecode: (ByteArray, Long, Long, () -> Boolean) -> LiveChunkResult =
        { _, _, _, _ -> LiveChunkResult.Failed("cpp não configurado no retrato") },
    private val cppBlockDecode: (ByteArray, Int, Long) -> PreviewBlockDecode =
        { _, _, _ -> PreviewBlockDecode(PreviewBlockDecodeKind.FAILED, error = "cpp não configurado no retrato") },
    private val blockStartupError: String? = null,
    private val blockReadFailure: (Int) -> Boolean = { false },
    private val shouldCapture: () -> Boolean = { true },
    private val screenExited: () -> Boolean = { false },
    private val streamingKey: String = "desligada",
    private val streamingEmuladoPedido: Boolean = false,
    private val streamingEmuladoLiberado: Boolean = false,
    private val streamingEmuladoBloqueadoPelaRota: Boolean = false,
    private val streamingEmuladoMotivo: String = "",
    private val preemptNative: (() -> Unit)? = null,
    private val schedulePreempt: (Long, () -> Unit) -> Unit = { _, _ -> },
    private val thermal: () -> LiveThermalReading = { LiveThermalReading.unavailable() },
    private val runId: String = "retrato",
    private val activityInstanceId: Int = 7,
    private val event: (String, Int, String) -> Unit = { _, _, _ -> },
    private val onDisplayText: (PreviewModeDisplay.Composed, Boolean) -> Unit = { _, _ -> },
    private val onFinalText: (String) -> Unit = {},
    private val logInfo: (String) -> Unit = {},
    private val logWarn: (String) -> Unit = {},
    private val logError: (String, Throwable) -> Unit = { _, _ -> },
) {
    @Volatile var liveStreamSession: LiveStreamSession? = null
    @Volatile var liveStopFoiCancelamento: Boolean = false
    @Volatile private var liveStreamLabEnabled: Boolean = false
    @Volatile private var livePreviewBlocksSession: PreviewBlockSession? = null
    /** Retrato: a sessão de blocos do caminho antigo, só para ler a trilha final. */
    @Volatile var capturedPreviewBlocks: PreviewBlockSession? = null
    @Volatile private var livePreviewBlocksStopEndSample: Long = -1L
    @Volatile private var livePreviewBlocksStopRemainingMs: Double = 0.0
    @Volatile private var livePreviewBlocksInFlightStartedAtMs: Long = 0L
    @Volatile private var livePreviewBlocksInFlightEstimateMs: Double = 0.0
    @Volatile private var livePreviewBlocksUserEdited: Boolean = false
    @Volatile private var livePreviewBlocksStopClickAtMs: Long = -1L
    @Volatile private var liveStreamFinalText: String? = null
    @Volatile private var liveResumoPublicado: Boolean = false
    @Volatile private var liveRecusaTextoFinal: String? = null
    @Volatile private var liveDecodeWindowsCount: Int = 0
    private var finalText: String = ""
    private val liveStreamSessionGate = LiveStreamSessionGate()

    /** Terminal T1 (Parar) do caminho antigo, no mesmo ponto em que o novo emite. */
    var onT1Terminal: ((JobTerminalState, String, Boolean) -> Unit)? = null
    /** Terminal T2 (conclusão) do caminho antigo. */
    var onT2Terminal: ((JobTerminalState, String) -> Unit)? = null

    /** Prefixo de eventos da bancada (cópia do `liveEvent` da Activity). */
    private fun liveEvent(name: String, generation: Long, index: Int = -1, fields: String = "") {
        event(name, index, fields)
    }

    /** Parar: cópia do trecho de `stopLiveMicTranscription` que age na sessão. */
    fun requestStop(nowMs: Long) {
        val sessao = liveStreamSession
        if (sessao != null) {
            val agora = nowMs
            val stopRes = sessao.requestStop(agora)
            if (previewBlocksMode) {
                livePreviewBlocksStopClickAtMs = agora
                livePreviewBlocksStopEndSample = stopRes.finalAudioEndSample
                val emVoo = livePreviewBlocksInFlightStartedAtMs > 0L
                livePreviewBlocksStopRemainingMs = if (emVoo) {
                    (livePreviewBlocksInFlightEstimateMs -
                        (agora - livePreviewBlocksInFlightStartedAtMs)).coerceAtLeast(0.0)
                } else 0.0
                if (preemptNative != null && !emVoo) {
                    schedulePreempt(260L) {
                        val s = liveStreamSession
                        if (s != null && s.shouldPreempt(clock()) && !s.isFinalApplied() &&
                            !(previewBlocksMode && livePreviewBlocksInFlightStartedAtMs > 0L)
                        ) {
                            preemptNative.invoke()
                        }
                    }
                }
            } else if (preemptNative != null) {
                schedulePreempt(260L) {
                    val s = liveStreamSession
                    if (s != null && s.shouldPreempt(clock()) && !s.isFinalApplied() &&
                        !(previewBlocksMode && livePreviewBlocksInFlightStartedAtMs > 0L)
                    ) {
                        preemptNative.invoke()
                    }
                }
            }
        }
    }

    /** Cancelar: cópia do trecho de `cancelTranscription` que age na sessão. */
    fun cancel() {
        liveStopFoiCancelamento = true
        livePreviewBlocksSession?.markCancelled()
        liveStreamSession?.cancel()
    }

    private fun publishPreviewBlocksText(
        gen: Long,
        pb: PreviewBlockSession,
        engine: PreviewBlockOpenPreview,
    ) {
        onDisplayText(engine.composeDisplay(), false)
    }

    private fun publishPreviewBlocksConclusion(
        gen: Long,
        pb: PreviewBlockSession,
        engine: PreviewBlockOpenPreview,
    ) {
        onDisplayText(engine.composeDisplay(inConclusion = true), true)
    }

    private fun publishPreviewBlocksTerminal(gen: Long, text: String) {
        onFinalText(text)
    }

    private fun publishLiveStreamText(gen: Long, sessao: LiveStreamSession) {
        val display = sessao.displayText()
        val committed = runCatching { sessao.committedText() }.getOrDefault("")
        val provisional = runCatching { sessao.provisionalText() }.getOrDefault("")
        onDisplayText(
            PreviewModeDisplay.Composed(
                fullText = display,
                finalText = committed,
                provisionalText = provisional,
                finalEndOffset = committed.length.coerceAtMost(display.length),
                provisionalStartOffset = if (provisional.isEmpty()) display.length else
                    (committed.length.coerceAtMost(display.length)),
                provisionalEndOffset = display.length,
            ),
            false,
        )
    }

    private fun hardwareEfetivoLiveParaCartao(backendLabel: String, origem: String): String = backendLabel

    private fun mostrarResumo(
        modelo: String,
        backendLabel: String,
        hardwareEfetivo: String,
        concluidos: Int,
        total: Int,
        duracaoMs: Long?,
        tempoMs: Long?,
        statusResumo: WhisperResumoStatus,
        streaming: Boolean,
        geracao: Long,
    ) {
        // UI da tela; fora do retrato (o texto/terminal vão por onT1/onT2).
    }
    fun run() {
        if (!liveStreamSessionGate.claim()) {
            // Inalcançável no fluxo normal (o worker anterior é aguardado até o
            // terminal), mas a invariante é explícita: nunca dois decoders.
            logWarn("ASW4B: já existe sessão do contrato decodificando; recusando a nova.")
            liveRecusaTextoFinal = "Sessão anterior ainda decodificando (sem segundo decodificador)."
            return
        }
        // ASW5G §2.1 — spool órfão de sessão anterior (crash/morte do processo)
        // é removido no início da sessão, só pelo padrão exclusivo do spool.
        val spoolOrfaos = br.gov.sp.pcsp.launcher.livestream.LiveSpoolOrphans.sweep(workDir)
        logInfo(
            "live_spool_orphans origem=sessao removidos=${spoolOrfaos.removed.size} " +
                "falhas=${spoolOrfaos.failed.size} nomes=${spoolOrfaos.removed}"
        )
        val perfil = profile
        val rota = routeCost
        val sessao = LiveStreamSession(
            generation = sessionGeneration.toInt().coerceAtLeast(1),
            profile = perfil,
            route = rota,
            agenda = br.gov.sp.pcsp.launcher.livestream.LiveStreamAgenda.PROFILE,
            level = "SEGMENT",
            phaseMs = 0L,
            tailPadMs = 300L,
            // ASW5F §1 — spool em arquivo no cache privado do app (fora do heap).
            buffer = br.gov.sp.pcsp.launcher.livestream.LiveRollingAudioBuffer(spoolDir = workDir),
            initialTdecHatS = if (rota.decodeMsPerWindow > 0L) rota.decodeMsPerWindow / 1000.0 else 0.55,
        )
        val relogio = LiveStreamClock { clock() }
        sessao.attach(relogio) { thermal() }
        liveStreamSession = sessao
        liveStreamFinalText = null
        val ortDecode = this.ortDecode
        // ASW7A §2 — trilha final em blocos (modo "ao vivo como prévia"). A prévia
        // continua sendo o contrato ASW-LA2; o texto dos blocos fica em trilha
        // separada e nunca é publicado no committer/COMMITTED da prévia.
        val previewSpeechRule = PreviewSpeechRuleSettings.SELECTED
        // ASW7E §2.1 — porta Silero por bloco, criada só com o modo ligado (0
        // chamadas a `filterVad` com o modo desmarcado). Modelo ausente no
        // runtime vira Failure na porta (conta como fala e vai ao recibo); a
        // admissão já impede abrir o modo sem modelo + filterVad.
        val previewGate: br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate? = this.previewGate
        val previewBlocks: br.gov.sp.pcsp.launcher.PreviewBlockSession? = if (previewBlocksMode) {
            runCatching {
                br.gov.sp.pcsp.launcher.PreviewBlockSession(
                    cacheDir = workDir,
                    sessionId = "gen${sessionGeneration}-${wallClockMs()}",
                    speechRule = previewSpeechRule,
                    gate = previewGate,
                )
            }.getOrElse { t ->
                logWarn("ASW7A: não foi possível abrir a sessão de blocos: ${t.message}")
                null
            }
        } else null
        livePreviewBlocksSession = previewBlocks
        capturedPreviewBlocks = previewBlocks
        livePreviewBlocksStopEndSample = -1L
        livePreviewBlocksStopRemainingMs = 0.0
        livePreviewBlocksInFlightStartedAtMs = 0L
        livePreviewBlocksInFlightEstimateMs = 0.0
        livePreviewBlocksStopClickAtMs = -1L
        livePreviewBlocksUserEdited = false
        // O decoder de bloco é o MESMO motor/rota da sessão no caminho de arquivo
        // (ORT: `aoVivo=false`; whisper.cpp: mesmo `transcribeAndStatus` da
        // sessão). Falha aqui é ERROR honesto, sem fallback silencioso.
        var blockDecoderError: String? = blockStartupError
        val ortBlockDecode: ((ByteArray, () -> Boolean) -> LiveChunkResult)? = this.ortBlockDecode
        liveEvent(
            "live_stream_session_start",
            sessionGeneration,
            fields = "\"agenda\":\"PROFILE\",\"perfil\":\"${perfil.wire}\"," +
                "\"rota\":\"${if (ortDecode != null) "ORT" else "cpp"}\"," +
                "\"rota_ms\":${rota.decodeMsPerWindow},\"origem_rota\":\"${rota.source}\"," +
                "\"chave\":\"${br.gov.sp.pcsp.launcher.livestream.LiveStreamingLab.stateLabel(liveStreamLabEnabled)}\""
        )
        liveEvent(
            "live_spool_orphans_removed",
            sessionGeneration,
            fields = "\"origem\":\"sessao\",\"removidos\":${spoolOrfaos.removed.size}," +
                "\"falhas\":${spoolOrfaos.failed.size}"
        )
        val liveJobId = TranscriptionJobResults.ledger.beginJob(
            runId, activityInstanceId, sessionGeneration
        )
        val liveAttemptKey = TranscriptionJobResults.ledger.beginAttempt(
            liveJobId, sessionGeneration, "live-pcm", runId, activityInstanceId
        )
        val captureActive = AtomicBoolean(true)
        val sourceEof = AtomicBoolean(false)
        val sourceFailed = AtomicBoolean(false)
        val readerReason = AtomicReference("stopped")
        val captureThread = Thread {
            val buf = ByteArray(8192)
            var carried = -1
            try {
                while (captureActive.get() && shouldCapture()) {
                    val n = try {
                        source.read(buf)
                    } catch (t: Throwable) {
                        readerReason.set("source-error")
                        sourceFailed.set(true)
                        break
                    }
                    if (n < 0) {
                        readerReason.set("eof")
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
                        // ASW7A §2.2/§2.7 — o MESMO PCM da captura alimenta o
                        // segmentador C20-X0 e o WAV incremental da sessão.
                        previewBlocks?.onCapturePcm(evenBytes)
                    }
                }
            } finally {
                runCatching { source.close() }
            }
        }.also { it.start() }

        // ASW4B — LiveWindowDecoder de produção: lê a janela do buffer (com pad
        // digital) e chama a rota ESCOLHIDA (ORT ou whisper.cpp) devolvendo o
        // DecodeOut do contrato (palavras + segmentos com tempo).
        //
        // ASW5B §2.4 — a falha do decode NÃO pode virar "janela vazia aplicada":
        // o decoder publica aqui o FATO da falha (tipo de exceção, fase, rota) e
        // o laço o entrega a `onPassFailed`/`failDrain`, que decidem recuperação
        // (retenta a janela) ou perda. Antes, `Failed` devolvia `LiveWindowDecode()`
        // e a passada avançava a agenda como se o áudio tivesse sido processado —
        // o trecho sumia E a sessão terminava em `ERROR` (ASW5 §1.4).
        val chunkIndexSeq = java.util.concurrent.atomic.AtomicInteger(0)
        val falhaDecode = java.util.concurrent.atomic.AtomicReference<LiveDecodeFailure?>(null)
        val preemptado = java.util.concurrent.atomic.AtomicBoolean(false)
        val rotaDecode = if (ortDecode != null) "ORT" else "cpp"
        val decodificador = LiveWindowDecoder { wsSample, weSample, _level, padSamples ->
            falhaDecode.set(null)
            preemptado.set(false)
            // ASW5E §2.2 — a leitura carrega pedido/entregue/origem/alinhamento;
            // janela parcial ou vazia NÃO vai ao motor: sem retenção honesta, o
            // ORT recebia menos bytes e o erro virava "PCM16 mono incompleto".
            val leitura = sessao.readWindowPcmDetailed(wsSample, weSample, padSamples)
            val pcmBytes = leitura.bytes
            if (!br.gov.sp.pcsp.launcher.livestream.LivePcmWindowGate.usable(leitura)) {
                val msg = br.gov.sp.pcsp.launcher.livestream.LivePcmWindowGate.failureMessage(leitura)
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
                return@LiveWindowDecoder LiveWindowDecode(pcmRead = leitura)
            }
            val result: LiveChunkResult = if (ortDecode != null) {
                val cancelar = {
                    val p = sessao.isStopRequested() &&
                        (liveStopFoiCancelamento || sessao.shouldPreempt(clock()))
                    // Preempção cooperativa (orçamento de 250 ms do clique estourado).
                    if (p && !liveStopFoiCancelamento) preemptado.set(true)
                    p
                }
                runCatching { ortDecode(pcmBytes, cancelar) }
                    .getOrElse { t ->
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
                        LiveChunkResult.Failed(t.message ?: "erro no ORT")
                    }
            } else {
                cppWindowDecode(pcmBytes, wsSample, weSample) { false }
            }
            when (result) {
                is LiveChunkResult.Success -> {
                    val words = result.text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                    LiveWindowDecode(
                        words = words,
                        segments = result.segments.map {
                            SegmentTime(it.text, it.t0Ms.toDouble(), it.t1Ms.toDouble())
                        },
                        wordTimes = emptyList(),
                        telemetry = result.telemetry,
                        pcmRead = leitura,
                    )
                }
                is LiveChunkResult.NoSpeech -> LiveWindowDecode(
                    telemetry = result.telemetry, pcmRead = leitura,
                )
                is LiveChunkResult.Cancelled -> {
                    if (!preemptado.get()) {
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
                    LiveWindowDecode(pcmRead = leitura)
                }
                is LiveChunkResult.Failed -> {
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
                    LiveWindowDecode(pcmRead = leitura)
                }
            }
        }

        /** ASW5B §2.4/§2.7 — a falha vai para o recibo e para o log do laboratório. */
        fun registrarFalha(f: LiveDecodeFailure) {
            liveEvent(
                "live_stream_decode_failure",
                sessionGeneration,
                fields = f.toJson().toString()
            )
        }

        /** ASW5B §2.7 — recibo por passada (texto bruto, segmentos, janela, custo, cadência). */
        fun registrarReciboPassada(trace: LiveStreamTrace) {
            liveEvent(
                "live_stream_pass_receipt",
                sessionGeneration,
                trace.passIndex,
                fields = trace.toJson().toString()
            )
        }

        /** ASW5B §2.4 — log de falhas como JSON (vai no recibo do terminal). */
        fun falhasJson(s: LiveStreamSession): String =
            s.decodeFailures().joinToString(",", "[", "]") { it.toJson().toString() }

        var eofDrained = false
        var previewBlocksStopped = false
        var previewBlocksEndSample = 0L
        val previewBlocksOpenFailed = previewBlocksMode && previewBlocks == null

        // ASW7A2 §2.3 — guarda de atraso (alterna bloco e prévia; limita o
        // turno em rota forçada) e métricas para o recibo.
        val previewLagGuard = PreviewBlockLagGuard()
        var previewBlocksEngine: br.gov.sp.pcsp.launcher.livestream.PreviewBlockOpenPreview? = null

        var previewOrchestrator: br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator? = null
        try {
            if (previewBlocks != null) {
                val pb = previewBlocks
                val blockEngine = object : br.gov.sp.pcsp.launcher.livestream.PreviewBlockEngine {
                    override fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode {
                        val rec = record
                        val from = rec.decodedUntilSample
                        val upTo = rec.inFlightEndSample.takeIf { it > from && it <= rec.weSample } ?: rec.weSample
                        val pad = if (upTo == rec.weSample) rec.padSamples else 0L
                        return if (ortBlockDecode != null) {
                            decodeBlockOrt(sessao, rec, ortBlockDecode, from, upTo, pad)
                        } else {
                            decodeBlockViaCpp(sessao, rec, liveSettings, sessionGeneration, tokenReserva, from, upTo, pad)
                        }
                    }

                    override fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode {
                        val rec = record
                        val from = rec.decodedUntilSample
                        val to = rec.inFlightEndSample.takeIf { it > from && it <= rec.weSample } ?: rec.weSample
                        val pad = if (to == rec.weSample) rec.padSamples else 0L
                        val t0 = clock()
                        val pcm = pb.readSessionAudioPcm(from, to, pad)
                        return when {
                            pcm == null -> PreviewBlockDecode(
                                PreviewBlockDecodeKind.IO_FAILED,
                                error = "PCM da sessão indisponível [$from,$to)",
                                route = "wav-sessao",
                            )
                            ortBlockDecode != null -> decodeOrtPcm(pcm, ortBlockDecode, t0, "ORT/sessao-wav")
                            else -> decodeCppPcm(pcm, rec.index, liveSettings, sessionGeneration, tokenReserva, t0)
                        }
                    }
                }
                // ASW7E3 §2.1 — prévia própria do Streaming emulado: janela do
                // bloco aberto, sem confirmação; captura/leitura/Parar/governador
                // continuam no LiveStreamSession abaixo.
                val previewEngine = br.gov.sp.pcsp.launcher.livestream.PreviewBlockOpenPreview(
                    session = pb,
                    capture = sessao,
                    cadenceStepMs = { sessao.previewStepMs() },
                    clockMs = { clock() },
                )
                previewBlocksEngine = previewEngine
                val hooks = object : br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator.Hooks() {
                    override fun onPreviewRequested(plan: LivePassPlan) {
                        liveEvent(
                            "live_stream_pass_request",
                            sessionGeneration,
                            plan.passIndex,
                            fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                "\"reason\":\"${plan.reason.name}\",\"scheduled_ms\":${plan.scheduledMs}," +
                                "\"pad_samples\":${plan.padSamples}"
                        )
                    }

                    override fun onPreviewFailure(failure: LiveDecodeFailure) {
                        registrarFalha(failure)
                    }

                    override fun onPreviewTrace(trace: LiveStreamTrace) {
                        registrarReciboPassada(trace)
                    }

                    override fun onPreviewOutcome(
                        plan: LivePassPlan,
                        outcome: br.gov.sp.pcsp.launcher.livestream.LivePassOutcome?,
                    ) {
                        if (outcome?.applied == true) {
                            liveDecodeWindowsCount += 1
                            liveEvent(
                                "live_stream_pass",
                                sessionGeneration,
                                plan.passIndex,
                                fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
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
                            // ASW7E3 §2.1 — passada ruim manteve a hipótese anterior e
                            // fica registrada no recibo (não apaga a tela).
                            liveEvent(
                                "live_preview_pass_ruim",
                                sessionGeneration,
                                plan.passIndex,
                                fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                    "\"reason\":\"${plan.reason.name}\"," +
                                    "\"motivo\":\"${jsonEscape(outcome.previewReason ?: "")}\"," +
                                    "\"hipotese_chars\":${outcome.previewHypothesis.length}"
                            )
                        }
                    }

                    override fun onBlockStart(rec: PreviewBlockRecord, from: Long, upTo: Long, estimateMs: Double) {
                        livePreviewBlocksInFlightEstimateMs = estimateMs
                        livePreviewBlocksInFlightStartedAtMs = clock()
                    }

                    override fun onBlockEnd() {
                        livePreviewBlocksInFlightStartedAtMs = 0L
                        livePreviewBlocksInFlightEstimateMs = 0.0
                    }

                    override fun onBlockDecoded(
                        rec: PreviewBlockRecord,
                        from: Long,
                        upTo: Long,
                        decode: PreviewBlockDecode,
                        after: PreviewBlockRecord,
                        gate: PreviewBlockGateOutcome?,
                        wallMs: Long,
                    ) {
                        val gateLabel = when (gate) {
                            is PreviewBlockGateOutcome.Speech -> "Speech"
                            is PreviewBlockGateOutcome.NoSpeech -> "NoSpeech"
                            is PreviewBlockGateOutcome.Failure -> "Failure"
                            null -> "-"
                        }
                        liveEvent(
                            "live_preview_block",
                            sessionGeneration,
                            rec.index,
                            fields = "\"ws\":${from / 16},\"we\":${upTo / 16}," +
                                "\"bloco_ws\":${rec.wsSample / 16},\"bloco_we\":${rec.weSample / 16}," +
                                "\"fatiado\":${upTo < rec.weSample}," +
                                "\"close\":\"${rec.close.name}\",\"state\":\"${after.state.name}\"," +
                                "\"attempts\":${after.attempts},\"decode_s\":${after.decodeS}," +
                                "\"wall_ms\":$wallMs,\"route\":\"${decode.route ?: "-"}\"," +
                                "\"gate\":\"$gateLabel\"," +
                                "\"loop_abortado\":${after.loopAborted},\"truncado\":${after.truncado}," +
                                "\"error\":\"${jsonEscape(after.error ?: "")}\""
                        )
                    }

                    override fun onConclusionBlockDecoded(
                        rec: PreviewBlockRecord,
                        from: Long,
                        to: Long,
                        decode: PreviewBlockDecode,
                        after: PreviewBlockRecord,
                        wallMs: Long,
                    ) {
                        liveEvent(
                            "live_preview_block_conclusao",
                            sessionGeneration,
                            rec.index,
                            fields = "\"ws\":${from / 16},\"we\":${to / 16}," +
                                "\"state\":\"${after.state.name}\",\"decode_s\":${after.decodeS}," +
                                "\"route\":\"${decode.route ?: "-"}\"," +
                                "\"error\":\"${jsonEscape(after.error ?: "")}\""
                        )
                    }

                    override fun onPublishBlocksText() {
                        publishPreviewBlocksText(sessionGeneration, pb, previewEngine)
                    }

                    override fun onPublishConclusionText() {
                        publishPreviewBlocksConclusion(sessionGeneration, pb, previewEngine)
                    }
                }
                val orchestrator = br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator(
                    session = pb,
                    preview = previewEngine,
                    blockEngine = blockEngine,
                    previewDecoder = { plan, _ ->
                        val decode = decodificador.decode(plan.wsSample, plan.weSample, plan.level, plan.padSamples)
                        val falha = falhaDecode.getAndSet(null)
                        val preempt = preemptado.getAndSet(false)
                        br.gov.sp.pcsp.launcher.livestream.PreviewPassDecode(
                            decode = decode,
                            failure = falha,
                            preempted = preempt,
                        )
                    },
                    clockMs = { clock() },
                    hooks = hooks,
                    sourceEof = { sourceEof.get() },
                    sourceFailed = { sourceFailed.get() },
                    isUserCancelled = { liveStopFoiCancelamento },
                    isScreenExit = { screenExited() },
                    stopEndSample = { livePreviewBlocksStopEndSample.takeIf { it >= 0L } },
                    stopRemainingMs = { livePreviewBlocksStopRemainingMs },
                    startupError = blockDecoderError,
                    lagGuard = previewLagGuard,
                )
                previewOrchestrator = orchestrator
                orchestrator.runLoop()
                previewBlocksStopped = orchestrator.stopped
                previewBlocksEndSample = orchestrator.endSample
            } else if (previewBlocksMode && previewBlocksOpenFailed) {
                // O modo foi pedido mas a sessão de blocos não abriu: sem fallback
                // silencioso para a prévia antiga; terminal honesto/erro.
                previewBlocksStopped = true
                previewBlocksEndSample = sessao.capturedSamples()
                sessao.cancel()
            } else {
                // Modo desmarcado: o caminho ao vivo anterior permanece o mesmo.
                while (!sessao.isFinalized()) {
                    if (sourceFailed.get() && !sessao.isStopRequested()) {
                        sessao.noteSourceFailure()
                        sessao.requestStop(clock())
                    }
                    val plan = sessao.onTick()
                    if (plan != null) {
                        // ASW5 — início da passada (antes do decode).
                        liveEvent(
                            "live_stream_pass_request",
                            sessionGeneration,
                            plan.passIndex,
                            fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
                                "\"reason\":\"${plan.reason.name}\",\"scheduled_ms\":${plan.scheduledMs}," +
                                "\"pad_samples\":${plan.padSamples}"
                        )
                        val tracesAntes = sessao.traces.size
                        val decodeStart = clock()
                        val decode = decodificador.decode(plan.wsSample, plan.weSample, plan.level, plan.padSamples)
                        val falha = falhaDecode.getAndSet(null)
                        val outcome = if (falha != null) {
                            registrarFalha(falha)
                            sessao.onPassFailed(plan, falha)
                        } else {
                            sessao.onPassCompleted(
                                plan, decode,
                                preempted = preemptado.getAndSet(false),
                                decodeStartedAtMs = decodeStart,
                            )
                        }
                        for (i in tracesAntes until sessao.traces.size) registrarReciboPassada(sessao.traces[i])
                        if (outcome?.applied == true) {
                            liveDecodeWindowsCount += 1
                            publishLiveStreamText(sessionGeneration, sessao)
                            liveEvent(
                                "live_stream_pass",
                                sessionGeneration,
                                plan.passIndex,
                                fields = "\"ws\":${plan.wsSample / 16},\"we\":${plan.weSample / 16}," +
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
                        // ASW5I — um clique em Parar durante o dreno preempta o dreno:
                        // o bloco em voo conclui, e o laço externo agenda a FINAL_STOP.
                        while (guard++ < 2000 && !sessao.isStopRequested()) {
                            val dp = sessao.nextDrainPlan() ?: break
                            val tracesAntes = sessao.traces.size
                            val decodeStart = clock()
                            val decode = decodificador.decode(dp.wsSample, dp.weSample, dp.level, dp.padSamples)
                            val falha = falhaDecode.getAndSet(null)
                            if (falha != null) {
                                registrarFalha(falha)
                                sessao.failDrain(dp, falha)
                            } else {
                                sessao.completeDrain(dp, decode, decodeStartedAtMs = decodeStart)
                            }
                            for (i in tracesAntes until sessao.traces.size) registrarReciboPassada(sessao.traces[i])
                            publishLiveStreamText(sessionGeneration, sessao)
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
            runCatching { captureThread.join(1500) }
        }

        try {
        val receipt = sessao.finalize()
        val terminalPrevioContrato = sessao.terminalOrNull() ?: JobTerminalState.ERROR
        val terminal: JobTerminalState
        val textoFinal: String
        val previewBlocksConclusaoPendente: Boolean
        if (previewBlocks != null) {
            // ASW7A §2.6 + ASW7A2 §2.4 — o terminal e o texto do modo prévia são
            // os da TRILHA FINAL (blocos); o contrato ASW-LA2 é só a prévia
            // visual e não exporta nada. Cancelamento explícito vence.
            if (!previewBlocksStopped) previewBlocks.markCancelled()
            if (previewBlocksEndSample <= 0L) previewBlocksEndSample = sessao.capturedSamples()
            // ASW7E §2.1 — a sessão (áudio + thread da porta) fica viva durante a
            // conclusão (T2): blocos `CONCLUDING` ainda esperam a porta. O close
            // é no finally, depois do `preview_final_completo`.
            val end = previewBlocksEndSample
            terminal = previewBlocks.terminal(end)
            textoFinal = previewBlocks.exportText(end)
            previewBlocksConclusaoPendente = previewBlocks.conclusionPending()
            finalText = textoFinal
            if (previewBlocksConclusaoPendente) {
                // T1 com pendências/fatias: texto final marcado + prévia
                // restante + aviso "texto final em conclusão".
                previewBlocksEngine?.let {
                    publishPreviewBlocksConclusion(sessionGeneration, previewBlocks, it)
                }
            } else {
                publishPreviewBlocksTerminal(sessionGeneration, textoFinal)
            }
        } else {
            terminal = terminalPrevioContrato
            textoFinal = if (terminal == JobTerminalState.CANCELLED) sessao.committedText() else sessao.finalText()
            previewBlocksConclusaoPendente = false
            finalText = textoFinal
            publishLiveStreamText(sessionGeneration, sessao)
        }
        if (liveAttemptKey != null && textoFinal.isNotBlank()) {
            runCatching { TranscriptionJobResults.ledger.appendSegment(liveAttemptKey, textoFinal) }
        }
        val statusNativo = when (terminal) {
            JobTerminalState.SUCCESS, JobTerminalState.PARTIAL, JobTerminalState.NO_SPEECH -> "ok"
            JobTerminalState.CANCELLED -> "cancelled"
            JobTerminalState.ERROR -> "error"
        }
        val publicado = runCatching {
            TranscriptionJobResults.ledger.publishJob(liveJobId, sessionGeneration, terminal, statusNativo)
        }.getOrNull()
        val statusResumo = when (terminal) {
            JobTerminalState.SUCCESS -> WhisperResumoStatus.CONCLUIDO
            JobTerminalState.PARTIAL, JobTerminalState.NO_SPEECH -> WhisperResumoStatus.PARCIAL
            JobTerminalState.CANCELLED -> WhisperResumoStatus.CANCELADO
            JobTerminalState.ERROR -> WhisperResumoStatus.ERRO
        }
        val capturaMs = sessao.capturedSamples() * 1000L / 16_000L
        mostrarResumo(
            modelo = liveSettings.modelLabel,
            backendLabel = liveSettings.backendLabel,
            hardwareEfetivo = hardwareEfetivoLiveParaCartao(liveSettings.backendLabel, "stop_contrato"),
            concluidos = if (terminal == JobTerminalState.SUCCESS) 1 else 0,
            total = 1,
            duracaoMs = capturaMs.takeIf { it > 0L },
            tempoMs = null,
            statusResumo = statusResumo,
            streaming = true,
            geracao = sessionGeneration,
        )
        liveResumoPublicado = true
        liveRecusaTextoFinal = if (previewBlocks != null) {
            "Streaming emulado — terminal ${terminal.wire} (trilha final em blocos)"
        } else {
            "Ao vivo — terminal ${terminal.wire} (contrato ASW4B)"
        }
        if (previewBlocks != null) {
            val pb = previewBlocks
            val t1Ms = if (livePreviewBlocksStopClickAtMs > 0L) {
                clock() - livePreviewBlocksStopClickAtMs
            } else 0L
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
            // ASW7D2 §3.1 — falha do detector nunca descarta fala: o recibo
            // declara a contagem, os trechos (ms) e os motivos; cada trecho já
            // conta como fala e foi decodificado.
            val detectorJson = PreviewDetectorReceipt.fields(pb.detectorFailures())
            // ASW7E §2.1 — tempo/resultado da porta por bloco (bancada e P8).
            val gateJson = pb.gateInfos().joinToString(",", "[", "]") { g ->
                "{" +
                    "\"ws\":${g.wsSample / 16L},\"we\":${g.weSample / 16L}," +
                    "\"outcome\":\"${g.outcome}\",\"ms\":${g.elapsedS * 1000.0}," +
                    "\"reason\":\"${jsonEscape(g.reason ?: "")}\"}"
            }
            // ASW7E3 §2.2 — fecha o encolhimento aberto e publica a medida certa:
            // só mudança de texto visível, intervalo em relógio e em FALA.
            pb.agenda.finishScreen()
            val previaInfos = previewBlocksEngine?.passInfos().orEmpty()
            val previaInfosJson = previaInfos.joinToString(",", "[", "]") { p ->
                "{" +
                    "\"pass\":${p.pass},\"ws\":${p.wsSample / 16},\"we\":${p.weSample / 16}," +
                    "\"bloco_ws\":${p.blockStartSample / 16},\"aceita\":${p.accepted}," +
                    "\"motivo\":\"${jsonEscape(p.reason)}\",\"text_chars\":${p.textChars}," +
                    "\"hipotese_chars\":${p.hypothesisChars},\"decode_s\":${p.decodeS}}"
            }
            val previaAceitas = previaInfos.count { it.accepted }
            // ASW7E4 §2.1 — sonda Silero do bloco aberto: pedidos, tempo de cada
            // um, timeout, confirmação por bloco e passadas barradas pela trava.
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
            liveEvent(
                "live_preview_blocks_terminal",
                sessionGeneration,
                fields = "\"terminal\":\"${terminal.wire}\",\"regra_fala\":\"${pb.rule.name}\"," +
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
                    "\"previa_passadas_evitadas\":${previewBlocksEngine?.avoidedPassCount() ?: 0}," +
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
        // ASW5 — telemetria do recibo por passada (cadência/térmica/Parar).
        // O evento é aditivo: não muda decisão, texto, terminal nem UI.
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
        // ASW7D2 §3.1 — falhas do detector também no recibo do contrato ao vivo
        // (cada trecho contou como fala e foi decodificado; vazio sem o modo).
        val detectorTerminalJson = PreviewDetectorReceipt.fields(
            previewBlocks?.detectorFailures() ?: emptyList()
        )
        liveEvent(
            "live_stream_terminal",
            sessionGeneration,
            fields = "\"terminal\":\"${terminal.wire}\",\"terminal_count\":${receipt.terminalCount}," +
                "$detectorTerminalJson," +
                "\"streaming_emulado_pedido\":$streamingEmuladoPedido," +
                "\"streaming_emulado_liberado\":$streamingEmuladoLiberado," +
                "\"streaming_emulado_bloqueado_pela_rota\":$streamingEmuladoBloqueadoPelaRota," +
                "\"streaming_emulado_motivo\":\"${jsonEscape(streamingEmuladoMotivo)}\"," +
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
                "\"ledger_publicado\":${publicado != null},\"audit_vazio\":${publicado?.audit()?.isEmpty() ?: false}," +
                "\"wer_elegivel\":${publicado?.werEligible ?: false},\"chars\":${textoFinal.length}," +
                "\"cadence\":$cadenciaJson,\"reader\":\"${readerReason.get()}\"," +
                // ASW5B §2.4 — falhas de decode por tipo/fase/rota e o que restou
                // sem cobertura (a única causa honesta de ERROR por falha).
                "\"decode_failures\":${sessao.decodeFailureCount()}," +
                "\"decode_failed_samples\":${sessao.decodeFailedSamples()}," +
                "\"uncovered_samples\":${sessao.uncoveredSamples()}," +
                "\"preemptions\":${sessao.preemptionCount()}," +
                "\"decode_failure_log\":${falhasJson(sessao)}"
        )
        val summary = LiveTerminalSummary(
            cancelled = terminal == JobTerminalState.CANCELLED,
            durationMs = clock() - jobStartedAtMs,
            capturedSamples = sessao.capturedSamples(),
            processedSamples = sessao.traces.sumOf { it.weSample - it.wsSample },
            okSamples = sessao.traces.sumOf { it.weSample - it.wsSample },
            silenceSamples = 0L,
            failedSamples = if (sessao.decodeFailureCount() > 0) 1L else 0L,
            cancelledSamples = 0L,
            lostSamples = sessao.buffer.lostSamples() + sessao.uncoveredSamples(),
            lateLostSamples = 0L,
            oddBytesDropped = 0L,
            sourceFailure = if (sessao.isSourceFailed()) "falha na fonte" else null,
            storageFailure = null,
            sourceStalled = false,
            readerReason = readerReason.get() ?: "",
            uniqueSamples = 0L,
            contextualSamples = 0L,
            successChunks = sessao.traces.size,
            noSpeechChunks = 0,
            failedChunks = sessao.decodeFailureCount(),
            cancelledChunks = 0,
            digitalZeroSkippedChunks = 0,
            lastError = null,
            effective = liveSettings.describe(),
            listenerErrors = 0,
            identity = terminalEmitter.identity.shortForm,
            silenceSkippedSamples = 0L,
            planSummary = "buffer rolante ASW4B (${sessao.traces.size} passadas)",
        )
        val outcome = when (terminal) {
            JobTerminalState.SUCCESS -> LiveJobOutcome.SUCCESS
            JobTerminalState.PARTIAL -> LiveJobOutcome.PARTIAL
            JobTerminalState.NO_SPEECH -> LiveJobOutcome.NO_SPEECH
            JobTerminalState.CANCELLED -> LiveJobOutcome.CANCELLED
            JobTerminalState.ERROR -> LiveJobOutcome.ERROR
        }
        terminalEmitter.emit(
            outcome = outcome,
            reason = "terminal do contrato: ${terminal.wire}",
            phase = LiveJobPhase.TEARDOWN,
            durationMs = clock() - jobStartedAtMs,
            decodeWindows = sessao.traces.size,
            decodeWallMs = 0L,
            summary = summary,
            extraFields = "\"terminal_contrato\":\"${terminal.wire}\",\"coverage_gaps\":${receipt.coverageGap}," +
                "\"rota\":\"${if (ortDecode != null) "ORT" else "cpp"}\"",
        )
        // Retrato: T1 no mesmo ponto em que o controlador novo emite o T1.
        onT1Terminal?.invoke(terminal, textoFinal, previewBlocksConclusaoPendente)
        if (previewBlocks == null) onT2Terminal?.invoke(terminal, textoFinal)
        // ASW7A2 §2.4 — conclusão depois do terminal (T2): pendentes e fatias
        // marcadas são decodificados do WAV da sessão, substituindo as marcas
        // no texto final; evento ÚNICO `preview_final_completo` com o terminal
        // real. Cancelamento/saída da tela/erro interrompem com terminal honesto.
        if (previewBlocks != null) {
            val pb = previewBlocks
            val end = previewBlocksEndSample
            var concluidos = 0
            var interrupcao: String? = null
            var conclusaoErro: String? = null
            if (pb.conclusionPending()) {
                val conclusion = previewOrchestrator?.runConclusion()
                    ?: br.gov.sp.pcsp.launcher.livestream.PreviewBlockOrchestrator.ConclusionResult(
                        0, null, null,
                    )
                concluidos = conclusion.decodes
                interrupcao = conclusion.interruption
                conclusaoErro = conclusion.error
            }
            if (pb.conclusionPending()) {
                val motivo = interrupcao ?: conclusaoErro ?: "conclusão interrompida"
                pb.abortConclusion(motivo, cancelled = interrupcao != null || conclusaoErro == null)
            }
            val terminalReal = pb.terminal(end)
            val textoReal = pb.exportText(end)
            finalText = textoReal
            val t2Ms = if (livePreviewBlocksStopClickAtMs > 0L) {
                clock() - livePreviewBlocksStopClickAtMs
            } else 0L
            publishPreviewBlocksTerminal(sessionGeneration, textoReal)
            onT2Terminal?.invoke(terminalReal, textoReal)
            if (pb.track.takeFinalComplete()) {
                liveEvent(
                    "preview_final_completo",
                    sessionGeneration,
                    fields = "\"terminal_real\":\"${terminalReal.wire}\",\"texto_chars\":${textoReal.length}," +
                        "\"t2_ms\":$t2Ms,\"conclusao_decodes\":$concluidos," +
                        "\"interrompido\":\"${jsonEscape(interrupcao ?: "")}\"," +
                        "\"erro_conclusao\":\"${jsonEscape(conclusaoErro ?: "")}\"," +
                        "\"terminal_t1\":\"${terminal.wire}\",\"conclusao_pendente_t1\":$previewBlocksConclusaoPendente"
                )
            }
        }
        } finally {
            runCatching { previewBlocks?.close() }
            liveStreamSessionGate.release()
        }
    }

    fun decodeBlockOrt(
        sessao: LiveStreamSession,
        block: PreviewBlockRecord,
        decoder: (ByteArray, () -> Boolean) -> LiveChunkResult,
        fromSample: Long = block.decodedUntilSample,
        toSample: Long = block.inFlightEndSample.takeIf { it > fromSample && it <= block.weSample }
            ?: block.weSample,
        padSamples: Long = if (toSample == block.weSample) block.padSamples else 0L,
    ): PreviewBlockDecode {
        val t0 = clock()
        val pcm = try {
            readBlockPcm(sessao, fromSample, toSample, padSamples, block.index)
        } catch (io: java.io.IOException) {
            return PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED, error = io.message ?: io.javaClass.simpleName,
                decodeS = (clock() - t0) / 1000.0, route = "ORT/arquivo",
            )
        }
        return decodeOrtPcm(pcm, decoder, t0, "ORT/arquivo")
    }

    /** Núcleo do decode ORT de arquivo (PCM já lido). */
    fun decodeOrtPcm(
        pcm: ByteArray,
        decoder: (ByteArray, () -> Boolean) -> LiveChunkResult,
        t0: Long,
        route: String,
    ): PreviewBlockDecode {
        return try {
            when (val r = decoder(pcm) { false }) {
                is LiveChunkResult.Success -> {
                    val s = (clock() - t0) / 1000.0
                    if (r.text.isBlank()) {
                        PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, decodeS = s, route = route)
                    } else {
                        PreviewBlockDecode(
                            PreviewBlockDecodeKind.SUCCESS, r.text.trim(),
                            loopAborted = r.telemetry?.loopAbortado ?: false,
                            truncated = r.telemetry?.truncado ?: false,
                            decodeS = s, route = route,
                        )
                    }
                }
                is LiveChunkResult.NoSpeech -> PreviewBlockDecode(
                    PreviewBlockDecodeKind.NO_SPEECH,
                    decodeS = (clock() - t0) / 1000.0, route = route,
                )
                is LiveChunkResult.Failed -> PreviewBlockDecode(
                    PreviewBlockDecodeKind.FAILED, error = r.reason,
                    decodeS = (clock() - t0) / 1000.0, route = route,
                )
                is LiveChunkResult.Cancelled -> PreviewBlockDecode(
                    PreviewBlockDecodeKind.CANCELLED, error = r.reason,
                    decodeS = (clock() - t0) / 1000.0, route = route,
                )
            }
        } catch (io: java.io.IOException) {
            PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED, error = io.message ?: io.javaClass.simpleName,
                decodeS = (clock() - t0) / 1000.0, route = route,
            )
        } catch (t: Throwable) {
            PreviewBlockDecode(
                PreviewBlockDecodeKind.FAILED, error = "${t.javaClass.simpleName}: ${t.message}",
                decodeS = (clock() - t0) / 1000.0, route = route,
            )
        }
    }

    /**
     * ASW7A §2.3 + ASW7A2 §2.3 — decode de UM bloco/fatia pelo whisper.cpp:
     * equivalente de arquivo declarado = `WhisperSessionController
     * .transcribeAndStatus` sobre o WAV do bloco, com o MESMO modelo/backend/
     * flash-attention/parâmetros da sessão. Sem fallback de rota.
     */
    fun decodeBlockViaCpp(
        sessao: LiveStreamSession,
        block: PreviewBlockRecord,
        liveSettings: LiveJobSettings,
        generation: Long,
        tokenReserva: Long,
        fromSample: Long = block.decodedUntilSample,
        toSample: Long = block.inFlightEndSample.takeIf { it > fromSample && it <= block.weSample }
            ?: block.weSample,
        padSamples: Long = if (toSample == block.weSample) block.padSamples else 0L,
    ): PreviewBlockDecode {
        val t0 = clock()
        val pcm = try {
            readBlockPcm(sessao, fromSample, toSample, padSamples, block.index)
        } catch (io: java.io.IOException) {
            return PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED, error = io.message ?: io.javaClass.simpleName,
                decodeS = (clock() - t0) / 1000.0, route = "cpp/arquivo",
            )
        }
        return decodeCppPcm(pcm, block.index, liveSettings, generation, tokenReserva, t0)
    }

    /** Núcleo do decode whisper.cpp de arquivo (PCM já lido). */
    fun decodeCppPcm(
        pcm: ByteArray,
        blockIndex: Int,
        liveSettings: LiveJobSettings,
        generation: Long,
        tokenReserva: Long,
        t0: Long,
    ): PreviewBlockDecode = cppBlockDecode(pcm, blockIndex, t0)
    /** ASW7A2 §2.3 — PCM exato da fatia `[from, to)` + pad só quando fecha em `we`. */
    fun readBlockPcm(
        sessao: LiveStreamSession,
        fromSample: Long,
        toSample: Long,
        padSamples: Long,
        blockIndex: Int = -1,
    ): ByteArray {
        // ASW7D §4.2 — seam de falha de I/O SÓ do bloco (lab): a falha é
        // injetada antes de ler o buffer/spool da fonte, que fica intacto.
        if (blockIndex >= 0 && blockReadFailure(blockIndex)) {
            throw java.io.IOException("falha de I/O injetada no bloco $blockIndex (lab)")
        }
        val leitura = sessao.readWindowPcmDetailed(fromSample, toSample, padSamples)
        if (!br.gov.sp.pcsp.launcher.livestream.LivePcmWindowGate.usable(leitura)) {
            throw java.io.IOException(
                "PCM do bloco indisponível: " +
                    br.gov.sp.pcsp.launcher.livestream.LivePcmWindowGate.failureMessage(leitura)
            )
        }
        return leitura.bytes
    }
}
