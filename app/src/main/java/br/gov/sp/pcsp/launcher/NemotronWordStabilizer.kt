package br.gov.sp.pcsp.launcher

/** Estabilizacao por palavra do Nemotron (porte de `EstabilizaPalavra`).
 *
 * Uma palavra entra no prefixo estavel quando esta igual, na mesma posicao,
 * em duas parciais seguidas e nao e a ultima palavra da parcial. O prefixo
 * nunca muda (so cresce); a cauda e o resto da parcial corrente. Puro.
 */
class NemotronWordStabilizer {
    private val stableWords = mutableListOf<String>()
    private var previousWords: List<String>? = null
    private var stableTextCache = ""
    private var tailTextCache = ""
    private var retractions = 0

    /** Palavras por qualquer sequencia de espacos, sem vazios. */
    fun novaParcial(texto: String, audioMs: Long = 0, wallMs: Long = 0): Pair<String, String> {
        val words = splitWords(texto)
        val previous = previousWords
        if (previous != null) {
            var i = stableWords.size
            while (i < words.size - 1 && i < previous.size && words[i] == previous[i]) {
                stableWords += words[i]
                i++
            }
        }
        val newStable = stableWords.joinToString(" ")
        val newTail = words.drop(stableWords.size).joinToString(" ")
        if (stableTextCache.isNotEmpty() && newStable != stableTextCache &&
            !newStable.startsWith(stableTextCache)
        ) {
            retractions++
        }
        stableTextCache = newStable
        tailTextCache = newTail
        previousWords = words
        partialCount++
        return newStable to newTail
    }

    fun stableText(): String = stableTextCache
    fun tailText(): String = tailTextCache
    fun retractions(): Int = retractions
    fun nParciais(): Int = partialCount

    private var partialCount = 0

    /** Texto exibido no stop: prefixo estavel + resto da ultima parcial. */
    fun textoNoStop(ultimoTexto: String): String {
        val words = splitWords(ultimoTexto)
        val tail = words.drop(stableWords.size).joinToString(" ")
        return when {
            stableTextCache.isEmpty() -> tail
            tail.isEmpty() -> stableTextCache
            else -> "$stableTextCache $tail"
        }
    }

    companion object {
        fun splitWords(texto: String?): List<String> {
            val trimmed = texto?.trim().orEmpty()
            if (trimmed.isEmpty()) return emptyList()
            return trimmed.split(Regex("\\s+"))
        }
    }
}
