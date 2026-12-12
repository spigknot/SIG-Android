package br.gov.sp.pcsp.launcher

import java.text.Normalizer
import java.util.Collections
import java.util.Locale

/** Janelas K1 do Parakeet (porte de `RefinoK1.planeja`/`fronteiras`).
 *
 * Passo 179040 amostras (11,19 s), contexto 16000 de cada lado, teto de 1320
 * frames de feature (211200 amostras) por janela alimentada. Fronteira
 * `B_k = floor((fs_k + fe_{k-1})/2)`, `B_0=0`, `B_n=N`.
 */
object ParakeetWindows {
    const val PASSO = 179040
    const val CTX_ESQ = 16000
    const val CTX_DIR = 16000
    const val MAX_FRAMES = 1320
    const val AMOSTRAS_POR_FRAME = 1280

    data class Janela(val indice: Int, val core0: Int, val core1: Int, val fs: Int, val fe: Int)

    fun planeja(nAmostras: Int): List<Janela> {
        val out = mutableListOf<Janela>()
        var idx = 0
        var start = 0
        while (start < nAmostras) {
            val fs = maxOf(0, start - CTX_ESQ)
            var fe = minOf(nAmostras, start + PASSO + CTX_DIR)
            fe = minOf(fe, fs + MAX_FRAMES * 160)
            out += Janela(idx++, start, minOf(start + PASSO, nAmostras), fs, fe)
            start += PASSO
        }
        return out
    }

    fun fronteiras(janelas: List<Janela>, nAmostras: Int): List<Long> {
        val b = mutableListOf<Long>()
        b += 0L
        for (k in 1 until janelas.size) {
            b += (janelas[k].fs + janelas[k - 1].fe.toLong()) / 2L
        }
        b += nAmostras.toLong()
        return b
    }
}

/** Normalizacao N3 de comparacao da costura (porte de `Normalizacao`/norm_n3). */
internal object ParakeetNorm {
    private const val DEC = '\u0001'

    private val unidades = mapOf(
        "zero" to 0, "um" to 1, "uma" to 1, "dois" to 2, "duas" to 2,
        "tres" to 3, "quatro" to 4, "cinco" to 5, "seis" to 6, "sete" to 7,
        "oito" to 8, "nove" to 9, "dez" to 10, "onze" to 11, "doze" to 12,
        "treze" to 13, "quatorze" to 14, "catorze" to 14, "quinze" to 15,
        "dezesseis" to 16, "dezessete" to 17, "dezoito" to 18, "dezenove" to 19
    )
    private val dezenas = mapOf(
        "vinte" to 20, "trinta" to 30, "quarenta" to 40, "cinquenta" to 50,
        "sessenta" to 60, "setenta" to 70, "oitenta" to 80, "noventa" to 90
    )
    private val centenas = mapOf(
        "cem" to 100, "cento" to 100, "duzentos" to 200, "duzentas" to 200,
        "trezentos" to 300, "trezentas" to 300, "quatrocentos" to 400,
        "quatrocentas" to 400, "quinhentos" to 500, "quinhentas" to 500,
        "seiscentos" to 600, "seiscentas" to 600, "setecentos" to 700,
        "setecentas" to 700, "oitocentos" to 800, "oitocentas" to 800,
        "novecentos" to 900, "novecentas" to 900
    )
    private val milhar = mapOf(
        "mil" to 1000, "milhao" to 1000000, "milhoes" to 1000000,
        "bilhao" to 1000000000, "bilhoes" to 1000000000
    )
    private val palavras: Map<String, Int> = unidades + dezenas + centenas + milhar + ("e" to -1)

    fun dobra(t: String): String {
        val n = Normalizer.normalize(t, Normalizer.Form.NFD)
        val sb = StringBuilder(n.length)
        for (ch in n) {
            if (ch.code in 0x300..0x36F) continue
            if (ch.code in 0x1AB0..0x1AFF) continue
            sb.append(ch)
        }
        return sb.toString()
    }

