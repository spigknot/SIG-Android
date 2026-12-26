package br.gov.sp.pcsp.launcher

/**
 * ASW7A §2.1 + ADENDO ASW7D-01 §1/§2 — preferência e texto do modo
 * **"Streaming emulado"** (nome anterior, "Ao vivo como prévia", saiu da
 * interface).
 *
 * A tela que escolhe o modelo de streaming local é o seletor vermelho de
 * Configurações (`ModelSettingsActivity`, `stt_stream_selector`): ele lista os
 * modelos Whisper locais (Tiny, Base, Small, Large V3 Turbo) com rota pronta e
 * os demais modelos locais/remotos elegíveis. A checkbox "Streaming emulado"
 * fica ao lado desse seletor (`stt_whisper_emulated`) e aparece quando há um
 * modelo Whisper local selecionado (qualquer um dos quatro, em qualquer rota).
 * INT-5 §5: a página antiga (`WhisperActivity`) é só do laboratório
 * (`src/whisperlab`).
 *
 * Chave em `SharedPreferences("whisper")`, **default true** (ADENDO 01 §2.1):
 * marcado por padrão só **liga o modo** quando a admissão por rota disser
 * DISPONIVEL; rota indisponível/NAO_MEDIDO mantém a checkbox desabilitada com o
 * motivo e a sessão roda o ao vivo atual, sem troca silenciosa de rota. A
 * preferência gravada vence o default (quem desmarcou continua desmarcado) e a
 * checkbox desabilitada por rota não apaga a escolha.
 */
object WhisperPreviewModeSettings {
    const val PREF_NAME: String = "whisper"
    const val KEY: String = "live_preview_blocks_enabled"
    const val DEFAULT: Boolean = true
    const val LABEL: String = "Streaming emulado"

    /**
     * Texto pedido na decisão, com a única qualificação necessária para ser
     * fiel ao comportamento: o bloco também fecha no teto de 20 s, no Parar e
     * no fim do áudio (não só na pausa seguinte).
     */
    const val HELP: String =
        "a tela mostra a fala como prévia; o texto final de cada trecho chega na pausa seguinte " +
            "(ou no teto de 20 s, no Parar e no fim do áudio)"

    /** Valor persistido: ausente = default de fábrica (true, ADENDO 01 §2.1). */
    fun enabled(stored: Boolean?): Boolean = stored ?: DEFAULT

    /**
     * A checkbox só aparece quando o modelo de streaming selecionado é um
     * Whisper local (id de catálogo do Whisper; vazio/nulo = nenhum modelo
     * selecionado).
     */
    fun shouldShow(selectedModelLabel: String?): Boolean = !selectedModelLabel.isNullOrBlank()

    /** Forma estável para log/recibo. */
    fun stateLabel(enabled: Boolean): String = if (enabled) "marcada" else "desmarcada"
}
