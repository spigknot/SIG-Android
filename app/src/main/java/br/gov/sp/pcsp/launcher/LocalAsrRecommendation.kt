package br.gov.sp.pcsp.launcher

/** Recomendacao por hardware e comparacao de benchmarks (§6.5-§6.7), pura.
 *
 * Sem instalados: estimativa local por espaco/RAM/nucleos/ABI, sem rede e sem
 * inferencia, eliminando incompativeis e os que nao cabem com margem. Com
 * instalados: pontos medidos no aparelho decidem, com empates de 5% para
 * menos threads e depois Qualcomm/NPU. Nada aqui baixa nem instala.
 */
object LocalAsrRecommendation {

    /** Canal ao qual a recomendacao pode ser aplicada. */
    enum class Channel { OFFLINE, STREAMING }

    /** Candidato a estimativa (sem instalados) ou rota medida. */
    data class Candidate(
        val routeId: String,
        val modelId: String,
        val backend: String = "",
        val bytes: Long,
        val eligible: Boolean = true,
        val ineligibilityReason: String = ""
    )

    /** Estimativa pelo hardware, com selo e motivos de exclusao. */
    data class Estimate(
        val candidate: Candidate?,
        val seal: String = "Estimativa pelo hardware — sem teste",
        val reasons: List<String> = emptyList()
    )

    /** Vencedor de uma comparacao medida. */
    data class Winner(
        val routeId: String,
        val modelId: String,
        val backend: String = "",
        val threads: Int? = null,
        val label: String = ""
    )

    private fun fits(candidate: Candidate, freeBytes: Long, marginBytes: Long): Boolean =
        candidate.eligible && candidate.bytes >= 0 && candidate.bytes + marginBytes <= freeBytes

    private fun exclusionReasons(
        candidates: List<Candidate>,
        freeBytes: Long,
        marginBytes: Long
    ): List<String> {
        val reasons = mutableListOf<String>()
        for (candidate in candidates) {
            if (!candidate.eligible) {
                reasons += "${candidate.routeId}: ${candidate.ineligibilityReason.ifBlank { "incompativel" }}"
            } else if (candidate.bytes + marginBytes > freeBytes) {
                reasons += "${candidate.routeId}: nao cabe com margem " +
                    "(${candidate.bytes} bytes, livres ${freeBytes})"
            }
        }
        return reasons
    }

    /** Offline sem instalados: TAGARELA, depois Qualcomm NPU elegivel, depois CPU. */
    fun estimateOffline(
        candidates: List<Candidate>,
        freeBytes: Long,
        marginBytes: Long
    ): Estimate {
        val order = listOf("local.tagarela", "local.qualcomm+npu", "local.qualcomm+cpu")
        val picked = order.firstNotNullOfOrNull { routeId ->
            candidates.firstOrNull { it.routeId == routeId && fits(it, freeBytes, marginBytes) }
        }
        return Estimate(picked, reasons = exclusionReasons(candidates, freeBytes, marginBytes))
    }

    /** Streaming sem instalados: N1120 se C<=4 ou pouca memoria, senao N560. */
    fun estimateStreaming(
        candidates: List<Candidate>,
        cores: Int,
        lowMemory: Boolean,
        freeBytes: Long,
        marginBytes: Long
    ): Estimate {
        val preferred = when {
            cores <= 4 || lowMemory -> LocalAsrCatalog.N1120_ID
            else -> LocalAsrCatalog.N560_ID
        }
        val order = mutableListOf(preferred)
        for (candidateId in listOf(
            LocalAsrCatalog.N560_ID, LocalAsrCatalog.N1120_ID, LocalAsrCatalog.N320_ID
        )) {
            if (candidateId !in order) order += candidateId
        }
        val picked = order.firstNotNullOfOrNull { routeId ->
            candidates.firstOrNull { it.routeId == routeId && fits(it, freeBytes, marginBytes) }
        }
        return Estimate(picked, reasons = exclusionReasons(candidates, freeBytes, marginBytes))
    }

    /** Ponto offline medido: velocidade = duracao real / compute; RTF inverso. */
    data class OfflinePoint(
        val routeId: String,
        val modelId: String,
        val backend: String = "",
        val threads: Int,
        val computeSeconds: Double,
        val audioSeconds: Double,
        val valid: Boolean = true,
        val error: String = ""
    ) {
        val speed: Double
            get() = if (valid && computeSeconds > 0.0 && computeSeconds.isFinite()) {
                audioSeconds / computeSeconds
            } else {
                0.0
            }
        val rtf: Double get() = if (speed > 0.0) 1.0 / speed else Double.POSITIVE_INFINITY
    }

