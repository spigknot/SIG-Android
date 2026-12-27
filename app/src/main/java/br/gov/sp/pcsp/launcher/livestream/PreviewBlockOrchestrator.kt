package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import br.gov.sp.pcsp.launcher.PreviewBlockSession

/**
 * ASW7E2 §3.2 + ASW7E3 §2.1 — visão PURA do motor de prévia usada pela
 * orquestração de blocos. No Streaming emulado o motor é o
 * [PreviewBlockOpenPreview] (prévia do bloco aberto); nos testes entra um motor
 * simulado. Nenhum tipo Android entra aqui.
 */
interface PreviewBlockPreviewEngine {
    fun isFinalized(): Boolean
    fun isStopRequested(): Boolean
    fun isFinalApplied(): Boolean
    fun isCancelled(): Boolean
    fun capturedSamples(): Long
    fun onTick(): LivePassPlan?
    fun traces(): List<LiveStreamTrace>
    fun onPassCompleted(
        plan: LivePassPlan,
        decode: LiveWindowDecode,
        preempted: Boolean,
        decodeStartedAtMs: Long?,
    ): LivePassOutcome?
    fun onPassFailed(plan: LivePassPlan, failure: LiveDecodeFailure): LivePassOutcome?
    fun requestStop(atMs: Long)
    fun noteSourceFailure()
    fun cancel()
    fun readWindowPcmDetailed(wsSample: Long, weSample: Long, padSamples: Long): LivePcmWindowRead
}

/**
 * ASW7E2 §3.2 — motores de bloco (o decode de um turno na fonte corrente do
 * laço e o decode da conclusão no WAV da sessão). O orquestrador cuida da
 * agenda, do fim do áudio, do Parar e da conclusão; a Activity só chama o motor.
 */
interface PreviewBlockEngine {
    fun decodeLiveBlock(record: PreviewBlockRecord): PreviewBlockDecode
    fun decodeStoredBlock(record: PreviewBlockRecord): PreviewBlockDecode
}

/** Resultado de uma passada de prévia entregue pelo chamador. */
data class PreviewPassDecode(
    val decode: LiveWindowDecode,
    val failure: LiveDecodeFailure? = null,
    val preempted: Boolean = false,
    /**
     * INT-4A §2.3 — a passada foi pulada pelo chamador (bloco fechado esperando
     * ou Parar) sem decodificar nada; o laço precisa pausar como no ócio.
     */
    val skipped: Boolean = false,
)

/**
 * ASW7E2 §3.2 — laço de orquestração PURO do modo "Streaming emulado" no
 * caminho de blocos:
 *
 * - escolhe entre bloco fechado e prévia (com a [PreviewBlockLagGuard]);
 * - no Parar, fecha o bloco aberto, decodifica a cauda (T1) com a porta em
 *   paralelo e espera a porta por no máximo [stopGateTimeoutMs];
 * - no EOF, fecha o último bloco e decodifica os pendentes;
 * - na conclusão (T2), decodifica os abertos/`CONCLUDING` do WAV da sessão,
 *   esperando a porta por no máximo [conclusionGateTimeoutMs] no total.
 *
 * Toda aquisição da [PreviewBlockAgenda] é liberada em `finally`; a exceção do
 * decodificador vira `IO_FAILED` (uma retentativa, como a regra de I/O) e
 * nunca deixa a agenda presa. Cancelamento/saída da tela são consultados em
 * qualquer ponto e em cada espera de porta.
 */
