package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState

/**
 * ASW4B — `LiveStreamSession`: o **dono da sessão ao vivo** quando a chave de
 * laboratório está ligada (ESPEC §2.1–§3.5).
 *
 * Este seam puro reúne, em uma máquina de estados sem Android e sem I/O:
 * - a captura no [LiveRollingAudioBuffer] (`writePcm16` + `capturedSamples`);
 * - a cadência e a janela pelo [LiveStreamingGovernor]/[LiveStreamAgenda];
 * - a alimentação do contrato pela ponte [LiveStreamBridge] com a evidência de
 *   áudio calculada do PCM (`liveVadEvidence`/`liveSilenceEvidenceAbs`);
 * - o `Parar` (trava `finalAudioEndSample`, regra dos 250 ms de passada em voo,
 *   passada `FINAL_STOP` com 300 ms de silêncio digital) e o `Cancelar`;
 * - o dreno de EOF em blocos de 12 s, último `FINAL_STOP`;
 * - o terminal tipado no fim (`SUCCESS`/`PARTIAL`/`NO_SPEECH`/`CANCELLED`/
 *   `ERROR`).
 *
 * O relógio é **injetado** ([LiveStreamClock]) e a leitura térmica também
 * (`thermal`): no aparelho são o relógio monotônico e [LiveThermalAndroid]; no
 * diferencial de PC são tempo virtual e um leitor roteirizado. A máquina é
 * determinística para a mesma entrada/relógio, o que permite comparar a
 * sequência de janelas (`ws`/`we`/motivo/instante) com o harness de referência.
 *
 * ## Quem usa
 * - Produção (`WhisperActivity`), chave `live_stream_committer_enabled` **ligada**:
 *   esta sessão é o único dono do decode (não há sombra paralela). Desligada, o
 *   pipeline antigo ([LiveTextCommitter] + coordenador) segue intocado.
 * - Testes JVM e diferencial de ponta a ponta: o mesmo código com decodificador
 *   falso e relógio virtual.
 */
fun interface LiveStreamClock {
    fun nowMs(): Long
}

/** Agenda de janelas: a do produto (`Longo`/`Equilibrado`) ou uma agenda fixa de prova. */
enum class LiveStreamAgenda {
    /** Perfil do usuário + rota + térmica decididos pelo governador. */
    PROFILE,
    /** Autopaced do governador (G0): passo = clamp(1,25·Tdec, 1,0 s, 3,5 s). */
    G0,
    /** G1 fixo (1,25 s) — ASW3E. */
    G1,
    /** G2 fixo (1,75 s) — ASW3E. */
    G2,
    /** G3 fixo (2,50 s) — ASW3E. */
    G3,
}

/** Plano de uma passada emitido pela sessão. */
data class LivePassPlan(
    val passIndex: Int,
    val wsSample: Long,
    val weSample: Long,
    val reason: Reason,
    val decodeEndSample: Long,
    val decodeHadPad: Boolean,
    /** Silêncio digital acrescentado ao decode (amostras); 300 ms na passada final. */
    val padSamples: Long,
    val level: String,
    val scheduledMs: Long,
    /** Amostras capturadas no INSTANTE do agendamento (o harness da PC fecha o `captured` da iteração). */
    val capturedAtSchedule: Long = 0L,
    val catchUp: Boolean = false,
    val drain: Boolean = false,
    /** Evidência de VAD/silêncio absoluto da janela (coordenadas ABSOLUTAS). */
    val evidence: List<Evidence> = emptyList(),
    val evidenceAbs: List<Evidence> = emptyList(),
) {
    /** Milissegundos de pad (o recibo usa 300 ms; amostras / 16). */
    val padMs: Long get() = padSamples / 16L
}

/** Resultado de aplicar uma passada. `applied=false` = passada descartada no Parar. */
data class LivePassOutcome(
    val plan: LivePassPlan,
    val result: PassResult?,
    val applied: Boolean,
    val reusedInflight: Boolean = false,
)

