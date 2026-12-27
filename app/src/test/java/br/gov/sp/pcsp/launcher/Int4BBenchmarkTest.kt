package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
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
 * INT-4B §5 — provas unitárias do benchmark: seleção (lembra a última, total e
 * "tempo desconhecido"), threads do Whisper por rota, limites (3 min/térmica/
 * cancelamento), medição offline/streaming com motores falsos, guarda por
 * modelo+rota, leitura do arquivo antigo, sugestão de threads e custo do bloco
 * de 20 s vindo do aparelho com os mesmos limites.
 */
class Int4BBenchmarkTest {
    @get:Rule val temp = TemporaryFolder()

    // ------------------------------------------------------ §5.1 seleção

    private fun item(id: String, estimate: Long? = null, whisper: Boolean = false) = BenchmarkChoice(
        id = id, modelId = id, routeId = id, title = id,
        whisper = whisper, estimateMs = estimate,
    )

    @Test
    fun selecaoPrimeiraVezVaziaEDepoisLembraAUltima() {
        val itens = listOf(item("a"), item("b"), item("c"))
        assertTrue(LocalAsrBenchmarkSelection.initialSelection(null, itens).isEmpty())
        assertEquals(setOf("a", "c"), LocalAsrBenchmarkSelection.initialSelection("a,c", itens))
        assertEquals(1, LocalAsrBenchmarkSelection.initialSelection("a,sumiu", itens).size)
        val encoded = LocalAsrBenchmarkSelection.encode(setOf("c", "a"))
        assertEquals(setOf("a", "c"), LocalAsrBenchmarkSelection.decode(encoded))
    }

    @Test
    fun totalSomaEstimativasEDizTempoDesconhecidoSemBase() {
        val itens = listOf(item("a", 10_000), item("b", 25_000), item("c", null))
        assertEquals(35_000L, LocalAsrBenchmarkSelection.totalEstimateMs(itens, setOf("a", "b")))
        assertNull(
            "sem base para estimar um selecionado, o total é desconhecido",
            LocalAsrBenchmarkSelection.totalEstimateMs(itens, setOf("a", "c")),
        )
        assertEquals(0L, LocalAsrBenchmarkSelection.totalEstimateMs(itens, emptySet()))
        assertEquals("tempo desconhecido", LocalAsrBenchmarkSelection.estimateText(null))
        assertTrue(LocalAsrBenchmarkSelection.itemTitle("Modelo", null).contains("tempo desconhecido"))
        assertTrue(LocalAsrBenchmarkSelection.itemTitle("Modelo", 25_000).contains("25 s"))
    }

    /** INT-6C §4.1 — a unidade é MILISSEGUNDOS até a formatação; 1,339 s não vira 22 min 19 s. */
    @Test
    fun estimativaEmMilissegundosFormataItemTotalMenosDeUmSegundoEMinutos() {
        assertEquals("menos de 1 s", LocalAsrBenchmarkSelection.estimateText(999))
        assertEquals("menos de 1 s", LocalAsrBenchmarkSelection.estimateText(0))
        assertEquals("1 s", LocalAsrBenchmarkSelection.estimateText(1_339)) // 0,777 + 2×0,281
        assertEquals("1 min 15 s", LocalAsrBenchmarkSelection.estimateText(75_000))
        // soma antes de arredondar: 400 + 600 ms = 1,000 s (não 0+0)
        val itens = listOf(item("a", 400), item("b", 600))
        assertEquals(1_000L, LocalAsrBenchmarkSelection.totalEstimateMs(itens, setOf("a", "b")))
        assertEquals("1 s", LocalAsrBenchmarkSelection.estimateText(1_000))
        assertEquals("Modelo — 1 min 15 s", LocalAsrBenchmarkSelection.itemTitle("Modelo", 75_000))
    }

