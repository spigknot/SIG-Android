package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockCostMeasurement
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import java.io.File

/** Benchmark no aparelho (§6.6/§6.7): amostra em cache, um motor por vez.
 *
 * Offline: carga fria separada, um aquecimento descartado e duas passagens
 * validas por ponto de threads. Streaming: o mesmo sweep de threads por
 * rota, ticks de PCM em cadencia real (ritmo injetado) e rajadas reais de
 * decode medidas pelo motor (R02-07) — ticks vazios, o accept do runner e
 * o sleep do ritmo ficam fora dos percentis e da velocidade. Nos dois modos
 * o tempo ate o 1o texto real e medido do inicio da passada/rodada ate a
 * 1a unidade com texto nao-vazio (nunca o progresso nem um zero fabricado).
 * Cancelamento ou falha total nao gera recomendacao aplicavel.
 */
class LocalAsrBenchmark(
    private val factory: Factory,
    private val clockNanos: () -> Long,
    private val benchmarkWav: File,
    private val cores: Int,
    private val pace: (tickMillis: Long, elapsedMs: Double) -> Unit = { _, _ -> }
) {
    /** Fabrica de motores/handles do benchmark (fakes apenas em teste). */
    interface Factory {
        fun offline(routeId: String, modelId: String, backend: String, threads: Int): OfflineEngine
        fun streaming(routeId: String, modelId: String, threads: Int): StreamingHandle
    }

    /** Handle streaming minimo para medir rajadas e previa. */
    interface StreamingHandle {
        fun accept(pcm: ShortArray)
        fun preview(): String
        /** Rajadas reais de decode (ms) medidas pelo motor, em ordem. */
        fun burstsMs(): List<Double> = emptyList()
        /** Maior atraso acumulado medido pelo motor (ms). */
        fun peakDelayMs(): Double = 0.0
        fun finish(): TranscriptionOutcome
        fun close()
    }

    /** Rota medida (offline: backend; streaming: chunkMs do modelo). */
    data class Route(
        val routeId: String,
        val modelId: String,
        val backend: String = "",
        val chunkMs: Int = 0
    )

    data class OfflineRun(
        val points: List<LocalAsrRecommendation.OfflinePoint>,
        val winner: LocalAsrRecommendation.Winner?,
        val cancelled: Boolean,
        val loadSecondsByRoute: Map<String, Double>,
        /** INT-4B §5.2 — rotas que pararam por limite de 3 min ou térmica. */
        val incompleteRoutes: Map<String, String> = emptyMap(),
    )

    data class StreamingRun(
        val points: List<LocalAsrRecommendation.StreamPoint>,
        val winner: LocalAsrRecommendation.Winner?,
        val cancelled: Boolean,
        val allDelayed: Boolean,
        /** INT-4B §5.2 — rotas que pararam por limite de 3 min ou térmica. */
        val incompleteRoutes: Map<String, String> = emptyMap(),
    )

    /** Progresso observável da rodada de benchmark (puro, testável em JVM). */
    data class Progress(
        val routeIndex: Int,
        val totalRoutes: Int,
        val modelId: String,
        val threads: Int,
        val pointIndex: Int,
        val totalPoints: Int,
        val stage: String,
        val completedUnits: Double,
        val totalUnits: Double,
        val elapsedMs: Long,
        val estimatedRemainingMs: Long?,
        val lastResultSummary: String = ""
    ) {
        val fraction: Double
            get() = if (totalUnits > 0.0) (completedUnits / totalUnits).coerceIn(0.0, 1.0) else 0.0

        val percent: Int
            get() = kotlin.math.round(fraction * 100.0).toInt().coerceIn(0, 100)
    }

    /**
     * Candidatos de threads de TODOS os modos/modelos (NPU inclusa):
     * exatamente 1 e depois pares até `C+4` (teto 64) — ex.: C=8 →
     * [1, 2, 4, 6, 8, 10, 12]. Sem ponto automático/default na varredura.
     * `modelId` fica na assinatura para compatibilidade dos chamadores.
     */
    fun threadCandidates(modelId: String): List<Int> = threadCandidatesFor(cores, modelId)

    fun runOffline(
        routes: List<Route>,
        cancel: () -> Boolean,
        onProgress: (Progress) -> Unit = {}
    ): OfflineRun {
        val totalSamples = runCatching { LocalAsrPcm.sampleCount(benchmarkWav) }.getOrDefault(0L)
        val audioSeconds = totalSamples / 16000.0
        val points = mutableListOf<LocalAsrRecommendation.OfflinePoint>()
        val loadSeconds = mutableMapOf<String, Double>()
        if (audioSeconds <= 0.0) return OfflineRun(points, null, false, loadSeconds)
        val pt = java.util.Locale.forLanguageTag("pt-BR")
        val plan = routes.map { it to threadCandidates(it.modelId) }
        val totalRoutes = plan.size
        val totalPoints = plan.sumOf { it.second.size }
        val totalUnits = totalPoints * 3.0
        val runStartNs = clockNanos()
        var completedUnits = 0.0
        var pointIndex = 0
        var lastSummary = ""
        fun emit(routeIdx: Int, modelId: String, threads: Int, stage: String) {
            val elapsedMs = maxOf(0L, (clockNanos() - runStartNs) / 1_000_000L)
            onProgress(
                Progress(
                    routeIndex = routeIdx,
                    totalRoutes = totalRoutes,
                    modelId = modelId,
                    threads = threads,
                    pointIndex = pointIndex,
                    totalPoints = totalPoints,
                    stage = stage,
                    completedUnits = completedUnits,
                    totalUnits = totalUnits,
                    elapsedMs = elapsedMs,
                    estimatedRemainingMs = estimateRemainingMs(elapsedMs, completedUnits, totalUnits),
                    lastResultSummary = lastSummary
                )
            )
        }
        for ((routeIdx0, entry) in plan.withIndex()) {
            val route = entry.first
            val routeIdx = routeIdx0 + 1
            for (threads in entry.second) {
                if (cancel()) return OfflineRun(points, null, true, loadSeconds)
                pointIndex++
                val pointStartUnit = (pointIndex - 1) * 3.0
                emit(routeIdx, route.modelId, threads, "Carregando motor…")
                val engine = try {
                    factory.offline(route.routeId, route.modelId, route.backend, threads)
                } catch (error: Exception) {
                    points += LocalAsrRecommendation.OfflinePoint(
                        route.routeId, route.modelId, route.backend, threads,
                        computeSeconds = 0.0, audioSeconds = audioSeconds,
                        valid = false, error = error.message ?: "fabrica falhou"
                    )
                    completedUnits = pointIndex * 3.0
                    lastSummary = "${LocalAsrCatalog.titleFor(route.modelId)} · $threads threads → falha"
                    emit(routeIdx, route.modelId, threads, "Falha")
                    continue
                }
                try {
                    // Aquecimento descartado (carga fria medida separadamente).
                    emit(routeIdx, route.modelId, threads, "Aquecimento")
                    val warmStart = clockNanos()
                    val warm = engine.transcribe(benchmarkWav, cancel) { }
                    val warmSeconds = (clockNanos() - warmStart) / 1e9
                    if (route.routeId !in loadSeconds) loadSeconds[route.routeId] = warmSeconds
                    if (cancel()) return OfflineRun(points, null, true, loadSeconds)
                    if (warm.status == TranscriptionOutcome.Status.CANCELLED) {
                        return OfflineRun(points, null, true, loadSeconds)
                    }
                    if (warm.status == TranscriptionOutcome.Status.FAILURE) {
                        points += LocalAsrRecommendation.OfflinePoint(
                            route.routeId, route.modelId, route.backend, threads,
                            computeSeconds = 0.0, audioSeconds = audioSeconds,
                            valid = false, error = warm.message
                        )
                        completedUnits = pointIndex * 3.0
                        lastSummary = "${LocalAsrCatalog.titleFor(route.modelId)} · $threads threads → falha"
                        emit(routeIdx, route.modelId, threads, "Falha")
                        continue
                    }
                    completedUnits = pointStartUnit + 1.0
                    val durations = mutableListOf<Double>()
                    val firstTexts = mutableListOf<Double>()
                    var validPasses = 0
                    var failureMessage = ""
                    repeat(2) { passIdx ->
                        if (cancel()) return OfflineRun(points, null, true, loadSeconds)
                        emit(routeIdx, route.modelId, threads, "Passada ${passIdx + 1} de 2")
                        val start = clockNanos()
                        var firstTextPass: Double? = null
                        val outcome = engine.transcribe(
                            benchmarkWav, cancel, { }
                        ) {
                            // 1º texto real da passada: instante do aviso do
                            // motor (1ª unidade com texto), nunca o progresso.
                            if (firstTextPass == null) {
                                firstTextPass = (clockNanos() - start) / 1e9
                            }
                        }
                        val seconds = (clockNanos() - start) / 1e9
                        if (outcome.status == TranscriptionOutcome.Status.SUCCESS) {
                            durations += seconds
                            validPasses++
                            if (outcome.text.isNotBlank()) {
                                // Motor sem aviso de 1º texto: o texto só existe
                                // no fim da passada — esse é o instante honesto.
                                firstTexts += firstTextPass ?: seconds
                            }
                        } else if (outcome.status == TranscriptionOutcome.Status.FAILURE) {
                            failureMessage = outcome.message
                        }
                        completedUnits = pointStartUnit + 2.0 + passIdx
                    }
                    if (cancel()) return OfflineRun(points, null, true, loadSeconds)
                    val valid = validPasses == 2
                    val point = LocalAsrRecommendation.OfflinePoint(
                        route.routeId, route.modelId, route.backend, threads,
                        computeSeconds = if (valid) durations.average() else 0.0,
                        audioSeconds = audioSeconds,
                        valid = valid,
                        error = failureMessage,
                        firstTextSeconds = if (valid && firstTexts.isNotEmpty()) {
                            firstTexts.average()
                        } else {
                            null
                        }
                    )
                    points += point
                    completedUnits = pointIndex * 3.0
                    val resultLabel = if (point.valid && point.speed > 0.0) {
                        String.format(pt, "%.2fx", point.speed)
                    } else {
                        "falha"
                    }
                    lastSummary = "${LocalAsrCatalog.titleFor(route.modelId)} · $threads threads → $resultLabel"
                    emit(routeIdx, route.modelId, threads, "Concluído")
                } finally {
                    engine.close()
                }
            }
        }
        if (cancel()) return OfflineRun(points, null, true, loadSeconds)
        return OfflineRun(points, LocalAsrRecommendation.compareOffline(points), false, loadSeconds)
    }

    fun runStreaming(
        routes: List<Route>,
        cancel: () -> Boolean,
        onProgress: (Progress) -> Unit = {}
    ): StreamingRun {
        val totalSamples = runCatching { LocalAsrPcm.sampleCount(benchmarkWav) }.getOrDefault(0L)
        val points = mutableListOf<LocalAsrRecommendation.StreamPoint>()
        if (totalSamples <= 0L) return StreamingRun(points, null, false, false)
        val audioSeconds = totalSamples / 16000.0
        val tickSamples = 1600 // 100 ms a 16 kHz
        val pt = java.util.Locale.forLanguageTag("pt-BR")
        val plan = routes.map { it to threadCandidates(it.modelId) }
        val totalRoutes = plan.size
        val totalPoints = plan.sumOf { it.second.size }
        val totalUnits = totalPoints.toDouble()
        val runStartNs = clockNanos()
        var completedUnits = 0.0
        var pointIndex = 0
        var lastSummary = ""
        fun emit(routeIdx: Int, modelId: String, threads: Int, stage: String) {
            val elapsedMs = maxOf(0L, (clockNanos() - runStartNs) / 1_000_000L)
            onProgress(
                Progress(
                    routeIndex = routeIdx,
                    totalRoutes = totalRoutes,
                    modelId = modelId,
                    threads = threads,
                    pointIndex = pointIndex,
                    totalPoints = totalPoints,
                    stage = stage,
                    completedUnits = completedUnits,
                    totalUnits = totalUnits,
                    elapsedMs = elapsedMs,
                    estimatedRemainingMs = estimateRemainingMs(elapsedMs, completedUnits, totalUnits),
                    lastResultSummary = lastSummary
                )
            )
        }
        for ((routeIdx0, entry) in plan.withIndex()) {
          val route = entry.first
          val routeIdx = routeIdx0 + 1
          for (threads in entry.second) {
            if (cancel()) return StreamingRun(points, null, true, false)
            pointIndex++
            val pointStartUnit = (pointIndex - 1).toDouble()
            emit(routeIdx, route.modelId, threads, "Carregando motor…")
            val handle = try {
                factory.streaming(route.routeId, route.modelId, threads)
            } catch (error: Exception) {
                points += LocalAsrRecommendation.StreamPoint(
                    route.routeId, route.modelId, route.chunkMs,
                    burstsMs = emptyList(), firstPreviewMs = null, finishMs = 0.0,
                    valid = false, error = error.message ?: "fabrica falhou",
                    threads = threads, audioSeconds = audioSeconds
                )
                completedUnits = pointIndex.toDouble()
                lastSummary = "${LocalAsrCatalog.titleFor(route.modelId)} · $threads threads → falha"
                emit(routeIdx, route.modelId, threads, "Falha")
                continue
            }
            try {
                var firstPreviewMs = -1.0
                var firstTextMs: Double? = null
                var previousPreview = ""
                val startNanos = clockNanos()
                var offset = 0L
                var tickIndex = 0L
                var cancelledNow = false
                while (offset < totalSamples) {
                    if (cancel()) {
                        cancelledNow = true
                        break
                    }
                    val end = minOf(totalSamples, offset + tickSamples)
                    val pcm = LocalAsrPcm.readRange(benchmarkWav, offset, end)
                    handle.accept(pcm)
                    // Primeira prévia capturada antes da pausa do ritmo: o
                    // instante é o do fim do accept, não o fim do sleep.
                    val preview = handle.preview()
                    if (preview.isNotBlank() && preview != previousPreview) {
                        if (firstPreviewMs < 0.0) {
                            firstPreviewMs = (clockNanos() - startNanos) / 1e6
                            // 1º texto real = esta 1ª prévia não-vazia observada.
                            firstTextMs = firstPreviewMs
                        }
                        previousPreview = preview
                    }
                    if (cancel()) {
                        cancelledNow = true
                        break
                    }
                    // Ritmo absoluto: o deadline do tick é start+(k+1)*100 ms,
                    // independente do compute acumulado; a pausa só completa
                    // até ele. As rajadas do percentil são as reais do motor
                    // (handle.burstsMs) — nem este accept nem o sleep entram.
                    val deadlineNs = startNanos + (tickIndex + 1) * TICK_MS * 1_000_000L
                    val remainingMs = maxOf(0L, (deadlineNs - clockNanos()) / 1_000_000L)
                    pace(remainingMs, 0.0)
                    offset = end
                    tickIndex++
                    if (tickIndex == 1L || tickIndex % 10L == 0L || offset >= totalSamples) {
                        val innerFraction = (offset.toDouble() / totalSamples.toDouble()).coerceIn(0.0, 1.0)
                        completedUnits = pointStartUnit + innerFraction * 0.95
                        val innerPct = kotlin.math.round(innerFraction * 100.0).toInt().coerceIn(0, 100)
                        emit(routeIdx, route.modelId, threads, "Streaming ($innerPct%)")
                    }
                }
                if (cancelledNow || cancel()) {
                    return StreamingRun(points, null, true, false)
                }
                emit(routeIdx, route.modelId, threads, "Finalizando…")
                val bursts = handle.burstsMs()
                if (cancel()) return StreamingRun(points, null, true, false)
                // Custo do finish medido à parte: a velocidade streaming soma
                // as rajadas pré-finish com este custo (sem sleeps de ritmo).
                val finishStartNs = clockNanos()
                val outcome = handle.finish()
                val finishComputeMs = (clockNanos() - finishStartNs) / 1e6
                if (cancel()) return StreamingRun(points, null, true, false)
                val finishMs = (clockNanos() - startNanos) / 1e6
                // Sem prévia observada, o 1º texto real é o do finish() —
                // o instante em que ele ficou disponível, nunca zero.
                if (firstTextMs == null &&
                    outcome.status == TranscriptionOutcome.Status.SUCCESS &&
                    outcome.text.isNotBlank()
                ) {
                    firstTextMs = finishMs
                }
                val valid = outcome.status == TranscriptionOutcome.Status.SUCCESS &&
                    bursts.isNotEmpty() && outcome.text.isNotBlank()
                val point = LocalAsrRecommendation.StreamPoint(
                    route.routeId, route.modelId, route.chunkMs,
                    burstsMs = bursts,
                    firstPreviewMs = firstPreviewMs.takeIf { it >= 0.0 },
                    finishMs = finishMs,
                    valid = valid,
                    error = if (valid) "" else outcome.message,
                    threads = threads,
                    firstTextMs = firstTextMs,
                    audioSeconds = audioSeconds,
                    finishComputeMs = finishComputeMs
                )
                points += point
                completedUnits = pointIndex.toDouble()
                val resultLabel = if (point.valid && point.speed > 0.0) {
                    String.format(pt, "%.0f%% no prazo · %.2fx", point.onTimePct, point.speed)
                } else {
                    "falha"
                }
                lastSummary = "${LocalAsrCatalog.titleFor(route.modelId)} · $threads threads → $resultLabel"
                emit(routeIdx, route.modelId, threads, "Concluído")
            } catch (error: Exception) {
                points += LocalAsrRecommendation.StreamPoint(
                    route.routeId, route.modelId, route.chunkMs,
                    burstsMs = emptyList(), firstPreviewMs = null, finishMs = 0.0,
                    valid = false, error = error.message ?: error.javaClass.simpleName,
                    threads = threads, audioSeconds = audioSeconds
                )
                completedUnits = pointIndex.toDouble()
                lastSummary = "${LocalAsrCatalog.titleFor(route.modelId)} · $threads threads → falha"
                emit(routeIdx, route.modelId, threads, "Falha")
            } finally {
                handle.close()
            }
          }
        }
        if (cancel()) return StreamingRun(points, null, true, false)
        val validPoints = points.filter { it.valid }
        val allDelayed = validPoints.isNotEmpty() && validPoints.none { it.apto }
        return StreamingRun(
            points,
            LocalAsrRecommendation.compareStreaming(points),
            false,
            allDelayed
        )
    }

    companion object {
        const val TICK_MS = 100L

        /** INT-4B §5.1 — candidatos de threads para um plano (sem instanciar o runner). */
        fun threadCandidatesFor(cores: Int, modelId: String): List<Int> {
            val limit = minOf(cores.coerceAtLeast(1) + 4, 64)
            val candidates = mutableListOf(1)
            var threads = 2
            while (threads <= limit) {
                candidates += threads
                threads += 2
            }
            return candidates
        }

        /** Estima tempo restante (ms) a partir do decorrido e das unidades concluídas. */
        fun estimateRemainingMs(elapsedMs: Long, completedUnits: Double, totalUnits: Double): Long? {
            if (elapsedMs <= 0L || completedUnits <= 0.0 || totalUnits <= 0.0) return null
            if (completedUnits >= totalUnits) return 0L
            val remainingUnits = totalUnits - completedUnits
            return kotlin.math.round((elapsedMs / completedUnits) * remainingUnits)
                .toLong()
                .coerceAtLeast(0L)
        }

        /** Formata duração legível em pt-BR (ex.: "42 s", "2 min 15 s", "1 h 5 min"). */
        fun formatDuration(ms: Long): String {
            val totalSeconds = kotlin.math.round(ms.coerceAtLeast(0L) / 1000.0).toLong()
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return when {
                hours > 0L -> if (minutes > 0L) "$hours h $minutes min" else "$hours h"
                minutes > 0L -> if (seconds > 0L) "$minutes min $seconds s" else "$minutes min"
                else -> "$seconds s"
            }
        }
    }
}

