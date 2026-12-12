package br.gov.sp.pcsp.launcher

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §7: fila limitada com spool, pausa, dreno e final nativo unico. */
class LocalAsrLiveSessionTest {

    private class FakeBackend(
        private val finalText: String = "ola mundo final",
        private val decodeFails: Boolean = false
    ) : NemotronEngine.StreamingBackend {
        var acceptedSamples = 0L
        var finishCalls = 0
        var closed = false
        val samples = mutableListOf<Int>()
        override fun accept(pcm: FloatArray) {
            if (decodeFails) throw IllegalStateException("decode falhou")
            samples += pcm.map { (it * 32768).toInt() }
            acceptedSamples += pcm.size
        }

        override fun drainPartial(): String = "ola mun"
        override fun finishNative(): String {
            finishCalls++
            return finalText
        }

        override fun newStream() = Unit
        override fun closeStream() = Unit
        override fun closeAll() {
            closed = true
        }
    }

    private fun session(
        backend: FakeBackend,
        dir: File,
        previews: MutableList<Pair<String, String>>
    ): LocalAsrLiveSession {
        val engine = NemotronEngine(
            backendFactory = { backend }, chunkMs = 560, threads = 7,
            onPreview = { stable, tail -> previews += stable to tail }
        )
        engine.start()
        return LocalAsrLiveSession(engine, dir, queueCapacity = 2, startThread = false)
    }

    @Test
    fun spoolOverflow_preservesOrderAndAllAcceptedSamples() {
        val dir = Files.createTempDirectory("asr-live").toFile()
        val backend = FakeBackend()
        val previews = mutableListOf<Pair<String, String>>()
        val session = session(backend, dir, previews)
        // Capacidade 2: os demais vao ao spool em disco, na ordem.
        repeat(5) { session.offer(ShortArray(1600) { it.toShort() }) }
        assertEquals(8000L, session.acceptedSamples())
        var pumped = 0
        while (session.pumpOnce()) pumped++
        assertEquals(5, pumped)
        assertEquals(8000L, backend.acceptedSamples)
        val result = session.stopAndFinish()
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertEquals("ola mundo final", result.text)
    }

    @Test
    fun audit_capacityOne_preservesFifoAcrossRamAndSpool() {
        val backend = FakeBackend()
        val engine = NemotronEngine({ backend }, 560, 7)
        engine.start()
        val dir = Files.createTempDirectory("asr-audit").toFile()
        val session = LocalAsrLiveSession(engine, dir, queueCapacity = 1, startThread = false)
        assertTrue(session.offer(shortArrayOf(1)))
        assertTrue(session.offer(shortArrayOf(2)))
        assertTrue(session.pumpOnce())
        assertTrue(session.offer(shortArrayOf(3)))
        assertEquals(TranscriptionOutcome.Status.SUCCESS, session.stopAndFinish().status)
        assertEquals(listOf(1, 2, 3), backend.samples)
        assertEquals(3L, session.acceptedSamples())
        assertTrue(backend.closed)
    }

    @Test
    fun interleavedOverflowPreservesThousandChunksAndShortTail() {
        val backend = FakeBackend()
        val engine = NemotronEngine({ backend }, 560, 7)
        engine.start()
        val dir = Files.createTempDirectory("asr-overflow").toFile()
        val session = LocalAsrLiveSession(engine, dir, queueCapacity = 1, startThread = false)
        assertTrue(session.offer(shortArrayOf(0)))
        assertTrue(session.offer(shortArrayOf(1)))
        for (i in 2..1001) {
            assertTrue(session.pumpOnce())
            assertTrue(session.offer(shortArrayOf(i.toShort())))
        }
        assertTrue(session.offer(shortArrayOf(1002, 1003)))
        assertEquals(TranscriptionOutcome.Status.SUCCESS, session.stopAndFinish().status)
        assertEquals((0..1003).toList(), backend.samples)
        assertEquals(1004L, session.acceptedSamples())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun ownerFinishesOnceAfterBlockedDecode() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(2)
        val closes = AtomicInteger()
        val finishes = AtomicInteger()
        val engine = NemotronEngine({ object : NemotronEngine.StreamingBackend {
            override fun accept(pcm: FloatArray) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            override fun drainPartial() = "prévia"
            override fun finishNative(): String {
                check(release.count == 0L)
                finishes.incrementAndGet()
                return "final"
            }
            override fun newStream() = Unit
            override fun closeStream() = Unit
            override fun closeAll() { closes.incrementAndGet() }
        } }, 560, 7)
        engine.start()
        val session = LocalAsrLiveSession(engine, Files.createTempDirectory("asr-owner").toFile())
        val callers = Executors.newFixedThreadPool(2)
        try {
            assertTrue(session.offer(shortArrayOf(1)))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val terminals = List(2) {
                callers.submit<TranscriptionOutcome> {
                    waiting.countDown()
                    session.stopAndFinish()
                }
            }
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            assertEquals(0, finishes.get())
            assertEquals(0, closes.get())
            release.countDown()
            terminals.forEach { assertEquals("final", it.get(5, TimeUnit.SECONDS).text) }
            assertEquals(1, finishes.get())
            assertEquals(1, closes.get())
        } finally {
            release.countDown()
            session.requestCancel()
            callers.shutdownNow()
        }
    }

