/*
 * PORTE ASW4/ASW5C - copia VERBATIM (núcleo do contrato (Word/StreamState/onPass/finalize/reuseInflight)).
 * Origem normativa: docs/especialista/whisper/testes/evidencias/asw5c-duplicacao-fecho-custo-20261217/fontes/core-fix2/Contract.kt
 * SHA-256 da origem: 60177DD6F806F399483D6B978CDF5607C0E22290F8D39D0B277C36962AFE9CAA
 * Unica diferenca em relacao a origem: este cabecalho e a linha package (app/livestream).
 * ASW5C: SS2.1 (finalPrefixReemitDropped) e SS2.3 (ceilingDumpedWords) sao a mesma revisao da referencia; nenhum outro limiar, regra ou ordem de decisao alterado.
 */
package br.gov.sp.pcsp.launcher.livestream

import java.text.Normalizer

/**
 * ASW1 (isolado, JVM puro) -- nucleo comum R1-R4.
 *
 * Porte fiel do contrato normativo ASW0B SS3 (modelo-host
 * asw0b_stream_contract.py, sha256 2bd95802...) para Kotlin/JVM puro:
 * sem Android/JNI/rede/inferencia. O nucleo NAO recebe IDs verdadeiros
 * de ocorrencias nem dados futuros; o oraculo/verificador sao
 * independentes e nunca alimentam o algoritmo.
 *
 * Unica correcao de contabilidade sobre o modelo Python: conversao
 * bytes->amostras perdidas usa //2 (correto) em vez de //32 (legado),
 * selecionavel apenas nos testes de reproducao PCM.
 */
class Word(
    val surface: String,
    val norm: String,
    val segIndex: Int,
    val approxStartSample: Long,
    val approxEndSample: Long,
    val atWindowEdge: Boolean = false,
    val segDurMs: Long = 0L,
    val segWordCount: Int = 0,
    val hasTokenTime: Boolean = false,
) {
    fun copy(): Word = Word(surface, norm, segIndex, approxStartSample, approxEndSample, atWindowEdge, segDurMs, segWordCount, hasTokenTime)
    override fun toString(): String = surface
}

data class SegmentTime(val text: String, val t0Ms: Double, val t1Ms: Double)

data class Evidence(val kind: String, val startSample: Long, val endSample: Long) {
    companion object {
        fun silence(a: Long, b: Long) = Evidence("SILENCE", a, b)
    }
}

/**
 * ASW3G -- diagnostico da guarda de loop (SOMENTE leitura; nao altera decisao).
 * Habilitado por -Dsig2.diag.loop=<arquivo>. Emite uma linha JSONL por evento
 * de padrao degenerado avaliado na admissao (hold) e por retencao por regiao.
 */
object LoopDiag {
    var sink: java.io.PrintWriter? = null
    var path: String = "-"
    var passSeq: Int = -1
    var audio: String = "-"

    fun on(): Boolean = sink != null

    fun open(file: String, audioId: String) {
        val f = java.io.File(file)
        f.parentFile?.mkdirs()
        sink = java.io.PrintWriter(f.bufferedWriter(), true)
        audio = audioId
    }

    fun close() {
        sink?.flush()
        sink?.close()
        sink = null
    }

    fun esc(s: String): String = asw2JsonEscape(s)

    fun wordJson(w: Word): String =
        "{\"s\":\"" + esc(w.surface) + "\",\"n\":\"" + esc(w.norm) + "\",\"a\":" + w.approxStartSample +
            ",\"b\":" + w.approxEndSample + ",\"tok\":" + (if (w.hasTokenTime) 1 else 0) + "}"

    fun wordsJson(ws: List<Word>): String = "[" + ws.joinToString(",") { wordJson(it) } + "]"

    /** Ocorrencias do padrao que completou em ci: corrida (unidade 1 palavra) ou
     *  bigrama (unidade 2 palavras). Devolve intervalos de indices na janela. */
    fun occurrences(window: List<Word>, ci: Int): List<IntRange> {
        if (ci <= 0 || ci >= window.size) return emptyList()
        val isRun = ci >= 1 && window[ci].norm == window[ci - 1].norm && ci >= 3 &&
            window[ci - 1].norm == window[ci - 2].norm && window[ci - 2].norm == window[ci - 3].norm
        if (isRun) {
            // todas as palavras iguais contiguas que terminam em ci
            var a = ci
            while (a > 0 && window[a - 1].norm == window[ci].norm) a--
            return (a..ci).map { it..it }
        }
        val n0 = window[ci - 1].norm
        val n1 = window[ci].norm
        val out = mutableListOf<IntRange>()
        for (j in 0 until window.size - 1) {
            if (window[j].norm == n0 && window[j + 1].norm == n1) out.add(j..(j + 1))
        }
        return out
    }

    fun emit(line: String) {
        sink?.println(line)
    }

    /** Retencao por regiao de loop ja registrada (teto, saída do teto, separacao). */
    fun emitRegion(kind: String, w: Word, st: StreamState) {
        if (sink == null) return
        val regs = st.loopRegions.joinToString(",") { "[" + it.first + "," + it.second + "]" }
        val hyps = st.hypHistory.mapNotNull { rec -> Contract.loopPatternSpan(rec.words) }
            .joinToString(",") { "[" + it.first + "," + it.second + "]" }
        emit(
            "{\"kind\":\"" + kind + "\",\"path\":\"" + path + "\",\"pass\":" + passSeq +
                ",\"audio\":\"" + audio + "\",\"word\":\"" + esc(w.surface) + "\",\"norm\":\"" + esc(w.norm) +
                "\",\"a\":" + w.approxStartSample + ",\"b\":" + w.approxEndSample +
                ",\"tok\":" + (if (w.hasTokenTime) 1 else 0) + ",\"regions\":[" + regs + "]" +
                ",\"hypPatterns\":[" + hyps + "]}"
        )
    }
}

enum class Reason { STREAMING, VAD_PAUSE, FINAL_STOP }
enum class Mutant { NONE, ANCHOR_NO_EVIDENCE, VAD_GLOBAL, ANCHOR_AMBIGUOUS_PICK, PRETAIL_REPLACE, TRIM_INTERP, CEILING_CONFIRMS_COMMITTED, CONFIRMS_LAST_WORD, CONFIRMS_WITHOUT_AGREEMENT, COMMITTED_REWRITE, BRIDGE_SURFACE_ONLY, REALIGN_SURFACE_ONLY, CRITICAL_SILENT_OMIT, POSITIONAL_FREE_CURE, SEPARATION_ALWAYS, COMMIT_NO_DEDUPE, AGREEMENT_SIMILARITY, CLOSURE_SURFACE_ONLY, NO_BATCH_DEDUPE, LOOP_SAVES_REPEAT, LOOP_GUARD_HYPOTHESIS_ONLY, LOOP_GUARD_REWRITE, LOOP_GUARD_FORCES, SILENCE_GUARD_OVERLAP_ANY, SILENCE_BARRIER_OFF, DEDUPE_OVERLAP_ONLY, EXIT_CEILING_NO_TOKEN, EXIT_CEILING_PRESENCE2, EXIT_CEILING_IN_LOOP, FINAL_PREFIX_TEXT_ONLY,
    // ASW5L §2/§3 — variantes de código/política para o replay contrafactual e a
    // bissecção da ASW5I: NENHUMA altera o default do produto (Mutant.NONE).
    ASW5L_ASW5H, ASW5L_ASW5I,
    ASW5L_BISECT_ADVANCE_2S, ASW5L_BISECT_REPEAT_SEP, ASW5L_BISECT_CLAMP_32, ASW5L_BISECT_SCHEDWS,
    ASW5L_B1, ASW5L_B2, ASW5L_B1_B2,
    ASW5L_MUT_B1_NO_DEDUPE, ASW5L_MUT_B2_SPARE_LOOP,
    // ASW5M §2 — variantes da repetição limitada por R com orçamento do Parar.
    // Chave de teste; NENHUMA altera o default do produto (Mutant.NONE).
    // R0 = sem repetição (default/ASW5I); R1/R2 = R repetições por geometria com
    // orçamento (BUDGET) ou sem (NO_BUDGET; o revert REPEAT_SEP sem teto); mutantes
    // com orçamento ignorado e repetição ilimitada para os testes da regra.
    ASW5M_R0, ASW5M_R1_BUDGET, ASW5M_R1_NO_BUDGET, ASW5M_R2_BUDGET,
    ASW5M_MUT_UNLIMITED_REPEAT, ASW5M_MUT_BUDGET_IGNORED,
    // ASW6A §4/§5 — variantes de teste (não alteram o default do produto):
    // trava `forcedInWindow` limitada ao span (diagnóstico, nunca produto);
    // passada degenerada no teto tratada como espera (limite 2) e mutantes
    // que provam o limite e a guarda de silêncio.
    ASW6A_FORCED_SPAN_ONLY, ASW6A_DEGENERATE_HOLD,
    ASW6A_MUT_DEGENERATE_UNLIMITED, ASW6A_MUT_SILENCE_MASK,
    // ASW6A §5.1 — teto de adiamento e elo final em 28 s (cabe em uma passada
    // de encoder de 30 s). Fica como variante: o replay de 7 células ASW5I
    // mostrou regressão conclusiva no Equilibrado (ver relatório ASW6A).
    ASW6A_CEILING_28,
}

data class CriticalSuspect(val norm: String, val surface: String, val startSample: Long, val endSample: Long, val via: String)

class CriticalWatch(val norm: String, val surface: String, val startSample: Long, val endSample: Long, var passesWithout: Int)

/** ASW1V SS2.4: uma hipotese do decoder (janela + palavras cruas) p/ presenca repetida no teto. */
data class HypRecord(val wsSample: Long, val weSample: Long, val words: List<Word>)

data class PassInput(
    val generation: Int = 1,
    val wsSample: Long = 0L,
    val weSample: Long = 8000L * 16L,
    val words: List<String> = emptyList(),
    val segments: List<SegmentTime> = emptyList(),
    val reason: Reason = Reason.STREAMING,
    val evidence: List<Evidence> = emptyList(),
    // ASW1Z SS3.2: evidencia de silencio ABSOLUTO (<= -49 dBFS, corrida >=240 ms) SO para a
    // barreira de confirmacao; null = barreira desligada (o VAD de pausa continua em evidence).
    val evidenceAbs: List<Evidence>? = null,
    val declaredLevel: String = "SEGMENT",
    val decodeEndSample: Long = weSample,
    val decodeHadPad: Boolean = false,
    val mutant: Mutant = Mutant.NONE,
    val wordTimes: List<SegmentTime> = emptyList(),
    val vadGlobalBool: Boolean = false,
    val passIndex: Int = 0,
    /** ASW6A §5.3 — a passada abortou por loop no decoder (fato do motor). */
    val loopAborted: Boolean = false,
)

data class PassResult(
    val dropped: Boolean = false,
    val kCommit: Int = 0,
    val delta: List<String> = emptyList(),
    val deltaForced: List<String> = emptyList(),
    val forced: Boolean = false,
    val partial: Boolean = false,
    val trim: Long? = null,
    val committedText: String = "",
    val forcedText: String = "",
    val provisionalText: String = "",
    val pendingDiv: List<String> = emptyList(),
    val stall: Int = 0,
    val level: String = "NONE",
    val ratio: Double = 1.0,
    val cutAmbiguous: Boolean = false,
    val heldShort: Boolean = false,
    val emptyHold: Boolean = false,
    val emptyDrain: Boolean = false,
    val nonSpeechFiltered: Int = 0,
    val bridgePoolSize: Int = -1,
    val bridgeCut: Int = -1,
    val deferred: Boolean = false,
    /** ASW6A §5.3 — passada degenerada no teto virou espera (nada despejado/alterado). */
    val degenerateHold: Boolean = false,
    /** ASW3F §3.2 — prefixo confirmado que o `FINAL_STOP` reemitiu e foi cortado. */
    val committedPrefixCut: Int = 0,
)

object Contract {
    const val SAMPLE_RATE = 16000
    const val PRE_ROLL_MS = 250
    const val PAUSE_COMMIT_MS = 700
    const val SOFT_TRIM_TRIGGER_MS = 10000
    const val HARD_WINDOW_CEILING_MS = 16000
    const val STOP_TAIL_PAD_MS = 300
    const val CATCHUP_LAG_MS = 20000
    const val RING_MS = 30000
    const val TIME_SLACK_MS = 100
    const val EDGE_TOL_MS = 120
    const val WORD_CEILING_TARGET_MS = 6000
    const val SEGMENT_CEILING_TARGET_MS = 12000
    const val CRITICAL_PASSES = 3
    const val VARIANT_EDIT_MAX = 2
    // ASW1T SS2.2: elegibilidade da separacao do agendador por confianca de span
    const val SEP_MAX_SEG_WORDS = 24
    const val SEP_MAX_PER_EVENT = 24
    // ASW1U SS2.3: adiamento de teto (episodio) e janela maxima durante o adiamento
    const val CEILING_DEFER_MAX = 8
    const val CEILING_DEFER_WINDOW_MAX_MS = 32000
    // ASW1V SS2.4: presenca repetida (hipoteses cobrindo o span) p/ confirmar no teto
    const val REPEAT_MIN_PASSES = 3
    const val HYP_HISTORY_MAX = 16
    // ASW1ZB SS2.4/SS3.2: tolerancia de span para duplicacao no mesmo audio,
    // pre-registrada em 1000 ms (incerteza de span de ate ~1 s na granularidade
    // SEGMENT/interpolada; no WORD cobre o caso medido de ~790 ms).
    const val DUP_SPAN_TOL_MS = 1000L
    // ASW5C SS2.1: tolerancia pre-registrada da incerteza de span do prefixo
    // reemitido no fecho. 2 x DUP_SPAN_TOL_MS: uma ponta cobre o span da palavra
    // reemitida e a outra o fim do ultimo confirmado. O caso C4 21,5 s (ASW3F C2)
    // tem "A" em 15.970 ms contra "alto." em 17.560 ms (1,59 s): com 1 s a fala
    // nova seria descartada, entao a margem e 2 s.
    const val FINAL_PREFIX_REEMIT_TOL_MS = 2L * DUP_SPAN_TOL_MS
    // ASW5E §2.4: contraparte local do fecho. A reemissao so vale com a mesma
    // norma/valor perto do span bruto (tolerancia acima) OU entre as N ultimas
    // confirmadas antes de committedCoverageEnd. N pre-registrado = 8; antes a
    // regra aceitava qualquer ocorrencia da norma em COMMITTED e descartava
    // palavra nova (N1-B, 15 palavras).
    const val FINAL_PREFIX_REEMIT_NEAR_WORDS = 8
    const val DUP_PHRASE_GAP_MS = 250L
    const val EXIT_CEILING_TOL_MS = 200L
    // ASW1W SS2.1: dedupe do proprio lote (mesma norma/valor + overlap>=50% das duas spans)
    // ASW1W SS2.3: adiamento estendido p/ presenca >=REPEAT_MIN_PASSES SEM token (nunca
    // confirma por interpolacao; so espera a superficie estabilizar p/ o acordo local)
    const val CEILING_DEFER_PRESENCE_MAX = 16
    // ASW1Z SS3.1: vizinhanca local pre-registrada da guarda de repeticao no texto confirmado
    const val COMMIT_LOOP_TAIL_WORDS = 16
    const val COMMIT_LOOP_TAIL_MS = 12000
    // ASW3G: a guarda de loop so retem quando as ocorrencias do padrao sao um
    // surto (lacuna entre ocorrencias consecutivas <= 3000 ms; criterio
    // pre-registrado na ASW1Z: "3+ ocorrencias com diferenca <= 3 s = degenerado").
    const val LOOP_BURST_GAP_MS = 3000L

    private val CRITICAL_NEG = setOf("nao", "nem", "nunca", "jamais", "sem", "ninguem", "nada")
    private val CRITICAL_NUM_WORDS = setOf(
        "zero", "um", "uma", "dois", "duas", "tres", "quatro", "cinco", "seis", "sete", "oito", "nove",
        "dez", "onze", "doze", "treze", "quatorze", "quinze", "dezesseis", "dezessete", "dezoito", "dezenove",
        "vinte", "trinta", "quarenta", "cinquenta", "sessenta", "setenta", "oitenta", "noventa",
        "cem", "cento", "mil", "milhao", "milhoes", "bilhao", "bilhoes",
    )

    fun isCriticalNorm(n: String): Boolean {
        if ('-' in n) return false
        if (n in CRITICAL_NEG || n in CRITICAL_NUM_WORDS) return true
        if (n.isNotEmpty() && n.all { it.isDigit() }) return true
        if (n.length >= 3 && n[0].isDigit() && n.all { it.isDigit() || it == '.' || it == ',' }) return true
        return false
    }

    fun overlapLen(a0: Long, a1: Long, b0: Long, b1: Long): Long =
        maxOf(0L, minOf(a1, b1) - maxOf(a0, b0))

    fun spanOverlapHalf(a: Word, b: Word): Boolean {
        val m = minOf(a.approxEndSample - a.approxStartSample, b.approxEndSample - b.approxStartSample)
        if (m <= 0) return false
        return overlapLen(a.approxStartSample, a.approxEndSample, b.approxStartSample, b.approxEndSample) * 2 >= m
    }

