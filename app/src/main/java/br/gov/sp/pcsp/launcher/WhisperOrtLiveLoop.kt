package br.gov.sp.pcsp.launcher

/**
 * ASW5F §2.2 — **teto de tokens e detector de repetição do decoder no caminho
 * AO VIVO**. Seam puro (sem Android, sem ORT), aplicado apenas quando o
 * chamador liga [WhisperOrtLiveLoopGuard] (rota ao vivo); o modo arquivo não
 * muda.
 *
 * ## Teto — valor pré-registrado
 *
 * - `TOKENS_POR_SEGUNDO = 7,5`: 2,05× a maior taxa natural medida nos arquivos
 *   do R1. Taxas medidas (tokens de TEXTO do tokenizer do export, sem especiais,
 *   por segundo de áudio): N1-A (saída R1) 188/53,72 = **3,500**; N1-B (saída
 *   R1) 172/51,04 = **3,370**; C1 (referência) 275/75,0 = **3,667**; C5
 *   (referência) 422/121,01 = **3,487**. A taxa de 7,5 tokens/s cobre o texto
 *   e os tokens de timestamp gerados no mesmo passo (a folga de 2,05× sobre
 *   3,667 absorve os timestamps).
 * - teto dinâmico: `min(195, max(40, ceil(duração_s × 7,5)))` (parecer §4,
 *   risco 2; piso 40 para janela curta). 195 novos tokens + prompt de 3
 *   posições = **198 posições < 199** do cache self da HTP: o teto nunca
 *   encosta no limite de 199 que disparava a volta para a CPU.
 * - a duração é a da janela de áudio (`usableSamples`), não a dos 30 s
 *   sintéticos do mel.
 *
 * ## Detector
 *
 * Ciclo de **2 a 6 tokens** repetido **4 vezes consecutivas** (contíguo) no
 * fluxo de tokens de TEXTO (tokens especiais/timestamp ficam fora da janela de
 * comparação — são estruturais, não fala). O primeiro bloco repetido é o
 * início da repetição: o texto até ele é preservado e o resto é descartado e
 * contado em [WhisperOrtLoopAbort.descartados]. O aborto acontece no máximo na
 * 4ª repetição, antes de qualquer estouro de cache.
 *
 * [WhisperOrtHtpLoopBackend] só volta para a CPU em falha real de passo HTP
 * ou em estouro de cache que NÃO tenha sido precedido de aborto por loop
 * (texto legítimo longo; contagem própria no backend). O aborto por loop não
 * chama a CPU.
 */
data class WhisperOrtLoopAbort(
    /** Quantos tokens de texto/timestamp ainda não consumidos foram descartados. */
    val descartados: Int,
    /** Quantos tokens de texto (fora do bloco) foram mantidos antes do início. */
    val prefixoMantido: Int,
    val nGrama: Int,
    val repeticoes: Int,
    val motivo: String = "ngrama_${nGrama}x$repeticoes",
)

/**
 * Opções do laço ao vivo. No arquivo o chamador passa `null` e nada muda.
 * As flags existem para os testes vermelho/mutante isolarem teto e detector.
 */
data class WhisperOrtLiveLoopGuard(
    val limitarTeto: Boolean = true,
    val detectarLoop: Boolean = true,
)

object WhisperOrtLiveLoop {

    const val TOKENS_POR_SEGUNDO: Double = 7.5
    const val PISO_TOKENS: Int = 40
    /** Posições do cache self da HTP (0..198). */
    const val POSICOES_CACHE_SELF: Int = 199
    /** O TETO nunca encosta em 199: total (prompt + gerados) ≤ 198. */
    const val POSICOES_TOTAIS_ABAIXO: Int = 198

    const val N_GRAMA_MIN: Int = 2
    const val N_GRAMA_MAX: Int = 6
    const val REPETICOES_MIN: Int = 4

    /**
     * Teto de tokens NOVOS para uma janela de [duracaoMs] e prefixo de
     * [promptSize] posições. `duracaoMs <= 0` devolve o teto de cache.
     */
    fun limiteNovosTokens(duracaoMs: Long, promptSize: Int): Int {
        val tetoCache = (POSICOES_TOTAIS_ABAIXO - promptSize).coerceAtLeast(0)
        if (duracaoMs <= 0L) return tetoCache
        val proporcional = kotlin.math.ceil(
            (duracaoMs.toDouble() / 1000.0) * TOKENS_POR_SEGUNDO,
        ).toInt().coerceAtLeast(PISO_TOKENS)
        return proporcional.coerceAtMost(tetoCache)
    }

    /**
     * `true` quando [tokens] (tokens de texto, na ordem de geração) contém um
     * ciclo de 2..6 tokens repetido ao menos 4 vezes consecutivas. Devolve o
     * primeiro achado (menor índice de início; para empate, menor n-grama).
     */
    fun detectar(tokens: IntArray): Achado? {
        if (tokens.size < N_GRAMA_MIN * REPETICOES_MIN) return null
        for (inicio in 0..tokens.size - N_GRAMA_MIN * REPETICOES_MIN) {
            for (n in N_GRAMA_MIN..N_GRAMA_MAX) {
                if (inicio + n * REPETICOES_MIN > tokens.size) break
                var repeticoes = 1
                while (inicio + (repeticoes + 1) * n <= tokens.size &&
                    iguais(tokens, inicio, inicio + repeticoes * n, n)
                ) {
                    repeticoes += 1
                }
                if (repeticoes >= REPETICOES_MIN) {
                    return Achado(inicio, n, repeticoes)
                }
            }
        }
        return null
    }

    private fun iguais(tokens: IntArray, a: Int, b: Int, n: Int): Boolean {
        for (d in 0 until n) if (tokens[a + d] != tokens[b + d]) return false
        return true
    }

    data class Achado(val inicio: Int, val nGrama: Int, val repeticoes: Int)
}
