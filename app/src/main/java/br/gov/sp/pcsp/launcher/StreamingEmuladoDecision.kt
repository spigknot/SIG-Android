package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmission

/**
 * ADENDOS ASW7D-01 §2.2 e ASW7D-02 — decisão pura do modo **"Streaming
 * emulado"** na sessão ao vivo, para a tela e para o recibo.
 *
 * Regras (prevalência do ADENDO 02/01):
 * - marcado por padrão (`preferência gravada` ausente → `true`);
 * - preferência gravada vence o default;
 * - marcado só **pede** o modo; ele só é **liberado** quando a admissão por
 *   rota diz `disponivel`;
 * - rota indisponível ou `NAO_MEDIDO` mantém o pedido no recibo, com o motivo
 *   e a marca de bloqueado pela rota, e a sessão roda o ao vivo atual;
 * - **nunca** troca a rota para encaixar o modo (a rota é a escolhida).
 *
 * Sem Android, sem I/O e sem relógio.
 */
data class StreamingEmuladoDecision(
    /** Preferência efetiva (gravada ou default). */
    val preferencia: Boolean,
    /** O seletor de modelo é Whisper local (a opção existe na tela). */
    val modeloSuportado: Boolean,
    /** O usuário pediu o modo (preferência marcada e opção visível). */
    val pedido: Boolean,
    /** A admissão por rota liberou o modo nesta sessão. */
    val liberado: Boolean,
    /** O pedido existe, mas a rota não liberou o modo. */
    val bloqueadoPelaRota: Boolean,
    /** Motivo/fonte da admissão para tela e recibo (sempre preenchido quando há modelo). */
    val motivo: String,
) {
    companion object {
        /**
         * [preferenciaGravada] `null` = ausente (vale o default do ADENDO 01).
         * [admissao] é a decisão da rota para (modelo, rota) escolhidos.
         */
        fun decidir(
            preferenciaGravada: Boolean?,
            modelLabel: String?,
            admissao: PreviewBlockAdmission,
        ): StreamingEmuladoDecision {
            val preferencia = WhisperPreviewModeSettings.enabled(preferenciaGravada)
            val modeloSuportado = WhisperPreviewModeSettings.shouldShow(modelLabel)
            val pedido = modeloSuportado && preferencia
            val liberado = pedido && admissao.available
            val motivo = if (modeloSuportado) admissao.displayText() else ""
            return StreamingEmuladoDecision(
                preferencia = preferencia,
                modeloSuportado = modeloSuportado,
                pedido = pedido,
                liberado = liberado,
                bloqueadoPelaRota = pedido && !admissao.available,
                motivo = motivo,
            )
        }
    }

    /** Campos estáveis do recibo (`live_stream_terminal`). */
    fun receiptFields(): String =
        "\"streaming_emulado_pedido\":$pedido," +
            "\"streaming_emulado_liberado\":$liberado," +
            "\"streaming_emulado_bloqueado_pela_rota\":$bloqueadoPelaRota," +
            "\"streaming_emulado_motivo\":\"${motivo.replace("\\", "\\\\").replace("\"", "\\\"")}\""
}
