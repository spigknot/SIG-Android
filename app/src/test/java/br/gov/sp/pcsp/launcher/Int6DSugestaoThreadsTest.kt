package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * INT-6D §3 — sugestão de threads: NPU e NPU+CPU não votam; cada rota de CPU
 * é normalizada pelo melhor ponto DELA; só valores de threads medidos em
 * todas as rotas de CPU consideradas entram na comparação; ponto que falhou
 * não é sugerido; sem valor seguro não há sugestão.
 *
 * O caso dos JSONs salvos do PJA110 na INT-6C é o oráculo: a sugestão tem de
 * ser 4 nas duas categorias (na regra antiga era 8).
 */
class Int6DSugestaoThreadsTest {

    private val cpp = "whisper:tiny:whisper.cpp"
    private val ort = "whisper:tiny:ort-cpu"
    private val npu = "whisper:tiny:ort-npu"
    private val hybrid = "whisper:tiny:ort-hybrid"

    private fun off(routeId: String, threads: Int, speed: Double, valid: Boolean = true) =
        LocalAsrRecommendation.OfflinePoint(
            routeId = routeId, modelId = routeId, backend = "", threads = threads,
            computeSeconds = if (speed > 0.0) 10.0 / speed else 1.0, audioSeconds = 10.0,
            valid = valid, error = if (valid) "" else "falha",
        )

