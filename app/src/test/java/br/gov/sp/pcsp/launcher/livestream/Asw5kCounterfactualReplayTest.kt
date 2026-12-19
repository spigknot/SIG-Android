package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * ASW5K §2 — **replay contrafactual com os decodes reais do aparelho** (só PC,
 * fora do gate; ativado por variável de ambiente).
 *
 * Roda o **caminho do app** no commit atual (ASW5J): `LiveStreamSession` com
 * agenda de perfil, governador, buffer (anel+spool), ponte e contrato. O
 * decodificador NÃO é um proxy de CPU: responde pela geometria
 * `(ws, we, pad)` usando o `live_stream_pass_receipt` gravado no aparelho
 * (palavras cruas e segmentos), com o custo de decode medido no aparelho
 * (`decode_s`) no relógio virtual.
 *
 * Regras de geometria (declaradas):
 * - chave `(ws_sample, we_sample, pad_samples)` existe → passada **exata**,
 *   usando palavras/segmentos do recibo e `decode_s` daquele recibo;
 * - chave não existe → registra `SEM_DECODE_DO_APARELHO`. Política `cover`
 *   (padrão): usa o decode da janela gravada que melhor cobre o trecho
 *   (contém, e menor; senão maior interseção) apenas como **estimativa
 *   declarada**, com custo proporcional ao tamanho da janela; política `stop`:
 *   para a célula no primeiro buraco. A fração de passadas estimadas decide a
 *   conclusividade da sessão no PC (critério pré-registrado de 20%).
 *
 * Entrada (variáveis de ambiente; sem `ASW5K_REPLAY_MANIFEST` o teste retorna
 * sem tocar nada):
 *  - `ASW5K_REPLAY_MANIFEST`: JSON `{"cells":[{"id","jsonl","pcm","profile",
 *    "phase_ms"?,"stop_ms"?,"missing_policy"?,"catch_up_max_ms"?,"pcm_sha256"?}]}`;
 *  - `ASW5K_REPLAY_OUT`: arquivo JSON de saída (um objeto com `cells`).
 *
 * `stop_ms` ausente = `final_audio_end_s * 1000` do `live_stream_terminal`
 * (o Parar da própria sessão gravada: Rápido parou em 275 s pela térmica,
 * Longo/Equilibrado em 299 s, Longo-EOF em 284,7 s).
 *
 * A leitura térmica injetada é a do próprio recibo por instante
 * (`thermal_status`/`headroom`/`skin_c` da passada mais recente até o relógio),
 * para o governador decidir a mesma cadência do aparelho. `catch_up_max_ms`
 * (default 32 000) permite medir a candidata de agenda do §2.5 (16 000) no
 * MESMO replay; o produto continua com 32 000 até a decisão.
 */
class Asw5kCounterfactualReplayTest {

    private class Clock {
        var ms: Long = 0L
    }

    private data class Rec(
        val pass: Int,
        val ws: Long,
        val we: Long,
        val pad: Long,
        val words: List<String>,
        val segments: List<SegmentTime>,
        val decodeS: Double,
        val decodeHadPad: Boolean,
        val thermalStatus: Int,
        val headroom: Double?,
        val skinC: Double?,
        val relMs: Long,
        /** Amostras capturadas no instante do agendamento gravado (linha do tempo do aparelho). */
        val captured: Long,
        /** ASW5L — passada do dreno de EOF (não é post de agenda). */
        val drain: Boolean,
    )

    private data class Lookup(
        val decode: LiveWindowDecode?,
        val exact: Boolean,
        val estimated: Boolean,
        val source: Rec?,
        val costS: Double,
        val detail: JSONObject?,
    )

