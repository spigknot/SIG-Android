package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 C03: estimativa sem instalados e comparacoes medidas (fake clock). */
class LocalAsrRecommendationTest {

    private fun candidate(routeId: String, bytes: Long, eligible: Boolean = true, reason: String = "") =
        LocalAsrRecommendation.Candidate(
            routeId = routeId,
            modelId = routeId.substringBefore('+'),
            backend = routeId.substringAfter('+', ""),
            bytes = bytes,
            eligible = eligible,
            ineligibilityReason = reason
        )

    @Test
    fun estimateOffline_prefersTagarela_thenNpu_thenCpu() {
        val candidates = listOf(
            candidate("local.qualcomm+cpu", 1000),
            candidate("local.qualcomm+npu", 500),
            candidate("local.tagarela", 800)
        )
        val estimate = LocalAsrRecommendation.estimateOffline(candidates, freeBytes = 10_000, marginBytes = 100)
        assertEquals("local.tagarela", estimate.candidate?.routeId)
        assertEquals("Estimativa pelo hardware — sem teste", estimate.seal)

        val noTag = LocalAsrRecommendation.estimateOffline(
            candidates.filter { it.routeId != "local.tagarela" }, 10_000, 100
        )
        assertEquals("local.qualcomm+npu", noTag.candidate?.routeId)
    }

    @Test
    fun estimateOffline_nothingFits_explainsWhy() {
        val candidates = listOf(
            candidate("local.tagarela", 999_999),
            candidate("local.qualcomm+npu", 500, eligible = false, reason = "SoC incompativel")
        )
        val estimate = LocalAsrRecommendation.estimateOffline(candidates, freeBytes = 1000, marginBytes = 100)
        assertNull(estimate.candidate)
        assertTrue(estimate.reasons.any { it.contains("SoC") })
        assertTrue(estimate.reasons.any { it.contains("nao cabe") })
    }

    @Test
    fun estimateStreaming_coresAndLowMemory() {
        val candidates = listOf(
            candidate("local.n320", 700),
            candidate("local.n560", 700),
            candidate("local.n1120", 700)
        )
        assertEquals(
            "local.n560",
            LocalAsrRecommendation.estimateStreaming(candidates, cores = 8, lowMemory = false, freeBytes = 10_000, marginBytes = 0).candidate?.routeId
        )
        assertEquals(
            "local.n1120",
            LocalAsrRecommendation.estimateStreaming(candidates, cores = 4, lowMemory = false, freeBytes = 10_000, marginBytes = 0).candidate?.routeId
        )
        assertEquals(
            "local.n1120",
            LocalAsrRecommendation.estimateStreaming(candidates, cores = 8, lowMemory = true, freeBytes = 10_000, marginBytes = 0).candidate?.routeId
        )
        // Nao elegivel preferido cai para o primeiro compativel 560 -> 1120 -> 320.
        val without560 = candidates.filter { it.routeId != "local.n560" }
        assertEquals(
            "local.n1120",
            LocalAsrRecommendation.estimateStreaming(without560, cores = 8, lowMemory = false, freeBytes = 10_000, marginBytes = 0).candidate?.routeId
        )
    }

    private fun point(
        routeId: String, threads: Int, compute: Double, audio: Double = 10.0, valid: Boolean = true
    ) = LocalAsrRecommendation.OfflinePoint(
        routeId = routeId,
        modelId = routeId.substringBefore('+'),
        backend = routeId.substringAfter('+', ""),
        threads = threads,
        computeSeconds = compute,
        audioSeconds = audio,
        valid = valid
    )

    @Test
    fun bestPerRoute_within5Percent_prefersFewerThreads() {
        val points = listOf(
            point("local.tagarela", 2, 6.0),   // 1.667x
            point("local.tagarela", 4, 5.8),   // 1.724x (melhor)
            point("local.tagarela", 6, 9.0)    // piora com mais threads
        )
        val best = LocalAsrRecommendation.bestPerRoute(points).getValue("local.tagarela")
        assertEquals(2, best.threads)
    }

    @Test
    fun compareOffline_tiePrefersQualcommThenNpu() {
        val points = listOf(
            point("local.tagarela", 4, 5.0),
            point("local.qualcomm+cpu", 2, 5.1),
            point("local.qualcomm+npu", 2, 5.2)
        )
        val winner = LocalAsrRecommendation.compareOffline(points)
        assertEquals("local.qualcomm+npu", winner?.routeId)
    }

    @Test
    fun wavSynthetic2sInHalfSecond_is4x_rtf025() {
        val point = point("local.tagarela", 4, compute = 0.5, audio = 2.0)
        assertEquals(4.0, point.speed, 1e-9)
        assertEquals(0.25, point.rtf, 1e-9)
    }

    private fun streamPoint(
        modelId: String, chunkMs: Int, bursts: List<Double>, valid: Boolean = true,
        threads: Int = 0, firstTextMs: Double? = 100.0,
        audioSeconds: Double = 10.0, finishComputeMs: Double = 0.0
    ) = LocalAsrRecommendation.StreamPoint(
        routeId = modelId, modelId = modelId, chunkMs = chunkMs,
        burstsMs = bursts, firstPreviewMs = 100.0, finishMs = 1000.0, valid = valid,
        threads = threads, firstTextMs = firstTextMs,
        audioSeconds = audioSeconds, finishComputeMs = finishComputeMs
    )

