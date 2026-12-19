package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState

/**
 * ASW4 — `LiveStreamCommitter`: o contrato ao vivo portado como **seam puro**.
 *
 * Este arquivo é a fachada tipada do núcleo normativo (`LiveStreamContract.kt`,
 * cópia verbatim do núcleo `core-fix2` da linha PC). Ele não decide nada por
 * conta própria: delega cada regra às funções da cópia, de modo que a decisão
 * da produção e a do núcleo de referência sejam a mesma, campo a campo.
 *
 * ## Por que a fachada existe
 * - O núcleo de referência fala em strings (`"SUCCESS"`, `"PARTIAL"`); o
 *   produto fala em `JobTerminalState`. A conversão é um único lugar.
 * - O recibo do Parar (`LiveStopReceipt`) é tipado e reúne os fatos da
 *   ESPEC §3.3/§3.5; a Activity não monta strings soltas.
 * - A passada em voo do clique (250 ms, parecer §2.5 passo 2) tem decisão
 *   própria (`planStopClick`) separada da decisão de conteúdo
 *   (`reuseInflightDecision` do núcleo).
 *
 * ## Invariantes que a fachada não pode afrouxar
 * - `COMMITTED` só cresce em append (I1).
 * - Loop nunca é confirmado; retenção conta em `unresolved` (I2).
 * - A passada final é a única que confirma cauda sem acordo (I3).
 * - Terminal é tipado e honesto (I14).
 *
 * ## Uso na produção
 * O caminho novo fica atrás da chave de laboratório
 * ([LiveStreamingLab.PREF_KEY], desligada por padrão). Enquanto ela estiver
 * desligada, `LiveTextCommitter` e o pipeline atuais permanecem intactos.
 */
class LiveStreamCommitter(val generation: Int = 1) {

    /** Estado do contrato (fonte da verdade das decisões e do recibo). */
    val state: StreamState = StreamState(generation)

    /** Uma passada de janela. O resultado é o mesmo do núcleo de referência. */
    fun onPass(input: PassInput): PassResult = passThrough(this.state, input)

    /**
     * `Parar`: finaliza o estado e devolve o terminal tipado.
     *
     * @param lostSamples amostras perdidas no pipeline (spool/IO); > 0 vira `ERROR`.
     * @param pendingSpoolSamples amostras ainda no spool no clique; > 0 vira `ERROR`.
     */
    fun finalize(lostSamples: Long? = null, pendingSpoolSamples: Long = 0L): JobTerminalState =
        finalizeTerminal(this.state, lostSamples, pendingSpoolSamples)

    /** Cancelamento do usuário: terminal `CANCELLED` sem reescrever o texto já publicado. */
    fun cancel(): JobTerminalState = cancelTerminal(this.state)

    /** Terminal corrente (null antes de finalizar/cancelar). */
    fun terminalOrNull(): JobTerminalState? = LiveTerminalMap.fromWire(this.state.terminal)

    /** Texto confirmado, sem reescrita. */
    fun committedText(): String = this.state.committedText()

    /** Texto forçado (nunca é "sucesso integral"). */
    fun forcedText(): String = this.state.forcedText()

    /** Texto provisório corrente (não é confirmado). */
    fun provisionalText(): String = this.state.provisionalText()

    /** Palavras confirmadas com span (paridade da rota ORT/whisper.cpp). */
    fun committedWords(): List<Word> = this.state.committed.toList()

    /** Palavras forçadas (nunca é "sucesso integral"), com span. */
    fun forcedWords(): List<Word> = this.state.forced.toList()

    /** Cauda provisória corrente, com span. */
    fun provisionalWords(): List<Word> = this.state.pendingDiv + this.state.prevTail

    /**
     * ASW5B §2.2 — texto de exibição/export na **ordem do áudio**, com
     * `COMMITTED` e forçadas intercaladas por posição e a classe preservada em
     * cada palavra ([LiveOrderedPublication]). Antes, confirmadas e forçadas
     * eram concatenadas por classe e o N1-A invertia o texto (WER 46,15 % →
     * 7,69 % só reordenando as mesmas palavras).
     */
    fun orderedPublication(): LiveOrderedPublication =
        LivePublicationOrder.order(committedWords(), forcedWords(), provisionalWords())

