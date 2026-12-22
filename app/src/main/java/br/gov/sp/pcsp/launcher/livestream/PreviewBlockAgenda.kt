package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW7A §2.4 + ASW7E3 §2.2 — agenda de UM único motor no modo "ao vivo como
 * prévia".
 *
 * A NPU é serial: nenhuma sessão pode ter dois decodes ao mesmo tempo. Este
 * seam puro registra quem está em voo (`PREVIEW` ou `BLOCK`), recusa o segundo
 * `beginDecode` (incrementando `overlapDetected`, que a telemetria publica) e
 * mede:
 * - passadas de prévia PULADAS em favor de um bloco fechado (não enfileiradas);
 * - maior fila de blocos pendentes;
 * - maior intervalo entre MUDANÇAS DO TEXTO VISÍVEL (publicação sem mudança
 *   não conta), em tempo de relógio (`maxScreenGapMs`) e em tempo de fala
 *   (`maxScreenSpeechGapMs`, sem o silêncio — é o critério de ≤ 5 s);
 * - quantas vezes o texto visível encolheu e por quanto tempo (total e maior);
 * - tempo total de decode de blocos que ocupou a janela da prévia (deslocamento
 *   do relógio da prévia, quando o chamador o contabiliza).
 *
 * [speechMs] é um relógio monotônico de FALA (avança só enquanto o áudio tem
 * fala). O [PreviewBlockSession] o liga aos quadros de fala do segmentador. A
 * captura e o Parar têm prioridade: o chamador consulta esta agenda ANTES de
 * pedir a próxima passada de prévia e só chama `beginDecode` quando
 * `isDecoding()` é falso. `nowMs` é injetado (relógio monotônico no aparelho,
 * virtual na prova de PC).
 */