    private data class InFlight(
        val plan: LivePassPlan,
        val decode: LiveWindowDecode,
        val read: LivePcmWindowRead,
        val look: Lookup,
        val startMs: Long,
        val dueMs: Long,
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun bytesToShorts(bytes: ByteArray): ShortArray {
        val out = ShortArray(bytes.size / 2)
        for (i in out.indices) {
            out[i] = ((bytes[2 * i].toInt() and 0xFF) or ((bytes[2 * i + 1].toInt() and 0xFF) shl 8)).toShort()
        }
        return out
    }

    private fun arrStr(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        val out = ArrayList<String>(a.length())
        for (i in 0 until a.length()) out.add(a.optString(i, ""))
        return out
    }

    private fun unwrap(o: JSONObject): JSONObject {
        val p = o.opt("payload")
        if (p is String && p.trimStart().startsWith("{")) {
            val base = p.replaceFirst(Regex("\"seq\"\\s*:\\s*-?\\d+\\s*,"), "")
            for (cand in listOf(base, base + "}", p, p + "}")) {
                try {
                    val po = JSONObject(cand)
                    val it = po.keys()
                    while (it.hasNext()) {
                        val k = it.next()
                        o.put(k, po.get(k))
                    }
                    break
                } catch (_: Exception) {
                }
            }
        } else if (p is JSONObject) {
            val it = p.keys()
            while (it.hasNext()) {
                val k = it.next()
                if (!o.has(k)) o.put(k, p.get(k))
            }
        }
        return o
    }

    private fun lerEventos(file: File): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        if (!file.isFile) return out
        for (line in file.readLines(Charsets.UTF_8)) {
            val i = line.indexOf('{')
            if (i < 0) continue
            try {
                out.add(unwrap(JSONObject(line.substring(i))))
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun num(o: JSONObject, key: String): Double? =
        if (!o.has(key) || o.isNull(key)) null else o.optDouble(key)

    private fun traceJson(t: LiveStreamTrace): JSONObject =
        runCatching { t.toJson() }.getOrElse { JSONObject().put("seq", t.seq).put("pass", t.passIndex) }

    private fun stateCounters(st: StreamState, term: JobTerminalState): JSONObject = JSONObject().also { o ->
        o.put("terminal", term.wire)
        o.put("committed_words", st.committed.size)
        o.put("forced_words", st.forced.size)
        o.put("unresolved", st.unresolvedDropped)
        o.put("unresolved_loop_held", st.unresolvedLoopHeld)
        o.put("unresolved_presence_held", st.unresolvedPresenceHeld)
        o.put("unresolved_withheld_ceiling", st.unresolvedWithheldCeiling)
        o.put("presence_forced", st.presenceForced)
        o.put("loop_b2_resolved", st.loopB2Resolved)
        // ASW5M §2.1 — contadores da variante (repetição/limite/orçamento).
        o.put("repeat_held", st.repeatHeld)
        o.put("repeat_blocked_r", st.repeatBlockedByR)
        o.put("budget_over_budget", st.budgetOverBudget)
        o.put("budget_trims", st.budgetTrims)
        o.put("budget_separated_words", st.budgetSeparatedWords)
        o.put("budget_last_cost_ms", st.budgetLastCostMs)
        o.put("diag_hold_ratio", st.diagHoldRatio)
        o.put("diag_prefix_cut", st.diagPrefixCut)
        o.put("diag_forced_blocked", st.diagForcedBlocked)
        o.put("diag_loop_blocked", st.diagLoopBlocked)
        o.put("unresolved_exit", st.unresolvedExit)
        o.put("unresolved_closure_pending", st.unresolvedClosurePending)
        o.put("unresolved_closure_tail", st.unresolvedClosureTail)
        o.put("unresolved_empty_drain", st.unresolvedEmptyDrain)
        o.put("unresolved_finalize", st.unresolvedFinalizeCount)
        o.put("forced_events", st.forcedEvents)
        o.put("ceiling_dumped_words", st.ceilingDumpedWords)
        o.put("hold_ceiling_separated_words", st.holdCeilingSeparatedWords)
        o.put("sched_separated_words", st.schedSeparatedWords)
        o.put("ceiling_separated", st.holdCeilingSeparatedWords + st.ceilingDumpedWords + st.schedSeparatedWords)
        o.put("ceiling_deferred", st.ceilingDeferred)
        o.put("ceiling_defer_episode", st.ceilingDeferEpisode)
        o.put("ceiling_blocked", st.ceilingBlocked)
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
        o.put("loop_suspect", st.loopSuspect)
        o.put("ambiguous_bridge", st.ambiguousBridge)
        o.put("exit_ceiling_confirmed", st.exitCeilingConfirmed)
        o.put("exit_ceiling_rejected", st.exitCeilingRejected)
        o.put("healed_count", st.healedCount)
        o.put("sched_ineligible", st.schedSepIneligible)
        o.put("pending_div", st.pendingDiv.size)
        o.put("prev_tail", st.prevTail.size)
    }

    private fun pop(o: JSONObject, key: String): Long = o.optLong(key, 0L)

    private fun deltaJson(before: JSONObject, after: JSONObject, keys: List<String>): JSONObject {
        val d = JSONObject()
        for (k in keys) d.put(k, pop(after, k) - pop(before, k))
        return d
    }

    /**
     * ASW5K — estimativa declarada para geometria ausente: usa o decode da janela
     * gravada que melhor cobre o trecho, **recortado por span** ao trecho pedido
     * (as palavras do recibo que não interseccionam `[ws, we)` ficam fora; os
     * tempos dos segmentos são rebaseados para `ws`). Não é decode do aparelho
     * para aquela geometria: é a melhor cobertura gravada, marcada como estimada.
     */
    private fun estimateFromCovering(best: Rec, ws: Long, we: Long): LiveWindowDecode {
        val words = runCatching { Contract.interpolateWords(best.words, best.segments, best.ws, best.we, "SEGMENT") }
            .getOrElse { emptyList() }
        if (words.isEmpty()) return LiveWindowDecode(words = best.words, segments = best.segments)
        val sel = words.filter { it.approxEndSample > ws && it.approxStartSample < we }
        if (sel.isEmpty()) return LiveWindowDecode()
        val bySeg = LinkedHashMap<Int, MutableList<Word>>()
        for (w in sel) bySeg.getOrPut(w.segIndex) { mutableListOf() }.add(w)
        val outWords = ArrayList<String>()
        val outSegs = ArrayList<SegmentTime>()
        for ((_, list) in bySeg) {
            val sorted = list.sortedBy { it.approxStartSample }
            val t0 = (sorted.first().approxStartSample - ws).coerceAtLeast(0L) / 16.0
            val t1 = (sorted.last().approxEndSample - ws).coerceAtMost(we - ws) / 16.0
            outSegs.add(SegmentTime(sorted.joinToString(" ") { it.surface }, t0, maxOf(t1, t0 + 1.0)))
            for (w in sorted) outWords.add(w.surface)
        }
        return LiveWindowDecode(words = outWords, segments = outSegs)
    }

    private fun runCell(cell: JSONObject, outRoot: File): JSONObject {
        val id = cell.optString("id", "?")
        val f = File(cell.optString("jsonl", ""))
        if (!f.isFile) return JSONObject().put("cell", id).put("error", "JSONL_AUSENTE: ${f.path}")
        val pcmFile = File(cell.optString("pcm", ""))
        if (!pcmFile.isFile) return JSONObject().put("cell", id).put("error", "PCM_AUSENTE: ${pcmFile.path}")
        val events = lerEventos(f)
        val terms = events.filter { it.optString("event") == "live_stream_terminal" }
        val term = terms.lastOrNull()
        if (term == null) return JSONObject().put("cell", id).put("error", "SEM_TERMINAL")
        val gen = term.optInt("gen", -1)
        val starts = events.filter {
            it.optString("event") == "live_stream_session_start" && (gen < 0 || !it.has("gen") || it.optInt("gen", -1) == gen)
        }
        val startTs = starts.firstOrNull()?.optLong("ts", 0L) ?: 0L
        val rawReceipts = events.filter {
            it.optString("event") == "live_stream_pass_receipt" && (gen < 0 || !it.has("gen") || it.optInt("gen", -1) == gen)
        }
        if (rawReceipts.isEmpty()) return JSONObject().put("cell", id).put("error", "SEM_RECIBOS_POR_PASSADA")
        val firstSched = rawReceipts.first().optLong("scheduled_ms", 0L)
        val recs = rawReceipts.map { r ->
            val pass = r.optInt("pass", r.optInt("window_index", -1))
            val ws = if (r.has("ws_sample")) r.optLong("ws_sample") else r.optLong("ws_ms", 0L) * 16L
            val we = if (r.has("we_sample")) r.optLong("we_sample") else r.optLong("we_ms", 0L) * 16L
            val pad = r.optLong("pad_samples", 0L)
            val segs = ArrayList<SegmentTime>()
            val sa = r.optJSONArray("segments")
            if (sa != null) {
                for (i in 0 until sa.length()) {
                    val so = sa.optJSONObject(i) ?: continue
                    segs.add(SegmentTime(so.optString("text", ""), so.optDouble("t0_ms", 0.0), so.optDouble("t1_ms", 0.0)))
                }
            }
            val sched = r.optLong("scheduled_ms", 0L)
            val rel = if (startTs > 0L) sched - startTs else sched - firstSched
            val capturedRule = cell.optString("captured_rule", "receipt")
            val captured = if (r.has("captured_at_schedule_sample")) r.optLong("captured_at_schedule_sample")
            else if (capturedRule == "1x-100ms") maxOf(0L, (rel / 100L) * 1600L)
            else we
            Rec(
                pass = pass, ws = ws, we = we, pad = pad,
                words = arrStr(r.optJSONArray("words_raw")),
                segments = segs,
                decodeS = r.optDouble("decode_s", 0.0),
                decodeHadPad = r.optBoolean("decode_had_pad", pad > 0L),
                thermalStatus = r.optInt("thermal_status", 0),
                headroom = num(r, "headroom"),
                skinC = num(r, "skin_c"),
                relMs = rel,
                captured = captured,
                drain = r.optBoolean("drain", false),
            )
        }
        val byKey = HashMap<String, MutableList<Rec>>()
        for (r in recs) {
            if (r.we > r.ws) byKey.getOrPut("${r.ws}_${r.we}_${r.pad}") { mutableListOf() }.add(r)
        }
        val byPass = HashMap<Int, Rec>()
        for (r in recs) {
            if (r.we > r.ws) byPass[r.pass] = r
        }
        val sortedRecs = recs.sortedBy { it.relMs }
        val byRel = sortedRecs
        val profile = LiveCadenceProfile.fromWire(cell.optString("profile", "BALANCED")) ?: LiveCadenceProfile.BALANCED
        val phaseMs = cell.optLong("phase_ms", 0L)
        val stopMs = if (cell.has("stop_ms")) cell.optLong("stop_ms") else
            Math.round((num(term, "final_audio_end_s") ?: 0.0) * 1000.0)
        if (stopMs <= 0L) return JSONObject().put("cell", id).put("error", "STOP_MS_INVALIDO")
        val missingPolicy = cell.optString("missing_policy", "cover")
        val catchUpMaxMs = cell.optLong("catch_up_max_ms", 32_000L)
        val variantName = cell.optString("variant", "NONE")
        val variant = try { Mutant.valueOf(variantName) } catch (_: Exception) {
            return JSONObject().put("cell", id).put("error", "VARIANTE_INVALIDA: $variantName")
        }
        val eofDrain = cell.optBoolean("eof_drain", false)
        val pcmBytes = pcmFile.readBytes()
        val pcmSha = sha256(pcmBytes)
        val pcmExpected = cell.optString("pcm_sha256", "")
        if (pcmExpected.isNotBlank() && pcmExpected != pcmSha) {
            return JSONObject().put("cell", id).put("error", "PCM_SHA_DIVERGE: $pcmSha != $pcmExpected")
        }
        val pcm = bytesToShorts(pcmBytes)
        val session = LiveStreamSession(
            generation = 1,
            profile = profile,
            route = LiveRouteCost(
                1131L,
                "referência ASW3B — R1 whisper-large-v3-turbo NPU/HTP W8A16: máximo de 1 131 ms em 12 s (16 posições, PJA110)",
                null,
            ),
            agenda = LiveStreamAgenda.PROFILE,
            level = "SEGMENT",
            phaseMs = phaseMs,
            tailPadMs = 300L,
            buffer = LiveRollingAudioBuffer(spoolDir = File(outRoot, "work-$id").also { it.mkdirs() }),
            initialTdecHatS = 1.131,
            catchUpMaxWindowMs = catchUpMaxMs,
            variant = variant,
        )
        val clock = Clock()
        session.attach(LiveStreamClock { clock.ms }) {
            var pick: Rec? = null
            for (r in byRel) {
                if (r.relMs <= clock.ms) pick = r else break
            }
            if (pick == null) LiveThermalReading.unavailable() else LiveThermalReading(
                skinC = pick.skinC,
                thermalStatus = pick.thermalStatus,
                source = "recibo_aparelho",
                headroom = pick.headroom,
            )
        }

        val totalSamples = pcm.size.toLong()
        val stopSamples = minOf(totalSamples, stopMs * 16L)
        var fedSamples = 0L
        fun feedToSamples(target: Long) {
            val upto = minOf(totalSamples, minOf(target, stopSamples))
            if (upto > fedSamples) {
                val from = (fedSamples * 2).toInt()
                val to = (upto * 2).toInt()
                session.writePcm16(pcmBytes.copyOfRange(from, to))
                fedSamples = upto
            }
        }
        // Linha do tempo do aparelho: cada post é o instante gravado do agendamento
        // de uma passada (`scheduled_ms - start`) e o PCM capturado naquele instante
        // (`captured_at_schedule_sample`). O relógio é o relógio do aparelho; o
        // custo de cada decode é o `decode_s` medido no aparelho (R1).
        val posts = recs.filter { !it.drain }.sortedBy { it.relMs }
        val termTs = term.optLong("ts", 0L)
        // O clique que encerrou ESTA sessão é o último clique de Parar anterior ao
        // terminal. O clique depois do terminal (ex.: o driver da ASW5I clicou de
        // novo em `session_end` depois do fim da célula EOF) pertence a outra
        // sessão e não deve ser usado como Parar desta.
        val clickEv = events.lastOrNull {
            val e = it.optString("event")
            val ts = it.optLong("ts", 0L)
            e.startsWith("click_live_stop") && !e.endsWith("_action_result") &&
                ts > 0L && ts <= termTs && (startTs <= 0L || ts >= startTs)
        }
        val sourceOffsetMs = if (posts.isNotEmpty()) maxOf(0L, posts.first().relMs - posts.first().captured / 16L) else 0L
        val stopAtRelMs = clickEv?.let { if (startTs > 0L) it.optLong("ts", 0L) - startTs else -1L }
            ?.takeIf { it > 0L } ?: (sourceOffsetMs + stopMs)

        fun lookup(ws: Long, we: Long, pad: Long, pasIndex: Int): Lookup {
            // ASW5L — recibos ASW5H repetem a mesma geometria em passadas
            // diferentes; casar pela passada (quando alinhada) e, senão, pela
            // linha do tempo mais próxima evita usar o decode_s de outra passada.
            val cands = byKey["${ws}_${we}_${pad}"]
            val exact = byPass[pasIndex]?.takeIf { it.ws == ws && it.we == we && it.pad == pad && it.we > it.ws }
                ?: cands?.minByOrNull { kotlin.math.abs(it.relMs - clock.ms) }
            if (exact != null) {
                return Lookup(
                    decode = LiveWindowDecode(
                        words = exact.words, segments = exact.segments, wordTimes = emptyList(),
                    ),
                    exact = true, estimated = false, source = exact, costS = exact.decodeS, detail = null,
                )
            }
            val detail = JSONObject()
                .put("pass", pasIndex).put("ws_sample", ws).put("we_sample", we).put("pad_samples", pad)
                .put("motivo", "SEM_DECODE_DO_APARELHO")
            if (missingPolicy == "stop") {
                return Lookup(decode = null, exact = false, estimated = false, source = null, costS = 0.0, detail = detail)
            }
            // Melhor cobertura gravada: contém o trecho (menor), senão maior interseção.
            var best: Rec? = null
            var bestContains = false
            var bestOverlap = -1L
            for (r in recs) {
                if (r.we <= r.ws || r.we <= ws || r.ws >= we) continue
                val contains = r.ws <= ws && r.we >= we
                val overlap = maxOf(0L, minOf(we, r.we) - maxOf(ws, r.ws))
                val take = when {
                    best == null -> true
                    contains && !bestContains -> true
                    contains != bestContains -> false
                    contains -> (r.we - r.ws) < (best!!.we - best!!.ws)
                    overlap != bestOverlap -> overlap > bestOverlap
                    else -> kotlin.math.abs(r.ws - ws) < kotlin.math.abs(best!!.ws - ws)
                }
                if (take) {
                    best = r
                    bestContains = contains
                    bestOverlap = overlap
                }
            }
            if (best == null) {
                return Lookup(decode = null, exact = false, estimated = false, source = null, costS = 0.0, detail = detail)
            }
            val overlap = maxOf(0L, minOf(we, best.we) - maxOf(ws, best.ws))
            val frac = if (best.we > best.ws) (we - ws).toDouble() / (best.we - best.ws).toDouble() else 1.0
            val costS = maxOf(0.01, best.decodeS * frac)
            detail.put("source_pass", best.pass).put("source_ws_sample", best.ws).put("source_we_sample", best.we)
                .put("source_pad_samples", best.pad).put("contained", bestContains)
                .put("overlap_samples", overlap).put("cost_s", costS)
                .put("politica", "cover: decode da janela gravada que melhor cobre, estimativa declarada")
                .put("recorte", "palavras/segmentos recortados por span ao trecho pedido")
            return Lookup(
                decode = estimateFromCovering(best, ws, we),
                exact = false, estimated = true, source = best, costS = costS, detail = detail,
            )
        }

        val detailKeys = listOf(
            "committed_words", "forced_words", "unresolved", "unresolved_loop_held", "unresolved_presence_held",
            "unresolved_withheld_ceiling", "unresolved_exit",
            "unresolved_closure_pending", "unresolved_finalize", "forced_events", "ceiling_dumped_words",
            "hold_ceiling_separated_words", "sched_separated_words", "ceiling_deferred",
            "sched_deferred_advances", "discarded_over_silence", "loop_guard_held", "loop_legit_repeated",
            "presence_held_words", "dup_span_dropped", "batch_dup_skipped", "sched_dup_skipped",
            "sched_sep_ineligible", "final_prefix_reemit_dropped", "pending_div", "prev_tail",
            "presence_forced", "loop_b2_resolved", "diag_hold_ratio", "diag_prefix_cut",
            "diag_forced_blocked", "diag_loop_blocked",
            "repeat_held", "repeat_blocked_r", "budget_over_budget", "budget_trims",
            "budget_separated_words",
        )

        var stopIssuedAt = -1L
        var inFlight: InFlight? = null
        var guard = 0
        var passesCompleted = 0
        var exactCount = 0
        var estimatedCount = 0
        var missingStopped = false
        var missingStopGeometry: JSONObject? = null
        val missing = ArrayList<JSONObject>()
        val detail = JSONArray()
        val seenGeom = HashSet<String>()
        var repeatedGeometry = 0
        val passLog = ArrayList<String>()
        var prevCommitted: List<Word> = emptyList()
        var committedRewrites = 0
        var orderViolations = 0
        var orderViolationsTol = 0
        var maxOrderBacktrackMs = 0.0
        var committedOrderViolations = 0
        var committedOrderViolationsTol = 0
        var forcedOrderViolations = 0
        var forcedPublicationViolations = 0

        fun record(plan: LivePassPlan, dec: LiveWindowDecode, look: Lookup, outcome: LivePassOutcome?, preempted: Boolean, startedAt: Long, completedAt: Long) {
            passesCompleted++
            if (look.exact) exactCount++
            if (look.estimated) estimatedCount++
            val k = "${plan.wsSample}_${plan.weSample}"
            if (!seenGeom.add(k)) repeatedGeometry++
            val st = session.committer.state
            // ASW5L §3 — verificador: COMMITTED nunca reescrito (prefixo idêntico
            // passada a passada) e ordem publicada (committed+forced) monotônica
            // por span; forcadas também na ordem de span.
            val committedNow = st.committed.toList()
            if (prevCommitted.isNotEmpty() &&
                (committedNow.size < prevCommitted.size || committedNow.subList(0, prevCommitted.size) != prevCommitted)
            ) committedRewrites++
            prevCommitted = committedNow
            val pub = session.orderedPublication().tokens
            for (i in 1 until pub.size) {
                val back = pub[i - 1].startSample - pub[i].startSample
                if (back > 0) {
                    orderViolations++
                    maxOrderBacktrackMs = maxOf(maxOrderBacktrackMs, back / 16.0)
                    if (back > Contract.DUP_SPAN_TOL_MS * 16L) orderViolationsTol++
                }
            }
            for (i in 1 until committedNow.size) {
                val back = committedNow[i - 1].approxStartSample - committedNow[i].approxStartSample
                if (back > 0) {
                    committedOrderViolations++
                    if (back > Contract.DUP_SPAN_TOL_MS * 16L) committedOrderViolationsTol++
                }
            }
            for (i in 1 until st.forced.size) if (st.forced[i].approxStartSample < st.forced[i - 1].approxStartSample) forcedOrderViolations++
            // inversão de publicação atribuível a forçada (par adjacente com FORCED).
            for (i in 1 until pub.size) {
                if ((pub[i - 1].className == LivePublishedToken.FORCED || pub[i].className == LivePublishedToken.FORCED) &&
                    pub[i].startSample < pub[i - 1].startSample
                ) forcedPublicationViolations++
            }
            val row = JSONObject()
                .put("pass", plan.passIndex)
                .put("ws_sample", plan.wsSample).put("we_sample", plan.weSample)
                .put("ws_ms", plan.wsSample / 16L).put("we_ms", plan.weSample / 16L)
                .put("pad_samples", plan.padSamples).put("reason", plan.reason.name)
                .put("catch_up", plan.catchUp).put("drain", plan.drain)
                .put("decode_had_pad", plan.decodeHadPad)
                .put("exact", look.exact).put("estimated", look.estimated)
                .put("source_pass", look.source?.pass ?: JSONObject.NULL)
                .put("source_ws_sample", look.source?.ws ?: JSONObject.NULL)
                .put("source_we_sample", look.source?.we ?: JSONObject.NULL)
                .put("decode_s", look.costS)
                .put("preempted", preempted)
                .put("applied", outcome?.applied ?: false)
                .put("reused_inflight", outcome?.reusedInflight ?: false)
                .put("scheduled_ms", startedAt).put("completed_ms", completedAt)
                .put("committed_words", st.committed.size)
                .put("forced_words", st.forced.size)
                .put("unresolved", st.unresolvedDropped)
                .put("k_commit", outcome?.result?.kCommit ?: 0)
                .put("forced_in_window", st.forcedInWindow.size)
            detail.put(row)
        }

        val wallStart = System.nanoTime()
        var postIdx = 0
        var drainDone = !eofDrain
        val audioEndMs = totalSamples / 16L
        while (guard++ < 400_000) {
            val f = inFlight
            if (f != null) {
                if (stopIssuedAt < 0 && stopAtRelMs > f.startMs && stopAtRelMs < f.dueMs) {
                    clock.ms = stopAtRelMs
                    feedToSamples(stopSamples)
                    session.requestStop(stopAtRelMs)
                    stopIssuedAt = stopAtRelMs
                    val cancelAt = stopAtRelMs + 250L
                    val finishAt = minOf(f.dueMs, cancelAt)
                    val preempted = f.dueMs > cancelAt
                    clock.ms = finishAt
                    val dec = if (preempted) LiveWindowDecode(pcmRead = f.read) else f.decode
                    val before = stateCounters(session.committer.state, JobTerminalState.PARTIAL)
                    val outcome = session.onPassCompleted(
                        f.plan, dec, preempted = preempted, decodeStartedAtMs = f.startMs,
                    )
                    record(f.plan, dec, f.look, outcome, preempted, f.startMs, finishAt)
                    passLog.add(JSONObject().put("pass", f.plan.passIndex).put("delta", deltaJson(before, stateCounters(session.committer.state, JobTerminalState.PARTIAL), detailKeys)).toString())
                    inFlight = null
                    continue
                }
                clock.ms = f.dueMs
                val before = stateCounters(session.committer.state, JobTerminalState.PARTIAL)
                val outcome = session.onPassCompleted(f.plan, f.decode, decodeStartedAtMs = f.startMs)
                record(f.plan, f.decode, f.look, outcome, false, f.startMs, f.dueMs)
                passLog.add(JSONObject().put("pass", f.plan.passIndex).put("delta", deltaJson(before, stateCounters(session.committer.state, JobTerminalState.PARTIAL), detailKeys)).toString())
                inFlight = null
                continue
            }
            if (stopIssuedAt < 0) {
                val nextPost = posts.getOrNull(postIdx)
                if (!drainDone && stopAtRelMs > audioEndMs && (nextPost == null || nextPost.relMs > stopAtRelMs)) {
                    // ASW5L — recibo ASW5H Longo: a fonte termina (300 s) antes do
                    // clique e o app drena o restante em blocos de 12 s; o dreno
                    // começa em `schedWs` (regra do próprio session).
                    val at = maxOf(clock.ms, audioEndMs)
                    clock.ms = at
                    feedToSamples(stopSamples)
                    session.beginEofDrain(at)
                    var dguard = 0
                    while (dguard++ < 1000) {
                        val dp = session.nextDrainPlan() ?: break
                        val look = lookup(dp.wsSample, dp.weSample, dp.padSamples, dp.passIndex)
                        if (look.detail != null) missing.add(look.detail)
                        if (look.decode == null) {
                            missingStopped = true; missingStopGeometry = look.detail; break
                        }
                        val result = session.completeDrain(dp, look.decode, decodeStartedAtMs = at)
                        record(dp, look.decode, look, result?.let { LivePassOutcome(dp, it, applied = true) }, false, at, at)
                    }
                    drainDone = true
                    continue
                }
                if (nextPost == null || stopAtRelMs <= nextPost.relMs) {
                    val at = maxOf(clock.ms, stopAtRelMs)
                    clock.ms = at
                    feedToSamples(stopSamples)
                    session.requestStop(at)
                    stopIssuedAt = at
                    continue
                }
                postIdx++
                if (nextPost.relMs <= clock.ms) continue
                clock.ms = nextPost.relMs
                feedToSamples(nextPost.captured)
                val plan = session.onTick()
                if (plan == null) continue
                val read = session.readWindowPcmDetailed(plan.wsSample, plan.weSample, plan.padSamples)
                val look = lookup(plan.wsSample, plan.weSample, plan.padSamples, plan.passIndex)
                if (look.detail != null) missing.add(look.detail)
                if (look.decode == null) {
                    missingStopped = true
                    missingStopGeometry = look.detail
                    break
                }
                val costMs = maxOf(1L, Math.round(look.costS * 1000.0))
                inFlight = InFlight(plan, look.decode, read, look, clock.ms, maxOf(clock.ms + 1, clock.ms + costMs))
                continue
            }
            // Parar já pedido: elos FINAL_STOP livres até fechar, relógio R1.
            feedToSamples(stopSamples)
            val plan = session.onTick()
            if (plan != null) {
                val read = session.readWindowPcmDetailed(plan.wsSample, plan.weSample, plan.padSamples)
                val look = lookup(plan.wsSample, plan.weSample, plan.padSamples, plan.passIndex)
                if (look.detail != null) missing.add(look.detail)
                if (look.decode == null) {
                    missingStopped = true
                    missingStopGeometry = look.detail
                    break
                }
                val costMs = maxOf(1L, Math.round(look.costS * 1000.0))
                inFlight = InFlight(plan, look.decode, read, look, clock.ms, maxOf(clock.ms + 1, clock.ms + costMs))
                continue
            }
            if (session.isStopRequested() && session.isFinalApplied()) break
            clock.ms += 50L
            if (clock.ms > stopAtRelMs + 60_000L) break
        }
        val leftover = inFlight
        if (leftover != null) {
            clock.ms = leftover.dueMs
            val outcome = session.onPassCompleted(leftover.plan, leftover.decode, decodeStartedAtMs = leftover.startMs)
            record(leftover.plan, leftover.decode, leftover.look, outcome, false, leftover.startMs, leftover.dueMs)
            inFlight = null
        }
        val receipt = session.finalize()
        val terminal = session.terminalOrNull() ?: JobTerminalState.ERROR
        val state = session.committer.state
        val traces = session.traces
        val wallS = (System.nanoTime() - wallStart) / 1e9
        val finalLinks = traces.filter { it.reason == Reason.FINAL_STOP }
        val lastFinal = finalLinks.lastOrNull()
        val finalMaxLinkS = finalLinks.maxOfOrNull { (it.weSample - it.wsSample) / 16000.0 } ?: 0.0
        val maxWindowS = traces.maxOfOrNull { (it.weSample - it.wsSample) / 16000.0 } ?: 0.0

        val out = JSONObject()
        out.put("cell", id)
        out.put("profile", profile.wire)
        out.put("phase_ms", phaseMs)
        out.put("source_jsonl", f.path)
        out.put("source_gen", gen)
        out.put("pcm", pcmFile.path)
        out.put("pcm_sha256", pcmSha)
        out.put("stop_ms", stopMs)
        out.put("stop_policy", "recibo: final_audio_end_s (Parar da sessão gravada)")
        out.put("missing_policy", missingPolicy)
        out.put("catch_up_max_ms", catchUpMaxMs)
        out.put("variant", variantName)
        out.put("captured_rule", cell.optString("captured_rule", "receipt"))
        out.put("eof_drain", eofDrain)
        out.put("route_ms", 1131)
        out.put("clock", "virtual R1: custo por passada = decode_s medido no aparelho (geometria exata); estimado = proporcional à janela coberta")
        out.put("passes_completed", passesCompleted)
        out.put("passes_exact", exactCount)
        out.put("passes_estimated", estimatedCount)
        out.put("estimada_fracao", if (passesCompleted > 0) estimatedCount.toDouble() / passesCompleted.toDouble() else 0.0)
        out.put("sem_decode_do_aparelho", JSONArray().also { arr -> for (m in missing) arr.put(m) })
        out.put("parada_em_sem_decode", missingStopped)
        out.put("geometria_sem_decode_parada", missingStopGeometry ?: JSONObject.NULL)
        out.put("repeated_geometry", repeatedGeometry)
        out.put("max_window_s", maxWindowS)
        out.put("final_pass_count", finalLinks.size)
        out.put("final_pass_s", lastFinal?.let { (it.weSample - it.wsSample) / 16000.0 } ?: JSONObject.NULL)
        out.put("final_max_link_s", finalMaxLinkS)
        out.put("final_pass_ws_s", lastFinal?.let { it.wsSample / 16000.0 } ?: JSONObject.NULL)
        out.put("final_pass_we_s", lastFinal?.let { it.weSample / 16000.0 } ?: JSONObject.NULL)
        out.put("cauda_max_link_s", finalMaxLinkS)
        out.put("click_to_terminal_s", receipt.clickToTerminalS)
        out.put("final_audio_end_s", receipt.finalAudioEndSample?.let { it / 16000.0 } ?: JSONObject.NULL)
        out.put("final_window_end_s", receipt.finalWindowEndSampleExact?.let { it / 16000.0 } ?: JSONObject.NULL)
        out.put("final_window_end_sample", receipt.finalWindowEndSampleExact ?: JSONObject.NULL)
        out.put("final_reason", receipt.finalPassReason ?: JSONObject.NULL)
        out.put("final_pass_seq", receipt.finalPassSeq)
        out.put("final_pass_pad_ms", receipt.finalPassPadMs)
        out.put("final_audio_end_sample", receipt.finalAudioEndSample ?: JSONObject.NULL)
        out.put("coverage_gaps", receipt.coverageGap)
        out.put("lost_samples", receipt.lostSamples)
        out.put("uncovered_samples", session.uncoveredSamples())
        out.put("decode_failures", session.decodeFailureCount())
        out.put("preemptions", session.preemptionCount())
        out.put("counters", stateCounters(state, terminal))
        out.put("texts", JSONObject()
            .put("committed", session.committedText())
            .put("forced", session.forcedText())
            .put("provisional", session.provisionalText())
            .put("final", session.finalText())
            .put("display", session.displayText())
            .put("ordered_publication", session.orderedPublication().text()))
        out.put("cadence", JSONArray().also { arr ->
            for (c in session.cadence.entries) arr.put(
                JSONObject().put("pass", c.passIndex).put("profile", c.profile).put("step_ms", c.stepMs)
                    .put("adjusted_by", c.adjustedBy ?: JSONObject.NULL).put("reason", c.reason)
                    .put("thermal_status", c.thermalStatus).put("headroom", c.headroom ?: JSONObject.NULL)
                    .put("skin_c", c.skinC ?: JSONObject.NULL),
            )
        })
        out.put("passes_detail", detail)
        out.put("final_links", JSONArray().also { arr ->
            for (tr in finalLinks) arr.put(
                JSONObject().put("pass", tr.passIndex).put("ws_sample", tr.wsSample).put("we_sample", tr.weSample)
                    .put("s", (tr.weSample - tr.wsSample) / 16000.0).put("pad_samples", tr.padSamples)
                    .put("decode_s", tr.decodeS), 
            )
        })
        out.put("traces", JSONArray().also { arr -> for (tr in traces) arr.put(traceJson(tr)) })
        out.put("pass_deltas", JSONArray(passLog))
        out.put("receipt", JSONObject()
            .put("terminal", receipt.terminal.wire)
            .put("committed_words", receipt.committedWords)
            .put("forced_words", receipt.forcedWords)
            .put("unresolved", receipt.unresolvedDropped)
            .put("final_prefix_reemit_dropped", receipt.finalPrefixReemitDropped)
            .put("inflight_at_click", receipt.inflightAtClick)
            .put("inflight_reason", receipt.inflightReason)
            .put("stop_final_reason_ok", receipt.stopFinalReasonOk))
        out.put("bench_wall_s", wallS)
        out.put("verifier", JSONObject()
            .put("committed_rewrites", committedRewrites)
            .put("order_violations", orderViolations)
            .put("order_violations_tol1000ms", orderViolationsTol)
            .put("max_order_backtrack_ms", maxOrderBacktrackMs)
            .put("committed_order_violations", committedOrderViolations)
            .put("committed_order_violations_tol1000ms", committedOrderViolationsTol)
            .put("forced_order_violations", forcedOrderViolations)
            .put("forced_publication_violations", forcedPublicationViolations)
            .put("terminal", terminal.wire)
            .put("forced_gt_0", state.forced.isNotEmpty())
            .put("partial_honest", !state.forced.isNotEmpty() || terminal == JobTerminalState.PARTIAL))
        return out
    }

    @Test
    fun rodaReplayContrafactual() {
        val manifestPath = System.getenv("ASW5L_REPLAY_MANIFEST") ?: System.getenv("ASW5K_REPLAY_MANIFEST") ?: return
        val outPath = System.getenv("ASW5L_REPLAY_OUT") ?: System.getenv("ASW5K_REPLAY_OUT") ?: error("ASW5L_REPLAY_OUT ausente")
        val manifest = JSONObject(File(manifestPath).readText(Charsets.UTF_8))
        val cells = manifest.optJSONArray("cells") ?: JSONArray()
        val outFile = File(outPath).also { it.parentFile?.mkdirs() }
        val outRoot = File(outFile.parentFile ?: File("."), "work")
        val result = JSONArray()
        val root = JSONObject()
            .put("rodada", manifest.optString("rodada", "ASW5K"))
            .put("manifest", manifestPath)
        for (i in 0 until cells.length()) {
            val cell = cells.optJSONObject(i) ?: continue
            val id = cell.optString("id", "cell-$i")
            val o = try {
                runCell(cell, outRoot)
            } catch (t: Throwable) {
                System.err.println("ASW5K_ERRO $id: $t")
                t.printStackTrace()
                JSONObject().put("cell", id).put("error", t.toString())
            }
            result.put(o)
            root.put("cells", result)
            outFile.writeText(root.toString(2) + "\n", Charsets.UTF_8)
            if (o.has("error")) {
                println("ASW5K_CELULA $id ERRO=${o.getString("error")}")
            } else {
                println(
                    "ASW5K_CELULA $id term=${o.optJSONObject("counters")?.optString("terminal")} " +
                        "passes=${o.optInt("passes_completed")} exact=${o.optInt("passes_exact")} " +
                        "est=${o.optInt("passes_estimated")} maxwin=${o.optDouble("max_window_s")} " +
                        "cauda=${o.optDouble("cauda_max_link_s")} click=${o.optDouble("click_to_terminal_s")} " +
                        "committed=${o.optJSONObject("counters")?.optInt("committed_words")} " +
                        "forced=${o.optJSONObject("counters")?.optInt("forced_words")} " +
                        "unres=${o.optJSONObject("counters")?.optInt("unresolved")}",
                )
            }
        }
        println("ASW5K_FIM cells=${result.length()}")
    }
}
