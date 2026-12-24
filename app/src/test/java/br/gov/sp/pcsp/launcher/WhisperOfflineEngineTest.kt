package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-2B §3 — contrato do motor de arquivos com backend fake: progresso,
 * primeiro texto, acumulado, cancelamento dentro do trecho, falha com/sem
 * texto pronto, replay de capacidade e áudio de 45 min sem perda nem repetição.
 */
class WhisperOfflineEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeBackend(
        val onChunk: (Int, FloatArray, () -> Boolean, (String) -> Unit) -> WhisperOfflineChunk,
    ) : WhisperOfflineBackend {
        override val routeLabel = "fake"
        override val params: Map<String, Any?> = mapOf("rota" to "fake")
        val chunks = AtomicInteger(0)
        val closed = AtomicInteger(0)

        override fun transcribeChunk(
            pcm: FloatArray,
            cancel: () -> Boolean,
            onPartialText: (String) -> Unit,
        ): WhisperOfflineChunk = onChunk(chunks.getAndIncrement(), pcm, cancel, onPartialText)

        override fun close() {
            closed.incrementAndGet()
        }
    }

    private fun wav(name: String, samples: FloatArray): File {
        val file = File(temp.root, "$name.wav")
        WhisperPcm16Wav.write(file, WhisperPcm16Wav.floatsToPcm16(samples))
        return file
    }

    private fun speech(samples: Int): FloatArray = FloatArray(samples) { i ->
        if ((i / 160) % 4 == 3) 100f / 32768f else 6000f / 32768f * (if (i % 2 == 0) 1f else -1f)
    }

    @Test(timeout = 30_000)
    fun `progresso texto acumulado e onFirstText uma vez`() {
        val source = wav("curto", speech(4 * 16_000))
        val first = AtomicInteger(0)
        val partes = java.util.concurrent.CopyOnWriteArrayList<String>()
        val progresso = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val backend = FakeBackend { idx, _, _, partial ->
            if (idx == 0) {
                partial("parcial um")
                WhisperOfflineChunk.Text("parte um", "fake")
            } else {
                partial("parcial dois")
                WhisperOfflineChunk.Text("parte dois", "fake")
            }
        }
        val engine = WhisperOfflineEngine(
            modelId = "m", route = PreviewBlockRoute.ORT_CPU, language = "pt",
            backend = backend, maxChunkSamples = 2 * 16_000,
        )
        val outcome = engine.transcribe(
            source, { false }, { progresso += it },
            { first.incrementAndGet() }, { partes += it },
        )
        engine.close()
        assertEquals(TranscriptionOutcome.Status.SUCCESS, outcome.status)
        assertEquals("parte um parte dois", outcome.text)
        assertEquals("onFirstText deve disparar uma vez", 1, first.get())
        assertEquals("o último acumulado é o texto inteiro", "parte um parte dois", partes.last())
        assertTrue("progresso percentual cresce: $progresso", progresso.first() == 0 && progresso.last() == 100)
        assertTrue("progresso monotônico: $progresso", progresso.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(2, backend.chunks.get())
    }

    @Test(timeout = 30_000)
    fun `cancel atendido dentro do trecho em andamento`() {
        val source = wav("cancel", speech(2 * 16_000))
        val cancelFlag = AtomicBoolean(false)
        val backend = FakeBackend { _, _, cancel, partial ->
            partial("texto parcial")
            if (cancel()) WhisperOfflineChunk.Cancelled("cancelado no decode")
            else WhisperOfflineChunk.Text("não deveria concluir", "fake")
        }
        val engine = WhisperOfflineEngine(
            modelId = "m", route = PreviewBlockRoute.ORT_CPU, language = "pt",
            backend = backend, maxChunkSamples = 2 * 16_000,
        )
        val outcome = engine.transcribe(
            source, { cancelFlag.get() }, {},
            {}, { cancelFlag.set(true) },
        )
        engine.close()
        assertEquals(TranscriptionOutcome.Status.CANCELLED, outcome.status)
    }

    @Test(timeout = 30_000)
    fun `falha da NPU com texto pronto devolve parcial com motivo`() {
        val source = wav("htp-parcial", speech(4 * 16_000))
        val backend = FakeBackend { idx, _, _, _ ->
            if (idx == 0) WhisperOfflineChunk.Text("texto pronto", "htp")
            else WhisperOfflineChunk.Failure("npu caiu", "npu", origemHtp = true)
        }
        val engine = WhisperOfflineEngine(
            modelId = "m", route = PreviewBlockRoute.ORT_NPU, language = "pt",
            backend = backend, maxChunkSamples = 2 * 16_000,
        )
        val outcome = engine.transcribe(source, { false }, {})
        engine.close()
        assertEquals(TranscriptionOutcome.Status.SUCCESS, outcome.status)
        assertTrue("texto pronto precisa voltar", outcome.partial)
        assertEquals("texto pronto", outcome.text)
        assertTrue("motivo no resultado: ${outcome.message}", outcome.message.contains("npu caiu"))
    }

    @Test(timeout = 30_000)
    fun `falha da NPU sem texto pronto eh falha com motivo`() {
        val source = wav("htp-falha", speech(16_000))
        val backend = FakeBackend { _, _, _, _ ->
            WhisperOfflineChunk.Failure("npu caiu sem texto", "npu", origemHtp = true)
        }
        val engine = WhisperOfflineEngine(
            modelId = "m", route = PreviewBlockRoute.ORT_NPU, language = "pt",
            backend = backend,
        )
        val outcome = engine.transcribe(source, { false }, {})
        engine.close()
        assertEquals(TranscriptionOutcome.Status.FAILURE, outcome.status)
        assertEquals("npu", outcome.phase)
        assertTrue(outcome.message.contains("npu caiu sem texto"))
    }

    @Test(timeout = 30_000)
    fun `replay de capacidade aparece no resultado`() {
        val source = wav("capacidade", speech(16_000))
        val backend = FakeBackend { _, _, _, _ ->
            WhisperOfflineChunk.Text("texto", "cpu", replay = "limite: posicao 199")
        }
        val engine = WhisperOfflineEngine(
            modelId = "m", route = PreviewBlockRoute.ORT_NPU, language = "pt",
            backend = backend,
        )
        val outcome = engine.transcribe(source, { false }, {})
        engine.close()
        assertEquals(TranscriptionOutcome.Status.SUCCESS, outcome.status)
        assertTrue(
            "resultado deve dizer trecho e motivo: ${outcome.message}",
            outcome.message.contains("trecho 1") && outcome.message.contains("limite: posicao 199"),
        )
    }

    @Test(timeout = 15_000)
    fun `motor nao faz reserva propria`() {
        // A tela/runner já ocupa a única vaga; reservar de novo travaria.
        val lease = LocalAsrOperations.reserve()
        try {
            val source = wav("reserva", speech(16_000))
            val backend = FakeBackend { _, _, _, _ -> WhisperOfflineChunk.Text("ok", "fake") }
            val engine = WhisperOfflineEngine(
                modelId = "m", route = PreviewBlockRoute.ORT_CPU, language = "pt",
                backend = backend,
            )
            val outcome = engine.transcribe(source, { false }, {})
            engine.close()
            assertEquals(TranscriptionOutcome.Status.SUCCESS, outcome.status)
        } finally {
            lease.close()
        }
    }

    @Test(timeout = 30_000)
    fun `close repetido fecha o backend uma vez`() {
        val source = wav("close", speech(16_000))
        val backend = FakeBackend { _, _, _, _ -> WhisperOfflineChunk.Text("x", "fake") }
        val engine = WhisperOfflineEngine(
            modelId = "m", route = PreviewBlockRoute.ORT_CPU, language = "pt",
            backend = backend,
        )
        engine.transcribe(source, { false }, {})
        engine.close()
        engine.close()
        assertEquals(1, backend.closed.get())
        val outro = engine.transcribe(source, { false }, {})
        assertTrue(outro.status == TranscriptionOutcome.Status.FAILURE)
    }

    private fun writeHeader(out: FileOutputStream, dataBytes: Int) {
        val h = ByteArray(44)
        fun ascii(off: Int, s: String) { for (i in s.indices) h[off + i] = s[i].code.toByte() }
        fun i32(off: Int, v: Int) {
            h[off] = v.toByte(); h[off + 1] = (v ushr 8).toByte()
            h[off + 2] = (v ushr 16).toByte(); h[off + 3] = (v ushr 24).toByte()
        }
        fun i16(off: Int, v: Int) { h[off] = v.toByte(); h[off + 1] = (v ushr 8).toByte() }
        ascii(0, "RIFF"); i32(4, 36 + dataBytes); ascii(8, "WAVE"); ascii(12, "fmt ")
        i32(16, 16); i16(20, 1); i16(22, 1); i32(24, 16_000); i32(28, 32_000)
        i16(32, 2); i16(34, 16); ascii(36, "data"); i32(40, dataBytes)
        out.write(h)
    }

    @Test(timeout = 180_000)
    fun `audio de 45 min divide no silencio sem perder nem repetir amostra`() {
        val seconds = 45 * 60
        val sampleRate = 16_000
        val total = seconds.toLong() * sampleRate
        val silences = listOf(19 * 60 until 19 * 60 + 1, 38 * 60 until 38 * 60 + 1)
        val file = File(temp.root, "longo-45min.wav")
        FileOutputStream(file).use { writeHeader(it, (total * 2).toInt()) }
        FileOutputStream(file, true).use { out ->
            val sec = ByteArray(sampleRate * 2)
            var g = 0L
            for (s in 0 until seconds) {
                val silent = silences.any { s in it }
                var o = 0
                for (i in 0 until sampleRate) {
                    val v = if (silent) 0 else ((g % 1000) - 500).toInt()
                    sec[o++] = (v and 0xff).toByte()
                    sec[o++] = ((v shr 8) and 0xff).toByte()
                    g++
                }
                out.write(sec)
            }
        }
        var expectedPos = 0L
        var bad = 0
        var chunks = 0
        val backend = object : WhisperOfflineBackend {
            override val routeLabel = "fake"
            override val params: Map<String, Any?> = mapOf("rota" to "fake")
            override fun transcribeChunk(
                pcm: FloatArray, cancel: () -> Boolean, onPartialText: (String) -> Unit,
            ): WhisperOfflineChunk {
                for (i in pcm.indices) {
                    val s = expectedPos / sampleRate
                    val silent = silences.any { s in it }
                    val esperado = if (silent) 0f else (((expectedPos % 1000) - 500) / 32768f)
                    if (kotlin.math.abs(pcm[i] - esperado) > 1e-6f) bad++
                    expectedPos++
                }
                chunks++
                return WhisperOfflineChunk.Text("c$chunks", "fake")
            }
            override fun close() {}
        }
        val engine = WhisperOfflineEngine(
            modelId = "m", route = PreviewBlockRoute.ORT_CPU, language = "pt", backend = backend,
        )
        val progresso = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val outcome = engine.transcribe(file, { false }, { progresso += it })
        engine.close()
        assertEquals(TranscriptionOutcome.Status.SUCCESS, outcome.status)
        assertEquals("amostras recebidas", total, expectedPos)
        assertEquals("nenhuma amostra divergente", 0, bad)
        assertTrue("deve dividir em >= 3 blocos: $chunks", chunks >= 3)
        assertFalse(progresso.isEmpty())
    }
}
