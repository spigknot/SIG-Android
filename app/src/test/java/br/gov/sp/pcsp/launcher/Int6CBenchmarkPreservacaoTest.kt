package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * INT-6C §4.2 — abertura nula/exceção, falha total ou mista, térmica e
 * cancelamento marcam a rota incompleta e NÃO destroem a última medição
 * completa, sua data nem o custo usado na admissão; ponto inválido não é
 * recomendado. As decisões reproduzem o que a Activity faz ao salvar.
 */
class Int6CBenchmarkPreservacaoTest {
    @get:Rule val temp = TemporaryFolder()
    private val model = WhisperLocalModel.BASE
    private val route = PreviewBlockRoute.WHISPER_CPP
    private val key = WhisperBenchmark.routeKey(model, route)

    private fun clock(): () -> Long {
        var t = 0L
        return { t += 10; t }
    }

    private class OkEngine : OfflineEngine {
        override fun transcribe(source: File, cancel: () -> Boolean, progress: (Int) -> Unit): TranscriptionOutcome =
            TranscriptionOutcome.success("texto")
        override fun close() {}
    }

    private class BadEngine : OfflineEngine {
        override fun transcribe(source: File, cancel: () -> Boolean, progress: (Int) -> Unit): TranscriptionOutcome =
            TranscriptionOutcome.failure("teste", "falha simulada")
        override fun close() {}
    }

    private fun wav(): File {
        val f = File(temp.root, "amostra-${System.nanoTime()}.wav")
        f.writeBytes(ByteArray(44))
        return f
    }

    private fun seed(store: LocalAsrBenchmarkStore) {
        val op = listsOfOffline()
        store.saveOffline(
            LocalAsrBenchmark.OfflineRun(
                points = op,
                winner = LocalAsrRecommendation.compareOffline(op),
                cancelled = false,
                loadSecondsByRoute = mapOf(key to 0.5),
            ),
        )
        val sp = listOfStreaming()
        store.saveStreaming(
            LocalAsrBenchmark.StreamingRun(
                points = sp,
                winner = LocalAsrRecommendation.compareStreaming(sp),
                cancelled = false,
                allDelayed = false,
            ),
        )
    }

    private fun listsOfOffline() = listOf(
        LocalAsrRecommendation.OfflinePoint(
            routeId = key, modelId = model.offlineId, backend = route.id, threads = 8,
            computeSeconds = 2.0, audioSeconds = 20.0, valid = true,
        ),
    )

    private fun listOfStreaming() = listOf(
        LocalAsrRecommendation.StreamPoint(
            routeId = key, modelId = model.streamId, chunkMs = 20_000,
            burstsMs = listOf(1_500.0), firstPreviewMs = null, finishMs = 500.0,
            valid = true, threads = 8, firstTextMs = 1_500.0, audioSeconds = 20.0,
        ),
    )

    /** Mesma montagem que Activity faz com a saída de runOffline (inclusive a proteção). */
    private fun salvarOfflineComoActivity(store: LocalAsrBenchmarkStore, r: WhisperBenchmark.OfflineRouteRun) {
        if (r.cancelled) return // Activity não chama save com cancelamento
        val inc = if (r.incompleteReason.isNotBlank()) mapOf(key to r.incompleteReason) else emptyMap()
        store.saveOffline(
            LocalAsrBenchmark.OfflineRun(
                points = r.points,
                winner = LocalAsrRecommendation.compareOffline(r.points),
                cancelled = false,
                loadSecondsByRoute = r.loadSeconds,
                incompleteRoutes = inc,
            ),
        )
    }

    private fun salvarStreamingComoActivity(store: LocalAsrBenchmarkStore, r: WhisperBenchmark.StreamingRouteRun) {
        if (r.cancelled) return
        val inc = if (r.incompleteReason.isNotBlank()) mapOf(key to r.incompleteReason) else emptyMap()
        val winner = LocalAsrRecommendation.compareStreaming(r.points)
        store.saveStreaming(
            LocalAsrBenchmark.StreamingRun(
                points = r.points,
                winner = winner,
                cancelled = false,
                allDelayed = false,
                incompleteRoutes = inc,
            ),
        )
    }