/**
 * INT-4B §5.1 — **seleção do que medir** no benchmark da tela de modelos locais.
 *
 * Uma lista de itens instalados da categoria; no Whisper cada rota pronta é um
 * item. Na primeira vez nada vem marcado; depois vale a última escolha salva.
 * O total é a soma das estimativas e fica "tempo desconhecido" quando algum
 * item selecionado não tem base para estimar.
 */
data class BenchmarkChoice(
    val id: String,
    val modelId: String,
    val routeId: String,
    val title: String,
    /** Rota concreta do Whisper (quando for item de Whisper). */
    val whisperRoute: PreviewBlockRoute? = null,
    val whisper: Boolean = false,
    /** INT-6C §4.1 — estimativa em MILISSEGUNDOS até a formatação (unidade explícita). */
    val estimateMs: Long? = null,
)

object LocalAsrBenchmarkSelection {
    const val PREF_OFFLINE = "benchmark_selected_offline"
    const val PREF_STREAMING = "benchmark_selected_streaming"

    fun decode(raw: String?): Set<String> =
        raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun encode(ids: Set<String>): String = ids.sorted().joinToString(",")

    /** `stored == null` = primeira vez: nada marcado. Depois, a última escolha. */
    fun initialSelection(stored: String?, items: List<BenchmarkChoice>): Set<String> {
        if (stored == null) return emptySet()
        val valid = items.map { it.id }.toSet()
        return decode(stored).filter { it in valid }.toSet()
    }