/** Uma linha do traço da sessão (mesmo conteúdo do `ReplayTrace` da referência). */
data class LiveStreamTrace(
    val seq: Int,
    val scheduledMs: Long,
    val completedMs: Long,
    val wsSample: Long,
    val weSample: Long,
    val reason: Reason,
    val decodeHadPad: Boolean,
    val padSamples: Long,
    val level: String,
    val result: PassResult,
    val committedCount: Int,
    val provisionalCount: Int,
    val committedText: String,
    val forcedText: String,
    val provisionalText: String,
    val pendingDiv: List<String>,
    val catchUp: Boolean,
    val drain: Boolean,
) {
    val wsMs: Long get() = wsSample / 16L
    val weMs: Long get() = weSample / 16L
}

/** Resultado do clique em Parar (regra dos 250 ms registrada no recibo). */
data class LiveStopResult(
    val atMs: Long,
    val finalAudioEndSample: Long,
    val plan: LiveStopClickPlan,
)

/**
 * A sessão do caminho novo. **Não é thread-safe por si**; o marco de produção
 * (Activity) serializa captura/agenda/decode com um lock curto (o decode em si
 * roda fora do lock). No diferencial, um único dreno virtual controla tudo.
 */
class LiveStreamSession(
    val generation: Int = 1,
    val profile: LiveCadenceProfile = LiveCadenceProfile.DEFAULT,
    val route: LiveRouteCost = LiveRouteCost(0L, "desconhecida"),
    val agenda: LiveStreamAgenda = LiveStreamAgenda.PROFILE,
    val level: String = "SEGMENT",
    val phaseMs: Long = 0L,
    /** Pad da passada final; 300 ms por desenho (C1/C2). */
    val tailPadMs: Long = Contract.STOP_TAIL_PAD_MS.toLong(),
    val buffer: LiveRollingAudioBuffer = LiveRollingAudioBuffer(),
    /** Estimativa inicial do custo de decode (s) para o governador autopaced. */
    initialTdecHatS: Double = 0.55,
) {
    /** Relógio injetado (monotônico no aparelho; virtual no diferencial). */
    var clock: LiveStreamClock = LiveStreamClock { 0L }
        private set

    /** Leitura térmica injetada; o padrão é indisponível (nunca silencioso). */
    var thermal: () -> LiveThermalReading = { LiveThermalReading.unavailable() }
        private set

    private val tdecHatInitial: Double = initialTdecHatS

    /** Relógio/leitura injetados após a construção (evita callbacks a Activity cedo). */
    fun attach(clock: LiveStreamClock, thermal: () -> LiveThermalReading = { LiveThermalReading.unavailable() }) {
        this.clock = clock
        this.thermal = thermal
    }

    /** Ponte: única porta para o contrato (evidência e `PassInput` na mesma função). */
    val bridge = LiveStreamBridge(generation = generation, level = level)
    val committer: LiveStreamCommitter get() = bridge.committer
    val cadence: LiveCadenceLedger get() = bridge.cadence

    /** Traço das passadas aplicadas, em ordem de conclusão. */
    val traces: List<LiveStreamTrace> get() = traceList.toList()
    private val traceList = mutableListOf<LiveStreamTrace>()

    private var inFlight: LivePassPlan? = null
    private var firstTrigger: Boolean = true
    private var analysedEnd: Long = 0L
    private var schedWs: Long = 0L
    private var tdecHatS: Double = tdecHatInitial
    private var catchUp: Boolean = false
    private var passSeq: Int = 0
    private var traceSeq: Int = 0

    private var stopRequested: Boolean = false
    private var stopClickMs: Long = -1L
    private var finalAudioEndSample: Long = 0L
    private var stopResult: LiveStopResult? = null
    private var inflightReceipt: LiveInflightReceipt = LiveInflightReceipt.absent()
    private var finalPlan: LivePassPlan? = null
    private var finalApplied: Boolean = false
    private var finalized: Boolean = false
    private var cancelled: Boolean = false

    private var draining: Boolean = false
    private var drainWs: Long = 0L
    private var drainInstantMs: Long = 0L
    private var drainPending: LivePassPlan? = null
    private var drainLast: Boolean = false

    private var decodeFailedSamples: Long = 0L
    private var decodeFailures: Int = 0
    private var sourceFailed: Boolean = false

    /** Histórico de decisões de cadência do governador (perfil × rota × térmica). */
    private var lastDecision: LiveCadenceDecision? = null

    // ------------------------- captura -------------------------

    /** PCM16LE; bytes ímpares são descartados (o leitor da Activity preserva o carry). */
    @Synchronized
    fun writePcm16(bytes: ByteArray): Long = buffer.writePcm16(bytes)

    /** Amostras absolutas já capturadas no buffer. */
    @Synchronized
    fun capturedSamples(): Long = buffer.ring.writePos / Pcm.BYTES_PER_SAMPLE

    /** PCM da janela `[ws, we)` + `padSamples` de silêncio digital, em bytes S16LE. */
    @Synchronized
    fun readWindowPcmBytes(wsSample: Long, weSample: Long, padSamples: Long = 0L): ByteArray {
        val bytes = buffer.readRange(wsSample, weSample)
        val padBytes = (padSamples * Pcm.BYTES_PER_SAMPLE).toInt().coerceAtLeast(0)
        if (padBytes == 0) return bytes
        return bytes.copyOf(bytes.size + padBytes)
    }

    /** PCM da janela como amostras (para decodificador/diagnóstico). */
    @Synchronized
    fun readWindowPcm(wsSample: Long, weSample: Long, padSamples: Long = 0L): ShortArray {
        val b = readWindowPcmBytes(wsSample, weSample, padSamples)
        val out = ShortArray(b.size / 2)
        for (i in out.indices) {
            out[i] = ((b[2 * i].toInt() and 0xFF) or ((b[2 * i + 1].toInt() and 0xFF) shl 8)).toShort()
        }
        return out
    }

    /**
     * Evidência de áudio da janela: VAD de pausa + silêncio absoluto, nas mesmas
     * fórmulas do harness, com as coordenadas ABSOLUTAS do fluxo (offset = ws).
     */
    private fun evidenceFor(wsSample: Long, weSample: Long): Pair<List<Evidence>, List<Evidence>> {
        if (weSample <= wsSample) return emptyList<Evidence>() to emptyList()
        val pcm = readWindowPcm(wsSample, weSample)
        if (pcm.isEmpty()) return emptyList<Evidence>() to emptyList()
        val vad = liveVadEvidenceWindow(pcm, wsSample)
        val abs = liveSilenceEvidenceAbsWindow(pcm, wsSample)
        return vad to abs
    }

    // ------------------------- agenda -------------------------

    /**
     * Passo (em segundos) da próxima passada e a decisão do governador (recibo).
     * O relógio não entra na condição de disparo; a chegada de PCM sim.
     */
    private fun stepDecision(): Pair<Double, LiveCadenceDecision?> = when (agenda) {
        LiveStreamAgenda.G0 -> Governor.stepSeconds(tdecHatS) to null
        LiveStreamAgenda.G1 -> 1.25 to null
        LiveStreamAgenda.G2 -> 1.75 to null
        LiveStreamAgenda.G3 -> 2.5 to null
        LiveStreamAgenda.PROFILE -> {
            val reading = thermal()
            val adaptiveMs = Math.round(Governor.stepSeconds(tdecHatS) * 1000.0)
            val d = LiveStreamingGovernor.decide(profile, route, reading, adaptiveStepMs = adaptiveMs)
            lastDecision = d
            val stepS = if (d.adaptive) Governor.stepSeconds(tdecHatS) else d.stepMs / 1000.0
            stepS to d
        }
    }

    /** Próxima passada, se houver. Chamar no instante `t` (o relógio injetado). */
    @Synchronized
    fun onTick(): LivePassPlan? {
        if (finalized || cancelled || draining) return null
        val nowMs = clock.nowMs()
        if (stopRequested) {
            if (inFlight != null) return null
            if (finalApplied) return null
            // A passada final pode já estar agendada (em voo) ou aplicada.
            if (finalPlan != null) return null
            return scheduleFinal(nowMs)
        }
        if (inFlight != null) return null

        val captured = capturedSamples()
        val lagS = (captured - analysedEnd) / 16000.0
        if (lagS > 20.0) catchUp = true
        if (catchUp && lagS < 6.0) catchUp = false

        val (stepS, decision) = stepDecision()
        val needS = stepS + if (firstTrigger) phaseMs / 1000.0 else 0.0
        if (captured <= analysedEnd || (captured - analysedEnd).toDouble() < needS * 16000.0) {
            return null
        }
        firstTrigger = false
        // Recibo de cadência por passada (perfil/efetivo/motivo/leitura).
        decision?.let { d -> cadence.record(passSeq, d) }

        val plan: LivePassPlan
        if (catchUp) {
            val catchWinMs = minOf(32000L, 12000L + committer.state.ceilingDeferEpisode * 2000L)
            val blkEnd = minOf(schedWs + catchWinMs * 16L, captured)
            plan = buildPlan(nowMs, schedWs, blkEnd, Reason.STREAMING, blkEnd, false, 0L,
                capturedAtSchedule = captured, catchUp = true)
        } else {
            val capMs = if (committer.state.ceilingDeferEpisode > 0) 32000L else 16000L
            val we = if (captured - schedWs > capMs * 16L) minOf(captured, schedWs + capMs * 16L) else captured
            if (we <= analysedEnd) return null
            plan = buildPlan(nowMs, schedWs, we, Reason.STREAMING, we, false, 0L, capturedAtSchedule = captured)
        }
        inFlight = plan
        return plan
    }

    private fun scheduleFinal(nowMs: Long): LivePassPlan {
        val we = finalAudioEndSample
        val padSamples = tailPadMs * Pcm.SAMPLES_PER_MS
        val plan = buildPlan(
            scheduledMs = nowMs,
            wsSample = schedWs,
            weSample = we,
            reason = Reason.FINAL_STOP,
            decodeEndSample = we,
            decodeHadPad = true,
            padSamples = padSamples,
            capturedAtSchedule = finalAudioEndSample,
        )
        finalPlan = plan
        inFlight = plan
        return plan
    }

    private fun buildPlan(
        scheduledMs: Long,
        wsSample: Long,
        weSample: Long,
        reason: Reason,
        decodeEndSample: Long,
        decodeHadPad: Boolean,
        padSamples: Long,
        capturedAtSchedule: Long = 0L,
        catchUp: Boolean = false,
        drain: Boolean = false,
    ): LivePassPlan {
        val (ev, evAbs) = evidenceFor(wsSample, weSample)
        val p = LivePassPlan(
            passIndex = passSeq++,
            wsSample = wsSample,
            weSample = weSample,
            reason = reason,
            decodeEndSample = decodeEndSample,
            decodeHadPad = decodeHadPad,
            padSamples = padSamples,
            level = level,
            scheduledMs = scheduledMs,
            capturedAtSchedule = capturedAtSchedule,
            catchUp = catchUp,
            drain = drain,
            evidence = ev,
            evidenceAbs = evAbs,
        )
        return p
    }

    // ------------------------- Parar / Cancelar -------------------------

    /**
     * Clique em `Parar`: trava `finalAudioEndSample = capturedSamples` e registra
     * a decisão da passada em voo (regra dos 250 ms). A passada final (se
     * necessária) é agendada por [onTick] no mesmo instante.
     */
    @Synchronized
    fun requestStop(atMs: Long = clock.nowMs()): LiveStopResult {
        if (stopRequested) return stopResult ?: LiveStopResult(atMs, finalAudioEndSample, planStopClick(false, null))
        stopRequested = true
        stopClickMs = atMs
        finalAudioEndSample = capturedSamples()
        val inflight = inFlight
        val plan: LiveStopClickPlan
        if (inflight != null) {
            val elapsed = atMs - inflight.scheduledMs
            val reuse = reuseDecisionFor(inflight, finalAudioEndSample)
            plan = planStopClick(true, elapsed, reuse)
            inflightReceipt = plan.receipt
        } else {
            plan = planStopClick(false, null)
            inflightReceipt = plan.receipt
        }
        return LiveStopResult(atMs, finalAudioEndSample, plan).also { stopResult = it }
    }

    /**
     * Equivalência de fechamento da passada em voo (C2/§3.4): só reaproveita se
     * o fim lógico coincide com o fim do áudio, a geração/cobertura conferem e o
     * fechamento é equivalente (já tinha pad, ou não há nova fala após a janela).
     */
    private fun reuseDecisionFor(inflight: LivePassPlan, finalEnd: Long): ReuseDecision {
        val residual = finalEnd - inflight.weSample
        val closureOk = inflight.decodeHadPad ||
            (residual <= 0L && residual >= -Contract.STOP_TAIL_PAD_MS * 16L)
        return reuseInflightDecision(
            finalEnd = finalEnd,
            inflightDecodeEnd = inflight.weSample,
            inflightGeneration = generation,
            currentGeneration = generation,
            analysedStart = inflight.wsSample,
            windowStart = inflight.wsSample,
            decodeHadPad = inflight.decodeHadPad,
            trailingSilenceOk = closureOk,
        )
    }

    /** A passada em voo deve ser abortada cooperativamente (250 ms estourados)? */
    @Synchronized
    fun shouldPreempt(atMs: Long = clock.nowMs()): Boolean {
        if (!stopRequested) return false
        val inflight = inFlight ?: return false
        // A passada FINAL_STOP nunca é preemptada: ela é o fecho obrigatório
        // (C1/C2). A preempção cooperativa vale só para passada STREAMING.
        if (inflight.reason == Reason.FINAL_STOP) return false
        return atMs - inflight.scheduledMs >= LIVE_INFLIGHT_WAIT_MS
    }

    /** Cancelamento do usuário: terminal `CANCELLED`; nada novo é confirmado (ESPEC §3.3). */
    @Synchronized
    fun cancel(): JobTerminalState {
        if (finalized) return committer.terminalOrNull() ?: JobTerminalState.CANCELLED
        cancelled = true
        finalized = true
        inFlight = null
        finalPlan = null
        val t = committer.cancel()
        return t
    }

    // ------------------------- conclusão de passada -------------------------

    /**
     * Aplica a decodificação da passada em voo. Se o `Parar` chegou durante o
     * decode:
     * - dentro dos 250 ms e equivalência aceita: promove a passada a `FINAL_STOP`
     *   (zero re-decode) e fecha;
     * - dentro dos 250 ms sem equivalência: consome normalmente e a final roda;
     * - acima dos 250 ms: descarta o resultado obsoleto (`applied=false`) e a
     *   final roda.
     */
    @Synchronized
    fun onPassCompleted(
        plan: LivePassPlan,
        decode: LiveWindowDecode,
        decodeSecondsOverride: Double? = null,
    ): LivePassOutcome? {
        if (finalized || cancelled) return null
        if (inFlight !== plan) return null
        val nowMs = clock.nowMs()
        val inflightElapsed = nowMs - plan.scheduledMs
        var reused = false
        if (stopRequested && finalPlan == null) {
            val withinWait = inflightElapsed <= LIVE_INFLIGHT_WAIT_MS
            val decision = stopResult?.plan
            if (!withinWait) {
                // Passada obsoleta: descarta sem tocar no estado.
                inFlight = null
                inflightReceipt = LiveInflightReceipt(true, LIVE_INFLIGHT_WAIT_MS, false, "NAO_CONCLUIU_EM_250MS")
                return LivePassOutcome(plan, null, applied = false, reusedInflight = false)
            }
            val reuseAllowed = decision?.reuseInflight == true
            if (reuseAllowed) reused = true
        }
        val effectiveReason = if (reused) Reason.FINAL_STOP else plan.reason
        val effectivePad = if (reused) true else plan.decodeHadPad
        val result = bridge.onDecode(
            decode = decode,
            wsSample = plan.wsSample,
            weSample = plan.weSample,
            reason = effectiveReason,
            decodeEndSample = plan.decodeEndSample,
            decodeHadPad = effectivePad,
            evidence = plan.evidence,
            evidenceAbs = plan.evidenceAbs,
            passIndex = plan.passIndex,
        )
        inFlight = null
        if (reused) {
            finalApplied = true
            finalPlan = plan
        }
        val state = committer.state
        val wsBefore = plan.wsSample
        // O harness da linha PC fecha o `captured` da ITERAÇÃO EM QUE A PASSADA
        // FOI AGENDADA (val capturado pela closure `after`), não o do fim do
        // decode. O C5 expôs isto: com `capturedSamples()` do completion o
        // `blkEnd < captured` do catch-up dava outra origem de janela.
        val capturedNow = plan.capturedAtSchedule
        // Após a passada (espelho do harness da linha PC).
        if (plan.catchUp) {
            analysedEnd = maxOf(analysedEnd, plan.weSample)
            buffer.addAnalysed(plan.wsSample, plan.weSample)
            var desired = if (plan.weSample < capturedNow) plan.weSample - 2000L * 16L else state.ws
            if (result.trim != null) desired = maxOf(desired, result.trim)
            var nw = desired
            val firstUnc = if (level == "NONE") null else earliestUnconfirmedStart(state)
            if (result.deferred) {
                nw = wsBefore
            } else if (firstUnc != null && desired > firstUnc) {
                if (firstUnc > wsBefore) {
                    nw = firstUnc
                    state.schedDeferredAdvances += 1
                } else {
                    val sepMoved = separateUnconfirmedBefore(state, desired, "?", Mutant.NONE, plan.evidenceAbs)
                    val nowFirst = earliestUnconfirmedStart(state)
                    val provNow = state.pendingDiv + state.prevTail
                    val presentNow = provNow.isNotEmpty() && provNow.any { cw ->
                        decode.words.any { Contract.wordsAgree(cw.norm, Contract.norm(it)) }
                    }
                    val deferMax = if (provNow.any { presenceWithoutToken(state, it) })
                        Contract.CEILING_DEFER_PRESENCE_MAX else Contract.CEILING_DEFER_MAX
                    nw = when {
                        sepMoved == 0 && nowFirst != null && nowFirst <= desired && presentNow &&
                            state.ceilingDeferEpisode < deferMax -> {
                            state.ceilingDeferred += 1
                            state.ceilingDeferEpisode += 1
                            wsBefore
                        }
                        nowFirst == null || nowFirst > desired -> desired
                        nowFirst > wsBefore -> {
                            state.schedDeferredAdvances += 1
                            nowFirst
                        }
                        else -> desired
                    }
                }
            }
            schedWs = nw
        } else {
            analysedEnd = maxOf(analysedEnd, plan.weSample)
            buffer.addAnalysed(plan.wsSample, plan.weSample)
            schedWs = result.trim ?: state.ws
        }
        val decodeS = decodeSecondsOverride ?: (nowMs - plan.scheduledMs) / 1000.0
        tdecHatS = Governor.updateHat(tdecHatS, decodeS)
        if (plan.reason == Reason.FINAL_STOP) {
            finalApplied = true
            finalPlan = plan
        }
        recordTrace(plan, result, nowMs, reused)
        return LivePassOutcome(plan, result, applied = true, reusedInflight = reused)
    }

    private fun recordTrace(
        plan: LivePassPlan,
        result: PassResult,
        completedMs: Long,
        reused: Boolean,
    ) {
        val st = committer.state
        traceList.add(
            LiveStreamTrace(
                seq = traceSeq++,
                scheduledMs = plan.scheduledMs,
                completedMs = completedMs,
                wsSample = plan.wsSample,
                weSample = plan.weSample,
                reason = plan.reason,
                decodeHadPad = plan.decodeHadPad,
                padSamples = plan.padSamples,
                level = result.level,
                result = result,
                committedCount = st.committed.size,
                provisionalCount = st.pendingDiv.size + st.prevTail.size,
                committedText = result.committedText,
                forcedText = result.forcedText,
                provisionalText = result.provisionalText,
                pendingDiv = result.pendingDiv,
                catchUp = plan.catchUp,
                drain = plan.drain,
            )
        )
    }

    /** Falha de decode contada (nunca silenciosa): terminal honesto em `finalize`. */
    @Synchronized
    fun noteDecodeFailure(samples: Long) {
        decodeFailures += 1
        decodeFailedSamples += maxOf(0L, samples)
    }

    /** Falhas de decode observadas (diagnóstico/recibo). */
    fun decodeFailureCount(): Int = decodeFailures

    /** Falha da fonte de captura: o terminal honesto é `ERROR` (perda contada). */
    @Synchronized
    fun noteSourceFailure() {
        sourceFailed = true
    }

    @Synchronized
    fun isSourceFailed(): Boolean = sourceFailed

    // ------------------------- dreno de EOF -------------------------

    /**
     * A fonte terminou (EOF) sem `Parar`: drena o restante em blocos de 12 s,
     * último `FINAL_STOP` com o pad configurado (mesmo desenho do harness).
     */
    @Synchronized
    fun beginEofDrain(atMs: Long = clock.nowMs()) {
        if (finalized || cancelled || stopRequested) return
        draining = true
        drainWs = schedWs
        drainInstantMs = atMs
        drainPending = null
    }

    fun isDraining(): Boolean = draining

    /** Próximo bloco do dreno (decodificar e chamar [completeDrain]). */
    @Synchronized
    fun nextDrainPlan(): LivePassPlan? {
        if (finalized || cancelled || !draining) return null
        if (drainPending != null) return null
        val total = capturedSamples()
        if (drainWs >= total) return null
        val blkEnd = minOf(drainWs + 12000L * 16L, total)
        val last = blkEnd >= total
        val plan = buildPlan(
            scheduledMs = drainInstantMs,
            wsSample = drainWs,
            weSample = blkEnd,
            reason = if (last) Reason.FINAL_STOP else Reason.STREAMING,
            decodeEndSample = blkEnd,
            decodeHadPad = last,
            padSamples = if (last) tailPadMs * Pcm.SAMPLES_PER_MS else 0L,
            drain = true,
        )
        drainPending = plan
        drainLast = last
        return plan
    }

    /** Aplica um bloco do dreno (decodificação já obtida). */
    @Synchronized
    fun completeDrain(plan: LivePassPlan, decode: LiveWindowDecode): PassResult? {
        if (finalized || cancelled) return null
        if (drainPending !== plan) return null
        drainPending = null
        val result = bridge.onDecode(
            decode = decode,
            wsSample = plan.wsSample,
            weSample = plan.weSample,
            reason = plan.reason,
            decodeEndSample = plan.decodeEndSample,
            decodeHadPad = plan.decodeHadPad,
            evidence = plan.evidence,
            evidenceAbs = plan.evidenceAbs,
            passIndex = plan.passIndex,
        )
        val st = committer.state
        analysedEnd = maxOf(analysedEnd, plan.weSample)
        buffer.addAnalysed(plan.wsSample, plan.weSample)
        traceList.add(
            LiveStreamTrace(
                seq = traceSeq++,
                scheduledMs = drainInstantMs,
                completedMs = drainInstantMs,
                wsSample = plan.wsSample,
                weSample = plan.weSample,
                reason = plan.reason,
                decodeHadPad = plan.decodeHadPad,
                padSamples = plan.padSamples,
                level = result.level,
                result = result,
                committedCount = st.committed.size,
                provisionalCount = st.pendingDiv.size + st.prevTail.size,
                committedText = result.committedText,
                forcedText = result.forcedText,
                provisionalText = result.provisionalText,
                pendingDiv = result.pendingDiv,
                catchUp = false,
                drain = true,
            )
        )
        if (drainLast) {
            finalApplied = true
            drainPending = null
            draining = false
            return result
        }
        val nd = maxOf(plan.weSample - 2000L * 16L, result.trim ?: 0L)
        val firstUncD = if (level == "NONE") null else earliestUnconfirmedStart(st)
        drainWs = when {
            result.trim != null -> nd
            firstUncD != null && firstUncD > drainWs && firstUncD < nd -> {
                st.schedDeferredAdvances += 1
                firstUncD
            }
            else -> {
                if (level != "NONE") {
                    separateUnconfirmedBefore(st, nd, "?", Mutant.NONE, plan.evidenceAbs)
                }
                nd
            }
        }
        return result
    }

    /** O dreno terminou (não há mais bloco; pode finalizar). */
    fun drainExhausted(): Boolean = draining && drainPending == null && drainWs >= capturedSamples()

    // ------------------------- terminal -------------------------

    /** Terminal corrente (null antes de finalizar/cancelar). */
    fun terminalOrNull(): JobTerminalState? = committer.terminalOrNull()

    /** Texto confirmado (COMMITTED), sem reescrita. */
    fun committedText(): String = committer.committedText()
    fun forcedText(): String = committer.forcedText()
    fun provisionalText(): String = committer.provisionalText()

    /** Texto visível do contrato: COMMITTED + cauda provisória (e forçado, se houver). */
    fun displayText(): String = listOf(committedText(), forcedText(), provisionalText())
        .filter { it.isNotBlank() }.joinToString(" ")

    /** Texto final (acima de finalize): COMMITTED + forçados não confirmados. */
    fun finalText(): String = listOf(committedText(), forcedText())
        .filter { it.isNotBlank() }.joinToString(" ")

    @Synchronized fun isStopRequested(): Boolean = stopRequested
    @Synchronized fun isFinalApplied(): Boolean = finalApplied
    @Synchronized fun isFinalized(): Boolean = finalized
    @Synchronized fun isCancelled(): Boolean = cancelled

    /**
     * Congela o estado (`finalize` do contrato), decide o terminal tipado e
     * devolve o recibo do Parar com a geometria final, o clique e a cobertura.
     */
    @Synchronized
    fun finalize(): LiveStopReceipt {
        if (finalized) return committer.receipt()
        finalized = true
        val lost = buffer.lostSamples() + decodeFailedSamples +
            (if (sourceFailed) 1L else 0L) +
            (if (decodeFailures > 0 && decodeFailedSamples == 0L) 1L else 0L)
        val pendingSpool = buffer.spool.bytes
        committer.finalize(lostSamples = lost, pendingSpoolSamples = pendingSpool)
        val bound = if (stopRequested) finalAudioEndSample else capturedSamples()
        val gaps = buffer.coverage.gaps(0L, bound).size
        val clickToTerminalS = if (stopRequested && stopClickMs >= 0L) {
            (clock.nowMs() - stopClickMs) / 1000.0
        } else 0.0
        val fp = finalPlan?.let { p ->
            LiveFinalPassInfo(
                audioEndSample = p.weSample,
                windowEndSampleExact = p.weSample,
                padMs = p.padMs,
                committedPrefixCut = 0,
                seq = p.passIndex,
                reason = p.reason,
                stopFinalReasonOk = p.reason == Reason.FINAL_STOP,
            )
        }
        return committer.receipt(
            clickToTerminalS = clickToTerminalS,
            finalPass = fp,
            inflight = inflightReceipt,
            coverageGaps = gaps,
        )
    }

    /** Maior janela observada (diagnóstico de teto). */
    fun maxWindowSamples(): Long = traces.maxOfOrNull { it.weSample - it.wsSample } ?: 0L
}
