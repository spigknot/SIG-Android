package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class IsolatedFfprobeRunnerTest {

    @Test
    fun `vinte sondagens consecutivas usam threads distintas com TLS limpo e encerram executores`() {
        val nativeOutputFilenameTls = ThreadLocal<String?>()
        val threadIds = Collections.synchronizedSet(mutableSetOf<Long>())
        val createdExecutors = mutableListOf<ExecutorService>()
        val sessionIds = AtomicLong(100L)

        repeat(20) { index ->
            val outputPath = "/cache/probe_$index.compact"
            val result = IsolatedFfprobeRunner.runIsolated(
                arguments = arrayOf("-v", "error", "-o", outputPath, "/cache/input.mp4"),
                executorFactory = {
                    IsolatedFfprobeRunner.newSingleUseExecutor().also { createdExecutors += it }
                },
                launch = { args, onComplete, executor ->
                    val id = sessionIds.incrementAndGet()
                    val outcome = mutableListOf<String>()
                    executor.submit {
                        try {
                            threadIds += Thread.currentThread().id
                            val previous = nativeOutputFilenameTls.get()
                            if (previous != null) {
                                outcome += "ERR:Argument '$outputPath' provided as output filename, but '$previous' was already specified."
                            } else {
                                // Simula o bug do FFmpegKit 6.0 que nao limpa output_filename ao concluir.
                                nativeOutputFilenameTls.set(args[3])
                                outcome += "OK"
                            }
                        } finally {
                            onComplete()
                        }
                    }
                    id to outcome
                },
                sessionIdOf = { it.first },
                cancelSession = {}
            )
            assertEquals("Sondagem #$index deveria rodar em TLS limpo", listOf("OK"), result.second)
        }

        assertEquals(20, threadIds.size)
        assertEquals(20, createdExecutors.size)
        assertTrue(createdExecutors.all { it.isShutdown })
        assertTrue(createdExecutors.all { it.awaitTermination(5, TimeUnit.SECONDS) })
    }

    @Test
    fun `cancelamento imediato aciona cancelSession e pareia callbacks de ciclo de vida`() {
        val started = mutableListOf<Long>()
        val finished = mutableListOf<Long>()
        val cancelled = mutableListOf<Long>()
        val gate = CountDownLatch(1)
        lateinit var executorRef: ExecutorService

        val session = IsolatedFfprobeRunner.runIsolated(
            arguments = arrayOf("-v", "error", "input.mp4"),
            executorFactory = { IsolatedFfprobeRunner.newSingleUseExecutor().also { executorRef = it } },
            launch = { _, onComplete, executor ->
                executor.submit {
                    gate.await(5, TimeUnit.SECONDS)
                    onComplete()
                }
                42L
            },
            sessionIdOf = { it },
            cancelSession = { id ->
                cancelled += id
                gate.countDown()
            },
            onSessionStarted = { started += it },
            isCancelled = { true },
            onSessionFinished = { finished += it }
        )

        assertEquals(42L, session)
        assertEquals(listOf(42L), started)
        assertEquals(listOf(42L), cancelled)
        assertEquals(listOf(42L), finished)
        assertTrue(executorRef.isShutdown)
        assertTrue(executorRef.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test
    fun `interrupcao durante espera cancela sessao nativa e encerra executor`() {
        val cancelled = AtomicInteger(0)
        val finished = AtomicInteger(0)
        val releaseWorker = CountDownLatch(1)
        val workerStarted = CountDownLatch(1)
        lateinit var executorRef: ExecutorService
        var caughtInterrupted = false
        var flagPreserved = false

        val caller = Thread {
            try {
                IsolatedFfprobeRunner.runIsolated(
                    arguments = arrayOf("-v", "error", "input.mp4"),
                    executorFactory = { IsolatedFfprobeRunner.newSingleUseExecutor().also { executorRef = it } },
                    launch = { _, onComplete, executor ->
                        executor.submit {
                            workerStarted.countDown()
                            releaseWorker.await(5, TimeUnit.SECONDS)
                            onComplete()
                        }
                        77L
                    },
                    sessionIdOf = { it },
                    cancelSession = {
                        cancelled.incrementAndGet()
                        releaseWorker.countDown()
                    },
                    onSessionFinished = { finished.incrementAndGet() }
                )
            } catch (_: InterruptedException) {
                caughtInterrupted = true
                flagPreserved = Thread.currentThread().isInterrupted
                Thread.interrupted()
            }
        }
        caller.start()
        assertTrue(workerStarted.await(5, TimeUnit.SECONDS))
        caller.interrupt()
        caller.join(5_000)

        assertFalse(caller.isAlive)
        assertTrue(caughtInterrupted)
        assertTrue(flagPreserved)
        assertEquals(1, cancelled.get())
        assertEquals(1, finished.get())
        assertTrue(executorRef.isShutdown)
        assertTrue(executorRef.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test
    fun `falha ao lancar sessao ainda encerra o executor sem vazar thread`() {
        lateinit var executorRef: ExecutorService
        val finished = mutableListOf<Long>()
        var failed = false

        try {
            IsolatedFfprobeRunner.runIsolated<Long>(
                arguments = arrayOf("-v", "error", "input.mp4"),
                executorFactory = { IsolatedFfprobeRunner.newSingleUseExecutor().also { executorRef = it } },
                launch = { _, _, _ -> throw IllegalStateException("boom") },
                sessionIdOf = { it },
                cancelSession = {},
                onSessionFinished = { finished += it }
            )
        } catch (_: IllegalStateException) {
            failed = true
        }

        assertTrue(failed)
        assertTrue(finished.isEmpty())
        assertTrue(executorRef.isShutdown)
    }

    @Test
    fun `failureSummary resume ultimas linhas uteis ou cai no stack trace com teto`() {
        assertEquals(
            "linha 2 | linha 3 | linha 4",
            IsolatedFfprobeRunner.failureSummary(
                logs = "\n linha 1 \nlinha 2\n\nlinha 3\nlinha 4\n",
                failStackTrace = "java.lang.RuntimeException: ignorar"
            )
        )
        assertEquals(
            "java.io.IOException: erro",
            IsolatedFfprobeRunner.failureSummary(
                logs = "   \n  ",
                failStackTrace = "java.io.IOException: erro\n\tat foo.Bar(Bar.kt:1)"
            )
        )
        assertEquals("", IsolatedFfprobeRunner.failureSummary(logs = null, failStackTrace = null))
        assertEquals(
            "Argument '",
            IsolatedFfprobeRunner.failureSummary(logs = "Argument 'abc' already specified", failStackTrace = null, maxLength = 10)
        )
    }

    @Test
    fun `cancelamento durante a espera aciona cancelSession uma vez e conclui sem travar`() {
        val cancelledFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val cancelCount = AtomicInteger(0)
        val gate = CountDownLatch(1)
        lateinit var executorRef: ExecutorService

        val session = IsolatedFfprobeRunner.runIsolated(
            arguments = arrayOf("-v", "error", "input.mp4"),
            executorFactory = { IsolatedFfprobeRunner.newSingleUseExecutor().also { executorRef = it } },
            launch = { _, onComplete, executor ->
                executor.submit {
                    Thread.sleep(60)
                    cancelledFlag.set(true)
                    gate.await(5, TimeUnit.SECONDS)
                    onComplete()
                }
                99L
            },
            sessionIdOf = { it },
            cancelSession = {
                cancelCount.incrementAndGet()
                gate.countDown()
            },
            isCancelled = { cancelledFlag.get() },
            timeoutMs = 5_000L
        )

        assertEquals(99L, session)
        assertEquals(1, cancelCount.get())
        assertTrue(executorRef.isShutdown)
        assertTrue(executorRef.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test
    fun `timeout cancela sessao travada e forca encerramento do executor`() {
        val cancelCount = AtomicInteger(0)
        val finished = AtomicInteger(0)
        lateinit var executorRef: ExecutorService

        val session = IsolatedFfprobeRunner.runIsolated(
            arguments = arrayOf("-v", "error", "input.mp4"),
            executorFactory = { IsolatedFfprobeRunner.newSingleUseExecutor().also { executorRef = it } },
            launch = { _, _, executor ->
                // Worker travado que nunca chama onComplete.
                executor.submit { Thread.sleep(10_000) }
                123L
            },
            sessionIdOf = { it },
            cancelSession = { cancelCount.incrementAndGet() },
            onSessionFinished = { finished.incrementAndGet() },
            timeoutMs = 150L
        )

        assertEquals(123L, session)
        assertEquals(1, cancelCount.get())
        assertEquals(1, finished.get())
        assertTrue(executorRef.isShutdown)
    }
}
