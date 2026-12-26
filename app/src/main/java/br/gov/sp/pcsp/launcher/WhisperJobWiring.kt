package br.gov.sp.pcsp.launcher

/**
 * INT-6A §3 — encanamento puro do job de primeiro plano dos fluxos novos do
 * Whisper (arquivo/lote na Transcrição e ao vivo na Ocorrência).
 *
 * Tres decisões, sem Android:
 *  - nome do terminal do ao vivo a partir do desfecho real (sucesso, parcial,
 *    sem fala, falha, cancelamento) — nunca um terminal inventado;
 *  - nome do terminal do lote (cancelado/falha/sucesso);
 *  - aceite do cancelamento vindo da notificação: só a geração dona e ativa
 *    aceita, e o aceite CHAMA o cancelamento real do trabalho (não é no-op).
 *
 * Quem chama (a Activity) continua obrigado a registrar/remover o encaminhador
 * e a chamar `finishJob` no serviço, no par da admissão.
 */
object WhisperJobWiring {

    /** Terminal do ao vivo conforme o desfecho e se a sessão era definitiva. */
    fun liveTerminal(definitive: Boolean, outcome: TranscriptionOutcome): String = when {
        !definitive -> "CANCELLED"
        outcome.status == TranscriptionOutcome.Status.CANCELLED -> "CANCELLED"
        outcome.status == TranscriptionOutcome.Status.FAILURE -> "ERROR"
        outcome.partial -> "PARTIAL"
        outcome.status == TranscriptionOutcome.Status.NO_SPEECH -> "NO_SPEECH"
        else -> "SUCCESS"
    }

    /** Terminal do lote de arquivo conforme o desfecho do worker. */
    fun batchTerminal(cancelRequested: Boolean, failed: Boolean = false): String = when {
        failed -> "ERROR"
        cancelRequested -> "CANCELLED"
        else -> "SUCCESS"
    }

    /**
     * Aceite do cancelamento do ao vivo. Devolve `true` só quando [generation]
     * é o [token] dono e a sessão está [active]; nesse caso CHAMA [stop].
     */
    fun liveCancel(generation: Long, token: Long, active: Boolean, stop: () -> Unit): Boolean {
        if (!active || generation != token) return false
        stop()
        return true
    }

    /**
     * Aceite do cancelamento do lote. Devolve `true` só quando [generation] é
     * o [token] dono; nesse caso CHAMA [cancel].
     */
    fun batchCancel(generation: Long, token: Long, cancel: () -> Unit): Boolean {
        if (generation != token) return false
        cancel()
        return true
    }
}
