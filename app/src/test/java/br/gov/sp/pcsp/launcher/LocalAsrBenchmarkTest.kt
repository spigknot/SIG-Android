package br.gov.sp.pcsp.launcher

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 C03 (runner): fakes com relogio injetado, aquecimento e cancelamento. */
class LocalAsrBenchmarkTest {

    private val clock = AtomicLong(0)

    private fun wav2s(): File {
        val dir = Files.createTempDirectory("asr-bench").toFile()
        val file = File(dir, "bench.wav")
        LocalAsrPcm.writeWav16Mono(file, ShortArray(32000) { 1000 })
        return file
    }

    private class FakeEngine(
        private val clock: AtomicLong,
        private val advanceSeconds: Double = 0.0,
        private val fail: Boolean = false,
        private val advanceQueue: ArrayDeque<Double>? = null
    ) : OfflineEngine {
        var closed = false
        var calls = 0
        var onTranscribe: () -> Unit = {}
        override fun transcribe(
            source: File, cancel: () -> Boolean, progress: (Int) -> Unit
        ): TranscriptionOutcome {
            calls++
            onTranscribe()
            val advance = advanceQueue?.removeFirst() ?: advanceSeconds
            clock.addAndGet((advance * 1e9).toLong())
            return if (fail) {
                TranscriptionOutcome.failure("decode", "falha simulada")
            } else {
                TranscriptionOutcome.success("texto de benchmark")
            }
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeHandle(
        private val clock: AtomicLong,
        private val advanceMsPerAccept: Long,
        private val scriptedBurstsMs: List<Double> = emptyList(),
        private val previewAlwaysBlank: Boolean = false
    ) : LocalAsrBenchmark.StreamingHandle {
        var ticks = 0
        var closed = false
        var onAccept: () -> Unit = {}
        var onBursts: () -> Unit = {}
        var onFinish: () -> Unit = {}
        var finishOutcome: TranscriptionOutcome =
            TranscriptionOutcome.success("ola mundo final")
        override fun accept(pcm: ShortArray) {
            ticks++
            clock.addAndGet(advanceMsPerAccept * 1_000_000L)
            onAccept()
        }

        override fun preview(): String = when {
            previewAlwaysBlank -> ""
            ticks >= 15 -> "ola mundo final"
            ticks >= 5 -> "ola mundo"
            else -> ""
        }

        override fun burstsMs(): List<Double> {
            onBursts()
            return scriptedBurstsMs
        }

        override fun finish(): TranscriptionOutcome {
            onFinish()
            return finishOutcome
        }

        override fun close() {
            closed = true
        }
    }

    /** Motor que avisa o 1o texto no meio da passada (0,2 s de 0,5 s). */
    private class FakeFirstTextEngine(
        private val clock: AtomicLong
    ) : OfflineEngine {
        override fun transcribe(
            source: File, cancel: () -> Boolean, progress: (Int) -> Unit
        ): TranscriptionOutcome = transcribe(source, cancel, progress) { }

        override fun transcribe(
            source: File,
            cancel: () -> Boolean,
            progress: (Int) -> Unit,
            onFirstText: () -> Unit
        ): TranscriptionOutcome {
            clock.addAndGet(200_000_000L)
            onFirstText()
            clock.addAndGet(300_000_000L)
            return TranscriptionOutcome.success("texto de benchmark")
        }

        override fun close() = Unit
    }

    @Test
    fun offline_synthetic2s_halfSecondPasses_is4x() {
        clock.set(0)
        val advances = ArrayDeque(
            listOf(
                9.0, 3.0, 3.0, // 1 thread: aquecimento + 2 passadas
                8.0, 0.5, 0.5, // 2 threads
                7.0, 0.25, 0.25, // 4 threads
                6.0, 6.0, 6.0, // 6 threads
                5.0, 5.0, 5.0 // 8 threads
            )
        )
        // cores=4 -> pontos [1,2,4,6,8] (1 e pares ate C+4); aquecimento consome a 1a advance de cada ponto.
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, advanceQueue = advances)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = FakeHandle(clock, 50)
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 4)
        val run = benchmark.runOffline(
            listOf(LocalAsrBenchmark.Route("local.tagarela", "local.tagarela")),
            cancel = { false }
        )
        assertEquals(false, run.cancelled)
        val point2 = run.points.first { it.threads == 2 }
        assertEquals(0.5, point2.computeSeconds, 1e-9)
        assertEquals(4.0, point2.speed, 1e-9)
        assertEquals(0.25, point2.rtf, 1e-9)
        // Fake sem aviso de 1o texto: texto so no fim da passada (0,5 s).
        assertEquals(0.5, requireNotNull(point2.firstTextSeconds), 1e-9)
        val point4 = run.points.first { it.threads == 4 }
        assertEquals(0.25, point4.computeSeconds, 1e-9)
        assertEquals(8.0, point4.speed, 1e-9)
        assertEquals("local.tagarela", run.winner?.routeId)
        assertEquals(4, run.winner?.threads)
        assertTrue(run.loadSecondsByRoute.containsKey("local.tagarela"))
    }

