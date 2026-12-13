package br.gov.sp.pcsp.launcher

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina do store do benchmark: tabela por modelo sobrevive entre aberturas. */
class LocalAsrBenchmarkStoreTest {

    private fun tempStore(): LocalAsrBenchmarkStore {
        val dir = Files.createTempDirectory("asr-bench-store").toFile()
        return LocalAsrBenchmarkStore(dir)
    }

    @Test
    fun offlineRoundTrip_pointsWinnerFirstTextLoadSecondsByModel() {
        val store = tempStore()
        val winner = LocalAsrRecommendation.Winner(
            "local.qualcomm-npu", "local.qualcomm-npu", "npu", 4, "local.qualcomm-npu"
        )
        val run = LocalAsrBenchmark.OfflineRun(
            points = listOf(
                LocalAsrRecommendation.OfflinePoint(
                    "local.qualcomm-npu", "local.qualcomm-npu", "npu", 4,
                    computeSeconds = 2.34, audioSeconds = 10.0,
                    firstTextSeconds = 0.42
                ),
                LocalAsrRecommendation.OfflinePoint(
                    "local.tagarela", "local.tagarela", "cpu", 1,
                    computeSeconds = 0.0, audioSeconds = 10.0,
                    valid = false, error = "falha simulada"
                )
            ),
            winner = winner,
            cancelled = false,
            loadSecondsByRoute = mapOf("local.qualcomm-npu" to 1.5)
        )
        store.saveOffline(run, nowMs = 1234L)
        val stored = requireNotNull(store.loadOffline())
        assertEquals(1234L, stored.savedAtMs)
        assertEquals(2, stored.points.size)
        val point = stored.points.first()
        assertEquals("local.qualcomm-npu", point.modelId)
        assertEquals(4, point.threads)
        assertEquals(2.34, point.computeSeconds, 1e-9)
        assertEquals(0.42, requireNotNull(point.firstTextSeconds), 1e-9)
        assertEquals(10.0 / 2.34, point.speed, 1e-9)
        assertNull(stored.points.last().firstTextSeconds)
        assertEquals(winner, stored.winner)
        assertEquals(1.5, stored.loadSecondsByRoute["local.qualcomm-npu"])
        assertEquals(
            setOf("local.qualcomm-npu", "local.tagarela"),
            stored.pointsByModel().keys
        )
    }

    @Test
    fun streamingRoundTrip_burstsThreadsFirstTextFinishCost() {
        val store = tempStore()
        val winner = LocalAsrRecommendation.Winner(
            "local.n560", "local.n560", "", 6, "local.n560"
        )
        val run = LocalAsrBenchmark.StreamingRun(
            points = listOf(
                LocalAsrRecommendation.StreamPoint(
                    routeId = "local.n560", modelId = "local.n560", chunkMs = 560,
                    burstsMs = listOf(40.0, 55.0, 30.0), firstPreviewMs = 440.0,
                    finishMs = 1000.0, threads = 6, firstTextMs = 440.0,
                    audioSeconds = 10.0, finishComputeMs = 100.0
                )
            ),
            winner = winner,
            cancelled = false,
            allDelayed = false
        )
        store.saveStreaming(run, nowMs = 99L)
        val stored = requireNotNull(store.loadStreaming())
        assertEquals(99L, stored.savedAtMs)
        val point = stored.points.single()
        assertEquals(listOf(40.0, 55.0, 30.0), point.burstsMs)
        assertEquals(6, point.threads)
        assertEquals(440.0, requireNotNull(point.firstTextMs), 1e-9)
        assertEquals(440.0, requireNotNull(point.firstPreviewMs), 1e-9)
        assertEquals(100.0, point.finishComputeMs, 1e-9)
        // Derivados recalculados da tabela salva: (125 + finish 100) ms.
        assertEquals(0.225, point.computeSeconds, 1e-9)
        assertEquals(10.0 / 0.225, point.speed, 1e-9)
        assertEquals(winner, stored.winner)
        assertEquals(setOf("local.n560"), stored.pointsByModel().keys)
    }

    @Test
    fun loadMissingCorruptOrCleared_isNullNeverZeroPoint() {
        val dir = Files.createTempDirectory("asr-bench-store").toFile()
        val store = LocalAsrBenchmarkStore(dir)
        assertNull(store.loadOffline())
        assertNull(store.loadStreaming())

        File(dir, "benchmark-offline.json").writeText("nao e json")
        File(dir, "benchmark-streaming.json").writeText("""{"version":99,"kind":"streaming"}""")
        assertNull(store.loadOffline())
        assertNull(store.loadStreaming())

        val run = LocalAsrBenchmark.StreamingRun(emptyList(), null, false, false)
        store.saveStreaming(run, nowMs = 1L)
        assertTrue(store.loadStreaming() != null)
        store.clear()
        assertNull(store.loadStreaming())
    }
}