    fun seqOverlapTol(a: List<Word>, b: List<Word>, tolSamples: Long = 1000L * 16L): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        val o = overlapLen(a.first().approxStartSample - tolSamples, a.last().approxEndSample + tolSamples, b.first().approxStartSample, b.last().approxEndSample)
        return o > 0
    }

    fun seqOverlapHalf(a: List<Word>, b: List<Word>): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        val o = overlapLen(a.first().approxStartSample, a.last().approxEndSample, b.first().approxStartSample, b.last().approxEndSample)
        val m = minOf(a.last().approxEndSample - a.first().approxStartSample, b.last().approxEndSample - b.first().approxStartSample)
        return m > 0 && o * 2 >= m
    }

    fun droppedSpanCompatible(dropped: List<Word>, pool: List<Word>): Boolean {
        if (pool.isEmpty()) return dropped.isEmpty()
        return dropped.all { d -> pool.any { spanOverlapHalf(d, it) } }
    }

    fun editDistChars(a: String, b: String): Int {
        var prev = (0..b.length).toList()
        for (i in 1..a.length) {
            val cur = MutableList(b.length + 1) { 0 }
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }

    fun commonSuffixLen(a: String, b: String): Int {
        var k = 0
        while (k < a.length && k < b.length && a[a.length - 1 - k] == b[b.length - 1 - k]) k++
        return k
    }

    // ASW1S: variante = mesma palavra revisada pelo decoder. Exige distancia
    // pequena E sufixo comum substancial -- vizinhos legitimos com distancia
    // pequena mas sem sufixo (tudo/lado; p127/p128 dos sims) nao sao variante.
    private val NUM_VALUE_WORDS = mapOf(
        "zero" to 0, "um" to 1, "uma" to 1, "dois" to 2, "duas" to 2, "tres" to 3, "quatro" to 4,
        "cinco" to 5, "seis" to 6, "sete" to 7, "oito" to 8, "nove" to 9, "dez" to 10,
        "onze" to 11, "doze" to 12, "treze" to 13, "quatorze" to 14, "quinze" to 15,
        "dezesseis" to 16, "dezessete" to 17, "dezoito" to 18, "dezenove" to 19, "vinte" to 20,
        "trinta" to 30, "quarenta" to 40, "cinquenta" to 50, "sessenta" to 60, "setenta" to 70,
        "oitenta" to 80, "noventa" to 90, "cem" to 100, "cento" to 100, "mil" to 1000,
        "milhao" to 1000000, "milhoes" to 1000000, "bilhao" to 1000000000, "bilhoes" to 1000000000,
    )

    fun numValue(n: String): Int? {
        NUM_VALUE_WORDS[n]?.let { return it }
        val clean = n.replace(".", "").replace(",", "")
        if (clean.isNotEmpty() && clean.all { it.isDigit() }) return clean.toIntOrNull()
        return null
    }

    fun tokenPresent(hCurr: List<Word>, norm: String, startSample: Long, endSample: Long): Boolean {
        val tol = 1000L * 16L
        val v = numValue(norm)
        return hCurr.any { w ->
            (w.norm == norm || (v != null && numValue(w.norm) == v)) &&
                overlapLen(startSample - tol, endSample + tol, w.approxStartSample, w.approxEndSample) > 0
        }
    }

    fun isVariantOf(aNorm: String, bNorm: String): Boolean {
        if (aNorm == bNorm) return true
        val m = minOf(aNorm.length, bNorm.length)
        if (m == 0) return false
        val suf = commonSuffixLen(aNorm, bNorm)
        return editDistChars(aNorm, bNorm) <= VARIANT_EDIT_MAX && suf >= 3 && suf >= m - 3
    }

    // ASW1U SS2.2: equivalencia de ACORDO em classes fechadas -- mesma norma ou
    // mesmo valor numerico (oito==8). Nenhuma similaridade morfologica na regra;
    // o ramo similarity so existe sob o mutante AGREEMENT_SIMILARITY (teste U3m).
    fun wordsAgree(aNorm: String, bNorm: String, similarity: Boolean = false): Boolean {
        if (aNorm == bNorm) return true
        val va = numValue(aNorm)
        if (va != null && va == numValue(bNorm)) return true
        // ramo SOMENTE-mutante: similaridade barata (distancia 1 + prefixo comum >=4)
        if (!similarity) return false
        val m = minOf(aNorm.length, bNorm.length)
        var pref = 0
        while (pref < m && aNorm[pref] == bNorm[pref]) pref++
        return pref >= 4 && editDistChars(aNorm, bNorm) <= 1
    }

    fun agreeEditDist(a: List<String>, b: List<String>, similarity: Boolean = false): Int {
        var prev = (0..b.size).toList()
        for (i in 1..a.size) {
            val cur = MutableList(b.size + 1) { 0 }
            cur[0] = i
            for (j in 1..b.size) {
                val sub = if (wordsAgree(a[i - 1], b[j - 1], similarity)) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + sub)
            }
            prev = cur
        }
        return prev[b.size]
    }

    fun spanOverlapBothHalf(a: Word, b: Word): Boolean {
        val la = a.approxEndSample - a.approxStartSample
        val lb = b.approxEndSample - b.approxStartSample
        if (la <= 0 || lb <= 0) return false
        val o = overlapLen(a.approxStartSample, a.approxEndSample, b.approxStartSample, b.approxEndSample)
        return o * 2 >= la && o * 2 >= lb
    }

    fun seqOverlapQuarter(a: List<Word>, b: List<Word>): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        val o = overlapLen(a.first().approxStartSample, a.last().approxEndSample, b.first().approxStartSample, b.last().approxEndSample)
        val m = minOf(a.last().approxEndSample - a.first().approxStartSample, b.last().approxEndSample - b.first().approxStartSample)
        return m > 0 && o * 4 >= m
    }

    private val STRIP_CHARS = ".,;:!?\"'«»()[]—–-".toSet()

    fun norm(w0: String): String {
        var w = w0.trim().trim { it in STRIP_CHARS }
        w = w.lowercase()
        val nfd = Normalizer.normalize(w, Normalizer.Form.NFD)
        val sb = StringBuilder()
        for (c in nfd) {
            if (Character.getType(c) != Character.NON_SPACING_MARK.toInt()) sb.append(c)
        }
        return sb.toString().replace("‐", "-")
    }

    fun editDist(a: List<String>, b: List<String>): Int {
        var dp = (0..b.size).toList()
        for (i in 1..a.size) {
            val ndp = MutableList(b.size + 1) { 0 }
            ndp[0] = i
            for (j in 1..b.size) {
                ndp[j] = minOf(dp[j] + 1, ndp[j - 1] + 1, dp[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            dp = ndp
        }
        return dp[b.size]
    }

    // ---------- evidencias com faixa (objetos, nunca booleano global) ----------
    private fun mergedIntervals(evs: List<Evidence>, kind: String): List<Pair<Long, Long>> {
        val iv = evs.filter { it.kind == kind && it.endSample > it.startSample }
            .map { it.startSample to it.endSample }.sortedBy { it.first }
        val out = mutableListOf<Pair<Long, Long>>()
        for ((a, b) in iv) {
            val last = out.lastOrNull()
            if (last != null && a <= last.second) out[out.lastIndex] = last.first to maxOf(last.second, b)
            else out.add(a to b)
        }
        return out
    }

    fun coversRange(evs: List<Evidence>, kind: String, a: Long, b: Long): Boolean {
        if (b <= a) return true
        return mergedIntervals(evs, kind).any { it.first <= a && it.second >= b }
    }

    fun silenceCovers(evs: List<Evidence>, a: Long, b: Long): Boolean = coversRange(evs, "SILENCE", a, b)

    fun pauseOk(evs: List<Evidence>, lastSpeechEnd: Long, we: Long): Boolean =
        (we - lastSpeechEnd >= PAUSE_COMMIT_MS * 16L) && silenceCovers(evs, lastSpeechEnd, we)

    // ---------- tempos: validacao e interpolacao ----------
    fun segmentRejectionReasons(segments: List<SegmentTime>, ws: Long, we: Long): List<String> {
        if (segments.isEmpty()) return listOf("EMPTY")
        val windowMs = (we - ws) / 16.0
        val tol = EDGE_TOL_MS.toDouble()
        val out = mutableListOf<String>()
        var prevT1 = 0.0
        for (sg in segments) {
            if (!(sg.t1Ms > sg.t0Ms)) out.add("INVALID_SPAN")
            if (sg.t0Ms < -tol) out.add("NEGATIVE_T0")
            if (sg.t0Ms > windowMs + tol) out.add("START_BEYOND_WINDOW")
            if (sg.t0Ms < prevT1 - tol) out.add("OVERLAP")
            prevT1 = maxOf(prevT1, minOf(sg.t1Ms, windowMs))
        }
        return out
    }

    fun validateSegments(segments: List<SegmentTime>, ws: Long, we: Long): Boolean =
        segmentRejectionReasons(segments, ws, we).isEmpty()

    fun effectiveLevel(declared: String, segments: List<SegmentTime>, ws: Long, we: Long): String =
        if ((declared == "WORD" || declared == "SEGMENT") && validateSegments(segments, ws, we)) declared else "NONE"

    fun interpolateWords(words: List<String>, segments: List<SegmentTime>, ws: Long, we: Long, level: String): List<Word> {
        val out = mutableListOf<Word>()
        if (words.isEmpty()) return out
        if ((level == "WORD" || level == "SEGMENT") && segments.isNotEmpty()) {
            var wi = 0
            for ((si, s) in segments.withIndex()) {
                val edgeSeg = si == segments.size - 1 && s.t1Ms > (we - ws) / 16.0 - 100.0
                val toks = s.text.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val n = toks.size
                if (n == 0) continue
                val chunk = words.subList(wi, minOf(wi + n, words.size))
                val chars = chunk.map { it.length.coerceAtLeast(1) }.ifEmpty { List(n) { 1 } }
                val tot = (chars.sum() ?: 0).coerceAtLeast(1)
                val t0 = (ws + (s.t0Ms * 16).toLong()).coerceIn(ws, we)
                val t1 = (ws + (s.t1Ms * 16).toLong()).coerceIn(t0, we)
                val span = maxOf(1L, t1 - t0)
                var acc = 0
                for ((k, w) in chunk.withIndex()) {
                    val f0 = acc.toDouble() / tot
                    acc += if (k < chars.size) chars[k] else 1
                    val f1 = acc.toDouble() / tot
                    out.add(Word(w, norm(w), si, (t0 + f0 * span).toLong(), (t0 + f1 * span).toLong(), edgeSeg, t1 - t0, n, false))
                }
                wi += n
            }
            if (wi < words.size) {
                val t0 = out.lastOrNull()?.approxEndSample ?: ws
                val span = maxOf(1L, we - t0)
                val rest = words.subList(wi, words.size)
                val chars = rest.map { it.length.coerceAtLeast(1) }
                val tot = (chars.sum() ?: 0).coerceAtLeast(1)
                var acc = 0
                for ((w, c) in rest.zip(chars)) {
                    val f0 = acc.toDouble() / tot; acc += c; val f1 = acc.toDouble() / tot
                    out.add(Word(w, norm(w), -1, (t0 + f0 * span).toLong(), (t0 + f1 * span).toLong(), false, span, rest.size, false))
                }
            }
            for (w in out) {
                if (w.segIndex < 0) {
                    val idx = out.indexOf(w)
                    out[idx] = Word(w.surface, w.norm, segments.size - 1, w.approxStartSample, w.approxEndSample, true, w.segDurMs, w.segWordCount, w.hasTokenTime)
                }
            }
            return out
        }
        // NONE: distribui sobre [ws,we]; segIndex=-1 marca ausencia de fronteira provada
        val chars = words.map { it.length.coerceAtLeast(1) }
        val tot = (chars.sum() ?: 0).coerceAtLeast(1)
        val span = maxOf(1L, we - ws)
        var acc = 0
        for ((w, c) in words.zip(chars)) {
            val f0 = acc.toDouble() / tot; acc += c; val f1 = acc.toDouble() / tot
            out.add(Word(w, norm(w), -1, (ws + f0 * span).toLong(), (ws + f1 * span).toLong(), false, span, words.size, false))
        }
        return out
    }

    data class AlignResult(val cut: Int, val ratio: Double, val ambiguous: Boolean, val tieResolved: Boolean = false)

    fun bandedAnchoredPrefixAlign(p: List<Word>, raw: List<Word>, trustSpans: Boolean = true, similarity: Boolean = false): AlignResult {
        val m = p.size
        if (m == 0) return AlignResult(0, 1.0, false)
        val band = maxOf(2, minOf(6, if (m >= 4) m / 4 else 2))
        val lo = maxOf(0, m - band)
        val hi = minOf(raw.size, m + band)
        val pNorms = p.map { it.norm }
        if (hi < lo) {
            val ratio = 1.0 - agreeEditDist(pNorms, raw.map { it.norm }, similarity).toDouble() / maxOf(m, 1)
            return AlignResult(raw.size, ratio, false)
        }
        val scored = mutableListOf<Pair<Double, Int>>()
        for (cut in lo..hi) {
            val r = raw.subList(0, cut).map { it.norm }
            val cost = agreeEditDist(pNorms, r, similarity).toDouble()
            val bonus = if (m >= 2 && cut >= 2 && wordsAgree(pNorms[m - 2], r[cut - 2], similarity) && wordsAgree(pNorms[m - 1], r[cut - 1], similarity)) 1.0 else 0.0
            scored.add((cost - bonus) to cut)
        }
        val best = scored.minOf { it.first }
        val bestCuts = scored.filter { kotlin.math.abs(it.first - best) < 1e-9 }.map { it.second }
        if (bestCuts.size > 1 && trustSpans) {
            // ASW1S SS2.4: empate de superficie desempata por span -- corte so
            // eh compativel se cada palavra descartada se sobrepor (>=50% da
            // menor) a alguma palavra do pool. Exatamente um compativel vence;
            // senao segue ambiguo (latch honesto no fechamento).
            val compat = bestCuts.filter { cut -> cut == 0 || droppedSpanCompatible(raw.subList(0, cut), p) }
            if (compat.size == 1) {
                val c = compat[0]
                val r2 = 1.0 - agreeEditDist(pNorms, raw.subList(0, c).map { it.norm }, similarity).toDouble() / maxOf(m, 1)
                return AlignResult(c, r2, false, tieResolved = true)
            }
        }
        val ratio = 1.0 - agreeEditDist(pNorms, raw.subList(0, bestCuts[0]).map { it.norm }, similarity).toDouble() / maxOf(m, 1)
        return AlignResult(bestCuts[0], ratio, bestCuts.size > 1)
    }

    /** ASW3F SS3.2: no fechamento final o prefixo confirmado e o maior sufixo de
     * committed/forced da janela que o raw reemite no inicio (mesma norma/valor,
     * em ordem). O que vem depois e cauda reconhecida pelo passe final e segue
     * para confirmacao (guardas depois). Nao usa spans: o passe final pode
     * reemitir o contexto com tempos deslocados. */
    fun finalCommittedPrefixCut(raw: List<Word>, pool: List<Word>): Int {
        var k = minOf(raw.size, pool.size)
        while (k > 0) {
            var ok = true
            for (i in 0 until k) {
                if (!wordsAgree(raw[i].norm, pool[pool.size - k + i].norm)) { ok = false; break }
            }
            if (ok) return k
            k--
        }
        return 0
    }

    data class Anchor(val prevStart: Int, val currStart: Int, val run: Int, val prevEnd: Int, val currEnd: Int)

    fun anchorStatus(prev: List<Word>, curr: List<Word>, maxOffset: Int = 2, minRun: Int = 3, similarity: Boolean = false): Pair<String, Anchor?> {
        val a = prev.map { it.norm }; val b = curr.map { it.norm }
        val runs = mutableListOf<Anchor>()
        for (i in a.indices) {
            for (j in b.indices) {
                if (kotlin.math.abs(i - j) > maxOffset) continue
                if (i > 0 && j > 0 && wordsAgree(a[i - 1], b[j - 1], similarity)) continue
                var k = 0
                while (i + k < a.size && j + k < b.size && wordsAgree(a[i + k], b[j + k], similarity)) k++
                if (k >= minRun) runs.add(Anchor(i, j, k, i + k, j + k))
            }
        }
        if (runs.isEmpty()) return "NONE" to null
        val bestRun = runs.maxOf { it.run }
        val best = runs.filter { it.run == bestRun }
        val ends = best.map { it.prevEnd to it.currEnd }.toSet()
        return if (ends.size > 1) "AMBIGUOUS" to best[0] else "UNIQUE" to best[0]
    }

    fun lcpLen(a: List<Word>, b: List<Word>, similarity: Boolean = false): Int {
        var n = 0
        while (n < a.size && n < b.size && wordsAgree(a[n].norm, b[n].norm, similarity)) n++
        return n
    }

    fun loopRegion(words: List<Word>): Int? {
        val norms = words.map { it.norm }
        var run = 1
        for (i in 1 until norms.size) {
            run = if (norms[i] == norms[i - 1]) run + 1 else 1
            if (run >= 4) return i - run + 1
        }
        val seen = mutableMapOf<Pair<String, String>, Int>()
        for (i in 0 until norms.size - 1) {
            val g = norms[i] to norms[i + 1]
            seen[g] = (seen[g] ?: 0) + 1
            if ((seen[g] ?: 0) >= 3) return i
        }
        return null
    }

    // ASW1V SS2.1: extensao (span) do padrao de loop detectado (mesma deteccao de loopRegion)
    fun loopPatternSpan(words: List<Word>): Pair<Long, Long>? {
        val norms = words.map { it.norm }
        var run = 1
        for (i in 1 until norms.size) {
            run = if (norms[i] == norms[i - 1]) run + 1 else 1
            if (run >= 4) return words[i - run + 1].approxStartSample to words[i].approxEndSample
        }
        val seen = mutableMapOf<Pair<String, String>, Int>()
        val firstAt = mutableMapOf<Pair<String, String>, Int>()
        for (i in 0 until norms.size - 1) {
            val g = norms[i] to norms[i + 1]
            if (g !in firstAt) firstAt[g] = i
            seen[g] = (seen[g] ?: 0) + 1
            if ((seen[g] ?: 0) >= 3) return words[firstAt[g]!!].approxStartSample to words[i + 1].approxEndSample
        }
        return null
    }
}

class StreamState(var generation: Int = 1) {
    val committed = mutableListOf<Word>()
    val forced = mutableListOf<Word>()
    val committedInWindow = mutableListOf<Word>()
    val forcedInWindow = mutableListOf<Word>()
    var prevTail: List<Word> = emptyList()
    var pendingDiv: List<Word> = emptyList()
    var stall = 0
    var ws: Long = 0L
    var finalized = false
    var cancelled = false
    var terminal: String? = null
    var terminalCount = 0
    val published = mutableListOf<String>()
    val analysed = mutableListOf<Pair<Long, Long>>()
    // latches honestos: nunca zeram apos o fato
    var everForced = false
    var forcedEvents = 0
    var unresolvedDropped = 0
    var discardedWithEvidence = 0
    var healedCount = 0
    var closureWithoutTimes = false
    var ambiguousBridge = false
    var ceilingBlocked = false
    var bridgeSuspect = 0
    var loopSuspect = false
    var posteriorBlocked = 0
    var nonSpeechFiltered = 0
    var segEdgeOvershoot = 0
    var revisedBySubstitution = 0
    var bridgeEdgeReleased = 0
    var unresolvedExit = 0
    var unresolvedClosurePending = 0
    var unresolvedClosureTail = 0
    var unresolvedEmptyDrain = 0
    var unresolvedFinalizeCount = 0
    var pendingOmissionSuspect = false
    val criticalSuspects = mutableListOf<CriticalSuspect>()
    val criticalWatches = mutableListOf<CriticalWatch>()
    var bridgeFallbackSpanRejected = 0
    var bridgeVariantHeadDropped = 0
    var realignSpanRejected = 0
    var positionalSpanRejected = 0
    var bandedTieSpanResolved = 0
    var holdCeilingSeparatedWords = 0
    var schedSeparatedWords = 0
    // ASW5C SS2.3: palavras despejadas em forced[] pelo caminho generico do teto
    // (applyCeilingSeparation) — entram no recibo em ceilingSeparated. Sem este
    // contador, ceiling_separated=10 contra forced_words=26 nao reconciliam.
    var ceilingDumpedWords = 0
    // ASW5C SS2.1: palavras do bruto descartadas como reemissao do prefixo na
    // FINAL_STOP quando o corte por sufixo nao encontra alinhamento.
    var finalPrefixReemitDropped = 0
    /** ASW5E §2.4 — superfícies descartadas pelo fecho, para auditoria do N1-B. */
    val finalPrefixReemitDroppedWords: MutableList<String> = mutableListOf()
    var schedDeferredAdvances = 0
    var dupCommitDropped = 0
    var closureEdgeResolved = 0
    var schedDupSkipped = 0
    var schedSepIneligible = 0
    // ASW1U: telemetria de adiamento de teto, fronteira por token e curas de latch
    var ceilingDeferred = 0
    var ceilingDeferEpisode = 0
    // ASW6A §5.3 — passadas degeneradas no teto: até 2 seguidas viram espera;
    // esgotado o limite, o caminho normal volta até uma passada não degenerada.
    var degenerateStreak = 0
    var degenerateExhausted = false
    var degenerateHeld = 0
    var degenerateNormalAfterLimit = 0
    var tokenBoundaryWords = 0
    var bridgeSuspectHealed = 0
    val healedCriticalSuspects = mutableListOf<CriticalSuspect>()
    val segRejectionCounts = mutableMapOf<String, Int>()
    // ASW1V: loop proporcional (§2.1), historico de hipoteses (§2.4), telemetria de cura
    val loopRegions = mutableListOf<Pair<Long, Long>>()
    var loopHealedCount = 0
    var loopLatchedFinal = false
    val unresolvedSpansLog = mutableListOf<Word>()
    val hypHistory = mutableListOf<HypRecord>()
    var ceilingSavedByRepeat = 0
    var lastSepSavedRepeat = 0
    var lastCeilingSavedSurfaces: List<String> = emptyList()
    var countHealedSuspects = 0
    // ASW1W SS2.1-2.4: telemetria do dedupe de lote, do loop retido e do adiamento por presenca
    var batchDupSkipped = 0
    var loopHeldFromRepeat = 0
    var presenceHeldWords = 0
    var presenceDeferred = 0
    var unresolvedLoopHeld = 0
    // ASW5K §2.5 — origem do unresolved: presenca-sem-token (separacao/fecho) e
    // retido generico no teto (nao-loop). Aditivo: nao muda decisao.
    var unresolvedPresenceHeld = 0
    var unresolvedWithheldCeiling = 0
    // ASW5L §3 — presenca sem token preservada em forced (B1) e loop resolvido por
    // hipotese limpa no teto (B2). Aditivos: nao mudam decisao do default.
    var presenceForced = 0
    var loopB2Resolved = 0
    // ASW5L §2.4 — diagnostico por passada do que barrou a confirmacao (LA2):
    // hold de alinhamento (borda/prefixo), prefixo cortado inteiro, teto forcado
    // bloqueando posterior e loop limitando k. Aditivos: nao mudam decisao.
    var diagHoldRatio = 0
    var diagPrefixCut = 0
    var diagForcedBlocked = 0
    var diagLoopBlocked = 0
    // ASW5M §2.1 — contadores da variante (default NONE não os mexe): repetição
    // segurada (b), bloqueada pelo limite R e orçamento do Parar (c).
    var repeatHeld = 0
    var repeatBlockedByR = 0
    var budgetOverBudget = 0
    var budgetTrims = 0
    var budgetSeparatedWords = 0
    var budgetLastCostMs = 0.0
    // ASW1Z SS3.1/3.2: telemetria das guardas de confirmacao
    var loopGuardHeld = 0
    var loopLegitRepeated = 0
    var loopGuardRewritten = 0
    var discardedOverSilence = 0
    val loopHeldKeys = mutableSetOf<Triple<String, Long, Long>>()
    val discardedOverSilenceWords = mutableListOf<String>()
    var exitWithHistoryCounterpart = 0
    var lastSepPresenceHeld = 0
    var lastSepLoopHeld = 0
    var lastCeilingPresenceHeld = 0
    var lastCeilingLoopHeld = 0
    // ASW1ZB SS2.4/SS3.2/SS3.3: telemetria das correcoes desta rodada
    var dupSpanDropped = 0
    val dupSpanDroppedWords = mutableListOf<String>()
    var discardedOverSilenceClosure = 0
    var discardedOverSilenceExit = 0
    var discardedOverSilenceEmpty = 0
    var exitCeilingConfirmed = 0
    var exitCeilingRejected = 0
    var exitCeilingNoToken = 0
    var exitCeilingPresenceShort = 0
    var exitCeilingLoop = 0
    var exitCeilingDup = 0
    var lastEvidenceAbs: List<Evidence>? = null
    // ASW1ZB SS3.1: evidencias absolutas dos passes anteriores (uniao), para que a
    // pendencia que sai da janela seja julgada pela evidencia do audio onde foi vista.
    val absEvidenceHistory = mutableListOf<Evidence>()
    // spool / perdas
    var spoolBytes: Long = 0L
    var spoolCapBytes: Long = Pcm.SPOOL_CAP_BYTES
    var spoolIoFailed = false
    var lostSamples: Long = 0L

    fun committedText(): String = committed.joinToString(" ") { it.surface }
    fun forcedText(): String = forced.joinToString(" ") { it.surface }
    fun provisionalText(): String =
        prevTail.map { it.surface }.joinToString(" ")

    /** Retorna bytes aceitos. Conversao corrigida //2 salvo reproducao legada explicita. */
    fun spoolAdd(nbytes: Long, ioOk: Boolean = true, legacyDiv32: Boolean = false): Long {
        if (!ioOk) {
            spoolIoFailed = true
            lostSamples += Pcm.lostSamplesFromBytes(nbytes, legacyDiv32)
            return 0L
        }
        val room = maxOf(0L, spoolCapBytes - spoolBytes)
        val ok = minOf(nbytes, room)
        if (ok < nbytes) lostSamples += Pcm.lostSamplesFromBytes(nbytes - ok, legacyDiv32)
        spoolBytes += ok
        return ok
    }
}

private fun span(words: List<Word>): Pair<Long, Long> =
    words.first().approxStartSample to words.last().approxEndSample

private data class CeilingAction(val action: String, val eligible: List<Word> = emptyList(), val trim: Long? = null)

private fun ceilingAction(st: StreamState, inp: PassInput, hCurr: List<Word>, level: String, segments: List<SegmentTime>, tailWordTimes: List<SegmentTime> = emptyList()): CeilingAction {
    val ws = inp.wsSample; val we = inp.weSample
    val windowMs = (we - ws) / 16.0
    if (windowMs < Contract.HARD_WINDOW_CEILING_MS) return CeilingAction("none", hCurr)
    val targetMs = if (level == "WORD") Contract.WORD_CEILING_TARGET_MS else Contract.SEGMENT_CEILING_TARGET_MS
    val target = ws + targetMs.toLong() * 16L
    if (level == "WORD") {
        val elig = mutableListOf<Word>()
        for (w in hCurr) {
            if (w.approxEndSample <= target) elig.add(w) else break
        }
        if (elig.isNotEmpty()) {
            val trim = maxOf(ws + 1000L * 16L, elig.last().approxEndSample - 400L * 16L)
            if (trim > ws) return CeilingAction("separated", elig, trim)
        }
    } else if (level == "SEGMENT" && tailWordTimes.isNotEmpty() && tailWordTimes.size == hCurr.size) {
        // Fronteira provada por tempo de token do motor (SS3.4), quando houver.
        // ASW1U SS2.1: so palavra com token valido (hasTokenTime por palavra) conta.
        val elig = mutableListOf<Word>()
        var lastTokEnd: Long? = null
        for ((idx, w) in hCurr.withIndex()) {
            if (!w.hasTokenTime) break
            val end = ws + (tailWordTimes[idx].t1Ms * 16).toLong()
            if (end <= target) { elig.add(w); lastTokEnd = end } else break
        }
        if (elig.isNotEmpty() && lastTokEnd != null) {
            val trim = lastTokEnd - 400L * 16L
            if (trim > ws + 1000L * 16L) return CeilingAction("separated", elig, trim)
        }
    } else if (level == "SEGMENT" && segments.isNotEmpty()) {
        val segEndAbs = mutableMapOf<Int, Long>()
        for ((si, s) in segments.withIndex()) segEndAbs[si] = ws + (s.t1Ms * 16).toLong()
        val elig = mutableListOf<Word>()
        var lastSeg: Int? = null
        for (w in hCurr) {
            val end = segEndAbs[w.segIndex]
            if (end != null && end <= target) { elig.add(w); lastSeg = w.segIndex } else break
        }
        if (elig.isNotEmpty() && lastSeg != null) {
            val trim = (segEndAbs[lastSeg] ?: 0L) - 400L * 16L
            if (trim > ws + 1000L * 16L) return CeilingAction("separated", elig, trim)
        }
    }
    st.ceilingBlocked = true
    return CeilingAction("blocked")
}

private data class CeilingApply(
    val remaining: List<Word>,
    val saved: List<Word>,
    val dumped: List<Word>,
    val withheld: List<Word>,
)

private fun applyCeilingSeparation(st: StreamState, sep: CeilingAction, hCurr: List<Word>, mutant: Mutant, absEvidence: List<Evidence>? = null): CeilingApply {
    // ASW1T SS2.3: nunca despejar em forced[] variante de palavra ja contabilizada.
    // ASW1W SS2.1: dedupe tambem contra o proprio lote (mesma chave norma/valor+overlap).
    // ASW1W SS2.2/2.3: loop e presenca-sem-token RETEM (prefixo para na primeira retida);
    // quem chama decide entre adiar (superficie reemitida, limite 16) e contar unresolved.
    st.lastCeilingSavedSurfaces = emptyList()
    st.lastCeilingPresenceHeld = 0
    st.lastCeilingLoopHeld = 0
    val histC = st.committed + st.forced
    val processed = mutableListOf<Word>()
    val saved = mutableListOf<Word>()
    val dumped = mutableListOf<Word>()
    val withheld = mutableListOf<Word>()
    if (mutant == Mutant.CEILING_CONFIRMS_COMMITTED) {
        // Mutante executavel (baseline ASW0-revisada): confirma no committed.
        for (w in sep.eligible) { st.committed.add(w.copy()); st.committedInWindow.add(w.copy()); processed.add(w) }
        st.everForced = true
        st.forcedEvents += 1
        st.ceilingBlocked = false
        st.ceilingDeferEpisode = 0
        return CeilingApply(hCurr.drop(processed.size), emptyList(), emptyList(), emptyList())
    }
    for ((eidx, w) in sep.eligible.withIndex()) {
        // ASW1Z SS3.2: silencio comprovado descarta com telemetria; nunca vai a saved/forced.
        if (GuardFlags.silence && absEvidence != null && mutant != Mutant.SILENCE_BARRIER_OFF) {
            val coveredT = if (mutant == Mutant.SILENCE_GUARD_OVERLAP_ANY)
                silenceAnyOverlap(absEvidence, w.approxStartSample, w.approxEndSample)
            else Contract.silenceCovers(absEvidence, w.approxStartSample, w.approxEndSample)
            if (coveredT) {
                st.discardedOverSilence += 1
                if (st.discardedOverSilenceWords.size < 200) st.discardedOverSilenceWords.add(w.surface)
                processed.add(w); continue
            }
        }
        if (mutant != Mutant.LOOP_SAVES_REPEAT && loopHeldAtCeiling(st, w, mutant)) {
            LoopDiag.emitRegion("region_hold_ceiling", w, st)
            st.lastCeilingLoopHeld += 1; withheld.add(w); break
        } else if (mutant != Mutant.LOOP_SAVES_REPEAT && isAsw5lB2(mutant) && inLoopRegion(st, w)) {
            st.loopB2Resolved += 1
        }
        val presenceHere = presenceWithoutToken(st, w)
        if (presenceHere && isAsw5lB1(mutant)) {
            // ASW5L §3 B1 — presenca sem token vai para forced (preservada, na
            // ordem, nao confirmada); o dedupe de lote/span continua valendo antes.
            st.lastCeilingPresenceHeld += 0
        } else if (presenceHere) {
            st.lastCeilingPresenceHeld += 1; withheld.add(w); break
        }
        val b1NoDedupe = presenceHere && isAsw5lB1(mutant) && mutant == Mutant.ASW5L_MUT_B1_NO_DEDUPE
        val variantOk = mutant == Mutant.SEPARATION_ALWAYS || b1NoDedupe || w.segIndex < 0 ||
            histC.none { Contract.spanOverlapBothHalf(w, it) && Contract.isVariantOf(w.norm, it.norm) }
        if (!variantOk) { processed.add(w); continue }
        if (mutant != Mutant.NO_BATCH_DEDUPE && !b1NoDedupe) {
            val dupHist = histC.any { sameSavedToken(w, it) || (Contract.spanOverlapBothHalf(w, it) && Contract.isVariantOf(w.norm, it.norm)) }
            val dupBatch = (saved + dumped).any { sameSavedToken(w, it) || (Contract.spanOverlapBothHalf(w, it) && Contract.isVariantOf(w.norm, it.norm)) }
            if (dupHist || dupBatch) {
                st.batchDupSkipped += 1; processed.add(w); continue
            }
        }
        // ASW1ZB SS2.4: dedupe de duplicacao no mesmo audio, tambem no teto.
        val prevCtxC = sep.eligible.getOrNull(eidx - 1) ?: st.committed.lastOrNull()
        val nextCtxC = sep.eligible.getOrNull(eidx + 1)
        if (mutant != Mutant.NO_BATCH_DEDUPE && !b1NoDedupe && spanDuplicateInContext(st, w, saved + dumped, mutant, prevCtxC, nextCtxC)) {
            st.dupSpanDropped += 1
            if (st.dupSpanDroppedWords.size < 200) st.dupSpanDroppedWords.add(w.surface)
            processed.add(w); continue
        }
        if (repeatQualifies(st, w, mutant)) {
            // ASW1Z SS3.1: guarda de repeticao antes de salvar no teto (retida, nunca commitada).
            if (admitWord(st, w, saved, absEvidence, mutant, count = false) == "L") {
                withheld.add(w); processed.add(w); break
            }
            saved.add(w); st.ceilingSavedByRepeat += 1; processed.add(w); continue
        }
        if (presenceHere && isAsw5lB1(mutant)) st.presenceForced += 1
        dumped.add(w); processed.add(w)
    }
    for (w in saved) { st.committed.add(w.copy()); st.committedInWindow.add(w.copy()) }
    if (saved.isNotEmpty()) st.lastCeilingSavedSurfaces = saved.map { it.surface }
    for (w in dumped) { st.forced.add(w.copy()); st.forcedInWindow.add(w.copy()) }
    // ASW5C SS2.3: o despejo do teto generico tambem e separacao do teto e
    // precisa entrar na contabilidade do recibo (ceiling_separated).
    st.ceilingDumpedWords += dumped.size
    if (dumped.isNotEmpty()) {
        st.everForced = true
        st.forcedEvents += 1
    }
    st.ceilingBlocked = false
    if (withheld.isEmpty()) st.ceilingDeferEpisode = 0
    return CeilingApply(hCurr.drop(processed.size), saved, dumped, withheld)
}

private fun trimCandidate(st: StreamState, inp: PassInput, level: String, segments: List<SegmentTime>, lastTokStartAbs: Long? = null): Long? {
    val ws = inp.wsSample; val we = inp.weSample
    val windowMs = (we - ws) / 16.0
    if (level == "NONE" || windowMs < Contract.SOFT_TRIM_TRIGGER_MS) return null
    if (st.committedInWindow.isEmpty() && st.forcedInWindow.isEmpty()) return null
    if (level == "WORD") {
        // ASW1R SS3.4: sonda WORD da ASW2 incorporada -- inicio da ultima palavra
        // confirmada menos 400 ms (overlap de contexto), p/ qualquer duracao.
        val pool = if (st.committedInWindow.isNotEmpty()) st.committedInWindow else st.forcedInWindow
        val last = pool.last()
        val cand = last.approxStartSample - 400L * 16L
        if (cand > ws + 2000L * 16L && cand < last.approxStartSample) return cand
        return null
    }
    if (segments.isEmpty()) return null
    val pool = if (st.committedInWindow.isNotEmpty()) st.committedInWindow else st.forcedInWindow
    if (pool.isEmpty()) return null
    val lastEnd = pool.last().approxEndSample
    val cands = mutableListOf<Long>()
    for (s in segments) {
        val bnd = ws + (s.t1Ms * 16).toLong()
        if (bnd - 400L * 16L <= lastEnd && bnd - 400L * 16L > ws + 2000L * 16L) cands.add(bnd - 400L * 16L)
    }
    if (lastTokStartAbs != null) {
        val cand = lastTokStartAbs - 400L * 16L
        if (cand > ws + 2000L * 16L && cand < lastTokStartAbs) cands.add(cand)
    }
    if (cands.isEmpty()) return null
    return cands.min() // empate/deterministico: menor avanco seguro
}

private fun applyTrim(st: StreamState, trim: Long) {
    st.ws = trim
    val keepC = st.committedInWindow.filter { it.approxEndSample > trim - 200L * 16L }
    val keepF = st.forcedInWindow.filter { it.approxEndSample > trim - 200L * 16L }
    st.committedInWindow.clear(); st.committedInWindow.addAll(keepC)
    st.forcedInWindow.clear(); st.forcedInWindow.addAll(keepF)
}

/** ASW1S SS2.5: separa em forced[] o provisorio nao confirmado cujo audio
 *  termina ate [limitSample]; usado pelo agendador (catch-up/dreno) para
 *  nunca avancar a janela sobre provisório sem contar a perda. */
// ASW1V SS2.4: presenca da palavra (mesma norma/valor, overlap tolerante estilo vigia)
// em hipoteses cuja janela cobre o span da palavra.
fun hypPresenceCount(st: StreamState, w: Word): Int {
    val tol = 1000L * 16L
    val v = Contract.numValue(w.norm)
    return st.hypHistory.count { rec ->
        rec.wsSample <= w.approxStartSample && rec.weSample >= w.approxEndSample &&
            rec.words.any { u ->
                (u.norm == w.norm || (v != null && Contract.numValue(u.norm) == v)) &&
                    Contract.overlapLen(w.approxStartSample - tol, w.approxEndSample + tol, u.approxStartSample, u.approxEndSample) > 0
            }
    }
}

// ASW1W SS2.1: mesma chave de identidade de palavra usada no dedupe de lote:
// mesma norma OU mesmo valor numerico -- nunca similaridade morfologica.
fun sameValue(a: Word, b: Word): Boolean {
    if (a.norm == b.norm) return true
    val va = Contract.numValue(a.norm)
    return va != null && va == Contract.numValue(b.norm)
}

// ASW1W SS2.1: a mesma palavra ja contabilizada do mesmo token (overlap >=50% das
// duas spans) conta UMA vez, inclusive dentro do proprio lote.
fun sameSavedToken(a: Word, b: Word): Boolean = sameValue(a, b) && Contract.spanOverlapBothHalf(a, b)

// ASW1ZB SS2.4: duplicacao no mesmo audio -- mesma norma/valor com centros de span
// dentro da tolerancia pre-registrada (DUP_SPAN_TOL_MS) OU sobreposicao >=50% das duas
// spans. A tolerancia cobre a reemissao do mesmo trecho com span deslocado (caso
// 'de hoje' C1/tiny WORD: ocorrencias a ~46,4 s e ~47,2 s).
fun sameSpanAudio(a: Word, b: Word, tolMs: Long = Contract.DUP_SPAN_TOL_MS): Boolean {
    if (!sameValue(a, b)) return false
    if (Contract.spanOverlapBothHalf(a, b)) return true
    val ca = (a.approxStartSample + a.approxEndSample) / 2
    val cb = (b.approxStartSample + b.approxEndSample) / 2
    return kotlin.math.abs(ca - cb) <= tolMs * 16L
}

fun spanDuplicate(
    st: StreamState, w: Word, accepted: List<Word>, mutant: Mutant,
    tolMs: Long = Contract.DUP_SPAN_TOL_MS,
): Boolean {
    if (!GuardFlags.spanDedupe || mutant == Mutant.COMMIT_NO_DEDUPE) return false
    if (mutant == Mutant.DEDUPE_OVERLAP_ONLY) {
        return (st.committed + st.forced + accepted).any { sameSavedToken(w, it) }
    }
    return (st.committed + st.forced + accepted).any { sameSpanAudio(w, it, tolMs) }
}

/** ASW1ZB SS2.4: a frase de contexto (2 palavras) cai sobre o mesmo audio quando as
 *  faixas se sobrepoem ou ficam a <=250 ms uma da outra. Exigir a frase -- e nao so
 *  o token -- evita derrubar repeticoes faladas legitimas de palavras comuns. */
fun phraseSameAudio(p0: Word, p1: Word, w0: Word, w1: Word, tolMs: Long = Contract.DUP_PHRASE_GAP_MS): Boolean {
    val a0 = minOf(p0.approxStartSample, p1.approxStartSample)
    val a1 = maxOf(p0.approxEndSample, p1.approxEndSample)
    val b0 = minOf(w0.approxStartSample, w1.approxStartSample)
    val b1 = maxOf(w0.approxEndSample, w1.approxEndSample)
    if (a1 <= a0 || b1 <= b0) return false
    val o = Contract.overlapLen(a0, a1, b0, b1)
    if (o > 0) return true
    val gap = maxOf(0L, maxOf(a0, b0) - minOf(a1, b1))
    return gap <= tolMs * 16L
}

/** ASW1ZB SS2.4: duplicacao com contexto imediato. A mesma norma/valor no mesmo audio
 *  so e duplicacao quando o vizinho (anterior OU seguinte) tambem se repete na mesma
 *  faixa; isso separa a reemissao da mesma frase de uma repeticao falada legitima de
 *  uma palavra isolada. */
fun spanDuplicateInContext(
    st: StreamState, w: Word, accepted: List<Word>, mutant: Mutant,
    prevContext: Word? = null, nextContext: Word? = null,
    tolMs: Long = Contract.DUP_SPAN_TOL_MS,
): Boolean {
    if (!GuardFlags.spanDedupe || mutant == Mutant.COMMIT_NO_DEDUPE) return false
    val prior = st.committed + st.forced + accepted
    if (mutant == Mutant.DEDUPE_OVERLAP_ONLY) return prior.any { sameSavedToken(w, it) }
    for ((i, p) in prior.withIndex()) {
        if (!sameSpanAudio(p, w, tolMs)) continue
        if (prevContext == null && nextContext == null) return true
        val pPrev = prior.getOrNull(i - 1)
        val pNext = prior.getOrNull(i + 1)
        if (prevContext != null && pPrev != null && sameValue(pPrev, prevContext) &&
            phraseSameAudio(pPrev, p, prevContext, w)) return true
        if (nextContext != null && pNext != null && sameValue(pNext, nextContext) &&
            phraseSameAudio(p, pNext, w, nextContext)) return true
    }
    // token identico reemitido com sobreposicao >=50% e duplicata mesmo sem contexto
    return prior.any { sameSavedToken(w, it) }
}

/** ASW1ZB SS3.3: palavra pendente mais antiga, depois do ultimo confirmado, com o
 *  mesmo padrao de evidencia do teto (token valido + presenca >=3 cobrindo o span,
 *  fora de loop e apos dedupe). Nunca confirma contraparte sem token nem so por
 *  hipotese antiga -- e a diferenca em relacao a "confirmacao retroativa" da ASW1W. */
fun exitCeilingEligible(st: StreamState, w: Word, mutant: Mutant): Boolean {
    if (!GuardFlags.exitCeiling) return false
    val last = st.committed.lastOrNull()
    // preserva ordem, sem lacuna e sem relocacao: a pendente tem de comecar depois
    // do fim do ultimo confirmado (tolerancia de 200 ms para span interpolado).
    if (last != null && w.approxStartSample < last.approxEndSample - Contract.EXIT_CEILING_TOL_MS * 16L) {
        st.exitCeilingRejected += 1
        return false
    }
    if (mutant != Mutant.EXIT_CEILING_NO_TOKEN && !w.hasTokenTime) {
        st.exitCeilingNoToken += 1; return false
    }
    val need = if (mutant == Mutant.EXIT_CEILING_PRESENCE2) 2 else Contract.REPEAT_MIN_PASSES
    if (hypPresenceCount(st, w) < need) {
        st.exitCeilingPresenceShort += 1; return false
    }
    if (mutant != Mutant.EXIT_CEILING_IN_LOOP && inLoopRegion(st, w)) {
        LoopDiag.emitRegion("region_hold_exit", w, st)
        st.exitCeilingLoop += 1; return false
    }
    if (spanDuplicate(st, w, emptyList(), mutant)) {
        st.exitCeilingDup += 1; return false
    }
    return true
}

fun silenceByAbs(absEvidence: List<Evidence>?, w: Word, mutant: Mutant): Boolean {
    if (!GuardFlags.closureSilence || absEvidence == null || mutant == Mutant.SILENCE_BARRIER_OFF) return false
    return Contract.silenceCovers(absEvidence, w.approxStartSample, w.approxEndSample)
}

fun recordDiscardOverSilence(st: StreamState, w: Word, origin: String) {
    st.discardedOverSilence += 1
    when (origin) {
        "closure" -> st.discardedOverSilenceClosure += 1
        "exit" -> st.discardedOverSilenceExit += 1
        "empty" -> st.discardedOverSilenceEmpty += 1
    }
    if (st.discardedOverSilenceWords.size < 200) st.discardedOverSilenceWords.add(w.surface)
}

fun absSilenceDiscard(st: StreamState, w: Word, absEvidence: List<Evidence>?, mutant: Mutant, origin: String): Boolean {
    if (!silenceByAbs(absEvidence, w, mutant)) return false
    recordDiscardOverSilence(st, w, origin)
    return true
}

// ASW1W SS2.2: palavra dentro de regiao de loop sinalizada -- pela regiao registrada
// das hipoteses correntes ou por hipotese de presenca (inclui a hipotese atual, que
// entra em hypHistory antes da ponte). Loop nunca e salvo por repeticao/teto.
fun inLoopRegion(st: StreamState, w: Word): Boolean {
    if (st.loopRegions.any { Contract.overlapLen(it.first, it.second, w.approxStartSample, w.approxEndSample) > 0 }) return true
    for (rec in st.hypHistory) {
        val p = Contract.loopPatternSpan(rec.words) ?: continue
        if (Contract.overlapLen(p.first, p.second, w.approxStartSample, w.approxEndSample) > 0) return true
    }
    return false
}

// ASW1W SS2.3: presenca repetida SEM fronteira de token -- evidencia de interpolacao:
// nunca confirma, so autoriza adiar mais e esperar o acordo local.
fun presenceWithoutToken(st: StreamState, w: Word): Boolean =
    !w.hasTokenTime && hypPresenceCount(st, w) >= Contract.REPEAT_MIN_PASSES

// ASW5L §3 — chaves de variante. Default (NONE) mantem o comportamento atual.
fun isAsw5lB1(mutant: Mutant): Boolean =
    mutant == Mutant.ASW5L_B1 || mutant == Mutant.ASW5L_B1_B2 || mutant == Mutant.ASW5L_MUT_B1_NO_DEDUPE

fun isAsw5lB2(mutant: Mutant): Boolean =
    mutant == Mutant.ASW5L_B2 || mutant == Mutant.ASW5L_B1_B2

/** ASW5L §3 B2 — tokens que formam o padrao de loop dentro de uma hipotese. */
private fun repeatedLoopTokenOverlaps(rec: HypRecord, w: Word): Boolean {
    val words = rec.words
    val norms = words.map { it.norm }
    var i = 0
    while (i < norms.size) {
        var j = i
        while (j + 1 < norms.size && norms[j + 1] == norms[i]) j++
        if (j - i + 1 >= 4) {
            for (k in i..j) {
                val u = words[k]
                if (u.norm == w.norm && Contract.overlapLen(u.approxStartSample, u.approxEndSample, w.approxStartSample, w.approxEndSample) > 0) return true
            }
        }
        i = j + 1
    }
    val counts = HashMap<Pair<String, String>, Int>()
    for (k in 0 until norms.size - 1) {
        val g = norms[k] to norms[k + 1]
        counts[g] = (counts[g] ?: 0) + 1
    }
    for (k in 0 until norms.size - 1) {
        val g = norms[k] to norms[k + 1]
        if ((counts[g] ?: 0) >= 3) {
            for (idx in listOf(k, k + 1)) {
                val u = words[idx]
                if (u.norm == w.norm && Contract.overlapLen(u.approxStartSample, u.approxEndSample, w.approxStartSample, w.approxEndSample) > 0) return true
            }
        }
    }
    return false
}

/**
 * ASW5L §3 B2 — no teto, palavra em regiao de loop usa a hipotese mais recente
 * que cobre o span SEM padrao de loop; so os tokens realmente repetidos do loop
 * ficam retidos. Sem hipotese limpa, mantem a regra atual (regiao inteira).
 * ASW5L_MUT_B2_SPARE_LOOP e o mutante obrigatorio que poupa a regiao inteira.
 */
fun loopHeldAtCeiling(st: StreamState, w: Word, mutant: Mutant): Boolean {
    if (!inLoopRegion(st, w)) return false
    if (mutant == Mutant.ASW5L_MUT_B2_SPARE_LOOP) return false
    if (!isAsw5lB2(mutant)) return true
    val clean = st.hypHistory.asReversed().firstOrNull { rec ->
        rec.wsSample <= w.approxStartSample && rec.weSample >= w.approxEndSample &&
            Contract.loopPatternSpan(rec.words) == null
    } ?: return true
    // a hipotese limpa cobre o span; os tokens repetidos de qualquer hipotese de
    // loop continuam retidos, o resto volta ao fluxo normal.
    for (rec in st.hypHistory) {
        if (Contract.loopPatternSpan(rec.words) != null && repeatedLoopTokenOverlaps(rec, w)) return true
    }
    return false
}

// ASW1W SS2.4: telemetria do limite declarado -- a contraparte do exit existe apenas em
// hipotese antiga (fora do universo do passe). Nunca confirma; so classifica a perda.
fun hasHistoryCounterpart(st: StreamState, w: Word): Boolean =
    st.hypHistory.any { rec -> rec.words.any { u -> Contract.wordsAgree(u.norm, w.norm) && spanCandidateOk(w, u, false) } }

fun repeatQualifies(st: StreamState, w: Word, mutant: Mutant = Mutant.NONE): Boolean {
    if (!w.hasTokenTime) return false
    if (hypPresenceCount(st, w) < Contract.REPEAT_MIN_PASSES) return false
    if (mutant != Mutant.LOOP_SAVES_REPEAT && inLoopRegion(st, w)) return false
    return true
}

/**
 * ASW5J — o teto da agenda usa a separação do contrato ([separateUnconfirmedBefore]):
 * as palavras elegíveis vão para `forced` (texto preservado); só loop,
 * presença-sem-token e silêncio absoluto saem como `unresolved`/descartados,
 * que são os casos que o contrato já define. A ASW5I chamava um helper próprio
 * que marcava TODA pendência como `unresolved` no teto — e perdia ~40 % da
 * fala nas sessões Rápido/Longo. Esse helper foi removido.
 */
fun separateUnconfirmedBefore(st: StreamState, limitSample: Long, src: String = "?", mutant: Mutant = Mutant.NONE, absEvidence: List<Evidence>? = null): Int {
    st.lastSepPresenceHeld = 0
    st.lastSepLoopHeld = 0
    val droppedSilence = mutableListOf<Word>()
    val seen = mutableSetOf<Triple<String, Long, Long>>()
    val cand = mutableListOf<Word>()
    for (w in st.pendingDiv + st.prevTail) {
        val key = Triple(w.norm, w.approxStartSample, w.approxEndSample)
        if (w.approxEndSample <= limitSample && seen.add(key)) cand.add(w)
    }
    if (cand.isEmpty()) return 0
    // ASW1T SS2.2/SS2.3: elegibilidade por confianca de span (qualquer motor com
    // o mesmo sintoma): token do motor, ou segmento de ate SEP_MAX_SEG_WORDS
    // palavras e duracao <= alvo SEGMENT. Nivel NONE (segIndex<0) mantem o
    // comportamento ASW1S (spans proporcionais a janela, sem prova). Candidata
    // variante de palavra ja contabilizada (committed/forced, overlap >=50% das
    // duas spans) nao separa: ja esta no vivo (contada, sai do provisorio).
    // Evento em massa (>SEP_MAX_PER_EVENT elegiveis) nao separa: sem fronteira
    // provada por palavra, despejar e bulk dump (sintoma da sonda ONNX SEGMENT).
    // ASW1W: candidatos em ORDEM DE SPAN (fica a primeira); o dedupe de lote
    // (mesma chave norma/valor + overlap>=50%) vale contra committed+forced e
    // contra o que ja foi salvo nesta mesma chamada; loop e presenca-sem-token
    // ficam retidos (nunca salvos, nunca despejados em forced[]).
    val hist = st.committed + st.forced
    val ordered = cand.sortedWith(compareBy<Word>({ it.approxStartSample }, { it.approxEndSample }))
    val isNoneLevel = ordered.all { it.segIndex < 0 }
    val moved = mutableListOf<Word>()
    val dupSkipped = mutableListOf<Word>()
    val saved = mutableListOf<Word>()
    val counted = mutableListOf<Word>()
    val batchSaved = mutableListOf<Word>()
    val batchAll = mutableListOf<Word>()
    var ineligible = 0
    for ((oidx, w) in ordered.withIndex()) {
        if (mutant == Mutant.SEPARATION_ALWAYS) { moved.add(w); continue }
        // ASW1Z SS3.2: silencio comprovado descarta com telemetria; nunca vai a forced[]/committed.
        if (GuardFlags.silence && absEvidence != null && mutant != Mutant.SILENCE_BARRIER_OFF) {
            val covered = if (mutant == Mutant.SILENCE_GUARD_OVERLAP_ANY)
                silenceAnyOverlap(absEvidence, w.approxStartSample, w.approxEndSample)
            else Contract.silenceCovers(absEvidence, w.approxStartSample, w.approxEndSample)
            if (covered) {
                st.discardedOverSilence += 1
                if (st.discardedOverSilenceWords.size < 200) st.discardedOverSilenceWords.add(w.surface)
                droppedSilence.add(w); batchAll.add(w); continue
            }
        }
        // ASW1W SS2.1: dedupe de lote/estado (antes da elegibilidade). O mesmo token de
        // origem conta UMA vez -- inclusive contra o que esta MESMA chamada ja despejou
        // em forced[]: fica a primeira por ordem de span (o par salvo+forcado do mesmo
        // lote era a duplicata decisiva remanescente no C1 tiny).
        // ASW6B §1.1(c) — o dedupe do separador vale também no nível NONE
        // (isNoneLevel): a mesma palavra/span já em committed/forced não pode
        // ganhar uma nova cópia em forced só porque o nível caiu para NONE.
        val presenceHere = presenceWithoutToken(st, w)
        val b1NoDedupe = presenceHere && isAsw5lB1(mutant) && mutant == Mutant.ASW5L_MUT_B1_NO_DEDUPE
        if (mutant != Mutant.NO_BATCH_DEDUPE && !b1NoDedupe) {
            val dupHist = hist.any { sameSavedToken(w, it) || (Contract.spanOverlapBothHalf(w, it) && Contract.isVariantOf(w.norm, it.norm)) }
            val dupBatch = batchAll.any { sameSavedToken(w, it) || (Contract.spanOverlapBothHalf(w, it) && Contract.isVariantOf(w.norm, it.norm)) }
            if (dupHist || dupBatch) {
                dupSkipped.add(w); st.batchDupSkipped += 1; continue
            }
        }
        if (!b1NoDedupe && hist.any { Contract.spanOverlapBothHalf(w, it) && Contract.isVariantOf(w.norm, it.norm) }) { dupSkipped.add(w); continue }
        // ASW1ZB SS2.4: duplicacao no mesmo audio (tolerancia pre-registrada), nos
        // caminhos de separacao por teto/agenda.
        if (mutant != Mutant.NO_BATCH_DEDUPE && !b1NoDedupe &&
            spanDuplicateInContext(st, w, batchAll, mutant,
                ordered.getOrNull(oidx - 1) ?: st.committed.lastOrNull(), ordered.getOrNull(oidx + 1))) {
            dupSkipped.add(w); batchAll.add(w); st.dupSpanDropped += 1
            if (st.dupSpanDroppedWords.size < 200) st.dupSpanDroppedWords.add(w.surface)
            continue
        }
        // ASW1W SS2.2: regiao de loop nunca confirma por repeticao nem despeja em forced[]:
        // sai CONTADA como unresolved (loop retido/contado, sem despejo silencioso).
        if (mutant != Mutant.LOOP_SAVES_REPEAT && loopHeldAtCeiling(st, w, mutant)) {
            LoopDiag.emitRegion("region_hold_separation", w, st)
            counted.add(w); batchAll.add(w); st.unresolvedDropped += 1; st.unresolvedSpansLog.add(w.copy()); st.unresolvedLoopHeld += 1; continue
        } else if (mutant != Mutant.LOOP_SAVES_REPEAT && isAsw5lB2(mutant) && inLoopRegion(st, w)) {
            st.loopB2Resolved += 1
        }
        // ASW1V SS2.4: token valido + presenca em >=REPEAT_MIN_PASSES hipoteses cobrindo
        // o span confirma por acordo local em vez de separar em forced[].
        if (repeatQualifies(st, w, mutant)) {
            // ASW1Z SS3.1: guarda de repeticao sobre a cauda CONFIRMADA + salvas desta chamada.
            if (admitWord(st, w, saved, absEvidence, mutant, count = false) == "L") {
                counted.add(w); batchAll.add(w); st.unresolvedDropped += 1; st.unresolvedSpansLog.add(w.copy()); st.unresolvedLoopHeld += 1; continue
            }
            saved.add(w); batchSaved.add(w); batchAll.add(w); continue
        }
        // ASW1W SS2.3: presenca >=3 SEM token (interpolacao) nunca vira prova nem despejo:
        // sai CONTADA como unresolved. ASW5L §3 B1: na separacao por teto/agenda a
        // presenca sem token vai para forced (preservada, em ordem, NAO confirmada).
        if (presenceHere) {
            if (isAsw5lB1(mutant)) {
                moved.add(w); batchAll.add(w); st.presenceForced += 1; continue
            }
            counted.add(w); batchAll.add(w); st.unresolvedDropped += 1; st.unresolvedPresenceHeld += 1; st.unresolvedSpansLog.add(w.copy()); continue
        }
        if (isNoneLevel || w.hasTokenTime || (w.segWordCount <= Contract.SEP_MAX_SEG_WORDS && w.segDurMs <= Contract.SEGMENT_CEILING_TARGET_MS.toLong() * 16L)) { moved.add(w); batchAll.add(w) }
        else ineligible += 1
    }
    // ASW1U SS2.1: a guarda de lote so barra palavras SEM fronteira de token;
    // palavra com tempo de token valido tem fronteira provada individual e separa
    // em lote (segmento longo do whisper.cpp). Sem token, o comportamento ASW1T fica.
    if (mutant != Mutant.SEPARATION_ALWAYS) {
        val nonTok = moved.filter { !it.hasTokenTime }
        if (nonTok.size > Contract.SEP_MAX_PER_EVENT) {
            ineligible += nonTok.size
            moved.removeAll(nonTok.toSet())
        }
    }
    st.schedSepIneligible += ineligible
    st.schedDupSkipped += dupSkipped.size
    st.lastSepSavedRepeat = saved.size
    if (saved.isNotEmpty()) {
        // ordem de span no committed (fronteira avanca monotonicamente)
        val savedSorted = saved.sortedWith(compareBy<Word>({ it.approxStartSample }, { it.approxEndSample }))
        for (w in savedSorted) { st.committed.add(w.copy()); st.committedInWindow.add(w.copy()) }
        st.ceilingSavedByRepeat += saved.size
        st.criticalWatches.removeAll { watch -> saved.any { it.norm == watch.norm && it.approxStartSample == watch.startSample } }
    }
    val removeKeys = (moved + dupSkipped + saved + counted + droppedSilence).map { Triple(it.norm, it.approxStartSample, it.approxEndSample) }.toSet()
    if (cand.isNotEmpty() && (moved.isNotEmpty() || dupSkipped.isNotEmpty() || saved.isNotEmpty() || counted.isNotEmpty())) {
        st.pendingDiv = st.pendingDiv.filter { Triple(it.norm, it.approxStartSample, it.approxEndSample) !in removeKeys }
        st.prevTail = st.prevTail.filter { Triple(it.norm, it.approxStartSample, it.approxEndSample) !in removeKeys }
    }
    if (moved.isEmpty()) return 0
    for (w in moved) { st.forced.add(w.copy()); st.forcedInWindow.add(w.copy()) }
    st.everForced = true
    st.forcedEvents += 1
    st.schedSeparatedWords += moved.size
    st.pendingOmissionSuspect = false
    st.criticalWatches.removeAll { watch -> moved.any { it.norm == watch.norm && it.approxStartSample == watch.startSample } }
    return moved.size
}

// ================= ASW1Z SS3.1/3.2: guardas de confirmacao =================

object GuardFlags {
    // Ablacao por processo: -Dsig2.guard.loop=0 | -Dsig2.guard.silence=0
    var loop: Boolean = System.getProperty("sig2.guard.loop", "1") != "0"
    // ASW3G: regra unica da guarda de loop -- so retem padrao no MESMO audio.
    // 0 = mutante "so por contagem" (regra antiga, retem sempre).
    var loopAudio: Boolean = System.getProperty("sig2.guard.loopAudio", "1") != "0"
    var silence: Boolean = System.getProperty("sig2.guard.silence", "1") != "0"
    // ASW1ZB: correcoes isolaveis na ablacao (todas ligadas por padrao)
    var closureSilence: Boolean = System.getProperty("sig2.guard.closureSilence", "1") != "0"
    var spanDedupe: Boolean = System.getProperty("sig2.guard.spanDedupe", "1") != "0"
    var exitCeiling: Boolean = System.getProperty("sig2.guard.exitCeiling", "1") != "0"
}

/** Indice, na janela, da palavra que COMPLETA o padrao degenerado (corrida >=4 ou bigrama x3).
 *  Mesma definicao de loopRegion, com o indice da conclusao. */
fun loopCompletionIndex(window: List<Word>): Int? {
    val norms = window.map { it.norm }
    var run = 1
    for (i in 1 until norms.size) {
        run = if (norms[i] == norms[i - 1]) run + 1 else 1
        if (run >= 4) return i
    }
    val seen = mutableMapOf<Pair<String, String>, Int>()
    for (i in 0 until norms.size - 1) {
        val g = norms[i] to norms[i + 1]
        val c = (seen[g] ?: 0) + 1
        seen[g] = c
        if (c >= 3) return i + 1
    }
    return null
}

/** Inicio, na janela, da ocorrencia que completou o padrao. */
fun loopCompletionStart(window: List<Word>, completeIdx: Int): Int {
    val norms = window.map { it.norm }
    var s = completeIdx
    while (s > 0 && norms[s - 1] == norms[completeIdx]) s--
    if (completeIdx - s + 1 >= 4) return s
    return maxOf(0, completeIdx - 1)
}

/** ASW3G: ocorrencias (faixas de indices) do padrao que completa em ci.
 *  Mesma deteccao de loopCompletionIndex: corrida >= 4 (unidade 1 palavra) ou
 *  bigrama x3 (unidade 2 palavras). */
fun loopPatternOccurrences(window: List<Word>, ci: Int): List<Pair<Int, Int>> {
    if (ci <= 0 || ci >= window.size) return emptyList()
    val isRun = ci >= 3 && window[ci].norm == window[ci - 1].norm &&
        window[ci - 1].norm == window[ci - 2].norm && window[ci - 2].norm == window[ci - 3].norm
    if (isRun) {
        var a = ci
        while (a > 0 && window[a - 1].norm == window[ci].norm) a--
        return (a..ci).map { it to it }
    }
    val n0 = window[ci - 1].norm
    val n1 = window[ci].norm
    val out = mutableListOf<Pair<Int, Int>>()
    for (j in 0 until window.size - 1) {
        if (window[j].norm == n0 && window[j + 1].norm == n1) out.add(j to (j + 1))
    }
    return out
}

/** ASW3G: TODAS as ocorrencias do padrao compartilham audio -- sobrepoem-se ou
 *  a lacuna entre faixas e <= gapMs (mesmo criterio de "duplicacao no mesmo
 *  audio" da ASW1ZB SS2.4, DUP_PHRASE_GAP_MS = 250 ms). */
fun loopPatternBurst(window: List<Word>, ci: Int, gapMs: Long): Boolean {
    val occ = loopPatternOccurrences(window, ci)
    if (occ.size < 3) return false
    val tol = gapMs * 16L
    val spans = occ.map { window[it.first].approxStartSample to window[it.second].approxEndSample }
        .sortedBy { it.first }
    for (i in 1 until spans.size) {
        val prevEnd = spans[i - 1].second
        val nextStart = spans[i].first
        if (nextStart - prevEnd > tol) return false
    }
    return true
}

fun silenceAnyOverlap(evs: List<Evidence>, a: Long, b: Long): Boolean {
    for (e in evs) if (e.kind == "SILENCE" && e.endSample > e.startSample &&
        Contract.overlapLen(e.startSample, e.endSample, a, b) > 0) return true
    return false
}

/**
 * ASW1Z SS3.1/3.2 -- decisao de admissao de UMA palavra ao texto confirmado/forcado.
 * "S": span inteiramente coberto por SILENCE absoluto -> descartada com telemetria.
 * "L": completaria padrao degenerado (corrida>=4 / bigrama x3) sobre a cauda confirmada
 *      dentro da vizinhanca pre-registrada (16 palavras / 12 s) -> retida e contada.
 * "O": admitida.
 * Nunca reescreve COMMITTED (salvo o mutante LOOP_GUARD_REWRITE, para teste) e nunca
 * despeja em forced[] (salvo o mutante LOOP_GUARD_FORCES, para teste).
 */
fun admitWord(
    st: StreamState, w: Word, accepted: List<Word>, absEvidence: List<Evidence>?, mutant: Mutant,
    count: Boolean = true,
): String {
    if (GuardFlags.silence && absEvidence != null && mutant != Mutant.SILENCE_BARRIER_OFF) {
        val covered = if (mutant == Mutant.SILENCE_GUARD_OVERLAP_ANY)
            silenceAnyOverlap(absEvidence, w.approxStartSample, w.approxEndSample)
        else Contract.silenceCovers(absEvidence, w.approxStartSample, w.approxEndSample)
        if (covered) {
            st.discardedOverSilence += 1
            if (st.discardedOverSilenceWords.size < 200) st.discardedOverSilenceWords.add(w.surface)
            return "S"
        }
    }
    if (!GuardFlags.loop || mutant == Mutant.LOOP_GUARD_HYPOTHESIS_ONLY) return "O"
    val first = accepted.firstOrNull()?.approxStartSample ?: w.approxStartSample
    val tail = st.committed.filter { it.approxEndSample >= first - Contract.COMMIT_LOOP_TAIL_MS * 16L }
        .takeLast(Contract.COMMIT_LOOP_TAIL_WORDS)
    val window = tail + accepted + listOf(w)
    val ci = loopCompletionIndex(window) ?: return "O"
    if (ci < tail.size + accepted.size) {
        // o padrao ja estava completo antes desta palavra (em COMMITTED/aceitas): so telemetria
        st.loopSuspect = true
        if (LoopDiag.on()) {
            val occ = LoopDiag.occurrences(window, ci)
            val occJson = occ.joinToString(",") { r ->
                "[" + window[r.first].approxStartSample + "," + window[r.last].approxEndSample + "," +
                    r.first + "," + r.last + "]"
            }
            LoopDiag.emit(
                "{\"kind\":\"already\",\"path\":\"" + LoopDiag.path + "\",\"pass\":" + LoopDiag.passSeq +
                    ",\"audio\":\"" + LoopDiag.audio + "\",\"word\":\"" + asw2JsonEscape(w.surface) +
                    "\",\"norm\":\"" + asw2JsonEscape(w.norm) + "\",\"a\":" + w.approxStartSample +
                    ",\"b\":" + w.approxEndSample + ",\"tok\":" + (if (w.hasTokenTime) 1 else 0) +
                    ",\"ci\":" + ci + ",\"tail\":" + tail.size + ",\"accepted\":" + accepted.size +
                    ",\"occ\":" + "[" + occJson + "]" + "}"
            )
        }
        return "O"
    }
    val startW = loopCompletionStart(window, ci)
    val rStart = window[startW].approxStartSample
    val rEnd = w.approxEndSample
    if (LoopDiag.on()) {
        val occ = LoopDiag.occurrences(window, ci)
        val occJson = occ.joinToString(",") { r ->
            "[" + window[r.first].approxStartSample + "," + window[r.last].approxEndSample + "," +
                r.first + "," + r.last + "]"
        }
        LoopDiag.emit(
            "{\"kind\":\"hold\",\"path\":\"" + LoopDiag.path + "\",\"pass\":" + LoopDiag.passSeq +
                ",\"audio\":\"" + LoopDiag.audio + "\",\"word\":\"" + asw2JsonEscape(w.surface) +
                "\",\"norm\":\"" + asw2JsonEscape(w.norm) + "\",\"a\":" + w.approxStartSample +
                ",\"b\":" + w.approxEndSample + ",\"tok\":" + (if (w.hasTokenTime) 1 else 0) +
                ",\"cyc\":" + (ci - startW + 1) +
                ",\"tail\":" + tail.size + ",\"accepted\":" + accepted.size +
                ",\"wid\":" + (tail.size + accepted.size) +
                ",\"wStart\":" + rStart + ",\"wEnd\":" + rEnd +
                ",\"occ\":" + "[" + occJson + "]" +
                ",\"tailWords\":" + LoopDiag.wordsJson(tail) +
                ",\"acceptedWords\":" + LoopDiag.wordsJson(accepted) + "}"
        )
    }
    if (GuardFlags.loopAudio && !loopPatternBurst(window, ci, Contract.LOOP_BURST_GAP_MS)) {
        st.loopLegitRepeated += 1
        if (LoopDiag.on()) {
            val occ = LoopDiag.occurrences(window, ci)
            val occJson = occ.joinToString(",") { r ->
                "[" + window[r.first].approxStartSample + "," + window[r.last].approxEndSample + "," +
                    r.first + "," + r.last + "]"
            }
            LoopDiag.emit(
                "{\"kind\":\"legit\",\"path\":\"" + LoopDiag.path + "\",\"pass\":" + LoopDiag.passSeq +
                    ",\"audio\":\"" + LoopDiag.audio + "\",\"word\":\"" + asw2JsonEscape(w.surface) +
                    "\",\"norm\":\"" + asw2JsonEscape(w.norm) + "\",\"a\":" + w.approxStartSample +
                    ",\"b\":" + w.approxEndSample + ",\"occ\":" + "[" + occJson + "]" +
                    ",\"tailWords\":" + LoopDiag.wordsJson(tail) +
                    ",\"acceptedWords\":" + LoopDiag.wordsJson(accepted) + "}"
            )
        }
        return "O"
    }
    if (st.loopRegions.none { it.first == rStart && it.second == rEnd }) st.loopRegions.add(rStart to rEnd)
    st.loopSuspect = true
    val key = Triple(w.norm, w.approxStartSample, w.approxEndSample)
    if (count) {
        if (st.loopHeldKeys.add(key)) {
            st.unresolvedDropped += 1
            st.unresolvedSpansLog.add(w.copy())
            st.unresolvedLoopHeld += 1
            st.loopGuardHeld += 1
        }
    }
    if (mutant == Mutant.LOOP_GUARD_REWRITE && st.committed.isNotEmpty()) {
        st.committed[st.committed.size - 1] = w.copy()
        st.loopGuardRewritten += 1
    }
    if (mutant == Mutant.LOOP_GUARD_FORCES) {
        st.forced.add(w.copy()); st.forcedInWindow.add(w.copy())
        st.everForced = true; st.forcedEvents += 1
    }
    return "L"
}

fun earliestUnconfirmedStart(st: StreamState): Long? =
    (st.pendingDiv + st.prevTail).minOfOrNull { it.approxStartSample }

// ASW1T SS2.1: prova posicional por alinhamento — casamento exato (LCS por
// norma) define a terna; palavra casada/substituida resolved com prova de span
// contra a contraparte alinhada; delecao NO MEIO entre casamentos eh omissao
// (sem contraparte, unresolved); delecao/substituicao na BORDA (antes do
// primeiro ou depois do ultimo casamento) resolve com a melhor contraparte
// por centro, exigindo intersecao ou proximidade de span. Token critico sem
// presenca tolerante nem silencio nunca resolve aqui (veto por palavra).
fun spanProofClose(a: Word, b: Word): Boolean {
    val la = a.approxEndSample - a.approxStartSample
    val lb = b.approxEndSample - b.approxStartSample
    if (la <= 0 || lb <= 0) return false
    val o = Contract.overlapLen(a.approxStartSample, a.approxEndSample, b.approxStartSample, b.approxEndSample)
    if (o * 4 >= minOf(la, lb)) return true
    val gap = maxOf(0L, maxOf(a.approxStartSample, b.approxStartSample) - minOf(a.approxEndSample, b.approxEndSample))
    val cd = kotlin.math.abs((a.approxStartSample + a.approxEndSample) - (b.approxStartSample + b.approxEndSample)) / 2
    return gap * 4 <= la + lb && cd <= la + lb
}

// ASW1V SS2.3: contraparte de fechamento por span+valor, nunca por superficie sozinha:
// (i) overlap >=25% da menor OU centros dentro da soma dos comprimentos; e
// (ii) mesma norma / mesmo valor numerico (agreeEq) OU mesma faixa com evidencia de token
//      (contraparte com tempo de token valido e overlap >=25% -- interseccao exigida).
fun spanCandidateOk(w: Word, u: Word, similarity: Boolean): Boolean {
    val la = w.approxEndSample - w.approxStartSample
    val lb = u.approxEndSample - u.approxStartSample
    if (la <= 0 || lb <= 0) return false
    val o = Contract.overlapLen(w.approxStartSample, w.approxEndSample, u.approxStartSample, u.approxEndSample)
    val overlapQuarter = o * 4 >= minOf(la, lb)
    val cd = kotlin.math.abs((w.approxStartSample + w.approxEndSample) - (u.approxStartSample + u.approxEndSample)) / 2
    if (Contract.wordsAgree(w.norm, u.norm, similarity)) {
        if (overlapQuarter || cd <= la + lb) return true
    }
    // Divergente: mesma faixa (clausula (i): overlap>=25% OU centros dentro da soma)
    // com evidencia de span do motor (tempo de token valido OU fronteira de segmento
    // segIndex>=0 -- nivel NONE fora). Sem clausula (i) nao ha intersecao de faixa.
    val evidence = u.hasTokenTime || u.segIndex >= 0
    if (evidence && (overlapQuarter || cd <= la + lb)) return true
    return false
}

fun lcsMatchMap(old: List<Word>, new: List<Word>, similarity: Boolean = false): Map<Int, Int> {
    val n = old.size; val m = new.size
    if (n == 0 || m == 0) return emptyMap()
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            dp[i][j] = if (Contract.wordsAgree(old[i].norm, new[j].norm, similarity)) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
    }
    val out = linkedMapOf<Int, Int>()
    var i = 0; var j = 0
    while (i < n && j < m) {
        when {
            Contract.wordsAgree(old[i].norm, new[j].norm, similarity) -> { out[i] = j; i++; j++ }
            dp[i + 1][j] >= dp[i][j + 1] -> i++
            else -> j++
        }
    }
    return out
}

fun closureResolvedIdx(old: List<Word>, droppedIdx: List<Int>, hCurr: List<Word>, evidence: List<Evidence>, mutant: Mutant): Set<Int> {
    if (mutant == Mutant.POSITIONAL_FREE_CURE) return droppedIdx.toSet()
    if (hCurr.isEmpty()) return emptySet()
    val sim = mutant == Mutant.AGREEMENT_SIMILARITY
    val matches = lcsMatchMap(old, hCurr, similarity = sim)
    val resolved = mutableSetOf<Int>()
    for (i in droppedIdx) {
        val w = old[i]
        if (Contract.isCriticalNorm(w.norm) && !Contract.tokenPresent(hCurr, w.norm, w.approxStartSample, w.approxEndSample) && !Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample)) continue
        if (mutant == Mutant.CLOSURE_SURFACE_ONLY) {
            // Mutante: resolve por superficie (agreeEq) em qualquer posicao/span.
            if (matches.containsKey(i) || hCurr.any { Contract.wordsAgree(w.norm, it.norm, sim) }) resolved.add(i)
            continue
        }
        val mIdx = matches[i]
        if (mIdx != null && spanCandidateOk(w, hCurr[mIdx], sim)) {
            resolved.add(i)
            continue
        }
        // ASW1V: casamento LCS com span reprovado nao veta outras contrapartes
        // span-validas do universo (oscilacao funde duas palavras numa so).
        // Vizinhos imediatos do casamento tambem valem (fusão com a palavra adjacente);
        // palavra sem casamento segue restrita ao contexto (guarda de delecao no meio).
        if (mIdx != null) {
            val neigh = listOf(mIdx - 1, mIdx + 1).filter { it in hCurr.indices }
            if (neigh.any { j -> spanCandidateOk(w, hCurr[j], sim) }) resolved.add(i)
            continue
        }
        val prevM = matches.keys.filter { it < i }.maxOrNull()
        val nextM = matches.keys.filter { it > i }.minOrNull()
        if (prevM != null && nextM != null) {
            // ASW1V SS2.3: entre casamentos, contraparte so dentro da faixa entre ancoras;
            // sem palavra entre as ancoras nao ha contraparte (delecao no meio: guarda ASW1T).
            val newsBetween = (matches[prevM]!! + 1 until matches[nextM]!!).toList()
            if (newsBetween.any { j -> spanCandidateOk(w, hCurr[j], sim) }) resolved.add(i)
        } else {
            // Borda (antes do primeiro/depois do ultimo casamento, ou sem casamento):
            // qualquer contraparte do universo com prova de span+valor/token resolve.
            if (hCurr.any { u -> spanCandidateOk(w, u, sim) }) resolved.add(i)
        }
    }
    return resolved
}

