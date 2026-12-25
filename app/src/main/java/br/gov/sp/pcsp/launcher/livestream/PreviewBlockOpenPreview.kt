package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.PreviewBlockSession
import br.gov.sp.pcsp.launcher.PreviewModeDisplay

/**
 * ASW7E3 §2.1 — motor da PRÉVIA DO BLOCO ABERTO no caminho do "Streaming
 * emulado", atrás da interface [PreviewBlockPreviewEngine].
 *
 * A captura, a leitura do áudio, o Parar e o governador térmico continuam os
 * do [LiveStreamSession] (o mesmo dono do áudio da sessão e do governador
 * perfil × rota × térmica). O que muda é só a prévia:
 *
 * - janela = `[início do bloco aberto, áudio atual)`, limitada a [MAX_WINDOW_MS]
 *   (20 s), e o início NUNCA recua para dentro de um bloco fechado
 *   (`PreviewBlockSession.openBlockStartSample` = fim lógico da trilha);
 * - **sem confirmação**: não usa `LocalAgreement`, `COMMITTED`, `FORCED` nem
 *   recuperação de atraso do ASW-LA2; cada passada aceita SUBSTITUI a hipótese
 *   anterior do mesmo bloco (chave = início absoluto do bloco);
 * - passada ruim (loop, truncada, vazia com fala no trecho ou falha do
 *   decodificador) mantém a hipótese anterior e fica registrada em
 *   [passInfos] (vai ao recibo da sessão);
 * - bloco novo: a primeira passada do bloco seguinte roda assim que houver
 *   fala no novo bloco, sem esperar o passo de cadência, para o texto não
 *   encolher na tela;
 * - silêncio puro no bloco aberto não gera passada (nem decode à toa).
 *
 * A single-inference (agenda), a prioridade do bloco fechado e a guarda de
 * atraso ficam no [PreviewBlockOrchestrator]. A hipótese nunca entra no texto
 * final/exportação: a tela é composta por [PreviewModeDisplay] e a exportação
 * por [PreviewBlockFinalTrack].
 *
 * ASW7E4 §2.1 — a evidência de fala da prévia passa a ser a sonda Silero do
 * bloco aberto (`PreviewBlockSession.previewSpeechConfirmed`): a trava abre com
 * fala confirmada, falha/demora de 1 s ou porta ausente no modo desmarcado; o
 * bloco seguinte nasce travado; hipótese só com pontuação é vazia e não aparece.
 */
