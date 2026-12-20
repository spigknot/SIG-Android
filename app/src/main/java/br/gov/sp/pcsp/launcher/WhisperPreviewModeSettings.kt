package br.gov.sp.pcsp.launcher

/**
 * ASW7A §2.1 — preferência e texto do modo "ao vivo como prévia".
 *
 * A tela que escolhe o modelo de streaming local é a **WhisperActivity**
 * (`button_model` → `showModelMenu`): ela lista os modelos Whisper locais
 * (Tiny, Base, Small, Large V3 Turbo) e a rota (whisper.cpp ou ORT). O seletor
 * de `activity_model_settings.xml` (`stt_stream_selector`, microfone vermelho
 * do RemoteStt) só tem os Nemotron locais e modelos remotos — não lista Whisper
 * local — e a seção de cadência de `LocalAsrModelsActivity` é o perfil de
 * passada da prévia, não o seletor de modelo. A checkbox fica na WhisperActivity,
 * ao lado do seletor do modelo local do microfone vermelho, e aparece quando há
 * um modelo Whisper local selecionado (qualquer um dos quatro, em qualquer rota).
 *
 * Chave nova em `SharedPreferences("whisper")`, default **false** (comportamento
 * atual intacto quando desmarcada).
 */
object WhisperPreviewModeSettings {
    const val PREF_NAME: String = "whisper"
    const val KEY: String = "live_preview_blocks_enabled"
    const val DEFAULT: Boolean = false
    const val LABEL: String = "Ao vivo como prévia"

    /**
     * Texto pedido na decisão, com a única qualificação necessária para ser
     * fiel ao comportamento: o bloco também fecha no teto de 20 s, no Parar e
     * no fim do áudio (não só na pausa seguinte).
     */
    const val HELP: String =
        "a tela mostra a fala como prévia; o texto final de cada trecho chega na pausa seguinte " +
            "(ou no teto de 20 s, no Parar e no fim do áudio)"

    /** Valor persistido: ausente = default de fábrica (false). */
    fun enabled(stored: Boolean?): Boolean = stored ?: DEFAULT

    /**
     * A checkbox só aparece quando o modelo de streaming selecionado é um
     * Whisper local (o seletor da WhisperActivity só contém Whisper local; um
     * rótulo vazio/nulo = nenhum modelo selecionado).
     */
    fun shouldShow(selectedModelLabel: String?): Boolean = !selectedModelLabel.isNullOrBlank()

    /** Forma estável para log/recibo. */
    fun stateLabel(enabled: Boolean): String = if (enabled) "marcada" else "desmarcada"
}