fun positionalSpanOk(old: List<Word>, new: List<Word>, from: Int, toExclusive: Int): Boolean {
    // ASW1S: substituicao posicional exige sobreposicao >=25% da menor -- a
    // interpolacao proporcional deriva com o tamanho das palavras vizinhas
    // (ponto->por: 40% na trilha/sintetico), mas ocorrencia posterior de
    // repeticao legitima tem overlap ~0 com o span substituido.
    for (i in from until minOf(toExclusive, old.size)) {
        if (i >= new.size) return false
        val a = old[i]; val b = new[i]
        val la = a.approxEndSample - a.approxStartSample
        val lb = b.approxEndSample - b.approxStartSample
        val m = minOf(la, lb)
        if (m <= 0) return false
        val o = Contract.overlapLen(a.approxStartSample, a.approxEndSample, b.approxStartSample, b.approxEndSample)
        val centerDist = kotlin.math.abs((a.approxStartSample + a.approxEndSample) - (b.approxStartSample + b.approxEndSample)) / 2
        if (o * 4 < m && centerDist > 400L * 16L + (la + lb) / 8) return false
    }
    return true
}

fun criticalUnresolved(words: List<Word>, hCurr: List<Word>, evidence: List<Evidence>): List<Word> =
    words.filter { w ->
        Contract.isCriticalNorm(w.norm) &&
            !Contract.tokenPresent(hCurr, w.norm, w.approxStartSample, w.approxEndSample) &&
            !Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample)
    }

