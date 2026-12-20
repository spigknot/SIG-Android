package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW7A §2.4 — agenda de UM único motor no modo "ao vivo como prévia".
 *
 * A NPU é serial: nenhuma sessão pode ter dois decodes ao mesmo tempo. Este
 * seam puro registra quem está em voo (`PREVIEW` ou `BLOCK`), recusa o segundo
 * `beginDecode` (incrementando `overlapDetected`, que a telemetria publica) e
 * mede:
 * - passadas de prévia PULADAS em favor de um bloco fechado (não enfileiradas);
 * - maior fila de blocos pendentes;
 * - maior intervalo sem atualizar a tela (publicações de texto);
 * - tempo total de decode de blocos que ocupou a janela da prévia (deslocamento
 *   do relógio da prévia, quando o chamador o contabiliza).
 *
 * A captura e o Parar têm prioridade: o chamador consulta esta agenda ANTES de
 * pedir a próxima passada de prévia e só chama `beginDecode` quando
 * `isDecoding()` é falso. `nowMs` é injetado (relógio monotônico no aparelho,
 * virtual na prova de PC).
 */
class PreviewBlockAgenda(
    private val nowMs: () -> Long = { 0L },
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
    var maxScreenGapMs: Long = 0L
        private set
    var screenUpdateCount: Int = 0
        private set
    private var lastScreenUpdateMs: Long = -1L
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

    /** Publicação de texto na tela: mede o maior intervalo entre atualizações. */
    @Synchronized
    fun noteScreenUpdate() {
        val now = nowMs()
        if (lastScreenUpdateMs >= 0L) {
            val gap = (now - lastScreenUpdateMs).coerceAtLeast(0L)
            if (gap > maxScreenGapMs) maxScreenGapMs = gap
        }
        lastScreenUpdateMs = now
        screenUpdateCount += 1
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
        screenUpdateCount = 0
        lastScreenUpdateMs = -1L
        lastBlockDecodeMs = 0L
        lastSkippedBlockIndex = -1
    }

    companion object {
        const val OWNER_BLOCK: String = "BLOCK"
        const val OWNER_PREVIEW: String = "PREVIEW"
    }
}
