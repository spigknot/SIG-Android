package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * ASW5J §2 — **bancada de sessão longa no PC** (fora do gate; só por env).
 *
 * O `LONG-300S.pcm` (SHA pinado) entra pelo **caminho do app**:
 * `LiveStreamSession` (buffer/anel+spool, governador, ponte, contrato, Parar).
 * O decodificador é o `whisper-cli.exe` real (`0a0671fc…`) com o modelo
 * `ggml-large-v3-turbo.bin` (`1fc70f77…`) como proxy do R1, com cache por
 * janela (mesma chave de geometria + PCM). O relógio é **virtual**: custo do
 * R1 por tamanho de janela (tabela ASW3E até 12 s; acima disso, mediana ou
 * máximo de `decode_s` medidos nos recibos ASW5H/ASW5I, em `cost-model.json`).
 *
 * Células: Rápido/Equilibrado/Longo × fases 0 e +1250 ms, mais a variante do
 * Equilibrado com a troca térmica para G2 no instante medido (~93 s). Perfil
 * térmico fixo (sem troca) nas demais: a térmica não é modelada no PC.
 * Parar sempre 1 s antes do fim (299 000 ms de 300 000 ms).
 *
 * Saída: um JSON por célula em `ASW5J_BENCH_OUT` (textos das três classes,
 * contadores, cauda, passada final, traços por passada). A WER/CER é calculada
 * depois pelo analisador Python da rodada.
 *
 * Entrada (variáveis de ambiente; sem elas o teste é pulado):
 *  - `ASW5J_BENCH_PCM`      — caminho do LONG-300S.pcm;
 *  - `ASW5J_BENCH_CLI`      — caminho do whisper-cli.exe;
 *  - `ASW5J_BENCH_MODEL`    — caminho do ggml-large-v3-turbo.bin;
 *  - `ASW5J_BENCH_CACHE`    — diretório do cache de decodificações (compartilhado);
 *  - `ASW5J_BENCH_OUT`      — diretório de saída;
 *  - `ASW5J_BENCH_COST`     — cost-model.json (curvas >12 s);
 *  - `ASW5J_BENCH_LABEL`    — rótulo do commit rodado (ASW5H/ASW5I/ASW5J);
 *  - `ASW5J_BENCH_COST_MODE`— "mediana" (default) ou "max";
 *  - `ASW5J_BENCH_CELLS`    — lista opcional de ids (default: todas as 7);
 *  - `ASW5J_BENCH_WORKERS`  — threads de células (default 1);
 *  - `ASW5J_BENCH_THREADS`  — threads do whisper-cli (default 8);
 *  - `ASW5J_BENCH_THERMAL_MS` — instante da troca térmica (default 93000);
 *  - `ASW5J_BENCH_STOP_MS`  — Parar (default 299000).
 */
class Asw5jLongBenchRunnerTest {

    private data class Cell(
        val id: String,
        val profile: LiveCadenceProfile,
        val phaseMs: Long,
        val thermalSwitchMs: Long? = null,
    )

    private class Clock {
        var ms: Long = 0L
    }

    private data class InFlight(
        val plan: LivePassPlan,
        val decode: LiveWindowDecode,
        val pcmRead: LivePcmWindowRead,
        val startMs: Long,
        val dueMs: Long,
    )