fun onPass(st: StreamState, inp: PassInput): PassResult {
    val mutant = inp.mutant
    val simAgree = mutant == Mutant.AGREEMENT_SIMILARITY
    // 1 FENCE
    if (st.cancelled || st.finalized || inp.generation != st.generation) {
        return PassResult(dropped = true)
    }
    val ws = inp.wsSample; val we = inp.weSample
    val reason = inp.reason
    // ASW1R SS3.5: anotacoes nao faladas fora ANTES de confirmar (contadas a parte)
    val annRe = Regex("\\[[^\\]]*\\]|\\([^)]*\\)")
    fun cleanText(s: String): String =
        s.replace(annRe, " ").replace("♪", " ").replace(Regex("\\s+"), " ").trim()
    val segments = inp.segments.map { SegmentTime(cleanText(it.text), it.t0Ms, it.t1Ms) }.filter { it.text.isNotEmpty() }
    val joinedClean = cleanText(inp.words.joinToString(" "))
    val cleanedWords = if (joinedClean.isEmpty()) emptyList() else joinedClean.split(" ")
    val filteredNow = if (inp.words.isNotEmpty()) maxOf(0, inp.words.size - cleanedWords.size)
        else maxOf(0, inp.segments.size - segments.size)
    st.nonSpeechFiltered += filteredNow
    val level = Contract.effectiveLevel(inp.declaredLevel, segments, ws, we)
    for (r in Contract.segmentRejectionReasons(segments, ws, we)) {
        st.segRejectionCounts[r] = (st.segRejectionCounts[r] ?: 0) + 1
    }
    val windowMsPre = (we - ws) / 16.0
    st.segEdgeOvershoot += segments.count { it.t1Ms > windowMsPre }
    val evidence = inp.evidence
    val absEvidence = inp.evidenceAbs
    if (absEvidence != null) {
        st.lastEvidenceAbs = absEvidence
        for (e in absEvidence) {
            if (st.absEvidenceHistory.none { it.kind == e.kind && it.startSample == e.startSample && it.endSample == e.endSample })
                st.absEvidenceHistory.add(e)
        }
        if (st.absEvidenceHistory.size > 400) st.absEvidenceHistory.subList(0, st.absEvidenceHistory.size - 400).clear()
        st.absEvidenceHistory.sortBy { it.startSample }
    }
    val absAll: List<Evidence> = st.absEvidenceHistory
    val decodeEnd = inp.decodeEndSample
    st.analysed.add(ws to decodeEnd)
    val rawBase = Contract.interpolateWords(cleanedWords, segments, ws, we, level)
    val windowMs = (we - ws) / 16.0
    // Tempos de token do motor (quando houver e alinhados a hipotese crua):
    // servem como fronteira provada de trim/teto em SEGMENT (SS3.4); sem prova, ignorados.
    // ASW1U SS2.1: validacao POR PALAVRA -- palavra com token valido ganha fronteira
    // propria (span do token, hasTokenTime=true) independente do segmento que a contem;
    // palavra invalida mantem span interpolado sem token. Nada de tudo-ou-nada.
    val wt = inp.wordTimes
    val wtAligned = level != "NONE" && wt.isNotEmpty() && wt.size == rawBase.size
    val wordTimesOk = wtAligned
    val raw = if (wtAligned) {
        var tokValid = 0
        val mapped = rawBase.mapIndexed { idx, w ->
            val tw = wt[idx]
            val tempoOk = tw.t1Ms > tw.t0Ms && tw.t0Ms >= -1000.0 && tw.t0Ms <= windowMs + 120.0 && tw.t1Ms <= windowMs + 120.0
            if (tempoOk) {
                val a = (ws + (tw.t0Ms * 16).toLong()).coerceIn(ws, we)
                val b = (ws + (tw.t1Ms * 16).toLong()).coerceIn(ws, we)
                if (b > a) {
                    tokValid += 1
                    Word(w.surface, w.norm, w.segIndex, a, b, w.atWindowEdge, w.segDurMs, w.segWordCount, true)
                } else w
            } else w
        }
        st.tokenBoundaryWords += tokValid
        mapped
    } else rawBase

    // ASW1V SS2.4: registra a hipotese crua desta passada (presenca repetida no teto).
    if (raw.isNotEmpty()) {
        st.hypHistory.add(HypRecord(ws, we, raw.map { it.copy() }))
        while (st.hypHistory.size > Contract.HYP_HISTORY_MAX) st.hypHistory.removeAt(0)
    }

    // ASW6A §5.3 — passada degenerada no teto: `loop_abortado=true` ou ≤ 2
    // palavras em janela ≥ 8 s com evidência de fala. Até 2 passadas seguidas
    // são espera (não despeja nada em forced e não altera prevTail); esgotado o
    // limite, o caminho normal volta até uma passada não degenerada. A regra só
    // existe atrás das chaves ASW6A_DEGENERATE_HOLD/MUT_*; o default fica igual.
    val silenceCoversWindow = Contract.silenceCovers(inp.evidence, ws, we) ||
        (inp.evidenceAbs != null && Contract.silenceCovers(inp.evidenceAbs, ws, we))
    val silenceMasked = mutant == Mutant.ASW6A_MUT_SILENCE_MASK && silenceCoversWindow
    val sparseDegenerate = windowMs >= 8000.0 && raw.isNotEmpty() && raw.size <= 2 &&
        (mutant == Mutant.ASW6A_MUT_SILENCE_MASK || !silenceCoversWindow)
    val degenerate = reason == Reason.STREAMING && windowMs >= Contract.HARD_WINDOW_CEILING_MS &&
        (inp.loopAborted || sparseDegenerate || silenceMasked)
    if (degenerate && (mutant == Mutant.ASW6A_DEGENERATE_HOLD ||
        mutant == Mutant.ASW6A_MUT_DEGENERATE_UNLIMITED || mutant == Mutant.ASW6A_MUT_SILENCE_MASK)
    ) {
        val unlimited = mutant == Mutant.ASW6A_MUT_DEGENERATE_UNLIMITED
        val mask = mutant == Mutant.ASW6A_MUT_SILENCE_MASK
        if (!st.degenerateExhausted || unlimited || mask) {
            if (st.degenerateStreak < 2 || unlimited || mask) {
                st.degenerateStreak += 1
                st.degenerateHeld += 1
                return PassResult(
                    partial = false, trim = null, stall = st.stall,
                    committedText = st.committedText(), forcedText = st.forcedText(),
                    provisionalText = st.provisionalText(),
                    pendingDiv = st.pendingDiv.map { it.surface }, level = level,
                    deferred = true, degenerateHold = true,
                )
            }
            st.degenerateExhausted = true
            st.degenerateNormalAfterLimit += 1
        }
    } else if (!degenerate) {
        st.degenerateStreak = 0
        st.degenerateExhausted = false
    }

    fun ceilingOnEmpty(): PassResult {
        if (windowMs >= Contract.HARD_WINDOW_CEILING_MS) st.ceilingBlocked = true
        return PassResult(
            partial = st.ceilingBlocked, trim = null, stall = st.stall,
            pendingDiv = st.pendingDiv.map { it.surface }, level = level,
        )
    }

    // 2 vazio
    if (raw.isEmpty()) {
        if (reason == Reason.FINAL_STOP || reason == Reason.VAD_PAUSE) {
            val seen = mutableSetOf<Triple<String, Long, Long>>()
            var unres = 0; var disc = 0; var discAbs = 0
            for (w in st.pendingDiv + st.prevTail) {
                val key = Triple(w.norm, w.approxStartSample, w.approxEndSample)
                if (!seen.add(key)) continue
                when {
                    // ASW1ZB SS3.1: fechamento consulta a evidencia absoluta da barreira 3.2
                    silenceByAbs(absAll, w, mutant) -> {
                        discAbs++
                        st.discardedOverSilence += 1
                        st.discardedOverSilenceEmpty += 1
                        if (st.discardedOverSilenceWords.size < 200) st.discardedOverSilenceWords.add(w.surface)
                    }
                    Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample) -> disc++
                    else -> { unres++; st.unresolvedSpansLog.add(w.copy()) }
                }
            }
            st.discardedWithEvidence += disc
            st.unresolvedDropped += unres
            st.unresolvedEmptyDrain += unres
            st.pendingDiv = emptyList(); st.prevTail = emptyList()
            return PassResult(emptyDrain = true, partial = unres > 0, level = level, nonSpeechFiltered = filteredNow)
        }
        st.stall += 1
        return ceilingOnEmpty().copy(emptyHold = true, stall = st.stall, nonSpeechFiltered = filteredNow)
    }

    // SS3.2: provisoria cujo audio SAIU da janela (fim <= ws) sem confirmar:
    // conta uma unica vez (dedupe pendingDiv x prevTail); com evidencia de silencio, descartada.
    run {
        val seenX = mutableSetOf<Triple<String, Long, Long>>()
        var unresX = 0; var discX = 0; var discAbsX = 0
        // ASW1V SS2.3: provisoria que sai da janela mas cuja faixa ja foi coberta por
        // contraparte com span+valor/token (pool/raw desta passada) eh revisao resolvida,
        // nao perda -- espelho val125 N1-A tiny (principal/HP cobertos por aprim/se/palapé).
        val exitUniverse = if (level != "NONE") st.committedInWindow + st.forcedInWindow + raw else emptyList()
        val exitCand = (st.pendingDiv.filter { it.approxEndSample <= ws } + st.prevTail.filter { it.approxEndSample <= ws })
            .filter { seenX.add(Triple(it.norm, it.approxStartSample, it.approxEndSample)) }
        // ASW1ZB SS3.3: a regra do teto vale apenas para a pendente MAIS ANTIGA depois do
        // ultimo confirmado, sem lacuna e sem relocacao.
        val oldest = exitCand.minByOrNull { it.approxStartSample }
        var ceilingTried = false
        for (w in exitCand) {
            val critVeto = Contract.isCriticalNorm(w.norm) &&
                !Contract.tokenPresent(exitUniverse, w.norm, w.approxStartSample, w.approxEndSample) &&
                !Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample)
            val resolvedBySpan = exitUniverse.isNotEmpty() && !critVeto &&
                (if (mutant == Mutant.CLOSURE_SURFACE_ONLY) exitUniverse.any { Contract.wordsAgree(w.norm, it.norm, simAgree) }
                 else exitUniverse.any { u -> spanCandidateOk(w, u, simAgree) })
            if (!ceilingTried && w === oldest) {
                ceilingTried = true
                if (exitCeilingEligible(st, w, mutant)) {
                    st.exitCeilingConfirmed += 1
                    st.committed.add(w.copy()); st.committedInWindow.add(w.copy())
                    continue
                }
            }
            when {
                // ASW1ZB SS3.1: exit consulta a evidencia absoluta da barreira 3.2
                silenceByAbs(absAll, w, mutant) -> {
                    discAbsX++
                    st.discardedOverSilence += 1
                    st.discardedOverSilenceExit += 1
                    if (st.discardedOverSilenceWords.size < 200) st.discardedOverSilenceWords.add(w.surface)
                }
                Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample) -> discX++
                resolvedBySpan -> st.healedCount += 1
                else -> { unresX++; st.unresolvedSpansLog.add(w.copy()); if (hasHistoryCounterpart(st, w)) st.exitWithHistoryCounterpart += 1 }
            }
        }
        st.unresolvedDropped += unresX
        st.unresolvedExit += unresX
        st.discardedWithEvidence += discX
        if (st.pendingDiv.any { it.approxEndSample <= ws }) st.pendingDiv = st.pendingDiv.filter { it.approxEndSample > ws }
        if (st.prevTail.any { it.approxEndSample <= ws }) st.prevTail = st.prevTail.filter { it.approxEndSample > ws }
    }

    // 3 ponte (poda: so fica na ponte o que ainda esta no audio da janela)
    st.committedInWindow.retainAll { it.approxEndSample > ws - 200L * 16L }
    st.forcedInWindow.retainAll { it.approxEndSample > ws - 200L * 16L }
    val prevTailWords = st.prevTail
    val p = st.committedInWindow.toList() + st.forcedInWindow.toList()
    val align = Contract.bandedAnchoredPrefixAlign(p, raw, trustSpans = level != "NONE", similarity = simAgree)
    var cut = align.cut; var ratio = align.ratio; var cutAmb = align.ambiguous
    var edgeReleased = false
    // ASW1R (diagnostico pos-trim real, trilha instrumentada): o alinhamento
    // por prefixo do pool falha quando o decoder revisa as palavras do pool
    // ou nao reemite o contexto de borda. Fallbacks ordenados, todos com a
    // mesma garantia (hCurr comeca depois do ultimo COMMITTED):
    //  1. cauda do pool (ultimas ate 3 palavras) encontrada em raw[0..16];
    //  2. sequencia inicial de prevTail encontrada em raw[0..16] (corte nela);
    //  3. pool inteiro dentro do overlap do trim (fim <= ws+400ms): libera.
    // Sem fallback, segue o hold suspeito original (STREAMING).
    if (align.tieResolved) st.bandedTieSpanResolved += 1
    if (ratio < 0.50 && p.isNotEmpty()) {
        val surfOnly = mutant == Mutant.BRIDGE_SURFACE_ONLY || level == "NONE"
        val tailSeq = p.takeLast(3).map { it.norm }
        var found = -1
        var jj = 0
        while (jj <= minOf(16, raw.size - tailSeq.size)) {
            if ((0 until tailSeq.size).all { k -> Contract.wordsAgree(raw[jj + k].norm, tailSeq[k], simAgree) }) { found = jj; break }
            jj++
        }
        if (found >= 0 && (surfOnly || Contract.seqOverlapHalf(p.takeLast(tailSeq.size), raw.subList(found, found + tailSeq.size)))) {
            cut = found + tailSeq.size; ratio = 1.0; cutAmb = false
        } else {
            if (found >= 0) st.bridgeFallbackSpanRejected += 1
            if (prevTailWords.isNotEmpty()) {
                val needP = minOf(3, prevTailWords.size)
                val seqP = prevTailWords.subList(0, needP).map { it.norm }
                var foundP = -1
                var jp = 0
                while (jp <= minOf(16, raw.size - needP)) {
                    // ASW1T (ajuste C1 large FINAL): 'Vê' x 'v.' nao casa por
                    // superficie exata, mas casa por faixa: distancia <=1 E
                    // overlap >=50% da menor span com a palavra do provisorio.
                    val seqOk = (0 until needP).all { k ->
                        val rn = raw[jp + k].norm
                        rn == seqP[k] || (!surfOnly && Contract.editDistChars(seqP[k], rn) <= 1 && (seqP[k].startsWith(rn) || rn.startsWith(seqP[k])) && Contract.spanOverlapHalf(prevTailWords[k], raw[jp + k]))
                    }
                    if (seqOk) { foundP = jp; break }
                    jp++
                }
                if (foundP >= 0 && (surfOnly || Contract.seqOverlapTol(prevTailWords.subList(0, needP), raw.subList(foundP, foundP + needP)))) {
                    cut = foundP; ratio = 1.0; cutAmb = false
                } else if (foundP >= 0) st.bridgeFallbackSpanRejected += 1
            }
        }
        if (ratio < 0.50 && p.all { it.approxEndSample <= ws + 400L * 16L }) {
            edgeReleased = true
            cut = 0; ratio = 1.0; cutAmb = false
            st.bridgeEdgeReleased += 1
        }
    }
    // ASW3F SS3.2: no fechamento final, o prefixo ja confirmado e o maior
    // sufixo de committed/forced que o raw reemite; a cauda seguinte e
    // confirmada pelo passe final (guardas continuam valendo).
    var finalCommittedPrefixCut = 0
    if (reason == Reason.FINAL_STOP && level != "NONE") {
        cut = Contract.finalCommittedPrefixCut(raw, p)
        finalCommittedPrefixCut = cut
        ratio = 1.0
        cutAmb = false
    }
    // ASW5C SS2.1: no fechamento, quando o corte por sufixo nao encontra
    // alinhamento (cut == 0), a palavra do bruto que REEMITE uma palavra ja
    // confirmada e cujo span termina ANTES do fim do ultimo confirmado
    // (committedCoverageEnd) menos a tolerancia pre-registrada de incerteza de
    // span e reemissao do prefixo: nao e anexada (conta em
    // finalPrefixReemitDropped) e COMMITTED nao e reescrito. A palavra que cruza
    // ou passa do fim confirmado, e a palavra nova dentro da cobertura (como o
    // "nao" do U7 e o "A" do C4 21,5 s), NAO e reemissao e segue o caminho atual
    // (guardas, dedupe, barreira). A exigencia de reemissao e pre-registrada:
    // so o span quebraria U7 (ASW1U) e F1 (ASW3F C2).
    val finalPrefixReemitIdx: Set<Int> = if (reason == Reason.FINAL_STOP && level != "NONE" &&
        cut == 0 && mutant != Mutant.FINAL_PREFIX_TEXT_ONLY
    ) {
        val committedCoverageEnd = st.committed.lastOrNull()?.approxEndSample
        if (committedCoverageEnd == null) emptySet() else {
            val floor = committedCoverageEnd - Contract.FINAL_PREFIX_REEMIT_TOL_MS * 16L
            val tolSamples = Contract.FINAL_PREFIX_REEMIT_TOL_MS * 16L
            val near = st.committed
                .filter { it.approxEndSample <= committedCoverageEnd }
                .takeLast(Contract.FINAL_PREFIX_REEMIT_NEAR_WORDS)
            raw.indices.filter { i ->
                val rw = raw[i]
                if (rw.approxEndSample >= floor) {
                    false
                } else if (near.any { sameValue(it, rw) }) {
                    true
                } else {
                    st.committed.any { cw ->
                        sameValue(cw, rw) && Contract.overlapLen(
                            cw.approxStartSample - tolSamples,
                            cw.approxEndSample + tolSamples,
                            rw.approxStartSample,
                            rw.approxEndSample,
                        ) > 0
                    }
                }
            }.toSet()
        }
    } else emptySet()
    if (reason == Reason.STREAMING && ratio < 0.50 && p.isNotEmpty()) {
        st.stall += 1
        st.bridgeSuspect += 1
        // ASW1S SS2.5: hold nao trava a sessao ate o teto -- com janela >=16s,
        // separa o provisorio elegivel (alvo WORD 6s / SEGMENT 12s) em forced[]
        // e trima para a fronteira, em vez de esperar catch-up descartar a faixa.
        if (windowMs >= Contract.HARD_WINDOW_CEILING_MS) {
            val targetMs = if (level == "WORD") Contract.WORD_CEILING_TARGET_MS else Contract.SEGMENT_CEILING_TARGET_MS
            val target = ws + targetMs.toLong() * 16L
            // ASW1U SS2.3 (D1): provisorio presente na hipotese atual adia o teto em
            // vez de despejar em forced[] o que as hipoteses contem. So ate o limite
            // do episodio; esgotado, a separacao elegivel abaixo volta a valer.
            val candH = (st.pendingDiv + st.prevTail)
                .distinctBy { Triple(it.norm, it.approxStartSample, it.approxEndSample) }
                .filter { it.approxEndSample <= target }
            val presentH = candH.count { cw -> Contract.tokenPresent(raw, cw.norm, cw.approxStartSample, cw.approxEndSample) }
            // ASW1W SS2.3: candidatos com presenca >=3 SEM token estendem o limite de
            // adiamento (pre-registrado: 16) enquanto a superficie ainda e reemitida.
            val deferMaxH = if (candH.any { presenceWithoutToken(st, it) }) Contract.CEILING_DEFER_PRESENCE_MAX else Contract.CEILING_DEFER_MAX
            if (level != "NONE" && candH.isNotEmpty() && presentH * 2 >= candH.size && st.ceilingDeferEpisode < deferMaxH) {
                st.ceilingDeferred += 1
                st.ceilingDeferEpisode += 1
                val r = ceilingOnEmpty()
                return r.copy(heldShort = true, ratio = ratio, cutAmbiguous = cutAmb, stall = st.stall,
                    nonSpeechFiltered = filteredNow, bridgePoolSize = p.size, bridgeCut = cut, deferred = true)
            }
            val sepN = separateUnconfirmedBefore(st, target, "hold", mutant, inp.evidenceAbs)
            if (sepN > 0) {
                st.ceilingDeferEpisode = 0
                st.holdCeilingSeparatedWords += sepN
                val eligEnd = (st.forcedInWindow.map { it.approxEndSample }.maxOrNull() ?: target)
                val trimSep = maxOf(ws + 1000L * 16L, eligEnd - 400L * 16L)
                if (trimSep > ws) applyTrim(st, trimSep)
                val r = ceilingOnEmpty()
                st.ceilingBlocked = false
                return r.copy(heldShort = true, ratio = ratio, cutAmbiguous = cutAmb, stall = st.stall,
                    trim = if (trimSep > ws) trimSep else null, deltaForced = st.forced.takeLast(sepN).map { it.surface },
                    forced = true, partial = true, nonSpeechFiltered = filteredNow, bridgePoolSize = p.size, bridgeCut = cut)
            }
            // ASW1V SS2.4: nada despejou, mas repeticao com token confirmou -- avanca a
            // fronteira pelo trim das salvas e encerra o episodio (sem everForced novo).
            val savedNow = st.lastSepSavedRepeat
            if (savedNow > 0) {
                st.ceilingDeferEpisode = 0
                val eligEnd = (st.committed.takeLast(savedNow).map { it.approxEndSample }.maxOrNull() ?: target)
                val trimSep = maxOf(ws + 1000L * 16L, eligEnd - 400L * 16L)
                if (trimSep > ws) applyTrim(st, trimSep)
                val r = ceilingOnEmpty()
                st.ceilingBlocked = false
                return r.copy(heldShort = true, ratio = ratio, cutAmbiguous = cutAmb, stall = st.stall,
                    trim = if (trimSep > ws) trimSep else null, delta = st.committed.takeLast(savedNow).map { it.surface },
                    forced = false, partial = st.everForced, nonSpeechFiltered = filteredNow, bridgePoolSize = p.size, bridgeCut = cut)
            }
        }
        st.diagHoldRatio += 1
        val r = ceilingOnEmpty()
        return r.copy(heldShort = true, ratio = ratio, cutAmbiguous = cutAmb, stall = st.stall, nonSpeechFiltered = filteredNow, bridgePoolSize = p.size, bridgeCut = cut)
    }
    var hCurr = raw.drop(cut)
    var hOff = cut
    if (edgeReleased && hCurr.isNotEmpty()) {
        val pNorms = p.map { it.norm }
        var dropN = 0
        for (len in minOf(pNorms.size, hCurr.size) downTo 1) {
            if (hCurr.subList(0, len).map { it.norm } == pNorms.subList(pNorms.size - len, pNorms.size)) { dropN = len; break }
        }
        if (dropN > 0) { hCurr = hCurr.drop(dropN); hOff += dropN }
    }
    // ASW1S SS2.2: cabeca de hCurr que eh variante da ultima palavra do pool
    // (mesma faixa de audio: overlap >=50% da menor + superficie variante) ja
    // foi commitada -- descartar do hCurr em vez de deixa-la virar prevTail e
    // confirmar a variante depois (duplicacao flutando/frutando da trilha real).
    if (p.isNotEmpty() && level != "NONE" && mutant != Mutant.BRIDGE_SURFACE_ONLY) {
        val tailW = p.last()
        while (hCurr.isNotEmpty()) {
            val head = hCurr[0]
            if (Contract.spanOverlapBothHalf(head, tailW) && Contract.isVariantOf(head.norm, tailW.norm)) {
                hCurr = hCurr.drop(1); hOff += 1
                st.bridgeVariantHeadDropped += 1
            } else break
        }
    }
    // ASW1R (diagnostico pos-trim real): apos trim, hCurr pode comecar com
    // contexto ja COMMITTED reemitido antes de prevTail[0]. Se a sequencia
    // inicial de prevTail (ate 3 palavras) casa em hCurr[j], j>=1, com spans
    // compativeis, o prefixo anterior eh confirmado reemitido: descartar do
    // hCurr (nao eh perda; ja esta no committed) e realinhar o acordo.
    if (prevTailWords.isNotEmpty() && hCurr.size > 1) {
        val need = minOf(3, prevTailWords.size)
        var j = 1
        while (j <= minOf(16, hCurr.size - 1)) {
            var m = 0
            while (m < need && j + m < hCurr.size && m < prevTailWords.size &&
                Contract.wordsAgree(hCurr[j + m].norm, prevTailWords[m].norm, simAgree)
            ) m++
            if (m >= need) {
                val lastDroppedEnd = hCurr[j - 1].approxEndSample
                val matchStart = hCurr[j].approxStartSample
                val surfOk = lastDroppedEnd <= prevTailWords[0].approxEndSample + 400L * 16L &&
                    matchStart >= prevTailWords[0].approxStartSample - 1000L * 16L
                // ASW1S SS2.2: reemissao so descarta com prova de span -- cada
                // palavra dropada se sobrepoe a alguma do pool e a sequencia
                // casada se sobrepoe a prevTail correspondente. Sem prova, o
                // prefixo fica (repeticao legitima posterior nao se perde).
                val spanOk = mutant == Mutant.REALIGN_SURFACE_ONLY || level == "NONE" ||
                    (Contract.seqOverlapQuarter(hCurr.subList(0, j), p) &&
                        Contract.seqOverlapTol(hCurr.subList(j, j + need), prevTailWords.subList(0, need)))
                if (surfOk && spanOk) {
                    hCurr = hCurr.drop(j)
                    hOff += j
                } else if (surfOk) {
                    st.realignSpanRejected += 1
                }
                break
            }
            j++
        }
    }
    // ASW5L §2.4 — diagnostico: o bruto existe mas o corte de prefixo consumiu tudo.
    if (raw.isNotEmpty() && hCurr.isEmpty()) st.diagPrefixCut += 1
    var k = 0
    var partial = false
    var deferredPass = false
    var loopHeldFinal = false
    var deltaForced: List<String> = emptyList()
    var trim: Long? = null
    var pendingNew: List<Word> = st.pendingDiv

    if (reason == Reason.FINAL_STOP || reason == Reason.VAD_PAUSE) {
        // elegibilidade do fechamento ANTES de resolver pendencia
        var confirmOk: Boolean
        if (reason == Reason.FINAL_STOP) {
            confirmOk = true
            if (level == "NONE") st.closureWithoutTimes = true
            if (cutAmb || ratio < 0.50) st.ambiguousBridge = true
        } else {
            val lastSpeech = prevTailWords.lastOrNull()?.approxEndSample
                ?: hCurr.lastOrNull()?.approxEndSample ?: ws
            val pok = Contract.pauseOk(evidence, lastSpeech, we) ||
                (mutant == Mutant.VAD_GLOBAL && inp.vadGlobalBool)
            confirmOk = pok && level != "NONE" && !cutAmb && ratio >= 0.50
            if (!confirmOk) {
                partial = true
                if (cutAmb) st.ambiguousBridge = true
                if (level == "NONE") st.closureWithoutTimes = true
            }
        }
        if (confirmOk) {
            // SS3.2 no fechamento: cabeca divergente substituida NA MESMA posicao
            // (ancora UNIQUE com currStart == inicio da divergencia) eh revisao
            // resolvida; deslocamento (omissao) ou ausencia de ancora conta
            // unresolved, salvo evidencia de silencio cobrindo o span.
            if (st.pendingDiv.isNotEmpty()) {
                val pd = st.pendingDiv
                val pdNorms = pd.map { it.norm }
                val healedPrefixRaw = hCurr.size >= pdNorms.size && (0 until pdNorms.size).all { Contract.wordsAgree(hCurr[it].norm, pdNorms[it], simAgree) }
                // ASW1S SS2.2/SS2.3: cura so vale com span; token critico sem
                // contraparte/silencio nunca eh curado em silencio.
                val healedPrefix = healedPrefixRaw && (level == "NONE" || positionalSpanOk(pd, hCurr, 0, pd.size))
                val critBadPd = criticalUnresolved(pd, hCurr, evidence)
                if (healedPrefix) {
                    st.healedCount += 1
                } else {
                    val (past, panchor) = Contract.anchorStatus(pd, hCurr, similarity = simAgree)
                    val headEnd = if ((past == "UNIQUE" || past == "AMBIGUOUS") && panchor != null)
                        panchor.prevStart.coerceIn(0, pd.size) else pd.size
                    val head = pd.subList(0, headEnd)
                    val substitutionSurf = past == "UNIQUE" && panchor != null && panchor.currStart == panchor.prevStart && headEnd < pd.size
                    val substitution = substitutionSurf && critBadPd.isEmpty() && (level == "NONE" || positionalSpanOk(pd, hCurr, 0, headEnd))
                    var idxFirstMatch = -1
                    if (past != "UNIQUE" && past != "AMBIGUOUS") {
                        val limP = minOf(pd.size, hCurr.size)
                        for (ii in 0 until limP) if (Contract.wordsAgree(pd[ii].norm, hCurr[ii].norm, simAgree)) { idxFirstMatch = ii; break }
                    }
                    if (substitution) {
                        st.healedCount += head.size
                        st.revisedBySubstitution += head.size
                    } else if (idxFirstMatch > 0 && critBadPd.isEmpty() && (level == "NONE" || positionalSpanOk(pd, hCurr, 0, minOf(pd.size, hCurr.size)))) {
                        // cauda curta sem ancora longa: match na mesma posicao
                        // ancora as demais por indice (substituicao resolvida);
                        // so alem do fim de hCurr conta (salvo silencio).
                        st.healedCount += minOf(pd.size, hCurr.size)
                        st.revisedBySubstitution += idxFirstMatch
                        var unresP = 0; var discP = 0
                        val beyondResP = if (level == "NONE") emptySet()
                            else closureResolvedIdx(pd, pd.indices.filter { it >= hCurr.size }, raw, evidence, mutant)
                        for (ii in pd.indices) {
                            if (ii < hCurr.size) continue
                            val w = pd[ii]
                            when {
                                absSilenceDiscard(st, w, absAll, mutant, "closure") -> {}
                                Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample) -> discP++
                                ii in beyondResP -> { st.healedCount += 1; st.closureEdgeResolved += 1; st.revisedBySubstitution += 1 }
                                else -> { unresP++; st.unresolvedSpansLog.add(w.copy()) }
                            }
                        }
                        st.discardedWithEvidence += discP
                        st.unresolvedClosurePending += unresP
                        if (unresP > 0) { st.unresolvedDropped += unresP; partial = true }
                    } else if (!st.pendingOmissionSuspect && hCurr.isNotEmpty() && critBadPd.isEmpty() && (level == "NONE" || positionalSpanOk(pd, hCurr, 0, minOf(pd.size, hCurr.size)))) {
                        // Sem deslocamento de omissao na passada que gerou a
                        // divergencia: pd[i] tem contraparte posicional em
                        // hCurr[i] (mesmo audio apos a ponte). Alem do fim de
                        // hCurr conta como nao resolvido (salvo silencio).
                        st.healedCount += minOf(pd.size, hCurr.size)
                        st.revisedBySubstitution += minOf(pd.size, hCurr.size)
                        var unresP = 0; var discP = 0
                        val beyondResP2 = if (level == "NONE") emptySet()
                            else closureResolvedIdx(pd, pd.indices.filter { it >= hCurr.size }, raw, evidence, mutant)
                        for (ii in pd.indices) {
                            if (ii < hCurr.size) continue
                            val w = pd[ii]
                            when {
                                absSilenceDiscard(st, w, absAll, mutant, "closure") -> {}
                                Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample) -> discP++
                                ii in beyondResP2 -> { st.healedCount += 1; st.closureEdgeResolved += 1; st.revisedBySubstitution += 1 }
                                else -> { unresP++; st.unresolvedSpansLog.add(w.copy()) }
                            }
                        }
                        st.discardedWithEvidence += discP
                        st.unresolvedClosurePending += unresP
                        if (unresP > 0) { st.unresolvedDropped += unresP; partial = true }
                    } else {
                        // ASW1T SS2.1: ultimo recurso posicional por alinhamento/borda
                        // (nunca indice livre nem superficie sozinha); omissao suspeita
                        // da passada STREAMING veta, como nos ramos posicionais.
                        val resolvedHead = if (level == "NONE" || st.pendingOmissionSuspect) emptySet()
                            else closureResolvedIdx(pd, head.indices.toList(), raw, evidence, mutant)
                        var unresP = 0; var discP = 0
                        for ((ii, w) in head.withIndex()) {
                            when {
                                ii in resolvedHead -> { st.healedCount += 1; st.closureEdgeResolved += 1; st.revisedBySubstitution += 1 }
                                absSilenceDiscard(st, w, absAll, mutant, "closure") -> {}
                                Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample) -> discP++
                                else -> { unresP++; st.unresolvedSpansLog.add(w.copy()) }
                            }
                        }
                        if (unresP > 0 && (substitutionSurf || idxFirstMatch > 0 || !st.pendingOmissionSuspect)) st.positionalSpanRejected += 1
                        for (w in critBadPd) st.criticalSuspects.add(CriticalSuspect(w.norm, w.surface, w.approxStartSample, w.approxEndSample, reason.name))
                        st.discardedWithEvidence += discP
                        st.unresolvedClosurePending += unresP
                        if (unresP > 0) { st.unresolvedDropped += unresP; partial = true }
                    }
                }
                pendingNew = emptyList()
            }
            if (prevTailWords.isNotEmpty()) {
                val pt = prevTailWords
                val l2 = Contract.lcpLen(pt, hCurr, similarity = simAgree)
                if (l2 < pt.size) {
                    val (ast, anch) = Contract.anchorStatus(pt, hCurr, similarity = simAgree)
                    val dend = if ((ast == "UNIQUE" || ast == "AMBIGUOUS") && anch != null && l2 < anch.prevStart) anch.prevStart else pt.size
                    val droppedPt = if (dend > l2) pt.subList(l2, dend) else emptyList()
                    if (droppedPt.isNotEmpty()) {
                        val critBadPt = criticalUnresolved(droppedPt, hCurr, evidence)
                        val substitutionSurf = ast == "UNIQUE" && anch != null && anch.currStart == anch.prevStart
                        val substitution = substitutionSurf && critBadPt.isEmpty() && (level == "NONE" || positionalSpanOk(pt, hCurr, l2, l2 + droppedPt.size))
                        var idxFirstTail = -1
                        if (ast == "NONE") {
                            val limT = minOf(pt.size, hCurr.size)
                            for (ii in l2 until limT) if (Contract.wordsAgree(pt[ii].norm, hCurr[ii].norm, simAgree)) { idxFirstTail = ii; break }
                        }
                        if (substitution) {
                            st.healedCount += droppedPt.size
                            st.revisedBySubstitution += droppedPt.size
                        } else if (idxFirstTail > l2 && critBadPt.isEmpty() && (level == "NONE" || positionalSpanOk(pt, hCurr, l2, minOf(pt.size, hCurr.size)))) {
                            st.healedCount += droppedPt.size
                            st.revisedBySubstitution += idxFirstTail - l2
                            var unresT = 0; var discT = 0
                            val beyondResT = if (level == "NONE") emptySet()
                                else closureResolvedIdx(pt, droppedPt.indices.map { l2 + it }.filter { it >= hCurr.size }, raw, evidence, mutant)
                            for (ii in droppedPt.indices) {
                                val w = droppedPt[ii]
                                if (l2 + ii < hCurr.size) continue
                                when {
                                    absSilenceDiscard(st, w, absAll, mutant, "closure") -> {}
                                    Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample) -> discT++
                                    (l2 + ii) in beyondResT -> { st.healedCount += 1; st.closureEdgeResolved += 1; st.revisedBySubstitution += 1 }
                                    else -> { unresT++; st.unresolvedSpansLog.add(w.copy()) }
                                }
                            }
                            st.discardedWithEvidence += discT
                            st.unresolvedClosureTail += unresT
                            if (unresT > 0) { st.unresolvedDropped += unresT; partial = true }
                        } else {
                            val resolvedTail = if (level == "NONE") emptySet()
                                else closureResolvedIdx(pt, droppedPt.indices.map { l2 + it }, raw, evidence, mutant)
                            var unresT = 0; var discT = 0
                            for ((ii, w) in droppedPt.withIndex()) {
                                when {
                                    (l2 + ii) in resolvedTail -> { st.healedCount += 1; st.closureEdgeResolved += 1; st.revisedBySubstitution += 1 }
                                    absSilenceDiscard(st, w, absAll, mutant, "closure") -> {}
                                    Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample) -> discT++
                                    else -> { unresT++; st.unresolvedSpansLog.add(w.copy()) }
                                }
                            }
                            if (unresT > 0 && (substitutionSurf || idxFirstTail > l2)) st.positionalSpanRejected += 1
                            for (w in critBadPt) st.criticalSuspects.add(CriticalSuspect(w.norm, w.surface, w.approxStartSample, w.approxEndSample, reason.name))
                            st.discardedWithEvidence += discT
                            st.unresolvedClosureTail += unresT
                            if (unresT > 0) { st.unresolvedDropped += unresT; partial = true }
                        }
                    }
                }
            }
            // ASW1W SS2.2: o passe de fechamento tambem aplica a guarda de loop -- as
            // repeticoes degeneradas nao sao commitadas; viram unresolved honesto
            // (loop retido/contado), nunca confirmacao retroativa nem despejo silencioso.
            val lpF0 = Contract.loopRegion(hCurr)
            if (lpF0 != null && mutant != Mutant.LOOP_SAVES_REPEAT) {
                // onset = primeira ocorrencia do padrao (loopPatternSpan); loopRegion
                // aponta a 3a ocorrencia e commitaria repeticoes antes da deteccao.
                val patF = Contract.loopPatternSpan(hCurr)
                val lpF = if (patF == null) lpF0 else hCurr.indexOfFirst { u ->
                    Contract.overlapLen(patF.first, patF.second, u.approxStartSample, u.approxEndSample) > 0
                }.coerceAtLeast(0)
                val rStart = hCurr[lpF].approxStartSample
                val rEnd = hCurr[minOf(lpF + 3, hCurr.size - 1)].approxEndSample
                if (st.loopRegions.none { it.first == rStart && it.second == rEnd }) st.loopRegions.add(rStart to rEnd)
                st.loopSuspect = true
                var unresL = 0
                for (w in hCurr.drop(lpF)) { st.unresolvedSpansLog.add(w.copy()); unresL++ }
                st.unresolvedDropped += unresL
                st.unresolvedLoopHeld += unresL
                loopHeldFinal = true
                partial = true
                k = lpF
            } else {
                k = hCurr.size
            }
        } else {
            pendingNew = st.pendingDiv
        }
    } else {
        // ASW1S SS2.3: token critico (negacao/numero) visto antes que some com
        // o audio ainda na janela so eh confirmado alem do span apos acordo
        // reforçado (CRITICAL_PASSES) ou silencio cobrindo o span; registro em
        // criticalSuspects quando confirmado sem o token (nunca em silencio).
        if (mutant != Mutant.CRITICAL_SILENT_OMIT) {
            val expW = st.criticalWatches.filter { it.endSample <= ws }
            for (w in expW) {
                st.criticalSuspects.add(CriticalSuspect(w.norm, w.surface, w.startSample, w.endSample, "EXIT"))
                st.criticalWatches.remove(w)
            }
            val srcCrit = (st.pendingDiv + prevTailWords)
                .distinctBy { Triple(it.norm, it.approxStartSample, it.approxEndSample) }
                .filter { Contract.isCriticalNorm(it.norm) && it.approxEndSample > ws && !it.atWindowEdge }
                .sortedBy { it.approxStartSample }
            val poolNow = st.committedInWindow + st.forcedInWindow
            fun evalWatch(watch: CriticalWatch) {
                val present = Contract.tokenPresent(hCurr, watch.norm, watch.startSample, watch.endSample)
                if (present || Contract.tokenPresent(poolNow, watch.norm, watch.startSample, watch.endSample)) {
                    st.criticalWatches.remove(watch)
                } else if (Contract.silenceCovers(evidence, watch.startSample, watch.endSample)) {
                    st.criticalSuspects.add(CriticalSuspect(watch.norm, watch.surface, watch.startSample, watch.endSample, "SILENCE"))
                    st.criticalWatches.remove(watch)
                } else {
                    watch.passesWithout += 1
                }
            }
            // watches existentes reavaliados mesmo se a palavra saiu do provisorio
            for (watch in st.criticalWatches.toList()) evalWatch(watch)
            for (w in srcCrit) {
                if (st.criticalWatches.any { it.norm == w.norm && it.startSample == w.approxStartSample }) continue
                if (st.criticalSuspects.any { it.norm == w.norm && it.startSample == w.approxStartSample }) continue
                if (w.approxEndSample > we - 500L * 16L) continue
                if (Contract.tokenPresent(poolNow, w.norm, w.approxStartSample, w.approxEndSample)) continue
                val present = Contract.tokenPresent(hCurr, w.norm, w.approxStartSample, w.approxEndSample)
                if (present) continue
                if (Contract.silenceCovers(evidence, w.approxStartSample, w.approxEndSample)) {
                    st.criticalSuspects.add(CriticalSuspect(w.norm, w.surface, w.approxStartSample, w.approxEndSample, "SILENCE"))
                } else {
                    st.criticalWatches.add(CriticalWatch(w.norm, w.surface, w.approxStartSample, w.approxEndSample, 1))
                }
            }
        }
        // STREAMING -- ASW1R SS3.1: acordo local entre as duas ultimas hipoteses
        // apos a ponte (hCurr x prevTail da passada imediatamente anterior).
        // pendingDiv NAO eh mais prefixo obrigatorio de casamento: vira apenas
        // o registro contabil limitado da cabeca divergente de prevTail.
        val pt = prevTailWords
        val l = Contract.lcpLen(pt, hCurr, similarity = simAgree)
        val (astatusRaw, anchor) = Contract.anchorStatus(pt, hCurr, similarity = simAgree)
        var astatus = astatusRaw
        if (mutant == Mutant.ANCHOR_AMBIGUOUS_PICK && astatus == "AMBIGUOUS") astatus = "UNIQUE"
        val divEnd = if ((astatusRaw == "UNIQUE" || astatusRaw == "AMBIGUOUS") && anchor != null && l < anchor.prevStart)
            anchor.prevStart else pt.size
        val divergent: List<Word> = if (l <= divEnd) pt.subList(l, divEnd) else emptyList()
        var discardOk = false
        if (divergent.isNotEmpty() && astatus == "UNIQUE" && anchor != null) {
            val (a, b) = span(divergent)
            discardOk = when {
                mutant == Mutant.ANCHOR_NO_EVIDENCE -> true
                mutant == Mutant.VAD_GLOBAL && inp.vadGlobalBool -> true
                else -> Contract.silenceCovers(evidence, a, b)
            }
        }
        val healedOld = st.pendingDiv.isNotEmpty() && hCurr.size >= st.pendingDiv.size &&
            (0 until st.pendingDiv.size).all { Contract.wordsAgree(hCurr[it].norm, st.pendingDiv[it].norm, simAgree) }
        var viaDiscard = false
        if (l > 0) {
            k = minOf(l, maxOf(0, hCurr.size - 1))
            pendingNew = divergent
            if (st.pendingDiv.isNotEmpty()) st.healedCount += 1
        } else if (astatus == "UNIQUE" && discardOk && anchor != null) {
            viaDiscard = true
            k = minOf(anchor.currEnd, maxOf(0, hCurr.size - 1))
            st.discardedWithEvidence += divergent.size
            pendingNew = emptyList()
        } else {
            k = 0
            pendingNew = divergent
        }
        if (mutant == Mutant.CONFIRMS_WITHOUT_AGREEMENT) {
            k = maxOf(0, hCurr.size - 1)
        } else if (mutant == Mutant.CONFIRMS_LAST_WORD && l > 0) {
            k = l
        }
        if (mutant == Mutant.PRETAIL_REPLACE) { pendingNew = emptyList(); st.criticalWatches.clear() }
        // ASW1R: divergencia com deslocamento (currStart < prevStart da ancora)
        // eh omissao suspeita; substituicao/insercao nao eh. Registrado na
        // passada para o fechamento nao confundir os dois casos.
        st.pendingOmissionSuspect = pendingNew.isNotEmpty() && divergent.isNotEmpty() &&
            anchor != null && (astatusRaw == "UNIQUE" || astatusRaw == "AMBIGUOUS") &&
            anchor.currStart < anchor.prevStart
        // ASW6A §4.2 — variante de diagnóstico: a trava só bloqueia palavras
        // cujo span se sobrepõe ao das forçadas (nunca fala nova posterior).
        // Default (NONE) continua bloqueando todo k, como antes.
        val forcedBlocked = st.forcedInWindow.isNotEmpty() && !(healedOld || discardOk) &&
            (mutant != Mutant.ASW6A_FORCED_SPAN_ONLY ||
                hCurr.take(k).any { w ->
                    st.forcedInWindow.any { f ->
                        Contract.overlapLen(w.approxStartSample, w.approxEndSample, f.approxStartSample, f.approxEndSample) > 0L
                    }
                })
        if (forcedBlocked) {
            if (k > 0) { st.posteriorBlocked += 1; st.diagForcedBlocked += 1 }
            k = 0
        }
        val lp = Contract.loopRegion(hCurr)
        if (lp != null) {
            // ASW1V SS2.1: registra a regiao do loop (span) p/ proporcionalidade no terminal.
            val rStart = hCurr[lp].approxStartSample
            val rEnd = hCurr[minOf(lp + 3, hCurr.size - 1)].approxEndSample
            if (st.loopRegions.none { it.first == rStart && it.second == rEnd }) st.loopRegions.add(rStart to rEnd)
        }
        if (lp != null && k > lp) {
            k = lp
            st.loopSuspect = true
            st.diagLoopBlocked += 1
        } else if (lp != null) {
            st.loopSuspect = true
            if (k == 0) st.diagLoopBlocked += 1
        }
        if (mutant == Mutant.CONFIRMS_LAST_WORD && l > 0 && lp == null) {
            k = hCurr.size
        }
        // ASW1S SS2.3 (cap): confirmar alem do span do token critico vigiado
        // exige acordo reforçado; caminho de descarte com evidencia (viaDiscard)
        // ja resolveu pelo silencio. Mutante CRITICAL_SILENT_OMIT pula a politica.
        if (mutant != Mutant.CRITICAL_SILENT_OMIT && !viaDiscard) {
            val watch = st.criticalWatches.filter { it.passesWithout > 0 }.minByOrNull { it.startSample }
            if (watch != null) {
                val firstBeyond = hCurr.indexOfFirst { it.approxStartSample >= watch.startSample - 400L * 16L }
                val capK = if (firstBeyond < 0) hCurr.size else firstBeyond
                if (watch.passesWithout >= Contract.CRITICAL_PASSES) {
                    if (k > capK) {
                        st.criticalSuspects.add(CriticalSuspect(watch.norm, watch.surface, watch.startSample, watch.endSample, "AGREEMENT_3X"))
                        st.criticalWatches.remove(watch)
                    }
                } else if (k > capK) {
                    k = capK
                }
            }
        }
        if (k > 0) st.stall = 0
        else if (pt.isNotEmpty() && hCurr.isNotEmpty()) st.stall += 1
    }

    // 5 aplicar (committed so recebe confirmado; forcado vai p/ buffer proprio no teto)
    // ASW1T SS2.3: palavra do delta variante de faixa ja contabilizada
    // (committed/forced anteriores ou do proprio lote) nao commita de novo.
    val deltaAll = hCurr.take(k)
    // ASW6B §1.1(b) — o dedupe contra committed/forced também vale no nível
    // efetivo NONE: a FINAL_STOP sem segmentos não pode anexar a COMMITTED uma
    // palavra que já está em forced no mesmo span.
    val dedupeOn = !(mutant == Mutant.COMMIT_NO_DEDUPE || mutant == Mutant.BRIDGE_SURFACE_ONLY)
    val histD = st.committed + st.forced
    val addedNow = mutableListOf<Word>()
    val accDelta = mutableListOf<Word>()
    var kNew = 0
    var guardStopped = false
    for ((idx, w) in deltaAll.withIndex()) {
        // ASW5C SS2.1: reemissao do prefixo ja confirmada e com span antes do
        // fim confirmado nao e anexada; o tempo/confirmacao para as guardas
        // continua no hCurr/raw (sem reescrever COMMITTED).
        if ((hOff + idx) in finalPrefixReemitIdx) {
            st.finalPrefixReemitDropped += 1
            st.finalPrefixReemitDroppedWords.add(raw[hOff + idx].surface)
            kNew = idx + 1
            continue
        }
        if (dedupeOn && (histD + addedNow).any { Contract.spanOverlapBothHalf(w, it) && Contract.isVariantOf(w.norm, it.norm) }) {
            st.dupCommitDropped += 1
            kNew = idx + 1
            continue
        }
        // ASW1ZB SS2.4: duplicacao no mesmo audio (tolerancia de span pre-registrada),
        // com contexto imediato para nao derrubar repeticao falada legitima.
        val prevCtx = deltaAll.getOrNull(idx - 1) ?: st.committed.lastOrNull()
        val nextCtx = deltaAll.getOrNull(idx + 1)
        if (dedupeOn && spanDuplicateInContext(st, w, addedNow, mutant, prevCtx, nextCtx)) {
            st.dupSpanDropped += 1
            if (st.dupSpanDroppedWords.size < 200) st.dupSpanDroppedWords.add(w.surface)
            kNew = idx + 1
            continue
        }
        // ASW1Z SS3.1/3.2: guarda de repeticao e barreira de silencio ANTES de qualquer append.
        when (admitWord(st, w, accDelta, inp.evidenceAbs, mutant)) {
            "S" -> kNew = idx + 1
            "L" -> { guardStopped = true; break }
            else -> { accDelta.add(w); addedNow.add(w); kNew = idx + 1 }
        }
    }
    if (guardStopped || kNew > 0) k = kNew
    var delta: List<Word> = accDelta
    if (mutant == Mutant.COMMITTED_REWRITE && st.committed.isNotEmpty() && hCurr.isNotEmpty()) {
        st.committed[0] = hCurr[0].copy()
    }
    for (w in delta) st.committed.add(w.copy())
    for (w in delta) st.committedInWindow.add(w.copy())
    val rest = hCurr.drop(k)
    if (reason == Reason.STREAMING) {
        st.pendingDiv = pendingNew
        st.prevTail = rest
    } else {
        if (k > 0 || loopHeldFinal) {
            st.pendingDiv = emptyList(); st.prevTail = emptyList()
        } else {
            st.pendingDiv = pendingNew
            st.prevTail = hCurr
        }
    }

    // fronteira provada por token do motor da ultima palavra confirmada (SS3.4)
    val lastTokStartAbs: Long? = if (wordTimesOk && delta.isNotEmpty()) {
        val idx = (hOff + k - 1).coerceIn(0, wt.size - 1)
        (ws + (wt[idx].t0Ms * 16).toLong()).coerceIn(ws, we)
    } else null
    val tailWt: List<SegmentTime> = if (wordTimesOk) {
        val from = (hOff + k).coerceIn(0, wt.size)
        wt.subList(from, wt.size)
    } else emptyList()

    // 6 trim seguro (nao no fechamento final; hard-trim na pausa confirmada)
    if (reason == Reason.VAD_PAUSE && k > 0) {
        trim = maxOf(ws, we - Contract.PRE_ROLL_MS * 16L)
        st.committedInWindow.clear(); st.forcedInWindow.clear()
        st.ws = trim ?: ws
    } else if (reason == Reason.STREAMING) {
        if (mutant == Mutant.TRIM_INTERP) {
            val pool = st.committedInWindow
            if (pool.isNotEmpty() && windowMs >= Contract.SOFT_TRIM_TRIGGER_MS) {
                val cand = pool.last().approxEndSample - 1500L * 16L
                if (cand > ws + 2000L * 16L) trim = cand
            }
        } else {
            trim = trimCandidate(st, inp, level, segments, lastTokStartAbs)
        }
        if (trim != null) applyTrim(st, trim)
        if (trim != null && (we - trim) < Contract.HARD_WINDOW_CEILING_MS * 16L) {
            st.ceilingDeferEpisode = 0; st.ceilingBlocked = false
        }
    }
    // ASW1U SS2.3: episodio de adiamento encerra com progresso abaixo do teto duro
    if (reason == Reason.STREAMING && windowMs < Contract.HARD_WINDOW_CEILING_MS && k > 0) {
        st.ceilingDeferEpisode = 0; st.ceilingBlocked = false
    }

    // 7 teto 16s (todos os caminhos STREAMING; fechamento nao separa)
    if (reason == Reason.STREAMING && windowMs >= Contract.HARD_WINDOW_CEILING_MS) {
        val effWindow = if (trim == null) windowMs else (we - trim) / 16.0
        if (effWindow >= Contract.HARD_WINDOW_CEILING_MS || trim == null) {
            val sep = ceilingAction(st, inp, st.prevTail, level, segments, tailWt)
            if (sep.action == "separated") {
                val ca = applyCeilingSeparation(st, sep, st.prevTail, mutant, inp.evidenceAbs)
                st.prevTail = ca.remaining
                // ASW1V SS2.4: salvas por repeticao confirmam (delta), nao despejam.
                deltaForced = ca.dumped.map { it.surface }
                if (ca.saved.isNotEmpty()) delta = delta + ca.saved
                partial = ca.dumped.isNotEmpty() || partial
                if (ca.withheld.isNotEmpty()) {
                    // ASW1W SS2.2/2.3: loop/presenca-sem-token RETIDOS no teto. Se a
                    // superficie ainda e reemitida no raw atual, adia mais (limite
                    // estendido pre-registrado); senao sai CONTADA como unresolved --
                    // nunca commitada e nunca despejada em forced[].
                    val presentRaw = ca.withheld.any { cw -> Contract.tokenPresent(raw, cw.norm, cw.approxStartSample, cw.approxEndSample) }
                    val deferMaxW = if (ca.withheld.any { presenceWithoutToken(st, it) }) Contract.CEILING_DEFER_PRESENCE_MAX else Contract.CEILING_DEFER_MAX
                    if (presentRaw && level != "NONE" && st.ceilingDeferEpisode < deferMaxW) {
                        st.ceilingDeferred += 1
                        st.ceilingDeferEpisode += 1
                        st.presenceDeferred += 1
                        deferredPass = true
                    } else {
                        val forcedNow = ArrayList<Word>()
                        for (w in ca.withheld) {
                            if (isAsw5lB1(mutant) && !inLoopRegion(st, w) && presenceWithoutToken(st, w)) {
                                // ASW5L §3 B1 — presenca sem token no teto vai para forced
                                // (preservada, em ordem, nunca confirmada).
                                forcedNow.add(w); st.presenceForced += 1
                                continue
                            }
                            st.unresolvedDropped += 1; st.unresolvedSpansLog.add(w.copy())
                            if (loopHeldAtCeiling(st, w, mutant)) st.unresolvedLoopHeld += 1
                            else if (presenceWithoutToken(st, w)) st.unresolvedPresenceHeld += 1
                            else st.unresolvedWithheldCeiling += 1
                        }
                        if (forcedNow.isNotEmpty()) {
                            for (w in forcedNow) { st.forced.add(w.copy()); st.forcedInWindow.add(w.copy()) }
                            st.everForced = true; st.forcedEvents += 1
                        }
                        val keys = ca.withheld.map { Triple(it.norm, it.approxStartSample, it.approxEndSample) }.toSet()
                        st.prevTail = st.prevTail.filter { Triple(it.norm, it.approxStartSample, it.approxEndSample) !in keys }
                    }
                    partial = true
                } else if (sep.trim != null && (trim == null || sep.trim > trim)) {
                    trim = sep.trim
                    applyTrim(st, trim)
                }
            } else if (sep.action == "blocked") {
                // ASW1U SS2.3 (D2): nenhuma palavra elegivel no teto com provisorio
                // presente adia (ate o limite) em vez de deixar sair como unresolved.
                if (level != "NONE" && st.prevTail.isNotEmpty() && st.ceilingDeferEpisode < Contract.CEILING_DEFER_MAX) {
                    st.ceilingDeferred += 1
                    st.ceilingDeferEpisode += 1
                    deferredPass = true
                }
                partial = true
            }
        }
    }

    st.published.add(st.committedText())
    return PassResult(
        dropped = false, kCommit = k, delta = delta.map { it.surface },
        deltaForced = deltaForced, forced = deltaForced.isNotEmpty(),
        partial = partial || st.everForced, trim = trim,
        committedText = st.committedText(), forcedText = st.forcedText(),
        provisionalText = st.provisionalText(),
        pendingDiv = st.pendingDiv.map { it.surface },
        stall = st.stall, level = level, ratio = ratio, cutAmbiguous = cutAmb,
        nonSpeechFiltered = filteredNow, bridgePoolSize = p.size, bridgeCut = cut,
        deferred = deferredPass, committedPrefixCut = finalCommittedPrefixCut,
    )
}
// ASW1V SS2.1: residuo atribuivel ao loop por regiao registrada:
// (a) duplicacao do padrao de loop presente no texto final (committed+forced) na regiao;
// (b) palavra nao resolvida (log + provisorias correntes) cuja faixa coincide com a regiao.
fun loopRegionResidual(st: StreamState, region: Pair<Long, Long>, extraProv: List<Word>): Boolean {
    val pat = Contract.loopPatternSpan(st.committed + st.forced)
    if (pat != null && Contract.overlapLen(region.first, region.second, pat.first, pat.second) > 0) return true
    val unres = st.unresolvedSpansLog + extraProv
    return unres.any { Contract.overlapLen(region.first, region.second, it.approxStartSample, it.approxEndSample) > 0 }
}

