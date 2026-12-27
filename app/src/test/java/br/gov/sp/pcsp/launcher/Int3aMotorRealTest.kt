package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveThermalReading
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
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
 * INT-3A §2 — medição REAL no PC das variantes B e C do "Streaming emulado"
 * no `whisper.cpp` (`ggml-base.bin`, 4 threads, contexto completo, Silero real
 * pela sonda `vad_probe.exe` que replica `filter_with_silero_vad`).
 *
 * Fora da suíte padrão: só roda com `INT3A_MOTOR_REAL=1`.
 * Env: `INT3A_VARIANT=B|C`, `INT3A_FIXTURE=<pcm>`, `INT3A_RUN=<rótulo>`,
 * `INT3A_SAIDA=<pasta>`. Sem áudio na saída: só tempos, contagens e texto final.
 */
class Int3aMotorRealTest {
    @get:Rule val temp = TemporaryFolder()

    /**
     * Lê a configuração da execução de `INT3A_ATUAL` (arquivo `key=value`) ou
     * das variáveis de ambiente. O daemon do Gradle mantém o ambiente do
     * início, então o arquivo é a forma determinística de trocar variante/
     * fixture/rótulo entre execuções.
     */
    private fun cfg(key: String, def: String? = null): String? {
        System.getenv(key)?.let { return it }
        // INT-7 §3 — o arquivo só é lido quando INT3A_ATUAL o aponta de
        // propósito; o caminho legado em E: não liga mais o motor real.
        val caminho = System.getenv("INT3A_ATUAL")?.takeIf { it.isNotBlank() } ?: return def
        val f = File(caminho)
        if (f.isFile) {
            val p = java.util.Properties()
            f.inputStream().use { p.load(it) }
            p.getProperty(key)?.let { return it }
        }
        return def
    }

    private class Cli(val saida: File, val cfg: (String, String?) -> String?) : WhisperSessionController.NativeGateway {
        @Volatile var proc: Process? = null
        @Volatile var cancelado = false
        @Volatile var st = "ok"
        val passes = CopyOnWriteArrayList<String>()
        val cli = cfg("INT3A_WHISPER_CLI", null)
            ?: "E:/SIG-whisper-testes/asw5e/whisper-build/bin/whisper-cli.exe"
        private val ggml = cfg("INT3A_GGML", null)
            ?: "E:/SIG-whisper-testes/models/ggml-base.bin"

        private fun ms(s: String): Long {
            val (h, m, r) = s.split(":")
            val (a, b) = r.split(".")
            return (h.toLong() * 3600 + m.toLong() * 60 + a.toLong()) * 1000 + b.toLong()
        }

