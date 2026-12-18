/*
 * ASW4 - ORACULO DE REFERENCIA (so teste): copia VERBATIM da linha PC.
 * Origem: harness-fix2\AsW3FReplayMain.kt
 * SHA-256: AF1F05849D08C7E83E62F8FC53A9CB8534A13495299BCF853081CAB330BC3DAA
 * Nenhuma regra alterada; serve para o teste diferencial rodar o nucleo de referencia.
 */
package sig2.asw1

/**
 * ASW1Y (isolado, so PC) -- harness de alimentacao com bracos de decode
 * (B0 controle, B1 prompt pos-trim causal, B2 -nf) e modo "Parar" de cache
 * para a Fase A. Base: harness ASW1W selado; o NUCLEO (Contract/Simulator)
 * e identico ao selado; so o harness de decode e novo.
 * Nenhuma regra do nucleo aqui (so agendamento/saida/decoder).
 */
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * ASW1Y B1: prompt = ultimas <=20 palavras de st.committed com
 * approxEndSample ESTRITAMENTE menor que o inicio da janela, respeitando
 * <=32 tokens por estimativa conservadora ceil(chars/4) (min 1). Nunca usa
 * provisorio, forced[], texto dentro da janela ou referencia. Sem texto
 * confirmado anterior a janela, nao ha prompt.
 */
const val ASW1Y_PROMPT_RULE =
    "B1: ultimas <=20 palavras de st.committed com approxEndSample < windowStartSample; " +
    "estimativa de tokens ceil(len(surface)/4), min 1, teto 32; sem committed anterior a janela " +
    "nao ha prompt; nunca provisorio, forced[], texto dentro da janela ou referencia."

fun asw1yPromptTokens(surface: String): Int = maxOf(1, (surface.length + 3) / 4)

fun asw1yPrompt(st: StreamState, wsSample: Long): String {
    val picked = ArrayDeque<String>()
    var tokens = 0
    for (w in st.committed.asReversed()) {
        if (w.approxEndSample >= wsSample) continue
        val t = asw1yPromptTokens(w.surface)
        if (picked.size + 1 > 20 || tokens + t > 32) break
        picked.addFirst(w.surface)
        tokens += t
    }
    return picked.joinToString(" ")
}

fun asw1ySha16(s: String): String {
    val md = MessageDigest.getInstance("SHA-256")
    val d = md.digest(s.toByteArray(Charsets.UTF_8))
    return d.take(8).joinToString("") { String.format("%02x", it) }
}

/**
 * Cache ASW1Y por parametros. A chave logica inclui audio, coordenadas,
 * binario, modelo, parametros de decode, braco e TEXTO EXATO do prompt;
 * o arquivo guarda o prompt, a regra, o braco e os parametros. Cada braco
 * tem diretorio proprio (nenhum reaproveitamento de cache de outro braco).
 * B0 pode semear-se dos fixtures ASW1W/ASW1X ja verificados (mesmo comando,
 * mesmo binario/modelo/threads, sem prompt, sem -nf), registrando a origem.
 */
interface FinalPadDecoder : Asw2Decoder {
    fun decodeFinalPadded(ws: Long, weLogical: Long, declaredLevel: String, prompt: String?, padSamples: Long,
                          padDecode: (Long, Long, String, String?) -> DecodeOut): DecodeOut
}

