package br.gov.sp.pcsp.launcher

/**
 * ASW7D §4.3/§4.4 — decisões PURAS do driver do laboratório:
 *
 * - abrir a tela do lab SEM extra `scenario` NÃO inicia sessão nenhuma
 *   (antes o default era `s1`); só um cenário explícito executa;
 * - o fim do lab no EOF natural usa os EVENTOS `preview_final_completo` ou
 *   `live_stream_terminal`, não o prefixo do status da tela;
 * - o "Streaming emulado" nos cenários de lab é sempre explícito: o controle
 *   (P3) grava `false`; as células de prévia gravam `true` pelo extra.
 */
object LabScenarioGate {

    /** Há cenário explícito para executar? */
    fun deveExecutar(scenarioExtra: String?): Boolean = !scenarioExtra.isNullOrBlank()

    /** ASW7D §4.3 — o conjunto de eventos observados já traz um terminal do ao vivo? */
    fun encerrarPorEvento(eventos: List<String>): Boolean =
        eventos.any { it == "preview_final_completo" || it == "live_stream_terminal" }

    /**
     * ASW7E4 §2.2 — no Streaming emulado, o fim do lab é só o
     * `preview_final_completo` (depois do T2); incluir o `live_stream_terminal`
     * encerrava no T1 e gravava o texto parcial no `fulltext`.
     */
    fun eventosDeFim(preview: Boolean): String =
        if (preview) "preview_final_completo" else "preview_final_completo|live_stream_terminal"

    /** Valor gravado na preferência do "Streaming emulado" pelos cenários. */
    fun preferenciaStreamingEmulado(previewExtra: Boolean?): Boolean = previewExtra ?: false
}
