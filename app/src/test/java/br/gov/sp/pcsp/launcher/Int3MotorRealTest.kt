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
 * INT-3 §2 — motor REAL no PC (`whisper.cpp` + `ggml-base.bin`), sob comando e
 * FORA da suíte padrão (`INT3_MOTOR_REAL=1`). Roda a sessão ao vivo do produto
 * em tempo real sobre a fixture e grava as medidas da tabela do prompt.
 *
 * Uso: `INT3_MOTOR_REAL=1 INT3_FIXTURE=<pcm> INT3_SAIDA=<pasta> INT3_RUN=<rótulo>`.
 * Sem áudio na saída: só tempos, contagens e o texto final.
 */
class Int3MotorRealTest {
    @get:Rule val temp = TemporaryFolder()

    private class Cli(val saida: File) : WhisperSessionController.NativeGateway {
        @Volatile var proc: Process? = null
        @Volatile var cancelado = false
        @Volatile var st = "ok"
        val passes = CopyOnWriteArrayList<String>()
        val cli = System.getenv("INT3_WHISPER_CLI")
            ?: "E:/SIG-whisper-testes/asw5e/whisper-build/bin/whisper-cli.exe"
        private val ggml = System.getenv("INT3_GGML")
            ?: "E:/SIG-whisper-testes/models/ggml-base.bin"

        private fun ms(s: String): Long {
            val (h, m, r) = s.split(":")
            val (a, b) = r.split(".")
            return (h.toLong() * 3600 + m.toLong() * 60 + a.toLong()) * 1000 + b.toLong()
        }

        private fun roda(wav: String, beam: Int, best: Int, cb: WhisperNative.Callback): String {
            val n = (File(wav).length() - 44) / 2
            // Produto corrigido (INT-3 §2.1): contexto COMPLETO (-ac 0), sem
            // win=window em nenhuma janela que vire texto final.
            val pb = ProcessBuilder(
                cli, "-m", ggml, "-f", wav, "-l", "pt", "-t", "4",
                "-bs", "$beam", "-bo", "$best", "-ac", "0",
            )
            pb.environment()["PATH"] =
                "C:\\msys64\\usr\\bin;E:\\SIG-whisper-testes\\asw5e\\whisper-build\\bin;" +
                    System.getenv("PATH")
            pb.redirectError(File(saida, "cli-err.txt"))
            val t0 = System.nanoTime()
            cancelado = false
            st = "ok"
            val p = pb.start()
            proc = p
            var estourou = false
            val vigia = Thread {
                if (!p.waitFor(240_000L, TimeUnit.MILLISECONDS)) {
                    estourou = true
                    p.destroyForcibly()
                }
            }.apply { isDaemon = true; start() }
            val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
            p.waitFor()
            proc = null
            vigia.interrupt()
            val s = (System.nanoTime() - t0) / 1e9
            passes += "%.1fs:%.2f%s".format(
                java.util.Locale.ROOT, n / 16000.0, s,
                if (cancelado) "C" else if (estourou) "L" else "",
            )
            if (cancelado) { st = "cancelled"; return "Cancelado: pedido" }
            if (estourou) { st = "error"; return "Erro: limite de tempo da passada" }
            val txt = StringBuilder()
            for (l in out.lines()) {
                val m = Regex("""^\[([\d:.]+) --> ([\d:.]+)\]\s*(.*)$""").find(l.trim()) ?: continue
                val t = m.groupValues[3]
                cb.onSegment(t, ms(m.groupValues[1]), ms(m.groupValues[2]))
                if (txt.isNotEmpty()) txt.append('\n')
                txt.append(t)
            }
            if (txt.isBlank()) st = "no_speech"
            return txt.toString()
        }

        override fun loadModel(modelPath: String, backendKind: Int, flashAttention: Boolean) = true
        override fun transcribe(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, callback: WhisperNative.Callback) =
            roda(wavPath, beamSize, bestOf, callback)

        override fun cancelTranscription() {
            cancelado = true
            proc?.destroyForcibly()
        }

        override fun beginSession() = 1L
        override fun releaseModel() {}
        override fun lastTranscribeStatus() = st
        override fun ownershipApiVersion() = 2
        override fun beginSessionOwned() = 1L
        override fun loadModelOwned(modelPath: String, backendKind: Int, flashAttention: Boolean, owner: Long) = true
        override fun releaseModelOwned(owner: Long) = true
        override fun transcribeOwned(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback) =
            roda(wavPath, beamSize, bestOf, callback)

        override fun transcribeOwnedReq(wavPath: String, language: String, beamSize: Int, bestOf: Int, wordTimestamps: Boolean, vadFilter: Boolean, vadModelPath: String, owner: Long, callback: WhisperNative.Callback, request: String) =
            roda(wavPath, beamSize, bestOf, callback)

        override fun cancelTranscriptionOwned(owner: Long) {
            cancelado = true
            proc?.destroyForcibly()
        }

