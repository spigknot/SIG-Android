package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveInflightReceipt
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveStopReceipt
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PassInput
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateEvaluation
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.Reason
import br.gov.sp.pcsp.launcher.livestream.SegmentTime
import br.gov.sp.pcsp.launcher.livestream.StreamState
import br.gov.sp.pcsp.launcher.livestream.finalize as contractFinalize
import br.gov.sp.pcsp.launcher.livestream.onPass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-3 §2 — contraprovas próprias do motor (itens 1–6), complementando
 * `RevisorInt2cContraprovaTest` (que cobre 1–4). Os testes marcados "RED no
 * base" falham em `34a4f4fcd`.
 */
class Int3MotorTest {
    @get:Rule val temp = TemporaryFolder()

    // ------------------------------------------------------------ item 2

    private class Nativo(
        val decode: Nativo.(Int, Double, WhisperNative.Callback, String) -> Pair<String, String>,
    ) : WhisperSessionController.NativeGateway {
        val pedidos = CopyOnWriteArrayList<String>()
        val cancelamentos = AtomicInteger(0)
        @Volatile var cancelar = CountDownLatch(1)
        @Volatile private var st = "ok"
        private fun roda(wav: String, cb: WhisperNative.Callback, req: String): String {
            pedidos += req
            cancelar = CountDownLatch(1)
            val r = decode(pedidos.size, (File(wav).length() - 44) / 32_000.0, cb, req)
            st = r.second
            return r.first
        }
        override fun loadModel(modelPath: String, backendKind: Int, flashAttention: Boolean) = true
        override fun transcribe(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, callback: WhisperNative.Callback) = roda(wavPath, callback, "")
        override fun cancelTranscription() { cancelamentos.incrementAndGet(); cancelar.countDown() }
        override fun beginSession() = 1L
        override fun releaseModel() {}
        override fun lastTranscribeStatus() = st
        override fun ownershipApiVersion() = 2
        override fun beginSessionOwned() = 1L
        override fun loadModelOwned(modelPath: String, backendKind: Int, flashAttention: Boolean, owner: Long) = true
        override fun releaseModelOwned(owner: Long) = true
        override fun transcribeOwned(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback) = roda(wavPath, callback, "")
        override fun transcribeOwnedReq(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback, request: String) = roda(wavPath, callback, request)
        override fun cancelTranscriptionOwned(owner: Long) { cancelamentos.incrementAndGet(); cancelar.countDown() }
        override fun lastTranscribeStatusOwned(owner: Long) = st
        override fun lastError() = ""
        override fun lastLoadLog() = ""
    }

    private fun abre(gw: Nativo): Pair<WhisperSessionController, Long> {
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        WhisperProductNative.controller = c
        val modelo = temp.newFile().apply { writeBytes(ByteArray(32) { 1 }) }
        return c to (WhisperProductNative.open(modelo.absolutePath) as WhisperProductNative.Open.Ready).generation
    }

    private fun palavras(seg: Double, cb: WhisperNative.Callback): Pair<String, String> {
        val t = (0 until (seg * 2).toInt()).map { "p$it" }
        t.forEachIndexed { i, p -> cb.onSegment(p, i * 500L, i * 500L + 480L) }
        return t.joinToString(" ") to (if (t.isEmpty()) "no_speech" else "ok")
    }

    private fun som(segundos: Int): ByteArray {
        val r = java.util.Random(5L)
        val b = ByteArray(segundos * 32_000)
        var k = 0
        while (k < b.size) {
            val v = r.nextInt(18_001) - 9_000
            b[k++] = v.toByte()
            b[k++] = (v shr 8).toByte()
        }
        return b
    }

    private fun pcm(b: ByteArray): ShortArray =
        ShortArray(b.size / 2) { i -> ((b[2 * i].toInt() and 0xff) or (b[2 * i + 1].toInt() shl 8)).toShort() }

