package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateEvaluation
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-2C §2.5 e §3.2 — lacunas do `whisper.cpp` em arquivos: detecção por
 * tempos dos segmentos, porta de fala, nova tentativa na mesma rota, encaixe
 * em ordem e parcial quando continua vazio.
 */
class Int2cLacunasTest {
    @get:Rule val temp = TemporaryFolder()

    private class Segment(val text: String, val t0: Long, val t1: Long)

    private class FakeGateway(
        private val calls: CopyOnWriteArrayList<String>,
        /** Recebe o índice da chamada (1-based) e o callback; devolve o texto cru. */
        private val onCall: (Int, WhisperNative.Callback) -> String,
    ) : WhisperSessionController.NativeGateway {
        private val seq = AtomicInteger(0)
        private fun roda(cb: WhisperNative.Callback): String = onCall(seq.incrementAndGet(), cb)
        override fun loadModel(modelPath: String, backendKind: Int, flashAttention: Boolean) = true
        override fun transcribe(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, callback: WhisperNative.Callback): String {
            calls += "transcribe:$wavPath"
            return roda(callback)
        }
        override fun cancelTranscription() {}
        override fun beginSession() = 1L
        override fun releaseModel() {}
        override fun lastTranscribeStatus() = "ok"
        override fun ownershipApiVersion() = 2
        override fun beginSessionOwned() = 1L
        override fun loadModelOwned(modelPath: String, backendKind: Int, flashAttention: Boolean, owner: Long) = true
        override fun releaseModelOwned(owner: Long) = true
        override fun transcribeOwned(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback): String {
            calls += "transcribeOwned:$wavPath"
            return roda(callback)
        }
        override fun transcribeOwnedReq(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback, request: String): String {
            calls += "transcribeOwnedReq:$wavPath"
            return roda(callback)
        }
        override fun lastTranscribeStatusOwned(owner: Long) = "ok"
        override fun lastError() = ""
        override fun lastLoadLog() = ""
    }

    private fun wav(name: String, seconds: Int): File {
        val f = File(temp.root, "$name.wav")
        WhisperPcm16Wav.write(f, ByteArray(seconds * 32_000) { ((it * 37) % 5000 - 2500).toByte() })
        return f
    }

    private fun gate(outcome: (ByteArray, Long, Long) -> PreviewBlockGateOutcome): PreviewBlockSpeechGate =
        PreviewBlockSpeechGate { pcm, ws, we ->
            PreviewBlockGateEvaluation(outcome(pcm, ws, we), 0.001)
        }

    private fun backend(
        controller: WhisperSessionController,
        gate: PreviewBlockSpeechGate?,
        calls: CopyOnWriteArrayList<String>,
        cancelLatches: Pair<AtomicBoolean, CountDownLatch>? = null,
        generation: Long = 1L,
    ): CppOfflineBackend {
        val cancelNative: (Long) -> Unit = { cancelLatches?.second?.countDown() }
        return CppOfflineBackend(
            generation = generation,
            language = "pt",
            workDir = temp.root,
            controller = controller,
            speechGate = gate,
            cancelNative = cancelNative,
        )
    }

    private fun segments(vararg s: Segment): (Int, WhisperNative.Callback) -> String {
        return { call, cb ->
            if (call == 1) {
                for (x in s) cb.onSegment(x.text, x.t0, x.t1)
                s.joinToString("\n") { it.text }
            } else ""
        }
    }

