package br.gov.sp.pcsp.launcher

import java.io.Closeable

/**
 * INT-2 §2.2 — estado terminal de um bloco na trilha final do Whisper.
 *
 * Espelha [br.gov.sp.pcsp.launcher.livestream.PreviewBlockState] no recorte
 * terminal: um bloco só é publicado como "final" quando está resolvido.
 */
enum class BlockTerminal { SUCCESS, NO_SPEECH, PARTIAL, FAILED, CANCELLED }

/**
 * INT-2 §2.2 / desenho §5.2 — atualizações monotônicas da sessão ao vivo,
 * independentes de tela e de motor.
 *
 * Ordem de entrega do Whisper (na MESMA thread): texto da tela, blocos finais
 * em ordem de áudio, T1 (uma vez, no Parar) e T2 (uma vez, com o texto final
 * completo). Se não há pendência de conclusão, T1 e T2 saem com o mesmo texto.
 */
interface PreviewSink {
    /** Prévia do bloco aberto (opcional; o Whisper usa [onDisplayText]). */
    fun onProvisionalPreview(previewId: Long, text: String, startMs: Long?, endMs: Long?) {}

    /** Texto da tela já composto por [PreviewModeDisplay]. */
    fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {}

    /** Bloco final, com posição em amostras e estado terminal. */
    fun onFinalBlock(
        blockId: Long,
        text: String,
        startMs: Long,
        endMs: Long,
        terminal: BlockTerminal,
    )

    /** T1 (Parar): emitido uma única vez. [t1] é o resultado até aqui. */
    fun onConclusionPending(t1: TranscriptionOutcome) {}

    /** T2: emitido uma única vez com o texto final completo. */
    fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long)

    /**
     * INT-2B §2.7 — falha imediata da rota (ex.: NPU) num trecho: o trecho sai
     * parcial com [reason] e a sessão segue na mesma rota. Método opcional;
     * quem não o implementa ignora o aviso. O aviso chega na thread da sessão.
     */
    fun onRouteFailure(route: String, reason: String) {}

    /**
     * Aviso da rota (diferente de falha): trecho refeito na CPU por limite do
     * modelo, com o intervalo e o motivo. Método opcional; quem não o
     * implementa ignora o aviso.
     */
    fun onRouteNotice(route: String, reason: String) {}
}

/**
 * INT-2 §2.2 — contrato de sessão ao vivo que a tela usa sem saber o motor.
 *
 * - [offer] entrega PCM16 16 kHz e devolve `true` só quando o áudio foi
 *   aceito (a sessão nunca segura o microfone);
 * - [setPaused] liga/desliga a pausa: áudio pausado não entra na sessão e os
 *   blocos seguem contíguos;
 * - [stop] devolve o T1 (uma vez) sem cancelar a conclusão em curso; o texto
 *   completo chega pelo T2. **Pode esperar**: não chame na thread da tela;
 * - [requestCancel] pede o cancelamento SEM bloquear (seguro na thread da
 *   tela) e [cancel] é a variante que espera o terminal;
 * - [setPreviewSink] liga o sink de atualizações; quem chega depois recebe o
 *   texto atual e os terminais já emitidos, uma vez cada;
 * - [close] libera motor, arquivos temporários e reserva; idempotente. **Também
 *   pode esperar**: não chame na thread da tela. Ao sair da tela, use
 *   [requestCancel]; a sessão libera tudo sozinha no fim do worker.
 */
interface LocalAsrLive : Closeable {
    fun offer(pcm: ShortArray): Boolean
    fun setPaused(paused: Boolean)
    fun stop(): TranscriptionOutcome
    fun cancel(): TranscriptionOutcome

    /** INT-2A §2.11 — pedido de cancelamento não bloqueante (thread da tela). */
    fun requestCancel()

    fun setPreviewSink(sink: PreviewSink?)
    override fun close()
}