    @Test
    fun streaming_aptoPriority560then320then1120() {
        val points = listOf(
            streamPoint("local.n1120", 1120, List(10) { 100.0 }),
            streamPoint("local.n320", 320, List(10) { 100.0 }),
            streamPoint("local.n560", 560, List(10) { 100.0 })
        )
        assertEquals("local.n560", LocalAsrRecommendation.compareStreaming(points)?.modelId)
    }

    @Test
    fun streaming_allDelayed_picksHighestOnTimePct() {
        val points = listOf(
            streamPoint("local.n320", 320, listOf(400.0, 400.0, 100.0)), // 33%
            streamPoint("local.n560", 560, listOf(600.0, 100.0, 100.0))  // 66%
        )
        val winner = LocalAsrRecommendation.compareStreaming(points)
        assertEquals("local.n560", winner?.modelId)
    }

    @Test
    fun streaming_noValidPoint_noWinner() {
        val points = listOf(
            streamPoint("local.n320", 320, emptyList(), valid = false),
            streamPoint("local.n560", 560, emptyList(), valid = false)
        )
        assertNull(LocalAsrRecommendation.compareStreaming(points))
        assertNull(LocalAsrRecommendation.compareOffline(emptyList()))
    }

    @Test
    fun offlineSpeed_3sAudioOver1sCompute_is3x_firstTextNullWhenAbsent() {
        val point = point("local.tagarela", 4, compute = 1.0, audio = 3.0)
        assertEquals(3.0, point.speed, 1e-9)
        assertEquals(1.0 / 3.0, point.rtf, 1e-9)
        // Sem medicao de 1o texto: ausente, nunca zero fabricado.
        assertNull(point.firstTextSeconds)
    }

    @Test
    fun streamingSpeed_audioOverBurstsPlusFinishCost() {
        val point = streamPoint(
            "local.n560", 560, listOf(40.0, 55.0),
            audioSeconds = 2.0, finishComputeMs = 100.0
        )
        // (40 + 55 + finish 100) ms de inferencia; ritmo fora da conta.
        assertEquals(0.195, point.computeSeconds, 1e-9)
        assertEquals(2.0 / 0.195, point.speed, 1e-9)
        assertEquals(0.195 / 2.0, point.rtf, 1e-9)
    }

    @Test
    fun streamingFirstTextAbsent_isNullNotZero() {
        val point = streamPoint("local.n320", 320, listOf(10.0), firstTextMs = null)
        assertNull(point.firstTextMs)
        assertEquals(false, point.hasFirstText)
    }

    @Test
    fun bestStreamingPerModel_aptoThenFewerThreads_winnerCarriesThreads() {
        val points = listOf(
            streamPoint("local.n560", 560, listOf(600.0), threads = 2), // atraso
            streamPoint("local.n560", 560, listOf(100.0), threads = 6), // apto
            streamPoint("local.n560", 560, listOf(100.0), threads = 4), // apto
            streamPoint("local.n320", 320, listOf(100.0), threads = 1) // apto
        )
        val best = LocalAsrRecommendation.bestStreamingPerModel(points)
        assertEquals(4, best.getValue("local.n560").threads)
        assertEquals(1, best.getValue("local.n320").threads)
        val winner = LocalAsrRecommendation.compareStreaming(points)
        assertEquals("local.n560", winner?.modelId)
        assertEquals(4, winner?.threads)
    }

    @Test
    fun applyWinner_onlyOriginChannelChanges() {
        val state = LocalAsrSettings.State(
            restId = "servidor", streamId = "servidor", batchIds = listOf("local.tagarela")
        )
        val offline = LocalAsrRecommendation.applyWinner(
            state, LocalAsrRecommendation.Channel.OFFLINE,
            LocalAsrRecommendation.Winner("local.qualcomm+cpu", "local.qualcomm", "cpu", 2)
        )
        assertEquals("local.qualcomm", offline.restId)
        assertEquals("servidor", offline.streamId)
        assertEquals(listOf("local.tagarela"), offline.batchIds)

        val streaming = LocalAsrRecommendation.applyWinner(
            state, LocalAsrRecommendation.Channel.STREAMING,
            LocalAsrRecommendation.Winner("local.n560", "local.n560")
        )
        assertEquals("servidor", streaming.restId)
        assertEquals("local.n560", streaming.streamId)
    }

    @Test
    fun recommendedThreadsOffline_returnsIdealPerMeasuredModel() {
        val points = listOf(
            point("local.tagarela", 2, 6.0),
            point("local.tagarela", 4, 3.0), // melhor tagarela: 4
            point("local.qualcomm-cpu", 4, 4.0),
            point("local.qualcomm-cpu", 6, 2.0), // melhor qualcomm-cpu: 6
            point("local.qualcomm-npu", 2, 0.0, valid = false)
        )
        val recs = LocalAsrRecommendation.recommendedThreadsOffline(points)
            .associate { it.routeId to it.threads }
        assertEquals(mapOf("local.tagarela" to 4, "local.qualcomm-cpu" to 6), recs)
    }

    @Test
    fun recommendedThreadsStreaming_returnsIdealPerMeasuredModel() {
        val points = listOf(
            streamPoint("local.n320", 320, listOf(100.0), threads = 6),
            streamPoint("local.n320", 320, listOf(100.0), threads = 4), // apto, menos threads: 4
            streamPoint("local.n560", 560, listOf(100.0), threads = 2), // apto: 2
            streamPoint("local.n1120", 1120, listOf(100.0), threads = 0) // legado sem threads: ignorado
        )
        val recs = LocalAsrRecommendation.recommendedThreadsStreaming(points)
            .associate { it.modelId to it.threads }
        assertEquals(mapOf("local.n320" to 4, "local.n560" to 2), recs)
    }
}
