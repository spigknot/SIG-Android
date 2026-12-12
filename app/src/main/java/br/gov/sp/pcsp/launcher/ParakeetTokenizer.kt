package br.gov.sp.pcsp.launcher

import java.io.InputStream

/** Decodificador de tokens do Parakeet-TDT (vocab.txt + especiais.txt).
 *
 * Linha `i` do vocab e o token `i` (8193 linhas); especiais sao pulados;
 * `▁` (U+2581) vira espaco e o resultado e aparado. IDs fora do vocab sao
 * erro explicito, nunca texto inventado.
 */
class ParakeetTokenizer(
    private val vocab: List<String>,
    private val specials: Set<Int>
) {
    val size: Int get() = vocab.size

    /** Texto de um id (vazio se especial); fora do vocab lanca. */
    fun idToToken(id: Int): String {
        if (id in specials) return ""
        if (id < 0 || id >= vocab.size) throw IllegalArgumentException("token id fora do vocab: $id")
        return vocab[id]
    }

    fun tokenText(id: Int): String = idToToken(id)

    /** Concatena nao-especiais em ordem, `▁` -> espaco, trim. */
    fun decode(ids: List<Int>): String {
        val sb = StringBuilder()
        for (id in ids) {
            if (id in specials) continue
            if (id < 0 || id >= vocab.size) {
                throw IllegalArgumentException("token id fora do vocab: $id")
            }
            sb.append(vocab[id])
        }
        return sb.toString().replace("▁", " ").trim()
    }

    companion object {
        const val EXPECTED_VOCAB_LINES = 8193

        /** Carrega dos streams (UTF-8); valida o tamanho exato do vocab. */
        fun load(vocabIn: InputStream, specialsIn: InputStream): ParakeetTokenizer {
            val vocab = vocabIn.bufferedReader(Charsets.UTF_8).readLines()
            val specials = specialsIn.bufferedReader(Charsets.UTF_8).readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { it.toInt() }
                .toSet()
            if (vocab.size != EXPECTED_VOCAB_LINES) {
                throw IllegalArgumentException(
                    "vocab.txt com ${vocab.size} linhas, esperado $EXPECTED_VOCAB_LINES"
                )
            }
            return ParakeetTokenizer(vocab, specials)
        }
    }
}