class CacheDecoderY(
    private val inner: Asw2Decoder,
    private val cacheDir: File,
    private val audioId: String,
    private val modelId: String,
    private val level: String,
    private val binTag: String,
    private val modelTag: String,
    private val paramsTag: String,
    private val arm: String,
    private val promptRule: String,
    private val legacyDir: File? = null,
) : FinalPadDecoder {
    override val telem = mutableListOf<Asw2Telem>()
    private val legacyEnabled = arm == "B0" && legacyDir != null

    private fun fileName(ws: Long, we: Long, prompt: String): String {
        val base = listOf(audioId, modelId, level, arm, binTag, modelTag, paramsTag).joinToString("__")
        val ph = asw1ySha16(prompt)
        return "${base}__p${ph}__${ws / 16}_${we / 16}.json"
    }

    private fun legacyFile(ws: Long, we: Long): File? {
        val dir = legacyDir ?: return null
        return File(dir, "${audioId}__${modelId}__${level}__${ws / 16}_${we / 16}.json")
    }

    private fun readPrompt(f: File): String {
        val txt = f.readText(Charsets.UTF_8)
        val re = Regex("\\\"prompt\\\"\\s*:\\s*\\\"((?:[^\\\"\\\\]|\\\\.)*)\\\"")
        val m = re.find(txt) ?: return ""
        return asw1rUnescape(m.groupValues[1])
    }

    private fun cacheText(ws: Long, we: Long, prompt: String, origin: String, out: DecodeOut): String {
        val key = audioId + "__" + modelId + "__" + level + "__" + arm + "__" + binTag + "__" + modelTag + "__" + paramsTag
        return "{\"key\":\"" + asw2JsonEscape(key) + "\",\"prompt\":\"" + asw2JsonEscape(prompt) +
            "\",\"promptRule\":\"" + asw2JsonEscape(promptRule) + "\",\"arm\":\"" + asw2JsonEscape(arm) +
            "\",\"params\":\"" + asw2JsonEscape(paramsTag) + "\",\"promptSha16\":\"" + asw1ySha16(prompt) +
            "\",\"wsMs\":" + (ws / 16) + ",\"weMs\":" + (we / 16) +
            ",\"origin\":\"" + origin + "\",\"words\":[" +
            out.words.joinToString(",") { "\"" + asw2JsonEscape(it) + "\"" } +
            "],\"segments\":[" + asw1rTriplesJson(out.segments) +
            "],\"wordTimes\":[" + asw1rTriplesJson(out.wordTimes) + "]}"
    }

    override fun decode(ws: Long, we: Long, declaredLevel: String): DecodeOut = decodePrompt(ws, we, declaredLevel, null)

    override fun decodePrompt(ws: Long, we: Long, declaredLevel: String, prompt: String?): DecodeOut {
        val p = prompt ?: ""
        val f = File(cacheDir, fileName(ws, we, p))
        var hit = asw1rReadCache(f)
        var origin = "CACHE"
        if (hit == null && legacyEnabled) {
            val lf = legacyFile(ws, we)
            if (lf != null && lf.exists()) {
                val lh = asw1rReadCache(lf)
                if (lh != null) {
                    hit = lh
                    origin = "CACHE-B0-LEGACY"
                }
            }
        }
        if (hit != null) {
            f.parentFile?.mkdirs()
            f.writeText(cacheText(ws, we, p, origin, hit), Charsets.UTF_8)
            telem.add(Asw2Telem(telem.size, ws / 16, we / 16, 0, declaredLevel, hit.words.size, hit.segments.size,
                false, 0, origin, true, hit.wordTimes.size, arm, p, promptRule, paramsTag, f.name))
            return hit
        }
        val out = inner.decodePrompt(ws, we, declaredLevel, if (p.isEmpty()) null else p)
        val last = inner.telem.lastOrNull()
        f.parentFile?.mkdirs()
        f.writeText(cacheText(ws, we, p, "NEW-INFERENCE", out), Charsets.UTF_8)
        File(cacheDir, "cache-index.jsonl").appendText(
            "{\"key\":\"" + asw2JsonEscape(audioId + "__" + modelId + "__" + level + "__" + arm) +
                "\",\"wsMs\":" + (ws / 16) + ",\"weMs\":" + (we / 16) + ",\"origin\":\"NEW-INFERENCE\"," +
                "\"nWords\":" + out.words.size + ",\"nSegs\":" + out.segments.size +
                ",\"nWordTimes\":" + out.wordTimes.size + ",\"promptSha16\":\"" + asw1ySha16(p) + "\"}\n",
            Charsets.UTF_8)
        telem.add(Asw2Telem(telem.size, ws / 16, we / 16, last?.wallMs ?: 0L, declaredLevel, out.words.size,
            out.segments.size, last?.wordFallback ?: false, last?.rc ?: -1, last?.note ?: "", false,
            out.wordTimes.size, arm, p, promptRule, paramsTag, f.name))
        return out
    }

    private fun cacheTextPad(ws: Long, wePad: Long, prompt: String, origin: String, out: DecodeOut, padSamples: Long): String {
        val key = audioId + "__" + modelId + "__" + level + "__" + arm + "__" + binTag + "__" + modelTag + "__" + paramsTag
        return "{\"key\":\"" + asw2JsonEscape(key) + "\",\"prompt\":\"" + asw2JsonEscape(prompt) +
            "\",\"promptRule\":\"" + asw2JsonEscape(promptRule) + "\",\"arm\":\"" + asw2JsonEscape(arm) +
            "\",\"params\":\"" + asw2JsonEscape(paramsTag) + "\",\"promptSha16\":\"" + asw1ySha16(prompt) +
            "\",\"wsMs\":" + (ws / 16) + ",\"weMs\":" + (wePad / 16) + ",\"padMs\":" + padSamples +
            ",\"origin\":\"" + origin + "\",\"words\":[" +
            out.words.joinToString(",") { "\"" + asw2JsonEscape(it) + "\"" } +
            "],\"segments\":[" + asw1rTriplesJson(out.segments) +
            "],\"wordTimes\":[" + asw1rTriplesJson(out.wordTimes) + "]}"
    }

    override fun decodeFinalPadded(ws: Long, weLogical: Long, declaredLevel: String, prompt: String?, padSamples: Long,
                                   padDecode: (Long, Long, String, String?) -> DecodeOut): DecodeOut {
        val p = prompt ?: ""
        val wePad = weLogical + padSamples
        val f = File(cacheDir, fileName(ws, wePad, p))
        var hit = asw1rReadCache(f)
        var origin = "CACHE"
        if (hit == null) {
            val out = padDecode(ws, weLogical, declaredLevel, prompt)
            f.parentFile?.mkdirs()
            f.writeText(cacheTextPad(ws, wePad, p, "NEW-INFERENCE-PAD" + (padSamples / 16), out, padSamples), Charsets.UTF_8)
            File(cacheDir, "cache-index.jsonl").appendText(
                "{\"key\":\"" + asw2JsonEscape(audioId + "__" + modelId + "__" + level + "__" + arm) +
                    "\",\"wsMs\":" + (ws / 16) + ",\"weMs\":" + (wePad / 16) + ",\"origin\":\"NEW-INFERENCE-PAD" +
                    (padSamples / 16) + "\",\"nWords\":" + out.words.size + ",\"nSegs\":" + out.segments.size +
                    ",\"nWordTimes\":" + out.wordTimes.size + ",\"padMs\":" + padSamples + "}\n", Charsets.UTF_8)
            telem.add(Asw2Telem(telem.size, ws / 16, wePad / 16, 0, declaredLevel, out.words.size, out.segments.size,
                false, 0, "NEW-INFERENCE-PAD" + (padSamples / 16), false, out.wordTimes.size, arm, p, promptRule, paramsTag, f.name))
            return out
        }
        f.parentFile?.mkdirs()
        f.writeText(cacheTextPad(ws, wePad, p, origin, hit, padSamples), Charsets.UTF_8)
        telem.add(Asw2Telem(telem.size, ws / 16, wePad / 16, 0, declaredLevel, hit.words.size, hit.segments.size,
            false, 0, origin, true, hit.wordTimes.size, arm, p, promptRule, paramsTag, f.name))
        return hit
    }

    override fun close() { inner.close() }
}

// ---- ASW3E: relogio R1 e estagios (so harness; o nucleo fica intocado) ----
val ASW3E_R1_POINTS = doubleArrayOf(2.0, 0.760, 4.0, 0.835, 6.0, 0.944, 8.0, 0.961, 12.0, 1.064)

fun asw3eR1Clock(windowS: Double): Double {
    if (windowS <= 2.0) return 0.760
    if (windowS >= 12.0) return 1.064 + (windowS - 12.0) * ((1.064 - 0.961) / 4.0)
    for (i in 1 until 5) {
        val hi = ASW3E_R1_POINTS[2 * i]
        if (windowS <= hi) {
            val lo = ASW3E_R1_POINTS[2 * (i - 1)]
            val ylo = ASW3E_R1_POINTS[2 * (i - 1) + 1]
            val yhi = ASW3E_R1_POINTS[2 * i + 1]
            return ylo + (yhi - ylo) * (windowS - lo) / (hi - lo)
        }
    }
    return 1.064
}