    fun normR05(s: String?): String {
        var x = Normalizer.normalize(s ?: "", Normalizer.Form.NFC)
        x = x.lowercase(Locale.ROOT)
        x = x.replace(Regex("[\\uE000-\\uF8FF]"), " ")
        return x.replace(Regex("\\s+"), " ").trim()
    }

    private fun converteSpan(span: List<String>): Int? {
        var total = 0
        var atual = 0
        var achou = false
        for (w in span) {
            if (w == "e") continue
            when {
                w in unidades -> { atual += unidades.getValue(w); achou = true }
                w in dezenas -> { atual += dezenas.getValue(w); achou = true }
                w in centenas -> { atual += centenas.getValue(w); achou = true }
                w in milhar -> { total += (if (atual != 0) atual else 1) * milhar.getValue(w); atual = 0; achou = true }
                else -> return null
            }
        }
        return if (achou) total + atual else null
    }

    private fun numerosPorExtenso(s: String): String {
        val toks = s.split(" ")
        val out = mutableListOf<String>()
        var i = 0
        while (i < toks.size) {
            val d = dobra(toks[i])
            if (d !in palavras || d == "e") {
                out += toks[i]
                i++
                continue
            }
            var j = i
            val span = mutableListOf<String>()
            while (j < toks.size) {
                val u = dobra(toks[j])
                if (u !in palavras) break
                if (u == "e") {
                    if (j + 1 < toks.size && dobra(toks[j + 1]) in palavras && dobra(toks[j + 1]) != "e") {
                        span += "e"
                        j++
                        continue
                    }
                    break
                }
                span += u
                j++
            }
            val v = if (span.isEmpty()) null else converteSpan(span)
            val artigo = span.size == 1 && (span[0] == "um" || span[0] == "uma")
            val multiploAposDigito = span.size == 1 && span[0] in milhar && out.isNotEmpty() &&
                out.last().isNotEmpty() && out.last().last().isDigit()
            if (v == null || artigo || multiploAposDigito) {
                out += toks[i]
                i++
            } else {
                out += v.toString()
                i = j
            }
        }
        return out.joinToString(" ")
    }

    private fun milharesEmDigitos(s: String): String {
        val regex = Regex("(\\d+)\\s*(mil|milhao|milhoes|bilhao|bilhoes)(?![\\w])")
        return regex.replace(s) { match ->
            val v = match.groupValues[1].toLong() * milhar.getValue(dobra(match.groupValues[2]))
            v.toString()
        }
    }

    /** Normalizacao N3 completa (ordem fixa do Python). */
    fun normN3(s: String?): String {
        var x = normR05(s)
        x = x.replace(Regex("(?<![a-z0-9])sra\\.?(?![a-z0-9])"), "senhora")
        x = x.replace(Regex("(?<![a-z0-9])sr\\.?(?![a-z0-9])"), "senhor")
        x = x.replace(Regex("(?<=\\d),(?=\\d{1,2}(?!\\d))"), DEC.toString())
        x = x.replace(Regex("(?<=\\d)\\.(?=\\d)"), "")
        x = numerosPorExtenso(x)
        x = milharesEmDigitos(x)
        x = x.replace(Regex("r\\$\\s*(\\d[\\d.]*(?:$DEC\\d+)?)"), "\$1 reais")
        x = x.replace(Regex("r\\$\\s*"), " ")
        x = x.replace(Regex("(?<=\\d)[-./ ]+(?=\\d)"), "")
        x = x.replace(Regex("[^0-9a-z\\u00C0-\\u024F\\s%\\u0001]"), " ")
        x = x.replace(DEC.toString(), ",")
        return x.replace(Regex("\\s+"), " ").trim()
    }
}

/** Costura W2 por palavra (porte de `CosturaR15.w2`, sem a segunda passada W2r).
 *
 * Agrupa tokens pelo marcador `▁`, resolve duplicatas de sobreposicao pelo
 * dono comparando pela normalizacao N3 (vizinhos `(j-1)` antes de `(j+1)`,
 * como no Python) e corta por consenso nas sobreposicoes reais.
 */