        override fun lastTranscribeStatusOwned(owner: Long) = st
        override fun lastError() = ""
        override fun lastLoadLog() = ""
    }

    @Test(timeout = 900_000)
    fun sessaoProdutoReal() {
        assumeTrue("teste de motor real fora da suíte padrão", System.getenv("INT3_MOTOR_REAL") == "1")
        val fixture = File(
            System.getenv("INT3_FIXTURE") ?: "E:/SIG-whisper-testes/ASW5/20261216/fixtures/N1-A.pcm"
        )
        val saida = File(System.getenv("INT3_SAIDA") ?: temp.root.absolutePath).also { it.mkdirs() }
        val rotulo = System.getenv("INT3_RUN") ?: fixture.nameWithoutExtension
        val gw = Cli(saida)
        val clock = { System.nanoTime() / 1_000_000L }
        val eventos = CopyOnWriteArrayList<String>()
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        WhisperProductNative.controller = c
        val sched = Executors.newSingleThreadScheduledExecutor()
        val sessao = try {
            val modelo = File(temp.root, "m-$rotulo.bin").apply { writeBytes(ByteArray(32) { 1 }) }
            val g = (WhisperProductNative.open(modelo.absolutePath) as WhisperProductNative.Open.Ready).generation
            val dir = temp.newFolder(rotulo)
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
            val tela = CopyOnWriteArrayList<Pair<Long, Int>>()
            val fim = CopyOnWriteArrayList<Triple<Long, String, TranscriptionOutcome>>()
            val ini = longArrayOf(0L)
            s.setPreviewSink(object : PreviewSink {
                override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {
                    val t = display.fullText
                    if (t.isNotBlank() && (tela.isEmpty() || tela.last().second != t.length)) {
                        tela += (clock() - ini[0]) to t.length
                    }
                }
                override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
                override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
                    fim += Triple(clock() - ini[0], finalText, outcome)
                }
            })
            s.start()
            val b = fixture.readBytes()
            val pcm = ShortArray(b.size / 2) { i -> ((b[2 * i].toInt() and 0xff) or (b[2 * i + 1].toInt() shl 8)).toShort() }
            ini[0] = clock()
            var o = 0
            while (o < pcm.size) {
                val e = minOf(o + 1600, pcm.size)
                s.offer(pcm.copyOfRange(o, e))
                o = e
                val alvo = ini[0] + o / 16L
                val d = alvo - clock()
                if (d > 0) Thread.sleep(d)
            }
            val tParar = clock()
            val r = s.stop()
            val pararMs = clock() - tParar
            val lim = clock() + 120_000L
            while (fim.isEmpty() && clock() < lim) Thread.sleep(10)
            val saltos = tela.zipWithNext { x, y -> y.first - x.first }
            val telaAntesDoParar = tela.filter { it.first <= tParar - ini[0] }
            val saltosAntes = telaAntesDoParar.zipWithNext { x, y -> y.first - x.first }
            val out = File(saida, "sessao-$rotulo.txt")
            out.writeText(buildString {
                append("## $rotulo\n")
                append("primeiro_texto_ms=${tela.firstOrNull()?.first}\n")
                append("atualizacoes=${tela.size}\n")
                append("maior_intervalo_ms=${saltos.maxOrNull()}\n")
                append("maior_intervalo_antes_do_parar_ms=${saltosAntes.maxOrNull()}\n")
                append("parar_chamada_ms=$pararMs\n")
                append("parar_status=${r.status} parar_partial=${r.partial} parar_pending=${r.pendingConclusion}\n")
                append("parar_message=${r.message.replace('\n', ' ')}\n")
                append("parar_chars=${r.text.length}\n")
                append("fim_ms=${fim.firstOrNull()?.first}\n")
                append("fim_depois_do_parar_ms=${fim.firstOrNull()?.first?.minus(tParar - ini[0])}\n")
                append("t2=${fim.firstOrNull()?.third?.status}/${fim.firstOrNull()?.third?.partial}\n")
                append("t2_message=${fim.firstOrNull()?.third?.message?.replace('\n', ' ')}\n")
                append("captura_ms=${pcm.size * 1000L / 16_000L}\n")
                append("passadas(${gw.passes.size}) janela:segundos = ${gw.passes.joinToString(" ")}\n")
                append("eventos_preemptados=${eventos.count { it.startsWith("live_stream_pass_preempted|") }}\n")
                append("tela_ms=${tela.joinToString(",") { it.first.toString() }}\n")
                append("PARAR_TXT=${r.text.replace('\n', ' ')}\n")
                append("FINAL_TXT=${fim.firstOrNull()?.second?.replace('\n', ' ').orEmpty()}\n")
            })
            File(saida, "eventos-$rotulo.txt").writeText(eventos.joinToString("\n"))
            s.close()
            s.awaitFinished(20_000L)
            s
        } finally {
            sched.shutdownNow()
            WhisperProductNative.reset()
            c.shutdown()
        }
        sessao.toString()
    }
}