    /** Melhor ponto por rota: mais rapido; dentro de 5%, menos threads. */
    fun bestPerRoute(points: List<OfflinePoint>): Map<String, OfflinePoint> {
        val valid = points.filter { it.valid && it.speed > 0.0 && it.speed.isFinite() }
        return valid.groupBy { it.routeId }.mapValues { (_, routePoints) ->
            val bestSpeed = routePoints.maxOf { it.speed }
            routePoints.filter { it.speed >= bestSpeed * 0.95 }
                .minWithOrNull(compareBy<OfflinePoint> { it.threads }.thenByDescending { it.speed })
                ?: routePoints.first()
        }
    }

    /** Compara rotas: dentro de 5% do melhor, Qualcomm vence; NPU vence a propria CPU. */
    fun compareOffline(points: List<OfflinePoint>): Winner? {
        val bestByRoute = bestPerRoute(points).values
        if (bestByRoute.isEmpty()) return null
        val bestSpeed = bestByRoute.maxOf { it.speed }
        val contenders = bestByRoute.filter { it.speed >= bestSpeed * 0.95 }
        val preference = listOf("local.qualcomm+npu", "local.qualcomm+cpu", "local.tagarela")
        val chosen = preference.firstNotNullOfOrNull { routeId ->
            contenders.firstOrNull { it.routeId == routeId }
        } ?: contenders.maxByOrNull { it.speed } ?: return null
        return Winner(
            routeId = chosen.routeId,
            modelId = chosen.modelId,
            backend = chosen.backend,
            threads = chosen.threads,
            label = chosen.routeId
        )
    }

    /**
     * Ponto streaming medido em cadencia real, por rajada de decode.
     *
     * [firstPreviewMs] nulo significa que nenhuma prévia foi observada: é
     * ausência de medição, nunca uma latência de zero milissegundos (A12).
     * Um valor presente é o instante real da primeira prévia.
     */
    data class StreamPoint(
        val routeId: String,
        val modelId: String,
        val chunkMs: Int,
        val burstsMs: List<Double>,
        val firstPreviewMs: Double?,
        val finishMs: Double,
        val valid: Boolean = true,
        val error: String = ""
    ) {
        /** Houve prévia observada durante a medição. */
        val hasFirstPreview: Boolean get() = firstPreviewMs != null
        val onTimePct: Double
            get() {
                if (!valid || burstsMs.isEmpty()) return 0.0
                val onTime = burstsMs.count { it <= chunkMs }
                return onTime * 100.0 / burstsMs.size
            }
        val p50: Double get() = percentile(burstsMs, 0.50)
        val p95: Double get() = percentile(burstsMs, 0.95)
        val apto: Boolean get() = valid && burstsMs.isNotEmpty() && onTimePct >= 99.0 && p95 <= chunkMs
    }

    fun percentile(values: List<Double>, quantile: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val index = kotlin.math.ceil(quantile * sorted.size).toInt() - 1
        return sorted[index.coerceIn(0, sorted.lastIndex)]
    }

    private val streamPriority = listOf(
        LocalAsrCatalog.N560_ID,
        LocalAsrCatalog.N320_ID,
        LocalAsrCatalog.N1120_ID
    )

    /** Compara modelos streaming: aptos por prioridade; senao maior % no prazo. */
    fun compareStreaming(points: List<StreamPoint>): Winner? {
        val valid = points.filter { it.valid && it.burstsMs.isNotEmpty() }
        if (valid.isEmpty()) return null
        val aptos = valid.filter { it.apto }
        if (aptos.isNotEmpty()) {
            val chosen = streamPriority.firstNotNullOfOrNull { modelId ->
                aptos.firstOrNull { it.modelId == modelId }
            } ?: aptos.first()
            return Winner(chosen.routeId, chosen.modelId, label = chosen.routeId)
        }
        val chosen = valid.sortedWith(
            compareByDescending<StreamPoint> { it.onTimePct }
                .thenBy { it.p95 / maxOf(1, it.chunkMs) }
                .thenBy { streamPriority.indexOf(it.modelId).let { idx -> if (idx < 0) Int.MAX_VALUE else idx } }
        ).firstOrNull() ?: return null
        return Winner(chosen.routeId, chosen.modelId, label = chosen.routeId)
    }

    /** Aplica o vencedor somente no canal de origem (modelo/rota editavel). */
    fun applyWinner(
        state: LocalAsrSettings.State,
        channel: Channel,
        winner: Winner
    ): LocalAsrSettings.State = when (channel) {
        Channel.OFFLINE -> state.copy(restId = winner.modelId)
        Channel.STREAMING -> state.copy(streamId = winner.modelId)
    }
}