    fun totalEstimateMs(items: List<BenchmarkChoice>, selected: Set<String>): Long? {
        val chosen = items.filter { it.id in selected }
        if (chosen.isEmpty()) return 0L
        if (chosen.any { it.estimateMs == null }) return null
        return chosen.sumOf { it.estimateMs ?: 0L }
    }

    /** INT-6C §4.1 — recebe MILISSEGUNDOS e formata uma única vez. */
    fun estimateText(millis: Long?): String = when {
        millis == null -> "tempo desconhecido"
        millis < 1_000L -> "menos de 1 s"
        else -> LocalAsrBenchmark.formatDuration(millis)
    }

    fun itemTitle(title: String, estimateMs: Long?): String =
        "$title — ${estimateText(estimateMs)}"
}

/**
 * INT-4B §5.1 — estimativa de duração a partir dos resultados já salvos (sem
 * base = `null`; nunca inventa tempo). Para Whisper: pontos de threads do
 * plano × (aquecimento + medida). Para os demais: varredura de threads atual
 * × passadas do plano de hoje.
 */
object LocalAsrBenchmarkEstimate {
    private fun media(valor: List<Double>): Double? =
        valor.filter { it.isFinite() && it > 0.0 }.takeIf { it.isNotEmpty() }?.average()

    fun offline(
        entries: List<LocalAsrBenchmarkStore.OfflineEntry>,
        routeId: String,
        plannedPoints: Int,
        whisper: Boolean,
    ): Long? {
        val pontos = entries.filter { it.routeId == routeId }
            .flatMap { it.points }
            .filter { it.valid && it.computeSeconds > 0.0 }
        val media = media(pontos.map { it.computeSeconds }) ?: return null
        val passadas = if (whisper) 2.0 else 3.0
        val carga = entries.filter { it.routeId == routeId }.mapNotNull {
            it.loadSecondsByRoute[routeId]
        }.firstOrNull() ?: 0.0
        return kotlin.math.round((carga + plannedPoints * passadas * media) * 1000.0).toLong()
    }

