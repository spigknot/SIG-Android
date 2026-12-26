package br.gov.sp.pcsp.launcher

/**
 * ADENDOS ASW7D-01/02 — **escolha lembrada** do "Streaming emulado".
 *
 * O seam é puro (sem Android) e recebe leitura/escrita por funções: a
 * `WhisperActivity` o liga ao `SharedPreferences("whisper")` (chave
 * [WhisperPreviewModeSettings.KEY]) e os testes usam um armazenamento em memória
 * que sobrevive à "recriação" do objeto, provando o que importa:
 * - sem preferência gravada → `true` (default do ADENDO 01);
 * - cada toque do usuário grava a escolha;
 * - a escolha gravada vence o default nas próximas sessões e depois de
 *   reiniciar o processo;
 * - a checkbox desabilitada por rota não chama [grave] — a escolha não é
 *   apagada.
 *
 * O armazenamento real continua sendo a chave existente
 * `live_preview_blocks_enabled`; nenhuma chave nova é criada.
 */
object StreamingEmuladoPreference {
    /**
     * Acesso ao armazenamento (o chamador passa as três operações do
     * `SharedPreferences`; o contêiner decide a persistência real).
     */
    class Store(
        private val hasStored: () -> Boolean,
        private val readStored: () -> Boolean,
        private val writeStored: (Boolean) -> Unit,
    ) {
        /** Valor efetivo: gravado vence; ausente = default `true`. */
        fun current(): Boolean =
            if (hasStored()) readStored() else WhisperPreviewModeSettings.DEFAULT

        /** Toque do usuário: grava SEMPRE a escolha (true ou false). */
        fun userToggled(checked: Boolean) {
            writeStored(checked)
        }
    }

    /** Conveniência estática para o mesmo contrato (e testes sem Android). */
    fun effective(hasStored: Boolean, stored: Boolean): Boolean =
        if (hasStored) stored else WhisperPreviewModeSettings.DEFAULT
}
