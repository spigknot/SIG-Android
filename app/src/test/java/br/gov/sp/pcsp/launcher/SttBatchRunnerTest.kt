package br.gov.sp.pcsp.launcher

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 D01: matriz 3×4, ordem congelada, exclusao local e cancelamento. */
class SttBatchRunnerTest {

    private val models = listOf(
        SttBatchPlan.BatchModel("local.qualcomm+cpu", "local.qualcomm", "Qualcomm CPU", true, "cpu"),
        SttBatchPlan.BatchModel("local.tagarela", "local.tagarela", "TAGARELA", true),
        SttBatchPlan.BatchModel("grok", "grok", "Grok", false),
        SttBatchPlan.BatchModel("server", "servidor", "servidor", false)
    )
    private val inputs = listOf("a/mesmo.wav", "b/mesmo.wav", "c.wav")

    @Test fun exportedTextAndIndividualFilesKeepHomonymsAndExcludeEcho() {
        val results = SttBatchPlan.BatchResults("export", listOf("mesmo.wav", "mesmo.wav"), models.takeLast(2))
        results.record(1, "grok", SttBatchPlan.CellResult.Success("segundo"))
        results.record(0, "grok", SttBatchPlan.CellResult.Success("primeiro"))
        results.record(0, "servidor", SttBatchPlan.CellResult.Success("echo.wav", 9, "echo.wav"))
        val dir = java.nio.file.Files.createTempDirectory("batch-export").toFile()
        val text = results.exportText(dir)
        assertEquals("Arquivo: mesmo.wav\nGrok:\nprimeiro\n\nArquivo: mesmo.wav\nGrok:\nsegundo\n\n", text)
        assertEquals(listOf("primeiro", "segundo"), dir.listFiles()!!.map { it.readText().trim() }.sorted())
        assertEquals(null, results.singleText())
        val single = SttBatchPlan.BatchResults("one", listOf("fonte"), models.takeLast(1))
        single.record(0, "servidor", SttBatchPlan.CellResult.Success("echo.wav", 9, "echo.wav"))
        assertEquals(null, single.singleText())
        single.record(0, "servidor", SttBatchPlan.CellResult.Success("texto"))
        assertEquals("texto", single.singleText())
    }

    @Test fun htmlUsesEachColumnsOwnUploadNameAndCountsEveryInvalidResult() {
        val result = SttBatchPlan.BatchResults("mixed", listOf("orig.wav"), models)
        result.record(0, models[0].modelId, SttBatchPlan.CellResult.Success("one.opus"))
        result.record(0, models[1].modelId, SttBatchPlan.CellResult.Success("  "))
        result.record(0, models[2].modelId, SttBatchPlan.CellResult.Success("texto", 7, "one.opus"))
        result.record(0, models[3].modelId, SttBatchPlan.CellResult.Success("two.wav\neco", 8, "two.wav"))
        val (main, problems) = SttBatchHtml.buildDocuments(result.toHtmlJobs(), models.map { it.title })
        assertEquals("Parcial 2/4", result.rowLabel(0))
        assertTrue(main.contains("<td>one.opus</td>"))
        assertTrue(!main.contains("two.wav"))
        assertTrue(problems.contains("two.wav"))
        assertTrue(!problems.contains("one.opus"))
        assertEquals(2, result.problemCellCount())
    }

    @Test
    fun echoedSentFilenameDoesNotCountAsValid() {
        val model = models[2]
        val results = SttBatchPlan.BatchResults("audit", listOf("a.wav"), listOf(model))
        results.record(0, model.modelId, SttBatchPlan.CellResult.Success("\na.wav\nresto", 100, "a.wav"))
        val job = results.toHtmlJobs().single()
        assertEquals(SttBatchPlan.REASON_ECHO, SttBatchPlan.problemReason(job.cells.single(), job.sentName))
        assertEquals("Erro", results.rowLabel(0))
        assertEquals(0, results.validRowCount())
    }