    fun streaming(
        entries: List<LocalAsrBenchmarkStore.StreamingEntry>,
        routeId: String,
        plannedPoints: Int,
        whisper: Boolean,
    ): Long? {
        val pontos = entries.filter { it.routeId == routeId }
            .flatMap { it.points }
            .filter { it.valid && it.audioSeconds > 0.0 && it.computeSeconds > 0.0 }
        val media = media(pontos.map { it.computeSeconds }) ?: return null
        val audio = if (whisper) 0.0 else (pontos.map { it.audioSeconds }.average())
        // INT-6C §4.1 — no streaming Whisper cada ponto faz aquecimento +
        // medida (runStreaming chama decode duas vezes); os dois contam.
        val passadas = if (whisper) 2.0 else 1.0
        return kotlin.math.round(plannedPoints * passadas * (audio + media) * 1000.0).toLong()
    }
}

/** INT-4B §5.2 — identidade estável de um item de rota do Whisper no benchmark. */
object WhisperBenchmarkIds {
    fun routeKey(model: WhisperLocalModel, route: PreviewBlockRoute): String =
        "whisper:${model.key}:${route.id}"

    fun isWhisperRoute(routeId: String): Boolean = routeId.startsWith("whisper:")
}

/**
 * INT-4B §5.2 — plano puro do benchmark do Whisper: threads por rota e as
 * paradas (limite de 3 min por rota, térmica grave ou cancelamento).
 *
 * Threads: na NPU, só o valor atual; na CPU, o valor atual primeiro e depois
 * 2, 4, 6 e 8, sem repetir e sem passar dos núcleos do aparelho.
 */
