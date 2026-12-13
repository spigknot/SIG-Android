package br.gov.sp.pcsp.launcher

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull

/** Vacina §9 B03: um unico job por chave, reconexao de tela e cancelamento isolado. */
class LocalAsrOperationsTest {

    @Test fun bytesAndPercentAreReplayedAndClearedTogether() {
        val ops = LocalAsrOperations()
        try {
            ops.setState("cpu", "DOWNLOADING")
            ops.publishProgress("cpu", "encoder", 50L, 100L, 3_000_000_000L, 4_000_000_000L)
            assertEquals(75, ops.progress("cpu")?.percent)
            assertEquals(ops.progress("cpu")?.label, ops.stateOf("progress:cpu"))
            ops.setState("cpu", "PARTIAL")
            assertEquals(null, ops.progress("cpu"))
        } finally { ops.shutdown() }
    }

    @Test fun progressLabel_isBasenameAndGroupedMb() {
        val ops = LocalAsrOperations()
        try {
            ops.setState("cpu", "DOWNLOADING")
            ops.publishProgress(
                "cpu", "qualcomm/cpu/encoder.onnx", 500L, 2_000L,
                1_150_000_000L, 1_470_000_000L
            )
            assertEquals(
                "encoder.onnx · 1.150 / 1.470 MB",
                ops.stateOf("progress:cpu")
            )
        } finally { ops.shutdown() }
    }

    @Test fun differentPackages_downloadInParallel() {
        val ops = LocalAsrOperations()
        val bothStarted = CountDownLatch(2)
        try {
            fun task() = {
                bothStarted.countDown()
                // Se downloads de pacotes diferentes fossem serializados, o
                // primeiro esperaria o segundo aqui ate o timeout.
                bothStarted.await(10, TimeUnit.SECONDS)
            }
            val cpu = checkNotNull(ops.submitPackage("download", "qualcomm-cpu", task()))
            val tagarela = checkNotNull(ops.submitPackage("download", "tagarela", task()))
            assertTrue(cpu.awaitResult(15, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(tagarela.awaitResult(15, java.util.concurrent.TimeUnit.SECONDS))
        } finally { ops.shutdown() }
    }

    @Test fun incompatiblePackageJobsCannotOverlap() {
        val ops = LocalAsrOperations()
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            val first = checkNotNull(ops.submitPackage("download", "cpu") { release.await(); true })
            assertNull(ops.submitPackage("delete", "cpu") { true })
            assertNull(ops.submitPackage("install", "cpu") { true })
            release.countDown()
            assertTrue(first.awaitResult(5, java.util.concurrent.TimeUnit.SECONDS))
            assertNotNull(ops.submitPackage("delete", "cpu") { true })
        } finally { release.countDown(); ops.shutdown() }
    }

    @Test fun rotationDoesNotReplayPreviousTransferAfterRestart() {
        val ops = LocalAsrOperations()
        try {
            ops.setState("tagarela", "DOWNLOADING")
            ops.setState("progress:tagarela", "file 9/10")
            val previous = mutableListOf<String>()
            val observer: (String, String) -> Unit = { _, value -> previous += value }
            ops.addListener(observer)
            ops.removeListener(observer)
            assertTrue("file 9/10" in previous)
            ops.setState("tagarela", "PARTIAL")
            ops.setState("tagarela", "DOWNLOADING")
            val current = mutableListOf<String>()
            ops.addListener { _, value -> current += value }
            assertEquals(listOf("DOWNLOADING"), current)
            ops.setState("progress:tagarela", "file 1/10")
            assertEquals("file 1/10", current.last())
            assertFalse("file 1/10" in previous)
        } finally { ops.shutdown() }
    }

    @Test
    fun rotatedScreenCanCancelOriginalWorkerAndConsumeResultOnce() {
        val ops = LocalAsrOperations()
        val release = CountDownLatch(1)
        val key = "benchmark:offline"
        try {
            val task = ops.submitOnce(key) {
                check(release.await(5, TimeUnit.SECONDS))
                ops.publishResult(key, if (ops.cancelled(key)) "cancelled" else "winner")
            }
            assertTrue(ops.cancel(key))
            release.countDown()
            task.awaitResult(5, TimeUnit.SECONDS)
            val events = mutableListOf<String>()
            ops.addListener { k, state -> if (k == key) events += state }
            assertEquals(listOf("READY"), events)
            assertEquals("cancelled", ops.takeResult(key))
            assertEquals(null, ops.takeResult(key))
        } finally { release.countDown(); ops.shutdown() }
    }

    @Test
    fun singleJobPerKey_sameHandle() {
        val operations = LocalAsrOperations()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runs = AtomicInteger(0)
        val first = operations.submitOnce("download:tagarela") {
            runs.incrementAndGet()
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            "done"
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val second = operations.submitOnce("download:tagarela") {
            runs.incrementAndGet()
            "other"
        }
        assertSame(first, second)
        release.countDown()
        assertEquals("done", first.awaitResult(5, TimeUnit.SECONDS))
        assertEquals(1, runs.get())
        operations.shutdown()
    }

    @Test
    fun listenerReconnect_replaysCurrentState() {
        val operations = LocalAsrOperations()
        operations.setState("tagarela", "DOWNLOADING")
        val seen = mutableListOf<Pair<String, String>>()
        operations.addListener { key, value -> synchronized(seen) { seen += key to value } }
        assertTrue(seen.contains("tagarela" to "DOWNLOADING"))
        operations.setState("tagarela", "INSTALLED")
        assertTrue(seen.contains("tagarela" to "INSTALLED"))
        operations.shutdown()
    }

    @Test
    fun cancelKey_onlyCancelsThatJob() {
        val operations = LocalAsrOperations()
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val download = operations.submitOnce("download:x") {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            "downloaded"
        }
        val install = operations.submitOnce("install:x") {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            "installed"
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertTrue(operations.cancel("download:x"))
        assertFalse(operations.cancel("download:x"))
        assertSame(download, operations.submitOnce("download:x") { "duplicate" })
        assertFalse(download.isDone)
        release.countDown()
        assertEquals("downloaded", download.awaitResult(5, TimeUnit.SECONDS))
        assertEquals("next", operations.submitOnce("download:x") { "next" }.awaitResult(5, TimeUnit.SECONDS))
        assertEquals("installed", install.awaitResult(5, TimeUnit.SECONDS))
        operations.shutdown()
    }
}
