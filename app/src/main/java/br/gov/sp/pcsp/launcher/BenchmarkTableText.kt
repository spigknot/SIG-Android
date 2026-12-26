package br.gov.sp.pcsp.launcher

/**
 * INT-5 §2 — textos da tabela do benchmark, puros e testáveis em JVM.
 *
 * **§2.1 — uma sugestão só para o Whisper.** Quando o vencedor é uma rota do
 * Whisper, o número de threads do Whisper é o mesmo em todas as rotas dele:
 * a linha genérica "Sugestão: <modelo> · N threads" não aparece junto com a
 * linha "Sugestão Whisper: N threads — valem para todas as rotas do Whisper";
 * fica só a do Whisper. Os demais modelos continuam com a linha de sempre (e,
 * se houver sugestão do Whisper, ela vem em seguida, porque vale para outra
 * família de modelos).
 *
 * **§2.3 — coluna do streaming.** No streaming o Whisper mede o custo do
 * bloco de 20 s; a terceira coluna da seção dele diz "Bloco de 20 s" em vez
 * de "1º token". Os outros modelos e a tabela offline não mudam.
 *
 * Sem Android, sem I/O e sem relógio.
 */
object BenchmarkTableText {

    const val FIRST_TOKEN_COLUMN = "1º token"
    const val BLOCK_20S_COLUMN = "Bloco de 20 s"
    const val NO_VALID_MEASUREMENT = "Nenhuma medição válida para recomendar."

    /** Rótulo da 3ª coluna de uma seção da tabela streaming. */
    fun streamingThirdColumn(routeId: String): String =
        if (WhisperBenchmarkIds.isWhisperRoute(routeId)) BLOCK_20S_COLUMN else FIRST_TOKEN_COLUMN

    /**
     * Linhas de sugestão do topo da tabela, na ordem em que aparecem.
     *
     * @param winner vencedor medido (pode ser `null` quando nada é válido).
     * @param whisperThreads sugestão de threads para todas as rotas do Whisper
     *   (`null` = sem sugestão do Whisper).
     * @param titleFor título de um modelo pelo `modelId`.
     */
    fun suggestionLines(
        winner: LocalAsrRecommendation.Winner?,
        whisperThreads: Int?,
        titleFor: (String) -> String,
    ): List<String> {
        val winnerIsWhisper = winner != null && WhisperBenchmarkIds.isWhisperRoute(winner.routeId)
        val lines = ArrayList<String>(2)
        if (!winnerIsWhisper) {
            lines += winner?.let { "Sugestão: ${titleFor(it.modelId)} · ${it.threads} threads" }
                ?: NO_VALID_MEASUREMENT
        }
        // INT-6A §2.2 — sem valor seguro (WhisperThreadSuggestion devolveu
        // null) não há sugestão: nunca cair nas threads do vencedor.
        val threads = whisperThreads
        if (threads != null) {
            lines += "Sugestão Whisper: $threads threads — valem para todas as rotas do Whisper."
        }
        return lines
    }
}