fun asw3eTdec(clockMode: String, profile: String, windowS: Double): Double {
    if (clockMode == "R1") return asw3eR1Clock(windowS)
    return if (profile == "SLOW") 0.9 + 0.30 * windowS else 0.35 + 0.05 * windowS
}

fun makeFinalPadDecode(pcm: ShortArray, cli: String, model: String, threads: Int, workDir: File, padSamples: Long): (Long, Long, String, String?) -> DecodeOut {
    return { ws, weLogical, lvl, prompt ->
        val real = (weLogical - ws).toInt().coerceAtLeast(0)
        val buf = ShortArray(real + padSamples.toInt())
        for (ii in 0 until real) buf[ii] = pcm[(ws + ii).toInt()]
        val innerPad = WhisperCliDecoder(buf, cli, model, threads, workDir)
        innerPad.decodePrompt(0L, buf.size.toLong(), lvl, prompt)
    }
}

data class AsW3eAfter(
    val committed: String, val forced: String, val provisional: String, val pendingDiv: List<String>,
)

data class AsW3eReplayResult(
    val traces: List<ReplayTrace>, val after: List<AsW3eAfter>, val st: StreamState, val ledger: CoverageLedger,
    val finalWsSample: Long = 0L, val finalWeSample: Long = 0L,
)

// ASW1Z: instrumentacao de agenda (ablation congelada): registra chamadas ao agendador
// separateUnconfirmedBefore feitas pelo harness vivo (pass index + limite).
var asw1zSchedLog: MutableList<String>? = null

