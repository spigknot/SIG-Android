package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW5B §2.2 — **ordem de publicação por posição no áudio**.
 *
 * Causa raiz do N1-A (ASW5, 16/12/2026), provada pelo recibo C3: o texto final
 * era `COMMITTED(91) + forçadas(26)`, mas as 26 forçadas eram do **meio do
 * áudio** — tinham sido produzidas por passadas (33 e 35, janelas de 16 s)
 * anteriores às 25 últimas palavras confirmadas. Na UI a ordem estava certa até
 * o fecho; o fecho (`finalText`) concatenava as classes e invertia o texto.
 * Reordenar as MESMAS palavras levou WER de 46,15 % para 7,69 % e CER de
 * 34,34 % para 2,69 %.
 *
 * ## Regras (não negociáveis)
 * - **`COMMITTED` nunca é reescrito**: a ordem relativa entre as palavras
 *   confirmadas é preservada; idem entre as forçadas. O que se corrige é a
 *   intercalação das duas classes.
 * - **Separação de classes mantida**: cada palavra publicada carrega a sua
 *   classe ([LivePublishedToken.className]) — o recibo/export continuam podendo
 *   dizer o que é confirmado e o que foi forçado.
 * - **Sem tempo não se inventa ordem**: se as palavras não têm posição
 *   (`approxStartSample`/`approxEndSample` zerados), a ordem é a de publicação
 *   (confirmadas e depois forçadas) e o chamador sabe disso por
 *   [LiveOrderedPublication.timestamped].
 */
data class LivePublishedToken(
    val surface: String,
    /** Classe da palavra: `COMMITTED`, `FORCED` ou `PROVISIONAL`. */
    val className: String,
    val startSample: Long,
    val endSample: Long,
) {
    companion object {
        const val COMMITTED: String = "COMMITTED"
        const val FORCED: String = "FORCED"
        const val PROVISIONAL: String = "PROVISIONAL"
    }
}

/** Resultado da ordenação: sequência pronta para exibição/export. */
data class LiveOrderedPublication(
    val tokens: List<LivePublishedToken>,
    /** `true` = a ordem veio das posições no áudio; `false` = fallback por classe. */
    val timestamped: Boolean,
) {
    fun text(): String = tokens.joinToString(" ") { it.surface }.trim()

    /** Quantas palavras de cada classe entraram (separação de classes preservada). */
    fun countByClass(): Map<String, Int> = tokens.groupingBy { it.className }.eachCount()

    /** Texto de UMA classe, na ordem em que aparece no áudio (export por classe). */
    fun textOf(className: String): String =
        tokens.filter { it.className == className }.joinToString(" ") { it.surface }.trim()
}

object LivePublicationOrder {

    /**
     * Intercala confirmadas e forçadas (e, se pedido, as provisórias) pela
     * posição no áudio. A intercalação é um *merge* estável das duas/três
     * sequências já ordenadas: nenhuma classe muda de ordem internamente.
     *
     * Empate de início: a palavra confirmada vem antes da forçada (a
     * confirmação é a leitura de maior autoridade no mesmo instante), e as
     * provisórias vêm por último no mesmo instante (são cauda).
     */
    fun order(
        committed: List<Word>,
        forced: List<Word>,
        provisional: List<Word> = emptyList(),
    ): LiveOrderedPublication {
        val tempos = committed.any { temInfo(it) } || forced.any { temInfo(it) }
        val sequencias = listOf(
            LivePublishedToken.COMMITTED to committed,
            LivePublishedToken.FORCED to forced,
            LivePublishedToken.PROVISIONAL to provisional,
        )
        if (!tempos) {
            // Sem posição: preserva a ordem de publicação (classe a classe).
            val tokens = sequencias.flatMap { (classe, lista) ->
                lista.map { LivePublishedToken(it.surface, classe, it.approxStartSample, it.approxEndSample) }
            }
            return LiveOrderedPublication(tokens, timestamped = false)
        }
        val tokens = sequencias.flatMapIndexed { ordemClasse, (classe, lista) ->
            lista.filter { it.surface.isNotBlank() }.mapIndexed { i, w ->
                // Desempate estável: posição, depois classe, depois índice original.
                Triple(w.approxStartSample to (if (temInfo(w)) 0L else 1L), ordemClasse to i,
                    LivePublishedToken(w.surface, classe, w.approxStartSample, w.approxEndSample))
            }
        }.sortedWith(compareBy({ it.first.first }, { it.first.second }, { it.second.first }, { it.second.second }))
            .map { it.third }
        return LiveOrderedPublication(tokens, timestamped = true)
    }

    private fun temInfo(w: Word): Boolean = w.approxEndSample > w.approxStartSample
}
