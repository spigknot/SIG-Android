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

    private data class Insertion(
        val slot: Int,
        val word: Word,
        val className: String,
        val classOrder: Int,
        val index: Int,
    )

    /**
     * ASW5E §2.3 — intercala forçadas/provisórias na **espinha dorsal** de
     * `COMMITTED` sem nunca reordenar as confirmadas (a ASW5B ordenava tudo por
     * `approxStartSample` e trocava palavras do próprio `COMMITTED` quando os
     * spans interpolados não seguiam a ordem de publicação; era o
     * "de seguia andando Eu" do N1-A e a permuta do N1-B).
     *
     * Regras:
     * 1. a ordem relativa de `COMMITTED` é imutável (prefixo, inclusive quando
     *    os spans são interpolados ou fora de ordem);
     * 2. forçada/provisória só entra **entre duas confirmadas** quando o span
     *    inteiro cai no intervalo livre `[fim da anterior, início da seguinte]`;
     * 3. fora disso (sobreposição, span interpolado que cruza confirmada ou
     *    sem encaixe), vai para o ponto seguro: depois da última confirmada que
     *    termina antes dela; se esse ponto cair dentro de uma sequência
     *    confirmada contínua, anda até o fim da sequência;
     * 4. cada token continua carregando a sua classe.
     */
    fun order(
        committed: List<Word>,
        forced: List<Word>,
        provisional: List<Word> = emptyList(),
    ): LiveOrderedPublication {
        val tempos = committed.any { temInfo(it) } || forced.any { temInfo(it) } || provisional.any { temInfo(it) }
        if (!tempos) {
            // Sem posição: preserva a ordem de publicação (classe a classe).
            val tokens = listOf(
                LivePublishedToken.COMMITTED to committed,
                LivePublishedToken.FORCED to forced,
                LivePublishedToken.PROVISIONAL to provisional,
            ).flatMap { (classe, lista) ->
                lista.map { LivePublishedToken(it.surface, classe, it.approxStartSample, it.approxEndSample) }
            }
            return LiveOrderedPublication(tokens, timestamped = false)
        }
        val size = committed.size
        fun slotOf(w: Word): Int {
            if (!temInfo(w) || size == 0) return size
            // Antes da primeira / depois da última confirmada: também é fora
            // de qualquer sequência confirmada.
            if (temInfo(committed.first()) && w.approxEndSample <= committed.first().approxStartSample) return 0
            if (temInfo(committed.last()) && w.approxStartSample >= committed.last().approxEndSample) return size
            for (i in 0 until size - 1) {
                val a = committed[i]
                val b = committed[i + 1]
                if (temInfo(a) && temInfo(b) &&
                    w.approxStartSample >= a.approxEndSample && w.approxEndSample <= b.approxStartSample
                ) return i + 1
            }
            // Ambíguo: depois da última confirmada que termina antes do início
            // da palavra; nunca no meio de uma sequência contínua.
            // ASW6B §1.1(a) — uma confirmada que COMEÇA antes da forçada também
            // precede a inserção, mesmo quando os spans se sobrepõem: publicar a
            // forçada antes dela invertia a ordem do áudio (COMMITTED a [0,100)
            // + FORCED x [50,150) publicava x antes de a).
            var safe = 0
            for (i in 0 until size) {
                val c = committed[i]
                if (temInfo(c) && (c.approxEndSample <= w.approxStartSample ||
                        c.approxStartSample < w.approxStartSample)
                ) safe = i + 1
            }
            var k = safe
            if (k in 1 until size) {
                var prevEnd = committed[k - 1].approxEndSample
                while (k < size && temInfo(committed[k]) &&
                    committed[k].approxStartSample <= prevEnd
                ) {
                    prevEnd = maxOf(prevEnd, committed[k].approxEndSample)
                    k++
                }
            }
            return k
        }
        val insertions = ArrayList<Insertion>()
        forced.forEachIndexed { i, w ->
            if (w.surface.isNotBlank()) {
                insertions.add(Insertion(slotOf(w), w, LivePublishedToken.FORCED, 1, i))
            }
        }
        provisional.forEachIndexed { i, w ->
            if (w.surface.isNotBlank()) {
                insertions.add(Insertion(slotOf(w), w, LivePublishedToken.PROVISIONAL, 2, i))
            }
        }
        val tokens = ArrayList<LivePublishedToken>(size + insertions.size)
        for (slot in 0..size) {
            insertions.filter { it.slot == slot }
                .sortedWith(
                    compareBy<Insertion>(
                        { if (temInfo(it.word)) it.word.approxStartSample else Long.MAX_VALUE },
                        { it.classOrder },
                        { it.index },
                    )
                )
                .forEach {
                    tokens.add(
                        LivePublishedToken(
                            it.word.surface, it.className,
                            it.word.approxStartSample, it.word.approxEndSample,
                        )
                    )
                }
            if (slot < size) {
                val c = committed[slot]
                tokens.add(
                    LivePublishedToken(
                        c.surface, LivePublishedToken.COMMITTED,
                        c.approxStartSample, c.approxEndSample,
                    )
                )
            }
        }
        return LiveOrderedPublication(tokens, timestamped = true)
    }

    private fun temInfo(w: Word): Boolean = w.approxEndSample > w.approxStartSample
}