    /**
     * Recibo do Parar, com o vocabulário da ESPEC §3.3/§3.5. Todos os números
     * saem do estado; a geometria final e o clique entram como fato do
     * chamador (a Activity mede, o committer não inventa relógio).
     */
    fun receipt(
        clickToTerminalS: Double = 0.0,
        finalPass: LiveFinalPassInfo? = null,
        inflight: LiveInflightReceipt = LiveInflightReceipt.absent(),
        coverageGaps: Int = 0,
        lostSamplesOverride: Long? = null,
    ): LiveStopReceipt = LiveStopReceipt.of(this.state, clickToTerminalS, finalPass, inflight, coverageGaps, lostSamplesOverride)
}

/**
 * Decodificador de janela **agnóstico ao motor** (ESPEC §2.1): a produção
 * injeta ORT ou `whisper.cpp`; o committer nunca vê o motor. A saída carrega
 * exatamente o que o núcleo normativo consome — palavras, segmentos com tempo
 * e tempos de token — e nada mais.
 */
fun interface LiveWindowDecoder {
    /** Decodifica `[wsSample, weSample)` no nível pedido; `padSamples` de silêncio digital já incluídos no fim. */
    fun decode(wsSample: Long, weSample: Long, level: String, padSamples: Long): LiveWindowDecode
}

/** Saída crua de uma janela decodificada (mesmo conteúdo do `DecodeOut` da referência). */
data class LiveWindowDecode(
    val words: List<String> = emptyList(),
    val segments: List<SegmentTime> = emptyList(),
    val wordTimes: List<SegmentTime> = emptyList(),
    /** ASW5E §2.1 — telemetria opcional do backend para o recibo por passada. */
    val telemetry: LiveDecodeTelemetry? = null,
    /** ASW5E §2.2 — leitura PCM que produziu esta janela (pedido/entregue/origem). */
    val pcmRead: LivePcmWindowRead? = null,
)

/**
 * Monta o `PassInput` do núcleo a partir da saída do decoder. A geometria e a
 * razão são do chamador; o conteúdo é do decoder. Nenhum valor é recalculado
 * aqui além da conversão de unidade documentada no núcleo.
 */
fun livePassInput(
    decode: LiveWindowDecode,
    wsSample: Long,
    weSample: Long,
    reason: Reason = Reason.STREAMING,
    level: String = "SEGMENT",
    generation: Int = 1,
    decodeEndSample: Long = weSample,
    decodeHadPad: Boolean = false,
    evidence: List<Evidence> = emptyList(),
    evidenceAbs: List<Evidence>? = null,
    passIndex: Int = 0,
): PassInput = PassInput(
    generation = generation,
    wsSample = wsSample,
    weSample = weSample,
    words = decode.words,
    segments = decode.segments,
    reason = reason,
    evidence = evidence,
    evidenceAbs = evidenceAbs,
    declaredLevel = level,
    decodeEndSample = decodeEndSample,
    decodeHadPad = decodeHadPad,
    wordTimes = decode.wordTimes,
    passIndex = passIndex,
    loopAborted = decode.telemetry?.loopAbortado ?: false,
)

/** Ponte para a função normativa (evita ambiguidade com o membro `onPass`). */
private fun passThrough(st: StreamState, inp: PassInput): PassResult = onPass(st, inp)

/** Ponte para a finalização normativa + conversão única de terminal. */
private fun finalizeTerminal(st: StreamState, lost: Long?, pendingSpool: Long): JobTerminalState =
    LiveTerminalMap.fromWire(finalize(st, lost, pendingSpool)) ?: JobTerminalState.ERROR

/** Ponte para o cancelamento normativo. */
private fun cancelTerminal(st: StreamState): JobTerminalState =
    LiveTerminalMap.fromWire(cancel(st)) ?: JobTerminalState.CANCELLED

/** Conversão única `String` do núcleo → `JobTerminalState` do produto (I14). */
internal object LiveTerminalMap {
    fun fromWire(value: String?): JobTerminalState? = when (value?.trim()?.uppercase()) {
        "SUCCESS" -> JobTerminalState.SUCCESS
        "PARTIAL" -> JobTerminalState.PARTIAL
        "NO_SPEECH" -> JobTerminalState.NO_SPEECH
        "CANCELLED" -> JobTerminalState.CANCELLED
        "ERROR" -> JobTerminalState.ERROR
        else -> null
    }
}