    @Test(timeout = 30_000)
    fun aberturaNulaOuExcecaoMarcaIncompletoEPreservaMedicaoDataECusto() {
        val store = LocalAsrBenchmarkStore(temp.newFolder("store"))
        seed(store)
        val oldOff = store.loadOfflineEntries().first()
        val oldStr = store.loadStreamingEntries().first()
        val oldCost = WhisperBlockMeasurement.deviceCost(store.loadStreamingEntries(), model, route, 8)!!.cost20sMaxS

        for (modo in listOf("nulo", "excecao")) {
            val r = WhisperBenchmark.runOffline(
                model, route, listOf(8), wav(), 20.0, clock(), { 0 }, { false },
                openEngine = { _, _ ->
                    if (modo == "nulo") null else throw IllegalStateException("boom")
                },
            )
            assertEquals(1, r.points.size)
            assertFalse("ponto inválido em $modo", r.points.single().valid)
            assertTrue("abertura $modo marca incompleto: '${r.incompleteReason}'", r.incompleteReason.isNotBlank())
            assertNull("não recomenda ponto inválido", LocalAsrRecommendation.compareOffline(r.points))
            salvarOfflineComoActivity(store, r)
            assertEquals("medição offline preservada após $modo", oldOff, store.loadOfflineEntries().first())

            val rs = WhisperBenchmark.runStreaming(
                model, route, listOf(8), ByteArray(20 * 16_000 * 2), clock(), { 0 }, { false },
                openBlock = { _, _ ->
                    if (modo == "nulo") null else throw IllegalStateException("boom")
                },
            )
            assertEquals(1, rs.points.size)
            assertFalse(rs.points.single().valid)
            assertTrue("abertura streaming $modo marca incompleto: '${rs.incompleteReason}'", rs.incompleteReason.isNotBlank())
            assertNull(LocalAsrRecommendation.compareStreaming(rs.points))
            salvarStreamingComoActivity(store, rs)
            assertEquals("medição streaming preservada após $modo", oldStr, store.loadStreamingEntries().first())
        }
        val nowCost = WhisperBlockMeasurement.deviceCost(store.loadStreamingEntries(), model, route, 8)!!.cost20sMaxS
        assertEquals("custo20s da admissão preservado", oldCost, nowCost)
        assertEquals("data preservada", oldStr.savedAtMs, store.loadStreamingEntries().first().savedAtMs)
    }