object WhisperBenchmarkPlanner {
    const val ROUTE_LIMIT_MS: Long = 3L * 60L * 1000L
    /** `PowerManager.THERMAL_STATUS_SEVERE` (constante Android, sem dependência). */
    const val THERMAL_SEVERE: Int = 3

    enum class Stop { NONE, ROUTE_LIMIT, THERMAL, CANCELLED }

    fun threadsForRoute(route: PreviewBlockRoute, currentThreads: Int, cores: Int): List<Int> {
        val nucleos = cores.coerceAtLeast(1)
        val atual = currentThreads.coerceIn(1, nucleos)
        if (route == PreviewBlockRoute.ORT_NPU || route == PreviewBlockRoute.ORT_HYBRID) {
            return listOf(atual)
        }
        return (listOf(atual) + listOf(2, 4, 6, 8)).distinct().filter { it <= nucleos }
    }

    fun pointsForRoute(route: PreviewBlockRoute, currentThreads: Int, cores: Int): List<Int> =
        threadsForRoute(route, currentThreads, cores)

    fun stopReason(elapsedMs: Long, thermalStatus: Int, cancelled: Boolean): Stop = when {
        cancelled -> Stop.CANCELLED
        thermalStatus >= THERMAL_SEVERE -> Stop.THERMAL
        elapsedMs >= ROUTE_LIMIT_MS -> Stop.ROUTE_LIMIT
        else -> Stop.NONE
    }