fun loopResidualNow(st: StreamState, extraProv: List<Word> = emptyList()): Boolean {
    if (st.loopRegions.isEmpty()) return false
    if (st.finalized) return st.loopLatchedFinal
    return st.loopRegions.any { loopRegionResidual(st, it, extraProv) }
}

fun decideTerminal(st: StreamState, lost: Long? = null, pendingSpool: Long = 0): String {
    if (st.cancelled) return "CANCELLED"
    val lostV = lost ?: st.lostSamples
    if (lostV > 0) return "ERROR"
    if (pendingSpool > 0) return "ERROR"
    // ASW1R: sem fala alguma (nada confirmado/forcado/nao-resolvido), o
    // terminal honesto eh NO_SPEECH mesmo que passes vazios tenham latchado
    // o teto (nao havia fala a proteger). Com fala, os latches mandam.
    if (st.committed.isEmpty() && st.forced.isEmpty() && st.unresolvedDropped == 0 && st.pendingDiv.isEmpty()) return "NO_SPEECH"
    // ASW1U SS2.4: ponte ambigua so latcha com residuo nao resolvido no fechamento;
    // suspeita curada (fechamento resolveu sem unresolved) eh telemetria.
    val bridgeResidual = st.ambiguousBridge && (st.unresolvedDropped > 0 || st.pendingDiv.isNotEmpty())
    // ASW1V SS2.1: loopSuspect sem residuo atribuivel eh telemetria (loopHealed), nao latch.
    val loopResidual = loopResidualNow(st, st.pendingDiv + st.prevTail)
    if (st.everForced || st.unresolvedDropped > 0 || st.closureWithoutTimes ||
        bridgeResidual || st.ceilingBlocked || st.pendingDiv.isNotEmpty() || loopResidual ||
        st.criticalSuspects.any { it.via == "AGREEMENT_3X" || it.via == "FINAL_STOP" || it.via == "VAD_PAUSE" }
    ) return "PARTIAL"
    return "SUCCESS"
}