    @Test(timeout = 30_000)
    fun falhaTotalOuMistaNaoSubstituiOMedicaoCompletaENaoRecomendaInvalido() {
        val store = LocalAsrBenchmarkStore(temp.newFolder("store"))
        seed(store)
        val oldOff = store.loadOfflineEntries().first()
        val oldStr = store.loadStreamingEntries().first()

        // Total: o único ponto volta FAILURE → incompleto.
        val total = WhisperBenchmark.runOffline(
            model, route, listOf(8), wav(), 20.0, clock(), { 0 }, { false },
            openEngine = { _, _ -> BadEngine() },
        )
        assertTrue(total.incompleteReason.isNotBlank())
        assertFalse(total.points.single().valid)
        assertNull(LocalAsrRecommendation.compareOffline(total.points))
        salvarOfflineComoActivity(store, total)
        assertEquals(oldOff, store.loadOfflineEntries().first())

        // Mista: 8 threads OK, 4 threads falha → incompleto; o vencedor não é o inválido.
        val mista = WhisperBenchmark.runOffline(
            model, route, listOf(8, 4), wav(), 20.0, clock(), { 0 }, { false },
            openEngine = { threads, _ -> if (threads == 8) OkEngine() else BadEngine() },
        )
        assertEquals(2, mista.points.size)
        assertTrue(mista.incompleteReason.isNotBlank())
        assertTrue(mista.points.any { it.valid } && mista.points.any { !it.valid })
        val vencedor = LocalAsrRecommendation.compareOffline(mista.points)
        assertNotNull(vencedor)
        assertEquals(8, vencedor!!.threads)
        salvarOfflineComoActivity(store, mista)
        assertEquals("mista não apaga a última completa", oldOff, store.loadOfflineEntries().first())

        // Streaming misto: 8 OK, 4 sem handle → incompleto e preserva.
        val smista = WhisperBenchmark.runStreaming(
            model, route, listOf(8, 4), ByteArray(20 * 16_000 * 2), clock(), { 0 }, { false },
            openBlock = { threads, _ ->
                if (threads != 8) null else WhisperBenchmark.BlockHandle(
                    decode = { _, _ -> PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "x", decodeS = 1.5) },
                    close = {},
                )
            },
        )
        assertEquals(2, smista.points.size)
        assertTrue(smista.incompleteReason.isNotBlank())
        assertTrue(smista.points.any { it.valid } && smista.points.any { !it.valid })
        val vencedorS = LocalAsrRecommendation.compareStreaming(smista.points)
        assertTrue("não recomenda o ponto inválido", vencedorS == null || vencedorS.threads == 8)
        salvarStreamingComoActivity(store, smista)
        assertEquals("streaming misto não apaga a completa", oldStr, store.loadStreamingEntries().first())
    }

    @Test(timeout = 30_000)
    fun termicaCancelamentoEParcialVaziaPreservamAMedicao() {
        val store = LocalAsrBenchmarkStore(temp.newFolder("store"))
        seed(store)
        val oldOff = store.loadOfflineEntries().first()
        val oldStr = store.loadStreamingEntries().first()

        // Térmica já grave: para antes de abrir, incompleto → não substitui.
        val termica = WhisperBenchmark.runOffline(
            model, route, listOf(8), wav(), 20.0, clock(), { 3 }, { false },
            openEngine = { _, _ -> OkEngine() },
        )
        assertTrue(termica.points.isEmpty())
        assertTrue("motivo térmico: '${termica.incompleteReason}'", termica.incompleteReason.isNotBlank())
        salvarOfflineComoActivity(store, termica)
        assertEquals(oldOff, store.loadOfflineEntries().first())

        // Cancelamento: Activity não chama save → preservado.
        val cancelado = WhisperBenchmark.runStreaming(
            model, route, listOf(8), ByteArray(20 * 16_000 * 2), clock(), { 0 }, { true },
            openBlock = { _, _ -> WhisperBenchmark.BlockHandle({ _, _ -> PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "x") }, {}) },
        )
        assertTrue(cancelado.cancelled)
        salvarStreamingComoActivity(store, cancelado)
        assertEquals(oldStr, store.loadStreamingEntries().first())

        // Incompleto explícito vazio (não cancelado) não substitui a completa.
        salvarOfflineComoActivity(
            store,
            WhisperBenchmark.OfflineRouteRun(emptyList(), emptyMap(), "incompleto: amostra curta", false),
        )
        assertEquals(oldOff, store.loadOfflineEntries().first())
    }

    @Test(timeout = 20_000)
    fun threadsDoWhisperCppSaoRestauradasQuandoAAberturaLanca() {
        val anterior = WhisperSessions.shared.threadsForJob
        try {
            WhisperSessions.shared.threadsForJob = { 3 }
            var lancou = false
            try {
                WhisperBenchmark.comThreadsWhisperCpp(9) { throw IllegalStateException("boom") }
            } catch (_: IllegalStateException) {
                lancou = true
            }
            assertTrue(lancou)
            assertEquals(3, WhisperSessions.shared.threadsForJob?.invoke())
            // No sucesso o override fica ativo para o motor; o chamador o devolve no close.
            assertEquals(42, WhisperBenchmark.comThreadsWhisperCpp(9) { 42 })
            assertEquals(9, WhisperSessions.shared.threadsForJob?.invoke())
        } finally {
            WhisperSessions.shared.threadsForJob = anterior
        }
    }
}