        private fun roda(wav: String, beam: Int, best: Int, cb: WhisperNative.Callback): String {
            val n = (File(wav).length() - 44) / 2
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

    private fun probeGate(dir: File, cfg: (String, String?) -> String?): br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadGate {
        val probe = cfg("INT3A_VAD_PROBE", null)
            ?: "E:/SIG-whisper-testes/INT3A/ferramentas/vad_probe.exe"
        val silero = cfg("INT3A_SILERO", null)
            ?: "E:/SIG-whisper-testes/ASW4-PORTE/arvore/native-dependencies/silero/ggml-silero-v6.2.0.bin"
        return br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadGate(
            modelPath = { silero },
            filterVad = { inputWav, _outputWav, modelPath, _mode, level ->
                val pb = ProcessBuilder(probe, inputWav, modelPath, level.toString())
                pb.environment()["PATH"] =
                    "C:\\msys64\\usr\\bin;E:\\SIG-whisper-testes\\asw5e\\whisper-build\\bin;" +
                        System.getenv("PATH")
                pb.redirectError(File(dir, "vad-err.txt"))
                val p = pb.start()
                val out = p.inputStream.readBytes().toString(Charsets.UTF_8).trim()
                if (!p.waitFor(120, TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                    "ERRO|vad_probe timeout"
                } else if (out.isEmpty()) {
                    "ERRO|vad_probe sem resposta (rc=${p.exitValue()})"
                } else {
                    out.lineSequence().firstOrNull { it.startsWith("OK|") || it.startsWith("ERRO|") } ?: out
                }
            },
            tempDir = File(dir, "vad-gate").also { it.mkdirs() },
        )
    }

    private fun intField(fields: String, key: String): String {
        val m = Regex("\"$key\":(-?\\d+)").find(fields) ?: return "-"
        return m.groupValues[1]
    }

    @Test(timeout = 1_800_000)
    fun sessaoEmuladaReal() {
        val cfg = ::cfg
        // INT-7 §3 — só roda com variável de ambiente definida de propósito
        // (INT3A_ATUAL explícito ou INT3A_MOTOR_REAL=1); arquivo solto em E:
        // ou properties sem a variável não ligam o motor real.
        val ligadoPorAmbiente =
            !System.getenv("INT3A_ATUAL").isNullOrBlank() || System.getenv("INT3A_MOTOR_REAL") == "1"
        assumeTrue(
            "teste de motor real fora da suíte padrão: defina INT3A_ATUAL ou INT3A_MOTOR_REAL=1",
            ligadoPorAmbiente,
        )
        val variant = cfg("INT3A_VARIANT", null) ?: "B"
        require(variant == "B" || variant == "C" || variant == "D" || variant == "E") {
            "INT3A_VARIANT deve ser B, C, D ou E: $variant"
        }
        val fixture = File(
            cfg("INT3A_FIXTURE", null) ?: "E:/SIG-whisper-testes/ASW5/20261216/fixtures/N1-A.pcm"
        )
        val saida = File(cfg("INT3A_SAIDA", null) ?: temp.root.absolutePath).also { it.mkdirs() }
        val rotulo = cfg("INT3A_RUN", null) ?: "${variant}-${fixture.nameWithoutExtension}"
        // INT-6C §3 — grava também o JSONL estrito por execução para a análise
        // monotônica (o arquivo legado eventos-*.txt continua para comparação).
        val eventLog = WhisperAcceptanceEventLog(File(saida, "eventos-live-$rotulo.jsonl"), rotulo)
        val gw = Cli(saida, cfg)
        val clock = { System.nanoTime() / 1_000_000L }
        val eventos = CopyOnWriteArrayList<Triple<String, Int, String>>()
        val c = WhisperSessionController(gateway = gw, nativePrewarm = {}, logError = { _, _ -> })
        WhisperProductNative.controller = c
        val sched = Executors.newSingleThreadScheduledExecutor()
        val gate = probeGate(saida, cfg)
        val ctlRef = java.util.concurrent.atomic.AtomicReference<WhisperLiveController?>(null)
        var geracaoAberta: Long? = null
        var sessaoViva: WhisperLiveSession? = null
        val sessao = try {
            val modelo = File(temp.root, "m-$rotulo.bin").apply { writeBytes(ByteArray(32) { 1 }) }
            val g = (WhisperProductNative.open(modelo.absolutePath) as WhisperProductNative.Open.Ready).generation
            geracaoAberta = g
            val dir = temp.newFolder("run-$rotulo")
            val s = WhisperLiveSession(
                source = OfferPcmSource(), lease = null, clock = clock, startImmediately = false,
                buildController = { src, hooks ->
                    WhisperLiveController(
                        source = src,
                        liveSettings = LiveJobSettings("pt", "Base", "whisper.cpp", 5, 5, false, false, ""),
                        sessionGeneration = g,
                        tokenReserva = 0L,
                        clockMs = clock,
                        thermal = { LiveThermalReading.unavailable() },
                        routeCost = LiveRouteCost(0L, "NAO_MEDIDO"),
                        profile = LiveCadenceProfile.DEFAULT,
                        previewSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
                        speechGate = gate,
                        workDir = dir,
                        decoder = WhisperCppLiveDecoder(g, "pt", 5, 5, dir, c),
                        previewBlocksMode = true,
                        blockPreviewEnabled = variant != "C",
                        blockPreviewOnlyWhenIdle = variant == "B" || variant == "D" || variant == "E",
                        preemptPreviewOnBlockClose = variant == "D" || variant == "E",
                        blockPreviewAdmissionGuard = variant == "E",
                        event = { name, idx, fields ->
                            eventLog.append(name, idx, fields)
                            if (name == "live_preview_blocks_terminal" ||
                                name == "live_stream_terminal" ||
                                name == "live_stream_pass" ||
                                name == "live_preview_block" ||
                                name == "live_preview_block_conclusao" ||
                                name == "live_stream_refused"
                                || name.startsWith("int6c_")
                            ) {
                                eventos += Triple(name, idx, fields)
                            }
                        },
                        hooks = hooks,
                        preemptNative = { WhisperProductNative.cancel(g) },
                        schedulePreempt = { d, a -> sched.schedule(a, d, TimeUnit.MILLISECONDS) },
                    ).also { ctlRef.set(it) }
                },
            )
            sessaoViva = s
            val tela = CopyOnWriteArrayList<Pair<Long, String>>()
            val fim = CopyOnWriteArrayList<Triple<Long, String, TranscriptionOutcome>>()
            val ini = longArrayOf(0L)
            s.setPreviewSink(object : PreviewSink {
                override fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {
                    val t = display.fullText
                    if (!inConclusion && t.isNotBlank() && t != tela.lastOrNull()?.second) {
                        tela += (clock() - ini[0]) to t
                    }
                }
                override fun onFinalBlock(blockId: Long, text: String, startMs: Long, endMs: Long, terminal: BlockTerminal) {}
                override fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long) {
                    fim += Triple(clock() - ini[0], finalText, outcome)
                }
            })
            s.start()
            val b = fixture.readBytes()
            val pcm = ShortArray(b.size / 2) { i ->
                ((b[2 * i].toInt() and 0xff) or (b[2 * i + 1].toInt() shl 8)).toShort()
            }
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
            val lim = clock() + 300_000L
            while (fim.isEmpty() && clock() < lim) Thread.sleep(10)
            val telaAntes = tela.filter { it.first <= (tParar - ini[0]) }
            val saltos = telaAntes.zipWithNext { x, y -> y.first - x.first }
            val terminalBlocks = eventos.firstOrNull { it.first == "live_preview_blocks_terminal" }?.third
            val terminalLive = eventos.firstOrNull { it.first == "live_stream_terminal" }?.third
            val fimRel = fim.firstOrNull()?.first ?: -1L
            val out = File(saida, "sessao-$rotulo.txt")
            out.writeText(buildString {
                append("## $rotulo variant=$variant fixture=${fixture.name}\n")
                append("primeiro_texto_ms=${tela.firstOrNull()?.first}\n")
                append("atualizacoes=${tela.size}\n")
                append("maior_intervalo_fala_ms=${saltos.maxOrNull()}\n")
                append("parar_chamada_ms=$pararMs\n")
                append("parar_chars=${r.text.length}\n")
                append("parar_status=${r.status} parar_partial=${r.partial} parar_pending=${r.pendingConclusion}\n")
                append("fim_ms=$fimRel\n")
                append("fim_depois_do_parar_ms=${if (fimRel >= 0) fimRel - (tParar - ini[0]) else -1L}\n")
                append("t2=${fim.firstOrNull()?.third?.status}/${fim.firstOrNull()?.third?.partial}\n")
                append("t2_message=${fim.firstOrNull()?.third?.message?.replace('\n', ' ')}\n")
                append("captura_ms=${pcm.size * 1000L / 16_000L}\n")
                append("passadas_total=${gw.passes.size}\n")
                append("passadas=${gw.passes.joinToString(" ")}\n")
                append("fila_max=${terminalBlocks?.let { intField(it, "fila_max") } ?: "-"}\n")
                append("abertos_t1=${terminalBlocks?.let { intField(it, "abertos_t1") } ?: "-"}\n")
                append("turnos_fatiados=${terminalBlocks?.let { intField(it, "turnos_fatiados") } ?: "-"}\n")
                append("blocos=${terminalBlocks?.let { intField(it, "blocos") } ?: "-"}\n")
                append("parciais=${terminalBlocks?.let { intField(it, "parciais") } ?: "-"}\n")
                append("previas_passadas=${terminalBlocks?.let { intField(it, "previas_passadas") } ?: "-"}\n")
                append("previas_aceitas=${terminalBlocks?.let { intField(it, "previa_aceitas") } ?: "-"}\n")
                append("previas_infos=${terminalBlocks?.let { intField(it, "previa_infos") } ?: "-"}\n")
                append("sondas=${terminalBlocks?.let { intField(it, "previa_sondas") } ?: "-"}\n")
                append("intervalo_max_tela_ms=${terminalBlocks?.let { intField(it, "intervalo_max_tela_ms") } ?: "-"}\n")
                append("intervalo_max_tela_com_fala_ms=${terminalBlocks?.let { intField(it, "intervalo_max_tela_com_fala_ms") } ?: "-"}\n")
                append("terminal=${terminalLive?.let { Regex("\"terminal\":\"([^\"]+)\"").find(it)?.groupValues?.get(1) } ?: "-"}\n")
                val pb = ctlRef.get()?.blocks
                if (pb != null) {
                    val gi = runCatching { pb.gateInfos() }.getOrDefault(emptyList())
                    append("porta_avaliacoes=${gi.size} porta_sem_fala=${gi.count { it.outcome == "NoSpeech" }} " +
                        "porta_falhas=${gi.count { it.outcome == "Failure" }}\n")
                    append("porta_ms=${"%.0f".format(java.util.Locale.ROOT, gi.sumOf { it.elapsedS } * 1000.0)}\n")
                    append("sondas_total=${runCatching { pb.previewProbeInfos().size }.getOrDefault(0)}\n")
                }
                append("tela_ms=${telaAntes.joinToString(",") { it.first.toString() }}\n")
                append("PARAR_TXT=${r.text.replace('\n', ' ')}\n")
                append("FINAL_TXT=${fim.firstOrNull()?.second?.replace('\n', ' ').orEmpty()}\n")
            })
            File(saida, "eventos-$rotulo.txt").writeText(
                eventos.filter { it.first == "live_preview_blocks_terminal" || it.first == "live_stream_terminal" }
                    .joinToString("\n") { "${it.first}|${it.second}|${it.third}" }
            )
            eventLog.close()
            s.close()
            s.awaitFinished(30_000L)
            s
        } finally {
            // INT-7 §3 — falha depois de abrir a sessão não deixa geração viva.
            runCatching { sessaoViva?.close() }
            runCatching { sessaoViva?.awaitFinished(30_000L) }
            geracaoAberta?.let { gen ->
                runCatching { WhisperProductNative.release(gen, 10_000L) }
            }
            sched.shutdownNow()
            WhisperProductNative.reset()
            c.shutdown()
        }
        sessao.toString()
    }

}