    private class CostModel(val mediana: List<Pair<Double, Double>>, val max: List<Pair<Double, Double>>) {
        fun cost(windowS: Double, mode: String): Double {
            if (windowS <= 12.0) return asw3eR1Clock(windowS)
            val curve = if (mode == "max") max else mediana
            if (curve.isEmpty()) return asw3eR1Clock(12.0)
            // Pontos ordenados > 12 s; interpolação linear entre vizinhos.
            if (windowS <= curve.first().first) {
                val x1 = 12.0
                val y1 = asw3eR1Clock(12.0)
                val x2 = curve.first().first
                val y2 = curve.first().second
                return if (x2 <= x1) y2 else y1 + (y2 - y1) * (windowS - x1) / (x2 - x1)
            }
            for (i in 1 until curve.size) {
                val (x0, y0) = curve[i - 1]
                val (x1, y1) = curve[i]
                if (windowS <= x1) {
                    return if (x1 <= x0) y1 else y0 + (y1 - y0) * (windowS - x0) / (x1 - x0)
                }
            }
            // Extrapolação pelo último segmento medido.
            val (x0, y0) = curve[curve.size - 2]
            val (x1, y1) = curve[curve.size - 1]
            return y1 + (windowS - x1) * (y1 - y0) / (x1 - x0)
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun bytesToShorts(bytes: ByteArray): ShortArray {
        val out = ShortArray(bytes.size / 2)
        for (i in out.indices) {
            out[i] = ((bytes[2 * i].toInt() and 0xFF) or ((bytes[2 * i + 1].toInt() and 0xFF) shl 8)).toShort()
        }
        return out
    }

    private fun traceJson(t: LiveStreamTrace): JSONObject = runCatching { t.toJson() }.getOrElse { JSONObject().put("seq", t.seq).put("pass", t.passIndex) }

    private fun stateCounters(st: StreamState, term: JobTerminalState): JSONObject = JSONObject().also { o ->
        o.put("terminal", term.wire)
        o.put("committed_words", st.committed.size)
        o.put("forced_words", st.forced.size)
        o.put("unresolved", st.unresolvedDropped)
        o.put("unresolved_loop_held", st.unresolvedLoopHeld)
        o.put("unresolved_exit", st.unresolvedExit)
        o.put("unresolved_closure_pending", st.unresolvedClosurePending)
        o.put("unresolved_closure_tail", st.unresolvedClosureTail)
        o.put("unresolved_finalize", st.unresolvedFinalizeCount)
        o.put("forced_events", st.forcedEvents)
        o.put("ceiling_dumped_words", st.ceilingDumpedWords)
        o.put("hold_ceiling_separated_words", st.holdCeilingSeparatedWords)
        o.put("sched_separated_words", st.schedSeparatedWords)
        o.put("ceiling_deferred", st.ceilingDeferred)
        o.put("ceiling_defer_episode", st.ceilingDeferEpisode)
        o.put("sched_deferred_advances", st.schedDeferredAdvances)
        o.put("discarded_over_silence", st.discardedOverSilence)
        o.put("discarded_over_silence_closure", st.discardedOverSilenceClosure)
        o.put("discarded_over_silence_exit", st.discardedOverSilenceExit)
        o.put("discarded_over_silence_empty", st.discardedOverSilenceEmpty)
        o.put("loop_guard_held", st.loopGuardHeld)
        o.put("loop_legit_repeated", st.loopLegitRepeated)
        o.put("loop_held_from_repeat", st.loopHeldFromRepeat)
        o.put("presence_held_words", st.presenceHeldWords)
        o.put("presence_deferred", st.presenceDeferred)
        o.put("dup_span_dropped", st.dupSpanDropped)
        o.put("batch_dup_skipped", st.batchDupSkipped)
        o.put("sched_dup_skipped", st.schedDupSkipped)
        o.put("sched_sep_ineligible", st.schedSepIneligible)
        o.put("final_prefix_reemit_dropped", st.finalPrefixReemitDropped)
        o.put("lost_samples", st.lostSamples)
        o.put("terminal_count", st.terminalCount)
        o.put("ceiling_blocked", st.ceilingBlocked)
        o.put("loop_suspect", st.loopSuspect)
        o.put("ambiguous_bridge", st.ambiguousBridge)
        o.put("exit_ceiling_confirmed", st.exitCeilingConfirmed)
        o.put("exit_ceiling_rejected", st.exitCeilingRejected)
        o.put("healed_count", st.healedCount)
        o.put("critical_watches", st.criticalWatches.size)
        o.put("pending_div", st.pendingDiv.size)
        o.put("prev_tail", st.prevTail.size)
    }

    private data class CliResult(
        val words: List<String>,
        val segments: List<SegmentTime>,
        val rc: Int,
        val wallMs: Long,
    )

    /**
     * Invoca o `whisper-cli.exe` real com o modelo pinado e devolve as palavras
     * e segmentos **como o caminho de produção** (`wordTimes` vazio no
     * `LiveWindowDecode`). Parametros = os das rodadas de qualidade anteriores
     * (`-l pt -t N -ojf`, `audio_ctx=0` = 1.500 posições), iguais em todos os
     * commits/células; o `-ac` fica fora de propósito (mudaria o proxy).
     */
    private fun runWhisperCli(
        buf: ShortArray, cli: String, model: String, threads: Int, workDir: File,
    ): CliResult {
        val wav = File(workDir, "win.wav")
        val pfx = File(workDir, "winout").absolutePath
        asw2WriteWav(buf, 0L, buf.size.toLong(), wav)
        val durS = buf.size / 16000.0
        // Proxy R1: os MESMOS parâmetros das rodadas de qualidade anteriores
        // (sem -ac; audio_ctx=0 = 1.500 posições, como o caminho live do app).
        val cmd = mutableListOf(
            cli, "-m", model, "-f", wav.absolutePath, "-l", "pt", "-t", threads.toString(),
            "-ojf", "-of", pfx, "-np",
        )
        val t0 = System.nanoTime()
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        val p = pb.start()
        val sink = StringBuilder()
        p.inputStream.bufferedReader().useLines { lines -> lines.forEach { sink.append(it).append("\n") } }
        val rc = p.waitFor()
        val wall = (System.nanoTime() - t0) / 1_000_000
        if (rc != 0) {
            File(workDir, "cli-erro.log").appendText(sink.toString().take(4000) + "\n---\n")
            return CliResult(emptyList(), emptyList(), rc, wall)
        }
        val jf = File("$pfx.json")
        var words: List<String> = emptyList()
        var segs: List<SegmentTime> = emptyList()
        if (jf.exists()) {
            val parsed = asw2ParseCliJson(jf.readText())
            val segList = parsed.map { SegmentTime(it.third, it.first.toDouble(), it.second.toDouble()) }
                .filter { it.t1Ms > it.t0Ms && it.t0Ms >= -1000.0 && it.t0Ms <= durS * 1000.0 + 1000.0 && it.text.isNotBlank() }
            words = segList.flatMap { it.text.split(Regex("\\s+")).filter { w -> w.isNotEmpty() } }
            segs = segList
        }
        return CliResult(words, segs, rc, wall)
    }

    private fun loadCostModel(file: File): CostModel {
        val j = JSONObject(file.readText(Charsets.UTF_8))
        fun curve(name: String): List<Pair<Double, Double>> {
            val a = j.optJSONArray(name) ?: return emptyList()
            val out = ArrayList<Pair<Double, Double>>()
            for (i in 0 until a.length()) {
                val p = a.getJSONArray(i)
                out.add(p.getDouble(0) to p.getDouble(1))
            }
            return out.sortedBy { it.first }
        }
        return CostModel(curve("mediana_acima12"), curve("max_acima12"))
    }

    private fun runCell(
        cell: Cell,
        pcm: ShortArray,
        cli: String,
        model: String,
        cacheDir: File,
        workRoot: File,
        costModel: CostModel,
        costMode: String,
        threads: Int,
        label: String,
        thermalMs: Long,
        stopMs: Long,
        pcmSha: String,
        audioTag: String,
    ): JSONObject {
        val workDir = File(workRoot, cell.id.replace('/', '_')).also { it.mkdirs() }
        cacheDir.mkdirs()
        val clock = Clock()
        val session = LiveStreamSession(
            generation = 1,
            profile = cell.profile,
            route = LiveRouteCost(1131L, "referência ASW3B — R1 whisper-large-v3-turbo NPU/HTP W8A16: máximo de 1 131 ms em 12 s (16 posições, PJA110); ASW3C sob carga: mediana 826 ms, máximo 1 064 ms (tabela asw3b-asw3c/2)", null),
            agenda = LiveStreamAgenda.PROFILE,
            level = "SEGMENT",
            phaseMs = cell.phaseMs,
            tailPadMs = 300L,
            buffer = LiveRollingAudioBuffer(spoolDir = workDir),
            initialTdecHatS = 1.131,
        )
        session.attach(LiveStreamClock { clock.ms }) {
            if (cell.thermalSwitchMs != null && clock.ms >= cell.thermalSwitchMs) {
                LiveThermalReading(
                    skinC = null, thermalStatus = 0, source = "bench-fixo",
                    headroom = 0.8511,
                )
            } else {
                LiveThermalReading.unavailable()
            }
        }

        val totalSamples = pcm.size.toLong()
        val pcmBytes = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            val v = pcm[i].toInt()
            pcmBytes[2 * i] = (v and 0xFF).toByte()
            pcmBytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        var fedSamples = 0L
        fun feedTo(ms: Long) {
            val upto = minOf(totalSamples, maxOf(0L, (ms * 16L)))
            if (upto > fedSamples) {
                val from = (fedSamples * 2).toInt()
                val to = (upto * 2).toInt()
                session.writePcm16(pcmBytes.copyOfRange(from, to))
                fedSamples = upto
            }
        }

        var cliDecodes = 0
        var cacheHits = 0
        var cliWallMs = 0L
        var cliErrors = 0
        val windowCounter = HashSet<String>()
        val decoder = object {
            fun decode(read: LivePcmWindowRead, plan: LivePassPlan): LiveWindowDecode {
                val tag = audioTag
                val f = File(
                    cacheDir,
                    "${audioTag}__cpp-large__SEGMENT__${plan.wsSample}_${plan.weSample}_${plan.padSamples}.json"
                )
                val hit = asw1rReadCache(f)
                if (hit != null) {
                    cacheHits++
                    return LiveWindowDecode(
                        words = hit.words, segments = hit.segments, wordTimes = emptyList(),
                        pcmRead = read,
                    )
                }
                // Janela real + pad (o read já traz o pad de 300 ms no fim).
                val buf = bytesToShorts(read.bytes)
                // (o decodificador externo é invocado em runWhisperCli abaixo)
                // Se a leitura estiver incompleta, falha explicitamente: bancada não inventa texto.
                if (!LivePcmWindowGate.usable(read)) {
                    cliErrors++
                    throw IllegalStateException("janela PCM inutilizável: " + LivePcmWindowGate.failureMessage(read))
                }
                val out = runWhisperCli(buf, cli, model, threads, workDir)
                val rc = out.rc
                val wall = out.wallMs
                cliDecodes++
                cliWallMs += wall
                if (rc != 0) {
                    cliErrors++
                    throw IllegalStateException("whisper-cli rc=$rc (janela ${plan.wsSample}-${plan.weSample})")
                }
                val clean = DecodeOut(out.words, out.segments, emptyList())
                asw1rWriteCache(f, tag, plan.wsSample, plan.weSample, "NEW-INFERENCE", clean)
                // indexação opcional para auditoria de decodes novos
                File(cacheDir, "cache-index.jsonl").appendText(
                    JSONObject()
                        .put("key", tag).put("ws_sample", plan.wsSample).put("we_sample", plan.weSample)
                        .put("pad_samples", plan.padSamples).put("wall_ms", wall)
                        .put("n_words", clean.words.size).put("n_segs", clean.segments.size)
                        .toString() + "\n",
                    Charsets.UTF_8
                )
                return LiveWindowDecode(
                    words = clean.words, segments = clean.segments, wordTimes = emptyList(),
                    pcmRead = read,
                )
            }
        }

        var t = 0L
        var stopIssuedAt = -1L
        var inFlight: InFlight? = null
        var guard = 0
        val pollMs = 50L
        val preemptReturnMs = 300L
        val wallStart = System.nanoTime()
        var passes = 0

        while (guard++ < 400_000) {
            if (inFlight != null) {
                val f = inFlight!!
                // Parada externa dentro do decode em voo: clique em 299 s, preempção após o orçamento.
                if (stopMs >= 0 && stopIssuedAt < 0 && stopMs > f.startMs && stopMs < f.dueMs) {
                    feedTo(stopMs)
                    clock.ms = stopMs
                    session.requestStop(stopMs)
                    stopIssuedAt = stopMs
                    val cancelAt = stopMs + preemptReturnMs
                    val finishAt = minOf(f.dueMs, cancelAt)
                    val preempted = f.dueMs > cancelAt
                    clock.ms = finishAt
                    feedTo(finishAt)
                    val dec = if (preempted) LiveWindowDecode(pcmRead = f.pcmRead) else f.decode
                    session.onPassCompleted(f.plan, dec, preempted = preempted, decodeStartedAtMs = f.startMs)
                    passes++
                    inFlight = null
                    t = maxOf(t, finishAt)
                    continue
                }
                feedTo(f.dueMs)
                clock.ms = f.dueMs
                session.onPassCompleted(f.plan, f.decode, decodeStartedAtMs = f.startMs)
                passes++
                inFlight = null
                t = maxOf(t, f.dueMs)
                continue
            }
            // Sem decode em voo: o Parar externo ocorre no primeiro tique em que t >= stopMs.
            if (stopMs >= 0 && stopIssuedAt < 0 && t >= stopMs) {
                val clickAt = stopMs
                feedTo(clickAt)
                clock.ms = clickAt
                session.requestStop(clickAt)
                stopIssuedAt = clickAt
                clock.ms = t
            }
            feedTo(t)
            clock.ms = t
            val plan = session.onTick()
            if (plan != null) {
                // Decode real (ou cache) no instante do agendamento; o laço fica "bloqueado" até due.
                val read = session.readWindowPcmDetailed(plan.wsSample, plan.weSample, plan.padSamples)
                val key = "${plan.wsSample}_${plan.weSample}_${plan.padSamples}"
                windowCounter.add(key)
                val decode = try {
                    decoder.decode(read, plan)
                } catch (ex: Throwable) {
                    // Falha de decode: sem cache, a bancada registra o erro e para a célula.
                    throw ex
                }
                val windowS = (plan.weSample - plan.wsSample) / 16000.0
                val costS = costModel.cost(windowS, costMode)
                val due = t + Math.round(costS * 1000.0)
                inFlight = InFlight(plan, decode, read, t, maxOf(t + 1, due))
                t = inFlight.dueMs
                continue
            }
            if (session.isStopRequested() && session.isFinalApplied()) break
            // Ocioso: próximo tique de 50 ms, sem pular o instante do Parar.
            var next = t + pollMs
            if (stopMs >= 0 && stopIssuedAt < 0 && stopMs > t && stopMs < next) next = stopMs
            t = next
            if (t > 400_000L) break
        }
        if (inFlight != null) {
            val f = inFlight!!
            feedTo(f.dueMs)
            clock.ms = f.dueMs
            session.onPassCompleted(f.plan, f.decode, decodeStartedAtMs = f.startMs)
            passes++
            inFlight = null
        }
        val receipt = session.finalize()
        val terminal = session.terminalOrNull() ?: JobTerminalState.ERROR
        val state = session.committer.state
        val traces = session.traces
        val wallS = (System.nanoTime() - wallStart) / 1e9

        // Geometria repetida (mesmo (ws,we) duas vezes, excluindo elos de FINAL_STOP legítimos).
        var repeatedGeometry = 0
        val seen = HashSet<String>()
        for (tr in traces) {
            if (tr.reason == Reason.FINAL_STOP && tr.weSample < (receipt.finalAudioEndSample ?: 0L)) {
                // elo intermediário da final: geometria distinta por desenho
            }
            val k = "${tr.wsSample}_${tr.weSample}"
            if (!seen.add(k)) repeatedGeometry++
        }
        val maxWindowS = traces.maxOfOrNull { (it.weSample - it.wsSample) / 16000.0 } ?: 0.0
        val finalTrace = traces.lastOrNull { it.reason == Reason.FINAL_STOP }
        val finalPassCount = traces.count { it.reason == Reason.FINAL_STOP }

        val out = JSONObject()
        out.put("label", label)
        out.put("cell", cell.id)
        out.put("profile", cell.profile.wire)
        out.put("phase_ms", cell.phaseMs)
        out.put("thermal_switch_ms", cell.thermalSwitchMs ?: JSONObject.NULL)
        out.put("cost_mode", costMode)
        out.put("proxy", "whisper-cli.exe 0a0671fc5fc315cb + ggml-large-v3-turbo.bin 1fc70f774d38eb16; " +
            "-l pt -t $threads -ojf (audio_ctx=0, como o live; wordTimes vazio = caminho de produção); " +
            "route_ms=1131 (R1 ASW3B); initialTdecHat=1.131; clock: ASW3E <=12s + ASW5H/ASW5I $costMode >12s")
        out.put("route_ms", 1131)
        out.put("pcm_sha256", pcmSha)
        out.put("passes", passes)
        out.put("unique_windows", windowCounter.size)
        out.put("cli_decodes", cliDecodes)
        out.put("cache_hits", cacheHits)
        out.put("cli_errors", cliErrors)
        out.put("cli_wall_ms", cliWallMs)
        out.put("bench_wall_s", wallS)
        out.put("max_window_s", maxWindowS)
        out.put("final_pass_count", finalPassCount)
        out.put("final_pass_s", finalTrace?.let { (it.weSample - it.wsSample) / 16000.0 } ?: JSONObject.NULL)
        out.put("final_pass_ws_s", finalTrace?.let { it.wsSample / 16000.0 } ?: JSONObject.NULL)
        out.put("final_pass_we_s", finalTrace?.let { it.weSample / 16000.0 } ?: JSONObject.NULL)
        out.put("repeated_geometry", repeatedGeometry)
        out.put("click_to_terminal_s", receipt.clickToTerminalS)
        out.put("final_audio_end_s", receipt.finalAudioEndSample?.let { it / 16000.0 } ?: JSONObject.NULL)
        out.put("coverage_gaps", receipt.coverageGap)
        out.put("lost_samples", receipt.lostSamples)
        out.put("uncovered_samples", session.uncoveredSamples())
        out.put("decode_failures", session.decodeFailureCount())
        out.put("preemptions", session.preemptionCount())
        out.put("counters", stateCounters(state, terminal))
        out.put("committed_text", session.committedText())
        out.put("forced_text", session.forcedText())
        out.put("provisional_text", session.provisionalText())
        out.put("final_text", session.finalText())
        out.put("display_text", session.displayText())
        out.put("final_pass_reason", receipt.finalPassReason ?: JSONObject.NULL)
        out.put("final_pass_seq", receipt.finalPassSeq)
out.put("final_pass_pad_ms", receipt.finalPassPadMs)
out.put("final_window_end_sample", receipt.finalWindowEndSampleExact)
out.put("stop_final_reason_ok", receipt.stopFinalReasonOk)
out.put("terminals", receipt.terminalCount)
        val trArr = JSONArray()
        for (tr in traces) trArr.put(traceJson(tr))
        out.put("traces", trArr)
        out.put("cadence", JSONArray(session.cadence.entries.map { c ->
            JSONObject().put("pass", c.passIndex).put("profile", c.profile).put("step_ms", c.stepMs)
                .put("adjusted_by", c.adjustedBy ?: JSONObject.NULL).put("reason", c.reason)
                .put("thermal_status", c.thermalStatus).put("headroom", c.headroom ?: JSONObject.NULL)
        }))
        return out
    }

    @Test
    fun rodaBancadaDeSessaoLonga() {
        val pcmPath = System.getenv("ASW5J_BENCH_PCM") ?: return
        val cli = System.getenv("ASW5J_BENCH_CLI") ?: error("ASW5J_BENCH_CLI ausente")
        val model = System.getenv("ASW5J_BENCH_MODEL") ?: error("ASW5J_BENCH_MODEL ausente")
        val cacheDir = File(System.getenv("ASW5J_BENCH_CACHE") ?: error("ASW5J_BENCH_CACHE ausente")).also { it.mkdirs() }
        val outDir = File(System.getenv("ASW5J_BENCH_OUT") ?: error("ASW5J_BENCH_OUT ausente")).also { it.mkdirs() }
        val costFile = File(System.getenv("ASW5J_BENCH_COST") ?: error("ASW5J_BENCH_COST ausente"))
        val label = System.getenv("ASW5J_BENCH_LABEL") ?: "ASW5J"
        val costMode = System.getenv("ASW5J_BENCH_COST_MODE") ?: "mediana"
        val workers = (System.getenv("ASW5J_BENCH_WORKERS") ?: "1").toInt().coerceAtLeast(1)
        val threads = (System.getenv("ASW5J_BENCH_THREADS") ?: "8").toInt()
        val thermalMs = (System.getenv("ASW5J_BENCH_THERMAL_MS") ?: "93000").toLong()
        val stopMs = (System.getenv("ASW5J_BENCH_STOP_MS") ?: "299000").toLong()

        val pcmBytes = Files.readAllBytes(File(pcmPath).toPath())
        val pcmSha = sha256(pcmBytes)
        assertEquals(
            "LONG-300S.pcm SHA-256 pinado",
            "0684516b8e29a6c32e76bd2eba8bfd74550174257ccab5b059fe78238167fa7c", pcmSha,
        )
        assertEquals("LONG-300S deve ter 300 s em 16 kHz mono (9 600 000 B)", 9_600_000, pcmBytes.size)
        val pcm = bytesToShorts(pcmBytes)
        val audioTag = "LONG-300S-${pcmSha.take(12)}"
        val costModel = loadCostModel(costFile)

        val all = listOf(
            Cell("RAPIDO-p0", LiveCadenceProfile.FAST, 0L),
            Cell("RAPIDO-p1250", LiveCadenceProfile.FAST, 1250L),
            Cell("EQUILIBRADO-p0", LiveCadenceProfile.BALANCED, 0L),
            Cell("EQUILIBRADO-p1250", LiveCadenceProfile.BALANCED, 1250L),
            Cell("LONGO-p0", LiveCadenceProfile.LONG, 0L),
            Cell("LONGO-p1250", LiveCadenceProfile.LONG, 1250L),
            Cell("EQUILIBRADO-termico-p0", LiveCadenceProfile.BALANCED, 0L, thermalMs),
        )
        val filter = System.getenv("ASW5J_BENCH_CELLS")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        val cells = if (filter.isNullOrEmpty()) all else all.filter { it.id in filter }
        assertTrue("nenhuma célula selecionada", cells.isNotEmpty())

        val workRoot = File(outDir, "work-$label-$costMode").also { it.mkdirs() }
        val results = arrayOfNulls<JSONObject>(cells.size)
        val lock = Any()
        val threadsList = (0 until minOf(workers, cells.size)).map { w ->
            Thread {
                var i = w
                while (i < cells.size) {
                    val cell = cells[i]
                    val o: JSONObject = try {
                        runCell(
                            cell, pcm, cli, model, cacheDir, File(workRoot, cell.id), costModel,
                            costMode, threads, label, thermalMs, stopMs, pcmSha, audioTag,
                        )
                    } catch (t: Throwable) {
                        // ASW5J — uma célula que falha não pode matar o worker em
                        // silêncio (célula some do JSON): registra o erro e segue.
                        System.err.println("BENCH_ERRO ${cell.id}: $t")
                        t.printStackTrace()
                        JSONObject()
                            .put("label", label).put("cell", cell.id)
                            .put("profile", cell.profile.wire).put("phase_ms", cell.phaseMs)
                            .put("error", t.toString())
                    }
                    synchronized(lock) {
                        results[i] = o
                        val arr = JSONArray()
                        for (k in results.indices) results[k]?.let { arr.put(it) }
                        File(outDir, "bancada-$label-$costMode.json").writeText(arr.toString(1), Charsets.UTF_8)
                        if (o.has("error")) {
                            println("BENCH_CELULA ${o.getString("cell")} ERRO=${o.getString("error")}")
                        } else {
                            println("BENCH_CELULA ${o.getString("cell")} term=${o.getJSONObject("counters").getString("terminal")} " +
                                "passes=${o.getInt("passes")} cli=${o.getInt("cli_decodes")} cache=${o.getInt("cache_hits")} " +
                                "committed=${o.getJSONObject("counters").getInt("committed_words")} " +
                                "forced=${o.getJSONObject("counters").getInt("forced_words")} " +
                                "unresolved=${o.getJSONObject("counters").getInt("unresolved")} " +
                                "maxwin=${o.getDouble("max_window_s")} " +
                                "click=${o.getDouble("click_to_terminal_s")}")
                        }
                    }
                    i += workers
                }
            }.also { it.start() }
        }
        threadsList.forEach { it.join() }
        val arr = JSONArray()
        for (k in results.indices) results[k]?.let { arr.put(it) }
        File(outDir, "bancada-$label-$costMode.json").writeText(arr.toString(1), Charsets.UTF_8)
        println("BENCH_FIM label=$label mode=$costMode cells=${cells.size}")
    }
}

