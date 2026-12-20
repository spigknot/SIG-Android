package br.gov.sp.pcsp.launcher

/**
 * ASW7A §2.1/§2.2 — composição da TELA no modo "ao vivo como prévia".
 *
 * O texto dos blocos já resolvidos entra em estilo normal (prefixo `final`);
 * o restante da fala, ainda sem bloco final, vem do texto do contrato ao vivo
 * (prévia) em estilo provisório (itálico/translúcido, aplicado pela Activity
 * com o `LiveTranscriptRenderer` legado). A prévia correspondente ao prefixo
 * já finalizado é descartada por contagem de palavras: o prefixo final tem N
 * palavras faladas (marcadores `[PARCIAL ...]` não contam) e as N primeiras
 * palavras do texto da prévia deixam de ser exibidas.
 *
 * Para um bloco PARCIAL/FALHO, as palavras da prévia além das palavras do
 * texto final permanecem como cauda provisória — é a "prévia do trecho mantida
 * e marcada" da decisão do Gustavo. Nenhuma prévia é exportada: a composição
 * da tela é só visual; [PreviewBlockFinalTrack.exportText] usa só a trilha final.
 *
 * Seam puro, sem Android, determinístico.
 */
object PreviewModeDisplay {

    data class Composed(
        val fullText: String,
        val finalText: String,
        val provisionalText: String,
        /** Fronteira do estilo normal em [fullText]; `finalText.length`. */
        val finalEndOffset: Int,
        val provisionalStartOffset: Int,
        val provisionalEndOffset: Int,
    ) {
        val hasProvisional: Boolean get() = provisionalEndOffset > provisionalStartOffset
    }

    private val MARKER = Regex("\\[PARCIAL [^\\]]*\\]")

    fun compose(finalText: String, previewText: String): Composed {
        val f = finalText.trim().replace(Regex("\\s+"), " ")
        val p = previewText.trim().replace(Regex("\\s+"), " ")
        val spoken = MARKER.replace(f, " ").trim().replace(Regex("\\s+"), " ")
        val spokenCount = if (spoken.isEmpty()) 0 else spoken.split(' ').size
        val previewWords = if (p.isEmpty()) emptyList() else p.split(' ')
        val tail = if (previewWords.isEmpty()) emptyList() else previewWords.drop(spokenCount.coerceAtMost(previewWords.size))
        val provisional = tail.joinToString(" ")
        val full = when {
            f.isEmpty() -> provisional
            provisional.isEmpty() -> f
            else -> "$f $provisional"
        }
        val finalEnd = f.length.coerceAtMost(full.length)
        val provStart = if (provisional.isEmpty()) full.length
        else if (f.isEmpty()) 0 else finalEnd + 1
        return Composed(
            fullText = full,
            finalText = f,
            provisionalText = provisional,
            finalEndOffset = finalEnd,
            provisionalStartOffset = provStart.coerceIn(0, full.length),
            provisionalEndOffset = full.length,
        )
    }
}