class PreviewBlockAgenda(
    private val nowMs: () -> Long = { 0L },
    private val speechMs: () -> Long = { 0L },
) {
    /** Quem ocupa o motor agora. */
    @Volatile var inFlight: String? = null
        private set
    @Volatile var inFlightSinceMs: Long = 0L
        private set

    var overlapDetected: Int = 0
        private set
    var skippedPreviewCount: Int = 0
        private set
    var maxPendingQueue: Int = 0
        private set
    var blockDecodeTotalMs: Long = 0L
        private set
    var previewDecodeTotalMs: Long = 0L
        private set

    /** Maior intervalo de relógio entre duas mudanças do texto visível. */
    var maxScreenGapMs: Long = 0L
        private set

    /** Maior intervalo de FALA entre duas mudanças do texto visível (≤ 5 s é o critério). */
    var maxScreenSpeechGapMs: Long = 0L
        private set

    /** Quantas vezes o texto visível ficou mais curto que o anterior. */
    var screenShrinkCount: Int = 0
        private set

    /** Soma das durações em que o texto visível ficou abaixo do último tamanho pré-encolhimento. */
    var screenShrinkTotalMs: Long = 0L
        private set

    /** Maior duração contínua de texto encolhido. */
    var screenShrinkMaxMs: Long = 0L
        private set

    /** Número de mudanças do texto visível (publicações idênticas não contam). */
    var screenUpdateCount: Int = 0
        private set
    private var lastScreenUpdateMs: Long = -1L
    private var lastScreenSpeechMs: Long = 0L
    private var lastScreenText: String? = null
    private var screenStarted: Boolean = false
    private var shrinkStartMs: Long = -1L
    private var shrinkBaselineLen: Int = 0
    private var lastBlockDecodeMs: Long = 0L

    /** Tenta ocupar o motor; `false` significa que já há decode em voo. */
    @Synchronized
    fun beginDecode(owner: String): Boolean {
        if (inFlight != null) {
            overlapDetected += 1
            return false
        }
        inFlight = owner
        inFlightSinceMs = nowMs()
        return true
    }

    /** Libera o motor e contabiliza a duração por dono. */
    @Synchronized
    fun endDecode() {
        val owner = inFlight ?: return
        val elapsed = (nowMs() - inFlightSinceMs).coerceAtLeast(0L)
        if (owner == OWNER_BLOCK) {
            blockDecodeTotalMs += elapsed
            lastBlockDecodeMs = elapsed
        } else {
            previewDecodeTotalMs += elapsed
        }
        inFlight = null
        inFlightSinceMs = 0L
    }

    @Synchronized
    fun isDecoding(): Boolean = inFlight != null

    @Synchronized
    fun noteQueue(pending: Int) {
        if (pending > maxPendingQueue) maxPendingQueue = pending
    }

    /** Marca uma passada de prévia não pedida porque um bloco fechado tinha prioridade. */
    @Synchronized
    fun notePreviewSkipped(blockIndex: Int, pending: Int) {
        skippedPreviewCount += 1
        noteQueue(pending)
        lastSkippedBlockIndex = blockIndex
    }

    var lastSkippedBlockIndex: Int = -1
        private set

    /**
     * Baseline da tela no início da sessão: o texto visível começa vazio. A
     * primeira mudança já conta o intervalo desde aqui (inclusive se a primeira
     * hipótese/texto final demorar). Idempotente.
     */
    @Synchronized
    fun noteScreenStart() {
        if (screenStarted) return
        screenStarted = true
        lastScreenUpdateMs = nowMs()
        lastScreenSpeechMs = speechMs()
        lastScreenText = ""
        shrinkStartMs = -1L
        shrinkBaselineLen = 0
    }

    /**
     * Registra o texto visível ATUAL. Só há mudança quando o texto é diferente
     * do anterior; publicações idênticas (inclusive de estilo) não resetam nem
     * medem intervalo.
     */
    @Synchronized
    fun noteScreenUpdate(visibleText: String) {
        if (!screenStarted) {
            noteScreenStart()
            lastScreenText = visibleText
            return
        }
        if (visibleText == lastScreenText) return
        val now = nowMs()
        val speechNow = speechMs()
        if (lastScreenUpdateMs >= 0L) {
            val gap = (now - lastScreenUpdateMs).coerceAtLeast(0L)
            if (gap > maxScreenGapMs) maxScreenGapMs = gap
            val speechGap = (speechNow - lastScreenSpeechMs).coerceAtLeast(0L)
            if (speechGap > maxScreenSpeechGapMs) maxScreenSpeechGapMs = speechGap
        }
        val previous = lastScreenText
        if (previous != null && visibleText.length < previous.length) {
            screenShrinkCount += 1
            if (shrinkStartMs < 0L) {
                shrinkStartMs = now
                shrinkBaselineLen = previous.length
            }
        }
        if (shrinkStartMs >= 0L && visibleText.length >= shrinkBaselineLen) {
            closeShrinkLocked(now)
        }
        lastScreenText = visibleText
        lastScreenUpdateMs = now
        lastScreenSpeechMs = speechNow
        screenUpdateCount += 1
    }

    /**
     * Encerra a medida da tela (terminal): fecha o encolhimento ainda aberto. O
     * intervalo final sem mudança não é contado — a sessão acabou e o terminal
     * publica o texto final.
     */
    @Synchronized
    fun finishScreen() {
        if (shrinkStartMs >= 0L) closeShrinkLocked(nowMs())
    }

    private fun closeShrinkLocked(now: Long) {
        val duration = (now - shrinkStartMs).coerceAtLeast(0L)
        screenShrinkTotalMs += duration
        if (duration > screenShrinkMaxMs) screenShrinkMaxMs = duration
        shrinkStartMs = -1L
        shrinkBaselineLen = 0
    }

    /** Último decode de bloco medido (ms), para estimativa da regra do Parar. */
    @Synchronized
    fun lastBlockMs(): Long = lastBlockDecodeMs

    @Synchronized
    fun reset() {
        inFlight = null
        inFlightSinceMs = 0L
        overlapDetected = 0
        skippedPreviewCount = 0
        maxPendingQueue = 0
        blockDecodeTotalMs = 0L
        previewDecodeTotalMs = 0L
        maxScreenGapMs = 0L
        maxScreenSpeechGapMs = 0L
        screenShrinkCount = 0
        screenShrinkTotalMs = 0L
        screenShrinkMaxMs = 0L
        screenUpdateCount = 0
        lastScreenUpdateMs = -1L
        lastScreenSpeechMs = 0L
        lastScreenText = null
        screenStarted = false
        shrinkStartMs = -1L
        shrinkBaselineLen = 0
        lastBlockDecodeMs = 0L
        lastSkippedBlockIndex = -1
    }

    companion object {
        const val OWNER_BLOCK: String = "BLOCK"
        const val OWNER_PREVIEW: String = "PREVIEW"
    }
}