fun finalize(st: StreamState, lost: Long? = null, pendingSpool: Long = 0): String {
    if (st.finalized) return st.terminal ?: "ERROR"
    val seenF = mutableSetOf<Triple<String, Long, Long>>()
    var unres = 0
    for (w in st.pendingDiv + st.prevTail) {
        if (!seenF.add(Triple(w.norm, w.approxStartSample, w.approxEndSample))) continue
        // ASW1ZB SS3.1: o residuo do fechamento tambem consulta a evidencia absoluta.
        if (absSilenceDiscard(st, w, st.absEvidenceHistory, Mutant.NONE, "closure")) continue
        unres++
        if (!st.cancelled) st.unresolvedSpansLog.add(w.copy())
    }
    if (unres > 0 && !st.cancelled) { st.unresolvedDropped += unres; st.unresolvedFinalizeCount += unres }
    st.pendingDiv = emptyList(); st.prevTail = emptyList()
    // ASW1U SS2.4: suspeito critico curado por token commitado/forcado posterior
    // (mesmo valor, span compativel com tolerancia da vigia) vira telemetria;
    // o que resta sem evidencia eh residuo e segue latchando em decideTerminal.
    if (!st.cancelled && st.criticalSuspects.isNotEmpty()) {
        val poolAll = st.committed + st.forced
        val healedNow = st.criticalSuspects.filter { s -> Contract.tokenPresent(poolAll, s.norm, s.startSample, s.endSample) }
        healedNow.forEach { st.healedCriticalSuspects.add(it); st.criticalSuspects.remove(it) }
        // ASW1V SS2.2: cura por contagem -- mesmo valor (numerico ou norma de negacao) com
        // contagem final em committed+forced >= avistamentos (suspeitos do grupo) e nenhum
        // outro suspeito pendente no mesmo span -> COUNT_VALUE (espurio curado).
        fun valueKey(n: String): String = Contract.numValue(n)?.let { "n$it" } ?: "s$n"
        val latchVias = setOf("AGREEMENT_3X", "FINAL_STOP", "VAD_PAUSE")
        val groups = st.criticalSuspects.filter { it.via in latchVias }.groupBy { valueKey(it.norm) }
        for ((key, grp) in groups) {
            val finalCount = poolAll.count { valueKey(it.norm) == key }
            val otherSameSpan = st.criticalSuspects.any { s ->
                s !in grp && grp.any { g -> Contract.overlapLen(s.startSample, s.endSample, g.startSample, g.endSample) > 0 }
            }
            if (finalCount >= grp.size && !otherSameSpan) {
                for (s in grp) {
                    st.healedCriticalSuspects.add(s.copy(via = "COUNT_VALUE"))
                    st.criticalSuspects.remove(s)
                    st.countHealedSuspects += 1
                }
            }
        }
    }
    // ASW1V SS2.1: loop proporcional -- residuo por regiao decide latch; sem residuo, telemetria.
    if (!st.cancelled) {
        var latched = false
        var healedRegions = 0
        for (region in st.loopRegions) {
            if (loopRegionResidual(st, region, emptyList())) latched = true else healedRegions += 1
        }
        st.loopLatchedFinal = latched
        st.loopHealedCount = healedRegions
    }
    if (st.ambiguousBridge && st.unresolvedDropped == 0) st.bridgeSuspectHealed = st.bridgeSuspect
    st.finalized = true
    st.terminal = decideTerminal(st, lost, pendingSpool)
    st.terminalCount += 1
    return st.terminal ?: "ERROR"
}

