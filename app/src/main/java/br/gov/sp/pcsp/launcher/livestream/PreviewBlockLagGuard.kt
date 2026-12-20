package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW7A2 §2.3 — **guarda de atraso** do modo "ao vivo como prévia".
 *
 * Mesmo numa rota admitida, a trilha final pode ficar atrás da captura (fila
 * de blocos, térmica, variação da NPU). Quando a trilha fica mais de
 * [MAX_BLOCKS_BEHIND] blocos **ou** mais de [MAX_LAG_MS] atrás da captura, a
 * prévia volta a ter vez: alterna-se um turno de bloco e uma passada de prévia
 * elegível, de modo que a tela nunca fique mais de [MAX_SCREEN_GAP_MS] sem
 * atualizar. Nada é descartado: blocos e prévias continuam todos.
 *
 * Em sessão forçada (rota NÃO admitida, admissão indisponível), o turno de
 * bloco é SEMPRE limitado a [FORCED_TURN_AUDIO_MS] de áudio (2,0 s × 1,2 =
 * 2,4 s ≤ 2,5 s do orçamento do Parar e ≤ 5 s na tela no cenário
 * pré-registrado da rota lenta); o restante é decodificado nos turnos
 * seguintes, com o texto acumulado (sem perda). Em rota admitida o bloco
 * inteiro (≤ 2,5 s) é um turno.
 *
 * Sem Android, sem I/O e sem relógio: puro e determinístico. Os contadores
 * (episódios de atraso, atraso máximo, prévias por alternância, turnos
 * fatiados) vão para o recibo (`live_preview_blocks_terminal`).
 */
class PreviewBlockLagGuard(
    private val maxBlocksBehind: Int = MAX_BLOCKS_BEHIND,
    private val maxLagMs: Long = MAX_LAG_MS,
    private val forcedTurnAudioSamples: Long = FORCED_TURN_AUDIO_MS * 16L,
) {
    /** Decisão de um passo de agendamento. */
    data class Decision(
        val lagging: Boolean,
        val lagMs: Long,
        val blocksBehind: Int,
        /** `true` ⇒ se a prévia estiver elegível, ela roda antes do próximo bloco. */
        val preferPreview: Boolean,
        /** Limite de amostras do turno de bloco (bloco inteiro fora da guarda). */
        val maxTurnSamples: Long,
        /** `true` no primeiro passo em que o atraso passa dos limites. */
        val enteredLag: Boolean,
    )

    var lagEpisodes: Int = 0
        private set
    var maxObservedLagMs: Long = 0L
        private set
    var previewTurnsByGuard: Int = 0
        private set
    var slicedBlockTurns: Int = 0
        private set
    private var wasLagging = false
    private var lastTurnWasPreview = false

    /**
     * Avalia o atraso e devolve a decisão do próximo turno:
     * - atraso em ms = `(amostras capturadas − fim do áudio resolvido) / 16`;
     * - dispara com `blocosAbertos > maxBlocksBehind` ou `atrasoMs > maxLagMs`.
     */
    fun decide(
        capturedSamples: Long,
        resolvedEndSamples: Long,
        unresolvedBlocks: Int,
        admissionAvailable: Boolean,
    ): Decision {
        val lagMs = ((capturedSamples - resolvedEndSamples).coerceAtLeast(0L) * 1000L) / 16_000L
        if (lagMs > maxObservedLagMs) maxObservedLagMs = lagMs
        val lagging = unresolvedBlocks > maxBlocksBehind || lagMs > maxLagMs
        val entered = lagging && !wasLagging
        if (entered) lagEpisodes += 1
        wasLagging = lagging
        val preferPreview = lagging && !lastTurnWasPreview
        // ASW7A2 §2.3 — rota forçada (não admitida) fatia desde o primeiro
        // turno; rota admitida decodifica o bloco inteiro (≤ 2,5 s).
        val maxTurnSamples = if (!admissionAvailable) forcedTurnAudioSamples else Long.MAX_VALUE
        return Decision(lagging, lagMs, unresolvedBlocks, preferPreview, maxTurnSamples, entered)
    }

    /** Registra que uma passada de prévia rodou por causa da alternância da guarda. */
    fun notePreviewTurn() {
        previewTurnsByGuard += 1
        lastTurnWasPreview = true
    }

    /** Registra um turno de bloco (inteiro ou fatiado) concluído. */
    fun noteBlockTurn(sliced: Boolean) {
        lastTurnWasPreview = false
        if (sliced) slicedBlockTurns += 1
    }

    fun reset() {
        lagEpisodes = 0
        maxObservedLagMs = 0L
        previewTurnsByGuard = 0
        slicedBlockTurns = 0
        wasLagging = false
        lastTurnWasPreview = false
    }

    companion object {
        /** Atraso em blocos abertos que dispara a alternância (pré-registrado). */
        const val MAX_BLOCKS_BEHIND: Int = 2
        /** Atraso em tempo que dispara a alternância (pré-registrado: 40 s). */
        const val MAX_LAG_MS: Long = 40_000L
        /** Intervalo máximo sem atualizar a tela exigido na prova (5 s). */
        const val MAX_SCREEN_GAP_MS: Long = 5_000L
        /** Limite de áudio por turno de bloco em rota forçada/não admitida (2,0 s). */
        const val FORCED_TURN_AUDIO_MS: Long = 2_000L
    }
}