    fun reasonText(stop: Stop): String = when (stop) {
        Stop.NONE -> ""
        Stop.ROUTE_LIMIT -> "incompleto: limite de 3 min por rota"
        Stop.THERMAL -> "incompleto: térmica grave"
        Stop.CANCELLED -> "cancelado"
    }
}

/**
 * INT-4B §5.4 — custo do bloco de 20 s **medido no próprio aparelho** para o
 * Streaming emulado. Vale no lugar da tabela fixa com os mesmos limites de
 * hoje; resultado incompleto ou com falha não substitui a tabela. A fonte
 * carrega a data do teste para o motivo na tela.
 */
object WhisperBlockMeasurement {

    fun deviceCost(
        entries: List<LocalAsrBenchmarkStore.StreamingEntry>,
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        currentThreads: Int,
    ): PreviewBlockCostMeasurement? {
        val key = WhisperBenchmarkIds.routeKey(model, route)
        val entry = entries.filter { it.routeId == key && !it.incomplete }
            .maxByOrNull { it.savedAtMs } ?: return null
        val point = entry.points.firstOrNull {
            it.valid && it.chunkMs == 20_000 && it.burstsMs.isNotEmpty() && it.threads == currentThreads
        } ?: return null
        val costS = point.burstsMs.sum() / 1000.0
        if (!costS.isFinite() || costS <= 0.0) return null
        val data = java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT,
            java.util.Locale.forLanguageTag("pt-BR"),
        ).format(java.util.Date(entry.savedAtMs))
        return PreviewBlockCostMeasurement(
            model = model.previewModel,
            route = route,
            cost20sMaxS = costS,
            source = "teste no aparelho em $data",
            sessionMeasured = false,
        )
    }
}
