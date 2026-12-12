package br.gov.sp.pcsp.launcher

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 C02: estabilizador + sessao Nemotron com backend roteirizado. */
class NemotronEngineTest {

    @Test
    fun stabilizer_stablePrefixGrowsTailSeparateNeverRetracts() {
        val stabilizer = NemotronWordStabilizer()
        stabilizer.novaParcial("ola mun", 100, 0)
        assertEquals("", stabilizer.stableText())
        assertEquals("ola mun", stabilizer.tailText())
        stabilizer.novaParcial("ola mundo", 200, 0)
        assertEquals("ola", stabilizer.stableText())
        assertEquals("mundo", stabilizer.tailText())
        stabilizer.novaParcial("ola mundo cruel", 300, 0)
        assertEquals("ola mundo", stabilizer.stableText())
        assertEquals("cruel", stabilizer.tailText())
        assertEquals(0, stabilizer.retractions())
    }

    private class FakeBackend(
        private val partials: ArrayDeque<String>,
        private val finalText: String,
        private val flushFails: Boolean = false,
        private val decodeFails: Boolean = false,
        private val decodesScript: ArrayDeque<Int> = ArrayDeque(),
        private val advanceMsScript: ArrayDeque<Long> = ArrayDeque(),
        private val clock: AtomicLong? = null
    ) : NemotronEngine.StreamingBackend {
        var acceptedSamples = 0L
        var finishCalls = 0
        var newStreamCalls = 0
        var closeStreamCalls = 0
        var closeAllCalls = 0
        private var current = ""
        private var lastDecodes = 0

        override fun accept(pcm: FloatArray) {
            acceptedSamples += pcm.size
            if (decodeFails) throw IllegalStateException("decode falhou")
            if (partials.isNotEmpty()) current = partials.removeFirst()
            lastDecodes = decodesScript.removeFirstOrNull() ?: 1
            val advanceMs = advanceMsScript.removeFirstOrNull() ?: 0L
            if (advanceMs != 0L) clock?.addAndGet(advanceMs * 1_000_000L)
        }

        override fun drainDecodeCount(): Int = lastDecodes

        override fun drainPartial(): String = current

        override fun finishNative(): String {
            finishCalls++
            if (flushFails) throw IllegalStateException("flush falhou")
            return finalText
        }

        override fun newStream() {
            newStreamCalls++
            current = ""
        }

        override fun closeStream() {
            closeStreamCalls++
        }

        override fun closeAll() {
            closeAllCalls++
        }
    }

    @Test
    fun session_previewSeparado_finalNativoUmaVez_stopDuploIdempotente() {
        val backend = FakeBackend(ArrayDeque(listOf("ola mun", "ola mundo")), finalText = "ola mundo final")
        var creations = 0
        val previews = mutableListOf<Pair<String, String>>()
        val engine = NemotronEngine(
            backendFactory = { creations++; backend },
            chunkMs = 560,
            threads = 7,
            onPreview = { stable, tail -> previews += stable to tail }
        )
        assertTrue(engine.start().status == TranscriptionOutcome.Status.SUCCESS)
        engine.acceptSamples(ShortArray(1600) { 1000 })
        engine.acceptSamples(ShortArray(1600) { 1000 })
        // Previa estavel/cauda separadas, sem refino sentinela no final.
        assertTrue(previews.isNotEmpty())
        val result = engine.finish()
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertEquals("ola mundo final", result.text)
        assertEquals(1, backend.finishCalls)
        val again = engine.finish()
        assertEquals("ola mundo final", again.text)
        assertEquals(1, backend.finishCalls)
        engine.close()
        engine.close()
        assertEquals(1, backend.closeAllCalls)
        assertEquals(1, creations)
    }

    @Test
    fun remainderOneSample_andChunkMinusOne_acceptedEqualsProcessed() {
        val backend = FakeBackend(ArrayDeque(listOf("oi")), finalText = "oi")
        val engine = NemotronEngine(
            backendFactory = { backend }, chunkMs = 320, threads = 3
        )
        engine.start()
        // 320 ms a 16 kHz = 5120 amostras; entrega chunk-1 + 1 resto.
        engine.acceptSamples(ShortArray(5119) { 500 })
        engine.acceptSamples(ShortArray(1) { 500 })
        val result = engine.finish()
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertEquals(5120L, backend.acceptedSamples)
    }

