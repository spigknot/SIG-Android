package br.gov.sp.pcsp.launcher

/** Politica de controles da Ocorrencia (§7): canal por microfone e painel.
 *
 * O botao branco sempre resolve `WHITE_REST` e o vermelho `RED_STREAM` —
 * nunca a selecao do outro microfone nem a do lote. O painel de opcoes so
 * escolhe o que esta sendo configurado (padrao branco) e, durante um job,
 * mostra o canal ativo. Rotas locais ocultam opcoes so dos remotos sem
 * apagar preferencias.
 */
object SttControlPolicy {

    /** Canal de microfone disparado pelo botao. */
    enum class MicChannel { WHITE_REST, RED_STREAM }

    /** Opcoes de provedor exibiveis no painel. */
    enum class ProviderOption { LANGUAGE, DIARIZE, KEYWORDS, TIMESTAMPS, HELP }

    fun channelForMic(isWhiteButton: Boolean): MicChannel =
        if (isWhiteButton) MicChannel.WHITE_REST else MicChannel.RED_STREAM

    /** Painel efetivo: o canal ativo vence; em repouso vale o selecionado. */
    fun optionsChannel(
        selected: MicChannel?,
        active: MicChannel?
    ): MicChannel = active ?: selected ?: MicChannel.WHITE_REST

    /** Opcoes visiveis: locais nao expoem idioma/diarizacao/keywords remotos. */
    fun visibleOptions(isLocal: Boolean): Set<ProviderOption> =
        if (isLocal) {
            emptySet()
        } else {
            setOf(
                ProviderOption.LANGUAGE,
                ProviderOption.DIARIZE,
                ProviderOption.KEYWORDS,
                ProviderOption.TIMESTAMPS,
                ProviderOption.HELP
            )
        }

    /** Dependencia de rede por acao: local nunca exige servidor/API. */
    fun requiresNetwork(kind: LocalAsrCatalog.Kind): Boolean =
        kind == LocalAsrCatalog.Kind.SERVER || kind == LocalAsrCatalog.Kind.API
}
