package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW7A §2.5 — custo estimado de um bloco do modo prévia e regra do Parar.
 *
 * O estimador é PRÉ-REGISTRADO para esta rodada: unidade em ms,
 *
 * `est(w) = max(1000 * LiveR1DecodeCost.costS(w, maxMode=true), 500 + 53 * w)`
 *
 * onde `w` é a duração decodificada em segundos (bloco + pad de zeros quando
 * houver). A primeira parcela é a tabela R1 (máximo) já versionada no produto;
 * a segunda é o envelope conservador derivado dos 36 blocos C20-X0 medidos na
 * ASW6B5 (custo máximo observado 1,553 s; `500 + 53*w` cobre todos os 36 e
 * mantém a monotonicidade). O limite da regra do Parar é 2,5 s de estimativa:
 * a diferença até o alvo de T1 ≤ 3,0 s é a margem declarada de 0,5 s para
 * overhead não modelado no relógio virtual (publicação/terminal).
 *
 * No Parar, `aberto` é o bloco corrente fechado em `finalAudioEnd` (com pad de
 * 300 ms no último trecho). Se `restante_em_voo + est(aberto) <= 2,5 s`, o
 * bloco é decodificado inteiro. Caso contrário, o bloco é dividido em partes
 * nos quadros de menor energia (empate: mais antigo), decodificando-se cada
 * parte que cabe no orçamento restante (`2,5 s - restante_em_voo - já
 * estimado`); a cauda que não cabe NÃO é decodificada e entra na trilha final
 * como `PARTIAL` marcada. É a leitura que garante T1 ≤ 3 s sem exportar
 * prévia: o trecho que não coube fica explicitamente identificado.
 *
 * Sem Android, sem I/O e sem relógio.
 */
object PreviewBlockCosts {
    /** Base do envelope linear (ms). */
    const val LINEAR_BASE_MS: Double = 500.0
    /** Inclinação do envelope linear (ms por segundo de áudio). */
    const val LINEAR_PER_S_MS: Double = 53.0

    /** Estimativa conservadora em ms para `samples` de áudio + `padSamples`. */
    fun estimateMs(samples: Long, padSamples: Long = 0L): Double {
        val w = (samples + padSamples).coerceAtLeast(0L) / 16_000.0
        val r1 = LiveR1DecodeCost.costS(w, maxMode = true) * 1000.0
        val linear = LINEAR_BASE_MS + LINEAR_PER_S_MS * w
        return maxOf(r1, linear)
    }
}

/** Uma parte produzida pela regra do Parar; `decode=false` fica parcial marcada. */
data class PreviewStopPart(
    val wsSample: Long,
    val weSample: Long,
    val decode: Boolean,
    val estimateMs: Double,
)

/** Resultado da regra do Parar para o bloco aberto. */
data class PreviewStopPlan(
    val openWsSample: Long,
    val openWeSample: Long,
    val inFlightRemainingMs: Double,
    val wholeEstimateMs: Double,
    val split: Boolean,
    val parts: List<PreviewStopPart>,
) {
    val decodeParts: List<PreviewStopPart> get() = parts.filter { it.decode }
    val skippedParts: List<PreviewStopPart> get() = parts.filterNot { it.decode }
    val totalEstimateMs: Double
        get() = inFlightRemainingMs + decodeParts.sumOf { it.estimateMs }
}

object PreviewBlockStopPolicy {
    /** Margem entre o orçamento da regra (2,5 s) e o alvo T1 (3,0 s). */
    const val T1_MAX_MS: Long = 3_000L
    /** Orçamento pré-registrado para (em voo + último) no Parar. */
    const val STOP_BUDGET_MS: Double = 2_500.0

    /**
     * Planeja o fechamento do bloco aberto. [inFlightRemainingMs] é a
     * estimativa restante do bloco em voo (0 quando não há bloco em voo).
     * [minEnergyCut] devolve o quadro de menor energia em `[ws+floor, ws+max]`.
     */
    fun plan(
        openWsSample: Long,
        openWeSample: Long,
        inFlightRemainingMs: Double,
        minEnergyCut: (wsSample: Long, weSample: Long, maxPrefixSamples: Long) -> Long?,
        padSamples: Long = 300L * 16L,
        floorSamples: Long = PreviewBlockSegmenter.FLOOR_MS * 16L,
    ): PreviewStopPlan {
        require(openWeSample > openWsSample) { "bloco aberto vazio" }
        val inflight = inFlightRemainingMs.coerceAtLeast(0.0)
        val whole = PreviewBlockCosts.estimateMs(openWeSample - openWsSample, padSamples)
        if (inflight + whole <= STOP_BUDGET_MS) {
            return PreviewStopPlan(
                openWsSample, openWeSample, inflight, whole, split = false,
                parts = listOf(PreviewStopPart(openWsSample, openWeSample, decode = true, estimateMs = whole)),
            )
        }
        val parts = ArrayList<PreviewStopPart>()
        var cursor = openWsSample
        var budget = STOP_BUDGET_MS - inflight
        while (cursor < openWeSample && budget > 0.0) {
            val remaining = openWeSample - cursor
            // O resto inteiro cabe no orçamento: decodifica como uma parte.
            val wholeEst = PreviewBlockCosts.estimateMs(remaining, padSamples)
            if (wholeEst <= budget) {
                parts.add(PreviewStopPart(cursor, openWeSample, decode = true, estimateMs = wholeEst))
                cursor = openWeSample
                break
            }
            // Maior prefixo em fronteira de quadro que cabe no orçamento.
            var maxCut = -1L
            var k = cursor / 320L + 1
            while (k * 320L < openWeSample) {
                val cut = k * 320L
                if (PreviewBlockCosts.estimateMs(cut - cursor, 0L) <= budget) maxCut = cut
                k++
            }
            if (maxCut <= cursor) break
            // Entre os prefixos que cabem, o ponto é o quadro de MENOR energia
            // (empate: o mais antigo). O resto do bloco, que não cabe, vira uma
            // única parte não decodificada (parcial marcada).
            val cut = minEnergyCut(cursor, openWeSample, maxCut - cursor)
                ?.takeIf { it > cursor && it <= openWeSample }
                ?: maxCut
            val est = PreviewBlockCosts.estimateMs(cut - cursor, 0L)
            if (est > budget) break
            parts.add(PreviewStopPart(cursor, cut, decode = true, estimateMs = est))
            cursor = cut
            budget -= est
        }
        if (cursor < openWeSample) {
            parts.add(
                PreviewStopPart(
                    cursor, openWeSample, decode = false,
                    estimateMs = PreviewBlockCosts.estimateMs(openWeSample - cursor, padSamples),
                )
            )
        }
        return PreviewStopPlan(openWsSample, openWeSample, inflight, whole, split = true, parts = parts)
    }
}
