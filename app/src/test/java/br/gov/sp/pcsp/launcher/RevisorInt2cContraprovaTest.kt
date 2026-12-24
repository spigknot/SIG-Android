package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateEvaluation
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Contraprovas do revisor sobre a INT-2C (commit 34a4f4fcd), para a INT-3.
 *
 * RASCUNHO: o revisor ainda não executou estes testes. Confirme o vermelho antes de corrigir.
 * Cada teste descreve o comportamento CORRETO e deve falhar nesse commit. Pode ser
 * adaptado ao contrato novo, sem afrouxar a condição.
 * Copie para app/src/test/java/br/gov/sp/pcsp/launcher/.
 */
class RevisorInt2cContraprovaTest {
    @get:Rule val temp = TemporaryFolder()

    @After fun limpa() {
        WhisperProductNative.reset()
        val d = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < d && Thread.getAllStackTraces().keys.any { it.name == "whisper-live-session" && it.isAlive }) Thread.sleep(5)
    }

    /** Nativo simulado: [decode] recebe (nº da chamada, segundos do WAV, callback, pedido) e devolve texto e status. */
    private class Nativo(val decode: Nativo.(Int, Double, WhisperNative.Callback, String) -> Pair<String, String>) : WhisperSessionController.NativeGateway {
        val pedidos = CopyOnWriteArrayList<String>()
        @Volatile var cancelar = CountDownLatch(1)
        @Volatile private var st = "ok"
        private fun roda(wav: String, cb: WhisperNative.Callback, req: String): String { pedidos += req; cancelar = CountDownLatch(1); val r = decode(pedidos.size, (File(wav).length() - 44) / 32_000.0, cb, req); st = r.second; return r.first }
        override fun loadModel(modelPath: String, backendKind: Int, flashAttention: Boolean) = true
        override fun transcribe(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, callback: WhisperNative.Callback) = roda(wavPath, callback, "")
        override fun cancelTranscription() { cancelar.countDown() }
        override fun beginSession() = 1L
        override fun releaseModel() {}
        override fun lastTranscribeStatus() = st
        override fun ownershipApiVersion() = 2
        override fun beginSessionOwned() = 1L
        override fun loadModelOwned(modelPath: String, backendKind: Int, flashAttention: Boolean, owner: Long) = true
        override fun releaseModelOwned(owner: Long) = true
        override fun transcribeOwned(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback) = roda(wavPath, callback, "")
        override fun transcribeOwnedReq(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback, request: String) = roda(wavPath, callback, request)
        override fun cancelTranscriptionOwned(owner: Long) { cancelar.countDown() }
        override fun lastTranscribeStatusOwned(owner: Long) = st
        override fun lastError() = ""
        override fun lastLoadLog() = ""
    }

    private fun abre(gw: Nativo): Pair<WhisperSessionController, Long> {
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> }); WhisperProductNative.controller = c
        val modelo = temp.newFile().apply { writeBytes(ByteArray(32) { 1 }) }
        return c to (WhisperProductNative.open(modelo.absolutePath) as WhisperProductNative.Open.Ready).generation
    }

    private fun som(segundos: Int): ByteArray { val r = java.util.Random(5L); val b = ByteArray(segundos * 32_000); var k = 0; while (k < b.size) { val v = r.nextInt(18_001) - 9_000; b[k++] = v.toByte(); b[k++] = (v shr 8).toByte() }; return b }

    /** Uma palavra a cada 500 ms de áudio. */
    private fun palavras(seg: Double, cb: WhisperNative.Callback): Pair<String, String> { val t = (0 until (seg * 2).toInt()).map { "p$it" }; t.forEachIndexed { i, p -> cb.onSegment(p, i * 500L, i * 500L + 480L) }; return t.joinToString(" ") to (if (t.isEmpty()) "no_speech" else "ok") }

    /** A — no streaming direto, a janela vira texto final: usa o contexto completo (regra R06c). */
    @Test(timeout = 30_000)
    fun a_janelaDoTextoFinalUsaContextoCompleto() {
        val gw = Nativo { _, s, cb, _ -> palavras(s, cb) }; val (c, g) = abre(gw)
        WhisperCppLiveDecoder(g, "pt", 5, 5, temp.root, c).decodeWindow(som(2), 0L, 32_000L) { false }
        println("A pedido=${gw.pedidos}")
        assertFalse("janela com contexto reduzido no texto final", gw.pedidos.single().contains("win=window")); c.shutdown()
    }

    /** B — uma passada presa no nativo não pode segurar a tela até o Parar. */
    @Test(timeout = 90_000)
    fun b_passadaPresaNaoSeguraATela() {
        val gw = Nativo { n, s, cb, _ -> if (n == 2) { cancelar.await(80, TimeUnit.SECONDS); "Cancelado: pedido" to "cancelled" } else { Thread.sleep(200); palavras(s, cb) } }
        val (c, g) = abre(gw); val sched = Executors.newSingleThreadScheduledExecutor(); val clock = { System.nanoTime() / 1_000_000L }; val dir = temp.newFolder()
        val s = WhisperLiveSession(source = OfferPcmSource(), lease = null, clock = clock, startImmediately = false, buildController = { src, hooks ->
            WhisperLiveController(source = src, liveSettings = LiveJobSettings("pt", "Base", "whisper.cpp", 5, 5, false, false, ""), sessionGeneration = g, tokenReserva = 0L, clockMs = clock,
                thermal = { LiveThermalReading.unavailable() }, routeCost = LiveRouteCost(0L, "NAO_MEDIDO"), profile = LiveCadenceProfile.DEFAULT, previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                speechGate = null, workDir = dir, decoder = WhisperCppLiveDecoder(g, "pt", 5, 5, dir, c), previewBlocksMode = false, hooks = hooks,
                preemptNative = { WhisperProductNative.cancel(g) }, schedulePreempt = { d, a -> sched.schedule(a, d, TimeUnit.MILLISECONDS) })
        })
        val tela = CopyOnWriteArrayList<Long>(); val fim = CopyOnWriteArrayList<TranscriptionOutcome>(); val t0 = clock()
        s.setPreviewSink(object : PreviewSink {
            override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) { if (display.fullText.isNotBlank()) tela += clock() - t0 }
            override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
            override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) { fim += outcome }
        })
        s.start(); val b = som(25); val pcm = ShortArray(b.size / 2) { i -> ((b[2 * i].toInt() and 0xff) or (b[2 * i + 1].toInt() shl 8)).toShort() }; var o = 0
        while (o < pcm.size) { s.offer(pcm.copyOfRange(o, o + 1600)); o += 1600; val d = t0 + o / 16L - clock(); if (d > 0) Thread.sleep(d) }
        val antes = tela.firstOrNull(); s.stop(); val lim = clock() + 30_000L; while (fim.isEmpty() && clock() < lim) Thread.sleep(10)
        println("B primeiro_texto_antes_do_parar=$antes ms fim=${fim.firstOrNull()}"); s.close(); s.awaitFinished(10_000L); sched.shutdownNow(); c.shutdown()
        assertTrue("nenhum texto na tela em 25 s de fala", antes != null && antes <= 20_000L)
        assertTrue("a sessão não pode falhar: $fim", fim.firstOrNull()?.status == TranscriptionOutcome.Status.SUCCESS)
    }

    private fun porta(r: PreviewBlockGateOutcome) = object : PreviewBlockSpeechGate { override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long) = PreviewBlockGateEvaluation(r, 0.0) }

    private fun arquivo(gw: Nativo, p: PreviewBlockGateOutcome): TranscriptionOutcome {
        val (c, g) = abre(gw); val wav = temp.newFile("a${System.nanoTime()}.wav"); WhisperPcm16Wav.write(wav, som(45))
        val m = WhisperOfflineEngine("m", PreviewBlockRoute.WHISPER_CPP, "pt", CppOfflineBackend(g, "pt", temp.root, c, speechGate = porta(p)))
        return try { m.transcribe(wav, { false }, {}) } finally { m.close(); c.shutdown() }
    }

    /** C — o áudio inteiro tem fala e o modelo não devolve nada: não pode sair como "sem fala", sem nova tentativa nem aviso. */
    @Test(timeout = 30_000)
    fun c_arquivoComFalaESemTextoNaoViraSemFala() {
        val gw = Nativo { _, _, _, _ -> "" to "no_speech" }; val o = arquivo(gw, PreviewBlockGateOutcome.Speech); println("C chamadas=${gw.pedidos.size} resultado=$o")
        assertTrue("sem nova tentativa", gw.pedidos.size >= 2)
        assertTrue("fala perdida sem aviso: $o", o.status != TranscriptionOutcome.Status.NO_SPEECH || o.message.isNotBlank())
    }

    /** D — "[música]" não preenche uma lacuna que tem fala. */
    @Test(timeout = 30_000)
    fun d_anotacaoDeSomNaoPreencheLacunaComFala() {
        val gw = Nativo { n, _, cb, _ -> if (n == 1) { cb.onSegment("inicio", 0L, 3_000L); cb.onSegment("fim", 40_000L, 43_000L); "inicio\nfim" to "ok" } else "[música]" to "ok" }
        val o = arquivo(gw, PreviewBlockGateOutcome.Speech); println("D resultado=$o")
        assertTrue("37 s de fala viraram [música] e o resultado saiu completo: $o", o.partial)
        assertFalse("anotação de som entrou no texto: ${o.text}", o.text.contains("[música]"))
    }
}