object ParakeetStitch {
    const val MARCA = "▁"
    const val SR = 16000
    const val TOL_S = 0.4

    /** Token nao-blank de uma janela, com texto do tokenizer. */
    data class Tok(val id: Int, val frame: Int, val dur: Int, val texto: String)

    /** Palavra costurada, com tempos absolutos em amostras. */
    class Palavra(val emissora: Int, val pos: Int) {
        var start: Long = 0
        var end: Long = 0
        var texto: String = ""
        var textoNorm: String = ""
        var dona: Int = 0
        val toks: MutableList<Int> = mutableListOf()
        var origem: String = "propria"
    }

    fun palavrasDaJanela(janela: Int, fedStart: Long, toks: List<Tok>): List<Palavra> {
        val out = mutableListOf<Palavra>()
        var atual: Palavra? = null
        for (pos in toks.indices) {
            val token = toks[pos]
            val inicio = fedStart + token.frame * 1280L
            val fim = fedStart + (token.frame + maxOf(1, token.dur)) * 1280L
            val nova = token.texto.startsWith(MARCA) && token.texto != MARCA
            if (atual == null || nova) {
                atual?.let { out += it }
                atual = Palavra(janela, pos).apply {
                    start = inicio
                    end = fim
                    texto = ""
                }
            }
            val corrente = atual ?: continue
            corrente.toks += token.id
            corrente.texto += token.texto
            corrente.end = maxOf(corrente.end, fim)
        }
        atual?.let { out += it }
        for (palavra in out) {
            palavra.textoNorm = ParakeetNorm.normN3(palavra.texto)
        }
        return out
    }

    private fun dona(fronteiras: List<Long>, startAbs: Long): Int {
        var lo = 0
        var hi = fronteiras.size - 1
        while (lo < hi - 1) {
            val mid = (lo + hi) / 2
            if (fronteiras[mid] <= startAbs) lo = mid else hi = mid
        }
        return lo
    }

    private fun sobreposicao(janelas: List<IntArray>): Array<LongArray?> {
        val so = arrayOfNulls<LongArray>(maxOf(1, janelas.size))
        for (k in 0 until janelas.size - 1) {
            val e = janelas[k]
            val d = janelas[k + 1]
            so[k] = longArrayOf(maxOf(e[1].toLong(), d[1].toLong()), minOf(e[2].toLong(), d[2].toLong()))
        }
        return so
    }