/** Geometria da passada final do Parar (ASW3F C1: até `finalAudioEndSample` + 300 ms). */
data class LiveFinalPassInfo(
    val audioEndSample: Long,
    val windowEndSampleExact: Long,
    val padMs: Long,
    val committedPrefixCut: Int,
    val seq: Int,
    val reason: Reason = Reason.FINAL_STOP,
    val stopFinalReasonOk: Boolean = true,
)

/**
 * Recibo do Parar (ESPEC §3.3/§3.5). `classes` são as contagens honestas do
 * `PARTIAL`; `terminalCount=1` e `provisionalAtExport=""` são invariantes (I5).
 */
data class LiveStopReceipt(
    val terminal: JobTerminalState,
    val terminalCount: Int,
    val provisionalAtExport: String,
    val committedWords: Int,
    val forcedWords: Int,
    val unresolvedDropped: Int,
    val loopHeld: Int,
    val presenceHeld: Int,
    val ceilingSeparated: Int,
    val coverageGap: Int,
    val closureTail: Int,
    val discardedOverSilence: Int,
    val lostSamples: Long,
    val finalAudioEndSample: Long,
    val finalWindowEndSampleExact: Long,
    val finalPassPadMs: Long,
    val finalCommittedPrefixCut: Int,
    /** ASW5C §2.1 — palavras do bruto descartadas como reemissão do prefixo na `FINAL_STOP`. */
    val finalPrefixReemitDropped: Int,
    val finalPassSeq: Int,
    val finalPassReason: String,
    val stopFinalReasonOk: Boolean,
    val clickToTerminalS: Double,
    val loopLegitRepeated: Int,
    val inflightAtClick: Boolean,
    /** Orçamento da espera da passada em voo medida a partir do CLIQUE (ASW5B §2.1). */
    val clickWaitMs: Long,
    /** ASW5B §2.1 — espera REAL da passada em voo a partir do clique (`null` = não houve). */
    val clickWaitRealMs: Long?,
    val inflightReused: Boolean,
    val inflightReason: String,
    val committedText: String,
    val forcedText: String,
) {
    companion object {
        fun of(
            st: StreamState,
            clickToTerminalS: Double,
            finalPass: LiveFinalPassInfo?,
            inflight: LiveInflightReceipt,
            coverageGaps: Int,
            lostSamplesOverride: Long? = null,
        ): LiveStopReceipt = LiveStopReceipt(
            terminal = LiveTerminalMap.fromWire(st.terminal) ?: JobTerminalState.ERROR,
            terminalCount = st.terminalCount,
            provisionalAtExport = if (st.finalized) "" else st.provisionalText(),
            committedWords = st.committed.size,
            forcedWords = st.forced.size,
            unresolvedDropped = st.unresolvedDropped,
            loopHeld = st.loopGuardHeld,
            presenceHeld = st.presenceHeldWords,
            ceilingSeparated = st.holdCeilingSeparatedWords + st.ceilingDumpedWords + st.schedSeparatedWords,
            coverageGap = coverageGaps,
            closureTail = st.unresolvedClosureTail,
            discardedOverSilence = st.discardedOverSilence,
            lostSamples = lostSamplesOverride ?: st.lostSamples,
            finalAudioEndSample = finalPass?.audioEndSample ?: st.ws,
            finalWindowEndSampleExact = finalPass?.windowEndSampleExact ?: st.ws,
            finalPassPadMs = finalPass?.padMs ?: 0L,
            finalCommittedPrefixCut = finalPass?.committedPrefixCut ?: 0,
            finalPrefixReemitDropped = st.finalPrefixReemitDropped,
            finalPassSeq = finalPass?.seq ?: -1,
            finalPassReason = finalPass?.reason?.name ?: "",
            stopFinalReasonOk = finalPass?.stopFinalReasonOk ?: false,
            clickToTerminalS = clickToTerminalS,
            loopLegitRepeated = st.loopLegitRepeated,
            inflightAtClick = inflight.atClick,
            clickWaitMs = inflight.waitMs,
            clickWaitRealMs = inflight.realWaitMs,
            inflightReused = inflight.reused,
            inflightReason = inflight.reason,
            committedText = st.committedText(),
            forcedText = st.forcedText(),
        )
    }
}

