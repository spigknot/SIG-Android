package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Sessão ao vivo do produto (streaming direto) com o `whisper.cpp` real do PC, em tempo real.
 * Só roda com REVISOR_MOTOR_REAL=1 e REVISOR_SAIDA=<pasta>. Commit de referência: 34a4f4fcd.
 */
class RevisorInt2cMotorRealTest {
    @get:Rule val temp = TemporaryFolder()

    private class Cli(val reduzido: Boolean, val beamJanela: Int?, val limiteMs: Long) : WhisperSessionController.NativeGateway {
        @Volatile var proc: Process? = null
        @Volatile var cancelado = false
        @Volatile var st = "ok"
        val passes = CopyOnWriteArrayList<String>()
        private val cli = "E:/SIG-whisper-testes/asw5e/whisper-build/bin/whisper-cli.exe"
        private fun ms(s: String): Long { val (h, m, r) = s.split(":"); val (a, b) = r.split("."); return (h.toLong() * 3600 + m.toLong() * 60 + a.toLong()) * 1000 + b.toLong() }
        private fun roda(wav: String, beam: Int, best: Int, cb: WhisperNative.Callback, req: String): String {
            val n = (File(wav).length() - 44) / 2; val janela = req.contains("win=window")
            val ac = if (janela && reduzido) LiveAudioCtxWindow.ctxDeJanela(n, 1500) else 0
            val bs = if (beamJanela != null) beamJanela else beam
            val pb = ProcessBuilder(cli, "-m", (System.getenv("REVISOR_GGML") ?: "E:/SIG-whisper-testes/models/ggml-base.bin"), "-f", wav, "-l", "pt", "-t", "4", "-bs", "$bs", "-bo", "$best", "-ac", "$ac")
            pb.environment()["PATH"] = "C:\\msys64\\usr\\bin;E:\\SIG-whisper-testes\\asw5e\\whisper-build\\bin;" + System.getenv("PATH")
            pb.redirectError(File(System.getenv("REVISOR_SAIDA"), "cli-err.txt")); val t0 = System.nanoTime(); cancelado = false; st = "ok"
            val p = pb.start(); proc = p; var estourou = false
            val vigia = Thread { if (!p.waitFor(limiteMs, TimeUnit.MILLISECONDS)) { estourou = true; p.destroyForcibly() } }.apply { isDaemon = true; start() }
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8); p.waitFor(); proc = null; vigia.interrupt()
            val s = (System.nanoTime() - t0) / 1e9; passes += "%.1fs:%.2f%s".format(java.util.Locale.ROOT, n / 16000.0, s, if (cancelado) "C" else if (estourou) "L" else "")
            if (cancelado) { st = "cancelled"; return "Cancelado: pedido" }
            if (estourou) { st = "error"; return "Erro: limite de tempo da passada" }
            val txt = StringBuilder()
            for (l in out.lines()) { val m = Regex("""^\[([\d:.]+) --> ([\d:.]+)\]\s*(.*)$""").find(l.trim()) ?: continue; val t = m.groupValues[3]; cb.onSegment(t, ms(m.groupValues[1]), ms(m.groupValues[2])); if (txt.isNotEmpty()) txt.append('\n'); txt.append(t) }
            if (txt.isBlank()) st = "no_speech"
            return txt.toString()
        }
        override fun loadModel(modelPath: String, backendKind: Int, flashAttention: Boolean) = true
        override fun transcribe(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, callback: WhisperNative.Callback) = roda(wavPath, beamSize, bestOf, callback, "")
        override fun cancelTranscription() {}
        override fun beginSession() = 1L
        override fun releaseModel() {}
        override fun lastTranscribeStatus() = st
        override fun ownershipApiVersion() = 2
        override fun beginSessionOwned() = 1L
        override fun loadModelOwned(modelPath: String, backendKind: Int, flashAttention: Boolean, owner: Long) = true
        override fun releaseModelOwned(owner: Long) = true
        override fun transcribeOwned(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback) = roda(wavPath, beamSize, bestOf, callback, "")
        override fun transcribeOwnedReq(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback, request: String) = roda(wavPath, beamSize, bestOf, callback, request)
        override fun cancelTranscriptionOwned(owner: Long) { cancelado = true; proc?.destroyForcibly() }
        override fun lastTranscribeStatusOwned(owner: Long) = st
        override fun lastError() = ""
        override fun lastLoadLog() = ""
    }

    private fun sessao(nome: String, gw: Cli) {
        val out = StringBuilder(); val clock = { System.nanoTime() / 1_000_000L }
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> }); WhisperProductNative.controller = c
        val sched = Executors.newSingleThreadScheduledExecutor()
        try {
            val modelo = File(temp.root, "m-$nome.bin").apply { writeBytes(ByteArray(32) { 1 }) }
            val g = (WhisperProductNative.open(modelo.absolutePath) as WhisperProductNative.Open.Ready).generation; val dir = temp.newFolder(nome)
            val s = WhisperLiveSession(source = OfferPcmSource(), lease = null, clock = clock, startImmediately = false, buildController = { src, hooks ->
                WhisperLiveController(source = src, liveSettings = LiveJobSettings("pt", "Base", "whisper.cpp", 5, 5, false, false, ""), sessionGeneration = g, tokenReserva = 0L, clockMs = clock,
                    thermal = { LiveThermalReading.unavailable() }, routeCost = LiveRouteCost(0L, "NAO_MEDIDO"), profile = LiveCadenceProfile.DEFAULT, previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                    speechGate = null, workDir = dir, decoder = WhisperCppLiveDecoder(g, "pt", 5, 5, dir, c), previewBlocksMode = false, hooks = hooks,
                    preemptNative = { WhisperProductNative.cancel(g) }, schedulePreempt = { d, a -> sched.schedule(a, d, TimeUnit.MILLISECONDS) })
            })
            val tela = CopyOnWriteArrayList<Pair<Long, String>>(); val fim = CopyOnWriteArrayList<Triple<Long, String, TranscriptionOutcome>>(); val ini = longArrayOf(0L)
            s.setPreviewSink(object : PreviewSink {
                override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) { val t = display.fullText; if (t.isNotBlank() && t != tela.lastOrNull()?.second) tela += (clock() - ini[0]) to t }
                override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
                override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) { fim += Triple(t2Ms, finalText, outcome) }
            })
            s.start()
            val fixture = System.getenv("REVISOR_FIXTURE")
                ?: "E:/SIG-whisper-testes/ASW5/20261216/fixtures/N1-A.pcm"
            val b = File(fixture).readBytes()
            val pcm = ShortArray(b.size / 2) { i -> ((b[2 * i].toInt() and 0xff) or (b[2 * i + 1].toInt() shl 8)).toShort() }
            ini[0] = clock(); var o = 0
            while (o < pcm.size) { val e = minOf(o + 1600, pcm.size); s.offer(pcm.copyOfRange(o, e)); o = e; val alvo = ini[0] + o / 16L; val d = alvo - clock(); if (d > 0) Thread.sleep(d) }
            val t = clock(); val r = s.stop(); val dur = clock() - t; val lim = clock() + 120_000L; while (fim.isEmpty() && clock() < lim) Thread.sleep(10)
            val saltos = tela.zipWithNext { x, y -> y.first - x.first }
            out.append("## $nome\nprimeiro_texto_ms=${tela.firstOrNull()?.first} atualizacoes=${tela.size} maior_intervalo_ms=${saltos.maxOrNull()} parar_ms=$dur parar_chars=${r.text.length} pendente=${r.pendingConclusion} t2_ms=${fim.firstOrNull()?.first} t2=${fim.firstOrNull()?.third?.status}/${fim.firstOrNull()?.third?.partial} t2_msg=${fim.firstOrNull()?.third?.message?.replace('\n', ' ')}\n")
            out.append("passadas(${gw.passes.size}) janela:segundos = ${gw.passes.joinToString(" ")}\ntela=${tela.take(12).joinToString(" | ") { "${it.first}:${it.second.take(60)}" }}\nPARAR_TXT=${r.text.replace('\n', ' ')}\nFINAL_TXT=${fim.firstOrNull()?.second?.replace('\n', ' ')}\n")
            s.close(); s.awaitFinished(20_000L)
        } finally { sched.shutdownNow(); WhisperProductNative.reset(); c.shutdown() }
        File(System.getenv("REVISOR_SAIDA"), "sessoes.txt").appendText(out.toString() + "\n")
    }

    @Test fun a_comoEsta() { assumeTrue(System.getenv("REVISOR_MOTOR_REAL") == "1"); sessao("A-como-esta", Cli(true, null, 600_000L)) }
    @Test fun b_contextoCompleto() { assumeTrue(System.getenv("REVISOR_MOTOR_REAL") == "1"); sessao("B-contexto-completo", Cli(false, null, 600_000L)) }
    @Test fun c_contextoCompletoBusca1() { assumeTrue(System.getenv("REVISOR_MOTOR_REAL") == "1"); sessao("C-contexto-completo-busca-1", Cli(false, 1, 600_000L)) }
    @Test fun d_contextoCompletoComLimite() { assumeTrue(System.getenv("REVISOR_MOTOR_REAL") == "1"); sessao("D-contexto-completo-limite-6s", Cli(false, null, 6_000L)) }
}
