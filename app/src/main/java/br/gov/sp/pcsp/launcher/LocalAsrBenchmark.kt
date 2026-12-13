package br.gov.sp.pcsp.launcher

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
        val loadSecondsByRoute: Map<String, Double>
    )

    data class StreamingRun(
        val points: List<LocalAsrRecommendation.StreamPoint>,
        val winner: LocalAsrRecommendation.Winner?,
        val cancelled: Boolean,
        val allDelayed: Boolean
    )

    /**
     * Candidatos de threads de TODOS os modos/modelos (NPU inclusa):
     * exatamente 1 e depois pares até `C+4` (teto 64) — ex.: C=8 →
     * [1, 2, 4, 6, 8, 10, 12]. Sem ponto automático/default na varredura.
     * `modelId` fica na assinatura para compatibilidade dos chamadores.
     */
    fun threadCandidates(modelId: String): List<Int> {
        val limit = minOf(cores.coerceAtLeast(1) + 4, 64)
        val candidates = mutableListOf(1)
        var threads = 2
        while (threads <= limit) {
            candidates += threads
            threads += 2
        }
        return candidates
    }

    fun runOffline(routes: List<Route>, cancel: () -> Boolean): OfflineRun {
        val totalSamples = runCatching { LocalAsrPcm.sampleCount(benchmarkWav) }.getOrDefault(0L)
        val audioSeconds = totalSamples / 16000.0
        val points = mutableListOf<LocalAsrRecommendation.OfflinePoint>()
        val loadSeconds = mutableMapOf<String, Double>()
        if (audioSeconds <= 0.0) return OfflineRun(points, null, false, loadSeconds)
        for (route in routes) {
            for (threads in threadCandidates(route.modelId)) {
                if (cancel()) return OfflineRun(points, null, true, loadSeconds)
                val engine = try {
                    factory.offline(route.routeId, route.modelId, route.backend, threads)
                } catch (error: Exception) {
                    points += LocalAsrRecommendation.OfflinePoint(
                        route.routeId, route.modelId, route.backend, threads,
                        computeSeconds = 0.0, audioSeconds = audioSeconds,
                        valid = false, error = error.message ?: "fabrica falhou"
                    )
                    continue
                }
                try {
                    // Aquecimento descartado (carga fria medida separadamente).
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
                        continue
                    }
                    val durations = mutableListOf<Double>()
                    val firstTexts = mutableListOf<Double>()
                    var validPasses = 0
                    var failureMessage = ""
                    repeat(2) {
                        if (cancel()) return OfflineRun(points, null, true, loadSeconds)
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
                    }
                    if (cancel()) return OfflineRun(points, null, true, loadSeconds)
                    val valid = validPasses == 2
                    points += LocalAsrRecommendation.OfflinePoint(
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
                } finally {
                    engine.close()
                }
            }
        }
        if (cancel()) return OfflineRun(points, null, true, loadSeconds)
        return OfflineRun(points, LocalAsrRecommendation.compareOffline(points), false, loadSeconds)
    }

    fun runStreaming(routes: List<Route>, cancel: () -> Boolean): StreamingRun {
        val totalSamples = runCatching { LocalAsrPcm.sampleCount(benchmarkWav) }.getOrDefault(0L)
        val points = mutableListOf<LocalAsrRecommendation.StreamPoint>()
        if (totalSamples <= 0L) return StreamingRun(points, null, false, false)
        val audioSeconds = totalSamples / 16000.0
        val tickSamples = 1600 // 100 ms a 16 kHz
        for (route in routes) {
          for (threads in threadCandidates(route.modelId)) {
            if (cancel()) return StreamingRun(points, null, true, false)
            val handle = try {
                factory.streaming(route.routeId, route.modelId, threads)
            } catch (error: Exception) {
                points += LocalAsrRecommendation.StreamPoint(
                    route.routeId, route.modelId, route.chunkMs,
                    burstsMs = emptyList(), firstPreviewMs = null, finishMs = 0.0,
                    valid = false, error = error.message ?: "fabrica falhou",
                    threads = threads, audioSeconds = audioSeconds
                )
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
                }
                if (cancelledNow || cancel()) {
                    return StreamingRun(points, null, true, false)
                }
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
                points += LocalAsrRecommendation.StreamPoint(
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
            } catch (error: Exception) {
                points += LocalAsrRecommendation.StreamPoint(
                    route.routeId, route.modelId, route.chunkMs,
                    burstsMs = emptyList(), firstPreviewMs = null, finishMs = 0.0,
                    valid = false, error = error.message ?: error.javaClass.simpleName,
                    threads = threads, audioSeconds = audioSeconds
                )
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
    }
}