class PreviewBlockOpenPreview(
    private val session: PreviewBlockSession,
    private val capture: LiveStreamSession,
    private val cadenceStepMs: () -> Long = { DEFAULT_STEP_MS },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxWindowSamples: Long = MAX_WINDOW_MS * 16L,
) : PreviewBlockPreviewEngine {

    /** Registro de uma passada de prévia para o recibo da sessão. */
    data class PassInfo(
        val pass: Int,
        val blockStartSample: Long,
        val wsSample: Long,
        val weSample: Long,
        val accepted: Boolean,
        val reason: String,
        val textChars: Int,
        val hypothesisChars: Int,
        val decodeS: Double,
    )

    private var inFlight: LivePassPlan? = null
    private val planBlockStart = HashMap<Int, Long>()
    private val planSpeech = HashMap<Int, Boolean>()
    private val planCadence = HashMap<Int, LiveCadenceReceiptLine?>()
    private val hypotheses = HashMap<Long, String>()
    private val traces = ArrayList<LiveStreamTrace>()
    private val infos = ArrayList<PassInfo>()
    private var lastPlannedBlockStart: Long = Long.MIN_VALUE
    private var lastScheduledWe: Long = 0L
    private var nextPass: Int = 0
    /** ASW7E4 §2.1 — oportunidades de passada barradas pela trava fechada. */
    private var avoidedPasses: Int = 0
    private var lastAvoidedBlockStart: Long = Long.MIN_VALUE
    private var lastAvoidedWe: Long = 0L

    override fun isFinalized(): Boolean = capture.isFinalized()
    override fun isStopRequested(): Boolean = capture.isStopRequested()
    override fun isFinalApplied(): Boolean = capture.isFinalApplied()
    override fun isCancelled(): Boolean = capture.isCancelled()
    override fun capturedSamples(): Long = capture.capturedSamples()

    @Synchronized
    override fun onTick(): LivePassPlan? {
        if (capture.isFinalized() || capture.isCancelled() || capture.isStopRequested()) return null
        if (inFlight != null) return null
        val openStart = session.openBlockStartSample()
        val we = session.samplesConsumed()
        if (we <= openStart) return null
        val gateActive = session.previewGateActive()
        // Modo com a porta Silero (ASW7E4): a energia só dispara a sonda; a
        // evidência de fala da prévia é a confirmação do Silero NO bloco. A
        // trava confirmada fica aberta até o bloco fechar; o próximo nasce fechado.
        if (gateActive && !session.previewSpeechConfirmed(openStart)) {
            val stepBlock = cadenceStepMs().coerceAtLeast(1L)
            val wouldBeBlockChanged = lastAvoidedBlockStart != openStart
            if (wouldBeBlockChanged || we - lastAvoidedWe >= stepBlock * 16L) {
                avoidedPasses += 1
                lastAvoidedWe = we
                lastAvoidedBlockStart = openStart
            }
            return null
        }
        // Modo sem porta (desmarcado/legado): a regra anterior de energia fica
        // intacta — silêncio puro não gera passada.
        if (!gateActive && session.speechFramesIn(openStart, we) <= 0) return null
        val blockChanged = lastPlannedBlockStart != openStart
        // O governador térmico é consultado também no bloco novo (a passada é
        // imediata, mas o recibo precisa da decisão do instante).
        val stepNow = cadenceStepMs().coerceAtLeast(1L)
        if (!blockChanged) {
            if (we <= lastScheduledWe || we - lastScheduledWe < stepNow * 16L) return null
        }
        val limit = maxWindowSamples.coerceAtLeast(1L)
        val ws = maxOf(openStart, we - limit)
        if (we <= ws) return null
        // Sem porta, a própria janela precisa ter fala (regra anterior). Com a
        // porta, a fala já foi confirmada no bloco pelo Silero.
        if (!gateActive && session.speechFramesIn(ws, we) <= 0) return null
        val windowSpeech = true
        val now = clockMs()
        val plan = LivePassPlan(
            passIndex = nextPass++,
            wsSample = ws,
            weSample = we,
            reason = Reason.STREAMING,
            decodeEndSample = we,
            decodeHadPad = false,
            padSamples = 0L,
            level = "SEGMENT",
            scheduledMs = now,
            capturedAtSchedule = session.samplesConsumed(),
            catchUp = false,
            drain = false,
        )
        inFlight = plan
        planBlockStart[plan.passIndex] = openStart
        planSpeech[plan.passIndex] = windowSpeech
        planCadence[plan.passIndex] = capture.previewCadenceReceipt(plan.passIndex)
        lastPlannedBlockStart = openStart
        lastScheduledWe = we
        return plan
    }

    @Synchronized
    override fun onPassCompleted(
        plan: LivePassPlan,
        decode: LiveWindowDecode,
        preempted: Boolean,
        decodeStartedAtMs: Long?,
    ): LivePassOutcome? {
        val current = inFlight ?: return null
        if (current.passIndex != plan.passIndex) return null
        inFlight = null
        val now = clockMs()
        val blockStart = planBlockStart.remove(plan.passIndex) ?: plan.wsSample
        val words = decode.words.map { it.trim() }.filter { it.isNotEmpty() }
        val text = clean(words.joinToString(" "))
        val telemetry = decode.telemetry
        val loop = telemetry?.loopAbortado == true
        val trunc = telemetry?.truncado == true
        // Fala decidida no agendamento (a janela pode sair do ring durante um
        // decode lento de 20 s; a passada vazia daquele trecho continua ruim).
        val hasSpeech = planSpeech.remove(plan.passIndex)
            ?: (session.speechFramesIn(plan.wsSample, plan.weSample) > 0)
        val emptyWithSpeech = text.isEmpty() && hasSpeech
        val badReason = when {
            // INT-4 §3 (D) — passada descartável interrompida no nativo por
            // bloco fechado/Parar: nunca vira texto, mantém a hipótese anterior.
            preempted && text.isEmpty() -> "interrompida"
            loop -> "loop"
            trunc -> "truncada"
            emptyWithSpeech -> "vazia com fala no trecho"
            else -> null
        }
        val accepted = badReason == null
        val previous = hypotheses[blockStart].orEmpty()
        val hypothesis = if (accepted) text else previous
        if (accepted) hypotheses[blockStart] = text
        pruneHypotheses()
        val decodeS = if (decodeStartedAtMs != null) {
            (now - decodeStartedAtMs).coerceAtLeast(0L) / 1000.0
        } else {
            (now - plan.scheduledMs).coerceAtLeast(0L) / 1000.0
        }
        val cadence = planCadence.remove(plan.passIndex)
        val result = PassResult(
            kCommit = 0,
            forced = false,
            partial = false,
            committedText = "",
            forcedText = "",
            provisionalText = hypothesis,
        )
        traces.add(
            LiveStreamTrace(
                seq = traces.size,
                scheduledMs = plan.scheduledMs,
                completedMs = now,
                wsSample = plan.wsSample,
                weSample = plan.weSample,
                reason = plan.reason,
                decodeHadPad = false,
                padSamples = 0L,
                level = plan.level,
                result = result,
                committedCount = 0,
                provisionalCount = wordCount(hypothesis),
                committedText = "",
                forcedText = "",
                provisionalText = hypothesis,
                pendingDiv = emptyList(),
                catchUp = false,
                drain = false,
                passIndex = plan.passIndex,
                decodeEndSample = plan.weSample,
                decodeS = decodeS,
                words = words,
                segments = decode.segments,
                cadence = cadence,
                thermalStatus = cadence?.thermalStatus ?: 0,
                headroom = cadence?.headroom,
                skinC = cadence?.skinC,
                queueMs = telemetry?.queueMs,
                inferMs = telemetry?.inferMs,
                voltasCpu = telemetry?.voltasCpu ?: 0,
                passosCpu = telemetry?.passosCpu ?: 0,
                passosHtp = telemetry?.passosHtp ?: 0,
                motivoVoltaCpu = telemetry?.motivoVoltaCpu,
                tokensGerados = telemetry?.tokensGerados ?: 0,
                tokensPrompt = telemetry?.tokensPrompt ?: 0,
                decodersCpuCarregados = telemetry?.decodersCpuCarregados ?: false,
                loopAbortado = loop,
                loopMotivo = telemetry?.loopMotivo,
                loopTokensDescartados = telemetry?.loopTokensDescartados ?: 0,
                voltasCpuLimiteSemLoop = telemetry?.voltasCpuLimiteSemLoop ?: 0,
                truncado = trunc,
                pcmRead = decode.pcmRead,
                evidenceSha256 = null,
                evidenceAbsSha256 = null,
                capturedAtScheduleSample = plan.capturedAtSchedule,
                schedWsAfterSample = -1L,
            ),
        )
        infos.add(
            PassInfo(
                pass = plan.passIndex,
                blockStartSample = blockStart,
                wsSample = plan.wsSample,
                weSample = plan.weSample,
                accepted = accepted,
                reason = badReason ?: "",
                textChars = text.length,
                hypothesisChars = hypothesis.length,
                decodeS = decodeS,
            ),
        )
        return LivePassOutcome(
            plan = plan,
            result = result,
            applied = accepted,
            reusedInflight = false,
            previewAccepted = accepted,
            previewReason = badReason,
            previewHypothesis = hypothesis,
        )
    }

    @Synchronized
    override fun onPassFailed(plan: LivePassPlan, failure: LiveDecodeFailure): LivePassOutcome? {
        val current = inFlight ?: return null
        if (current.passIndex != plan.passIndex) return null
        inFlight = null
        planSpeech.remove(plan.passIndex)
        planCadence.remove(plan.passIndex)
        val blockStart = planBlockStart.remove(plan.passIndex) ?: plan.wsSample
        val previous = hypotheses[blockStart].orEmpty()
        val reason = "falha: ${failure.exceptionType}: ${failure.message}".trim()
        infos.add(
            PassInfo(
                pass = plan.passIndex,
                blockStartSample = blockStart,
                wsSample = plan.wsSample,
                weSample = plan.weSample,
                accepted = false,
                reason = reason,
                textChars = 0,
                hypothesisChars = previous.length,
                decodeS = 0.0,
            ),
        )
        return LivePassOutcome(
            plan = plan,
            result = null,
            applied = false,
            reusedInflight = false,
            previewAccepted = false,
            previewReason = reason,
            previewHypothesis = previous,
        )
    }

    override fun requestStop(atMs: Long) { capture.requestStop(atMs) }
    override fun noteSourceFailure() { capture.noteSourceFailure() }
    override fun cancel() { capture.cancel() }
    override fun readWindowPcmDetailed(
        wsSample: Long,
        weSample: Long,
        padSamples: Long,
    ): LivePcmWindowRead = capture.readWindowPcmDetailed(wsSample, weSample, padSamples)

    override fun traces(): List<LiveStreamTrace> = synchronized(this) { traces.toList() }

    /** ASW7E3 §2.1 — passadas da prévia (aceitas e rejeitadas) para o recibo. */
    @Synchronized
    fun passInfos(): List<PassInfo> = infos.toList()

    /** ASW7E4 §2.1 — passadas barradas enquanto a trava de fala estava fechada. */
    @Synchronized
    fun avoidedPassCount(): Int = avoidedPasses

    /** ASW7E3 §2.1 — última hipótese por início de bloco (amostras). */
    @Synchronized
    fun hypothesesSnapshot(): Map<Long, String> = hypotheses.toMap()

    /**
     * ASW7E3 §2.4 — composição real da tela a partir do estado atual dos blocos
     * e das hipóteses deste motor. A Activity publica só este texto (estilo
     * normal até `finalEndOffset`, provisório depois).
     */
    @Synchronized
    fun composeDisplay(inConclusion: Boolean = false): PreviewModeDisplay.Composed {
        val blocks = session.blocksSnapshot()
        val openStart = session.openBlockStartSample()
        return PreviewModeDisplay.compose(
            blocks = blocks,
            hypotheses = hypotheses.toMap(),
            openBlockStart = openStart,
            showOpenBlock = true,
            inConclusion = inConclusion,
        )
    }

    private fun pruneHypotheses() {
        val keep = HashSet<Long>()
        for (b in session.blocksSnapshot()) {
            if (!PreviewModeDisplay.isResolved(b.state)) keep.add(b.wsSample)
        }
        keep.add(session.openBlockStartSample())
        keep.addAll(planBlockStart.values)
        hypotheses.keys.retainAll(keep)
    }

    /**
     * ASW7E4 §2.1 — normaliza a hipótese; texto só com pontuação (ou vazio)
     * é tratado como vazio e não aparece na tela.
     */
    private fun clean(s: String): String {
        val normalized = s.trim().replace(Regex("\\s+"), " ")
        return if (normalized.isEmpty() || normalized.none { it.isLetterOrDigit() }) "" else normalized
    }

    private fun wordCount(s: String): Int = if (s.isBlank()) 0 else s.split(' ').size

    companion object {
        /** Teto da janela da prévia do bloco aberto (ASW7E3 §2.1). */
        const val MAX_WINDOW_MS: Long = 20_000L

        /** Passo padrão quando o chamador não injeta o do governador (testes). */
        const val DEFAULT_STEP_MS: Long = 1_250L
    }
}
