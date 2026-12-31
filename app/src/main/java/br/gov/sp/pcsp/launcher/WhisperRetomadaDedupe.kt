package br.gov.sp.pcsp.launcher

import java.text.Normalizer
import java.util.Locale
import kotlin.math.roundToLong

/**
 * INT-34 — junção do texto de uma janela que retoma depois de uma repetição.
 *
 * Só remove do texto NOVO o que reescreve as últimas palavras já fechadas:
 * compara sem acento/caixa/pontuação, exige um sufixo de pelo menos quatro
 * palavras (até 30) e procura a ocorrência apenas nos primeiros 16 tokens,
 * terminando até 8,0 s do início da janela. O texto já escrito nunca muda.
 * Sem tempos por palavra do motor, o fim é estimado proporcionalmente aos
 * caracteres dentro da duração coberta; os tempos do ORT, quando presentes,
 * vêm dos segmentos fechados por tempo e são a fonte preferencial.
 */
internal object WhisperRetomadaDedupe {
    const val MIN_PALAVRAS_CAUDA = 4
    const val MAX_PALAVRAS_CAUDA = 30
    const val MAX_PALAVRAS_BUSCA = 16
    const val MAX_SEGUNDOS_BUSCA_MS = 8_000L

    data class Decisao(
        val textoNovo: String,
        val descartado: String,
        val palavrasDescartadas: Int,
        val encontrou: Boolean,
    )

    private data class Palavra(val bruto: String, val normal: String, val fim: Int)

    private val PALAVRA = Regex("[\\p{L}\\p{N}]+")
    private val MARCAS = Regex("\\p{M}+")

    private fun normalizar(texto: String): String =
        Normalizer.normalize(texto, Normalizer.Form.NFD)
            .replace(MARCAS, "")
            .lowercase(Locale.ROOT)

    private fun palavras(texto: String): List<Palavra> =
        PALAVRA.findAll(texto).map {
            Palavra(it.value, normalizar(it.value), it.range.last + 1)
        }.toList()

    /**
     * Devolve o texto novo sem a reescuta inicial. [temposFimMs] é opcional,
     * um por token do texto novo; [duracaoCobertaMs] é a parte da janela que
     * o resultado realmente cobre.
     */
    fun aplicar(
        textoAnterior: String,
        textoNovo: String,
        temposFimMs: List<Long>? = null,
        duracaoCobertaMs: Long = 0L,
    ): Decisao {
        val novo = textoNovo.trim()
        val anterior = palavras(textoAnterior).map { it.normal }
        val atual = palavras(novo)
        val semMudanca = Decisao(novo, "", 0, false)
        if (anterior.size < MIN_PALAVRAS_CAUDA || atual.size < MIN_PALAVRAS_CAUDA) return semMudanca

        val horizonte = minOf(atual.size, MAX_PALAVRAS_BUSCA)
        fun tempoFimMs(indice: Int): Long {
            val tempo = temposFimMs?.takeIf { it.size == atual.size }?.get(indice)
            if (tempo != null) return tempo
            if (duracaoCobertaMs <= 0L || novo.isEmpty()) return 0L
            return (duracaoCobertaMs.toDouble() * atual[indice].fim.toDouble() / novo.length)
                .roundToLong()
        }

        val maiorCauda = minOf(anterior.size, MAX_PALAVRAS_CAUDA)
        for (k in maiorCauda downTo MIN_PALAVRAS_CAUDA) {
            val sufixo = anterior.subList(anterior.size - k, anterior.size)
            for (j in 0..(horizonte - k)) {
                var igual = true
                for (d in 0 until k) {
                    if (atual[j + d].normal != sufixo[d]) {
                        igual = false
                        break
                    }
                }
                if (!igual) continue
                if (tempoFimMs(j + k - 1) > MAX_SEGUNDOS_BUSCA_MS) continue
                val fimOcorrencia = atual[j + k - 1].fim
                var corte = fimOcorrencia
                // Pontuação colada à ocorrência (vírgula, exclamação, fecha
                // parêntese etc.) pertence à reescuta, não ao texto restante.
                while (corte < novo.length && !novo[corte].isLetterOrDigit()) corte++
                return Decisao(
                    textoNovo = novo.substring(corte).trim(),
                    descartado = novo.substring(0, fimOcorrencia).trim(),
                    palavrasDescartadas = j + k,
                    encontrou = true,
                )
            }
        }
        return semMudanca
    }

    /**
     * Tempos de fim (ms, relativos ao início da janela) das palavras de
     * [texto], estimados dentro de cada segmento fechado por tempo. Devolve
     * `null` se a transcrição não tiver a mesma sequência de palavras (a
     * chamada cai na estimativa proporcional do chamador).
     */
    fun temposFimMs(texto: String, janelas: List<WhisperOrtWindowResult>): List<Long>? {
        val alvo = palavras(texto)
        if (alvo.isEmpty()) return emptyList()
        val segmentos = ArrayList<WhisperOrtSegments.Segment>()
        var fim = 0.0
        for (janela in janelas) {
            val daJanela = janela.publishedSegments.ifEmpty {
                janela.retrieval?.segments ?: emptyList()
            }
            for (segmento in daJanela) {
                if (segmento.text.isBlank()) continue
                if (segmento.endSeconds <= fim + 0.05) continue
                segmentos += segmento
                fim = maxOf(fim, segmento.endSeconds)
            }
        }
        val saida = ArrayList<Long>(alvo.size)
        for (segmento in segmentos) {
            val ps = palavras(segmento.text)
            if (ps.isEmpty()) continue
            val total = ps.sumOf { it.bruto.length }.coerceAtLeast(1)
            var acumulado = 0
            for (p in ps) {
                acumulado += p.bruto.length
                val t = segmento.startSeconds +
                    (segmento.endSeconds - segmento.startSeconds) * (acumulado.toDouble() / total)
                saida += (t.coerceAtLeast(0.0) * 1000.0).roundToLong()
            }
        }
        if (saida.size != alvo.size) return null
        if (saida.indices.any { it > 0 && saida[it] < saida[it - 1] }) return null
        return saida
    }
}