    @Test
    fun acceptDecodeError_becomesBrokenAndLaterChunksAreNotSentToBackend() {
        val backend = FakeBackend(
            partials = ArrayDeque(listOf("antes da falha")),
            finalText = "nao deve ser usado",
            decodeFails = true
        )
        val engine = NemotronEngine(
            backendFactory = { backend }, chunkMs = 560, threads = 7
        )
        engine.start()
        engine.acceptSamples(ShortArray(1600) { 100 })
        engine.acceptSamples(ShortArray(1600) { 100 })
        assertEquals("somente o primeiro bloco de 1600 amostras", 1600L, backend.acceptedSamples)
        assertEquals(TranscriptionOutcome.Status.FAILURE, engine.terminalFailure()?.status)
        assertEquals(TranscriptionOutcome.Status.FAILURE, engine.finish().status)
    }

    @Test
    fun flushError_isFailureNotOldPreviewText() {
        val backend = FakeBackend(ArrayDeque(listOf("texto parcial antigo")), finalText = "", flushFails = true)
        val engine = NemotronEngine(
            backendFactory = { backend }, chunkMs = 560, threads = 7
        )
        engine.start()
        engine.acceptSamples(ShortArray(1600) { 100 })
        val result = engine.finish()
        assertEquals(TranscriptionOutcome.Status.FAILURE, result.status)
        assertFalse(result.text.contains("antigo"))
    }

    @Test
    fun silence_emptyFinal_isNoSpeech() {
        val backend = FakeBackend(ArrayDeque(listOf("")), finalText = "")
        val engine = NemotronEngine(
            backendFactory = { backend }, chunkMs = 1120, threads = 7
        )
        engine.start()
        engine.acceptSamples(ShortArray(1600) { 0 })
        val result = engine.finish()
        assertEquals(TranscriptionOutcome.Status.NO_SPEECH, result.status)
    }

    @Test
    fun cancelBeforeLoad_andResetRecreatesOnlyStream() {
        val backend = FakeBackend(ArrayDeque(listOf("ola")), finalText = "ola")
        var creations = 0
        val engine = NemotronEngine(
            backendFactory = { creations++; backend }, chunkMs = 560, threads = 7
        )
        engine.cancel()
        val cancelled = engine.finish()
        assertEquals(TranscriptionOutcome.Status.CANCELLED, cancelled.status)

        val engine2 = NemotronEngine(
            backendFactory = { creations++; backend }, chunkMs = 560, threads = 7
        )
        engine2.start()
        engine2.acceptSamples(ShortArray(1600) { 100 })
        engine2.reset()
        assertEquals(1, creations)
        assertEquals(1, backend.newStreamCalls)
        assertEquals("", engine2.stableText())
    }

    @Test
    fun bursts_recordedOnlyWhenDecodeHappened_measuredByInjectedClock() {
        val clock = AtomicLong(0)
        val backend = FakeBackend(
            partials = ArrayDeque(listOf("ola mun", "ola mundo", "ola mundo cruel")),
            finalText = "ola mundo cruel final",
            decodesScript = ArrayDeque(listOf(0, 2, 0, 1)),
            advanceMsScript = ArrayDeque(listOf(5L, 40L, 7L, 500L)),
            clock = clock
        )
        val previews = mutableListOf<Pair<String, String>>()
        val engine = NemotronEngine(
            backendFactory = { backend },
            chunkMs = 560,
            threads = 7,
            onPreview = { stable, tail -> previews += stable to tail },
            clockNanos = { clock.get() }
        )
        engine.start()
        repeat(4) { engine.acceptSamples(ShortArray(1600) { 100 }) }
        // Ticks sem decode (0) nao viram rajada nem previa; so os ticks 2 e 4 contam.
        assertEquals(listOf(40.0, 500.0), engine.burstsMs())
        assertEquals(2, previews.size)
        // Atraso: proc acumulado 540 ms - audio aceito 6400 amostras (400 ms) = 140 ms.
        assertEquals(140.0, engine.peakDelayMs(), 1e-9)
        engine.close()
    }

    @Test
    fun bursts_clearedOnReset() {
        val clock = AtomicLong(0)
        val backend = FakeBackend(
            partials = ArrayDeque(listOf("ola")),
            finalText = "ola",
            decodesScript = ArrayDeque(listOf(1)),
            advanceMsScript = ArrayDeque(listOf(10L)),
            clock = clock
        )
        val engine = NemotronEngine(
            backendFactory = { backend },
            chunkMs = 560,
            threads = 7,
            clockNanos = { clock.get() }
        )
        engine.start()
        engine.acceptSamples(ShortArray(1600) { 100 })
        assertEquals(listOf(10.0), engine.burstsMs())
        engine.reset()
        assertEquals(emptyList<Double>(), engine.burstsMs())
        assertEquals(0.0, engine.peakDelayMs(), 1e-9)
        engine.close()
    }
}