    /** W2 verbatim: duplicata pelo dono + corte por consenso. */
    fun w2(
        janelas: List<IntArray>,
        toks: List<List<Tok>>,
        fronteiras: List<Long>,
        nAmostras: Long
    ): List<Palavra> {
        val porJanela = mutableListOf<List<Palavra>>()
        for (j in janelas.indices) {
            porJanela += palavrasDaJanela(j, janelas[j][1].toLong(), toks[j])
        }
        val so = sobreposicao(janelas)
        val consumidas = Collections.newSetFromMap(
            java.util.IdentityHashMap<Palavra, Boolean>()
        )
        val mantidas = mutableListOf<Palavra>()
        for (j in porJanela.indices) {
            for (p in porJanela[j]) {
                if (p in consumidas) continue
                p.dona = dona(fronteiras, p.start)
                if (p.start >= nAmostras) continue
                val vizinhos = mutableListOf<Int>()
                for (k in intArrayOf(p.emissora - 1, p.emissora + 1)) {
                    val j1 = minOf(k, p.emissora)
                    val j2 = maxOf(k, p.emissora)
                    val overlap = if (j1 >= 0 && j2 < so.size) so[j1] else null
                    if (overlap != null && overlap[0] < overlap[1] && k in porJanela.indices) {
                        vizinhos += k
                    }
                }
                var best: Palavra? = null
                for (k in vizinhos) {
                    for (q in porJanela[k]) {
                        if (q in consumidas || q.textoNorm != p.textoNorm) continue
                        if (kotlin.math.abs(q.start - p.start) > TOL_S * SR) continue
                        best = q
                        break
                    }
                    if (best != null) break
                }
                if (best == null) {
                    mantidas += p
                    continue
                }
                best.dona = dona(fronteiras, best.start)
                var escolhida = if (p.dona == p.emissora) p else best
                var perdedora = if (escolhida === p) best else p
                if (escolhida.dona != escolhida.emissora &&
                    p.dona != p.emissora && best.dona != best.emissora
                ) {
                    escolhida = if (p.emissora < best.emissora) p else best
                    perdedora = if (escolhida === p) best else p
                }
                consumidas += escolhida
                consumidas += perdedora
                mantidas += escolhida
                perdedora.origem = "descartada"
            }
        }
        val cortes = LongArray(fronteiras.size) { fronteiras[it] }
        for (k in 1 until janelas.size) {
            val overlap = so[k - 1] ?: continue
            if (overlap[0] >= overlap[1]) continue
            val a = overlap[0]
            val b = overlap[1]
            val pesq = palavrasDaJanela(k - 1, janelas[k - 1][1].toLong(), toks[k - 1])
                .filter { it.end > a && it.start < b }
            val pdir = palavrasDaJanela(k, janelas[k][1].toLong(), toks[k])
                .filter { it.end > a && it.start < b }
            val corte = corteConsenso(pesq, pdir, fronteiras[k])
            if (corte >= 0) {
                cortes[k] = corte.coerceIn(0L, nAmostras)
            }
        }
        val finais = mutableListOf<Palavra>()
        for (p in mantidas) {
            if (p.origem == "descartada") continue
            val j = p.emissora
            val lo = cortes[j]
            val hi = cortes[j + 1]
            if (lo <= p.start && p.start < hi) {
                finais += p
                continue
            }
            var naSobre = false
            for (k in maxOf(0, j - 1)..minOf(j, so.size - 1)) {
                val overlap = so.getOrNull(k) ?: continue
                if (overlap[0] < overlap[1] && overlap[0] <= p.start && p.start < overlap[1]) {
                    naSobre = true
                    break
                }
            }
            if (naSobre) {
                p.origem = "descartada_sobreposicao"
            } else {
                finais += p
            }
        }
        finais.sortWith(
            compareBy<Palavra> { it.start }.thenBy { it.dona }.thenBy { it.pos }
        )
        return finais
    }

    private fun corteConsenso(pesq: List<Palavra>, pdir: List<Palavra>, bK: Long): Long {
        val anc = mutableListOf<IntArray>()
        var jbase = 0
        for (i in pesq.indices) {
            val a = pesq[i]
            for (j in jbase until pdir.size) {
                val b = pdir[j]
                if (a.textoNorm != b.textoNorm) continue
                if (kotlin.math.abs(a.start - b.start) <= TOL_S * SR) {
                    anc += intArrayOf(i, j)
                    jbase = j + 1
                    break
                }
            }
        }
        if (anc.isEmpty()) return -1
        var melhorDist = Long.MAX_VALUE
        var melhorCorte = -1L
        for (t in anc.indices) {
            val i = anc[t][0]
            val j = anc[t][1]
            val cands = if (t + 1 < anc.size) {
                val j2 = anc[t + 1][1]
                longArrayOf(
                    (pesq[i].end + pdir[j2].start) / 2,
                    (pesq[i].end + pdir[j].end) / 2,
                    (pesq[i].start + pdir[j].start) / 2
                )
            } else {
                longArrayOf(
                    (pesq[i].end + pdir[j].end) / 2,
                    (pesq[i].start + pdir[j].start) / 2
                )
            }
            for (c in cands) {
                val d = kotlin.math.abs(c - bK)
                if (d < melhorDist) {
                    melhorDist = d
                    melhorCorte = c
                }
            }
        }
        return melhorCorte
    }
}