    @Test
    fun estimativaUsaResultadoSalvoENaoInventaSemBase() {
        val offline = listOf(
            LocalAsrBenchmarkStore.OfflineEntry(
                routeId = "local.tagarela", modelId = "local.tagarela", savedAtMs = 1L,
                points = listOf(
                    LocalAsrRecommendation.OfflinePoint(
                        "local.tagarela", "local.tagarela", "cpu", 4,
                        computeSeconds = 2.0, audioSeconds = 10.0,
                    ),
                ),
                loadSecondsByRoute = mapOf("local.tagarela" to 1.0),
            ),
        )
        // 1 s de carga + 3 pontos (varredura) × 3 passadas × 2 s = 19 s.
        assertEquals(19_000L, LocalAsrBenchmarkEstimate.offline(offline, "local.tagarela", 3, false))
        assertNull(LocalAsrBenchmarkEstimate.offline(emptyList(), "local.tagarela", 3, false))
        val streaming = listOf(
            LocalAsrBenchmarkStore.StreamingEntry(
                routeId = "local.n560", modelId = "local.n560", savedAtMs = 1L,
                points = listOf(
                    LocalAsrRecommendation.StreamPoint(
                        "local.n560", "local.n560", 560, listOf(100.0, 100.0),
                        firstPreviewMs = 400.0, finishMs = 100.0, valid = true,
                        threads = 4, firstTextMs = 400.0, audioSeconds = 20.0,
                        finishComputeMs = 100.0,
                    ),
                ),
            ),
        )
        val estimated = assertNotNullAndGet(LocalAsrBenchmarkEstimate.streaming(streaming, "local.n560", 2, false))
        assertTrue("estimativa streaming considera o áudio: $estimated", estimated >= 40_000L)
        assertNull(
            "resultado incompleto não gera entrada de custo do aparelho",
            WhisperBlockMeasurement.deviceCost(
                listOf(
                    LocalAsrBenchmarkStore.StreamingEntry(
                        routeId = WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP),
                        modelId = WhisperLocalModel.TINY.streamId, savedAtMs = 5L,
                        points = emptyList(), incomplete = true, incompleteReason = "incompleto",
                    ),
                ),
                WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, 4,
            ),
        )
    }

    private fun <T : Any> assertNotNullAndGet(value: T?): T {
        assertNotNull(value)
        return value!!
    }

    /** INT-6C §4.1 — no streaming Whisper o total conta aquecimento + medida em cada ponto. */
    @Test
    fun streamingWhisperContaAquecimentoEMedidaPorPonto() {
        val routeId = WhisperBenchmarkIds.routeKey(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP)
        val entries = listOf(
            LocalAsrBenchmarkStore.StreamingEntry(
                routeId = routeId, modelId = WhisperLocalModel.BASE.streamId, savedAtMs = 1L,
                points = listOf(
                    LocalAsrRecommendation.StreamPoint(
                        routeId, WhisperLocalModel.BASE.streamId, 20_000,
                        burstsMs = listOf(2_000.0), firstPreviewMs = null, finishMs = 2_000.0,
                        valid = true, threads = 8, firstTextMs = 2_000.0, audioSeconds = 20.0,
                    ),
                ),
            ),
        )
        // 3 pontos × (aquecimento 2 s + medida 2 s) = 12 s, em ms.
        assertEquals(
            12_000L,
            LocalAsrBenchmarkEstimate.streaming(entries, routeId, 3, whisper = true),
        )
    }

    // --------------------------------------------- §5.2 threads e limites

    @Test
    fun threadsDoWhisperRespeitaRotaECoresSemRepetir() {
        assertEquals(
            "CPU: atual primeiro, depois 2,4,6,8 sem repetir e sem passar dos núcleos",
            listOf(4, 2, 6, 8),
            WhisperBenchmarkPlanner.threadsForRoute(PreviewBlockRoute.WHISPER_CPP, 4, 8),
        )
        assertEquals(listOf(2, 4, 6), WhisperBenchmarkPlanner.threadsForRoute(PreviewBlockRoute.ORT_CPU, 2, 6))
        assertEquals(
            "NPU: só o valor atual", listOf(4),
            WhisperBenchmarkPlanner.threadsForRoute(PreviewBlockRoute.ORT_NPU, 4, 8),
        )
        assertEquals(
            "NPU: valor acima dos núcleos é limitado", listOf(8),
            WhisperBenchmarkPlanner.threadsForRoute(PreviewBlockRoute.ORT_HYBRID, 99, 8),
        )
    }

    @Test
    fun limitesDeRotaTemicaECancelamento() {
        val p = WhisperBenchmarkPlanner
        assertEquals(WhisperBenchmarkPlanner.Stop.ROUTE_LIMIT, p.stopReason(180_000L, 0, false))
        assertEquals(WhisperBenchmarkPlanner.Stop.THERMAL, p.stopReason(1_000L, p.THERMAL_SEVERE, false))
        assertEquals(WhisperBenchmarkPlanner.Stop.CANCELLED, p.stopReason(1_000L, 0, true))
        assertEquals(WhisperBenchmarkPlanner.Stop.NONE, p.stopReason(179_999L, 2, false))
        assertTrue(p.reasonText(WhisperBenchmarkPlanner.Stop.ROUTE_LIMIT).contains("3 min"))
        assertTrue(p.reasonText(WhisperBenchmarkPlanner.Stop.THERMAL).contains("térmica"))
    }

    // ------------------------------------------- §5.2 medição (motores fake)

    private class EngineFake(
        private val clock: () -> Long,
        private val advanceMs: Long = 500L,
        private val fail: Boolean = false,
        private val tick: () -> Unit = {},
    ) : OfflineEngine {
        var calls = 0
        override fun transcribe(source: File, cancel: () -> Boolean, progress: (Int) -> Unit): TranscriptionOutcome =
            transcribe(source, cancel, progress, {})
        override fun transcribe(
            source: File, cancel: () -> Boolean, progress: (Int) -> Unit, onFirstText: () -> Unit,
        ): TranscriptionOutcome {
            calls++
            tick()
            onFirstText()
            return if (fail) TranscriptionOutcome.failure("teste", "falha simulada")
            else TranscriptionOutcome.success("texto")
        }
        override fun close() {}
    }

    @Test
    fun medicaoOfflineGravaUmPontoPorThreadsComAquecimentoEMedida() {
        var now = 0L
        val opens = mutableListOf<Int>()
        val run = WhisperBenchmark.runOffline(
            model = WhisperLocalModel.TINY,
            route = PreviewBlockRoute.WHISPER_CPP,
            threadsPlan = listOf(4, 2),
            sampleWav = temp.newFile("amostra.wav"),
            audioSeconds = 10.0,
            clockMs = { now },
            thermal = { 0 },
            cancel = { false },
            openEngine = { threads, _ ->
                opens += threads
                EngineFake({ now }, tick = { now += 500L })
            },
        )
        assertEquals(listOf(4, 2), opens)
        assertEquals("um ponto medido por threads", 2, run.points.size)
        assertEquals(
            WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP),
            run.points.first().routeId,
        )
        assertEquals(WhisperLocalModel.TINY.offlineId, run.points.first().modelId)
        assertEquals("whisper.cpp", run.points.first().backend)
        assertTrue(run.points.all { it.valid })
        assertTrue(run.incompleteReason.isBlank())
        assertFalse(run.cancelled)
        assertTrue(run.loadSeconds.isNotEmpty())
    }

    @Test
    fun medicaoOfflineParaNoLimiteDeTresMinutosEMarcaIncompleta() {
        var now = 0L
        val run = WhisperBenchmark.runOffline(
            model = WhisperLocalModel.TINY,
            route = PreviewBlockRoute.ORT_CPU,
            threadsPlan = listOf(2, 4),
            sampleWav = temp.newFile("amostra.wav"),
            audioSeconds = 10.0,
            clockMs = { now },
            thermal = { 0 },
            cancel = { false },
            openEngine = { _, _ ->
                object : OfflineEngine {
                    override fun transcribe(source: File, cancel: () -> Boolean, progress: (Int) -> Unit) =
                        transcribe(source, cancel, progress, {})
                    override fun transcribe(
                        source: File, cancel: () -> Boolean, progress: (Int) -> Unit, onFirstText: () -> Unit,
                    ): TranscriptionOutcome {
                        now += 200_000L
                        onFirstText()
                        return TranscriptionOutcome.success("texto")
                    }
                    override fun close() {}
                }
            },
        )
        assertTrue("o limite de 3 min precisa parar e avisar: ${run.incompleteReason}",
            run.incompleteReason.contains("3 min"))
        assertTrue("só o ponto já medido fica guardado", run.points.isNotEmpty())
        assertFalse(run.cancelled)
    }

    @Test
    fun medicaoOfflineComecaParadaEmTemicaGraveOuCancelamento() {
        var opens = 0
        val thermal = WhisperBenchmark.runOffline(
            model = WhisperLocalModel.TINY, route = PreviewBlockRoute.WHISPER_CPP,
            threadsPlan = listOf(4), sampleWav = temp.newFile(), audioSeconds = 10.0,
            clockMs = { 0L }, thermal = { WhisperBenchmarkPlanner.THERMAL_SEVERE },
            cancel = { false }, openEngine = { _, _ -> opens++; EngineFake({ 0L }) },
        )
        assertEquals(0, opens)
        assertTrue(thermal.incompleteReason.contains("térmica"))
        val cancelled = WhisperBenchmark.runOffline(
            model = WhisperLocalModel.TINY, route = PreviewBlockRoute.WHISPER_CPP,
            threadsPlan = listOf(4), sampleWav = temp.newFile(), audioSeconds = 10.0,
            clockMs = { 0L }, thermal = { 0 }, cancel = { true },
            openEngine = { _, _ -> opens++; EngineFake({ 0L }) },
        )
        assertEquals(0, opens)
        assertTrue(cancelled.cancelled)
    }

    @Test
    fun medicaoStreamingUsaBlocoDe20sEUmaMedidaPorPonto() {
        var now = 0L
        val decodes = mutableListOf<Int>()
        val run = WhisperBenchmark.runStreaming(
            model = WhisperLocalModel.TINY,
            route = PreviewBlockRoute.ORT_CPU,
            threadsPlan = listOf(4),
            pcm20s = ByteArray(640_000),
            clockMs = { now },
            thermal = { 0 },
            cancel = { false },
            openBlock = { _, _ ->
                var chamadas = 0
                WhisperBenchmark.BlockHandle(
                    decode = { _, _ ->
                        chamadas++
                        now += 700L
                        br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode(
                            br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind.SUCCESS,
                            "texto do bloco",
                        )
                    },
                    close = { decodes += chamadas },
                )
            },
        )
        assertEquals("aquecimento + uma medida", listOf(2), decodes)
        assertEquals(1, run.points.size)
        val p = run.points.first()
        assertEquals(20_000, p.chunkMs)
        assertEquals(WhisperLocalModel.TINY.streamId, p.modelId)
        assertEquals(WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU), p.routeId)
        assertEquals(1, p.burstsMs.size)
        assertTrue(p.valid)
        assertTrue(run.incompleteReason.isBlank())
    }

    // ------------------------------------------------- §5.3 guarda por rota

    @Test
    fun guardaPorModeloERotaNaoApagaOsOutrosEIncompletoNaoSubstitui() {
        val store = LocalAsrBenchmarkStore(temp.newFolder("bench"))
        val a = "local.tagarela"
        val b = "local.npu-modelo"
        fun ponto(routeId: String, modelId: String, threads: Int, seconds: Double) =
            LocalAsrRecommendation.OfflinePoint(
                routeId, modelId, "cpu", threads,
                computeSeconds = seconds, audioSeconds = 10.0, firstTextSeconds = 1.0,
            )
        store.saveOffline(
            LocalAsrBenchmark.OfflineRun(
                points = listOf(ponto(a, a, 4, 2.0)),
                winner = null, cancelled = false, loadSecondsByRoute = mapOf(a to 1.0),
            ),
            nowMs = 1000L,
        )
        store.saveOffline(
            LocalAsrBenchmark.OfflineRun(
                points = listOf(ponto(b, b, 2, 3.0), ponto(b, b, 4, 2.5)),
                winner = null, cancelled = false, loadSecondsByRoute = mapOf(b to 2.0),
            ),
            nowMs = 2000L,
        )
        val entries = store.loadOfflineEntries()
        assertEquals(setOf(a, b), entries.map { it.routeId }.toSet())
        assertEquals(1000L, entries.first { it.routeId == a }.savedAtMs)
        assertEquals(2000L, entries.first { it.routeId == b }.savedAtMs)
        assertEquals(setOf(2, 4), entries.first { it.routeId == b }.points.map { it.threads }.toSet())

        // Nova medição incompleta da rota A não substitui a completa.
        store.saveOffline(
            LocalAsrBenchmark.OfflineRun(
                points = listOf(ponto(a, a, 4, 9.0)),
                winner = null, cancelled = false,
                loadSecondsByRoute = mapOf(a to 1.0),
                incompleteRoutes = mapOf(a to "incompleto: limite de 3 min por rota"),
            ),
            nowMs = 3000L,
        )
        val aDepois = store.loadOfflineEntries().first { it.routeId == a }
        assertEquals(1000L, aDepois.savedAtMs)
        assertEquals(2.0, aDepois.points.first().computeSeconds, 1e-9)
        assertFalse(aDepois.incomplete)
    }

    @Test
    fun arquivoAntigoContinuaLegivelEEleViraEntradaComADataDoArquivo() {
        val dir = temp.newFolder("legado")
        val store = LocalAsrBenchmarkStore(dir)
        val antigo = LocalAsrBenchmarkStore.StoredOffline(
            savedAtMs = 777L,
            points = listOf(
                LocalAsrRecommendation.OfflinePoint(
                    "local.tagarela", "local.tagarela", "cpu", 4,
                    computeSeconds = 2.0, audioSeconds = 10.0,
                ),
            ),
            winner = null,
            loadSecondsByRoute = mapOf("local.tagarela" to 1.0),
        )
        File(dir, "benchmark-offline.json").writeText(LocalAsrBenchmarkStore.encodeOffline(antigo))
        val entries = store.loadOfflineEntries()
        assertEquals(1, entries.size)
        assertEquals(777L, entries.first().savedAtMs)
        assertEquals(4, entries.first().points.first().threads)
        val lido = store.loadOffline()
        assertNotNull(lido)
        assertEquals(1, lido!!.points.size)
        assertEquals(1.0, lido.loadSecondsByRoute["local.tagarela"]!!, 1e-9)
    }

    // --------------------------------- §5.4 custo do bloco do próprio aparelho

    private fun entradaBloco(
        threads: Int = 4,
        costMs: Double = 3500.0,
        savedAtMs: Long = 1_700_000_000_000L,
        valid: Boolean = true,
        incomplete: Boolean = false,
    ) = LocalAsrBenchmarkStore.StreamingEntry(
        routeId = WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP),
        modelId = WhisperLocalModel.TINY.streamId,
        savedAtMs = savedAtMs,
        points = listOf(
            LocalAsrRecommendation.StreamPoint(
                WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP),
                WhisperLocalModel.TINY.streamId, 20_000,
                burstsMs = listOf(costMs), firstPreviewMs = null, finishMs = costMs,
                valid = valid, error = if (valid) "" else "falha", threads = threads,
                firstTextMs = costMs, audioSeconds = 20.0,
            ),
        ),
        incomplete = incomplete,
        incompleteReason = if (incomplete) "incompleto: limite de 3 min por rota" else "",
    )

    @Test
    fun custoDoBlocoMedidoNoAparelhoValeNaAdmissaoComData() {
        val cost = WhisperBlockMeasurement.deviceCost(
            listOf(entradaBloco()), WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, 4,
        )
        assertNotNull(cost)
        assertEquals(3.5, cost!!.cost20sMaxS!!, 1e-9)
        assertTrue("a fonte diz que veio do teste no aparelho e a data: ${cost.source}",
            cost.source!!.contains("teste no aparelho em"))
        assertFalse(cost.sessionMeasured)
        val admissao = PreviewBlockRouteAdmission.decideWithCost(
            WhisperLocalModel.TINY.previewModel, PreviewBlockRoute.WHISPER_CPP,
            cost.cost20sMaxS, cost.source, cost.sessionMeasured, cost.note,
        )
        assertTrue("3,5 s cabe no limite de 10 s do whisper.cpp", admissao.available)
        assertTrue("o motivo mostra a fonte do teste: ${admissao.displayText()}",
            admissao.displayText().contains("teste no aparelho em"))
        val fora = PreviewBlockRouteAdmission.decideWithCost(
            WhisperLocalModel.TINY.previewModel, PreviewBlockRoute.WHISPER_CPP,
            11.0, cost.source,
        )
        assertFalse("11 s passa do limite de 10 s do whisper.cpp", fora.available)
    }

    @Test
    fun benchmarkNaoTrocaARotaGravada() {
        val bases = listOf(
            File("src/main/java/br/gov/sp/pcsp/launcher"),
            File("app/src/main/java/br/gov/sp/pcsp/launcher"),
        )
        val base = bases.firstOrNull { it.isDirectory } ?: error("fontes do app não encontrados")
        for (name in listOf("LocalAsrModelsActivity.kt", "WhisperBenchmark.kt")) {
            val src = File(base, name).readText()
            assertFalse("$name não pode gravar a rota gravada no benchmark", src.contains("setWhisperRoute("))
            assertFalse("$name não pode escolher a rota gravada no benchmark", src.contains("selectWhisperRoute("))
        }
    }

    @Test
    fun custoIncompletoOuDeOutrasThreadsNaoSubstituiATabela() {
        assertNull(
            WhisperBlockMeasurement.deviceCost(
                listOf(entradaBloco(incomplete = true)), WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, 4,
            ),
        )
        assertNull(
            WhisperBlockMeasurement.deviceCost(
                listOf(entradaBloco(valid = false)), WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, 4,
            ),
        )
        assertNull(
            "custo medido em 8 threads não vale como se fosse das 4 atuais",
            WhisperBlockMeasurement.deviceCost(
                listOf(entradaBloco(threads = 8)), WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, 4,
            ),
        )
    }
}