    private fun str(routeId: String, threads: Int, ms: Double, valid: Boolean = true) =
        LocalAsrRecommendation.StreamPoint(
            routeId = routeId, modelId = routeId, chunkMs = 20_000,
            burstsMs = if (ms > 0.0) listOf(ms) else emptyList(),
            firstPreviewMs = null, finishMs = 100.0, valid = valid,
            error = if (valid) "" else "falha", threads = threads,
            firstTextMs = 100.0, audioSeconds = 20.0, finishComputeMs = 0.0,
        )

    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.classLoader.getResourceAsStream("whisper-int6d/$name")) { "fixture $name" }
            .use { it.readBytes() }

    @Test
    fun casoPja110JsonSalvosSugerem4NasDuasCategorias() {
        val dir = Files.createTempDirectory("int6d-sug-").toFile()
        try {
            File(dir, "benchmark-offline-entries.json").writeBytes(resource("benchmark-offline-entries.json"))
            File(dir, "benchmark-streaming-entries.json").writeBytes(resource("benchmark-streaming-entries.json"))
            val store = LocalAsrBenchmarkStore(dir)
            val offEntry = store.loadOfflineEntries()
            val strEntry = store.loadStreamingEntries()
            assertEquals("6 entradas offline salvas", 6, offEntry.size)
            assertEquals("6 entradas streaming salvas", 6, strEntry.size)
            assertEquals(4, WhisperThreadSuggestion.offline(offEntry.flatMap { it.points }))
            assertEquals(4, WhisperThreadSuggestion.streaming(strEntry.flatMap { it.points }))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun npuEHibridoNaoVotamNaSugestao() {
        val offline = listOf(
            off(cpp, 4, 10.0), off(cpp, 8, 8.0),
            off(ort, 4, 20.0), off(ort, 8, 16.0),
            // NPU/híbrido só medidos no valor atual (8), muito mais rápidos:
            // se votassem, puxariam a sugestão para 8 (como no defeito).
            off(npu, 8, 1000.0), off(hybrid, 8, 500.0),
        )
        assertEquals(4, WhisperThreadSuggestion.offline(offline))

        val streaming = listOf(
            str(cpp, 4, 1000.0), str(cpp, 8, 1250.0),
            str(ort, 4, 2000.0), str(ort, 8, 2500.0),
            str(npu, 8, 1.0), str(hybrid, 8, 2.0),
        )
        assertEquals(4, WhisperThreadSuggestion.streaming(streaming))

        // Só NPU/híbrido: não há rota de CPU que vote → não há sugestão.
        assertNull(WhisperThreadSuggestion.offline(listOf(off(npu, 8, 1000.0), off(hybrid, 8, 500.0))))
        assertNull(WhisperThreadSuggestion.streaming(listOf(str(npu, 8, 1.0), str(hybrid, 8, 2.0))))
    }

    @Test
    fun normalizaCadaRotaPeloMelhorPontoDela() {
        // A (rápida) tem o melhor ponto em 2 threads; B tem o melhor ponto em 4.
        val offline = listOf(
            off("whisper:tiny:whisper.cpp", 2, 1000.0), off("whisper:tiny:whisper.cpp", 4, 500.0),
            off("whisper:tiny:ort-cpu", 2, 10.0), off("whisper:tiny:ort-cpu", 4, 50.0),
        )
        // Média das proporções por rota: 2 = (1 + 0,2)/2 = 0,6; 4 = (0,5 + 1)/2 = 0,75.
        // Na média absoluta antiga, a rota rápida (1000) decidiria sozinha por 2.
        assertEquals(4, WhisperThreadSuggestion.offline(offline))

        val streaming = listOf(
            str("whisper:tiny:whisper.cpp", 2, 1.0), str("whisper:tiny:whisper.cpp", 4, 10.0),
            str("whisper:tiny:ort-cpu", 2, 100.0), str("whisper:tiny:ort-cpu", 4, 20.0),
        )
        // Proporções (menor custo): 2 = (1 + 0,2)/2 = 0,6; 4 = (0,1 + 1)/2 = 0,55.
        // A média absoluta antiga escolheria 4 (10 vs 50,5 ms).
        assertEquals(2, WhisperThreadSuggestion.streaming(streaming))
    }

    @Test
    fun soComparaThreadsMedidosEmTodasAsRotasDeCpu() {
        // 2 só foi medido em B -> não é comparável; o valor comum é 8.
        val offline = listOf(
            off("whisper:base:ort-cpu", 4, 20.0), off("whisper:base:ort-cpu", 8, 50.0),
            off("whisper:tiny:whisper.cpp", 2, 40.0), off("whisper:tiny:whisper.cpp", 8, 30.0),
        )
        assertEquals(8, WhisperThreadSuggestion.offline(offline))

        val streaming = listOf(
            str("whisper:base:ort-cpu", 4, 2000.0), str("whisper:base:ort-cpu", 8, 1000.0),
            str("whisper:tiny:whisper.cpp", 2, 500.0), str("whisper:tiny:whisper.cpp", 8, 1500.0),
        )
        assertEquals(8, WhisperThreadSuggestion.streaming(streaming))

        // Nenhum valor de threads medido em todas as rotas de CPU → sem sugestão.
        assertNull(
            WhisperThreadSuggestion.offline(
                listOf(off("whisper:base:ort-cpu", 4, 20.0), off("whisper:tiny:whisper.cpp", 8, 30.0)),
            ),
        )
        assertNull(
            WhisperThreadSuggestion.streaming(
                listOf(str("whisper:base:ort-cpu", 4, 2000.0), str("whisper:tiny:whisper.cpp", 8, 1500.0)),
            ),
        )
    }

    @Test
    fun pontoQueFalhouEmRotaDeCpuNaoEhSugerido() {
        val offline = listOf(
            off("whisper:base:ort-cpu", 4, 20.0),
            off("whisper:base:ort-cpu", 8, 0.0, valid = false),
            off("whisper:tiny:whisper.cpp", 4, 10.0),
            off("whisper:tiny:whisper.cpp", 8, 100.0),
        )
        // Sem a falha, 8 seria o vencedor; com a falha em rota de CPU, sobra 4.
        assertEquals(4, WhisperThreadSuggestion.offline(offline))

        val streaming = listOf(
            str("whisper:base:ort-cpu", 4, 2000.0),
            str("whisper:base:ort-cpu", 8, 0.0, valid = false),
            str("whisper:tiny:whisper.cpp", 4, 1000.0),
            str("whisper:tiny:whisper.cpp", 8, 100.0),
        )
        assertEquals(4, WhisperThreadSuggestion.streaming(streaming))
    }
}