    /**
     * RED no base: a passada 2 fica presa até o Parar. O vigia adaptativo a
     * interrompe no nativo ANTES do Parar, descarta sem avançar e a passada
     * seguinte recobre o mesmo trecho com mais áudio (evento e tela avançam).
     */
    @Test(timeout = 90_000)
    fun item2_passadaPresaEInterrompidaNoNativoAntesDoParar() {
        val gw = Nativo { n, s, cb, _ ->
            if (n == 2) { cancelar.await(80, TimeUnit.SECONDS); "Cancelado: pedido" to "cancelled" }
            else { Thread.sleep(200); palavras(s, cb) }
        }
        val (c, g) = abre(gw)
        val sched = Executors.newSingleThreadScheduledExecutor()
        val clock = { System.nanoTime() / 1_000_000L }
        val dir = temp.newFolder()
        val eventos = CopyOnWriteArrayList<String>()
        val s = WhisperLiveSession(source = OfferPcmSource(), lease = null, clock = clock, startImmediately = false, buildController = { src, hooks ->
            WhisperLiveController(
                source = src,
                liveSettings = LiveJobSettings("pt", "Base", "whisper.cpp", 5, 5, false, false, ""),
                sessionGeneration = g, tokenReserva = 0L, clockMs = clock,
                thermal = { LiveThermalReading.unavailable() },
                routeCost = LiveRouteCost(0L, "NAO_MEDIDO"),
                profile = LiveCadenceProfile.DEFAULT,
                previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                speechGate = null, workDir = dir,
                decoder = WhisperCppLiveDecoder(g, "pt", 5, 5, dir, c),
                previewBlocksMode = false,
                event = { name, _, fields -> eventos += "$name|$fields" },
                hooks = hooks,
                preemptNative = { WhisperProductNative.cancel(g) },
                schedulePreempt = { d, a -> sched.schedule(a, d, TimeUnit.MILLISECONDS) },
            )
        })
        val tela = CopyOnWriteArrayList<Long>()
        val fim = CopyOnWriteArrayList<TranscriptionOutcome>()
        val t0 = clock()
        s.setPreviewSink(object : PreviewSink {
            override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {
                if (display.fullText.isNotBlank()) tela += clock() - t0
            }
            override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
            override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) { fim += outcome }
        })
        s.start()
        val b = som(25)
        val p = pcm(b)
        var o = 0
        while (o < p.size) {
            val e = minOf(o + 1600, p.size)
            s.offer(p.copyOfRange(o, e))
            o = e
            val d = t0 + o / 16L - clock()
            if (d > 0) Thread.sleep(d)
        }
        // Ainda SEM Parar: o vigia já deve ter interrompido a passada presa e
        // uma passada posterior já voltou a produzir atualização de tela.
        val chamadasAntesDoParar = gw.pedidos.size
        val atualizacoesAntesDoParar = tela.size
        val eventosAntesDoParar = eventos.toList()
        s.stop()
        val lim = clock() + 30_000L
        while (fim.isEmpty() && clock() < lim) Thread.sleep(10)
        s.close()
        s.awaitFinished(10_000L)
        sched.shutdownNow()
        c.shutdown()
        println("item2 chamadas=$chamadasAntesDoParar atualizacoes=$atualizacoesAntesDoParar eventos=$eventosAntesDoParar fim=$fim")
        assertTrue("a passada presa não foi interrompida antes do Parar: chamadas=$chamadasAntesDoParar", chamadasAntesDoParar >= 3)
        assertTrue("a tela não voltou a mudar antes do Parar: atualizacoes=$atualizacoesAntesDoParar", atualizacoesAntesDoParar >= 2)
        assertTrue("sem evento de passada preemptada", eventosAntesDoParar.any { it.startsWith("live_stream_pass_preempted|") })
        // A passada seguinte recobre o MESMO trecho com MAIS áudio.
        val idxPreempt = eventosAntesDoParar.indexOfFirst { it.startsWith("live_stream_pass_preempted|") }
        val evPreempt = eventosAntesDoParar[idxPreempt]
        fun campo(ev: String, key: String): Long? =
            Regex("\"$key\":(\\d+)").find(ev)?.groupValues?.get(1)?.toLongOrNull()
        val wsPreempt = campo(evPreempt, "ws")!!
        val wePreempt = campo(evPreempt, "we")!!
        val recobriu = eventosAntesDoParar.drop(idxPreempt + 1).firstOrNull { it.startsWith("live_stream_pass_request|") }
        assertNotNull("sem nova passada depois da preemptada", recobriu)
        assertEquals("a próxima passada não voltou ao mesmo trecho", wsPreempt, campo(recobriu!!, "ws"))
        assertTrue("a próxima passada não cobriu mais áudio (${campo(recobriu, "we")} <= $wePreempt)",
            (campo(recobriu, "we") ?: 0L) > wePreempt)
        assertTrue("a sessão falhou: $fim", fim.firstOrNull()?.status == TranscriptionOutcome.Status.SUCCESS)
        assertTrue("o texto não chegou: ${fim.firstOrNull()?.text}", fim.firstOrNull()?.text?.isNotBlank() == true)
    }

    /** RED no base (teste adaptado): a passada FINAL do Parar nunca é interrompida nem preemptada. */
    @Test(timeout = 60_000)
    fun item2_passadaFinalDepoisDoPararNuncaEInterrompida() {
        val cancelamentos = AtomicInteger(0)
        val chamadas = AtomicInteger(0)
        val dec = object : WhisperLiveDecoder {
            override val windowRoute = "cpp"
            override val blockRoute = "cpp/arquivo"
            override val conclusionRoute = "cpp/arquivo"
            override fun decodeWindow(pcm: ByteArray, wsSample: Long, weSample: Long, cancel: () -> Boolean): LiveChunkResult {
                val n = chamadas.incrementAndGet()
                // Primeira passada: rápida (calibra a EWMA). Passada final do
                // Parar: demora mais que o orçamento normal do tamanho da
                // janela; se o vigia a atingisse, seria cancelada/falharia.
                if (n > 1) Thread.sleep(9_000)
                return LiveChunkResult.Success("texto $n", listOf(LiveSegmentTime("texto $n", 0L, 800L)))
            }
            override fun decodeBlock(pcm: ByteArray, blockIndex: Int, cancel: () -> Boolean) =
                PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "x")
        }
        val sched = Executors.newSingleThreadScheduledExecutor()
        val clock = { System.nanoTime() / 1_000_000L }
        val s = WhisperLiveSession(source = OfferPcmSource(), lease = null, clock = clock, startImmediately = false, t1TimeoutMs = 500L, t2TimeoutMs = 15_000L, buildController = { src, hooks ->
            WhisperLiveController(
                source = src,
                liveSettings = LiveJobSettings("pt", "Base", "whisper.cpp", 5, 5, false, false, ""),
                sessionGeneration = 1L, tokenReserva = 0L, clockMs = clock,
                thermal = { LiveThermalReading.unavailable() },
                routeCost = LiveRouteCost(0L, "NAO_MEDIDO"),
                profile = LiveCadenceProfile.DEFAULT,
                previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                speechGate = null, workDir = temp.newFolder(),
                decoder = dec, previewBlocksMode = false, hooks = hooks,
                preemptNative = { cancelamentos.incrementAndGet() },
                schedulePreempt = { d, a -> sched.schedule(a, d, TimeUnit.MILLISECONDS) },
            )
        })
        val fim = CopyOnWriteArrayList<TranscriptionOutcome>()
        val mostrouPrimeiro = AtomicBoolean(false)
        s.setPreviewSink(object : PreviewSink {
            override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {
                if (display.fullText.isNotBlank()) mostrouPrimeiro.set(true)
            }
            override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
            override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) { fim += outcome }
        })
        s.start()
        s.offer(pcm(som(4)))
        val espera = clock() + 10_000L
        while (!mostrouPrimeiro.get() && clock() < espera) Thread.sleep(10)
        assertTrue("a primeira passada não chegou à tela", mostrouPrimeiro.get())
        s.stop()
        val lim = clock() + 25_000L
        while (fim.isEmpty() && clock() < lim) Thread.sleep(10)
        val cancelAntesDeFechar = cancelamentos.get()
        s.close()
        s.awaitFinished(10_000L)
        sched.shutdownNow()
        println("item2final fim=$fim cancelamentos=$cancelAntesDeFechar chamadas=${chamadas.get()}")
        assertTrue("T2 não chegou", fim.isNotEmpty())
        assertEquals("a passada final foi interrompida/falhou: $fim", TranscriptionOutcome.Status.SUCCESS, fim.first().status)
        assertEquals("a passada final não pode ser cancelada no nativo", 0, cancelAntesDeFechar)
    }

    // ------------------------------------------------------------ item 5

    private class FakeGateway(
        private val onCall: (Int, WhisperNative.Callback) -> String,
    ) : WhisperSessionController.NativeGateway {
        private val seq = AtomicInteger(0)
        private fun roda(cb: WhisperNative.Callback): String = onCall(seq.incrementAndGet(), cb)
        override fun loadModel(modelPath: String, backendKind: Int, flashAttention: Boolean) = true
        override fun transcribe(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, callback: WhisperNative.Callback) = roda(callback)
        override fun cancelTranscription() {}
        override fun beginSession() = 1L
        override fun releaseModel() {}
        override fun lastTranscribeStatus() = "ok"
        override fun ownershipApiVersion() = 2
        override fun beginSessionOwned() = 1L
        override fun loadModelOwned(modelPath: String, backendKind: Int, flashAttention: Boolean, owner: Long) = true
        override fun releaseModelOwned(owner: Long) = true
        override fun transcribeOwned(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback) = roda(callback)
        override fun transcribeOwnedReq(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback, request: String) = roda(callback)
        override fun lastTranscribeStatusOwned(owner: Long) = "ok"
        override fun lastError() = ""
        override fun lastLoadLog() = ""
    }

    private fun wav(name: String, seconds: Int): File {
        val f = File(temp.root, "$name.wav")
        WhisperPcm16Wav.write(f, ByteArray(seconds * 32_000) { ((it * 37) % 5000 - 2500).toByte() })
        return f
    }

    /**
     * RED no base: Silero devolve Failure no trecho refeito, o texto refeito
     * entrava como certo e o resultado saía SUCCESS. Agora sai PARTIAL com o
     * intervalo e o motivo da porta.
     */
    @Test(timeout = 30_000)
    fun item5_falhaDoSileroNoTrechoRefeitoDaParcialComIntervaloEMotivo() {
        val gw = FakeGateway { call, cb ->
            when (call) {
                1 -> { cb.onSegment("a", 10_000, 12_000); "a" }
                else -> { cb.onSegment("refeito", 0, 10_000); "refeito" }
            }
        }
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        val gen = c.beginSession()
        val porta = PreviewBlockSpeechGate { _, _, _ ->
            PreviewBlockGateEvaluation(PreviewBlockGateOutcome.Failure("silero indisponivel"), 0.001)
        }
        val b = CppOfflineBackend(gen, "pt", temp.root, c, speechGate = porta)
        val motor = WhisperOfflineEngine("m", PreviewBlockRoute.WHISPER_CPP, "pt", b)
        try {
            val out = motor.transcribe(wav("falha", 13), { false }, {})
            println("item5 out=$out")
            assertTrue("falha do Silero não pode sair como certo: $out", out.partial)
            assertTrue("parcial sem motivo: ${out.message}", out.message.contains("Silero"))
            assertTrue("motivo sem intervalo: ${out.message}", out.message.contains("ms"))
            assertTrue("texto refeito perdido: '${out.text}'", out.text.contains("refeito"))
        } finally {
            motor.close()
            c.shutdown()
        }
    }

    // ------------------------------------------------------------ item 6

    private fun receiptParcial(): LiveStopReceipt {
        val st = StreamState()
        val words = listOf("um", "dois", "tres", "quatro", "cinco")
        val inp = PassInput(
            generation = 1,
            wsSample = 0L,
            weSample = 16_000L * 16,
            words = words,
            segments = listOf(
                SegmentTime("um dois", 0.0, 4_000.0),
                SegmentTime("tres quatro cinco", 4_000.0, 8_000.0),
            ),
            reason = Reason.STREAMING,
            declaredLevel = "SEGMENT",
            decodeEndSample = 16_000L * 16,
        )
        onPass(st, inp)
        contractFinalize(st)
        return LiveStopReceipt.of(
            st = st,
            clickToTerminalS = 0.0,
            finalPass = null,
            inflight = LiveInflightReceipt.absent(),
            coverageGaps = 0,
        )
    }

    /** RED no base: o parcial do streaming direto não trazia motivo. */
    @Test
    fun item6_parcialDoStreamingDiretoTrazMotivo() {
        val rec = receiptParcial()
        println("item6 receipt terminal=${rec.terminal} forced=${rec.forcedWords} ceiling=${rec.ceilingSeparated}")
        assertEquals(JobTerminalState.PARTIAL, rec.terminal)
        val motivo = WhisperLiveDirectReason.parcial(rec)
        println("item6 motivo='$motivo'")
        assertTrue("motivo vazio: '$motivo'", motivo.isNotBlank())
        assertTrue("motivo genérico sem a causa: '$motivo'", motivo.contains("forçada") || motivo.contains("teto") || motivo.contains("descartada"))
    }

    @Test
    fun item6_sucessoNaoTemMotivoDeParcial() {
        val rec = receiptParcial().copy(terminal = JobTerminalState.SUCCESS)
        val motivo = WhisperLiveDirectReason.parcial(rec)
        assertTrue("SUCCESS não pode ganhar motivo de parcial: '$motivo'", motivo.isBlank())
    }
}