fun cancel(st: StreamState): String {
    if (st.finalized) return st.terminal ?: "ERROR"
    st.cancelled = true
    st.finalized = true
    st.pendingDiv = emptyList(); st.prevTail = emptyList()
    st.terminal = "CANCELLED"
    st.terminalCount += 1
    return "CANCELLED"
}

data class ReuseDecision(
    val allowed: Boolean, val deny: List<String>, val residualSamples: Long,
    val coverageStart: Long, val coverageEnd: Long, val padSamples: Long,
)

fun reuseInflightDecision(
    finalEnd: Long, inflightDecodeEnd: Long, inflightGeneration: Int,
    currentGeneration: Int, analysedStart: Long, windowStart: Long,
    decodeHadPad: Boolean, trailingSilenceOk: Boolean = false,
): ReuseDecision {
    val deny = mutableListOf<String>()
    val residual = finalEnd - inflightDecodeEnd
    if (residual != 0L) deny.add("RESIDUAL_NAO_ZERO:$residual")
    if (inflightGeneration != currentGeneration) deny.add("GERACAO_DIVERGENTE")
    if (analysedStart != windowStart) deny.add("COBERTURA_INCOMPLETA_INICIO")
    if (!(decodeHadPad || trailingSilenceOk)) deny.add("SEM_EQUIVALENCIA_FECHAMENTO")
    return ReuseDecision(
        allowed = deny.isEmpty(), deny = deny, residualSamples = residual,
        coverageStart = analysedStart, coverageEnd = inflightDecodeEnd,
        padSamples = if (decodeHadPad) Contract.STOP_TAIL_PAD_MS * 16L else 0L,
    )
}

