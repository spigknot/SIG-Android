package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import br.gov.sp.pcsp.launcher.LiveSegmentTime

/**
 * ASW4 — `LiveStreamBridge`: ponte **pura** entre o pipeline ao vivo do app e o
 * `LiveStreamCommitter` portado.
 *
 * O pipeline entrega o que já tem — texto do chunk, segmentos REAIS com tempo
 * (`LiveSegmentTime`, ms relativos ao chunk) e o PCM do chunk — e o bridge
 * monta o `PassInput` do contrato (evidências de VAD/silêncio calculadas do PCM
 * com as mesmas fórmulas do harness), mantendo a decisão no núcleo.
 *
 * A produção usa o bridge atrás da chave de laboratório ([LiveStreamingLab]);
 * com a chave desligada nada aqui é consultado e o caminho antigo
 * (`LiveTextCommitter`) segue byte a byte.
 */
class LiveStreamBridge(
    val generation: Int = 1,
    val level: String = "SEGMENT",
    /** ASW5L §3 — chave de variante de teste (default NONE = produto). */
    val mutant: Mutant = Mutant.NONE,
) {
    /** Núcleo portado: uma instância por sessão (geração). */
    val committer = LiveStreamCommitter(generation)

    /** Recibo de cadência por passada (perfil pedido/efetivo + motivo). */
    val cadence = LiveCadenceLedger()

    var passIndex: Int = 0
        private set

    /**
     * Prime um chunk ao vivo.
     *
     * @param text texto do auditor (bruto) — as palavras saem por split de espaço.
     * @param segments segmentos com tempo do chunk (relativos ao início do chunk).
     * @param wsSample amostra absoluta do início da janela.
     * @param weSample amostra absoluta do fim da janela.
     * @param pcm PCM do chunk para VAD/silêncio (null = sem evidência, declarado).
     * @param pcmStartSample amostra absoluta correspondente ao índice 0 de [pcm].
     */
    fun onWindow(
        text: String,
        segments: List<LiveSegmentTime> = emptyList(),
        wsSample: Long,
        weSample: Long,
        reason: Reason = Reason.STREAMING,
        pcm: ShortArray? = null,
        pcmStartSample: Long = 0L,
        decodeHadPad: Boolean = false,
    ): PassResult {
        val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        val segs = segments.map { SegmentTime(it.text, it.t0Ms.toDouble(), it.t1Ms.toDouble()) }
        val evidence: List<Evidence>
        val evidenceAbs: List<Evidence>
        if (pcm != null) {
            val localWs = (wsSample - pcmStartSample).coerceAtLeast(0L)
            val localWe = (weSample - pcmStartSample).coerceAtMost(pcm.size.toLong())
            if (localWe > localWs) {
                // ASW4B — a evidência publicada no contrato tem coordenadas
                // ABSOLUTAS do fluxo (as fórmulas devolvem posições relativas
                // ao array; somar o início absoluto do PCM fecha o furo que
                // deixava a barreira de silêncio deslocada quando o chunk
                // começava depois da amostra 0).
                evidence = liveVadEvidence(pcm, localWs, localWe).map {
                    Evidence(it.kind, it.startSample + pcmStartSample, it.endSample + pcmStartSample)
                }
                evidenceAbs = liveSilenceEvidenceAbs(pcm, localWs, localWe).map {
                    Evidence(it.kind, it.startSample + pcmStartSample, it.endSample + pcmStartSample)
                }
            } else {
                evidence = emptyList()
                evidenceAbs = emptyList()
            }
        } else {
            evidence = emptyList()
            evidenceAbs = emptyList()
        }
        val width = (weSample - wsSample).coerceAtLeast(0L)
        val padSamples = if (decodeHadPad) Contract.STOP_TAIL_PAD_MS * 16L else 0L
        val inp = PassInput(
            generation = generation,
            wsSample = wsSample,
            weSample = weSample,
            words = words,
            segments = segs,
            reason = reason,
            evidence = evidence,
            evidenceAbs = evidenceAbs,
            declaredLevel = level,
            decodeEndSample = weSample + padSamples,
            decodeHadPad = decodeHadPad,
            passIndex = passIndex,
            mutant = mutant,
        )
        if (width <= 0L) {
            // Janela inválida é fato observável, não silêncio: devolve sem tocar no estado.
            return PassResult(dropped = true)
        }
        passIndex += 1
        return committer.onPass(inp)
    }

    /**
     * ASW4B — caminho direto do decodificador de janela: recebe o
     * [LiveWindowDecode] cru (palavras, segmentos e tempos de token) e a
     * evidência já calculada em coordenadas absolutas, e monta o `PassInput`
     * sem re-tokenizar texto. É a ponte que a sessão de produção e o
     * diferencial usam; a geometria/razão continuam sendo do chamador.
     */
    fun onDecode(
        decode: LiveWindowDecode,
        wsSample: Long,
        weSample: Long,
        reason: Reason = Reason.STREAMING,
        decodeEndSample: Long = weSample,
        decodeHadPad: Boolean = false,
        evidence: List<Evidence> = emptyList(),
        evidenceAbs: List<Evidence> = emptyList(),
        passIndex: Int = 0,
    ): PassResult {
        if (weSample <= wsSample) return PassResult(dropped = true)
        val inp = PassInput(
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
            mutant = mutant,
        )
        val r = committer.onPass(inp)
        this.passIndex += 1
        return r
    }

    /** Registra a decisão de cadência da passada corrente (recibo §4.3). */
    fun recordCadence(decision: LiveCadenceDecision) {
        cadence.record(passIndex, decision)
    }

    /** Variante para o pipeline do app: o chunk traz PCM16LE em `ByteArray`. */
    fun onWindow(
        text: String,
        segments: List<LiveSegmentTime>,
        wsSample: Long,
        weSample: Long,
        reason: Reason,
        pcmBytes: ByteArray?,
        pcmStartSample: Long,
        decodeHadPad: Boolean = false,
    ): PassResult = onWindow(
        text = text,
        segments = segments,
        wsSample = wsSample,
        weSample = weSample,
        reason = reason,
        pcm = pcmBytes?.let { b ->
            val out = ShortArray(b.size / 2)
            for (i in out.indices) {
                out[i] = ((b[2 * i].toInt() and 0xFF) or ((b[2 * i + 1].toInt() and 0xFF) shl 8)).toShort()
            }
            out
        },
        pcmStartSample = pcmStartSample,
        decodeHadPad = decodeHadPad,
    )

    /** Texto confirmado (fonte de verdade quando a chave de lab está ligada). */
    fun committedText(): String = committer.committedText()    /** Texto provisório corrente (nunca publicado como integral). */
    fun provisionalText(): String = committer.provisionalText()

    /**
     * `Parar`: congela o estado, decide o terminal e devolve o recibo tipado.
     * Igual ao núcleo: `lostSamples`/`pendingSpool` > 0 viram `ERROR`.
     */
    fun stop(
        lostSamples: Long? = null,
        pendingSpoolSamples: Long = 0L,
        clickToTerminalS: Double = 0.0,
        finalPass: LiveFinalPassInfo? = null,
        inflight: LiveInflightReceipt = LiveInflightReceipt.absent(),
        coverageGaps: Int = 0,
    ): LiveStopReceipt {
        committer.finalize(lostSamples, pendingSpoolSamples)
        return committer.receipt(clickToTerminalS, finalPass, inflight, coverageGaps)
    }

    /** Cancelamento do usuário. */
    fun cancel(): JobTerminalState = committer.cancel()

    /** Perfil efetivo que o governador deve usar nesta passada (rota × térmica). */
    fun cadenceFor(
        requested: LiveCadenceProfile,
        route: LiveRouteCost,
        thermal: LiveThermalReading = LiveThermalReading.unavailable(),
    ): LiveCadenceDecision {
        val d = LiveStreamingGovernor.decide(requested, route, thermal)
        recordCadence(d)
        return d
    }
}