class PreviewBlockOrchestrator(
    private val session: PreviewBlockSession,
    private val preview: PreviewBlockPreviewEngine,
    private val blockEngine: PreviewBlockEngine,
    private val previewDecoder: (LivePassPlan, Long) -> PreviewPassDecode,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val hooks: Hooks = Hooks(),
    private val sourceEof: () -> Boolean = { false },
    private val sourceFailed: () -> Boolean = { false },
    private val isUserCancelled: () -> Boolean = { false },
    private val isScreenExit: () -> Boolean = { false },
    private val stopEndSample: () -> Long? = { null },
    private val stopRemainingMs: () -> Double = { 0.0 },
    private val startupError: String? = null,
    /**
     * INT-3A §2.1 — variante C ("emulado sem prévia"): nenhuma passada de
     * prévia é agendada; só blocos fechados viram texto. Default = comportamento
     * anterior (prévia ligada). Não altera a admissão nem os contratos.
     */
    private val previewEnabled: Boolean = true,
    /**
     * INT-3A §2.1 — variante B ("emulado com prévia"): a prévia só roda quando
     * não há bloco fechado esperando (nem bloco na fila nem aguardando a porta
     * de fala); bloco inteiro em um turno (`maxTurnSamples=Long.MAX_VALUE`).
     */
    private val previewOnlyWhenIdle: Boolean = false,
    private val stopGateTimeoutMs: Long = PreviewBlockSession.STOP_GATE_TIMEOUT_MS,
    private val conclusionGateTimeoutMs: Long = PreviewBlockSession.CONCLUSION_GATE_TIMEOUT_MS,
    private val idleSleepMs: Long = 50L,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    /** Contadores de atraso compartilhados com o recibo do terminal. */
    val lagGuard: PreviewBlockLagGuard = PreviewBlockLagGuard(),
    /**
     * INT-6C §3 — política candidata **E**: barra a prévia cara quando o
     * orçamento de tempo até o próximo corte não a comporta. Default = D.
     */
    private val previewAdmissionGuard: Boolean = false,
) {

    /** `true` quando o Parar/EOF/erro fechou a trilha de blocos. */
    var stopped: Boolean = false
        private set

    /** Fim lógico usado no terminal (Parar/EOF); 0 = usar capturado. */
    var endSample: Long = 0L
        private set

    /** `true` depois que o EOF fechou a trilha e o dreno rodou. */
    var eofDrained: Boolean = false
        private set

    /** Callbacks de UI/eventos; a regra não conhece tela, log nem evento. */
    open class Hooks {
        open fun onPreviewRequested(plan: LivePassPlan) {}
        open fun onPreviewFailure(failure: LiveDecodeFailure) {}
        open fun onPreviewTrace(trace: LiveStreamTrace) {}
        open fun onPreviewOutcome(plan: LivePassPlan, outcome: LivePassOutcome?) {}
        open fun onBlockStart(rec: PreviewBlockRecord, from: Long, upTo: Long, estimateMs: Double) {}
        open fun onBlockEnd() {}
        open fun onBlockDecoded(
            rec: PreviewBlockRecord,
            from: Long,
            upTo: Long,
            decode: PreviewBlockDecode,
            after: PreviewBlockRecord,
            gate: PreviewBlockGateOutcome?,
            wallMs: Long,
        ) {}
        open fun onConclusionBlockDecoded(
            rec: PreviewBlockRecord,
            from: Long,
            to: Long,
            decode: PreviewBlockDecode,
            after: PreviewBlockRecord,
            wallMs: Long,
        ) {}
        open fun onPublishBlocksText() {}
        open fun onPublishConclusionText() {}
        open fun onPreviewAdmissionDenied(decision: PreviewBlockPreviewAdmission.Decision) {}
    }

    private var lastAdmissionDeniedReason: String? = null
    private var lastAdmissionDeniedAtMs: Long = Long.MIN_VALUE

    /** Decide se há folga para mais uma prévia (E); sem histórico permite (D). */
    private fun admissionDecision(): PreviewBlockPreviewAdmission.Decision {
        val openStart = session.openBlockStartSample()
        val we = session.samplesConsumed()
        val ageMs = ((we - openStart).coerceAtLeast(0L) * 1000L) / 16_000L
        val recent = session.blocksSnapshot()
            .filter {
                (it.close == PreviewBlockClose.PAUSE || it.close == PreviewBlockClose.CEILING) &&
                    (it.state == PreviewBlockState.SUCCESS || it.state == PreviewBlockState.PARTIAL)
            }
            .takeLast(PreviewBlockPreviewAdmission.HISTORY_BLOCKS)
            .map { it.durationMs }
        val tracesCosts = preview.traces()
            .takeLast(PreviewBlockPreviewAdmission.HISTORY_BLOCKS)
            .mapNotNull { if (it.decodeS > 0.0) it.decodeS * 1000.0 else null }
        val base = PreviewBlockCosts.estimateMs((we - openStart).coerceAtLeast(0L), 0L)
        val estimated = maxOf(base, tracesCosts.maxOrNull() ?: 0.0)
        return PreviewBlockPreviewAdmission.decide(ageMs, recent, estimated)
    }

    /** Resultado da conclusão (T2) para o recibo `preview_final_completo`. */
    data class ConclusionResult(
        val decodes: Int,
        val interruption: String?,
        val error: String?,
    )

    private fun abortReason(): String? = when {
        isScreenExit() -> "saída da tela"
        isUserCancelled() || session.track.isCancelled -> "cancelado pelo usuário"
        else -> null
    }

    private fun abortWait(): Boolean = abortReason() != null

    /**
     * Roda o laço principal até terminal/Parar/EOF/cancelamento/erro de
     * abertura. A finalização do `LiveStreamSession` continua com a Activity.
     */
    fun runLoop() {
        try {
            if (startupError != null) {
                session.markError(startupError)
                stopped = true
                endSample = preview.capturedSamples()
                preview.cancel()
                return
            }
            while (!preview.isFinalized()) {
                val abort = abortReason()
                if (abort != null) {
                    session.markCancelled()
                    preview.cancel()
                    stopped = true
                    endSample = preview.capturedSamples()
                    break
                }
                if (sourceFailed() && !preview.isStopRequested()) {
                    session.markError("falha na fonte")
                    preview.noteSourceFailure()
                    preview.requestStop(clockMs())
                    continue
                }
                if (preview.isStopRequested() && !stopped) {
                    stopped = true
                    val end = stopEndSample()?.takeIf { it >= 0L } ?: preview.capturedSamples()
                    completeCapture(end)
                    endSample = end
                    session.onStop(end, stopRemainingMs())
                    drainStopTail()
                    preview.cancel()
                    break
                }

                var previaDaGuarda: LivePassPlan? = null
                val decisaoAtraso = lagGuard.decide(
                    capturedSamples = preview.capturedSamples(),
                    resolvedEndSamples = session.track.resolvedAudioEndSample(),
                    unresolvedBlocks = session.unresolvedCount(),
                    admissionAvailable = true,
                )
                // INT-3A §2.1 — variante B: bloco fechado esperando (fila ou
                // porta pendente) impede a prévia; variante C nem chama o motor.
                val blocoEsperando = previewOnlyWhenIdle && session.pendingCount() > 0
                var admissaoNegada: PreviewBlockPreviewAdmission.Decision? = null
                if (previewEnabled && !blocoEsperando && previewAdmissionGuard) {
                    val admissao = admissionDecision()
                    if (!admissao.allow) {
                        admissaoNegada = admissao
                        val agora = clockMs()
                        if (admissao.reason != lastAdmissionDeniedReason ||
                            agora - lastAdmissionDeniedAtMs >= 1_000L
                        ) {
                            lastAdmissionDeniedReason = admissao.reason
                            lastAdmissionDeniedAtMs = agora
                            hooks.onPreviewAdmissionDenied(admissao)
                        }
                    } else {
                        lastAdmissionDeniedReason = null
                    }
                }
                if (previewEnabled && !blocoEsperando && admissaoNegada == null && decisaoAtraso.preferPreview) {
                    previaDaGuarda = preview.onTick()
                }
                if (previaDaGuarda == null && session.readyPendingCount() > 0) {
                    val pendingAgora = session.pendingCount()
                    if (!session.agenda.beginDecode(PreviewBlockAgenda.OWNER_BLOCK)) {
                        session.markError("dois decodes simultâneos")
                        stopped = true
                        endSample = preview.capturedSamples()
                        preview.cancel()
                        break
                    }
                    try {
                        val rec = session.nextPending(decisaoAtraso.maxTurnSamples)
                        if (rec != null) {
                            session.agenda.notePreviewSkipped(rec.index, pendingAgora)
                            val fatiado = rec.inFlightEndSample > rec.decodedUntilSample &&
                                rec.inFlightEndSample < rec.weSample
                            lagGuard.noteBlockTurn(sliced = fatiado)
                            decodeLiveBlockInFlight(rec, awaitGate = false, gateWaitMs = 0L)
                        }
                    } finally {
                        session.agenda.endDecode()
                    }
                    hooks.onPublishBlocksText()
                    continue
                }

                val plan = if (!previewEnabled || blocoEsperando || admissaoNegada != null) null else
                    previaDaGuarda ?: preview.onTick()
                if (plan != null) {
                    hooks.onPreviewRequested(plan)
                    val tracesAntes = preview.traces().size
                    if (!session.agenda.beginDecode(PreviewBlockAgenda.OWNER_PREVIEW)) {
                        session.markError("dois decodes simultâneos")
                        stopped = true
                        endSample = preview.capturedSamples()
                        preview.cancel()
                        break
                    }
                    val decodeStart = clockMs()
                    val pass: PreviewPassDecode = try {
                        previewDecoder(plan, decodeStart)
                    } finally {
                        session.agenda.endDecode()
                    }
                    val outcome = if (pass.failure != null) {
                        hooks.onPreviewFailure(pass.failure)
                        preview.onPassFailed(plan, pass.failure)
                    } else {
                        preview.onPassCompleted(
                            plan,
                            pass.decode,
                            preempted = pass.preempted,
                            decodeStartedAtMs = decodeStart,
                        )
                    }
                    val traces = preview.traces()
                    for (i in tracesAntes until traces.size) hooks.onPreviewTrace(traces[i])
                    hooks.onPreviewOutcome(plan, outcome)
                    if (previaDaGuarda != null) lagGuard.notePreviewTurn()
                    hooks.onPublishBlocksText()
                    // INT-4A §2.3 — prévia pulada (bloco fechado esperando/Parar):
                    // o laço pausa como no ócio em vez de girar sem pausa.
                    if (pass.skipped && idleSleepMs > 0L) {
                        try {
                            sleeper(idleSleepMs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                    continue
                }

                if (preview.isStopRequested() && preview.isFinalApplied()) break
                if (sourceEof() && !preview.isStopRequested() && !eofDrained) {
                    eofDrained = true
                    val end = preview.capturedSamples()
                    completeCapture(end)
                    endSample = end
                    session.onEof(end)
                    drainEofBlocks()
                    stopped = true
                    preview.cancel()
                    break
                }
                if (idleSleepMs > 0L) {
                    try {
                        sleeper(idleSleepMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        } finally {
            // Garante que nenhum caminho deixe o motor ocupado.
            session.agenda.endDecode()
        }
    }

    /**
     * ASW7A2 §2.4 — T1 do Parar: decodifica só a cauda do plano mesmo com fila
     * anterior pendente; a porta do bloco aberto roda em paralelo e tem espera
     * limitada ([stopGateTimeoutMs]). Vencida, o bloco conta como fala.
     */
    fun drainStopTail() {
        var guard = 0
        while (guard++ < 10_000) {
            val abort = abortReason()
            if (abort != null) {
                session.markCancelled()
                preview.cancel()
                break
            }
            if (!session.agenda.beginDecode(PreviewBlockAgenda.OWNER_BLOCK)) {
                session.markError("dois decodes simultâneos (cauda do Parar)")
                break
            }
            try {
                val rec = session.nextStopTailPending() ?: break
                decodeLiveBlockInFlight(rec, awaitGate = true, gateWaitMs = stopGateTimeoutMs)
            } finally {
                session.agenda.endDecode()
            }
        }
        hooks.onPublishBlocksText()
    }

    /**
     * ASW7A2 §2.4 — EOF: fecha o bloco aberto e decodifica todos os `PENDING`
     * com a porta esperada por no máximo [conclusionGateTimeoutMs] no total.
     */
    fun drainEofBlocks() {
        val deadlineNs = System.nanoTime() + conclusionGateTimeoutMs.coerceAtLeast(0L) * 1_000_000L
        var guard = 0
        while (guard++ < 20_000) {
            val abort = abortReason()
            if (abort != null) {
                session.markCancelled()
                preview.cancel()
                break
            }
            if (session.pendingCount() <= 0) break
            if (!session.agenda.beginDecode(PreviewBlockAgenda.OWNER_BLOCK)) {
                session.markError("dois decodes simultâneos (fila final)")
                break
            }
            try {
                val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
                val rec = session.nextPending(
                    waitForGate = true,
                    waitTimeoutMs = remainingMs,
                    timeoutReportMs = conclusionGateTimeoutMs,
                    abort = ::abortWait,
                )
                if (rec == null) {
                    val why = abortReason()
                    if (why != null) {
                        session.markCancelled()
                        preview.cancel()
                    }
                    break
                }
                decodeLiveBlockInFlight(rec, awaitGate = false, gateWaitMs = 0L)
            } finally {
                session.agenda.endDecode()
            }
        }
        hooks.onPublishBlocksText()
    }

    /**
     * ASW7A2 §2.4 — conclusão (T2) depois do terminal: decodifica os blocos
     * abertos (`PENDING`/`CONCLUDING`) a partir do WAV da sessão, esperando a
     * porta por até [conclusionGateTimeoutMs] no total para o conjunto. As
     * mesmas regras de cancelamento/saída da tela interrompem com terminal
     * honesto; a agenda é liberada em `finally` em todo caminho.
     */
    fun runConclusion(): ConclusionResult {
        if (!session.conclusionPending()) return ConclusionResult(0, null, null)
        hooks.onPublishConclusionText()
        var concluidos = 0
        var interrupcao: String? = null
        var conclusaoErro: String? = null
        var guard = 0
        val deadlineNs = System.nanoTime() + conclusionGateTimeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (guard++ < 100_000 && session.conclusionPending()) {
            val abort = abortReason()
            if (abort != null) {
                interrupcao = abort
                break
            }
            if (!session.agenda.beginDecode(PreviewBlockAgenda.OWNER_BLOCK)) {
                conclusaoErro = "dois decodes simultâneos (conclusão)"
                break
            }
            try {
                val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
                val rec = session.nextPending(
                    waitForGate = true,
                    waitTimeoutMs = remainingMs,
                    timeoutReportMs = conclusionGateTimeoutMs,
                    abort = ::abortWait,
                )
                if (rec == null) {
                    val why = abortReason()
                    if (why != null) interrupcao = why
                    break
                }
                val from = rec.decodedUntilSample
                val to = rec.inFlightEndSample.takeIf { it > from && it <= rec.weSample } ?: rec.weSample
                val pad = if (to == rec.weSample) rec.padSamples else 0L
                hooks.onBlockStart(rec, from, to, PreviewBlockCosts.estimateMs(to - from, pad))
                val t0 = clockMs()
                var decode: PreviewBlockDecode
                try {
                    decode = blockEngine.decodeStoredBlock(rec)
                } catch (t: Throwable) {
                    decode = PreviewBlockDecode(
                        PreviewBlockDecodeKind.IO_FAILED,
                        error = "exceção no decode: ${t.javaClass.simpleName}: ${t.message ?: ""}".trim(),
                        route = "excecao",
                    )
                } finally {
                    hooks.onBlockEnd()
                }
                val gate = session.gateOutcomeNow(rec.index)
                if (gate is PreviewBlockGateOutcome.NoSpeech) {
                    decode = decode.copy(kind = PreviewBlockDecodeKind.NO_SPEECH, text = "")
                }
                val wallMs = clockMs() - t0
                session.agenda.endDecode()
                // INT-6C §2 — ausência/erro nunca é NoSpeech: bloco sem
                // confirmação de silêncio retenta UMA vez na mesma rota; se
                // continuar vazio, vira PARTIAL com o intervalo do trecho.
                val requeued = retentarSemFala(rec, decode, gate)
                val finalDecode = if (requeued == null) {
                    converterVazioSemConfirmacaoEmParcial(rec, decode, gate)
                } else decode
                val after = requeued ?: session.completeDecode(rec.index, finalDecode)
                concluidos += 1
                hooks.onConclusionBlockDecoded(rec, from, to, finalDecode, after, wallMs)
                hooks.onPublishConclusionText()
            } finally {
                session.agenda.endDecode()
            }
        }
        if (session.conclusionPending()) {
            val motivo = interrupcao ?: conclusaoErro ?: "conclusão interrompida"
            session.abortConclusion(motivo, cancelled = interrupcao != null || conclusaoErro == null)
        }
        return ConclusionResult(concluidos, interrupcao, conclusaoErro)
    }

    private fun completeCapture(endSample: Long) {
        val consumed = session.samplesConsumed()
        if (endSample > consumed) {
            val leitura = preview.readWindowPcmDetailed(consumed, endSample, 0L)
            if (LivePcmWindowGate.usable(leitura)) {
                session.onCapturePcm(leitura.bytes)
            }
        }
    }

    private fun decodeLiveBlockInFlight(
        rec: PreviewBlockRecord,
        awaitGate: Boolean,
        gateWaitMs: Long,
    ): PreviewBlockRecord {
        val from = rec.decodedUntilSample
        val upTo = rec.inFlightEndSample.takeIf { it > from && it <= rec.weSample } ?: rec.weSample
        val pad = if (upTo == rec.weSample) rec.padSamples else 0L
        // INT-6D §2 — no Parar a porta é esperada ANTES do motor, com o limite
        // que já existe: NoSpeech confirmado não decodifica; Speech, falha ou
        // tempo esgotado seguem para UMA decodificação. Cancelar/sair da tela
        // durante a espera encerra sem decodificar. Fora do Parar (EOF e
        // conclusão) o chamador já veio de nextPending(waitForGate = true).
        val gate: PreviewBlockGateOutcome? = if (awaitGate) {
            val awaited = session.awaitGateOutcomeBeforeMotor(rec.index, gateWaitMs, ::abortWait)
            if (awaited == null && abortWait()) {
                session.agenda.endDecode()
                return rec
            }
            awaited
        } else {
            session.gateOutcomeNow(rec.index)
        }
        hooks.onBlockStart(rec, from, upTo, PreviewBlockCosts.estimateMs(upTo - from, pad))
        val t0 = clockMs()
        var decode: PreviewBlockDecode
        try {
            // INT-6D §2 — NoSpeech confirmado pela porta não decodifica.
            val semFala = awaitGate && gate is PreviewBlockGateOutcome.NoSpeech
            decode = if (semFala) {
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, route = "filterVad")
            } else {
                blockEngine.decodeLiveBlock(rec)
            }
        } catch (t: Throwable) {
            decode = PreviewBlockDecode(
                PreviewBlockDecodeKind.IO_FAILED,
                error = "exceção no decode: ${t.javaClass.simpleName}: ${t.message ?: ""}".trim(),
                route = "excecao",
            )
        } finally {
            hooks.onBlockEnd()
        }
        val wallMs = clockMs() - t0
        // Libera o motor antes de fechar o bloco; o try/finally do chamador
        // cobre qualquer exceção anterior.
        session.agenda.endDecode()
        // INT-6D §2 — falso parcial: a porta falhou/estourou e o motor devolveu
        // vazio. Com o motor parado, consulta de novo a porta para ESTE bloco
        // antes da retentativa; NoSpeech confirmado encerra sem retentar.
        // Speech ou nova falha mantêm a regra da INT-6C.
        var gateFinal = gate
        var decodeFinal = decode
        // INT-7 §2 — texto devolvido pelo motor depois de a espera antes do
        // motor esgotar (gate == null): com o motor parado, consulta de novo a
        // porta pelo mesmo limite e sem registrar Failure. NoSpeech
        // confirmado descarta o texto do motor; Speech, falha ou novo tempo
        // esgotado o mantêm. Cancelar/sair da tela encerra sem publicar.
        if (awaitGate && gate == null &&
            decode.kind == PreviewBlockDecodeKind.SUCCESS && decode.text.isNotBlank()
        ) {
            val nova = session.awaitGateOutcomeBeforeMotor(rec.index, gateWaitMs, ::abortWait)
            if (abortWait()) {
                session.markCancelled()
                return rec
            }
            if (nova is PreviewBlockGateOutcome.NoSpeech) {
                gateFinal = nova
                decodeFinal = decodeFinal.copy(kind = PreviewBlockDecodeKind.NO_SPEECH, text = "")
            } else if (nova != null) {
                gateFinal = nova
            }
        }
        if (awaitGate && (gate == null || gate is PreviewBlockGateOutcome.Failure) &&
            (decode.kind == PreviewBlockDecodeKind.NO_SPEECH ||
                decode.kind == PreviewBlockDecodeKind.FAILED) &&
            !rec.speechRetried
        ) {
            val nova = session.recheckGateOutcome(rec.index, gateWaitMs, ::abortWait)
            if (nova == null && abortWait()) {
                session.markCancelled()
                return rec
            }
            if (nova != null) {
                gateFinal = nova
                if (nova is PreviewBlockGateOutcome.NoSpeech) {
                    decodeFinal = decodeFinal.copy(kind = PreviewBlockDecodeKind.NO_SPEECH, text = "")
                }
            }
        }
        // INT-6C §2 — sem NoSpeech confirmado, vazio/falha retenta uma vez na
        // mesma rota; persistindo, o bloco fechado vira FAILED (PARTIAL com o
        // intervalo), nunca sucesso.
        val requeued = retentarSemFala(rec, decodeFinal, gateFinal)
        val finalDecode = if (requeued == null) {
            converterVazioSemConfirmacaoEmParcial(rec, decodeFinal, gateFinal)
        } else decodeFinal
        val after = requeued ?: session.completeDecode(rec.index, finalDecode)
        hooks.onBlockDecoded(rec, from, upTo, finalDecode, after, gateFinal, wallMs)
        return after
    }

    /**
     * INT-6C §2 — vazio/falha de inferência num bloco que não teve `NoSpeech`
     * confirmado pela porta devolve o bloco para UMA retentativa na mesma rota.
     * O controle legado e o streaming direto (sem blocos) ficam de fora.
     */
    private fun retentarSemFala(
        rec: PreviewBlockRecord,
        decode: PreviewBlockDecode,
        gate: PreviewBlockGateOutcome?,
    ): PreviewBlockRecord? {
        if (session.rule != br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule.CORTE_NO_SILENCIO) return null
        if (gate is PreviewBlockGateOutcome.NoSpeech) return null
        if (decode.kind != PreviewBlockDecodeKind.NO_SPEECH &&
            decode.kind != PreviewBlockDecodeKind.FAILED
        ) return null
        return session.requeueUnconfirmedSpeech(rec.index)
    }

    /**
     * INT-6C §2 — se a retentativa já foi usada e a decodificação ainda voltou
     * vazia sem `NoSpeech` confirmado, o bloco vira `FAILED`: a trilha marca
     * `[PARCIAL mm:ss-mm:ss]` e o terminal é `PARTIAL`, nunca `SUCCESS`.
     */
    private fun converterVazioSemConfirmacaoEmParcial(
        rec: PreviewBlockRecord,
        decode: PreviewBlockDecode,
        gate: PreviewBlockGateOutcome?,
    ): PreviewBlockDecode {
        if (session.rule != br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule.CORTE_NO_SILENCIO) return decode
        if (gate is PreviewBlockGateOutcome.NoSpeech) return decode
        if (decode.kind != PreviewBlockDecodeKind.NO_SPEECH || !rec.speechRetried) return decode
        return decode.copy(
            kind = PreviewBlockDecodeKind.FAILED,
            error = "sem fala reconhecida em [${rec.wsSample},${rec.weSample}) após retentativa na mesma rota" +
                (decode.error?.let { ": $it" } ?: ""),
        )
    }
}