    @Test(timeout = 60_000)
    fun lacunasNoComecoMeioEFimSaoRefeitasEReinseridasNaOrdem() {
        val calls = CopyOnWriteArrayList<String>()
        val gw = FakeGateway(calls) { call, cb ->
            when (call) {
                1 -> { cb.onSegment("meio", 5_000, 7_000); cb.onSegment("fim", 30_000, 32_000); "meio\nfim" }
                2 -> { cb.onSegment("comeco", 0, 5_000); "comeco" }
                3 -> { cb.onSegment("lacuna", 7_000, 30_000); "lacuna" }
                4 -> { cb.onSegment("final", 32_000, 45_000); "final" }
                else -> ""
            }
        }
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        val gen = c.beginSession()
        val gate = gate { _, _, _ -> PreviewBlockGateOutcome.Speech }
        val wav = wav("lacunas", 45)
        val b = backend(c, gate, calls, generation = gen)
        val engine = WhisperOfflineEngine("m", PreviewBlockRoute.WHISPER_CPP, "pt", b)
        try {
            val out = engine.transcribe(wav, { false }, {})
            assertEquals(TranscriptionOutcome.Status.SUCCESS, out.status)
            assertFalse("refeito com sucesso não é parcial: ${out.message}", out.partial)
            assertEquals("três lacunas refeitas -> 4 chamadas", 4, calls.size)
            val t = out.text
            val iComeco = t.indexOf("comeco")
            val iMeio = t.indexOf("meio")
            val iLacuna = t.indexOf("lacuna")
            val iFim = t.indexOf("fim")
            val iFinal = t.indexOf("final")
            assertTrue("ordem começo/meio/lacuna/fim/final em '$t'", iComeco == 0 && iMeio > iComeco && iLacuna > iMeio && iFim > iLacuna && iFinal > iFim)
            val rep = engine.lastReport
            assertTrue("relatório guarda os segmentos: ${rep?.segments}", rep?.segments?.size == 2)
            assertTrue("relatório guarda as lacunas: ${rep?.gaps}", rep?.gaps?.size == 3)
            assertEquals("as 3 refeitas", 3, rep?.redone?.size)
        } finally {
            engine.close(); c.shutdown()
        }
    }

    @Test(timeout = 60_000)
    fun pausaVerdadeiraSemFalaNaoERefeita() {
        val calls = CopyOnWriteArrayList<String>()
        val gw = FakeGateway(calls) { call, cb ->
            if (call == 1) {
                cb.onSegment("a", 0, 2_000); cb.onSegment("b", 12_000, 14_000); "a\nb"
            } else ""
        }
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        val gen = c.beginSession()
        val gate = gate { _, _, _ -> PreviewBlockGateOutcome.NoSpeech }
        val wav = wav("pausa", 30)
        val b = backend(c, gate, calls, generation = gen)
        val engine = WhisperOfflineEngine("m", PreviewBlockRoute.WHISPER_CPP, "pt", b)
        try {
            val out = engine.transcribe(wav, { false }, {})
            assertEquals(TranscriptionOutcome.Status.SUCCESS, out.status)
            assertFalse("silêncio real não marca parcial", out.partial)
            assertEquals("não pode refazer pausa sem fala", 1, calls.size)
            assertEquals("a\nb", out.text)
            val rep = engine.lastReport!!
            assertTrue("lacunas registradas: ${rep.gaps}", rep.gaps.isNotEmpty())
            assertTrue("nenhuma refeita", rep.redone.isEmpty())
            assertTrue("todas NoSpeech", rep.gaps.all { it.gate == "NoSpeech" && !it.redone })
        } finally {
            engine.close(); c.shutdown()
        }
    }