    @Test
    fun decodeFailure_finalizesImmediatelyAndLaterOffersStayRejected() {
        val backend = FakeBackend(finalText = "inesperado", decodeFails = true)
        val engine = NemotronEngine({ backend }, 560, 7)
        engine.start()
        val session = LocalAsrLiveSession(
            engine, Files.createTempDirectory("asr-broken").toFile(),
            queueCapacity = 2, startThread = false
        )
        assertTrue(session.offer(shortArrayOf(1)))
        assertTrue(session.pumpOnce())
        assertEquals(0L, backend.acceptedSamples)
        assertFalse("decode quebrado deve rejeitar novos PCMs", session.offer(shortArrayOf(2)))
        val result = session.stopAndFinish()
        assertEquals(TranscriptionOutcome.Status.FAILURE, result.status)
        assertEquals(0L, backend.acceptedSamples)
        assertFalse(session.offer(shortArrayOf(3)))
    }

    @Test
    fun recorderCreationFailure_closesProducerAndFailsSession() {
        val backend = FakeBackend()
        val engine = NemotronEngine({ backend }, 560, 7)
        engine.start()
        val session = LocalAsrLiveSession(
            engine, Files.createTempDirectory("asr-recorder").toFile(),
            queueCapacity = 2, startThread = false
        )
        var failure: Exception? = null
        runLocalLiveAudioLoop(
            session = session,
            createRecorder = { throw IllegalStateException("gravador falhou") },
            isActive = { true },
            isPaused = { false },
            onRejected = {},
            onFailure = { failure = it }
        )
        assertEquals("gravador falhou", failure?.message)
        assertFalse(session.offer(shortArrayOf(1)))
        assertEquals(TranscriptionOutcome.Status.FAILURE, session.stopAndFinish().status)
        assertEquals(0L, backend.acceptedSamples)
    }

    @Test
    fun pausedSamples_areDroppedNotCounted() {
        val dir = Files.createTempDirectory("asr-live").toFile()
        val backend = FakeBackend()
        val session = session(backend, dir, mutableListOf())
        session.offer(ShortArray(1600))
        session.setPaused(true)
        session.offer(ShortArray(1600))
        session.offer(ShortArray(1600))
        session.setPaused(false)
        session.offer(ShortArray(1600))
        assertEquals(3200L, session.acceptedSamples())
        assertEquals(2, session.pendingChunks())
    }

    @Test
    fun stopTrue_publishesNativeFinalOnce_cancelDiscards() {
        val dir = Files.createTempDirectory("asr-live").toFile()
        val backend = FakeBackend()
        val session = session(backend, dir, mutableListOf())
        session.offer(ShortArray(1600))
        val first = session.stopAndFinish()
        val second = session.stopAndFinish()
        assertEquals("ola mundo final", first.text)
        assertEquals(first.text, second.text)
        assertEquals(1, backend.finishCalls)

        val backend2 = FakeBackend()
        val session2 = session(backend2, dir, mutableListOf())
        session2.offer(ShortArray(1600))
        val cancelled = session2.cancelAndDiscard()
        assertEquals(TranscriptionOutcome.Status.CANCELLED, cancelled.status)
        assertTrue(cancelled.text.isEmpty())
        assertEquals(0, backend2.finishCalls)
        assertTrue(backend2.closed)
        assertFalse(session2.offer(ShortArray(1600)))
    }
}