    @Test
    fun independentBatchesNeverOverlapEvenDuringClose() {
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        fun run(first: Boolean) = SttBatchRunner(SttBatchRunner.ColumnFactory {
            if (!first) entered.countDown()
            object : SttBatchRunner.ColumnSession {
                override fun transcribe(inputIndex: Int, cancel: () -> Boolean) = SttBatchPlan.CellResult.Success("ok")
                override fun close() {
                    if (first) {
                        opened.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }
            }
        }, true).run("batch-$first", listOf("a"), models.take(1)) { false }
        try {
            val a = workers.submit { run(true) }
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            val b = workers.submit { run(false) }
            assertTrue(!entered.await(350, TimeUnit.MILLISECONDS))
            release.countDown()
            a.get(5, TimeUnit.SECONDS)
            b.get(5, TimeUnit.SECONDS)
            assertEquals(0L, entered.count)
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    @Test
    fun localColumnOwnsEngineFromOpenThroughClose() {
        val owners = AtomicInteger()
        val opened = AtomicInteger()
        val firstOpen = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val runner = SttBatchRunner(SttBatchRunner.ColumnFactory {
            val first = opened.incrementAndGet() == 1
            val concurrent = owners.incrementAndGet()
            if (first) firstOpen.countDown()
            object : SttBatchRunner.ColumnSession {
                override fun transcribe(inputIndex: Int, cancel: () -> Boolean) =
                    SttBatchPlan.CellResult.Success(if (concurrent == 1) "ok" else "overlap")
                override fun close() {
                    if (first) check(allowClose.await(5, TimeUnit.SECONDS))
                    owners.decrementAndGet()
                }
            }
        }, serial = false)
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<SttBatchPlan.BatchResults> {
                runner.run("owners", listOf("audio"), models.take(2)) { false }
            }
            assertTrue(firstOpen.await(5, TimeUnit.SECONDS))
            // Wait for the second worker to attempt its open while the first still owns the engine.
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            while (opened.get() < 2 && System.nanoTime() < deadline) Thread.yield()
            allowClose.countDown()
            assertEquals(listOf("ok", "ok"), result.get(5, TimeUnit.SECONDS).row(0).map {
                (it as SttBatchPlan.CellResult.Success).text
            })
            assertEquals(0, owners.get())
        } finally {
            allowClose.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun parallelConsumersSharePreparationIncludingFailure() {
        val cache = SttBatchRunner.Preparation<Int, String>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ready = CountDownLatch(2)
        val conversions = AtomicInteger()
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val consumers = List(2) {
                workers.submit<String> {
                    ready.countDown()
                    runCatching {
                        cache.get(0, { false }) {
                            conversions.incrementAndGet()
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            error("VAD falhou")
                        }
                    }.exceptionOrNull()?.message.orEmpty()
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            release.countDown()
            consumers.forEach { assertEquals("VAD falhou", it.get(5, TimeUnit.SECONDS)) }
            assertEquals(1, conversions.get())
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    private class FakeSession(
        private val model: SttBatchPlan.BatchModel,
        private val activeLocal: AtomicInteger,
        private val maxLocal: AtomicInteger,
        private val failCell: Pair<Int, String>? = null,
        private val gate: CountDownLatch? = null
    ) : SttBatchRunner.ColumnSession {
        var closed = false
        override fun transcribe(
            inputIndex: Int, cancel: () -> Boolean
        ): SttBatchPlan.CellResult {
            if (model.isLocal) {
                val now = activeLocal.incrementAndGet()
                maxLocal.updateAndGet { prev -> maxOf(prev, now) }
            }
            try {
                gate?.await(2, TimeUnit.SECONDS)
                if (failCell != null && failCell.first == inputIndex &&
                    failCell.second == model.modelId
                ) {
                    return SttBatchPlan.CellResult.Failure("falha simulada")
                }
                return SttBatchPlan.CellResult.Success(
                    text = "${model.modelId}-$inputIndex",
                    bytesSent = if (model.isLocal) 0L else 100L
                )
            } finally {
                if (model.isLocal) activeLocal.decrementAndGet()
            }
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun matrix3x4_orderByInputThenCatalog_sameInSerialAndParallel() {
        fun runAll(serial: Boolean): SttBatchPlan.BatchResults {
            val active = AtomicInteger(0)
            val maxLocal = AtomicInteger(0)
            val factory = SttBatchRunner.ColumnFactory { model ->
                FakeSession(model, active, maxLocal)
            }
            return SttBatchRunner(factory, serial).run(
                "run-1", inputs, models, cancel = { false }
            )
        }
        val serialResults = runAll(serial = true)
        val parallelResults = runAll(serial = false)
        for (index in inputs.indices) {
            for (model in models) {
                val expected = "${model.modelId}-$index"
                assertEquals(
                    expected,
                    (serialResults.cell(index, model.modelId) as SttBatchPlan.CellResult.Success).text
                )
                assertEquals(
                    expected,
                    (parallelResults.cell(index, model.modelId) as SttBatchPlan.CellResult.Success).text
                )
            }
        }
        assertEquals(3, serialResults.validRowCount())
        assertEquals("OK", serialResults.rowLabel(0))
    }

    @Test
    fun parallel_neverTwoLocalEnginesTogether() {
        val active = AtomicInteger(0)
        val maxLocal = AtomicInteger(0)
        val gate = CountDownLatch(1)
        val factory = SttBatchRunner.ColumnFactory { model ->
            FakeSession(model, active, maxLocal, gate = gate)
        }
        val runner = SttBatchRunner(factory, serial = false)
        val thread = Thread {
            runner.run("run-2", inputs, models, cancel = { false })
        }
        thread.start()
        Thread.sleep(300)
        gate.countDown()
        thread.join(10_000)
        assertEquals(1, maxLocal.get())
    }

    @Test
    fun oneFailureCell_andOneAllInvalidRow() {
        val active = AtomicInteger(0)
        val maxLocal = AtomicInteger(0)
        val factory = SttBatchRunner.ColumnFactory { model ->
            FakeSession(
                model, active, maxLocal,
                failCell = if (model.modelId == "local.qualcomm") 0 to "local.qualcomm" else null
            )
        }
        val results = SttBatchRunner(factory, serial = true)
            .run("run-3", inputs, models, cancel = { false })
        assertEquals(
            SttBatchPlan.RowStatus.PARTIAL,
            results.rowStatus(0)
        )
        assertEquals("Parcial 3/4", results.rowLabel(0))
        // Linha toda invalida: todas as celulas falham por injecao na fabrica da coluna?
        val factory2 = SttBatchRunner.ColumnFactory { _ ->
            object : SttBatchRunner.ColumnSession {
                override fun transcribe(
                    inputIndex: Int, cancel: () -> Boolean
                ) = SttBatchPlan.CellResult.Failure("sempre")
                override fun close() = Unit
            }
        }
        val allFail = SttBatchRunner(factory2, serial = true)
            .run("run-4", inputs, models, cancel = { false })
        assertEquals(SttBatchPlan.RowStatus.ERROR, allFail.rowStatus(1))
        assertEquals(0, allFail.validRowCount())
        val htmlJobs = allFail.toHtmlJobs(List(3) { inputs[it] })
        assertEquals(3, htmlJobs.size)
        assertTrue(htmlJobs[0].cells.all { it.error == "sempre" })
    }

    @Test
    fun openFailure_marksColumnAndContinues() {
        val factory = SttBatchRunner.ColumnFactory { model ->
            if (model.modelId == "local.tagarela") {
                throw IllegalStateException("nao abre")
            }
            FakeSession(model, AtomicInteger(0), AtomicInteger(0))
        }
        val results = SttBatchRunner(factory, serial = true)
            .run("run-5", inputs, models, cancel = { false })
        assertTrue(results.cell(0, "local.tagarela") is SttBatchPlan.CellResult.Failure)
        assertTrue(results.cell(0, "grok") is SttBatchPlan.CellResult.Success)
    }

    @Test
    fun cancel_stopsNewCellsWithoutMarkingQueueAsFailure() {
        val cancelled = AtomicBoolean(false)
        val factory = SttBatchRunner.ColumnFactory { model ->
            object : SttBatchRunner.ColumnSession {
                override fun transcribe(
                    inputIndex: Int, cancel: () -> Boolean
                ): SttBatchPlan.CellResult {
                    cancelled.set(true)
                    return SttBatchPlan.CellResult.Success("feito")
                }

                override fun close() = Unit
            }
        }
        val results = SttBatchRunner(factory, serial = true)
            .run("run-6", inputs, models, cancel = { cancelled.get() })
        val totalRecorded = inputs.indices.sumOf { i ->
            models.count { results.cell(i, it.modelId) !is SttBatchPlan.CellResult.Pending }
        }
        assertEquals(1, totalRecorded)
        val (main, problems) = SttBatchHtml.buildDocuments(results.toHtmlJobs(), models.map { it.title })
        assertTrue(main.contains("feito"))
        assertTrue(!main.contains("<em>Falhou</em>"))
        assertTrue(!problems.contains(SttBatchPlan.REASON_EMPTY))
        assertEquals(0, results.problemCellCount())
    }

    @Test
    fun zeroModels_noCalls_zipRules() {
        var opens = 0
        val factory = SttBatchRunner.ColumnFactory { model ->
            opens++
            FakeSession(model, AtomicInteger(0), AtomicInteger(0))
        }
        val results = SttBatchRunner(factory, serial = true)
            .run("run-7", inputs, emptyList(), cancel = { false })
        assertEquals(0, opens)
        assertEquals(SttBatchPlan.RowStatus.EMPTY, results.rowStatus(0))
        assertEquals(false, SttBatchRunner.zipAllowed(models))
        assertEquals(
            true,
            SttBatchRunner.zipAllowed(listOf(models[2]))
        )
        assertEquals(
            false,
            SttBatchRunner.zipAllowed(listOf(models[0]))
        )
    }
}