    @Test(timeout = 60_000)
    fun segmentoLongoComPoucoTextoERefeito() {
        val calls = CopyOnWriteArrayList<String>()
        val gw = FakeGateway(calls) { call, cb ->
            when (call) {
                1 -> { cb.onSegment("uma", 1_000, 10_000); "uma" }
                2 -> { cb.onSegment("uma frase inteira restaurada", 1_000, 10_000); "uma frase inteira restaurada" }
                else -> ""
            }
        }
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        val gen = c.beginSession()
        val gate = gate { _, _, _ -> PreviewBlockGateOutcome.Speech }
        val wav = wav("longo", 11)
        val b = backend(c, gate, calls, generation = gen)
        val engine = WhisperOfflineEngine("m", PreviewBlockRoute.WHISPER_CPP, "pt", b)
        try {
            val out = engine.transcribe(wav, { false }, {})
            assertEquals(TranscriptionOutcome.Status.SUCCESS, out.status)
            assertEquals("segmento de 9 s com 1 palavra refeito", 2, calls.size)
            assertTrue("texto refeito substitui o segmento: '${out.text}'", out.text.contains("uma frase inteira restaurada"))
            assertFalse("refeito não é parcial: ${out.message}", out.partial)
            val rep = engine.lastReport!!
            assertTrue("relatório registra segmento longo: ${rep.redone}", rep.redone.isNotEmpty())
            assertTrue("motivo segmento no relatório: ${rep.gaps}", rep.gaps.any { it.kind == "segmento_longo" && it.gate == "Speech" })
        } finally {
            engine.close(); c.shutdown()
        }
    }

    @Test(timeout = 60_000)
    fun cancelamentoDuranteANovaTentativa() {
        val calls = CopyOnWriteArrayList<String>()
        val cancel = AtomicBoolean(false)
        val cancelNative = CountDownLatch(1)
        val entrouRedo = CountDownLatch(1)
        val gw = FakeGateway(calls) { call, cb ->
            if (call == 1) {
                cb.onSegment("a", 10_000, 12_000); cb.onSegment("b", 30_000, 32_000); "a\nb"
            } else {
                entrouRedo.countDown()
                try {
                    cancelNative.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                "nao pode"
            }
        }
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        val gen = c.beginSession()
        val gate = gate { _, _, _ -> PreviewBlockGateOutcome.Speech }
        val wav = wav("cancel", 40)
        val b = backend(c, gate, calls, cancel to cancelNative, generation = gen)
        val engine = WhisperOfflineEngine("m", PreviewBlockRoute.WHISPER_CPP, "pt", b)
        val cancela = Thread {
            try {
                entrouRedo.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            cancel.set(true)
        }.also { it.isDaemon = true; it.start() }
        try {
            val out = engine.transcribe(wav, { cancel.get() }, {})
            cancela.join(2_000)
            assertEquals(TranscriptionOutcome.Status.CANCELLED, out.status)
            assertEquals("cancelou na nova tentativa", 2, calls.size)
            assertTrue("cancelamento chegou ao nativo", cancelNative.count == 0L)
        } finally {
            engine.close(); c.shutdown()
        }
    }

    @Test(timeout = 60_000)
    fun trechoRefeitoContinuaVazioDaParcialComIntervalo() {
        val calls = CopyOnWriteArrayList<String>()
        val gw = FakeGateway(calls) { call, cb ->
            when (call) {
                1 -> { cb.onSegment("a", 10_000, 12_000); "a" }
                else -> ""
            }
        }
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        val gen = c.beginSession()
        val gate = gate { _, _, _ -> PreviewBlockGateOutcome.Speech }
        val wav = wav("vazio", 13)
        val b = backend(c, gate, calls, generation = gen)
        val engine = WhisperOfflineEngine("m", PreviewBlockRoute.WHISPER_CPP, "pt", b)
        try {
            val out = engine.transcribe(wav, { false }, {})
            assertTrue("continua vazio -> parcial: $out", out.partial || out.status == TranscriptionOutcome.Status.NO_SPEECH)
            assertTrue("mensagem cita intervalo e motivo: '${out.message}'",
                out.message.isNotBlank() && (out.message.contains("sem texto") || out.message.contains("vazio")))
            assertTrue("refez uma vez: ${calls.size}", calls.size == 2)
            val rep = engine.lastReport!!
            assertTrue("relatório marca ainda vazio: ${rep.gaps}", rep.gaps.any { it.stillEmpty })
        } finally {
            engine.close(); c.shutdown()
        }
    }
}
