package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW4 — chave de laboratório que seleciona o caminho novo do contrato ao vivo.
 *
 * **Desligada por padrão** (ESPEC §2.2): enquanto estiver desligada, a produção
 * usa `LiveTextCommitter`/`LiveRepairPass`/pipeline atuais, sem alteração de
 * comportamento. Ligada, a sessão ao vivo passa a usar `LiveStreamCommitter`.
 *
 * A chave é um fato de configuração do aparelho (SharedPreferences), não um
 * `BuildConfig`: o mesmo APK pode ligar/desligar o caminho para a prova no
 * aparelho sem recompilar, e o padrão seguro é sempre `false`.
 */
object LiveStreamingLab {

    /** Chave gravada em SharedPreferences (booleana). */
    const val PREF_KEY: String = "live_stream_committer_enabled"

    /** Valor de fábrica: o caminho antigo continua no comando. */
    const val DEFAULT_ENABLED: Boolean = false

    /** Interpreta o valor lido (ausente = padrão de fábrica). */
    fun enabled(stored: Boolean?): Boolean = stored ?: DEFAULT_ENABLED

    /** Forma estável para recibo/log. */
    fun stateLabel(enabled: Boolean): String = if (enabled) "ligada" else "desligada"
}