fun asw3eReplay(
    pcmSamples: Long, profile: String, declaredLevel: String, decoder: Asw2Decoder, pcm: ShortArray,
    phaseMs: Long = 500, stepOverrideS: Double = 0.0,
    arm: String = "B0", stopAtS: Double? = null,
    clockMode: String = "ASW1", thermalT1S: Double? = null, thermalT2S: Double? = null,
    thermalStep1S: Double = 1.75, thermalStep2S: Double = 2.5,
    finalPadSamples: Long = 0L,
    finalPadDecode: ((Long, Long, String, String?) -> DecodeOut)? = null,
    /** ASW5E §2.1 — teto de janela da rota (ms); a final é encadeada. */
    routeCapMs: Long? = null,
): AsW3eReplayResult {
    val st = StreamState()
    st.spoolCapBytes = Pcm.SPOOL_CAP_BYTES
    val capSamples = routeCapMs?.takeIf { it > 0L }?.times(16L)
    fun tdec(windowS: Double): Double = asw3eTdec(clockMode, profile, windowS)
    fun decodePass(ws: Long, we: Long, finalPass: Boolean, prompt: String?): DecodeOut {
        return if (finalPass && finalPadSamples > 0 && decoder is FinalPadDecoder && finalPadDecode != null)
            decoder.decodeFinalPadded(ws, we, declaredLevel, prompt, finalPadSamples, finalPadDecode)
        else decoder.decodePrompt(ws, we, declaredLevel, prompt)
    }
    val after = mutableListOf<AsW3eAfter>()
    var t = 0.0
    var workerFree = 0.0
    var tdecHat = tdec(4.0)
    var analysedEnd = 0L
    var schedWs = 0L
    var firstTrigger = true
    var wallSeq = 0
    val traces = mutableListOf<ReplayTrace>()
    val ledger = CoverageLedger()
    data class Pend(val effS: Double, val startS: Double, val endS: Double, val inp: PassInput, val after: (PassResult) -> Unit)
    val pendings = mutableListOf<Pend>()
    fun firePendings(upToS: Double) {
        val due = pendings.filter { it.effS <= upToS + 1e-9 }.sortedBy { it.effS }
        if (due.isEmpty()) return
        pendings.removeAll(due)
        for (pd in due) {
            val prevB = st.prevTail.map { it.surface }.joinToString(" ")
            val prevSpans = st.prevTail.toList()
            val commBefore = st.committed.size
            LoopDiag.path = pd.inp.reason.name
            LoopDiag.passSeq = traces.size
            val r = onPass(st, pd.inp)
            val dSpans = st.committed.subList(minOf(commBefore, st.committed.size), st.committed.size).toList()
            pd.after(r)
            traces.add(ReplayTrace(wallSeq++, pd.startS, pd.endS, pd.effS, pd.inp.wsSample / 16, pd.inp.weSample / 16, pd.inp.reason.name, r.kCommit, r.trim?.div(16), r.stall, r.level, (pd.inp.weSample - pd.inp.wsSample) / 16000.0, st.committed.size, st.pendingDiv.size + st.prevTail.size, prevB, pd.inp.words.joinToString(" "), r.delta.joinToString(" "), dSpans, prevSpans, r.ratio, r.cutAmbiguous, r.bridgePoolSize, r.bridgeCut))
            after.add(AsW3eAfter(r.committedText, r.forcedText, r.provisionalText, r.pendingDiv))
        }
    }
    var catchup = false
    var guard = 0
    val stopMode = stopAtS != null
    var stopDone = false
    var finalWsSample = 0L
    var finalWeSample = 0L
    var finalAudioEndSample = -1L
    while ((t < pcmSamples / 16000.0 || (stopMode && !stopDone && finalAudioEndSample > analysedEnd)) && guard < 100000) {
        guard++
        t += 0.25
        firePendings(t)
        val stopAlcancado = stopMode && t >= stopAtS!! - 1e-9
        val captured = minOf(pcmSamples, (t * 16000).toLong())
        if (stopAlcancado && finalAudioEndSample < 0L) finalAudioEndSample = captured
        val lagS = (captured - analysedEnd) / 16000.0
        if (lagS > 20) catchup = true
        if (catchup && lagS < 6) catchup = false
        // ASW5E §2.1: com teto de rota, janela de teto já analisada não prende a agenda.
        if (capSamples != null && schedWs + capSamples <= analysedEnd) schedWs = analysedEnd
        val stepS = when {
            thermalT1S != null && t >= thermalT1S ->
                if (thermalT2S != null && t >= thermalT2S) thermalStep2S else thermalStep1S
            stepOverrideS > 0.0 -> stepOverrideS
            else -> Governor.stepSeconds(tdecHat)
        }
        val needS = stepS + if (firstTrigger) phaseMs / 1000.0 else 0.0
        val isFinal = stopAlcancado
        val haTrabalho = if (isFinal) finalAudioEndSample > analysedEnd else captured - analysedEnd >= needS * 16000
        if (t >= workerFree && haTrabalho && captured > analysedEnd) {
            firstTrigger = false
            val reasonNow = if (isFinal) Reason.FINAL_STOP else Reason.STREAMING
            var finalChunkLast = false
            if (catchup && !isFinal) {
                val catchWinBase = minOf(32000L, 12000L + st.ceilingDeferEpisode * 2000L)
                val catchWinMs = if (routeCapMs != null && routeCapMs > 0L) minOf(catchWinBase, routeCapMs) else catchWinBase
                val blkEnd = minOf(schedWs + catchWinMs * 16L, captured)
                val promptNow = if (arm == "B1") asw1yPrompt(st, schedWs) else null
                val dout = decodePass(schedWs, blkEnd, isFinal, promptNow); val words = dout.words; val segs = dout.segments
                val inp = PassInput(wsSample = schedWs, weSample = blkEnd, words = words, segments = segs, reason = reasonNow, declaredLevel = declaredLevel, decodeEndSample = blkEnd, decodeHadPad = isFinal, wordTimes = dout.wordTimes, evidence = asw1rVadEvidence(pcm, schedWs, blkEnd), evidenceAbs = asw1zSilenceAbs(pcm, schedWs, blkEnd))
                if (isFinal) { finalWsSample = inp.wsSample; finalWeSample = inp.weSample }
                val td = tdec(catchWinMs / 1000.0)
                val wsBefore = schedWs
                val after: (PassResult) -> Unit = { r ->
                    analysedEnd = maxOf(analysedEnd, blkEnd)
                    ledger.addAnalysed(inp.wsSample, blkEnd)
                    var desired = if (blkEnd < captured) blkEnd - 2000L * 16L else st.ws
                    if (r.trim != null) desired = maxOf(desired, r.trim)
                    var nw = desired
                    val firstUnc = if (declaredLevel == "NONE") null else earliestUnconfirmedStart(st)
                    if (r.deferred) {
                        nw = wsBefore
                    } else if (firstUnc != null && desired > firstUnc) {
                        if (firstUnc > wsBefore) { nw = firstUnc; st.schedDeferredAdvances += 1 }
                        else {
                            asw1zSchedLog?.add("${traces.size}\t$desired")
                            val sepMoved = separateUnconfirmedBefore(st, desired, "?", Mutant.NONE, inp.evidenceAbs)
                            val nowFirst = earliestUnconfirmedStart(st)
                            val provNow = st.pendingDiv + st.prevTail
                            val presentNow = provNow.isNotEmpty() && provNow.any { cw ->
                                words.any { Contract.wordsAgree(cw.norm, Contract.norm(it)) }
                            }
                            // ASW1W SS2.3: provisorio retido so com presenca >=3 sem token
                            // estende o limite de adiamento (pre-registrado: 16).
                            val deferMax = if (provNow.any { presenceWithoutToken(st, it) })
                                Contract.CEILING_DEFER_PRESENCE_MAX else Contract.CEILING_DEFER_MAX
                            nw = when {
                                sepMoved == 0 && nowFirst != null && nowFirst <= desired && presentNow &&
                                    st.ceilingDeferEpisode < deferMax -> {
                                    st.ceilingDeferred += 1; st.ceilingDeferEpisode += 1; wsBefore
                                }
                                nowFirst == null || nowFirst > desired -> desired
                                nowFirst > wsBefore -> { st.schedDeferredAdvances += 1; nowFirst }
                                else -> desired
                            }
                        }
                    }
                    schedWs = nw
                }
                pendings.add(Pend(t + td, t, t + td, inp, after))
                tdecHat = Governor.updateHat(tdecHat, td); workerFree = t + td
            } else {
                val capBase = if (st.ceilingDeferEpisode > 0) 32000L else 16000L
                val capMs = if (routeCapMs != null && routeCapMs > 0L) minOf(capBase, routeCapMs) else capBase
                val we = if (isFinal) {
                    val fimFinal = finalAudioEndSample
                    val cap = capSamples
                    if (cap != null && schedWs + cap < fimFinal) schedWs + cap else fimFinal
                } else if (captured - schedWs > capMs * 16L) minOf(captured, schedWs + capMs * 16L) else captured
                if (!isFinal && we <= analysedEnd) continue
                finalChunkLast = isFinal && we >= finalAudioEndSample
                val promptNow = if (arm == "B1") asw1yPrompt(st, schedWs) else null
                val dout = decodePass(schedWs, we, isFinal, promptNow); val words = dout.words; val segs = dout.segments
                val inp = PassInput(wsSample = schedWs, weSample = we, words = words, segments = segs, reason = reasonNow, declaredLevel = declaredLevel, decodeEndSample = we, decodeHadPad = finalChunkLast, wordTimes = dout.wordTimes, evidence = asw1rVadEvidence(pcm, schedWs, we), evidenceAbs = asw1zSilenceAbs(pcm, schedWs, we))
                if (isFinal) { finalWsSample = inp.wsSample; finalWeSample = inp.weSample }
                val td = tdec((we - inp.wsSample) / 16000.0)
                val after: (PassResult) -> Unit = { r ->
                    analysedEnd = maxOf(analysedEnd, we)
                    ledger.addAnalysed(inp.wsSample, we)
                    if (isFinal && !finalChunkLast) {
                        // elo intermediário da final encadeada (ASW5E §2.1)
                        schedWs = we
                    } else {
                        schedWs = r.trim ?: st.ws
                    }
                }
                pendings.add(Pend(t + td, t, t + td, inp, after))
                tdecHat = Governor.updateHat(tdecHat, td); workerFree = t + td
            }
            if (isFinal && finalChunkLast) { stopDone = true; break }
        }
        // ASW1Y "Parar": no modo cache, o clique e um tick com passe agendado
        // (janela nao tarpada); se o tick passar sem agendar, para e registra.
        // ASW5E: com final encadeada, o laço continua até o último elo.
    }
    firePendings(Double.MAX_VALUE)
    // dreno: blocos de 12 s, ultimo FINAL_STOP (como simulate)
    var drainWs = schedWs
    guard = 0
    var finalDone = false
    // ASW1R: o dreno SEMPRE fecha com um FINAL_STOP, mesmo se as pendentes
    // ja cobriram ate o EOF (antes: sem FINAL, finalize contava a cauda).
    // ASW1Y: no modo Parar-por-cache o passe FINAL_STOP ja foi agendado no
    // clique (janela do controle, cache hit); nao se drena de novo.
    while (!stopMode && !finalDone && guard < 1000) {
        if (drainWs >= pcmSamples) break
        guard++
        val blkEnd = minOf(drainWs + 12000L * 16L, pcmSamples)
        val last = blkEnd >= pcmSamples
        val promptNow = if (arm == "B1") asw1yPrompt(st, drainWs) else null
        val dout = decodePass(drainWs, blkEnd, last, promptNow); val words = dout.words; val segs = dout.segments
        val inp = PassInput(wsSample = drainWs, weSample = blkEnd, words = words, segments = segs, reason = if (last) Reason.FINAL_STOP else Reason.STREAMING, declaredLevel = declaredLevel, decodeEndSample = blkEnd, decodeHadPad = last, wordTimes = dout.wordTimes, evidence = asw1rVadEvidence(pcm, drainWs, blkEnd), evidenceAbs = asw1zSilenceAbs(pcm, drainWs, blkEnd))
        if (last) { finalWsSample = inp.wsSample; finalWeSample = inp.weSample }
        val prevB = st.prevTail.map { it.surface }.joinToString(" ")
        val prevSpans = st.prevTail.toList()
        val commBefore = st.committed.size
        LoopDiag.path = inp.reason.name
        LoopDiag.passSeq = traces.size
        val r = onPass(st, inp)
        val dSpans = st.committed.subList(minOf(commBefore, st.committed.size), st.committed.size).toList()
        traces.add(ReplayTrace(wallSeq++, t, t, t, drainWs / 16, blkEnd / 16, inp.reason.name, r.kCommit, r.trim?.div(16), r.stall, r.level, (blkEnd - drainWs) / 16000.0, st.committed.size, st.pendingDiv.size + st.prevTail.size, prevB, inp.words.joinToString(" "), r.delta.joinToString(" "), dSpans, prevSpans, r.ratio, r.cutAmbiguous, r.bridgePoolSize, r.bridgeCut))
        after.add(AsW3eAfter(r.committedText, r.forcedText, r.provisionalText, r.pendingDiv))
        ledger.addAnalysed(drainWs, blkEnd)
        analysedEnd = maxOf(analysedEnd, blkEnd)
        if (last) { finalDone = true; break }
        var nd = maxOf(blkEnd - 2000L * 16L, r.trim ?: 0L)
        val firstUncD = if (declaredLevel == "NONE") null else earliestUnconfirmedStart(st)
        drainWs = when {
            r.trim != null -> nd
            firstUncD != null && firstUncD > drainWs && firstUncD < nd -> { st.schedDeferredAdvances += 1; firstUncD }
            else -> { if (declaredLevel != "NONE") { asw1zSchedLog?.add("${traces.size}\t$nd"); separateUnconfirmedBefore(st, nd, "?", Mutant.NONE, inp.evidenceAbs) }; nd }
        }
    }
    return AsW3eReplayResult(traces, after, st, ledger, finalWsSample, finalWeSample)
}