/** Regra original (<=250 ms promove em voo): apenas para contraste/mutante M-reuse-250ms. */
fun legacyReuse250Allowed(residualSamples: Long): Boolean = residualSamples <= 250L * 16L

data class ExportRecord(
    val committedText: String, val unconfirmedForcedText: String, val provisionalText: String,
    val terminal: String, val integral: Boolean, val unconfirmedForcedSegments: Int,
    val unresolvedDropped: Int, val discardedWithEvidence: Int,
    val criticalOmissionSuspects: List<CriticalSuspect> = emptyList(),
)

fun exportRecord(st: StreamState, terminal: String): ExportRecord = ExportRecord(
    committedText = st.committedText(),
    unconfirmedForcedText = st.forcedText(),
    provisionalText = st.provisionalText(),
    terminal = terminal,
    integral = terminal == "SUCCESS",
    unconfirmedForcedSegments = st.forcedEvents,
    unresolvedDropped = st.unresolvedDropped,
    discardedWithEvidence = st.discardedWithEvidence,
    criticalOmissionSuspects = st.criticalSuspects.toList(),
)

// ---------- verificador independente (oraculo) ----------
data class VerifyRecord(
    val committedIds: List<Int> = emptyList(),
    val forcedIds: List<Int> = emptyList(),
    val committedSurfaces: List<String> = emptyList(),
    val forcedSurfaces: List<String> = emptyList(),
    val published: List<String> = emptyList(),
    val terminal: String = "",
    val terminalCount: Int = 1,
    val coverage: List<Pair<Long, Long>> = emptyList(),
    val capturedStart: Long = 0,
    val capturedEnd: Long = 0,
    val oracleIds: List<Int> = emptyList(),
    val oracleSurfaces: List<String> = emptyList(),
    val everForced: Boolean = false,
    val unresolvedDropped: Int = 0,
    val lost: Long = 0,
    val pendingSpool: Long = 0,
    val exportCommittedText: String? = null,
    val committedWordsSpan: List<Word> = emptyList(),
    val forcedWordsSpan: List<Word> = emptyList(),
)

data class VerifyResult(val ok: Boolean, val classification: String, val reasons: List<String>, val gapMs: Double, val droppedIds: List<Int>)

fun verifyRun(rec: VerifyRecord): VerifyResult {
    val reasons = mutableListOf<String>()
    val pubs = rec.published
    for (i in 1 until pubs.size) {
        val a = pubs[i - 1]; val b = pubs[i]
        if (a.isNotEmpty() && !(b == a || b.startsWith("$a "))) { reasons.add("PREFIXO_REESCRITO"); break }
    }
    if (rec.exportCommittedText != null && rec.exportCommittedText != rec.committedSurfaces.joinToString(" ")) {
        if ("PREFIXO_REESCRITO" !in reasons) reasons.add("PREFIXO_REESCRITO")
    }
    val cids = rec.committedIds; val fids = rec.forcedIds; val oracle = rec.oracleIds
    if ((fids.toSet() intersect cids.toSet()).isNotEmpty()) reasons.add("PROMOCAO_MASCARADA")
    val oset = oracle.toSet()
    if (cids.any { it !in oset }) reasons.add("INSERCAO_PREFIXO")
    if (cids.size != cids.toSet().size) reasons.add("DUPLICACAO_LOOP")
    if (cids != cids.sorted()) {
        val desc = (1 until cids.size).count { cids[it] < cids[it - 1] }
        val restSorted = cids.filter { it in oset }
        var oneDisplaced = false
        if (restSorted.size >= 2) {
            val srt = restSorted.sorted()
            val diffs = srt.indices.count { restSorted[it] != srt[it] }
            oneDisplaced = diffs <= 2
        }
        if (desc >= 2 || !oneDisplaced) reasons.add("ORDEM_INVERTIDA") else reasons.add("RELOCACAO")
    }
    val cov = rec.coverage.sortedBy { it.first }
    var cur = rec.capturedStart
    val gaps = mutableListOf<Pair<Long, Long>>()
    for ((a, b) in cov) {
        if (a > cur) gaps.add(cur to a)
        cur = maxOf(cur, b)
    }
    if (cur < rec.capturedEnd) gaps.add(cur to rec.capturedEnd)
    val gapMs = gaps.sumOf { it.second - it.first } / 16.0
    if (gaps.isNotEmpty() && rec.capturedEnd > rec.capturedStart) reasons.add("JANELA_AUSENTE")
    run {
        fun dupSpan(a: List<Word>, b: List<Word>, same: Boolean): Boolean {
            for (i in a.indices) {
                val js = if (same) (i + 1 until b.size) else b.indices
                for (j in js) {
                    val x = a[i]; val y = b[j]
                    if (Contract.spanOverlapBothHalf(x, y) && Contract.isVariantOf(x.norm, y.norm)) return true
                }
            }
            return false
        }
        if ((rec.committedWordsSpan.isNotEmpty() && dupSpan(rec.committedWordsSpan, rec.committedWordsSpan, true)) ||
            (rec.committedWordsSpan.isNotEmpty() && rec.forcedWordsSpan.isNotEmpty() && dupSpan(rec.committedWordsSpan, rec.forcedWordsSpan, false))
        ) reasons.add("DUPLICACAO_SPAN")
    }
    val oc = rec.oracleSurfaces.groupingBy { it }.eachCount()
    val cc = rec.committedSurfaces.groupingBy { it }.eachCount()
    val loop = cc.keys.any { s -> (cc[s] ?: 0) > (oc[s] ?: 0) && (oc[s] ?: 0) > 0 }
    if (loop && "DUPLICACAO_LOOP" !in reasons && "INSERCAO_PREFIXO" !in reasons) {
        if (cc.keys.any { s -> (cc[s] ?: 0) > (oc[s] ?: 0) }) reasons.add("DUPLICACAO_LOOP")
    }
    val terminal = rec.terminal
    val droppedIds = oracle.filter { it !in cids.toSet() && it !in fids.toSet() }
    if (terminal == "SUCCESS") {
        if (rec.everForced || rec.unresolvedDropped > 0 || rec.lost > 0 || rec.pendingSpool > 0 ||
            droppedIds.isNotEmpty() || gaps.isNotEmpty() || rec.terminalCount != 1
        ) reasons.add("FALSO_SUCCESS")
    }
    if (terminal == "NO_SPEECH" && (cids.isNotEmpty() || fids.isNotEmpty())) reasons.add("FALSO_SUCCESS")
    if (reasons.isNotEmpty()) return VerifyResult(false, "REJEITADA", reasons.toList(), gapMs, droppedIds)
    if (terminal == "PARTIAL" || rec.everForced || droppedIds.isNotEmpty()) {
        return VerifyResult(true, "PARCIAL_LEGITIMA", emptyList(), gapMs, droppedIds)
    }
    return VerifyResult(true, "INTEGRAL", emptyList(), gapMs, droppedIds)
}