/** Fato da passada em voo no clique, registrado no recibo (ESPEC §3.4). */
data class LiveInflightReceipt(
    val atClick: Boolean,
    /** Orçamento de espera concedido no clique (250 ms), NÃO a espera medida. */
    val waitMs: Long,
    val reused: Boolean,
    val reason: String,
    /**
     * ASW5B §2.1 — espera REAL medida do clique até o desfecho da passada em voo.
     * `null` = a passada nunca concluiu (preemptada/cancelada) ou não havia
     * passada em voo. O orçamento continua em [waitMs]; este campo é o medido.
     */
    val realWaitMs: Long? = null,
) {
    companion object {
        fun absent(): LiveInflightReceipt = LiveInflightReceipt(false, 0L, false, "SEM_PASSADA_EM_VOO")
    }
}

/**
 * Plano do clique no `Parar` com passada em voo — regra dos **250 ms** do
 * parecer §2.5, passo 2, que ficou `NAO_MODELADO` na linha PC.
 *
 * Decisão pura: o chamador informa se havia passada em voo, o instante em que
 * ela terminou **relativo ao clique** (`null` = ainda não terminou) e a decisão
 * de conteúdo do núcleo (`reuseInflightDecision`). O plano só decide
 * **esperar/promover/descartar** e por quê.
 *
 * ASW5B §2.1 — o referencial é o **clique** (`stopClickMs`), nunca o início da
 * passada (`scheduledMs`): a espera de até 250 ms é o tempo concedido ao passe
 * em voo DEPOIS que o usuário toca `Parar`. Medido a partir do início da
 * passada, o orçamento chegava já consumido e a espera real virava 5–10 ms
 * (contraexemplo `asw5-n1a-voo-fim-1`).
 */
data class LiveStopClickPlan(
    val waitMs: Long,
    val reuseInflight: Boolean,
    val discardInflight: Boolean,
    val reason: String,
    val receipt: LiveInflightReceipt,
)

/** Orçamento de espera da passada em voo no clique (parecer §2.5). */
const val LIVE_INFLIGHT_WAIT_MS: Long = 250L

/**
 * Regra dos 250 ms: espera no máximo [LIVE_INFLIGHT_WAIT_MS] pela passada em
 * voo; dentro do prazo, o resultado é consumido **se o conteúdo permitir**
 * (`reuseDecision.allowed`); fora do prazo, congela com o último estado
 * publicado e marca a passada como descartada — nunca confirma sem acordo.
 */
fun planStopClick(
    inflightPresent: Boolean,
    inflightElapsedMs: Long?,
    reuseDecision: ReuseDecision? = null,
): LiveStopClickPlan {
    if (!inflightPresent) {
        return LiveStopClickPlan(
            waitMs = 0L,
            reuseInflight = false,
            discardInflight = false,
            reason = "SEM_PASSADA_EM_VOO",
            receipt = LiveInflightReceipt.absent(),
        )
    }
    val elapsed = inflightElapsedMs
    if (elapsed == null || elapsed > LIVE_INFLIGHT_WAIT_MS) {
        return LiveStopClickPlan(
            waitMs = LIVE_INFLIGHT_WAIT_MS,
            reuseInflight = false,
            discardInflight = true,
            reason = "NAO_CONCLUIU_EM_250MS",
            receipt = LiveInflightReceipt(true, LIVE_INFLIGHT_WAIT_MS, false, "NAO_CONCLUIU_EM_250MS"),
        )
    }
    val remaining = maxOf(0L, LIVE_INFLIGHT_WAIT_MS - elapsed)
    val decision = reuseDecision
    if (decision == null) {
        return LiveStopClickPlan(
            waitMs = remaining,
            reuseInflight = false,
            discardInflight = true,
            reason = "SEM_EQUIVALENCIA_FECHAMENTO",
            receipt = LiveInflightReceipt(true, remaining, false, "SEM_EQUIVALENCIA_FECHAMENTO"),
        )
    }
    if (!decision.allowed) {
        val why = decision.deny.joinToString(",").ifEmpty { "RECUSADA" }
        return LiveStopClickPlan(
            waitMs = remaining,
            reuseInflight = false,
            discardInflight = true,
            reason = "REUSO_RECUSADO:$why",
            receipt = LiveInflightReceipt(true, remaining, false, "REUSO_RECUSADO:$why"),
        )
    }
    return LiveStopClickPlan(
        waitMs = remaining,
        reuseInflight = true,
        discardInflight = false,
        reason = "REUSO_OK",
        receipt = LiveInflightReceipt(true, remaining, true, "REUSO_OK"),
    )
}