fun main(args: Array<String>) {
    val kv = mutableMapOf<String, String>()
    for (a in args) { val i = a.indexOf('='); if (i > 0) kv[a.substring(0, i)] = a.substring(i + 1) }
    fun req(k: String) = kv[k] ?: error("arg obrigatorio $k=v")
    val pcmPath = req("pcm"); val outPath = req("out"); val audioId = kv["audio"] ?: "?"
    val decoderKind = req("decoder"); val model = req("model"); val level = req("level"); val profile = kv["profile"] ?: "FAST"
    val phaseMs = (kv["phaseMs"] ?: "500").toLong()
    val clockMode = kv["clock"] ?: "ASW1"
    val agenda = kv["agenda"] ?: "G0"
    val thermalT1S = kv["thermalT1"]?.toDoubleOrNull()
    val thermalT2S = kv["thermalT2"]?.toDoubleOrNull()
    val arm = kv["arm"] ?: "B0"
    val stopAtS = kv["stopAtS"]?.toDoubleOrNull()
    val threads = (kv["threads"] ?: "8").toInt()
    val noFallback = arm == "B2"
    val promptRule = if (arm == "B1") ASW1Y_PROMPT_RULE else ""
    val binTag = kv["bintag"] ?: "bin?"
    val modelTag = kv["modeltag"] ?: "model?"
    val paramsTag = kv["params"] ?: (
        (if (decoderKind == "whisper-cli") "t$threads" else "daemon") +
            ";nf=" + (if (noFallback) "1" else "0") + ";prompt=" + (if (arm == "B1") "1" else "0"))
    val stepOverrideS = when {
        thermalT1S != null -> 0.0
        agenda == "G1" -> 1.25
        agenda == "G2" -> 1.75
        agenda == "G3" -> 2.5
        agenda == "G0" || agenda == "GT" -> 0.0
        else -> when (profile) {
            "ALT15" -> 1.5; "ALT125" -> 1.25; "ALT175" -> 1.75
            else -> kv["stepS"]?.toDoubleOrNull() ?: 0.0
        }
    }
    val workDir = File(kv["workdir"] ?: (File(outPath).parentFile.absolutePath + File.separator + "decwork"))
    workDir.mkdirs()
    val bytes = Files.readAllBytes(File(pcmPath).toPath())
    val n = bytes.size / 2
    val pcm = ShortArray(n)
    for (i in 0 until n) pcm[i] = ((bytes[2 * i].toInt() and 0xFF) or ((bytes[2 * i + 1].toInt() and 0xFF) shl 8)).toShort()
    val modelId = kv["modelid"] ?: when (decoderKind) {
        "whisper-cli" -> if (model.contains("large", true)) "cpp-large" else "cpp-tiny"
        else -> "onnx-tiny"
    }
    val inner: Asw2Decoder = when (decoderKind) {
        "whisper-cli" -> {
            val d = WhisperCliDecoder(pcm, req("cli"), model, threads, workDir, noFallback)
            d.armTag = arm; d.paramsTag = paramsTag; d.promptRuleTag = promptRule
            d
        }
        "onnx-daemon" -> OnnxDaemonDecoder(pcm, kv["python"] ?: "python", req("daemon"), model, workDir)
        else -> error("decoder desconhecido: $decoderKind")
    }
    val cacheDir = File(kv["cache"] ?: (workDir.absolutePath + File.separator + "cache-fixtures"))
    val legacyDir = kv["legacy"]?.let { File(it) }
    val schedLogPath = kv["schedlog"]
    if (schedLogPath != null) asw1zSchedLog = mutableListOf()
    val decoder: Asw2Decoder = CacheDecoderY(inner, cacheDir, audioId, modelId, level, binTag, modelTag,
        paramsTag, arm, promptRule, legacyDir)
    val tWall0 = System.nanoTime()
    val diagPath = System.getProperty("sig2.diag.loop")
    if (diagPath != null && diagPath.isNotEmpty()) LoopDiag.open(diagPath, audioId)
    val finalPadSamples = Contract.STOP_TAIL_PAD_MS * 16L
    val finalPadWork = File(workDir, "finalpad").apply { mkdirs() }
    val finalPadDecode = makeFinalPadDecode(pcm, req("cli"), model, threads, finalPadWork, finalPadSamples)
    val res = asw3eReplay(n.toLong(), profile, level, decoder, pcm, phaseMs, stepOverrideS, arm, stopAtS,
        clockMode, thermalT1S, thermalT2S, finalPadSamples = finalPadSamples, finalPadDecode = finalPadDecode)
    val traces = res.traces; val after = res.after; val st = res.st; val ledger = res.ledger
    val terminal = finalize(st, pendingSpool = 0)
    val wallTotalMs = (System.nanoTime() - tWall0) / 1000000
    decoder.close()
    if (kv["schedlog"] != null) File(kv["schedlog"]!!).writeText((asw1zSchedLog ?: emptyList()).joinToString("\n") + "\n", Charsets.UTF_8)
    val exp = exportRecord(st, terminal)
    LoopDiag.close()
    val bound = if (stopAtS != null) minOf(n.toLong(), (stopAtS * 16000).toLong()) else n.toLong()
    val finalTrace = traces.lastOrNull()
    val finalTelem = decoder.telem.lastOrNull()
    val finalPadMs = if (finalTrace?.reason == "FINAL_STOP" && finalTelem != null && finalTelem.weMs > finalTrace.weMs) finalTelem.weMs - finalTrace.weMs else 0L
    val gaps = ledger.gaps(0, bound)
    val clickToTerminal = if (stopAtS != null) {
        val lastPub = traces.maxOfOrNull { it.publishS } ?: stopAtS
        lastPub - stopAtS
    } else null
    val stopFinalReasonOk = if (stopAtS != null) traces.lastOrNull()?.reason == "FINAL_STOP" else null
    val maxWindow = traces.maxOfOrNull { it.windowS } ?: 0.0
    val firstCeiling = traces.firstOrNull { it.windowS >= 16.0 && it.trimMs == null }
    val sb = StringBuilder()
    sb.append("{\n")
    fun f(k: String, v: String) { sb.append("\"").append(k).append("\": ").append(v).append(",\n") }
    fun fs(k: String, v: String) = f(k, "\"" + asw2JsonEscape(v) + "\"")
    fs("audio", audioId); fs("decoder", decoderKind); fs("model", model); fs("levelDeclared", level); fs("profileVirtual", profile)
    fs("agenda", agenda); fs("clockMode", clockMode)
    f("thermalT1S", thermalT1S?.toString() ?: "null"); f("thermalT2S", thermalT2S?.toString() ?: "null")
    f("stepScheduleS", stepOverrideS.toString())
    fs("arm", arm); fs("promptRule", promptRule); fs("params", paramsTag); fs("binTag", binTag); fs("modelTag", modelTag)
    f("stopAtS", stopAtS?.toString() ?: "null")
    f("clickToTerminalS", clickToTerminal?.toString() ?: "null")
    f("capturedSamples", bound.toString())
    f("finalAudioEndSample", bound.toString())
    f("finalWindowStartSample", ((finalTrace?.wsMs ?: 0L) * 16L).toString())
    f("finalWindowEndSample", ((finalTrace?.weMs ?: 0L) * 16L).toString())
    f("finalWindowStartSampleExact", res.finalWsSample.toString())
    f("finalWindowEndSampleExact", res.finalWeSample.toString())
    f("finalPassPadMs", finalPadMs.toString())
    f("finalPassDecodeEndSample", ((finalTelem?.weMs ?: 0L) * 16L).toString())
    f("finalPassSeq", (finalTrace?.seq ?: -1).toString())
    fs("finalPassReason", finalTrace?.reason ?: "")
    f("finalPassCut", (finalTrace?.bridgeCut ?: -1).toString())
    f("finalPassRatio", (finalTrace?.ratio ?: -1.0).toString())
    f("finalPassKCommit", (finalTrace?.kCommit ?: -1).toString())
    f("finalPadSamplesRequested", finalPadSamples.toString())
    f("stopFinalReasonOk", stopFinalReasonOk?.toString() ?: "null")
    f("phaseMs", phaseMs.toString()); f("stepOverrideS", stepOverrideS.toString())
    fs("geometryNote", "ASW1Y: harness derivado do ASW1W selado; nucleo ASW1W identico; grade deslocada +phaseMs no primeiro disparo (janela inicial declarada, sem descarte); stepOverrideS=passo fixo quando >0 (ALT15=1,5s, ALT125=1,25s, ALT175=1,75s); adiamento estendido (16) para presenca sem token; B1 prompt pos-trim causal; B2 -nf; Parar=FINAL_STOP no clique pre-registrado (cache)")
    f("pcmSamples", n.toString()); f("durS", (n / 16000.0).toString())
    f("passes", traces.size.toString()); f("maxWindowS", maxWindow.toString())
    fs("terminal", terminal); f("terminalCount", st.terminalCount.toString())
    f("nonSpeechFiltered", st.nonSpeechFiltered.toString()); f("revisedBySubstitution", st.revisedBySubstitution.toString())
    f("bridgeEdgeReleased", st.bridgeEdgeReleased.toString())
    f("unresolvedExit", st.unresolvedExit.toString()); f("unresolvedClosurePending", st.unresolvedClosurePending.toString())
    f("unresolvedClosureTail", st.unresolvedClosureTail.toString()); f("unresolvedEmptyDrain", st.unresolvedEmptyDrain.toString())
    f("unresolvedFinalizeCount", st.unresolvedFinalizeCount.toString())
    f("segEdgeOvershoot", st.segEdgeOvershoot.toString())
    f("bridgeFallbackSpanRejected", st.bridgeFallbackSpanRejected.toString())
    f("bridgeVariantHeadDropped", st.bridgeVariantHeadDropped.toString())
    f("realignSpanRejected", st.realignSpanRejected.toString())
    f("positionalSpanRejected", st.positionalSpanRejected.toString())
    f("bandedTieSpanResolved", st.bandedTieSpanResolved.toString())
    f("holdCeilingSeparatedWords", st.holdCeilingSeparatedWords.toString())
    f("ceilingDumpedWords", st.ceilingDumpedWords.toString())
    f("finalPrefixReemitDropped", st.finalPrefixReemitDropped.toString())
    f("schedSeparatedWords", st.schedSeparatedWords.toString())
    f("schedDeferredAdvances", st.schedDeferredAdvances.toString())
    f("dupCommitDropped", st.dupCommitDropped.toString()); f("closureEdgeResolved", st.closureEdgeResolved.toString())
    f("schedDupSkipped", st.schedDupSkipped.toString()); f("schedSepIneligible", st.schedSepIneligible.toString())
    f("criticalWatchesAtEnd", st.criticalWatches.size.toString())
    sb.append("\"criticalSuspects\": [")
    sb.append(st.criticalSuspects.joinToString(",") { "{\"norm\":\"" + asw2JsonEscape(it.norm) + "\",\"surface\":\"" + asw2JsonEscape(it.surface) + "\",\"startMs\":" + (it.startSample / 16) + ",\"endMs\":" + (it.endSample / 16) + ",\"via\":\"" + it.via + "\"}" })
    sb.append("],\n")
    f("segRejectionCounts", "{" + st.segRejectionCounts.entries.joinToString(",") { "\"" + it.key + "\":" + it.value } + "}")
    fs("committedText", exp.committedText); fs("forcedText", exp.unconfirmedForcedText); fs("provisionalAtExport", exp.provisionalText)
    f("integral", exp.integral.toString()); f("forcedEvents", st.forcedEvents.toString())
    f("unresolvedDropped", st.unresolvedDropped.toString()); f("discardedWithEvidence", st.discardedWithEvidence.toString())
    f("healedCount", st.healedCount.toString()); f("lostSamples", st.lostSamples.toString())
    f("everForced", st.everForced.toString()); f("closureWithoutTimes", st.closureWithoutTimes.toString())
    f("ambiguousBridge", st.ambiguousBridge.toString()); f("ceilingBlockedFinal", st.ceilingBlocked.toString())
    f("loopSuspect", st.loopSuspect.toString()); f("bridgeSuspect", st.bridgeSuspect.toString())
    f("ceilingDeferred", st.ceilingDeferred.toString()); f("ceilingDeferEpisodeFinal", st.ceilingDeferEpisode.toString())
    f("tokenBoundaryWords", st.tokenBoundaryWords.toString()); f("bridgeSuspectHealed", st.bridgeSuspectHealed.toString())
    f("loopHealed", st.loopHealedCount.toString()); f("loopLatched", st.loopLatchedFinal.toString())
    f("ceilingSavedByRepeat", st.ceilingSavedByRepeat.toString()); f("countHealedSuspects", st.countHealedSuspects.toString())
    f("batchDupSkipped", st.batchDupSkipped.toString()); f("loopHeldFromRepeat", st.loopHeldFromRepeat.toString())
    f("unresolvedLoopHeld", st.unresolvedLoopHeld.toString()); f("presenceDeferred", st.presenceDeferred.toString())
    // ASW1Z SS3.1/3.2: telemetria das guardas de confirmacao
    f("loopGuardHeld", st.loopGuardHeld.toString()); f("loopGuardRewritten", st.loopGuardRewritten.toString())
    f("discardedOverSilence", st.discardedOverSilence.toString())
    sb.append("\"discardedOverSilenceWords\": [").append(st.discardedOverSilenceWords.joinToString(",") { "\"" + asw2JsonEscape(it) + "\"" }).append("],\n")
    f("presenceHeldWords", st.presenceHeldWords.toString())
    // ASW1ZB SS2.4/SS3.1/SS3.3: telemetria das correcoes da rodada
    f("dupSpanDropped", st.dupSpanDropped.toString())
    sb.append("\"dupSpanDroppedWords\": [").append(st.dupSpanDroppedWords.joinToString(",") { "\"" + asw2JsonEscape(it) + "\"" }).append("],\n")
    f("discardedOverSilenceClosure", st.discardedOverSilenceClosure.toString())
    f("discardedOverSilenceExit", st.discardedOverSilenceExit.toString())
    f("discardedOverSilenceEmpty", st.discardedOverSilenceEmpty.toString())
    f("exitCeilingConfirmed", st.exitCeilingConfirmed.toString())
    f("exitCeilingRejected", st.exitCeilingRejected.toString())
    f("exitCeilingNoToken", st.exitCeilingNoToken.toString())
    f("exitCeilingPresenceShort", st.exitCeilingPresenceShort.toString())
    f("exitCeilingLoop", st.exitCeilingLoop.toString())
    f("exitCeilingDup", st.exitCeilingDup.toString())
    f("exitWithHistoryCounterpart", st.exitWithHistoryCounterpart.toString())
    f("ambiguousBridgeResidual", (st.ambiguousBridge && st.unresolvedDropped > 0).toString())
    f("criticalHealed", st.healedCriticalSuspects.size.toString())
    sb.append("\"criticalHealedSuspects\": [")
    sb.append(st.healedCriticalSuspects.joinToString(",") { "{\"norm\":\"" + asw2JsonEscape(it.norm) + "\",\"surface\":\"" + asw2JsonEscape(it.surface) + "\",\"startMs\":" + (it.startSample / 16) + ",\"endMs\":" + (it.endSample / 16) + ",\"via\":\"" + it.via + "\"}" })
    sb.append("],\n")
    f("posteriorBlocked", st.posteriorBlocked.toString()); f("stallFinal", st.stall.toString())
    f("committedWords", st.committed.size.toString()); f("forcedWords", st.forced.size.toString())
    f("coverageGaps", gaps.size.toString()); f("repeatedSamples", ledger.repeatedSamples().toString())
    f("firstCeilingPassSeq", (firstCeiling?.seq ?: -1).toString())
    f("wallTotalMs", wallTotalMs.toString())
    fs("clockNote", "agendador em relogio virtual $profile; clockMode=$clockMode (R1=sem tabela maxima ASW3C); wallMs = telemetria de host PC por janela")
    sb.append("\"committedSpanWords\": [").append(wordSpanJson(st.committed)).append("],\n")
    sb.append("\"forcedSpanWords\": [").append(wordSpanJson(st.forced)).append("],\n")
    sb.append("\"unresolvedSpanWords\": [").append(wordSpanJson(st.unresolvedSpansLog)).append("],\n")
    sb.append("\"published\": [")
    sb.append(st.published.joinToString(", ") { "\"" + asw2JsonEscape(it) + "\"" })
    sb.append("],\n")
    sb.append("\"traces\": [\n")
    traces.forEachIndexed { idx, tr ->
        val ex = after.getOrNull(idx)
        sb.append("{\"seq\":").append(tr.seq).append(",\"decodeStartS\":").append(tr.decodeStartS)
            .append(",\"decodeEndS\":").append(tr.decodeEndS).append(",\"publishS\":").append(tr.publishS)
            .append(",\"wsMs\":").append(tr.wsMs).append(",\"weMs\":").append(tr.weMs)
            .append(",\"reason\":\"").append(tr.reason).append("\"")
            .append(",\"kCommit\":").append(tr.kCommit)
            .append(",\"trimMs\":").append(tr.trimMs?.toString() ?: "null")
            .append(",\"stall\":").append(tr.stall).append(",\"level\":\"").append(tr.level).append("\"")
            .append(",\"windowS\":").append(tr.windowS)
            .append(",\"committedCount\":").append(tr.committedCount)
            .append(",\"provisionalCount\":").append(tr.provisionalCount)
            .append(",\"prevTailBefore\":\"").append(asw2JsonEscape(tr.prevTailBefore)).append("\"")
            .append(",\"wordsRaw\":\"").append(asw2JsonEscape(tr.wordsRaw)).append("\"")
            .append(",\"deltaText\":\"").append(asw2JsonEscape(tr.deltaText)).append("\"")
            .append(",\"deltaSpanWords\":[").append(wordSpanJson(tr.deltaSpanWords)).append("]")
            .append(",\"prevTailSpanWords\":[").append(wordSpanJson(tr.prevTailSpanWords)).append("]")
            .append(",\"ratio\":").append(tr.ratio)
            .append(",\"cutAmb\":").append(tr.cutAmb)
            .append(",\"poolSize\":").append(tr.poolSize)
            .append(",\"bridgeCut\":").append(tr.bridgeCut)
            .append(",\"committedAfter\":\"").append(asw2JsonEscape(ex?.committed ?: "")).append("\"")
            .append(",\"forcedAfter\":\"").append(asw2JsonEscape(ex?.forced ?: "")).append("\"")
            .append(",\"provisionalAfter\":\"").append(asw2JsonEscape(ex?.provisional ?: "")).append("\"")
            .append(",\"pendingDivAfter\":[").append((ex?.pendingDiv ?: emptyList()).joinToString(",") { "\"" + asw2JsonEscape(it) + "\"" }).append("]")
            .append("}")
        if (idx < traces.size - 1) sb.append(",")
        sb.append("\n")
    }
    sb.append("],\n\"telemetria\": [\n")
    decoder.telem.forEachIndexed { idx, tm ->
        sb.append("{\"seq\":").append(tm.seq).append(",\"wsMs\":").append(tm.wsMs).append(",\"weMs\":").append(tm.weMs)
            .append(",\"wallMs\":").append(tm.wallMs).append(",\"level\":\"").append(tm.declaredLevel).append("\"")
            .append(",\"nWords\":").append(tm.nWords).append(",\"nSegs\":").append(tm.nSegs)
            .append(",\"wordFallback\":").append(tm.wordFallback).append(",\"rc\":").append(tm.rc)
            .append(",\"fromCache\":").append(tm.fromCache).append(",\"nWordTimes\":").append(tm.nWordTimes)
            .append(",\"arm\":\"").append(asw2JsonEscape(tm.arm)).append("\"")
            .append(",\"prompt\":\"").append(asw2JsonEscape(tm.prompt)).append("\"")
            .append(",\"promptRule\":\"").append(asw2JsonEscape(tm.promptRule)).append("\"")
            .append(",\"params\":\"").append(asw2JsonEscape(tm.params)).append("\"")
            .append(",\"cacheKey\":\"").append(asw2JsonEscape(tm.cacheKey)).append("\"")
            .append(",\"note\":\"").append(asw2JsonEscape(tm.note)).append("\"}")
        if (idx < decoder.telem.size - 1) sb.append(",")
        sb.append("\n")
    }
    sb.append("]\n}\n")
    File(outPath).parentFile?.mkdirs()
    File(outPath).writeText(sb.toString(), Charsets.UTF_8)
    println("REPLAY audio=$audioId decoder=$decoderKind level=$level profile=$profile passes=${traces.size} terminal=$terminal committedWords=${st.committed.size} forcedWords=${st.forced.size} gaps=${gaps.size} wallMs=$wallTotalMs -> $outPath")
}