    @Test
    fun offline_cancelDuringWarmup_noWinner() {
        clock.set(0)
        var calls = 0
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1).apply {
                onTranscribe = { calls++ }
            }

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = FakeHandle(clock, 50)
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 2)
        val run = benchmark.runOffline(
            listOf(LocalAsrBenchmark.Route("local.tagarela", "local.tagarela")),
            cancel = { calls >= 1 }
        )
        assertTrue(run.cancelled)
        assertNull(run.winner)
    }

    @Test
    fun offline_engineError_continuesToNextRoute() {
        clock.set(0)
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = if (routeId == "local.tagarela") {
                FakeEngine(clock, 0.1, fail = true)
            } else {
                FakeEngine(clock, 0.5)
            }

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = FakeHandle(clock, 50)
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 2)
        val run = benchmark.runOffline(
            listOf(
                LocalAsrBenchmark.Route("local.tagarela", "local.tagarela"),
                LocalAsrBenchmark.Route("local.qualcomm+cpu", "local.qualcomm", "cpu")
            ),
            cancel = { false }
        )
        assertEquals("local.qualcomm+cpu", run.winner?.routeId)
        assertTrue(run.points.any { it.routeId == "local.tagarela" && !it.valid })
    }

    @Test
    fun streaming_usesRealEngineBursts_notPreviewChangeTiming() {
        clock.set(0)
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle =
                // Aceites avancam o relogio 40 ms, mas as rajadas reais sao [40, 55]:
                // o ponto tem de carregar as rajadas do motor, nao o timing do accept.
                FakeHandle(clock, 40, scriptedBurstsMs = listOf(40.0, 55.0))
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 8)
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)),
            cancel = { false }
        )
        assertEquals(false, run.cancelled)
        val point = run.points.first()
        assertTrue(point.valid)
        assertEquals(listOf(40.0, 55.0), point.burstsMs)
        assertEquals("local.n560", run.winner?.modelId)
    }

    @Test
    fun streaming_burstsWithoutPreview_firstPreviewAbsentNotZero_stillValid() {
        clock.set(0)
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle =
                FakeHandle(clock, 30, scriptedBurstsMs = listOf(30.0), previewAlwaysBlank = true)
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 8)
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n320", "local.n320", chunkMs = 320)),
            cancel = { false }
        )
        val point = run.points.first()
        assertTrue(point.valid)
        assertEquals(listOf(30.0), point.burstsMs)
        // A12: nenhuma prévia observada NÃO é uma medição de 0 ms — o campo
        // deve ser ausente (null), nunca 0.0 disfarçado de latência zerada.
        assertNull(point.firstPreviewMs)
        // 1o texto real: so o finish() tinha texto (600 ms de accepts) — o
        // instante e o do finish, presente e nunca zero fabricado.
        assertEquals(600.0, requireNotNull(point.firstTextMs), 1e-9)
        assertEquals("local.n320", run.winner?.modelId)
    }

    @Test
    fun streaming_previewChangesWithoutBursts_isInvalid() {
        clock.set(0)
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle =
                FakeHandle(clock, 40, scriptedBurstsMs = emptyList())
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 8)
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)),
            cancel = { false }
        )
        val point = run.points.first()
        assertEquals(false, point.valid)
        assertEquals(emptyList<Double>(), point.burstsMs)
        assertNull(run.winner)
    }

    @Test
    fun streaming_absolutePacing_firstPreviewCapturedBeforePause() {
        clock.set(0)
        val paceRemaining = mutableListOf<Long>()
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle =
                FakeHandle(clock, 40, scriptedBurstsMs = listOf(40.0, 40.0))
        }
        val benchmark = LocalAsrBenchmark(
            factory, { clock.get() }, wav2s(), cores = 8,
            pace = { remainingMs, _ ->
                paceRemaining += remainingMs
                clock.addAndGet(remainingMs * 1_000_000L)
            }
        )
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)),
            cancel = { false }
        )
        val point = run.points.first()
        assertTrue(point.valid)
        // Previa muda no 5o tick: capturada antes da pausa do tick, com o
        // relogio no fim do accept (400 + 40), nao apos dormir ate 500.
        // A12 (lado presente): prévia medida continua valor presente, não ausente.
        assertEquals(440.0, requireNotNull(point.firstPreviewMs), 1e-9)
        // 1o texto real coincide com a 1a previa nao-vazia observada.
        assertEquals(440.0, requireNotNull(point.firstTextMs), 1e-9)
        // Ritmo absoluto: cada pausa so completa ate o deadline do tick (100 ms).
        assertEquals(listOf(60L, 60L, 60L, 60L), paceRemaining.take(4))
    }

    @Test
    fun streaming_cancelDuringAccept_skipsPauseAndDoesNotRecommend() {
        clock.set(0)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        var paceCalls = 0
        val handle = FakeHandle(clock, 10, scriptedBurstsMs = listOf(10.0))
        handle.onAccept = { if (handle.ticks == 3) cancelled.set(true) }
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = handle
        }
        val benchmark = LocalAsrBenchmark(
            factory, { clock.get() }, wav2s(), cores = 8,
            pace = { _, _ -> paceCalls++ }
        )
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)),
            cancel = { cancelled.get() }
        )
        assertTrue(run.cancelled)
        assertNull(run.winner)
        assertEquals(0, run.points.size)
        // Pausa nao roda no tick do cancelamento: so os 2 ticks anteriores pausaram.
        assertEquals(2, paceCalls)
    }

    @Test
    fun threadCandidates_exactOneThenEvensToCoresPlus4_allModels() {
        clock.set(0)
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = FakeHandle(clock, 10)
        }
        val benchmark8 = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 8)
        // Aceite exato com 8 nucleos, inclusive NPU e variantes Nemotron.
        for (modelId in listOf("local.qualcomm-npu", "local.n560", "local.tagarela")) {
            assertEquals(
                listOf(1, 2, 4, 6, 8, 10, 12),
                benchmark8.threadCandidates(modelId)
            )
        }
        val benchmark1 = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 1)
        assertEquals(listOf(1, 2, 4), benchmark1.threadCandidates("local.n320"))
        val benchmark61 = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 61)
        val candidates61 = benchmark61.threadCandidates("local.n1120")
        assertEquals(1, candidates61.first())
        assertEquals(64, candidates61.last())
        assertTrue(candidates61.drop(1).all { it % 2 == 0 })
    }

    @Test
    fun offline_firstTextCallback_measuredFromPassStart() {
        clock.set(0)
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeFirstTextEngine(clock)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = FakeHandle(clock, 10)
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 1)
        val run = benchmark.runOffline(
            listOf(LocalAsrBenchmark.Route("local.tagarela", "local.tagarela")),
            cancel = { false }
        )
        val point = run.points.first { it.threads == 1 }
        assertEquals(0.5, point.computeSeconds, 1e-9)
        // Texto real aos 0,2 s da passada — nao o fim (0,5 s) nem o progresso.
        assertEquals(0.2, requireNotNull(point.firstTextSeconds), 1e-9)
    }

    @Test
    fun streaming_sweepThreads_firstTextFromFinish_speedIncludesFinishCost() {
        clock.set(0)
        val requested = mutableListOf<Int>()
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle {
                requested += threads
                return FakeHandle(
                    clock, 10,
                    scriptedBurstsMs = listOf(40.0, 55.0),
                    previewAlwaysBlank = true
                ).apply {
                    // finish() custa 100 ms de inferencia (nunca do ritmo).
                    onFinish = { clock.addAndGet(100_000_000L) }
                }
            }
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 2)
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)),
            cancel = { false }
        )
        // Sweep exato da variante: 1 e pares ate C+4=6.
        assertEquals(listOf(1, 2, 4, 6), requested)
        assertEquals(listOf(1, 2, 4, 6), run.points.map { it.threads })
        val point = run.points.first()
        assertTrue(point.valid)
        assertEquals(100.0, point.finishComputeMs, 1e-9)
        // Velocidade: audio 2 s / (rajadas 95 ms + finish 100 ms), sem ritmo.
        assertEquals(0.195, point.computeSeconds, 1e-9)
        assertEquals(2.0 / 0.195, point.speed, 1e-9)
        // Sem previa: 1o texto real no fim do finish (20 accepts*10 + 100 ms).
        assertNull(point.firstPreviewMs)
        assertEquals(300.0, requireNotNull(point.firstTextMs), 1e-9)
        assertEquals(1, run.winner?.threads)
    }

    @Test
    fun streaming_totalFailure_factoryThrows_winnerNullNotCancelled() {
        clock.set(0)
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle =
                throw IllegalStateException("motor nao abre")
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 8)
        val run = benchmark.runStreaming(
            listOf(
                LocalAsrBenchmark.Route("local.n320", "local.n320", chunkMs = 320),
                LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)
            ),
            cancel = { false }
        )
        assertEquals(false, run.cancelled)
        assertNull(run.winner)
        // 2 rotas x sweep de 7 threads (cores=8 -> 1,2,4,6,8,10,12).
        assertEquals(14, run.points.size)
        assertTrue(run.points.none { it.valid })
    }

    @Test
    fun streaming_finishFailure_invalidAndNoRecommendation() {
        clock.set(0)
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle =
                FakeHandle(clock, 40, scriptedBurstsMs = listOf(40.0)).apply {
                    finishOutcome = TranscriptionOutcome.failure("flush", "falhou no flush")
                }
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 8)
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)),
            cancel = { false }
        )
        val point = run.points.first()
        assertEquals(false, point.valid)
        assertNull(run.winner)
    }

    @Test
    fun streaming_cancelBetweenRoutes_validPointDoesNotRecommend() {
        clock.set(0)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        var created = 0
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle {
                created++
                return FakeHandle(clock, 40, scriptedBurstsMs = listOf(40.0)).apply {
                    onFinish = { cancelled.set(true) }
                }
            }
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 8)
        val run = benchmark.runStreaming(
            listOf(
                LocalAsrBenchmark.Route("local.n320", "local.n320", chunkMs = 320),
                LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)
            ),
            cancel = { cancelled.get() }
        )
        assertTrue(run.cancelled)
        assertNull(run.winner)
        assertEquals(1, created)
    }

    @Test
    fun streaming_cancelDuringFinishOfLastRoute_noWinnerCancelled() {
        clock.set(0)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val handle = FakeHandle(clock, 40, scriptedBurstsMs = listOf(40.0)).apply {
            // O cancelamento chega DENTRO do finish() da única (última) rota:
            // não há próxima rota para o check do topo do laço pegar.
            onFinish = { cancelled.set(true) }
        }
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = handle
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 8)
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)),
            cancel = { cancelled.get() }
        )
        assertTrue(run.cancelled)
        assertNull(run.winner)
        assertTrue(run.points.none { it.valid })
    }

    @Test
    fun streaming_cancelDuringBurstsOfLastRoute_noWinnerCancelled() {
        clock.set(0)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val handle = FakeHandle(clock, 40, scriptedBurstsMs = listOf(40.0)).apply {
            // O cancelamento chega ao ler burstsMs(), depois do último check
            // do laço de ticks e antes/depois do finish(): o ponto não pode
            // virar válido nem gerar recomendação.
            onBursts = { cancelled.set(true) }
        }
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = handle
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 8)
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)),
            cancel = { cancelled.get() }
        )
        assertTrue(run.cancelled)
        assertNull(run.winner)
        assertTrue(run.points.none { it.valid })
    }

    @Test
    fun progressEtaAndDurationFormatting_areConsistent() {
        assertNull(LocalAsrBenchmark.estimateRemainingMs(0L, 1.0, 10.0))
        assertNull(LocalAsrBenchmark.estimateRemainingMs(1000L, 0.0, 10.0))
        assertEquals(0L, LocalAsrBenchmark.estimateRemainingMs(5000L, 10.0, 10.0))
        assertEquals(9000L, LocalAsrBenchmark.estimateRemainingMs(1000L, 1.0, 10.0))
        assertEquals("42 s", LocalAsrBenchmark.formatDuration(42_000L))
        assertEquals("2 min 15 s", LocalAsrBenchmark.formatDuration(135_000L))
        assertEquals("3 min", LocalAsrBenchmark.formatDuration(180_000L))
        assertEquals("1 h 5 min", LocalAsrBenchmark.formatDuration(3_900_000L))
    }

    @Test
    fun offline_reportsMonotonicProgressAndEta() {
        clock.set(0)
        val events = mutableListOf<LocalAsrBenchmark.Progress>()
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, advanceSeconds = 0.5)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = FakeHandle(clock, 50)
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 2)
        val run = benchmark.runOffline(
            listOf(LocalAsrBenchmark.Route("local.tagarela", "local.tagarela")),
            cancel = { false }
        ) { events += it }
        assertEquals(false, run.cancelled)
        assertTrue(events.isNotEmpty())
        assertEquals(100, events.last().percent)
        assertEquals(0L, events.last().estimatedRemainingMs)
        assertTrue(events.any { it.estimatedRemainingMs != null && it.estimatedRemainingMs > 0L })
        assertTrue(events.last().lastResultSummary.contains("TAGARELA"))
        for (i in 1 until events.size) {
            assertTrue(events[i].completedUnits >= events[i - 1].completedUnits)
        }
    }

    @Test
    fun streaming_reportsProgressWithEtaAndLastSummary() {
        clock.set(0)
        val events = mutableListOf<LocalAsrBenchmark.Progress>()
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String, modelId: String, backend: String, threads: Int
            ): OfflineEngine = FakeEngine(clock, 0.1)

            override fun streaming(
                routeId: String, modelId: String, threads: Int
            ): LocalAsrBenchmark.StreamingHandle = FakeHandle(clock, 40, scriptedBurstsMs = listOf(40.0))
        }
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav2s(), cores = 2)
        val run = benchmark.runStreaming(
            listOf(LocalAsrBenchmark.Route("local.n560", "local.n560", chunkMs = 560)),
            cancel = { false }
        ) { events += it }
        assertEquals(false, run.cancelled)
        assertTrue(events.isNotEmpty())
        assertEquals(100, events.last().percent)
        assertEquals(0L, events.last().estimatedRemainingMs)
        assertTrue(events.any { it.stage.startsWith("Streaming (") })
        assertTrue(events.any { it.estimatedRemainingMs != null && it.estimatedRemainingMs > 0L })
        assertTrue(events.last().lastResultSummary.contains("Nemotron 560"))
    }
}
