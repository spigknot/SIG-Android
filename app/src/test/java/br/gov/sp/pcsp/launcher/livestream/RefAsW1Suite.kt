/*
 * PORTE ASW4 - copia da suite de referencia da linha PC.
 * Origem: core-fix2\AsW1TestMain.kt
 * SHA-256: E8A1FFBDB7AF28BE043FCDCF21DB60102A3769652CAEDEBCB5D15B1C9A98A84A
 * Diferenca: package do app, import de exitProcess removido e main removido (o driver e JUnit).
 */
package br.gov.sp.pcsp.launcher.livestream

import java.io.File
import java.security.MessageDigest

/**
 * ASW1 (isolado, JVM puro) -- suite executavel do prototipo.
 *
 * Porta os 87 casos ASW0B (REPRO1 R1x17 R2x14 R3x10 R4x17 GATEv9
 * GATEm5 MUT6 SIM8) como testes que EXECUTAM o nucleo Kotlin
 * (sig2.asw1.Contract/Simulator/PcmAccounting), mais extras ASW1:
 * contabilidade PCM vermelho/verde, regressao de falso sucesso da
 * M3, adaptadores (perfis/loop DEF-ORT-004/tokens/nivel de sinal),
 * >=100 propriedades deterministicas e simulacoes corrigidas.
 * O nucleo nunca le respostas prontas: construcoes de caso espelham
 * o runner ASW0B; esperado vem do oraculo ASW0B SS3/SS7.
 */
data class CaseResult(
    val id: String, val section: String, val layer: String,
    val expected: String, val observed: String, val verdict: String, val note: String,
)

class Harness {
    val cases = mutableListOf<CaseResult>()
    fun chk(id: String, section: String, expected: String, observed: String, ok: Boolean, layer: String = "fluxo-real-JVM", note: String = "") {
        cases.add(CaseResult(id, section, layer, expected, observed, if (ok) "PASS" else "FAIL", note))
    }
}

fun seg(text: String, t0: Long, t1: Long) = SegmentTime(text, t0.toDouble(), t1.toDouble())

fun inp(
    words: List<String>,
    wsMs: Long = 0, weMs: Long = 8000,
    reason: Reason = Reason.STREAMING, level: String = "SEGMENT",
    segments: List<SegmentTime>? = null,
    evidence: List<Evidence> = emptyList(),
    gen: Int = 1, decodeEndMs: Long? = null,
    mutant: Mutant = Mutant.NONE, vadBool: Boolean = false, pad: Boolean = false,
    wordTimes: List<SegmentTime> = emptyList(),
): PassInput {
    val segs = segments ?: if (words.isNotEmpty()) {
        listOf(seg(words.joinToString(" "), 0, maxOf(1L, (weMs - wsMs) - 1000)))
    } else emptyList()
    return PassInput(
        generation = gen, wsSample = wsMs * 16, weSample = weMs * 16,
        words = words, segments = segs, reason = reason, evidence = evidence,
        declaredLevel = level, decodeEndSample = (decodeEndMs ?: weMs) * 16,
        decodeHadPad = pad, mutant = mutant, vadGlobalBool = vadBool, wordTimes = wordTimes,
    )
}

fun wordSegs(words: List<String>, startMs: Long = 0, eachMs: Long = 1000): List<SegmentTime> =
    words.mapIndexed { i, w -> seg(w, startMs + i * eachMs, startMs + (i + 1) * eachMs) }

fun drive(st: StreamState, i: PassInput): PassResult = onPass(st, i)

fun seedPrev(st: StreamState, prev: List<String>, stalls: Int? = null): List<Word> {
    drive(st, inp(prev, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(prev.joinToString(" "), 0, 7000))))
    if (stalls != null) st.stall = stalls
    return st.prevTail
}

// ---------------- PCM: vermelho legado x verde corrigido ----------------
fun casoPcm(h: Harness) {
    val s1s = 16000L
    h.chk("PCM-01s-legado-x32-RED", "PCM", "32000 B (1s)", "${Pcm.legacyBytesForSamples(s1s)} B legado", Pcm.legacyBytesForSamples(s1s) != Pcm.bytesForSamples(s1s), "contabilidade", "formula antiga amostras*32 rejeitada dimensionalmente")
    h.chk("PCM-01s-corrigido-GREEN", "PCM", "32000 B", "${Pcm.bytesForSamples(s1s)} B", Pcm.bytesForSamples(s1s) == 32000L, "contabilidade")
    h.chk("PCM-30s-ring", "PCM", "960000 B", "${Pcm.bytesForSeconds(30)} B", Pcm.bytesForSeconds(30) == 960000L && Pcm.RING_BYTES == 960000L, "contabilidade")
    h.chk("PCM-300s-e-excedente", "PCM", "9600000 B; excedente 8640000 B", "${Pcm.bytesForSeconds(300)} B; exc=${Pcm.bytesForSeconds(300) - Pcm.RING_BYTES} B", Pcm.bytesForSeconds(300) == 9600000L && Pcm.bytesForSeconds(300) - Pcm.RING_BYTES == 8640000L, "contabilidade", "300s distintos retidos + ring 30s cheio; sem contar copias/contexto repetido")
    val legadoMB = Pcm.legacyBytesForSamples(270L * 16000)
    h.chk("PCM-excedente-legado-inflado", "PCM", "8640000 B (corrigido)", "${legadoMB} B legado (16x)", legadoMB == 8640000L * 16L && Pcm.bytesForSamples(270L * 16000) == 8640000L, "contabilidade", "ASW0B SS7 reportou 131,7 MB como se spool: com x2 sao 8,632 MB decimal / 8,232 MiB; 131,7 MB NAO eh pico validado")
    h.chk("PCM-spool-lost-legado-RED", "PCM", "16000 amostras perdidas (32000 B)", "${Pcm.lostSamplesFromBytes(32000, true)} legado", Pcm.lostSamplesFromBytes(32000, true) == 1000L, "contabilidade", "spool_add ASW0B usava bytes//32: subconta 16x; reproduz R4.13/14 (1000)")
    h.chk("PCM-spool-lost-corrigido-GREEN", "PCM", "16000 amostras", "${Pcm.lostSamplesFromBytes(32000, false)}", Pcm.lostSamplesFromBytes(32000, false) == 16000L, "contabilidade")
    val rb = RingBuffer(capacityBytes = 32000)
    val data = ByteArray(48000) { (it % 251).toByte() }
    rb.write(data)
    val read = rb.readRange(8000, 16000)
    h.chk("PCM-ring-circular-ou-negativo", "PCM", "retido 16000 amostras; leitura correta", "ocup=${rb.occupancySamples()} sob=${rb.overwrittenBytes} readOk=${read.size == 16000 && read.contentEquals(data.copyOfRange(16000, 32000))}", rb.occupancySamples() == 16000L && rb.overwrittenBytes == 16000L && read.contentEquals(data.copyOfRange(16000, 32000)), "contabilidade")
    h.chk("PCM-byte-impar", "PCM", "1 byte = 0 amostras + 1 incompleto", "s=${Pcm.samplesForBytes(1)} inc=${Pcm.incompleteBytes(1)}", Pcm.samplesForBytes(1) == 0L && Pcm.incompleteBytes(1) == 1L, "contabilidade")
    val led = CoverageLedger()
    led.addAnalysed(0, 16000); led.addAnalysed(8000, 24000)
    h.chk("PCM-cobertura-razao-e-repetido", "PCM", "uniao 24000; repetido 8000; razao[0,24000)=1; razao[0,32000)=0,75", "uniao=${led.unionSamples()} rep=${led.repeatedSamples()} r=${led.coverageRatio(0, 24000)}/${led.coverageRatio(0, 32000)} gaps=${led.gaps(0, 32000).size}", led.unionSamples() == 24000L && led.repeatedSamples() == 8000L && led.coverageRatio(0, 32000) == 0.75 && led.gaps(0, 32000).size == 1, "contabilidade", "distingue ocupacao instantanea, uniao e contexto repetido")
    val spool = Spool(capBytes = 32000)
    spool.add(32000); val acc2 = spool.add(32000)
    h.chk("PCM-spool-saturacao-corrigido", "PCM", "aceita 0 na 2a; lost 16000", "acc2=$acc2 lost=${spool.lostSamples}", acc2 == 0L && spool.lostSamples == 16000L, "contabilidade")
}

// ---------------- R1 ----------------
fun casoR1(h: Harness) {
    val sInf = 5000L
    data class Cen(val id: String, val resid: Long, val full: List<String>, val pad: Boolean)
    val cens = listOf(
        Cen("R1.01-residuo-0-amostras", 0, listOf("ele", "disse"), true),
        Cen("R1.02-residuo-1-amostra", 1, listOf("ele", "disse"), false),
        Cen("R1.03-residuo-1ms", 16, listOf("ele", "disse"), false),
        Cen("R1.04-residuo-249ms", 249 * 16, listOf("ele", "disse", "nao"), false),
        Cen("R1.05-residuo-250ms", 250 * 16, listOf("ele", "disse", "nao"), false),
        Cen("R1.06-residuo-251ms", 251 * 16, listOf("ele", "disse", "nao"), false),
    )
    for (c in cens) {
        val fin = sInf * 16 + c.resid
        val dec = reuseInflightDecision(fin, sInf * 16, 7, 7, 0, 0, c.pad, trailingSilenceOk = false)
        val st = StreamState(generation = 7)
        val finWords = if (!dec.allowed) c.full else listOf("ele", "disse")
        drive(st, inp(finWords, 0, fin / 16 + 300, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg(finWords.joinToString(" "), 0, fin / 16)), gen = 7, decodeEndMs = fin / 16, pad = !dec.allowed))
        val term = finalize(st)
        val dropped = c.full.filter { it !in finWords }
        val ok = (dec.allowed == (c.resid == 0L && c.pad)) && dropped.isEmpty()
        h.chk(c.id, "R1", "reuso=${c.resid == 0L && c.pad} sem dropped; term SUCCESS", "reuso=${dec.allowed} deny=${dec.deny} committed=${st.committedText()} term=$term", ok, note = "lacuna de cobertura simulada; nao afirma duracao de palavra")
    }
    for ((cid, tail) in listOf("R1.07-negacao-final-249ms" to "nao", "R1.08-digito-final-249ms" to "sete")) {
        val fin = sInf * 16 + 249 * 16
        val full = listOf("ele", "disse", tail)
        val dec = reuseInflightDecision(fin, sInf * 16, 7, 7, 0, 0, false)
        val st = StreamState(generation = 7)
        drive(st, inp(full, 0, fin / 16 + 300, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg(full.joinToString(" "), 0, fin / 16)), gen = 7, decodeEndMs = fin / 16, pad = true))
        h.chk(cid, "R1", "reuso negado; committed integral", "negado=${!dec.allowed} committed=${st.committedText()} term=${finalize(st)}", st.committedText() == full.joinToString(" ") && !dec.allowed)
    }
    for ((cid, silOk) in listOf("R1.09-residuo-silencio-com-evidencia" to true, "R1.10-residuo-silencio-sem-evidencia" to false)) {
        val fin = sInf * 16 + 250 * 16
        val dec = reuseInflightDecision(fin, sInf * 16, 7, 7, 0, 0, false, trailingSilenceOk = silOk)
        val st = StreamState(generation = 7)
        drive(st, inp(listOf("ele", "disse"), 0, fin / 16 + 300, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("ele disse", 0, fin / 16)), gen = 7, decodeEndMs = fin / 16, pad = true))
        val ok = !dec.allowed && st.committedText() == "ele disse"
        finalize(st)
        h.chk(cid, "R1", "reuso negado (residual 250ms); evidencia nao substitui cobertura", "reuso=${dec.allowed} deny=${dec.deny} committed=${st.committedText()}", ok, note = "reuso exige residual 0")
    }
    run {
        val st = StreamState(generation = 3)
        drive(st, inp(listOf("ele", "disse"), 0, 5000, Reason.FINAL_STOP, "SEGMENT", gen = 3, decodeEndMs = 5000, pad = true))
        val t1 = finalize(st); val t2 = finalize(st)
        val late = drive(st, inp(listOf("ele", "disse", "tarde"), 0, 6000, Reason.STREAMING, "SEGMENT", gen = 3))
        h.chk("R1.11-EOF-concorrente-clique", "R1", "1 terminal; tardio dropped", "t1=$t1 t2=$t2 count=${st.terminalCount} dropped=${late.dropped}", st.terminalCount == 1 && late.dropped)
    }
    run {
        val st = StreamState(generation = 3)
        drive(st, inp(listOf("ele", "disse"), 0, 5000, Reason.STREAMING, "SEGMENT", gen = 3))
        val tc = cancel(st)
        val late = drive(st, inp(listOf("ele", "disse", "nao"), 0, 6000, Reason.FINAL_STOP, "SEGMENT", gen = 3))
        h.chk("R1.12-cancelamento-durante-dreno", "R1", "CANCELLED unico; tardio dropped", "term=$tc count=${st.terminalCount} dropped=${late.dropped}", tc == "CANCELLED" && st.terminalCount == 1 && late.dropped)
    }
    run {
        val st = StreamState(generation = 9)
        val r = drive(st, inp(listOf("ele"), 0, 5000, Reason.STREAMING, "SEGMENT", gen = 8))
        h.chk("R1.13-resposta-tardia-geracao-antiga", "R1", "dropped (fence geracao)", "dropped=${r.dropped}", r.dropped)
    }
    run {
        val st = StreamState(generation = 1)
        val wordsAll = (0 until 50).map { "p$it" }
        val blocks = mutableListOf<Pair<Long, Long>>()
        var wsMs = 0L
        while (wsMs < 25000) {
            val blkEnd = minOf(wsMs + 12000, 25000L)
            val blk = wordsAll.subList((wsMs / 500).toInt(), (blkEnd / 500).toInt())
            val reason = if (blkEnd >= 25000) Reason.FINAL_STOP else Reason.STREAMING
            drive(st, inp(blk, wsMs, blkEnd, reason, "SEGMENT",
                segments = listOf(seg(blk.joinToString(" "), 0, (blkEnd - wsMs) - 100)), decodeEndMs = blkEnd, pad = reason == Reason.FINAL_STOP))
            blocks.add(wsMs * 16 to blkEnd * 16)
            wsMs = if (blkEnd < 25000) blkEnd - 2000 else blkEnd
            if (wsMs >= 25000) break
        }
        val term = finalize(st)
        var cur = 0L; var gap = false
        for ((a, b) in blocks.sortedBy { it.first }) { if (a > cur) gap = true; cur = maxOf(cur, b) }
        h.chk("R1.14-backlog-maior-que-janela-Parar", "R1", "blocos 12s cobrem [0,25s) sem lacuna", "gap=$gap fimMs=${cur / 16} committedN=${st.committed.size} term=$term", !gap && cur >= 25000L * 16, note = "dreno sequencial em blocos")
    }
    run {
        val st = StreamState(generation = 1)
        drive(st, inp(listOf("ele", "disse"), 0, 5300, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("ele disse", 0, 5000)), decodeEndMs = 5000, pad = true))
        val ok = st.analysed.isNotEmpty() && st.analysed.last().second == 5000L * 16
        h.chk("R1.15-padding-nao-eh-audio-capturado", "R1", "analysed fim = 5000ms (pad 300ms fora)", "analysed=${st.analysed}", ok, note = "capturado x analisado x exportado separados")
    }
    run {
        val d1 = reuseInflightDecision(5000 * 16, 5000 * 16, 7, 7, 0, 0, false)
        val d2 = reuseInflightDecision(5000 * 16, 5000 * 16, 7, 7, 0, 0, true)
        h.chk("R1.16-reuso-sem-pad-equivalente-negado", "R1", "sem pad/silencio nega; com pad aceita", "sem=${d1.allowed} com=${d2.allowed}", !d1.allowed && d2.allowed)
    }
    run {
        val st = StreamState(generation = 5)
        val fin = 5800L
        drive(st, inp(listOf("ele", "disse", "nao"), 0, fin + 300, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("ele disse nao", 0, fin)), gen = 5, decodeEndMs = fin, pad = true))
        h.chk("R1.17-fim-exclusivo-apos-dreno", "R1", "final travado pos-dreno inclui chegada tardia", "analysedFimMs=${st.analysed.last().second / 16} committed=${st.committedText()}", st.analysed.last().second == fin * 16 && "nao" in st.committedText())
    }
}

// ---------------- R2 ----------------
fun casoR2(h: Harness) {
    val prev = listOf("nao", "autorizou", "a", "entrada", "ontem")
    val curr = listOf("autorizou", "a", "entrada", "ontem", "cedo")
    val st = StreamState()
    val pt = seedPrev(st, prev)
    val spanNao = pt[0].approxStartSample to pt[0].approxEndSample
    val traces = mutableListOf<PassResult>()
    repeat(3) {
        traces.add(drive(st, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000)))))
    }
    // ASW1S SS2.3: token critico (nao) que some com audio na janela bloqueia a
    // confirmacao alem do span ate acordo reforçado (3 passes concordantes);
    // a confirmacao registra criticalOmissionSuspect -- nunca em silencio.
    val ok3 = traces[0].kCommit == 0 && "nao" in traces[0].pendingDiv &&
        traces[1].kCommit == 0 && traces[1].pendingDiv.isEmpty() && traces[2].kCommit == 4 &&
        st.criticalSuspects.any { it.norm == "nao" && it.via == "AGREEMENT_3X" }
    h.chk("R2.01-03-negacao-mesma-omissao-3-passos", "R2", "ASW1S: ks=[0,0,4] pend=[[nao],[],[]] + suspeito AGREEMENT_3X (acordo reforçado)", "ks=${traces.map { it.kCommit }} pend=${traces.map { it.pendingDiv }} susp=${st.criticalSuspects}", ok3, note = "mudanca de expectativa ASW1S SS2.3: protecao de negacao restaurada; ASW1R aceitava em silencio")
    val rCura = drive(st, inp(listOf("nao") + curr, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg((listOf("nao") + curr).joinToString(" "), 0, 8000))))
    h.chk("R2.04-negacao-reincluida-cura", "R2", "ASW1S: delta vazio; committed sem nao (imutavel); pending vazio; suspeito registrado", "delta=${rCura.delta} pend=${rCura.pendingDiv} committed=${st.committedText()} susp=${st.criticalSuspects}", rCura.delta.isEmpty() && rCura.pendingDiv.isEmpty() && st.committedText() == "autorizou a entrada ontem" && st.criticalSuspects.any { it.norm == "nao" }, note = "ASW1S SS2.3: cura retroativa segue proibida (COMMITTED imutavel), mas o sumico fica registrado")
    run {
        val s2 = StreamState(); seedPrev(s2, listOf("pagou", "doze", "reais", "ontem", "aqui"))
        val r = drive(s2, inp(listOf("pagou", "vinte", "reais", "ontem", "aqui"), 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("pagou vinte reais ontem aqui", 0, 7000))))
        h.chk("R2.05-numero-divergente", "R2", "delta=[pagou]; pending contem doze", "delta=${r.delta} pend=${r.pendingDiv}", r.delta == listOf("pagou") && "doze" in r.pendingDiv)
    }
    run {
        val s2 = StreamState(); seedPrev(s2, listOf("falou", "com", "silva", "ontem", "cedo"))
        val r = drive(s2, inp(listOf("falou", "com", "souza", "ontem", "cedo"), 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("falou com souza ontem cedo", 0, 7000))))
        h.chk("R2.06-nome-proprio", "R2", "delta=[falou com]; pending contem silva", "delta=${r.delta} pend=${r.pendingDiv}", r.delta == listOf("falou", "com") && "silva" in r.pendingDiv)
    }
    run {
        val pv = listOf("x", "a", "b", "c", "y", "a", "b", "c", "z")
        val cv = listOf("a", "b", "c", "z", "a", "b", "c", "w")
        val s2 = StreamState(); seedPrev(s2, pv)
        val (stt, _) = Contract.anchorStatus(pv.map { Word(it, Contract.norm(it), 0, 0, 0) }, cv.map { Word(it, Contract.norm(it), 0, 0, 0) })
        val r = drive(s2, inp(cv, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(cv.joinToString(" "), 0, 7000))))
        h.chk("R2.07-empate-ancora-inconclusivo", "R2", "AMBIGUOUS; k=0", "status=$stt k=${r.kCommit} pend=${r.pendingDiv}", stt == "AMBIGUOUS" && r.kCommit == 0)
    }
    run {
        val s2 = StreamState(); seedPrev(s2, listOf("som", "alto", "na", "viatura"))
        val r = drive(s2, inp(emptyList(), 0, 8000, Reason.STREAMING, "SEGMENT", segments = emptyList()))
        h.chk("R2.08-hipotese-vazia", "R2", "stall>=1; prevTail retida", "stall=${s2.stall} pend=${r.pendingDiv} tail=${s2.prevTail.map { it.surface }}", s2.stall >= 1 && s2.prevTail.map { it.surface } == listOf("som", "alto", "na", "viatura"))
    }
    run {
        val s2 = StreamState()
        val r = drive(s2, inp(listOf("ele", "disse"), 0, 8000, Reason.FINAL_STOP, "WORD", segments = listOf(seg("ele disse", 5000, 4000))))
        finalize(s2)
        h.chk("R2.09-tempos-invalidos-rebaixados", "R2", "level NONE; closure_without_times", "level=${r.level} latch=${s2.closureWithoutTimes}", r.level == "NONE" && s2.closureWithoutTimes)
    }
    run {
        val s2 = StreamState(); val pt2 = seedPrev(s2, prev, stalls = 2)
        val evFora = listOf(Evidence.silence(pt2.last().approxStartSample, pt2.last().approxEndSample))
        val r = drive(s2, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000)), evidence = evFora))
        h.chk("R2.10-VAD-fora-da-faixa-nao-descarta", "R2", "k=0; pending contem nao", "k=${r.kCommit} pend=${r.pendingDiv}", r.kCommit == 0 && "nao" in r.pendingDiv)
    }
    run {
        val s2 = StreamState(); seedPrev(s2, prev, stalls = 2)
        val ev = listOf(Evidence.silence(spanNao.first, spanNao.second))
        val r = drive(s2, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000)), evidence = ev))
        h.chk("R2.11-evidencia-exata-descarta-com-registro", "R2", "k>0; discarded=1; pending vazio", "k=${r.kCommit} delta=${r.delta} disc=${s2.discardedWithEvidence} pend=${r.pendingDiv}", r.kCommit > 0 && s2.discardedWithEvidence == 1 && r.pendingDiv.isEmpty())
    }
    run {
        val s2 = StreamState(); seedPrev(s2, listOf("o", "laudo", "foi"))
        drive(s2, inp(listOf("o", "laudo", "foi", "arquivado"), 0, 9000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg("o laudo foi arquivado", 0, 8000)), pad = true))
        val term = finalize(s2)
        h.chk("R2.12-fechamento-com-tempos", "R2", "committed integral; SUCCESS", "committed=${s2.committedText()} term=$term", s2.committedText() == "o laudo foi arquivado")
    }
    run {
        val s2 = StreamState()
        drive(s2, inp(listOf("o", "laudo"), 0, 8000, Reason.FINAL_STOP, "NONE", segments = emptyList(), pad = true))
        val term = finalize(s2)
        h.chk("R2.13-fechamento-sem-tempos-PARTIAL", "R2", "PARTIAL", "term=$term export=${exportRecord(s2, term)}", term == "PARTIAL")
    }
    run {
        val s2 = StreamState()
        val w0 = Word("a", "a", 0, 0, 1000 * 16)
        s2.committedInWindow.add(w0); s2.committed.add(w0.copy()); s2.published.add("a")
        val r = drive(s2, inp(listOf("b", "a"), 0, 12000, Reason.VAD_PAUSE, "SEGMENT",
            segments = listOf(seg("b a", 0, 2000)), evidence = listOf(Evidence.silence(1000 * 16, 12000 * 16))))
        h.chk("R2.14-pausa-bridge-ambiguo", "R2", "k=0; committed=[a]", "k=${r.kCommit} amb=${s2.ambiguousBridge} committed=${s2.committedText()}", r.kCommit == 0 && s2.committedText() == "a")
    }
    run {
        val s2 = StreamState(); seedPrev(s2, prev)
        drive(s2, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000))))
        drive(s2, inp(curr, 0, 9000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 8000)), pad = true))
        val term = finalize(s2)
        h.chk("R2.15-cauda-nao-resolvida-fechamento", "R2", "unresolved>=1; PARTIAL", "unres=${s2.unresolvedDropped} term=$term committed=${s2.committedText()}", s2.unresolvedDropped >= 1 && term == "PARTIAL")
    }
    run {
        val s2 = StreamState(); seedPrev(s2, listOf("pagou", "doze"))
        val r = drive(s2, inp(listOf("pagou", "vinte"), 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("pagou vinte", 0, 7000))))
        h.chk("R2.16-acordo-nao-eh-acerto-lexical", "R2", "delta=[pagou] (integridade, nao acerto)", "delta=${r.delta}", r.delta == listOf("pagou"), note = "acerto lexical eh do oraculo/ASR, nunca afirmado pelo algoritmo")
    }
}

// ---------------- R3 ----------------
fun casoR3(h: Harness) {
    val s = listOf("o", "laudo", "foi", "arquivado")
    run {
        val st = StreamState()
        drive(st, inp(s, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(s.joinToString(" "), 0, 7000))))
        drive(st, inp(s + s, 0, 16000, Reason.STREAMING, "SEGMENT", segments = listOf(seg((s + s).joinToString(" "), 0, 15000))))
        drive(st, inp(s + s + s, 0, 24000, Reason.STREAMING, "SEGMENT", segments = listOf(seg((s + s + s).joinToString(" "), 0, 23000))))
        drive(st, inp(s + s + s, 0, 25000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg((s + s + s).joinToString(" "), 0, 24000)), pad = true))
        val term = finalize(st)
        h.chk("R3.01-repeticao-3x-sem-pausa", "R3", "12 ocorrencias preservadas", "n=${st.committed.size} term=$term committed=${st.committedText()}", st.committed.size == 12)
    }
    run {
        val st = StreamState()
        for (rep in 0 until 3) {
            val ws = rep * 12000L
            drive(st, inp(s, ws, ws + 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(s.joinToString(" "), 0, 7000))))
            val lastEnd = (ws + 7000) * 16
            drive(st, inp(s, ws, ws + 10000, Reason.VAD_PAUSE, "SEGMENT", segments = listOf(seg(s.joinToString(" "), 0, 7000)),
                evidence = listOf(Evidence.silence(lastEnd, (ws + 10000) * 16))))
        }
        h.chk("R3.02-repeticao-3x-com-pausa", "R3", "12 ocorrencias preservadas", "n=${st.committed.size} committed=${st.committedText()}", st.committed.size == 12)
    }
    val txt = listOf("o", "morador", "da", "vila", "alta", "disse", "que", "o", "som", "alto", "veio", "da", "viatura")
    run {
        val st = StreamState()
        drive(st, inp(txt, 0, 10000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(txt.joinToString(" "), 0, 10000))))
        val r = drive(st, inp(txt + "agora", 0, 11000, Reason.STREAMING, "SEGMENT", segments = listOf(seg((txt + "agora").joinToString(" "), 6000, 5000))))
        h.chk("R3.03-segmento-unico-tempos-invalidos", "R3", "NONE; trim null", "level=${r.level} trim=${r.trim}", r.level == "NONE" && r.trim == null)
    }
    run {
        val outs = mutableListOf<String>()
        repeat(2) {
            val st = StreamState()
            drive(st, inp(txt, 0, 10000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(txt.joinToString(" "), 0, 10000))))
            val r = drive(st, inp(txt + "agora", 0, 11000, Reason.STREAMING, "NONE", segments = emptyList()))
            outs.add("trim=${r.trim} k=${r.kCommit} committed=${st.committedText()}")
        }
        h.chk("R3.04-duas-cronologias-mesma-entrada", "R3", "saidas iguais; trim null", "A=${outs[0]} B=${outs[1]}", outs[0] == outs[1] && outs[0].contains("trim=null"))
    }
    run {
        val st = StreamState()
        drive(st, inp(txt, 0, 10000, Reason.STREAMING, "NONE", segments = emptyList()))
        val r = drive(st, inp(txt + "agora", 0, 11000, Reason.STREAMING, "NONE", segments = emptyList()))
        h.chk("R3.05-termo-atravessa-corte-interp-nao-fatia", "R3", "trim null (NONE nunca trima)", "trim=${r.trim}", r.trim == null)
    }
    val a10 = (0 until 10).map { "a$it" }; val b3 = (0 until 3).map { "b$it" }
    var trimShared: Long? = null
    run {
        val st = StreamState()
        drive(st, inp(a10, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(a10.joinToString(" "), 0, 8000))))
        val r = drive(st, inp(a10 + b3, 0, 12000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg(a10.joinToString(" "), 0, 8000), seg(b3.joinToString(" "), 8000, 11000))))
        trimShared = r.trim
        h.chk("R3.06-empate-fronteira-menor-avanco", "R3", "trim=7600ms (menor avanco seguro)", "trimMs=${r.trim?.div(16)}", r.trim == 7600L * 16)
    }
    run {
        val st = StreamState()
        drive(st, inp(a10, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(a10.joinToString(" "), 0, 8000))))
        val r2 = drive(st, inp(a10 + b3, 0, 12000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg(a10.joinToString(" "), 0, 8000), seg(b3.joinToString(" "), 8000, 11000))))
        val trim = r2.trim
        trimShared = trim
        val tail = listOf("a9", "b0", "b1", "b2", "b3", "b4")
        val tMs = (trim ?: 0) / 16
        val r3 = drive(st, inp(tail, tMs, tMs + 4000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("a9", 0, 400), seg("b0 b1 b2 b3 b4", 400, 3400))))
        h.chk("R3.07-ponte-apos-recorte-valida", "R3", "ratio>=0,99 apos trim", "trimMs=${trim?.div(16)} ratio=${r3.ratio} ponte=${st.committedInWindow.map { it.surface }}", trim != null && r3.ratio >= 0.99)
    }
    run {
        val st = StreamState()
        drive(st, inp(a10, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(a10.joinToString(" "), 0, 8000))))
        drive(st, inp(a10 + b3, 0, 12000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg(a10.joinToString(" "), 0, 8000), seg(b3.joinToString(" "), 8000, 11000))))
        val before = st.committedText()
        val tMs = (trimShared ?: 0) / 16
        val r = drive(st, inp(listOf("zz"), tMs, tMs + 2000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("zz", 0, 1000))))
        h.chk("R3.08-ponte-suspeita-hold", "R3", "hold k=0; committed inalterado", "k=${r.kCommit} held=${r.heldShort} suspect=${st.bridgeSuspect} igual=${st.committedText() == before}", r.kCommit == 0 && st.committedText() == before)
    }
    run {
        val st = StreamState()
        drive(st, inp(txt, 0, 10000, Reason.STREAMING, "NONE", segments = emptyList()))
        val r = drive(st, inp(txt + listOf("agora", "mesmo"), 0, 17000, Reason.STREAMING, "NONE", segments = emptyList()))
        h.chk("R3.09-sem-tempos-progresso-seguro", "R3", "trim null; ceilingBlocked explicito", "trim=${r.trim} blocked=${st.ceilingBlocked}", r.trim == null && st.ceilingBlocked, note = "sem tempos: teto explicito -> spool/catch-up, nunca sucesso artificial")
    }
    run {
        val st = StreamState()
        drive(st, inp(txt, 0, 10000, Reason.STREAMING, "NONE", segments = emptyList()))
        val rr = drive(st, inp(txt + "agora", 0, 11000, Reason.STREAMING, "NONE", segments = emptyList()))
        val st2 = StreamState()
        drive(st2, inp(txt, 0, 10000, Reason.STREAMING, "NONE", segments = emptyList()))
        val rm = drive(st2, inp(txt + "agora", 0, 11000, Reason.STREAMING, "NONE", segments = emptyList(), mutant = Mutant.TRIM_INTERP))
        h.chk("R3.10-energia-minima-so-telemetria", "R3", "regra trim=null; mutante trima (detectado)", "regra=${rr.trim} mutante=${rm.trim}", rr.trim == null && rm.trim != null)
    }
}

// ---------------- R4 ----------------
fun casoR4(h: Harness) {
    val many = (0 until 10).map { "w$it" }
    run {
        val st = StreamState()
        drive(st, inp(emptyList(), 0, 17000, Reason.STREAMING, "NONE", segments = emptyList()))
        h.chk("R4.01-teto-0-palavras", "R4", "blocked; forced/committed vazios", "blocked=${st.ceilingBlocked} forced=${st.forcedText()} committed=${st.committedText()}", st.ceilingBlocked && st.forced.isEmpty() && st.committed.isEmpty())
    }
    run {
        val st = StreamState()
        val r = drive(st, inp(listOf("palavra"), 0, 17000, Reason.STREAMING, "NONE", segments = emptyList()))
        h.chk("R4.02-teto-1-palavra-sem-tempos-BLOQUEADO", "R4", "k=0; nada confirmado/forcado; blocked", "k=${r.kCommit} forced=${r.deltaForced} blocked=${st.ceilingBlocked}", r.kCommit == 0 && st.committed.isEmpty() && st.forced.isEmpty() && st.ceilingBlocked)
    }
    run {
        val ws2 = listOf("nova", "fala")
        val st = StreamState()
        val r = drive(st, inp(ws2, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(ws2)))
        h.chk("R4.03-teto-2-palavras-separado", "R4", "k=0; committed vazio; forced=nova fala", "k=${r.kCommit} committed=${st.committedText()} forced=${st.forcedText()} deltaForced=${r.deltaForced}", r.kCommit == 0 && st.committedText() == "" && st.forcedText() == "nova fala", note = "baseline revisada ASW0 confirmava no committed (probe B2)")
    }
    run {
        val st = StreamState()
        val r = drive(st, inp(many, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(many)))
        h.chk("R4.04-teto-muitas-palavras", "R4", "committed vazio; 6 forcadas (alvo 6s)", "committed=${st.committedText()} deltaForced=${r.deltaForced}", st.committedText() == "" && r.deltaForced.size == 6)
    }
    run {
        val st = StreamState()
        val a = listOf("ja", "commitada")
        for (w in a) {
            val word = Word(w, Contract.norm(w), 0, 0, 16000)
            st.committed.add(word); st.published.add("")
        }
        st.committedInWindow.addAll(st.committed.map { it.copy() })
        st.published.clear(); st.published.add("ja commitada")
        val words = a + listOf("nova", "fala")
        val r = drive(st, inp(words, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(a, 0, 1000) + wordSegs(listOf("nova", "fala"), 2000, 1000)))
        h.chk("R4.06-teto-in_window-nao-vazio", "R4", "committed preservado; nova forcada", "committed=${st.committedText()} forced=${st.forcedText()} delta=${r.deltaForced}", st.committedText() == "ja commitada" && "nova" in st.forcedText())
    }
    run {
        val st = StreamState()
        val ws2 = listOf("nova", "fala")
        val r = drive(st, inp(ws2, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(ws2)))
        h.chk("R4.05-teto-in_window-vazio", "R4", "in_window vazio dispara igual (executa R4.03)", "k=${r.kCommit} forced=${st.forcedText()}", r.kCommit == 0 && st.forcedText() == "nova fala")
    }
    run {
        val st = StreamState()
        drive(st, inp(listOf("som", "alto"), 0, 10000, Reason.STREAMING, "NONE", segments = emptyList()))
        val flags = mutableListOf<String>()
        var ok = true
        repeat(3) {
            drive(st, inp(emptyList(), 0, 17000, Reason.STREAMING, "NONE", segments = emptyList()))
            flags.add("blocked=${st.ceilingBlocked},committed=${st.committedText()}")
            if (!(st.ceilingBlocked && st.committedText() == "")) ok = false
        }
        h.chk("R4.07-retornos-antecipados-apos-16s", "R4", "3 vazios pos-16s mantem bloqueio", flags.joinToString(";"), ok)
    }
    run {
        val st = StreamState()
        val fw = Word("forcada", "forcada", 0, 0, 16000)
        st.forced.add(fw); st.forcedInWindow.add(fw.copy())
        drive(st, inp(listOf("alpha", "beta"), 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("alpha beta", 0, 7000))))
        val r = drive(st, inp(listOf("alpha", "beta", "gamma"), 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("alpha beta gamma", 0, 8000))))
        h.chk("R4.08-sem-promocao-posterior-em-janela", "R4", "k=0 sobre forcado em janela", "k=${r.kCommit} posteriorBlocked=${st.posteriorBlocked} committed=${st.committedText()}", r.kCommit == 0 && st.committedText() == "")
    }
    run {
        val st = StreamState()
        drive(st, inp(many, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(many)))
        repeat(4) { i ->
            val more = many + (0..i).map { "x$it" }
            drive(st, inp(more, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(more)))
        }
        h.chk("R4.09-varios-passos-apos-16s", "R4", "committed nunca recebe forcado", "committed=${st.committedText()} forcedN=${st.forced.size}", st.committedText() == "")
    }
    run {
        val st = StreamState()
        drive(st, inp(many, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(many)))
        val exp = exportRecord(st, "PARTIAL")
        h.chk("R4.10-separacao-ui-ledger-export", "R4", "export: committed vazio, forcado separado, integral=false", "export=$exp", exp.committedText == "" && exp.unconfirmedForcedText.isNotEmpty() && !exp.integral)
    }
    run {
        val st = StreamState()
        val r = drive(st, inp(many, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(many)))
        val trim = r.trim ?: 0
        st.forcedInWindow.clear()
        val rest = many.drop(6)
        drive(st, inp(rest + listOf("depois", "disso"), trim / 16, trim / 16 + 10000, Reason.STREAMING, "WORD", segments = wordSegs(rest + listOf("depois", "disso"), 0, 1000)))
        drive(st, inp(rest + listOf("depois", "disso", "agora"), trim / 16, trim / 16 + 11000, Reason.FINAL_STOP, "WORD", segments = wordSegs(rest + listOf("depois", "disso", "agora"), 0, 1000), pad = true))
        val term = finalize(st)
        h.chk("R4.11-latch-apos-commit-posterior", "R4", "PARTIAL latchado; depois commit posterior", "trimMs=${trim / 16} committed=${st.committedText()} term=$term", term == "PARTIAL" && "depois" in st.committedText())
    }
    run {
        val st = StreamState()
        drive(st, inp(listOf("palavra"), 0, 17000, Reason.STREAMING, "NONE", segments = emptyList()))
        val blocked = st.ceilingBlocked
        st.spoolCapBytes = 256L * 1024 * 1024
        st.spoolAdd(25L * 16000 * 2)
        val words25 = (0 until 50).map { "p$it" }
        var wsMs = 0L; var blocks = 0
        while (wsMs < 24000) {
            val blkEnd = minOf(wsMs + 12000, 24000L)
            val blk = words25.subList((wsMs / 500).toInt(), (blkEnd / 500).toInt())
            drive(st, inp(blk, wsMs, blkEnd, Reason.STREAMING, "SEGMENT", segments = listOf(seg(blk.joinToString(" "), 0, (blkEnd - wsMs) - 100))))
            blocks++
            wsMs = if (blkEnd < 24000) blkEnd - 2000 else blkEnd
        }
        h.chk("R4.12-transicao-catchup-blocos", "R4", "blocked antes; >=2 blocos; lost=0", "blocked=$blocked blocos=$blocks spool=${st.spoolBytes} lost=${st.lostSamples} committedN=${st.committed.size}", blocked && blocks >= 2 && st.lostSamples == 0L)
    }
    run {
        val st = StreamState(); st.spoolCapBytes = 32000
        st.spoolAdd(32000); st.spoolAdd(32000)
        h.chk("R4.13-saturacao-spool-contabilizada", "R4", "lost>0 (corrigido 16000); ERROR", "lost=${st.lostSamples} term=${decideTerminal(st)}", st.lostSamples == 16000L && decideTerminal(st) == "ERROR", note = "legado ASW0B reportou lost=1000 (bytes//32); ver PCM-*-GREEN/RED")
    }
    run {
        val st = StreamState()
        st.spoolAdd(32000, ioOk = false)
        h.chk("R4.14-falha-IO-spool", "R4", "lost>0; io_failed; ERROR", "lost=${st.lostSamples} io=${st.spoolIoFailed} term=${decideTerminal(st)}", st.lostSamples == 16000L && st.spoolIoFailed && decideTerminal(st) == "ERROR")
    }
    run {
        val st = StreamState()
        drive(st, inp(listOf("palavra"), 0, 17000, Reason.STREAMING, "NONE", segments = emptyList()))
        drive(st, inp(listOf("trecho", "todo", "final"), 0, 18000, Reason.FINAL_STOP, "NONE", segments = emptyList(), pad = true))
        val term = finalize(st)
        h.chk("R4.15-Parar-em-bloqueio-PARTIAL", "R4", "PARTIAL honesto; lost=0", "term=$term lost=${st.lostSamples} committed=${st.committedText()}", term == "PARTIAL" && st.lostSamples == 0L)
    }
    run {
        val st = StreamState()
        drive(st, inp(listOf("palavra"), 0, 17000, Reason.STREAMING, "NONE", segments = emptyList()))
        val tc = cancel(st)
        h.chk("R4.16-Cancelar-em-bloqueio", "R4", "CANCELLED unico", "term=$tc export=${exportRecord(st, tc)}", tc == "CANCELLED")
    }
    run {
        val st = StreamState()
        drive(st, inp(many, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(many)))
        drive(st, inp(listOf("final", "ok"), 0, 9000, Reason.FINAL_STOP, "WORD", segments = wordSegs(listOf("final", "ok")), pad = true))
        val t = finalize(st)
        h.chk("R4.17-latch-nunca-success-apos-forcado", "R4", "PARTIAL mesmo apos FINAL perfeito", "term=$t", t == "PARTIAL")
    }
}

// ---------------- GATE (2 camadas) + M3 regressao ----------------
fun baseRecord(): VerifyRecord {
    val oracle = listOf("o", "laudo", "foi", "arquivado")
    return VerifyRecord(
        committedIds = listOf(0, 1, 2, 3), forcedIds = emptyList(),
        committedSurfaces = oracle, forcedSurfaces = emptyList(),
        published = listOf("o", "o laudo", "o laudo foi arquivado"),
        terminal = "SUCCESS", terminalCount = 1,
        coverage = listOf(0L to 8000L * 16), capturedStart = 0, capturedEnd = 8000L * 16,
        oracleIds = listOf(0, 1, 2, 3), oracleSurfaces = oracle,
        exportCommittedText = "o laudo foi arquivado",
    )
}

fun casoGate(h: Harness) {
    val muts = mutableListOf<Triple<String, VerifyRecord, String>>()
    muts.add(Triple("G1-janela-ausente", baseRecord().copy(coverage = listOf(0L to 4000L * 16)), "JANELA_AUSENTE"))
    muts.add(Triple("G2-ordem-invertida", baseRecord().copy(
        committedIds = listOf(3, 2, 1, 0), committedSurfaces = listOf("arquivado", "foi", "laudo", "o"),
        published = listOf("arquivado foi laudo o"), exportCommittedText = "arquivado foi laudo o"), "ORDEM_INVERTIDA"))
    muts.add(Triple("G3-promocao-mascarada", baseRecord().copy(forcedIds = listOf(2), forcedSurfaces = listOf("foi"), everForced = true), "PROMOCAO_MASCARADA"))
    muts.add(Triple("G4-insercao-no-prefixo", baseRecord().copy(
        committedIds = listOf(0, 1, 99, 2, 3), committedSurfaces = listOf("o", "laudo", "EXTRA", "foi", "arquivado"),
        published = listOf("o", "o laudo", "o laudo EXTRA foi arquivado"), exportCommittedText = "o laudo EXTRA foi arquivado"), "INSERCAO_PREFIXO"))
    muts.add(Triple("G5-falso-success-EOF", baseRecord().copy(pendingSpool = 1), "FALSO_SUCCESS"))
    muts.add(Triple("G6-relocacao", baseRecord().copy(
        committedIds = listOf(0, 1, 3, 2), committedSurfaces = listOf("o", "laudo", "arquivado", "foi"),
        published = listOf("o laudo arquivado foi"), exportCommittedText = "o laudo arquivado foi"), "RELOCACAO"))
    muts.add(Triple("G7-loop", baseRecord().copy(
        committedIds = listOf(0, 1, 2, 3, 0, 1), committedSurfaces = listOf("o", "laudo", "foi", "arquivado", "o", "laudo"),
        published = listOf("o laudo foi arquivado o laudo"), exportCommittedText = "o laudo foi arquivado o laudo"), "DUPLICACAO_LOOP"))
    for ((cid, rec, espera) in muts) {
        val v = verifyRun(rec)
        h.chk(cid, "GATE-verificador", espera, "reasons=${v.reasons} class=${v.classification}", !v.ok && espera in v.reasons, layer = "verificador")
    }
    run {
        val v = verifyRun(baseRecord())
        h.chk("GP1-verificador-aceita-integral", "GATE-verificador", "INTEGRAL aceito", "class=${v.classification} ok=${v.ok}", v.ok && v.classification == "INTEGRAL", layer = "verificador")
    }
    run {
        val rec = baseRecord().copy(
            terminal = "PARTIAL", everForced = true, forcedIds = listOf(3),
            committedIds = listOf(0, 1, 2), committedSurfaces = listOf("o", "laudo", "foi"),
            forcedSurfaces = listOf("arquivado"), published = listOf("o", "o laudo", "o laudo foi"),
            exportCommittedText = "o laudo foi")
        val v = verifyRun(rec)
        h.chk("GP2-verificador-aceita-parcial-legitima", "GATE-verificador", "PARCIAL_LEGITIMA aceita", "class=${v.classification} ok=${v.ok}", v.ok && v.classification == "PARCIAL_LEGITIMA", layer = "verificador")
    }
    run {
        val st = StreamState()
        drive(st, inp(listOf("e", "o", "laudo"), 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("e o laudo", 0, 7000))))
        val r = drive(st, inp(listOf("e", "e", "e", "e", "e", "e"), 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("e e e e e e", 0, 8000))))
        h.chk("E1-loop-ponta-a-ponta", "GATE-modelo", "loop sinalizado; nao confirmado", "k=${r.kCommit} loop=${st.loopSuspect} committed=${st.committedText()}", st.loopSuspect && !st.committedText().contains("e e e"))
    }
    run {
        val st = StreamState(); seedPrev(st, listOf("o", "laudo", "foi", "arquivado"))
        drive(st, inp(listOf("o", "foi", "arquivado"), 0, 9000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg("o foi arquivado", 0, 8000)), pad = true))
        val term = finalize(st)
        h.chk("E3-lacuna-decoder-fecho-PARTIAL", "GATE-modelo", "PARTIAL; unresolved>=1", "term=$term unres=${st.unresolvedDropped} committed=${st.committedText()}", term == "PARTIAL" && st.unresolvedDropped >= 1)
    }
    run {
        val st = StreamState()
        drive(st, inp(listOf("o", "laudo", "foi"), 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("o laudo foi", 0, 7000))))
        drive(st, inp(listOf("o", "laudo", "foi", "arquivado"), 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("o laudo foi arquivado", 0, 8000))))
        drive(st, inp(listOf("o", "laudo", "foi", "arquivado"), 0, 10000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg("o laudo foi arquivado", 0, 9000)), pad = true))
        val term = finalize(st)
        h.chk("P1-controle-positivo-integral", "GATE-modelo", "SUCCESS integral", "term=$term committed=${st.committedText()}", term == "SUCCESS" && st.committedText() == "o laudo foi arquivado")
    }
    run {
        val st = StreamState()
        drive(st, inp(emptyList(), 0, 8000, Reason.FINAL_STOP, "SEGMENT", segments = emptyList(), pad = true))
        val t1 = finalize(st); val t2 = finalize(st)
        h.chk("P3-silencio-NO_SPEECH", "GATE-modelo", "NO_SPEECH unico", "t1=$t1 t2=$t2 count=${st.terminalCount}", t1 == "NO_SPEECH" && t2 == "NO_SPEECH" && st.terminalCount == 1)
    }
    run {
        val st = StreamState()
        drive(st, inp(listOf("o", "laudo"), 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg("o laudo", 0, 7000))))
        val t1 = cancel(st); val t2 = cancel(st)
        h.chk("P4-cancelar-CANCELLED", "GATE-modelo", "CANCELLED unico", "t1=$t1 t2=$t2 count=${st.terminalCount}", t1 == "CANCELLED" && t2 == "CANCELLED" && st.terminalCount == 1)
    }
    // Regressao explicita do falso sucesso do pipeline da M3 (EOF x clique:
    // terminal copiado antes dos tipados). Nucleo: latch forcado + FINAL
    // perfeito => PARTIAL; verificador: SUCCESS com pendencia => rejeita.
    run {
        val many = (0 until 10).map { "w$it" }
        val st = StreamState()
        drive(st, inp(many, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(many)))
        drive(st, inp(listOf("final", "ok"), 0, 9000, Reason.FINAL_STOP, "WORD", segments = wordSegs(listOf("final", "ok")), pad = true))
        val term = finalize(st)
        val rec = baseRecord().copy(terminal = "SUCCESS", everForced = true, pendingSpool = 1)
        val v = verifyRun(rec)
        h.chk("X-M3-FALSO-SUCCESS", "GATE-modelo", "nucleo PARTIAL (nunca SUCCESS pos-latch); verificador FALSO_SUCCESS", "nucleo=$term verif=${v.reasons}", term == "PARTIAL" && !v.ok && "FALSO_SUCCESS" in v.reasons, note = "regressao M3: copia prematura de outcome nao vira sucesso")
    }
}

// ---------------- MUTANTES ----------------
fun casoMutantes(h: Harness) {
    val prev = listOf("nao", "autorizou", "a", "entrada", "ontem")
    val curr = listOf("autorizou", "a", "entrada", "ontem", "cedo")
    run {
        val outs = mutableMapOf<String, String>()
        for ((tag, mut, vb) in listOf(Triple("regra", Mutant.NONE, false), Triple("M-ancora-sem-evidencia", Mutant.ANCHOR_NO_EVIDENCE, false), Triple("M-vad-booleano-global", Mutant.VAD_GLOBAL, true))) {
            val st = StreamState(); seedPrev(st, prev, stalls = 2)
            val r = drive(st, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000)), mutant = mut, vadBool = vb))
            outs[tag] = "k=${r.kCommit}"
        }
        val ok = outs["regra"] == "k=0" && outs["M-ancora-sem-evidencia"] != "k=0" && outs["M-vad-booleano-global"] != "k=0"
        h.chk("M-ancora-sem-evidencia-e-vad-global", "MUTANTE", "regra k=0; mutantes k>0 (detectados)", outs.toString(), ok, note = "teste falha se a regra insegura voltar")
    }
    run {
        val st = StreamState(); seedPrev(st, prev, stalls = 2)
        val r1 = drive(st, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000)), mutant = Mutant.PRETAIL_REPLACE))
        val r2 = drive(st, inp(curr, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 8000)), mutant = Mutant.PRETAIL_REPLACE))
        h.chk("M-prevtail-replace-perde-divergencia", "MUTANTE", "mutante confirma omissao no 2o passo (k>0)", "p1 k=${r1.kCommit} pend=${r1.pendingDiv}; p2 k=${r2.kCommit} delta=${r2.delta}", r2.kCommit > 0, note = "espelha furo do revisado ASW0 (probe A)")
    }
    run {
        val decNew = reuseInflightDecision(5249 * 16, 5000 * 16, 7, 7, 0, 0, false)
        val origAceita = legacyReuse250Allowed(249 * 16)
        h.chk("M-reuse-250ms", "MUTANTE", "original aceita 249ms; ASW1 nega (residual!=0)", "orig=$origAceita asw1=${decNew.allowed} deny=${decNew.deny}", origAceita && !decNew.allowed)
    }
    run {
        val pv = listOf("x", "a", "b", "c", "y", "a", "b", "c", "z")
        val cv = listOf("a", "b", "c", "z", "a", "b", "c", "w")
        val outs = mutableMapOf<String, Int>()
        for ((tag, mut) in listOf("regra" to Mutant.NONE, "M-ancora-ambigua-escolhe" to Mutant.ANCHOR_AMBIGUOUS_PICK)) {
            val st = StreamState(); seedPrev(st, pv)
            val pt = st.prevTail
            val ev = listOf(Evidence.silence(pt[0].approxStartSample, pt[0].approxEndSample))
            val r = drive(st, inp(cv, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(cv.joinToString(" "), 0, 7000)), evidence = ev, mutant = mut))
            outs[tag] = r.kCommit
        }
        h.chk("M-ancora-ambigua-escolhe", "MUTANTE", "regra k=0; mutante escolhe (k>0)", outs.toString(), outs["regra"] == 0 && (outs["M-ancora-ambigua-escolhe"] ?: 0) > 0)
    }
    run {
        val st = StreamState()
        val many = (0 until 10).map { "w$it" }
        drive(st, inp(many, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(many)))
        drive(st, inp(listOf("final", "ok"), 0, 9000, Reason.FINAL_STOP, "WORD", segments = wordSegs(listOf("final", "ok")), pad = true))
        val term = finalize(st)
        h.chk("M-latch-reset", "MUTANTE", "regra PARTIAL (latch nunca zera)", "term=$term", term == "PARTIAL", note = "se latch zerasse apos FINAL perfeito, viraria SUCCESS")
    }
    run {
        val ws2 = listOf("nova", "fala")
        val stRule = StreamState()
        drive(stRule, inp(ws2, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(ws2)))
        val stMut = StreamState()
        drive(stMut, inp(ws2, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(ws2), mutant = Mutant.CEILING_CONFIRMS_COMMITTED))
        val ok = stRule.committedText() == "" && stRule.forcedText() == "nova fala" && stMut.committedText().isNotEmpty()
        h.chk("M-teto-confirma-committed", "MUTANTE", "regra: committed vazio; mutante confirma (detectado)", "regra committed=${stRule.committedText()} forced=${stRule.forcedText()}; mutante committed=${stMut.committedText()}", ok, note = "executa a baseline insegura como mutante explicito")
    }
}

// ---------------- SIMS ----------------
data class SimExpected(val janela: Double, val lag: Double, val conf: Int, val nao: Int, val spoolMiB: Double, val term: String, val catchup: Int, val passes: Int)

val simExpected = mapOf(
    "S-90s-FAST-SEGMENT" to SimExpected(11.1, 1.25, 181, 0, 0.0, "SUCCESS", 0, 88),
    // ASW6B §1.1(b): o dedupe do contrato passa a valer no nível efetivo NONE;
    // as 15 confirmações duplicadas deixam de entrar em COMMITTED. `nao` e os
    // demais campos não mudam (nenhuma palavra-meta perdida).
    "S-90s-FAST-NONE" to SimExpected(16.0, 24.15, 87, 98, 27.222, "PARTIAL", 3, 31), // ASW1S v2: NONE mantem comportamento ASW1R (spans ficticios; SS2.5 nao aplica)
    "S-90s-SLOW-SEGMENT" to SimExpected(32.0, 14.15, 177, 4, 7.886, "PARTIAL", 0, 16), // ASW1W SS2.2/2.3: teto retem loop/presenca-sem-token e adia ate 32s (antes ASW1T/ASW1V: 16.0/10.05/123/58/18)
    "S-90s-SLOW-NONE" to SimExpected(16.0, 30.9, 66, 118, 23.926, "PARTIAL", 2, 14), // ASW6B §1.1(b): conf 82->66 (dedupe NONE); ASW1S v2: idem (NONE = ASW1R)
    "S-300s-FAST-SEGMENT" to SimExpected(11.1, 1.25, 607, 0, 0.0, "SUCCESS", 0, 296),
    "S-300s-FAST-NONE" to SimExpected(16.0, 44.25, 211, 400, 131.714, "PARTIAL", 8, 142), // ASW6B §1.1(b): conf 226->211 (dedupe NONE); ASW1S v2: idem
    "S-300s-SLOW-SEGMENT" to SimExpected(32.0, 160.16, 502, 105, 74.052, "PARTIAL", 1, 41), // ASW1W SS2.2/2.3: idem (antes ASW1T/ASW1V: 16.0/10.05/117/490/56)
    "S-300s-SLOW-NONE" to SimExpected(16.0, 78.75, 181, 429, 131.592, "PARTIAL", 4, 54), // ASW6B §1.1(b): conf 197->181 (dedupe NONE); ASW1S v2: idem
)

val simTraces = mutableListOf<Pair<String, SimResult>>()

fun fmtSim(s: SimResult): String =
    "janela=${s.maxJanelaS} lag=${s.lagPicoS} conf=${s.committedPalavras}/${s.verdadePalavras} nao=${s.palavrasVerdadeNaoComitadas} ringB=${s.peakRingBytes} spoolMiB=${"%.3f".format(s.peakSpoolMiB)} spoolB=${s.peakSpoolBytes} term=${s.terminal} catchup=${s.catchupEventos} passes=${s.passes} lac=${s.lacunasCobertura} rep=${s.repeatedSamples} dreno=${"%.2f".format(s.tempoDrenoDecodesS)} resid=${"%.2f".format(s.tempoResiduoCompletoS)} wsSemTrim=${s.wsAvancosSemTrim} pubAntes=${s.publishesAntesDoFimDecode} firstCeil=${s.firstCeilingS} pendAgeMax=${"%.2f".format(s.maxPendingAgeS)} firstVis=${s.firstVisibleS} firstConf=${s.firstConfirmedS} maxSemAvancoConf=${"%.2f".format(s.maxSemAvancoConfirmadoS)} revisoes=${s.revisoesProvisorias} unresExit=${s.unresolvedExit} unresTot=${s.naoResolvidasDescartadas} sep=${s.schedSeparatedWords} def=${s.schedDeferredAdvances} varDrop=${s.bridgeVariantHeadDropped} fbRej=${s.bridgeFallbackSpanRejected} realignRej=${s.realignSpanRejected} posRej=${s.positionalSpanRejected} tieRes=${s.bandedTieSpanResolved} holdSep=${s.holdCeilingSeparatedWords} susp=${s.criticalSuspects} dup=${s.dupCommitDropped} edge=${s.closureEdgeResolved} sepInel=${s.schedSepIneligible} sepDup=${s.schedDupSkipped}"

fun casoSims(h: Harness) {
    for (dur in listOf(90, 300)) for (prof in listOf("FAST", "SLOW")) for (lvl in listOf("SEGMENT", "NONE")) {
        val id = "S-${dur}s-$prof-$lvl"
        val exp = simExpected.getValue(id)
        val s = simulate(dur.toDouble(), prof, lvl, SimOptions(legacyAccounting = true, publishAtDecodeEnd = false))
        val ok = s.maxJanelaS == exp.janela && s.lagPicoS == exp.lag && s.committedPalavras == exp.conf &&
            s.palavrasVerdadeNaoComitadas == exp.nao && kotlin.math.abs(s.peakSpoolMiB - exp.spoolMiB) < 0.0005 &&
            s.terminal == exp.term && s.catchupEventos == exp.catchup && s.passes == exp.passes &&
            s.lacunasCobertura == 0 && s.lostAmostras == 0L && s.filaPico == 1
        h.chk(id, "SIM", "ASW0B SS7 exato (janela/lag/conf/spoolMiB/term/catchup/passes)", fmtSim(s), ok, layer = "sim-legado-x32", note = "reproducao fiel do runner ASW0B (fator 32 + publish no inicio)")
        val sc = simulate(dur.toDouble(), prof, lvl)
        simTraces.add(id.replaceFirst("S-", "SIMC-") to sc)
        val expC = exp
        val okc = sc.committedPalavras == expC.conf && sc.palavrasVerdadeNaoComitadas == expC.nao &&
            sc.terminal == exp.term && sc.lacunasCobertura == 0 && sc.lostAmostras == 0L &&
            sc.lagPicoS >= exp.lag && sc.publishesAntesDoFimDecode == 0 && (exp.spoolMiB == 0.0 || sc.peakSpoolBytes > 0)
        h.chk("SIMC-${dur}s-$prof-$lvl", "SIM", "mesmo comportamento do legado; contabilidade x2 exata; publish>=fim-decode", fmtSim(sc), okc, layer = "sim-corrigido-jvm", note = "spoolB=${sc.peakSpoolBytes} (${"%.3f".format(Pcm.mbDecimal(sc.peakSpoolBytes))} MB decimal / ${"%.3f".format(sc.peakSpoolMiB)} MiB) vs legado ${exp.spoolMiB} MiB inflado")
    }
    run {
        val s = simulate(90.0, "FAST", "SEGMENT", SimOptions(continuous = true))
        simTraces.add("SIMX-CONTINUA-90s-FAST-SEGMENT" to s)
        // ASW1U SS2.3/SS2.4 (mudanca de expectativa documentada): o episodio de teto
        // adia e a janela cresce ate 32s; resolvido por acordo/trim sem forced nem
        // unresolved, o latch de teto limpa e o terminal eh SUCCESS integral.
        // Antiga (ASW1T): PARTIAL honesto no teto, janela==16.0, conf 199/199.
        val ok = s.terminal == "SUCCESS" && s.maxJanelaS == 32.0 && s.committedPalavras == s.verdadePalavras &&
            s.forcadoPalavras == 0 && s.naoResolvidasDescartadas == 0 && s.ceilingDeferred >= 1 &&
            s.lacunasCobertura == 0 && s.lostAmostras == 0L && s.firstCeilingS != null
        h.chk("SIMX-CONTINUA-90s-FAST-SEGMENT", "SIM", "SUCCESS integral apos adiamento de teto (ASW1U: janela 32s, deferred>=1, sem forced/unresolved)", fmtSim(s), ok, layer = "sim-corrigido-jvm", note = "mudanca ASW1U SS2.3/SS2.4: teto adia e latch limpa ao resolver (antes: PARTIAL latchado em 16s); divergencia original: trim SEGMENT sem fronteira fechada coberta")
    }
    run {
        val s = simulate(90.0, "FAST", "SEGMENT", SimOptions(burstWindowS = 30.0 to 50.0, burstMultiplier = 3.0))
        simTraces.add("SIMX-BURST-90s-FAST-SEGMENT" to s)
        h.chk("SIMX-BURST-90s-FAST-SEGMENT", "SIM", "recupera: SUCCESS integral apos rajada 3x (30-50s)", fmtSim(s), s.terminal == "SUCCESS" && s.committedPalavras == s.verdadePalavras && s.lacunasCobertura == 0, layer = "sim-corrigido-jvm", note = "governador/step + trim drenam a rajada sem catch-up")
    }
    run {
        val s = simulate(90.0, "FAST", "WORD", SimOptions())
        simTraces.add("SIMX-WORDSINT-90s-FAST" to s)
        val ok = s.lacunasCobertura == 0 && s.lostAmostras == 0L && s.committedPalavras > 0 && s.publishesAntesDoFimDecode == 0 && s.terminal in setOf("SUCCESS", "PARTIAL")
        h.chk("SIMX-WORDSINT-90s-FAST", "SIM", "WORD sintetico: cobertura completa, sem falso sucesso", fmtSim(s), ok, layer = "sim-corrigido-jvm", note = "WORD so sintetico ate prova por motor (ASW0B SS8/SS9)")
    }
}

// ---------------- ADAPTADORES ----------------
fun casoAdaptadores(h: Harness) {
    run {
        val req = EngineProfile("whisper.cpp", "large-v3-turbo", "WORD", wordTimesProven = false)
        val segs = wordSegs(listOf("a", "b"))
        val lvl = effectiveProfileLevel(req, segs, 0, 8000 * 16)
        val req2 = req.copy(wordTimesProven = true)
        val lvl2 = effectiveProfileLevel(req2, segs, 0, 8000 * 16)
        h.chk("ADAPT-01-nivel-tempos-por-motor", "ADAPTADOR", "WORD sem prova rebaixa SEGMENT; com prova WORD", "semProva=$lvl comProva=$lvl2", lvl == "SEGMENT" && lvl2 == "WORD", note = "WORD NM nas seams atuais (ASW0B SS8)")
    }
    run {
        val avail = listOf(EngineProfile("onnxruntime", "base", "SEGMENT"))
        val req = EngineProfile("onnxruntime", "small", "SEGMENT")
        val rej = resolveProfile(req, avail, userAcceptedAlternative = false)
        val ace = resolveProfile(req, avail, userAcceptedAlternative = true)
        h.chk("ADAPT-02-sem-troca-silenciosa", "ADAPTADOR", "recusa: effective=null; aceita explicita registra alt", "rej=${rej.effective}/${rej.note}; ace=${ace.effective?.model}", rej.effective == null && ace.effective?.model == "base" && ace.requested.model == "small")
    }
    run {
        val models = listOf("tiny", "base", "small", "large-v3-turbo")
        val engines = listOf("whisper.cpp", "onnxruntime")
        var ok = true
        for (e in engines) for (m in models) {
            for (lvl in listOf("NONE", "SEGMENT")) {
                val p = EngineProfile(e, m, lvl)
                val r = resolveProfile(p, listOf(p), userAcceptedAlternative = false)
                if (r.effective == null) ok = false
            }
        }
        h.chk("ADAPT-03-preserva-modelos-motores", "ADAPTADOR", "Tiny/Base/Small/Large x cpp/ORT x NONE/SEGMENT resolvidos", "ok=$ok", ok, note = "diretriz permanente: sem eleger default nesta etapa")
    }
    run {
        // DEF-ORT-004: loop "o que e o que e..." sinalizado em <=4 repeticoes; teto 195 (HTP, parecer 1.3)
        val loopWords = mutableListOf<Word>()
        repeat(5) { for (w in listOf("o", "que", "é")) loopWords.add(Word(w, Contract.norm(w), 0, 0, 0)) }
        val reps = LoopGuard.repetitionsUntilSuspect(loopWords)
        val onset = Contract.loopRegion(loopWords)
        val bigPrompt = (0 until 250).map { Word("t$it", "t$it", 0, 0, 0) }
        val capped = applyTokenCeiling(bigPrompt, 195)
        h.chk("ADAPT-04-loop-def-ort-004-e-teto-195", "ADAPTADOR", "loop sinalizado rep<=4; teto 195 corta", "reps=$reps onset=$onset aceitas=${capped.acceptedWords.size} hit=${capped.ceilingHit}", reps in 3..4 && onset != null && capped.acceptedWords.size == 195 && capped.ceilingHit, note = "capacidades sinteticas de teste, exceto 195 do parecer")
    }
    run {
        val ok = LevelGate.classify(-50.0) == SignalClass.SILENCE &&
            LevelGate.classify(-46.0) == SignalClass.LOW_SPEECH &&
            LevelGate.classify(-48.0) == SignalClass.INDETERMINATE &&
            LevelGate.classify(-60.0) == SignalClass.SILENCE && LevelGate.classify(-40.0) == SignalClass.LOW_SPEECH
        h.chk("ADAPT-05-sinal-simulado-silencio-baixa", "ADAPTADOR", "-50 silencio; -46 fala baixa; -48 indeterminado", "ok=$ok", ok, note = "sem calibracao acustica; indistinguivel fica explicito, nao usa oraculo")
    }
    run {
        val stLow = StreamState(); seedPrev(stLow, listOf("fala", "baixa", "aqui"))
        drive(stLow, inp(listOf("fala", "baixa", "aqui", "ok"), 0, 9000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg("fala baixa aqui ok", 0, 8000)), pad = true))
        val tLow = finalize(stLow)
        val stSil = StreamState()
        repeat(2) { drive(stSil, inp(emptyList(), 0, 8000, Reason.STREAMING, "SEGMENT", segments = emptyList())) }
        drive(stSil, inp(emptyList(), 0, 9000, Reason.FINAL_STOP, "SEGMENT", segments = emptyList(), pad = true))
        val tSil = finalize(stSil)
        h.chk("ADAPT-06-fala-baixa-x-silencio-simulados", "ADAPTADOR", "baixa(-46dBFS sint.): progride; silencio(-50): NO_SPEECH", "baixa term=$tLow committed=${stLow.committedText()}; silencio term=$tSil stall=${stSil.stall}", "ok" in stLow.committedText() && tSil == "NO_SPEECH", note = "sinais sinteticos rotulados; nao eh prova acustica")
    }
}

// ---------------- PROPRIEDADES (>=100 deterministicas) ----------------
class Lcg(seed: Long) {
    private var x = seed
    fun next(n: Int): Int { x = (1103515245L * x + 12345L) and 0x7fffffffL; return (x % n).toInt() }
}

fun casoPropriedades(h: Harness) {
    val vocab = listOf("o", "laudo", "foi", "arquivado", "nao", "pagou", "doze", "vinte", "ontem", "cedo", "aqui", "fala")
    val rng = Lcg(20261213L)
    for (seq in 1..120) {
        val st = StreamState(generation = 1)
        val problems = mutableListOf<String>()
        val nPass = 6 + rng.next(9)
        var lastWords: List<String> = emptyList()
        for (pIdx in 0 until nPass) {
            val last = pIdx == nPass - 1
            val words: List<String> = when {
                pIdx == 0 || lastWords.isEmpty() -> {
                    val n = 3 + rng.next(5)
                    List(n) { vocab[rng.next(vocab.size)] }
                }
                rng.next(5) == 0 -> lastWords + lastWords.take(2) // repeticao/loop ocasional
                rng.next(4) == 0 -> lastWords.mapIndexed { i, w -> if (i == 1) vocab[rng.next(vocab.size)] else w }
                rng.next(6) == 0 -> lastWords.drop(1)
                else -> lastWords + vocab[rng.next(vocab.size)]
            }
            lastWords = words
            val level = if (rng.next(4) == 0) "NONE" else "SEGMENT"
            val segs = if (level == "NONE") emptyList() else listOf(seg(words.joinToString(" "), 0, 7000))
            val commBefore = st.committedText()
            drive(st, inp(words, 0, 8000, if (last) Reason.FINAL_STOP else Reason.STREAMING, level, segments = segs, pad = last))
            // I1: prefixo publicado nunca reescrito
            val pubs = st.published
            for (i in 1 until pubs.size) {
                val a = pubs[i - 1]; val b = pubs[i]
                if (a.isNotEmpty() && !(b == a || b.startsWith("$a "))) problems.add("prefixo-reescrito passo $pIdx")
            }
            if (!st.committedText().startsWith(commBefore)) problems.add("committed-enärcolheu passo $pIdx")
            if (st.stall < 0) problems.add("stall-negativo")
        }
        val t1 = finalize(st); val t2 = finalize(st)
        if (st.terminalCount != 1 || t1 != t2) problems.add("terminal-duplicado")
        if (t1 == "SUCCESS" && (st.everForced || st.unresolvedDropped > 0 || st.lostSamples > 0 || st.pendingDiv.isNotEmpty())) problems.add("falso-success")
        val exp = exportRecord(st, t1)
        if (exp.committedText != st.committedText()) problems.add("export-diverge")
        if (exp.integral != (t1 == "SUCCESS")) problems.add("integral-diverge")
        for ((a, b) in st.analysed) if (b <= a || a < 0) problems.add("intervalo-analysed-invalido")
        val ok = problems.isEmpty()
        h.chk("PROP-%03d".format(seq), "PROPRIEDADE", "I1 prefixo + terminal honesto + export coerente", if (ok) "term=$t1 committedN=${st.committed.size} forçadoEv=${st.forcedEvents}" else problems.joinToString(";"), ok, layer = "propriedade-deterministica", note = "LCG seed 20261213 seq=$seq passes=$nPass")
    }
}

// ---------------- REPRO ----------------
fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { md.update(it.readBytes()) }
    return md.digest().joinToString("") { "%02x".format(it) }
}

fun casoRepro(h: Harness, reproPath: String?) {
    val pin = "ceb614b54c9cc603652a812b8320d8365de118ec822c098d196d3d11ed18329b"
    val candidates = listOfNotNull(
        reproPath,
        "../asw0b-contrato-normativo-20261213/resultados/resultados-asw0b.json",
        "D:\\Projetos\\SIG\\docs\\especialista\\whisper\\testes\\evidencias\\asw0b-contrato-normativo-20261213\\resultados\\resultados-asw0b.json",
    )
    val found = candidates.firstOrNull { File(it).exists() }
    if (found == null) {
        h.chk("REPRO-asw0-por-caso", "REPRO", "reproducao ASW0B 51/51 selada", "arquivo nao localizado (passe o caminho como arg)", false, layer = "verificacao-reproducao")
        return
    }
    val hash = sha256Hex(File(found))
    h.chk("REPRO-asw0-por-caso", "REPRO", "resultados-asw0b.json sha256 = selo ceb614b5... (87 PASS, REPRO 51 iguais)", "sha256=$hash em $found", hash == pin, layer = "verificacao-reproducao", note = "reexecucao Python em copia E: ASW0B total=87 FAIL=[] (log arquivado); JVM confere o selo por hash")
}

fun jsonEscape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")


// ---------------- ASW1R (revisao da confirmacao, SS1/SS3 do prompt) ----------------
fun casoAsW1R(h: Harness) {
    run {
        val st = StreamState()
        drive(st, inp(listOf("Sabo", "de", "mim"), 0, 8000))
        val curr = listOf("sabado", "de", "mim", "aberto")
        drive(st, inp(curr, 0, 8000))
        val r3 = drive(st, inp(curr, 0, 8000))
        drive(st, inp(curr, 0, 8000))
        val prov = st.pendingDiv.size + st.prevTail.size
        h.chk("ASW1R-01-acordo-local-apos-revisao", "ASW1R", "pass3 k=3 delta=[sabado de mim]; provisorio limitado", "k=${r3.kCommit} delta=${r3.delta} prov=$prov", r3.kCommit == 3 && "sabado" in r3.delta && prov <= curr.size, note = "SS3.1 LocalAgreement-2 apos ponte")
    }
    run {
        val st = StreamState()
        val r = drive(st, inp(listOf("sabado", "de", "manha"), 0, 3000, segments = listOf(seg("sabado de manha", 0, 30000))))
        h.chk("ASW1R-02-borda-t1-overshoot", "ASW1R", "SEGMENT (clamp de borda, sem rebaixar)", "level=${r.level} overshoot=${st.segEdgeOvershoot}", r.level == "SEGMENT" && st.segEdgeOvershoot >= 1, note = "SS3.3 tolerancia de borda pre-registrada")
        val st2 = StreamState()
        val r2 = drive(st2, inp(listOf("a", "b"), 0, 8000, segments = listOf(seg("a", 0, 1000), seg("b", 960, 2000))))
        h.chk("ASW1R-02b-sobreposicao-40ms", "ASW1R", "SEGMENT (overlap <=120ms)", "level=${r2.level}", r2.level == "SEGMENT", note = "SS3.3 EDGE_TOL_MS=120")
        val st3 = StreamState()
        val r3 = drive(st3, inp(listOf("a", "b"), 0, 8000, segments = listOf(seg("a", 5000, 4000))))
        h.chk("ASW1R-02c-tempo-invalido-rebaixa", "ASW1R", "NONE (t1<=t0 continua invalido)", "level=${r3.level} rej=${st3.segRejectionCounts}", r3.level == "NONE" && st3.segRejectionCounts.containsKey("INVALID_SPAN"), note = "SS3.3 invalido de verdade rebaixa")
    }
    run {
        val st = StreamState()
        val w = (0 until 10).map { "w$it" }
        val r = drive(st, inp(w, 0, 17000, segments = listOf(seg(w.subList(0, 5).joinToString(" "), 0, 9000), seg(w.subList(5, 10).joinToString(" "), 9000, 17000))))
        h.chk("ASW1R-03-teto-segmento-longo-12s", "ASW1R", "5 forcadas (alvo 12s); nao bloqueado", "forced=${r.deltaForced} blocked=${st.ceilingBlocked} trimMs=${r.trim?.div(16)}", r.deltaForced.size == 5 && !st.ceilingBlocked, note = "SS3.4 alvo SEGMENT 12s (distribuicao real)")
    }
    run {
        val st = StreamState()
        drive(st, inp(listOf("[MÚSICA]", "fala", "aqui"), 0, 8000, Reason.FINAL_STOP, segments = listOf(seg("[MÚSICA] fala aqui", 0, 7000)), pad = true))
        val term = finalize(st)
        h.chk("ASW1R-04-anotacao-filtrada-contada", "ASW1R", "committed=fala aqui; filtrada>=1", "committed=${st.committedText()} filtradas=${st.nonSpeechFiltered} term=$term", st.committedText() == "fala aqui" && st.nonSpeechFiltered >= 1, note = "SS3.5 anotacoes nao faladas fora antes de confirmar")
        val st2 = StreamState()
        drive(st2, inp(listOf("[MÚSICA]"), 0, 8000, Reason.FINAL_STOP, segments = listOf(seg("[MÚSICA]", 0, 7000)), pad = true))
        val t2 = finalize(st2)
        h.chk("ASW1R-04b-silencio-musica-NO_SPEECH", "ASW1R", "NO_SPEECH", "term=$t2 committed=${st2.committedText()}", t2 == "NO_SPEECH" && st2.committed.isEmpty(), note = "SS3.5 F-SILENCIO")
    }
    run {
        val pcm = ShortArray(48000)
        for (i in 0 until 32000) pcm[i] = 164
        val ev = asw1rVadEvidence(pcm, 0, 48000)
        val cobreFala = ev.any { it.startSample <= 0 && it.endSample >= 32000 }
        val cobrePausa = ev.any { it.startSample <= 32000 && it.endSample >= 48000 }
        h.chk("ASW1R-05-vad-adaptativo-fala-baixa", "ASW1R", "nao cobre fala -46dBFS; cobre zeros", "evid=$ev", !cobreFala && cobrePausa, note = "SS3.5 piso adaptativo + teto -48dBFS")
    }
    run {
        val st = StreamState()
        seedPrev(st, listOf("um", "dois", "tres", "quatro", "cinco"))
        val r = drive(st, inp(listOf("cinco", "seis"), 6000, 8000, segments = listOf(seg("cinco seis", 0, 1000))))
        drive(st, inp(listOf("cinco", "seis"), 6000, 9000, Reason.FINAL_STOP, segments = listOf(seg("cinco seis", 0, 2000)), pad = true))
        val term = finalize(st)
        h.chk("ASW1R-06-omissao-sai-da-janela", "ASW1R", "unresolved=4 (audio saiu); PARTIAL", "unres=${st.unresolvedDropped} delta=${r.delta} term=$term", st.unresolvedDropped == 4 && "cinco" in r.delta && term == "PARTIAL", note = "SS3.2 perda so quando o audio sai sem confirmar")
    }
    run {
        val st = StreamState()
        seedPrev(st, listOf("sabo", "de", "mim", "agora", "mesmo"))
        drive(st, inp(listOf("sabado", "de", "mim", "agora", "mesmo", "depois"), 0, 9000, Reason.FINAL_STOP, segments = listOf(seg("sabado de mim agora mesmo depois", 0, 8000)), pad = true))
        val term = finalize(st)
        h.chk("ASW1R-07-fecho-substituicao-mesma-posicao", "ASW1R", "unresolved=0; SUCCESS; revisao por substituicao>=1", "unres=${st.unresolvedDropped} term=$term rev=${st.revisedBySubstitution} committed=${st.committedText()}", st.unresolvedDropped == 0 && term == "SUCCESS" && st.revisedBySubstitution >= 1, note = "SS3.2 substituicao na mesma posicao eh revisao")
        val st2 = StreamState()
        seedPrev(st2, listOf("o", "laudo", "foi", "arquivado", "agora"))
        drive(st2, inp(listOf("o", "foi", "arquivado", "agora"), 0, 9000, Reason.FINAL_STOP, segments = listOf(seg("o foi arquivado agora", 0, 8000)), pad = true))
        val t2 = finalize(st2)
        h.chk("ASW1R-07b-fecho-omissao-deslocada", "ASW1R", "unresolved>=1; PARTIAL (omissao detectada no fecho)", "unres=${st2.unresolvedDropped} term=$t2", st2.unresolvedDropped >= 1 && t2 == "PARTIAL", note = "SS3.2 deslocamento sem evidencia/silencio conta perda; E3/R2.15 preservados")
    }
    run {
        fun cenario(mut: Mutant): Int {
            val st = StreamState()
            drive(st, inp(listOf("Sabo", "de", "mim"), 0, 8000))
            return drive(st, inp(listOf("sabado", "de", "mim", "aberto"), 0, 8000, mutant = mut)).kCommit
        }
        val regra = cenario(Mutant.NONE); val mut = cenario(Mutant.CONFIRMS_WITHOUT_AGREEMENT)
        h.chk("ASW1R-M1-confirmar-sem-acordo", "ASW1R-MUTANTE", "regra k=0 na revisao; mutante k>0", "regra=$regra mutante=$mut", regra == 0 && mut > 0, note = "mutante novo: confirmar sem acordo local")
        fun cenario2(mut: Mutant): List<String> {
            val st = StreamState()
            drive(st, inp(listOf("a", "b", "c"), 0, 8000))
            return drive(st, inp(listOf("a", "b", "c", "d"), 0, 9000, mutant = mut)).delta
        }
        val dR = cenario2(Mutant.NONE); val dM = cenario2(Mutant.CONFIRMS_LAST_WORD)
        h.chk("ASW1R-M2-confirmar-ultima-palavra", "ASW1R-MUTANTE", "regra nao confirma d; mutante confirma", "regra=$dR mutante=$dM", "d" !in dR && "d" in dM, note = "mutante novo: guarda de cauda")
        fun cenario3(mut: Mutant): Pair<String, Boolean> {
            val st = StreamState()
            drive(st, inp(listOf("o", "laudo", "foi"), 0, 8000))
            drive(st, inp(listOf("o", "laudo", "foi", "arquivado"), 0, 9000))
            val before = st.committedText()
            drive(st, inp(listOf("mudou", "laudo", "foi", "arquivado", "agora"), 0, 10000, mutant = mut))
            val prefixOk = st.published.zipWithNext().all { (a, b) -> a.isEmpty() || b == a || b.startsWith("$a ") }
            return (before) to prefixOk
        }
        val pubR = cenario3(Mutant.NONE); val pubM = cenario3(Mutant.COMMITTED_REWRITE)
        h.chk("ASW1R-M3-reescreve-committed", "ASW1R-MUTANTE", "regra: prefixo publicado intacto; mutante reescreve", "regraPrefixoOk=${pubR.second} mutantePrefixoOk=${pubM.second}", pubR.second && !pubM.second, note = "mutante novo: reescrita de COMMITTED detectavel no publicado")
    }
    run {
        val st = StreamState()
        val a9 = Word("a9", "a9", 0, 7000L * 16, 8000L * 16)
        st.committed.add(a9.copy()); st.committedInWindow.add(a9.copy()); st.published.add("a9")
        val r1 = drive(st, inp(listOf("b0", "b1", "b2"), 7600, 11600, segments = listOf(seg("b0 b1 b2", 0, 3000))))
        val r2 = drive(st, inp(listOf("b0", "b1", "b2"), 7600, 11600, segments = listOf(seg("b0 b1 b2", 0, 3000))))
        h.chk("ASW1R-09-ponte-borda-pos-trim", "ASW1R", "libera ponte de borda; confirma b0 no acordo seguinte", "held1=${r1.heldShort} delta2=${r2.delta} released=${st.bridgeEdgeReleased} committed=${st.committedText()}", !r1.heldShort && "b0" in r2.delta && st.bridgeEdgeReleased >= 1, note = "diagnostico real N1-A seq11+: janela pos-trim nao reemite palavra retida")
    }
    run {
        val st = StreamState()
        drive(st, inp(listOf("a", "b", "c", "d"), 0, 8000, segments = listOf(seg("a b c d", 0, 2000))))
        drive(st, inp(listOf("a", "b", "c", "d", "e"), 0, 8000, segments = listOf(seg("a b c d e", 0, 2400))))
        val r = drive(st, inp(listOf("z1", "z2", "e", "f"), 1600, 9600, segments = listOf(seg("z1 z2 e f", 0, 1600))))
        h.chk("ASW1R-10-realinha-prevtail-pos-trim", "ASW1R", "descarta prefixo ja commitado; delta=[e]", "delta=${r.delta} committed=${st.committedText()}", r.delta == listOf("e") && st.committedText() == "a b c d e", note = "diagnostico real: pos-trim hCurr repete contexto commitado antes de prevTail")
    }
    run {
        val st = StreamState()
        seedPrev(st, listOf("ele", "disse", "ponto", "final"))
        drive(st, inp(listOf("ele", "disse", "por", "final"), 0, 9000, Reason.FINAL_STOP, segments = listOf(seg("ele disse por final", 0, 8000)), pad = true))
        val term = finalize(st)
        h.chk("ASW1R-11-fecho-cauda-curta-substituicao", "ASW1R", "unresolved=0; SUCCESS (ponto->por na mesma posicao, ancora posicional)", "unres=${st.unresolvedDropped} term=$term committed=${st.committedText()}", st.unresolvedDropped == 0 && term == "SUCCESS" && st.committedText() == "ele disse por final", note = "diagnostico real N1-A seq49/50: cauda final curta sem ancora >=3")
    }
    run {
        val st = StreamState()
        seedPrev(st, listOf("Alburo", "alto", "para", "verificar"))
        drive(st, inp(listOf("Albair", "o", "alto", "para", "verificar", "agora"), 0, 9000, segments = listOf(seg("Albair o alto para verificar agora", 0, 8000))))
        drive(st, inp(listOf("Albair", "o", "alto", "para", "verificar", "agora"), 0, 10000, Reason.FINAL_STOP, segments = listOf(seg("Albair o alto para verificar agora", 0, 9000)), pad = true))
        val term = finalize(st)
        h.chk("ASW1R-12-fecho-substituicao-com-insercao", "ASW1R", "unresolved=0; SUCCESS (deslocamento de insercao nao eh omissao)", "unres=${st.unresolvedDropped} term=$term committed=${st.committedText()}", st.unresolvedDropped == 0 && term == "SUCCESS", note = "diagnostico real C4 seq25-27: Alburo->Albair o (insercao), nao omissao")
    }
    run {
        val a10 = (0 until 10).map { "a$it" }; val b3 = (0 until 3).map { "b$it" }
        val wtA = a10.mapIndexed { i, w -> seg(w, i * 800L, i * 800L + 800) }
        val wtB = b3.mapIndexed { i, w -> seg(w, 8000L + i * 1000, 9000L + i * 1000) }
        val st = StreamState()
        drive(st, inp(a10, 0, 9000, segments = listOf(seg(a10.joinToString(" "), 0, 8000))).copy(wordTimes = wtA))
        val r = drive(st, inp(a10 + b3, 0, 12000, segments = listOf(seg(a10.joinToString(" "), 0, 8000), seg(b3.joinToString(" "), 8000, 11000))).copy(wordTimes = wtA + wtB))
        h.chk("ASW1R-08-trim-token-em-segment", "ASW1R", "trim=6800ms (inicio token a9 -400ms)", "trimMs=${r.trim?.div(16)}", r.trim == 6800L * 16, note = "SS3.4 fronteira por token do motor em SEGMENT (vs 7600 sem token, R3.06)")
    }
}

// ---------------- ASW1S (seguranca/generalizacao, SS2 do prompt) ----------------
fun casoAsW1S(h: Harness) {
    // SS2.2: variante da mesma faixa nao duplica; mutante ponte-so-superficie duplica (detectado)
    run {
        fun cenario(mut: Mutant): StreamState {
            val st = StreamState()
            drive(st, inp(listOf("a", "promocao", "de", "flutando", "em", "microfone"), 0, 8000))
            drive(st, inp(listOf("a", "promocao", "de", "flutando", "no", "microfone", "aqui"), 0, 8000))
            val curr = listOf("a", "promocao", "de", "frutando", "em", "microfone", "aquele")
            drive(st, inp(curr, 0, 9000, mutant = mut))
            drive(st, inp(curr, 0, 9000, mutant = mut))
            return st
        }
        val stR = cenario(Mutant.NONE); val stM = cenario(Mutant.BRIDGE_SURFACE_ONLY)
        fun dupVar(st: StreamState): Boolean {
            val ws = st.committed
            for (i in ws.indices) for (j in i + 1 until ws.size) {
                val a = ws[i]; val b = ws[j]
                if (Contract.spanOverlapHalf(a, b) && Contract.isVariantOf(a.norm, b.norm)) return true
            }
            return false
        }
        h.chk("ASW1S-01-variante-mesma-faixa-nao-duplica", "ASW1S", "regra: sem frutando commitado e sem par variante sobreposto; mutante duplica", "regra=${stR.committedText()} dupR=${dupVar(stR)} mut=${stM.committedText()} dupM=${dupVar(stM)} dropped=${stR.bridgeVariantHeadDropped}", !dupVar(stR) && "frutando" !in stR.committed.map { it.surface } && dupVar(stM), note = "SS2.2 SS1.1: trilha N1-A seq15-21 destilada; mutante BRIDGE_SURFACE_ONLY")
    }
    // SS2.2: repeticao legitima (span posterior) nao eh descartada pelo realinhamento; mutante so-superficie descarta (detectado)
    run {
        fun cenario(mut: Mutant): Pair<Boolean, StreamState> {
            val st = StreamState()
            val z = Word("z", "z", 0, 8000L * 16, 9000L * 16)
            st.committed.add(z.copy()); st.committedInWindow.add(z.copy()); st.published.add("z")
            st.prevTail = listOf(
                Word("a", "a", 0, 14000L * 16, 15000L * 16), Word("b", "b", 0, 15000L * 16, 16000L * 16),
                Word("c", "c", 0, 16000L * 16, 17000L * 16), Word("d", "d", 0, 17000L * 16, 18000L * 16))
            val words = listOf("a", "b", "c", "x", "y", "a", "b", "c", "d")
            drive(st, inp(words, 9000, 19000, level = "WORD", segments = wordSegs(words, 0, 1000), mutant = mut))
            return (st.committed.any { it.surface == "a" && it.approxStartSample == 9000L * 16 }) to st
        }
        val (okR, stR) = cenario(Mutant.NONE); val (okM, _) = cenario(Mutant.REALIGN_SURFACE_ONLY)
        h.chk("ASW1S-02-repeticao-legitima-span-posterior", "ASW1S", "regra preserva 1a ocorrencia; mutante so-superficie descarta", "regraFirstA=$okR mutFirstA=$okM rej=${stR.realignSpanRejected} committed=${stR.committedText()}", okR && !okM, note = "SS2.2 SS1.2: mutante REALIGN_SURFACE_ONLY")
    }
    // SS2.3: numero critico bloqueia alem do span; mutante omissao-silenciosa confirma (detectado)
    run {
        fun cenario(mut: Mutant): Int {
            val st = StreamState()
            drive(st, inp(listOf("pagou", "doze", "reais", "ontem", "aqui"), 0, 8000))
            val curr = listOf("pagou", "vinte", "reais", "ontem", "aqui")
            drive(st, inp(curr, 0, 8000, mutant = mut))
            return drive(st, inp(curr, 0, 8000, mutant = mut)).kCommit
        }
        val kR = cenario(Mutant.NONE); val kM = cenario(Mutant.CRITICAL_SILENT_OMIT)
        h.chk("ASW1S-03-numero-critico-bloqueia", "ASW1S", "regra k2=0; mutante k2>0 (detectado)", "regra=$kR mutante=$kM", kR == 0 && kM > 0, note = "SS2.3: mutante CRITICAL_SILENT_OMIT (comportamento ASW1R)")
    }
    // SS2.3: silencio cobrindo o span resolve na hora, com registro SILENCE
    run {
        val st = StreamState()
        val pt = seedPrev(st, listOf("nao", "autorizou", "a", "entrada", "ontem"))
        val ev = listOf(Evidence.silence(pt[0].approxStartSample, pt[0].approxEndSample))
        val r = drive(st, inp(listOf("autorizou", "a", "entrada", "ontem", "cedo"), 0, 8000, evidence = ev))
        h.chk("ASW1S-04-critico-silencio-registra", "ASW1S", "k>0; discarded>=1; suspeito SILENCE registrado", "k=${r.kCommit} disc=${st.discardedWithEvidence} susp=${st.criticalSuspects}", r.kCommit > 0 && st.discardedWithEvidence >= 1 && st.criticalSuspects.any { it.norm == "nao" && it.via == "SILENCE" }, note = "SS2.3: evidencia de faixa resolve; sumico com rastro")
    }
    // SS2.3: reaparecimento do token resolve o watch sem suspeito
    run {
        val st = StreamState()
        drive(st, inp(listOf("nao", "autorizou", "a", "entrada", "ontem"), 0, 8000))
        val semNao = listOf("autorizou", "a", "entrada", "ontem", "cedo")
        drive(st, inp(semNao, 0, 8000))
        val comNao = listOf("nao") + semNao
        drive(st, inp(comNao, 0, 8000))
        drive(st, inp(comNao, 0, 8000))
        h.chk("ASW1S-05-critico-reaparece-sem-suspeito", "ASW1S", "nao commitado; nenhum suspeito", "committed=${st.committedText()} susp=${st.criticalSuspects}", "nao" in st.committed.map { it.surface } && st.criticalSuspects.isEmpty(), note = "SS2.3: oscilacao do decoder NAO eh omissao assentada")
    }
    // SS2.3: fechamento sem o token critico registra suspeito FINAL_STOP + unresolved
    run {
        val st = StreamState()
        drive(st, inp(listOf("nao", "autorizou", "a", "entrada", "ontem"), 0, 8000))
        drive(st, inp(listOf("autorizou", "a", "entrada", "ontem", "cedo"), 0, 8000))
        drive(st, inp(listOf("autorizou", "a", "entrada", "ontem", "cedo"), 0, 9000, Reason.FINAL_STOP, segments = listOf(seg("autorizou a entrada ontem cedo", 0, 8000)), pad = true))
        val term = finalize(st)
        h.chk("ASW1S-06-critico-fecho-registra", "ASW1S", "unresolved>=1; suspeito FINAL_STOP; PARTIAL", "unres=${st.unresolvedDropped} term=$term susp=${st.criticalSuspects}", st.unresolvedDropped >= 1 && term == "PARTIAL" && st.criticalSuspects.any { it.norm == "nao" && it.via == "FINAL_STOP" }, note = "SS2.3: nenhum nao some sem rastro (R2.15 estendido)")
    }
    // SS2.4: empate de ponte no FINAL desempata por span (pool pequeno pos-trim)
    run {
        val st = StreamState()
        val pool = listOf(
            Word("tudo", "tudo", 0, 45290L * 16, 45680L * 16),
            Word("certo", "certo", 0, 45680L * 16, 46168L * 16),
            Word("por", "por", 0, 46168L * 16, 46460L * 16))
        for (w in pool) { st.committed.add(w.copy()); st.committedInWindow.add(w.copy()) }
        st.published.add(st.committedText())
        st.prevTail = listOf(Word("Prois.", "prois", 0, 46693L * 16, 47248L * 16))
        drive(st, inp(listOf("Tudo", "certo,", "Prois."), 45768, 51040, Reason.FINAL_STOP, "WORD", segments = listOf(seg("Tudo certo, Prois.", 0, 1480)), pad = true))
        val term = finalize(st)
        h.chk("ASW1S-07-tie-ponte-final-por-span", "ASW1S", "SUCCESS; tie resolvido por span; Prois commitado uma vez", "term=$term tieRes=${st.bandedTieSpanResolved} amb=${st.ambiguousBridge} committedFim=${st.committedText().takeLast(30)}", term == "SUCCESS" && st.bandedTieSpanResolved >= 1 && !st.ambiguousBridge && st.committed.count { it.norm == "prois" } == 1, note = "SS2.4: diagnostico N1-B WORD FINAL pool=3 cortes 2x3")
    }
    // SS2.5: hold no teto separa provisorio em forced[] e trima (nao trava)
    run {
        val st = StreamState()
        drive(st, inp(listOf("p1", "p2", "p3"), 0, 4000))
        drive(st, inp(listOf("p1", "p2", "p3"), 0, 4000))
        val xs = (1..12).map { "x$it" }
        val r = drive(st, inp(xs, 0, 17000, level = "WORD", segments = wordSegs(xs, 0, 1000)))
        h.chk("ASW1S-08-hold-teto-separa-e-trima", "ASW1S", "trim=2600ms; forced=[p3]; nao bloqueado", "trimMs=${r.trim?.div(16)} forced=${r.deltaForced} blocked=${st.ceilingBlocked}", r.trim == 2600L * 16 && r.deltaForced == listOf("p3") && !st.ceilingBlocked, note = "SS2.5: mecanismo C1 WORD seq16-19 (hold eterno -> separacao honesta)")
    }
    // SS2.5: agendador nunca avanca sobre provisorio sem contar (exit=0 apos correcao; NONE fora por spans ficticios)
    run {
        val s1 = simulate(90.0, "SLOW", "SEGMENT")
        val s2 = simulate(90.0, "FAST", "SEGMENT", SimOptions(continuous = true))
        h.chk("ASW1S-09-agendador-sem-exit-silencioso", "ASW1S", "unresolvedExit=0 nos dois cenarios de estresse SEGMENT", "slowSeg exit=${s1.unresolvedExit} sep=${s1.schedSeparatedWords} def=${s1.schedDeferredAdvances} unres=${s1.naoResolvidasDescartadas}; contFast exit=${s2.unresolvedExit} sep=${s2.schedSeparatedWords} def=${s2.schedDeferredAdvances}", s1.unresolvedExit == 0 && s2.unresolvedExit == 0, note = "SS2.5: adiar avanco ou separar em forced[] (C1/C5 unresolvedExit); NONE reportado com limite")
    }
    // SS2.1: verificador rejeita duplicacao por span (variante); vizinho legitimo sobreposto nao
    run {
        fun wms(surf: String, a: Long, b: Long) = Word(surf, Contract.norm(surf), 0, a * 16, b * 16)
        val recDup = VerifyRecord(
            committedIds = listOf(0, 1), forcedIds = emptyList(),
            committedSurfaces = listOf("flutando", "frutando"), forcedSurfaces = emptyList(),
            published = listOf("flutando", "flutando frutando"),
            terminal = "SUCCESS", terminalCount = 1,
            coverage = listOf(0L to 20000L * 16), capturedStart = 0, capturedEnd = 20000L * 16,
            oracleIds = listOf(0, 1), oracleSurfaces = listOf("flutando", "frutando"),
            exportCommittedText = "flutando frutando",
            committedWordsSpan = listOf(wms("flutando", 14808, 15560), wms("frutando", 15160, 15795)))
        val vDup = verifyRun(recDup)
        val recOk = recDup.copy(
            committedSurfaces = listOf("tudo", "lado,"), oracleSurfaces = listOf("tudo", "lado,"),
            published = listOf("tudo", "tudo lado,"), exportCommittedText = "tudo lado,",
            committedWordsSpan = listOf(wms("tudo", 12092, 12546), wms("lado,", 11898, 12367)))
        val vOk = verifyRun(recOk)
        h.chk("ASW1S-10-verificador-duplicacao-span", "ASW1S", "variante sobreposta REJEITA (DUPLICACAO_SPAN); vizinho legitimo aceita INTEGRAL", "dup=${vDup.reasons} okReasons=${vOk.reasons} okClass=${vOk.classification} ok=${vOk.ok}", !vDup.ok && "DUPLICACAO_SPAN" in vDup.reasons && vOk.ok && vOk.classification == "INTEGRAL", layer = "verificador", note = "SS2.1: oraculo por span no verificador; ruido de interpolacao entre vizinhos distintos nao eh duplicacao")
    }
}

// ---------------- ASW1T ----------------
fun casoAsW1T(h: Harness) {
    // ASW1T-01 (SS2.1): cauda do fechamento resolve por alinhamento/borda (destilado C1 tiny seq67)
    run {
        val st = StreamState()
        val prov = listOf(
            Triple("danos", 9325L, 9783L), Triple("materiais.", 9783L, 10700L),
            Triple("Foram", 10700L, 11154L), Triple("a", 11154L, 11245L), Triple("água.", 11245L, 11700L),
        )
        drive(st, inp(prov.map { it.first }, 60000, 72000, segments = prov.map { seg(it.first, it.second, it.third) }))
        val fin = listOf(
            Triple("materiais", 0L, 795L), Triple("foram", 795L, 1236L), Triple("adotadas", 1236L, 1943L),
            Triple("as", 1943L, 2120L), Triple("medidas", 2120L, 2738L), Triple("de", 2738L, 2915L),
            Triple("sinalização", 2915L, 3710L), Triple("liberal", 3710L, 4328L), Triple("ao", 4328L, 4505L),
            Triple("do", 4505L, 4681L), Triple("trecho.", 4681L, 5300L),
        )
        drive(st, inp(fin.map { it.first }, 69700, 75000, Reason.FINAL_STOP, segments = fin.map { seg(it.first, it.second, it.third) }, pad = true))
        val term = finalize(st)
        h.chk("ASW1T-01-fecho-cauda-alinhamento", "ASW1T", "unresolved=0; SUCCESS (cauda C1 por span, nao por indice)", "unres=${st.unresolvedDropped} tail=${st.unresolvedClosureTail} edge=${st.closureEdgeResolved} term=$term", st.unresolvedDropped == 0 && st.unresolvedClosureTail == 0 && term == "SUCCESS", note = "SS2.1: pares materiais/foram casados deslocados; a/agua revisadas; danos na borda truncada — prova por span com gap/centro")
    }
    // ASW1T-02 (SS2.1): pendingDiv + cauda distilados de C2 (relato/sobre/a/escrita x final)
    run {
        val st = StreamState()
        fun wAt(surf: String, aMs: Long, bMs: Long) = Word(surf, Contract.norm(surf), 0, aMs * 16, bMs * 16)
        st.prevTail = listOf(
            wAt("O", 56400, 56515), wAt("relato", 56517, 57222), wAt("sobre", 57222, 57810),
            wAt("a", 57810, 57927), wAt("escrita", 57927, 58750),
        )
        drive(st, inp(listOf("O", "Relatão", "sobre", "escrito", "xyz"), 49400, 59750,
            segments = listOf(seg("O", 7000, 7115), seg("Relatão", 7115, 7923), seg("sobre", 7923, 8410), seg("escrito", 8410, 9307), seg("xyz", 9307, 10000))))
        drive(st, inp(listOf("relatão", "sobre", "escrito", "\"3", "Rio", "final\""), 55000, 60000, Reason.FINAL_STOP,
            segments = listOf(seg("relatão", 156, 1250), seg("sobre", 1250, 2031), seg("escrito", 2031, 3125), seg("\"3", 3125, 3437), seg("Rio", 3437, 3906), seg("final\"", 3906, 5000)), pad = true))
        val term = finalize(st)
        h.chk("ASW1T-02-fecho-pending-e-cauda", "ASW1T", "unresolved=0; SUCCESS (pendingDiv e cauda por alinhamento/borda)", "unres=${st.unresolvedDropped} pend=${st.unresolvedClosurePending} tail=${st.unresolvedClosureTail} edge=${st.closureEdgeResolved} term=$term committedFim=${st.committedText().takeLast(30)}", st.unresolvedDropped == 0 && term == "SUCCESS", note = "SS2.1: relato/sobre com deriva de interpolacao entre janelas (gap pequeno vs comprimento), cauda coberta na borda")
    }
    // ASW1T-03 (SS2.1 guarda + mutante): palavra de borda SEM contraparte proxima continua unresolved; cura livre eh detectada
    run {
        fun cenario(mut: Mutant): Int {
            val st = StreamState()
            st.prevTail = listOf(Word("aa", "aa", 0, 7000L * 16, 8000L * 16), Word("bb", "bb", 0, 8000L * 16, 9000L * 16))
            drive(st, inp(listOf("zz"), 5000, 13000, Reason.FINAL_STOP, segments = listOf(seg("zz", 0, 1000)), pad = true, mutant = mut))
            return st.unresolvedDropped
        }
        val regra = cenario(Mutant.NONE); val mut = cenario(Mutant.POSITIONAL_FREE_CURE)
        h.chk("ASW1T-03-borda-sem-contraparte-e-mutante", "ASW1T", "regra unresolved>=1; mutante POSITIONAL_FREE_CURE unresolved=0 (detectado)", "regra=$regra mutante=$mut", regra >= 1 && mut == 0, note = "SS2.1: deslocamento sem contraparte no span continua unresolved (R2.15/E3); mutante cura sem prova")
    }
    // ASW1T-04 (SS2.2): separacao em massa de segmento longo nao separa; mutante SEPARATION_ALWAYS separa
    run {
        fun cenario(mut: Mutant): Int {
            val st = StreamState()
            val many = (0 until 74).map { "w$it" }
            drive(st, inp(many, 0, 12000, segments = listOf(seg(many.joinToString(" "), 0, 12000))))
            return separateUnconfirmedBefore(st, 10000L * 16, "teste", mut)
        }
        val regra = cenario(Mutant.NONE); val mut = cenario(Mutant.SEPARATION_ALWAYS)
        val stShort = StreamState()
        drive(stShort, inp(listOf("aa", "bb", "cc"), 0, 8000, segments = listOf(seg("aa bb cc", 0, 3000))))
        val movedShort = separateUnconfirmedBefore(stShort, 4000L * 16)
        h.chk("ASW1T-04-separacao-elegivel-bulk", "ASW1T", "regra bulk=0 e curto=3; mutante SEPARATION_ALWAYS bulk>0 (detectado)", "regraBulk=$regra mutanteBulk=$mut curto=$movedShort", regra == 0 && mut > 0 && movedShort == 3, note = "SS2.2: confianca de span (74 palavras interpoladas em segmento unico = bulk sem fronteira); curta provada separa")
    }
    // ASW1T-05 (SS2.3): microfone nao commita 2x; mutante COMMIT_NO_DEDUPE duplica (detectado)
    run {
        fun cenario(mut: Mutant): Int {
            val st = StreamState()
            st.committed.add(Word("frutando", "frutando", 0, 14991L * 16, 15635L * 16))
            st.committed.add(Word("microfone", "microfone", 0, 15635L * 16, 16395L * 16))
            st.committedInWindow.add(Word("frutando", "frutando", 0, 14991L * 16, 15635L * 16))
            st.committedInWindow.add(Word("microfone", "microfone", 0, 15635L * 16, 16395L * 16))
            st.published.add("frutando microfone")
            st.prevTail = listOf(
                Word("em", "em", 0, 15754L * 16, 15884L * 16),
                Word("microfone,", "microfone", 0, 15884L * 16, 16533L * 16),
                Word("aqueles", "aqueles", 0, 16533L * 16, 16988L * 16),
            )
            val segs = listOf(seg("frutando", 0, 519), seg("em", 519, 649), seg("microfone.", 649, 1298), seg("aqueles", 1298, 1753), seg("sao", 1753, 2000))
            drive(st, inp(listOf("frutando", "em", "microfone.", "aqueles", "sao"), 15235, 20000, level = "WORD", segments = segs, mutant = mut))
            return st.committed.count { it.norm == "microfone" }
        }
        val regra = cenario(Mutant.NONE); val mut = cenario(Mutant.COMMIT_NO_DEDUPE)
        h.chk("ASW1T-05-dedupe-commit-microfone", "ASW1T", "regra microfone=1; mutante COMMIT_NO_DEDUPE microfone=2 (detectado)", "regra=$regra mutante=$mut", regra == 1 && mut == 2, note = "SS2.3: variante da mesma faixa nao commita de novo (historico completo, nao so pool)")
    }
    // ASW1T-06 (SS2.3): separacao pula candidata ja commitada
    run {
        val st = StreamState()
        st.committed.add(Word("Na", "na", 0, 0, 167L * 16)); st.committed.add(Word("data", "data", 0, 167L * 16, 503L * 16))
        st.committedInWindow.add(Word("Na", "na", 0, 0, 167L * 16)); st.committedInWindow.add(Word("data", "data", 0, 167L * 16, 503L * 16))
        st.prevTail = listOf(Word("Na", "na", 0, 0, 167L * 16), Word("data", "data", 0, 167L * 16, 503L * 16), Word("de", "de", 0, 503L * 16, 671L * 16))
        val moved = separateUnconfirmedBefore(st, 1000L * 16)
        h.chk("ASW1T-06-separacao-pula-commitado", "ASW1T", "moved=1 (so de); forced sem Na/data; provisorio limpo", "moved=$moved forced=${st.forced.map { it.surface }} prevTail=${st.prevTail.map { it.surface }} segDup=${st.schedDupSkipped}", moved == 1 && st.forced.map { it.surface } == listOf("de") && st.prevTail.none { it.norm == "na" || it.norm == "data" }, note = "SS2.3: despejar ja-commitado em forced[] criava CxF (sonda ONNX comm[0..13] x forc[79..92])")
    }
    // ASW1T-07a (SS2.4): token hifenizado nao eh numero critico
    run {
        val n1 = Contract.norm("\"3-6\"."); val n2 = Contract.norm("3-6")
        h.chk("ASW1T-07a-hifen-nao-critico", "ASW1T", "norm 3-6 nao critico (nao vira 36)", "n1=$n1 crit1=${Contract.isCriticalNorm(n1)} n2=$n2 crit2=${Contract.isCriticalNorm(n2)}", !Contract.isCriticalNorm(n1) && !Contract.isCriticalNorm(n2), note = "SS2.4: composicao hifenizada da tokenizacao nao eh o numero 36; C2 '3-6' era garble")
    }
    // ASW1T-07b (SS2.4): critico ja contabilizado no pool nao cria vigia (C1 'tres' ja commitado como '3')
    run {
        val st = StreamState()
        st.committed.add(Word("escrito", "escrito", 0, 43655L * 16, 44345L * 16)); st.committed.add(Word("3", "3", 0, 44345L * 16, 44443L * 16))
        st.committedInWindow.add(Word("escrito", "escrito", 0, 43655L * 16, 44345L * 16)); st.committedInWindow.add(Word("3", "3", 0, 44345L * 16, 44443L * 16))
        st.published.add("escrito 3")
        st.prevTail = listOf(Word("três", "tres", 0, 44137L * 16, 44516L * 16), Word("rio", "rio", 0, 44516L * 16, 44800L * 16), Word("ao", "ao", 0, 44800L * 16, 44989L * 16))
        drive(st, inp(listOf("escrito", "3", "rio", "ao", "oficial"), 39120, 50000,
            segments = listOf(seg("escrito", 0, 1000), seg("3", 1000, 1200), seg("rio", 1200, 2000), seg("ao", 2000, 2800), seg("oficial", 2800, 4000))))
        h.chk("ASW1T-07b-pool-contabilizado-sem-vigia", "ASW1T", "sem watches/suspects (numero ja no vivo por valor)", "watches=${st.criticalWatches.map { it.norm }} susp=${st.criticalSuspects}", st.criticalWatches.isEmpty() && st.criticalSuspects.isEmpty(), note = "SS2.4: vigia so consulta hCurr e marcava omissao de token ja commitado como '3' (mesmo valor); nao real continua vigiado (RED3/ASW1S-03/04 verdes)")
    }
}

// ---------------- ASW1U (robustez a fase: token por palavra, acordo por valor, teto adiado, latch residual) ----------------
fun casoAsW1U(h: Harness) {
    // U1 (diag 1): segmento SEGMENT longo (30 palavras > SEP_MAX 24) com tempos de token
    // do motor quase todos validos (1 degenerado w7, 1 overshoot w29): elegibilidade e
    // fronteira passam a ser POR PALAVRA; w7/w29 ficam inelegiveis, as demais 28 separam.
    run {
        // Provisorio de segmento unico longo (30 palavras) semeado com fronteiras de
        // token por palavra (w7 e w29 sem token valido): elegibilidade por palavra.
        val st = StreamState()
        st.prevTail = (0 until 30).map { i ->
            val w = "w$i"
            val tok = i != 7 && i != 29
            Word(w, Contract.norm(w), 0, i * 500L * 16, (i * 500L + 400) * 16, false, 15000L * 16, 30, tok)
        }
        val moved = separateUnconfirmedBefore(st, 17000L * 16)
        val tok = st.forced.count { it.hasTokenTime }
        h.chk("U1-token-por-palavra-segmento-longo", "ASW1U",
            "28 palavras com token separam (fronteira propria); w7/w29 inelegiveis; forced0 fim=400ms",
            "moved=$moved forced=${st.forced.size} tok=$tok forced0fimMs=${st.forced.firstOrNull()?.approxEndSample?.div(16)} inelig=${st.schedSepIneligible}",
            moved == 28 && st.forced.size == 28 && tok == 28 && st.forced.first().approxEndSample == 400L * 16 && st.schedSepIneligible == 2,
            note = "ASW1U SS2.1: validacao de wordTimes por palavra (antes tudo-ou-nada rejeitava a lista inteira); U1c cobre o mapeamento via onPass")
    }
    // U1c: o mapeamento wordTimes->palavra no onPass eh por palavra (janela < teto).
    run {
        val words = (0 until 16).map { "v$it" }
        val wt = words.mapIndexed { i, w -> if (i == 3) seg(w, i * 400L, i * 400L) else seg(w, i * 400L, i * 400L + 300) }
        val st = StreamState()
        drive(st, inp(words, 0, 8000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg(words.joinToString(" "), 0, 7000)), wordTimes = wt))
        val tokN = st.prevTail.count { it.hasTokenTime }
        val spanOk = st.prevTail.firstOrNull()?.let { it.approxStartSample == 0L && it.approxEndSample == 300L * 16 } == true
        h.chk("U1c-mapeamento-token-por-palavra-onpass", "ASW1U",
            "15/16 com token (so v3 degenerada sem); primeira palavra com span do token [0,300ms]",
            "tokN=$tokN spanOk=$spanOk tokWords=${st.tokenBoundaryWords} prov=${st.prevTail.map { it.surface + if (it.hasTokenTime) "*" else "" }}",
            tokN == 15 && spanOk && st.tokenBoundaryWords == 15,
            note = "ASW1U SS2.1: span de token substitui interpolacao por caracteres na palavra valida")
    }
    // U1b (diag 1, parser do harness): fragmento de token com duracao zero NAO pode ser
    // descartado antes de juntar a palavra (hoje ' ad' 810-810 some e a contagem diverge).
    run {
        val json = """{"transcription":[{"offsets":{"from":0,"to":1600},"text":" ele adotadas foram","tokens":""" +
            """[{"text":"[_BEG_]","offsets":{"from":0,"to":0},"id":50364},""" +
            """{"text":" ele","offsets":{"from":0,"to":300},"id":1},""" +
            """{"text":" ad","offsets":{"from":810,"to":810},"id":2},""" +
            """{"text":"otadas","offsets":{"from":810,"to":1300},"id":3},""" +
            """{"text":" foram","offsets":{"from":1300,"to":1600},"id":4}]}]}"""
        val jw = asw2ParseCliJsonWords(json)
        h.chk("U1b-parser-token-zero-junta-palavra", "ASW1U",
            "palavra adotadas [810,1300] presente (fragmento zero mantido na juncao)",
            "jw=$jw", jw.any { it.third == "adotadas" && it.first == 810L && it.second == 1300L },
            note = "ASW1U SS2.1: tokens whisper.cpp com t1==t0 sao fragmentos de subpalavra validos na juncao")
    }
    // U2a (diag 2): acordo LCP tolera mesmo valor numerico (oito x 8) -- 'horas' confirma.
    run {
        val st = StreamState(); seedPrev(st, listOf("na", "data", "de", "hoje", "por", "volta", "das", "oito", "horas"))
        val curr = listOf("na", "data", "de", "hoje", "por", "volta", "das", "8", "horas", "cedo")
        val r = drive(st, inp(curr, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 8000))))
        h.chk("U2a-acordo-numerico-oito-8", "ASW1U", "delta contem horas (acordo atravessa oito/8)",
            "delta=${r.delta} pend=${r.pendingDiv}", "horas" in r.delta,
            note = "ASW1U SS2.2: equivalencia de acordo por valor numerico (vigia critica ja comparava por valor)")
    }
    // U2b (diag 2): tres x 3.
    run {
        val st = StreamState(); seedPrev(st, listOf("ele", "pagou", "tres", "reais", "ontem"))
        val curr = listOf("ele", "pagou", "3", "reais", "hoje")
        val r = drive(st, inp(curr, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 8000))))
        h.chk("U2b-acordo-numerico-tres-3", "ASW1U", "delta contem reais (acordo atravessa tres/3)",
            "delta=${r.delta} pend=${r.pendingDiv}", "reais" in r.delta,
            note = "ASW1U SS2.2: classes fechadas de equivalencia")
    }
    // U3 (guarda): variante morfológica divergente no mesmo span NAO eh acordo.
    run {
        val st = StreamState(); seedPrev(st, listOf("ele", "foi", "ao", "cruzei", "ontem"))
        val curr = listOf("ele", "foi", "ao", "cruze", "hoje")
        val r = drive(st, inp(curr, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 8000))))
        h.chk("U3-divergente-nao-confirma-guarda", "ASW1U", "delta=[ele foi ao]; pending contem cruzei; committed sem cruze",
            "delta=${r.delta} pend=${r.pendingDiv} committed=${st.committedText()}",
            r.delta == listOf("ele", "foi", "ao") && "cruzei" in r.pendingDiv && "cruze" !in st.committed.map { it.norm },
            note = "ASW1U SS2.2: nenhuma equivalencia morfologica/similaridade no acordo (mutante U3m na fase verde)")
    }
    // U5 (diag teto): hold no teto com provisório presente nas hipóteses atuais adia em
    // vez de despejar elegível em forced[] (espelho N1-A tiny fase+500 seq22-24).
    run {
        val st = StreamState()
        fun mw(s: String, a: Long, b: Long) = Word(s, Contract.norm(s), 0, a * 16, b * 16, false, 3000, 3, false)
        val pool = listOf(mw("aa", 0, 1000), mw("bb", 1000, 2000))
        st.committed.addAll(pool); st.committedInWindow.addAll(pool.map { it.copy() }); st.published.add("aa bb")
        st.prevTail = listOf(mw("zzgarble", 0, 1000), mw("ponte", 1000, 2000), mw("ontem", 2000, 3000))
        val raw = listOf("omega", "ponte", "ontem", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa")
        val r = drive(st, inp(raw, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(raw, 0, 1000)))
        h.chk("U5-teto-hold-adia-com-provisorio-presente", "ASW1U",
            "forced vazio; provisorio retido (3); trim null (adiado, sem despejo do que as hipoteses contem)",
            "forced=${r.deltaForced} prevTail=${st.prevTail.map { it.surface }} trimMs=${r.trim?.div(16)} susp=${st.bridgeSuspect}",
            r.deltaForced.isEmpty() && st.forced.isEmpty() && st.prevTail.size == 3 && r.trim == null,
            note = "ASW1U SS2.3: teto adia quando separacao despejaria o que a hipotese atual contem")
    }
    // U4 (diag 3): ponte ambigua em VAD_PAUSE seguida de fechamento limpo nao latcheia PARTIAL.
    run {
        val st = StreamState()
        val w0 = Word("a", "a", 0, 0, 1000 * 16)
        st.committedInWindow.add(w0); st.committed.add(w0.copy()); st.published.add("a")
        drive(st, inp(listOf("b", "a"), 0, 12000, Reason.VAD_PAUSE, "SEGMENT",
            segments = listOf(seg("b a", 0, 2000)), evidence = listOf(Evidence.silence(1000 * 16, 12000 * 16))))
        drive(st, inp(listOf("a", "b", "c"), 0, 9000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("a b c", 0, 8000)), pad = true))
        val term = finalize(st)
        h.chk("U4-latch-ponte-curado-nao-deruba", "ASW1U", "SUCCESS (suspeita resolvida no fechamento; unresolved=0)",
            "term=$term unres=${st.unresolvedDropped} amb=${st.ambiguousBridge} susp=${st.bridgeSuspect} committed=${st.committedText()}",
            term == "SUCCESS" && st.unresolvedDropped == 0,
            note = "ASW1U SS2.4: latch proporcional ao residuo nao resolvido no fechamento")
    }
    // U7 (diag 3 equivalente critico): suspeito AGREEMENT_3X curado por token commitado
    // no fechamento (mesmo span, por valor) vira telemetria, nao latch.
    run {
        val prev = listOf("nao", "autorizou", "a", "entrada", "ontem")
        val curr = listOf("autorizou", "a", "entrada", "ontem", "cedo")
        val st = StreamState(); seedPrev(st, prev)
        repeat(3) { drive(st, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000)))) }
        val suspBefore = st.criticalSuspects.any { it.norm == "nao" && it.via == "AGREEMENT_3X" }
        st.committedInWindow.clear()
        drive(st, inp(listOf("nao") + curr, 0, 10000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg((listOf("nao") + curr).joinToString(" "), 0, 8500)), pad = true))
        val term = finalize(st)
        h.chk("U7-suspeito-critico-curado-por-commit", "ASW1U", "SUCCESS (nao commitado no span do suspeito; residuo zero)",
            "term=$term suspAntes=$suspBefore susp=${st.criticalSuspects} naoCommitado=${"nao" in st.committed.map { it.norm }} unres=${st.unresolvedDropped}",
            suspBefore && "nao" in st.committed.map { it.norm } && st.unresolvedDropped == 0 && term == "SUCCESS",
            note = "ASW1U SS2.4: suspeita curada por evidencia posterior nao latcha; residuo real continua PARTIAL")
    }
    // U3m (mutante): acordo por similaridade CONFIRMA a divergente -- detectado por contraste com U3.
    run {
        val stRule = StreamState(); seedPrev(stRule, listOf("ele", "foi", "ao", "cruzei", "ontem"))
        val curr = listOf("ele", "foi", "ao", "cruze", "hoje")
        val rRule = drive(stRule, inp(curr, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 8000))))
        val stMut = StreamState(); seedPrev(stMut, listOf("ele", "foi", "ao", "cruzei", "ontem"))
        val rMut = drive(stMut, inp(curr, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 8000)), mutant = Mutant.AGREEMENT_SIMILARITY))
        h.chk("U3m-mutante-similaridade-detectado", "MUTANTE",
            "regra: committed sem cruze; mutante AGREEMENT_SIMILARITY confirma cruze (detectado)",
            "regra=${stRule.committedText()} deltaMut=${rMut.delta} committedMut=${stMut.committedText()}",
            "cruze" !in stRule.committed.map { it.norm } && "cruze" in stMut.committed.map { it.norm },
            note = "ASW1U SS2.2: mutante que confirma palavra divergente por similaridade eh executado e detectado")
    }
    // U8 (guarda do latch residual): residuo real no fechamento continua PARTIAL.
    run {
        val st = StreamState(); seedPrev(st, listOf("nao", "autorizou", "a", "entrada", "ontem"))
        val curr = listOf("autorizou", "a", "entrada", "ontem", "cedo")
        drive(st, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000))))
        drive(st, inp(curr, 0, 9000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 8000)), pad = true))
        val term = finalize(st)
        h.chk("U8-residuo-real-continua-partial", "ASW1U", "PARTIAL; unresolved>=1 (latch residual nao afrouxa)",
            "term=$term unres=${st.unresolvedDropped}", term == "PARTIAL" && st.unresolvedDropped >= 1,
            note = "ASW1U SS2.4: cura so com evidencia; residuo sem acordo/silencio latcha")
    }
    // U9 (teto adiado): adiamentos com provisorio presente; esgotado o limite, o teto
    // separa o elegivel e conta o que so tem presenca sem token (ASW1W SS2.3).
    run {
        val st = StreamState()
        fun mw(s: String, a: Long, b: Long) = Word(s, Contract.norm(s), 0, a * 16, b * 16, false, 3000, 3, false)
        val pool = listOf(mw("aa", 0, 1000), mw("bb", 1000, 2000))
        st.committed.addAll(pool); st.committedInWindow.addAll(pool.map { it.copy() }); st.published.add("aa bb")
        st.prevTail = listOf(mw("zzgarble", 0, 1000), mw("ponte", 1000, 2000), mw("ontem", 2000, 3000))
        val raw = listOf("omega", "ponte", "ontem", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa")
        val results = mutableListOf<PassResult>()
        repeat(17) { results.add(drive(st, inp(raw, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(raw, 0, 1000)))) }
        h.chk("U9-teto-limite-adiamentos", "ASW1U",
            "16 deferred sem forced; 17a passada separa elegivel (forced=1) e conta presenca-sem-token (unresolved=2); ceilingDeferred=16",
            "deferred=${results.map { it.deferred }} forced=${st.forcedText()} ced=${st.ceilingDeferred} unres=${st.unresolvedDropped}",
            results.take(16).all { it.deferred && it.deltaForced.isEmpty() } && !results[16].deferred &&
                st.forced.size == 1 && st.forced.map { it.norm } == listOf("zzgarble") &&
                st.unresolvedDropped == 2 && st.ceilingDeferred == 16,
            note = "ASW1W SS2.3 (mudanca de expectativa: antes 8 adiamentos/forced=3): limite estendido pre-registrado de 16 adiamentos para presenca >=3 sem token; depois o elegivel separa e o resto sai contado")
    }
    // U10 (guarda ONNX): segmento longo SEM nenhum token valido continua inelegivel.
    run {
        val words = (0 until 30).map { "w$it" }
        val wt = words.mapIndexed { i, w -> seg(w, i * 500L, i * 500L) }
        val st = StreamState()
        drive(st, inp(words, 0, 17000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg(words.joinToString(" "), 0, 15000)), wordTimes = wt))
        val moved = separateUnconfirmedBefore(st, 17000L * 16)
        h.chk("U10-segmento-longo-sem-token-inelegivel", "ASW1U",
            "moved=0; forced vazio; inelegiveis=30 (protecao ASW1T intacta)",
            "moved=$moved forced=${st.forced.size} inelig=${st.schedSepIneligible}",
            moved == 0 && st.forced.isEmpty() && st.schedSepIneligible == 30,
            note = "ASW1U SS2.1: fronteira provada exige token valido por palavra")
    }
}

// ---------------- ASW1V (latches proporcionais, fechamento sob oscilacao, teto do C1) ----------------
fun casoAsW1V(h: Harness) {
    fun mwV(s: String, aMs: Long, bMs: Long, tok: Boolean) =
        Word(s, Contract.norm(s), 0, aMs * 16, bMs * 16, false, 3000L * 16, 3, tok)
    // V1 (diag 1): bigram repetido em hipotese INTERMEDIARIA (chuva/de x3, espelho seq35
    // val1000 N1-A tiny), final limpo sem duplicacao e sem unresolved -> loopSuspect eh
    // telemetria; terminal SUCCESS. RED na ASW1U: PARTIAL so pelo latch loopSuspect.
    run {
        val st = StreamState()
        seedPrev(st, listOf("a", "chuva", "de", "ontem", "cedo"))
        val loopRaw = listOf("a", "chuva", "de", "chuva", "de", "chuva", "de", "ontem", "cedo", "tarde")
        drive(st, inp(loopRaw, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(loopRaw.joinToString(" "), 0, 8000))))
        val loopSet = st.loopSuspect
        val clean = listOf("a", "chuva", "de", "ontem", "cedo", "tarde", "noite")
        drive(st, inp(clean, 0, 10000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(clean.joinToString(" "), 0, 9000))))
        drive(st, inp(clean, 0, 11000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg(clean.joinToString(" "), 0, 9000)), pad = true))
        val term = finalize(st)
        h.chk("V1-loop-transitorio-sem-residuo", "ASW1V",
            "SUCCESS (loop intermediario sem duplicacao final nem unresolved vira telemetria)",
            "term=$term loopSet=$loopSet loopSuspect=${st.loopSuspect} unres=${st.unresolvedDropped} exit=${st.unresolvedExit} pend=${st.unresolvedClosurePending} tail=${st.unresolvedClosureTail} fin=${st.unresolvedFinalizeCount} loopHealed=${st.loopHealedCount} loopLatched=${st.loopLatchedFinal} regions=${st.loopRegions} unresLog=${st.unresolvedSpansLog.map { it.surface }} committed=${st.committedText()}",
            loopSet && st.unresolvedDropped == 0 && term == "SUCCESS" && st.loopHealedCount >= 1 && !st.loopLatchedFinal,
            note = "ASW1V SS2.1: loopSuspect proporcional ao residuo (espelho val1000 N1-A tiny seq35)")
    }
    // V1b (guarda): loop com residuo real (provisorio do loop descartado sem resolucao) segue PARTIAL.
    run {
        val st = StreamState()
        seedPrev(st, listOf("a", "ontem", "cedo"))
        val loopRaw = listOf("a", "chuva", "de", "chuva", "de", "chuva", "de", "ontem")
        drive(st, inp(loopRaw, 0, 9000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(loopRaw.joinToString(" "), 0, 8000))))
        drive(st, inp(listOf("a", "xyz", "qrs"), 9000, 20000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("a xyz qrs", 9000, 11000)), pad = true))
        val term = finalize(st)
        h.chk("V1b-loop-com-residuo-partial-guarda", "ASW1V", "PARTIAL (residuo do loop nao resolvido)",
            "term=$term loop=${st.loopSuspect} unres=${st.unresolvedDropped} committed=${st.committedText()}",
            st.loopSuspect && term == "PARTIAL",
            note = "ASW1V SS2.1: loop real confirmado/descartado sem resolucao continua PARTIAL")
    }
    // V2 (diag 2): suspeito um AGREEMENT_3X; valor 1 commitado em outro span (uma x1 >= 1
    // avistamento) sem outro pendente no span -> cura COUNT_VALUE, SUCCESS.
    // RED na ASW1U: PARTIAL (cura so por overlap de span).
    run {
        val st = StreamState(); seedPrev(st, listOf("um", "autorizou", "a", "entrada", "ontem"))
        val curr = listOf("autorizou", "a", "entrada", "ontem", "cedo")
        repeat(3) { drive(st, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000)))) }
        val suspBefore = st.criticalSuspects.any { it.norm == "um" && it.via == "AGREEMENT_3X" }
        val fin = curr + listOf("uma", "noite")
        drive(st, inp(fin, 0, 10000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg(fin.joinToString(" "), 0, 9000)), pad = true))
        val term = finalize(st)
        h.chk("V2-suspeito-um-curado-por-contagem", "ASW1V",
            "SUCCESS (contagem final do valor 1 cobre o avistamento; motivo COUNT_VALUE)",
            "term=$term suspAntes=$suspBefore susp=${st.criticalSuspects} healed=${st.healedCriticalSuspects} unres=${st.unresolvedDropped} committed=${st.committedText()}",
            suspBefore && st.unresolvedDropped == 0 && term == "SUCCESS" && st.criticalSuspects.isEmpty() &&
                st.healedCriticalSuspects.any { it.via == "COUNT_VALUE" } && st.countHealedSuspects >= 1,
            note = "ASW1V SS2.2: cura por contagem (espelho val125 C1 large 2x um, valor 1 x4 no final)")
    }
    // V2b (guarda): 2 avistamentos de um, contagem final 1 < 2 -> latch mantem PARTIAL.
    run {
        val st = StreamState()
        val cm = mwV("uma", 20000, 21000, true)
        st.committed.add(cm); st.committedInWindow.add(cm.copy()); st.published.add("uma")
        st.criticalSuspects.add(CriticalSuspect("um", "um", 0L, 1000L * 16, "AGREEMENT_3X"))
        st.criticalSuspects.add(CriticalSuspect("um", "um", 5000L * 16, 6000L * 16, "AGREEMENT_3X"))
        val term = finalize(st)
        h.chk("V2b-contagem-insuficiente-guarda", "ASW1V", "PARTIAL (contagem final < avistamentos)",
            "term=$term susp=${st.criticalSuspects} healed=${st.healedCriticalSuspects} committed=${st.committedText()}",
            term == "PARTIAL" && st.criticalSuspects.size == 2,
            note = "ASW1V SS2.2: omissao real (contagem menor) continua latchando")
    }
    // V2c (guarda): nao omitido de verdade, contagem final 0 -> continua bloqueando SUCCESS.
    run {
        val st = StreamState(); seedPrev(st, listOf("nao", "autorizou", "a", "entrada", "ontem"))
        val curr = listOf("autorizou", "a", "entrada", "ontem", "cedo")
        repeat(3) { drive(st, inp(curr, 0, 8000, Reason.STREAMING, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 7000)))) }
        drive(st, inp(curr, 0, 9000, Reason.FINAL_STOP, "SEGMENT", segments = listOf(seg(curr.joinToString(" "), 0, 8000)), pad = true))
        val term = finalize(st)
        h.chk("V2c-nao-count0-bloqueia-guarda", "ASW1V", "PARTIAL (nao com contagem final 0 nao cura)",
            "term=$term susp=${st.criticalSuspects} unres=${st.unresolvedDropped}",
            term == "PARTIAL",
            note = "ASW1V SS2.2: nao omitido de verdade (contagem 0) continua bloqueando SUCCESS")
    }
    // V3a (diag 3, pending): FINAL com hCurr vazio (ponte consome o raw no pool);
    // palavras pendentes garble com span/token na contraparte pre-corte (raw) resolvem
    // por faixa+token, nunca por superficie. Espelho val125 C2 large seq48 (hCurr=[]).
    // RED na ASW1U: unresolvedClosurePending=3 -> PARTIAL.
    run {
        val st = StreamState()
        val pool = listOf(mwV("foram", 56000, 56980, true), mwV("liberadas", 56980, 58750, true))
        st.committed.addAll(pool); st.committedInWindow.addAll(pool.map { it.copy() }); st.published.add("foram liberadas.")
        st.pendingDiv = listOf(mwV("o", 56730, 56836, false), mwV("relatao", 56836, 57580, false), mwV("sobrescrito", 56980, 58750, true))
        drive(st, inp(listOf("foram", "liberadas"), 50350, 60000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("foram liberadas", 5650, 8400)), pad = true,
            wordTimes = listOf(seg("foram", 5650, 6630), seg("liberadas", 6630, 8400))))
        val term = finalize(st)
        h.chk("V3a-pending-faixa-token-raw", "ASW1V",
            "unresolvedClosurePending=0; SUCCESS (contraparte com token no raw do fechamento)",
            "term=$term unresPend=${st.unresolvedClosurePending} unres=${st.unresolvedDropped} committed=${st.committedText()}",
            st.unresolvedClosurePending == 0 && st.unresolvedDropped == 0 && term == "SUCCESS",
            note = "ASW1V SS2.3: casamento por span+token no fechamento (espelho val125 C2 large, hCurr vazio)")
    }
    // V3b (diag 3, tail): cauda pendente alem do fim de hCurr cujas spans/faixas caem em
    // palavra de hCurr com token (relato.finao) resolve; espelho val125 N1-A tiny seq42.
    // RED na ASW1U: unresolvedClosureTail=2 -> PARTIAL.
    run {
        val st = StreamState()
        val pool = listOf(mwV("encerra", 49510, 50070, true))
        st.committed.addAll(pool); st.committedInWindow.addAll(pool.map { it.copy() }); st.published.add("encerra")
        st.prevTail = listOf(
            mwV("que", 50460, 50660, true), mwV("o", 50660, 50740, true), mwV("relato,", 50740, 51910, true),
            mwV("ponto", 50664, 51267, false), mwV("final", 51267, 51990, false))
        drive(st, inp(listOf("encerra", "aqui", "o", "relato.finao"), 49510, 53720, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("encerra aqui o relato.finao", 0, 2400)), pad = true,
            wordTimes = listOf(seg("encerra", 0, 560), seg("aqui", 560, 850), seg("o", 950, 960), seg("relato.finao", 1000, 2400))))
        val term = finalize(st)
        h.chk("V3b-tail-faixa-token-alem-de-hcurr", "ASW1V",
            "unresolvedClosureTail=0; SUCCESS (ponto/final na faixa com token de relato.finao)",
            "term=$term unresTail=${st.unresolvedClosureTail} unres=${st.unresolvedDropped} committed=${st.committedText()}",
            st.unresolvedClosureTail == 0 && st.unresolvedDropped == 0 && term == "SUCCESS",
            note = "ASW1V SS2.3: cauda sob oscilacao resolve por span+token, nao por indice/superficie")
    }
    // V3c (guarda): superficie divergente SEM intersecao de span com contraparte continua unresolved.
    run {
        val st = StreamState()
        st.prevTail = listOf(mwV("abc", 10000, 11000, true))
        drive(st, inp(listOf("xyz"), 9000, 22000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("xyz", 11000, 12000)), pad = true,
            wordTimes = listOf(seg("xyz", 11000, 12000))))
        val term = finalize(st)
        h.chk("V3c-superficie-sem-span-guarda", "ASW1V", "PARTIAL; unresolved>=1 (sem intersecao nao resolve)",
            "term=$term unresTail=${st.unresolvedClosureTail} unres=${st.unresolvedDropped}",
            term == "PARTIAL" && st.unresolvedDropped >= 1,
            note = "ASW1V SS2.3: divergencia de superficie sem intersecao de span continua unresolved")
    }
    // V3d (guarda ASW1T): delecao NO MEIO entre casamentos continua unresolved.
    run {
        val st = StreamState()
        st.prevTail = listOf(mwV("aaa", 0, 1000, true), mwV("del", 1000, 2000, true), mwV("bbb", 2000, 3000, true))
        drive(st, inp(listOf("aaa", "bbb"), 0, 4000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("aaa bbb", 0, 3000)), pad = true,
            wordTimes = listOf(seg("aaa", 0, 1000), seg("bbb", 2000, 3000))))
        val term = finalize(st)
        h.chk("V3d-delecao-meio-guarda", "ASW1V", "PARTIAL; unresolved>=1 (delecao entre casamentos)",
            "term=$term unresTail=${st.unresolvedClosureTail} unres=${st.unresolvedDropped}",
            term == "PARTIAL" && st.unresolvedDropped >= 1,
            note = "ASW1V SS2.3: guarda ASW1T intacta (delecao no meio continua unresolved)")
    }
    // V3m (mutante SS2.3): fechamento por SUPERFICIE sem span resolve no mutante e nao na regra.
    run {
        fun setup(mut: Mutant): StreamState {
            val st = StreamState()
            st.prevTail = listOf(mwV("abc", 10000, 11000, true), mwV("qqq", 11000, 12000, true))
            drive(st, inp(listOf("zzz", "abc"), 9000, 22000, Reason.FINAL_STOP, "SEGMENT",
                segments = listOf(seg("zzz abc", 11000, 13000)), pad = true, mutant = mut,
                wordTimes = listOf(seg("zzz", 11000, 12000), seg("abc", 12000, 13000))))
            finalize(st)
            return st
        }
        val stRule = setup(Mutant.NONE)
        val stMut = setup(Mutant.CLOSURE_SURFACE_ONLY)
        h.chk("V3m-mutante-superficie-sem-span-detectado", "MUTANTE",
            "regra: unresolved tail (mesma superficie, span distante); mutante CLOSURE_SURFACE_ONLY resolve abc a mais (detectado)",
            "regra unresTail=${stRule.unresolvedClosureTail} term=${stRule.terminal}; mutante unresTail=${stMut.unresolvedClosureTail} term=${stMut.terminal}",
            stRule.unresolvedClosureTail >= 1 && stRule.terminal == "PARTIAL" && stMut.unresolvedClosureTail < stRule.unresolvedClosureTail,
            note = "ASW1V SS2.3: mutante que fecha cauda por superficie sem span eh executado e detectado")
    }
    // V4b (diag 4, direto): provisoria com token presente em >=3 hipoteses cobrindo o span
    // confirma por acordo local na separacao, em vez de despejar em forced[].
    // RED na ASW1U: moved=2 para forced.
    run {
        val st = StreamState()
        val hypWords = listOf(mwV("ponte", 0, 1000, true), mwV("ontem", 1000, 2000, true), mwV("delta", 2000, 3000, true))
        repeat(3) { st.hypHistory.add(HypRecord(0L, 8000L * 16, hypWords.map { it.copy() })) }
        st.prevTail = listOf(mwV("ponte", 0, 1000, true), mwV("ontem", 1000, 2000, true))
        st.pendingDiv = emptyList()
        val moved = separateUnconfirmedBefore(st, 17000L * 16)
        h.chk("V4b-teto-repeticao-confirma-direto", "ASW1V",
            "ponte/ontem commitadas (acordo local >=3 com token); forced vazio",
            "moved=$moved committed=${st.committedText()} forced=${st.forcedText()}",
            moved == 0 && st.forced.isEmpty() && st.ceilingSavedByRepeat >= 2,
            note = "ASW1V SS2.4: presenca repetida com token vira fronteira provada no teto")
    }
    // V4a (diag 4, integrado): episodio de teto WORD esgotados os 8 adiamentos; ponte/ontem
    // com token+repeticao confirmam; so o garble sem token/repeticao despeja em forced.
    // RED na ASW1U: forced=3 (espelho U9 com token).
    run {
        val st = StreamState()
        fun mw(s: String, a: Long, b: Long, tok: Boolean) = Word(s, Contract.norm(s), 0, a * 16, b * 16, false, 3000, 3, tok)
        val pool = listOf(mw("aa", 0, 1000, false), mw("bb", 1000, 2000, false))
        st.committed.addAll(pool); st.committedInWindow.addAll(pool.map { it.copy() }); st.published.add("aa bb")
        st.prevTail = listOf(mw("zzgarble", 0, 1000, false), mw("ponte", 1000, 2000, true), mw("ontem", 2000, 3000, true))
        val raw = listOf("omega", "ponte", "ontem", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa")
        val wtr = raw.mapIndexed { i, w -> seg(w, i * 1000L, i * 1000L + 900) }
        val results = mutableListOf<PassResult>()
        repeat(9) { results.add(drive(st, inp(raw, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(raw, 0, 1000), wordTimes = wtr))) }
        h.chk("V4a-teto-hold-repeticao-confirma", "ASW1V",
            "8 adiamentos; ponte/ontem commitadas; forced so zzgarble",
            "deferred=${results.map { it.deferred }} ced=${st.ceilingDeferred} committed=${st.committedText()} forced=${st.forcedText()}",
            results.take(8).all { it.deferred } && st.committed.any { it.norm == "ponte" } && st.committed.any { it.norm == "ontem" } &&
                st.forced.map { it.norm } == listOf("zzgarble") && st.ceilingSavedByRepeat >= 2,
            note = "ASW1V SS2.4: teto confirma por acordo local o repetido com token; resto despeja contado")
    }
}

/**
 * ASW1W: casos novos (diagnosticos §1 e correcoes §2 do prompt ASW1W).
 * Vermelho esperado na base ASW1V para W1/W1b/W2/W2b/W3/W3c; W3b/W4a/W4b sao
 * guardas (verde agora e depois).
 */
fun casoAsW1W(h: Harness) {
    fun w(s: String, aMs: Long, bMs: Long, tok: Boolean, segDur: Long = 3000L, segWords: Int = 3) =
        Word(s, Contract.norm(s), 0, aMs * 16, bMs * 16, false, segDur, segWords, tok)
    fun viaCount(st: StreamState) = st.committed.count { it.norm == "via" }
    fun numCount(st: StreamState, v: Int) = st.committed.count { Contract.numValue(it.norm) == v }

    // W1 (diag 1): dois provisorios variantes do MESMO token (spans adjacentes), ambos com
    // token e presenca >=3 na MESMA chamada de hold: a salvacao por repeticao deduplica
    // contra o lote ja salvo -> conta 1 (a primeira por ordem de span).
    // Espelho val750-15 C1 tiny WORD via[53130-53340] x via[53150-53340].
    // RED na ASW1V: 2 "via" no committed.
    run {
        val st = StreamState()
        val hyp = listOf(w("via", 53130, 53340, true), w("radio", 53340, 54000, true))
        repeat(3) { st.hypHistory.add(HypRecord(50000L * 16, 55000L * 16, hyp.map { it.copy() })) }
        st.prevTail = listOf(w("via", 53130, 53340, true), w("via", 53150, 53340, true))
        val moved = separateUnconfirmedBefore(st, 56000L * 16)
        h.chk("W1-lote-unico-dedupe-same-token", "ASW1W",
            "1 via commitada (dedupe do lote), forced vazio, moved=0",
            "moved=$moved committed=${st.committedText()} forced=${st.forcedText()} via=${viaCount(st)} prev=${st.prevTail.map { it.surface }}",
            moved == 0 && st.forced.isEmpty() && viaCount(st) == 1,
            note = "ASW1W SS2.1: chave norma/valor + overlap>=50% das duas spans tambem dentro do proprio evento")
    }
    // W1b (diag 1, chave estendida a committed+forced): provisorio de mesmo VALOR numerico
    // (tres x 3) com overlap >=50% das duas spans ja contabilizado nao salva de novo.
    // RED na ASW1V: isVariantOf("tres","3")=false -> salva "tres" como duplicata de valor.
    run {
        val st = StreamState()
        st.committed.add(w("3", 0, 1000, true)); st.committedInWindow.add(w("3", 0, 1000, true))
        repeat(3) { st.hypHistory.add(HypRecord(0L, 8000L * 16, listOf(w("tres", 10, 1000, true)))) }
        st.prevTail = listOf(w("tres", 10, 1000, true))
        val moved = separateUnconfirmedBefore(st, 9000L * 16)
        h.chk("W1b-chave-valor-contra-committed", "ASW1W",
            "valor 3 continua 1 vez; tres nao commitado (mesmo valor+span)",
            "moved=$moved committed=${st.committedText()} val3=${numCount(st, 3)} prev=${st.prevTail.map { it.surface }}",
            moved == 0 && numCount(st, 3) == 1 && st.committed.none { it.norm == "tres" },
            note = "ASW1W SS2.1: mesma chave (norma/valor+overlap) aplicada ao filtro contra committed+forced")
    }
    // W2 (diag 2): regiao sinalizada por loopRegion nao e elegivel a salvacao por repeticao;
    // as palavras saem CONTADAS como unresolved (retidas no loop, nunca commitadas nem
    // despejadas em forced[]).
    // RED na ASW1V: 3 palavras do loop commitadas por repeticao.
    run {
        val st = StreamState()
        val loopW = listOf(w("parte", 10000, 10500, true), w("da", 10500, 10700, true), w("proxima", 10700, 11400, true))
        st.loopRegions.add(10000L * 16 to 11400L * 16)
        repeat(3) { st.hypHistory.add(HypRecord(9000L * 16, 12000L * 16, loopW.map { it.copy() })) }
        st.prevTail = loopW.map { it.copy() }
        val moved = separateUnconfirmedBefore(st, 12000L * 16)
        h.chk("W2-loop-nao-salva-por-repeticao", "ASW1W",
            "loop contado (0 commitadas, 0 forced, unresolved=3)",
            "moved=$moved committed=${st.committedText()} forced=${st.forcedText()} unres=${st.unresolvedDropped} loopHeld=${st.unresolvedLoopHeld} prev=${st.prevTail.size}",
            moved == 0 && st.committed.isEmpty() && st.forced.isEmpty() && st.unresolvedDropped == 3 && st.unresolvedLoopHeld == 3,
            note = "ASW1W SS2.2: loopRegion bloqueia salvacao por repeticao; a guarda de loop segue o caminho normal (sai contada)")
    }
    // W2b (diag 2, teto): mesma regra no acordo de teto (separacao de teto nao commitа loop).
    // RED na ASW1V: teto salva o loop por repeticao.
    run {
        val st = StreamState()
        fun lw(s: String, a: Long, b: Long) = w(s, a, b, true)
        val pool = listOf(lw("aa", 0, 1000), lw("bb", 1000, 2000))
        st.committed.addAll(pool); st.committedInWindow.addAll(pool.map { it.copy() }); st.published.add("aa bb")
        val loopTail = listOf(lw("parte", 0, 500), lw("da", 500, 700), lw("proxima", 700, 1400), lw("parte", 1400, 1900))
        repeat(3) { st.hypHistory.add(HypRecord(0L, 8000L * 16, loopTail.map { it.copy() })) }
        st.prevTail = loopTail.map { it.copy() }
        st.loopRegions.add(0L to 1900L * 16)
        val raw = listOf("omega", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa")
        val wtr = raw.mapIndexed { i, x -> seg(x, i * 1000L, i * 1000L + 900) }
        val results = mutableListOf<PassResult>()
        repeat(9) { results.add(drive(st, inp(raw, 0, 17000, Reason.STREAMING, "WORD", segments = wordSegs(raw, 0, 1000), wordTimes = wtr))) }
        h.chk("W2b-teto-nao-commita-loop", "ASW1W",
            "nenhuma palavra do loop em committed; loop contado, sem despejo em forced[]",
            "deferred=${results.map { it.deferred }} committed=${st.committedText()} forced=${st.forcedText()} unres=${st.unresolvedDropped} ced=${st.ceilingDeferred}",
            st.committed.none { it.norm == "parte" || it.norm == "proxima" } && st.forced.isEmpty() && st.unresolvedDropped >= 1,
            note = "ASW1W SS2.2: acordo de teto tambem bloqueia a regiao de loop (sai contada)")
    }
    // W2c (diag 2, passe final): loop degenerado no FINAL_STOP nao e commitado; a cauda do
    // loop vira unresolved honesto (exit/final), terminal PARTIAL.
    // RED na ASW1V: FINAL_STOP commita as 8 repeticoes do loop (sonda ONNX N1-B, passe 29).
    run {
        val st = StreamState()
        val pool = listOf(w("bom", 0, 500, true), w("dia", 500, 900, true))
        st.committed.addAll(pool); st.committedInWindow.addAll(pool.map { it.copy() }); st.published.add("bom dia")
        val loop = (0 until 8).flatMap { k ->
            listOf(w("parte", 2000L + k * 400, 2200L + k * 400, true),
                w("da", 2200L + k * 400, 2400L + k * 400, true),
                w("proxima", 2400L + k * 400, 2800L + k * 400, true))
        }
        val txt = loop.joinToString(" ") { it.surface }
        drive(st, inp(loop.map { it.surface }, 0, 12000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg(txt, 0, 11000)), pad = true))
        val term = finalize(st)
        val loopComm = st.committed.count { it.norm == "parte" }
        h.chk("W2c-final-nao-commita-loop", "ASW1W",
            "0 repeticoes do loop em committed; unresolved>=1; PARTIAL",
            "term=$term partes=$loopComm unres=${st.unresolvedDropped} committed=${st.committedText()}",
            loopComm <= 1 && st.unresolvedDropped >= 1 && term == "PARTIAL",
            note = "ASW1W SS2.2: guarda de loop tambem no passe de fechamento (loop retido/contado)")
    }
    // W3 (diag 3): presenca >=3 SEM token nao confirma por interpolacao e nao despeja em
    // forced[] -- sai CONTADA como unresolved (nunca prova por interpolacao).
    // RED na ASW1V: moved=2 (despejo em forced[]).
    run {
        val st = StreamState()
        val words = listOf(w("calcamento", 32870, 33510, false, 135680, 17), w("estava", 33510, 33880, false, 135680, 17))
        repeat(3) { st.hypHistory.add(HypRecord(28620L * 16, 38250L * 16, words.map { it.copy() })) }
        st.prevTail = words.map { it.copy() }
        val moved = separateUnconfirmedBefore(st, 40000L * 16, "hold")
        h.chk("W3-presenca-sem-token-nao-vira-prova", "ASW1W",
            "moved=0, sem forced, 0 commitadas, unresolved=2 (interpolacao nunca confirma)",
            "moved=$moved committed=${st.committedText()} forced=${st.forcedText()} unres=${st.unresolvedDropped} prev=${st.prevTail.size}",
            moved == 0 && st.forced.isEmpty() && st.committed.isEmpty() && st.unresolvedDropped == 2,
            note = "ASW1W SS2.3: presenca >=3 sem token nao confirma e nao despeja em forced[]; sai contada como unresolved")
    }
    // W3b (diag 3, caminho de confirmacao): quando a superficie estabiliza, o acordo local
    // normal confirma as palavras (sem forcar no teto).
    run {
        val st = StreamState()
        val words = listOf(w("calcamento", 32870, 33510, false, 135680, 17), w("estava", 33510, 33880, false, 135680, 17))
        repeat(3) { st.hypHistory.add(HypRecord(28620L * 16, 38250L * 16, words.map { it.copy() })) }
        st.prevTail = words.map { it.copy() }
        drive(st, inp(listOf("calcamento", "estava", "tarde"), 32870, 42000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("calcamento estava tarde", 0, 5000))))
        drive(st, inp(listOf("calcamento", "estava", "tarde"), 32870, 43000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg("calcamento estava tarde", 0, 5000)), pad = true))
        val term = finalize(st)
        h.chk("W3b-adia-depois-confirma-acordo-local", "ASW1W",
            "calcamento/estava confirmadas pelo acordo local; forced vazio; SUCCESS",
            "term=$term committed=${st.committedText()} forced=${st.forcedText()} unres=${st.unresolvedDropped}",
            st.committed.any { it.norm == "calcamento" } && st.forced.isEmpty() && st.unresolvedDropped == 0 && term == "SUCCESS",
            note = "ASW1W SS2.3: a confirmacao vem do acordo local quando a superficie estabiliza")
    }
    // W4a (diag 4, limite declarado): provisoria que sai da janela com contraparte APENAS em
    // hipotese antiga (fora do universo do passe) conta unresolved exit/PARTIAL; nada de
    // confirmacao retroativa.
    run {
        val st = StreamState()
        st.hypHistory.add(HypRecord(20000L * 16, 30000L * 16, listOf(w("calcamento", 32870, 33510, true))))
        st.committed.add(w("depois", 40000, 41000, true)); st.committedInWindow.add(w("depois", 40000, 41000, true))
        st.prevTail = listOf(w("calcamento", 32870, 33510, true))
        drive(st, inp(listOf("outra", "coisa"), 38000, 50000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("outra coisa", 0, 3000))))
        val term = finalize(st)
        h.chk("W4a-exit-fora-do-universo-limite", "ASW1W",
            "exit>=1, calcamento nao commitado, PARTIAL sem confirmacao retroativa",
            "term=$term exit=${st.unresolvedExit} unres=${st.unresolvedDropped} committed=${st.committedText()}",
            st.unresolvedExit >= 1 && st.committed.none { it.norm == "calcamento" } && term == "PARTIAL",
            note = "ASW1W SS2.4: contraparte so em hipotese antiga = limite do passe final, contagem honesta")
    }
    // W4b (diag 4, outro lado): palavra confirmavel pelo universo do passe (token/span na
    // mesma passada) e curada antes da saida, nao conta unresolved exit.
    run {
        val st = StreamState()
        st.hypHistory.add(HypRecord(20000L * 16, 30000L * 16, listOf(w("calcamento", 32870, 33510, true))))
        st.prevTail = listOf(w("calcamento", 32870, 33510, true))
        drive(st, inp(listOf("calcamento", "depois"), 33800, 50000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("calcamento depois", 0, 5000)),
            wordTimes = listOf(seg("calcamento", -58, -18), seg("depois", 100, 2000))))
        h.chk("W4b-exit-universo-do-passe-curado", "ASW1W",
            "exit=0 e healed>=1 (contraparte com token no universo do passe)",
            "exit=${st.unresolvedExit} healed=${st.healedCount} unres=${st.unresolvedDropped} committed=${st.committedText()}",
            st.unresolvedExit == 0 && st.healedCount >= 1 && st.unresolvedDropped == 0,
            note = "ASW1W SS2.4: se o universo do passe prova a contraparte, a ponte cura antes da saida")
    }
    // W1m (mutante SS2.1): sem o dedupe de lote, o mesmo token salva duas vezes (detectado).
    run {
        fun setup(mut: Mutant): StreamState {
            val st = StreamState()
            val hyp = listOf(w("via", 53130, 53340, true), w("radio", 53340, 54000, true))
            repeat(3) { st.hypHistory.add(HypRecord(50000L * 16, 55000L * 16, hyp.map { it.copy() })) }
            st.prevTail = listOf(w("via", 53130, 53340, true), w("via", 53150, 53340, true))
            separateUnconfirmedBefore(st, 56000L * 16, "?", mut)
            return st
        }
        val stRule = setup(Mutant.NONE)
        val stMut = setup(Mutant.NO_BATCH_DEDUPE)
        h.chk("W1m-mutante-sem-dedupe-de-lote-detectado", "MUTANTE",
            "regra: 1 via; mutante NO_BATCH_DEDUPE: 2 via (detectado)",
            "regra=${stRule.committed.count { it.norm == "via" }} mutante=${stMut.committed.count { it.norm == "via" }}",
            stRule.committed.count { it.norm == "via" } == 1 && stMut.committed.count { it.norm == "via" } == 2,
            note = "ASW1W SS2.1: mutante que salva duplicado no mesmo evento eh executado e detectado")
    }
    // W2m (mutante SS2.2): sem a guarda de loop na repeticao, o loop e commitado (detectado).
    run {
        fun setup(mut: Mutant): StreamState {
            val st = StreamState()
            val loopW = listOf(w("parte", 10000, 10500, true), w("da", 10500, 10700, true), w("proxima", 10700, 11400, true))
            st.loopRegions.add(10000L * 16 to 11400L * 16)
            repeat(3) { st.hypHistory.add(HypRecord(9000L * 16, 12000L * 16, loopW.map { it.copy() })) }
            st.prevTail = loopW.map { it.copy() }
            separateUnconfirmedBefore(st, 12000L * 16, "?", mut)
            return st
        }
        val stRule = setup(Mutant.NONE)
        val stMut = setup(Mutant.LOOP_SAVES_REPEAT)
        h.chk("W2m-mutante-salva-loop-por-repeticao-detectado", "MUTANTE",
            "regra: 0 do loop commitadas; mutante LOOP_SAVES_REPEAT: 3 (detectado)",
            "regra=${stRule.committed.size} mutante=${stMut.committed.size} mut=${stMut.committedText()}",
            stRule.committed.isEmpty() && stMut.committed.size == 3,
            note = "ASW1W SS2.2: mutante que salva loop por repeticao eh executado e detectado")
    }
}

// ---------------- ASW1Z: guardas de silencio e de repeticao no texto confirmado ----------------
fun casoAsW1Z(h: Harness) {
    fun bigramCount(st: StreamState, a: String, b: String): Int {
        val n = st.committed.map { it.norm }
        var c = 0
        for (i in 0 until n.size - 1) if (n[i] == a && n[i + 1] == b) c++
        return c
    }

    // Z1 (repeticao montada aos poucos, espelho F-BAIXA-46/tiny): nenhum append isolado forma o
    // padrao; a terceira ocorrencia do bigrama "que eu" so aparece na concatenacao
    // committed + candidatas. A guarda 3.1 tem de reter as palavras que a completariam.
    // RED na ASW1Y: committed termina com 3x "que eu" e terminal SUCCESS.
    run {
        val st = StreamState()
        val base = listOf("e", "o", "que", "eu", "vou", "fazer", "é")
        base.forEachIndexed { i, s ->
            val w = Word(s, Contract.norm(s), 0, i * 400L * 16, (i + 1) * 400L * 16, false, 6000, 14, true)
            st.committed.add(w); st.committedInWindow.add(w)
        }
        st.published.add(st.committedText())
        val tail = listOf("que", "eu", "vou", "fazer", "o", "que", "eu", "vou", "fazer")
        val seq = mutableListOf<String>()
        val counts = mutableListOf<Int>()
        for (k in tail.indices) {
            seq.add(tail[k])
            val raw = base + seq
            val segs = raw.mapIndexed { i, s -> seg(s, i * 400L, (i + 1) * 400L) }
            drive(st, inp(raw, 0, 12000, Reason.STREAMING, "SEGMENT", segments = segs))
            counts.add(bigramCount(st, "que", "eu"))
        }
        val term = finalize(st)
        h.chk("Z1-repeticao-montada-passa-a-passa", "ASW1Z",
            "bigrama 'que eu' no maximo 2x em COMMITTED em todas as passadas; retidas contadas; PARTIAL",
            "porPassada=$counts committedFim='${st.committedText()}' queEu=${bigramCount(st, "que", "eu")} forced=${st.forcedText()} term=$term",
            counts.all { it <= 2 } && st.forced.isEmpty() && term == "PARTIAL",
            note = "ASW1Z SS3.1: cada append era legal isolado; o padrao so existe na concatenacao confirmada")
    }
    // Z1b (espelho C1/val625 ONNX 'libre a'): terceira ocorrencia completada por candidata.
    run {
        val st = StreamState()
        val base = listOf("fala", "normal", "libre", "a")
        base.forEachIndexed { i, s ->
            val w = Word(s, Contract.norm(s), 0, i * 500L * 16, (i + 1) * 500L * 16, false, 4000, 8, true)
            st.committed.add(w); st.committedInWindow.add(w)
        }
        st.published.add(st.committedText())
        val tail = listOf("libre", "a", "libre", "a", "libre", "a")
        val seq = mutableListOf<String>()
        val counts = mutableListOf<Int>()
        for (k in tail.indices) {
            seq.add(tail[k])
            val raw = base + seq
            drive(st, inp(raw, 0, 12000, Reason.STREAMING, "SEGMENT", segments = raw.mapIndexed { i, s -> seg(s, i * 500L, (i + 1) * 500L) }))
            counts.add(bigramCount(st, "libre", "a"))
        }
        val term = finalize(st)
        h.chk("Z1b-libre-a-nao-triplica", "ASW1Z",
            "bigrama 'libre a' no maximo 2x; PARTIAL; nada em forced[]",
            "porPassada=$counts committedFim='${st.committedText()}' libreA=${bigramCount(st, "libre", "a")} forced=${st.forcedText()} term=$term",
            counts.all { it <= 2 } && st.forced.isEmpty() && term == "PARTIAL",
            note = "ASW1Z SS3.1: sonda ONNX C1/val625 (libre a 3x) reproduzida em JVM")
    }
    // Z2 (silencio comprovado, espelho F-SILENCIO large): as palavras do fechamento tem span
    // inteiramente coberto por evidencia SILENCE -> nao entram em COMMITTED e o terminal e NO_SPEECH.
    // RED na ASW1Y: 'Legenda por Sonia E ai' commitado com PARTIAL.
    run {
        val st = StreamState()
        val words = listOf("Legenda", "por", "Sônia", "e", "aí")
        val ev = listOf(Evidence.silence(0, 12000L * 16))
        drive(st, inp(words, 0, 12000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg(words.joinToString(" "), 0, 11000)), evidence = ev, pad = true).copy(evidenceAbs = ev))
        val term = finalize(st)
        h.chk("Z2-silencio-comprovado-nao-commita", "ASW1Z",
            "committed vazio; forced vazio; NO_SPEECH",
            "committed='${st.committedText()}' forced='${st.forcedText()}' term=$term",
            st.committed.isEmpty() && st.forced.isEmpty() && term == "NO_SPEECH",
            note = "ASW1Z SS3.2: barreira de silencio comprovado antes da confirmacao")
    }
    // Z2b (espelho F-SILENCIO ONNX): fragmento curto tambem barrado.
    run {
        val st = StreamState()
        val words = listOf("Eu", "vou", "fazer")
        val ev = listOf(Evidence.silence(0, 9000L * 16))
        drive(st, inp(words, 0, 9000, Reason.FINAL_STOP, "SEGMENT",
            segments = listOf(seg(words.joinToString(" "), 0, 8000)), evidence = ev, pad = true).copy(evidenceAbs = ev))
        val term = finalize(st)
        h.chk("Z2b-silencio-onnx-nao-commita", "ASW1Z",
            "committed vazio; NO_SPEECH",
            "committed='${st.committedText()}' term=$term",
            st.committed.isEmpty() && term == "NO_SPEECH",
            note = "ASW1Z SS3.2: mesma barreira na sonda ONNX")
    }
    // Z2c (negativo): palavra que CRUZA a fronteira fala/silencio segue o caminho normal.
    run {
        val st = StreamState()
        val ev = listOf(Evidence.silence(2000L * 16, 6000L * 16))
        val words = listOf("bom", "dia", "pessoal")
        val wt = listOf(seg("bom", 0, 1200), seg("dia", 900, 2100), seg("pessoal", 1800, 3000))
        drive(st, inp(words, 0, 7000, Reason.FINAL_STOP, "SEGMENT",
            segments = wt, evidence = ev, pad = true, wordTimes = wt).copy(evidenceAbs = ev))
        val term = finalize(st)
        h.chk("Z2c-fronteira-nao-descarta", "ASW1Z",
            "palavras que cruzam/encostam na fronteira continuam confirmadas; 0 descartes",
            "committed='${st.committedText()}' discSil=${st.discardedOverSilence} term=$term",
            st.committed.size == 3 && st.discardedOverSilence == 0,
            note = "ASW1Z SS3.2: so o span INTEIRAMENTE coberto e barrado (negativo obrigatorio)")
    }
    // Z1c: recibo da guarda de repeticao (contagem honesta, nada em forced[]).
    run {
        val st = StreamState()
        val base = listOf("e", "o", "que", "eu", "vou", "fazer", "é")
        base.forEachIndexed { i, s ->
            val w = Word(s, Contract.norm(s), 0, i * 400L * 16, (i + 1) * 400L * 16, false, 6000, 14, true)
            st.committed.add(w); st.committedInWindow.add(w)
        }
        val tail = listOf("que", "eu", "vou", "fazer", "o", "que", "eu", "vou", "fazer")
        val seq = mutableListOf<String>()
        for (k in tail.indices) {
            seq.add(tail[k])
            val raw = base + seq
            drive(st, inp(raw, 0, 12000, Reason.STREAMING, "SEGMENT",
                segments = raw.mapIndexed { i, s -> seg(s, i * 400L, (i + 1) * 400L) }))
        }
        val term = finalize(st)
        h.chk("Z1c-loop-retido-contado", "ASW1Z",
            "unresolvedLoopHeld>=1; loopGuardHeld>=1; forced vazio; PARTIAL",
            "unresHeld=${st.unresolvedLoopHeld} loopGuardHeld=${st.loopGuardHeld} unres=${st.unresolvedDropped} forced=${st.forcedText()} term=$term",
            st.unresolvedLoopHeld >= 1 && st.loopGuardHeld >= 1 && st.forced.isEmpty() && term == "PARTIAL",
            note = "ASW1Z SS3.1: palavras que completariam o padrao saem contadas, nunca em forced[]")
    }
    // Z1d (negativo): repeticao legitima distante -- "a gente" 3x com >16 palavras entre ocorrencias.
    run {
        val st = StreamState()
        fun wd(s: String, i: Int) = Word(s, Contract.norm(s), 0, i * 300L * 16, (i + 1) * 300L * 16, false, 1000, 1, true)
        val pre = mutableListOf<String>()
        pre += listOf("a", "gente"); pre += List(20) { "palavra$it" }
        pre += listOf("a", "gente"); pre += List(6) { "outra$it" }
        pre.forEachIndexed { i, s -> st.committed.add(wd(s, i)) }
        val acc = mutableListOf<Word>()
        var held = 0
        for ((j, s) in listOf("a", "gente").withIndex()) {
            val w = wd(s, 100 + j)
            when (admitWord(st, w, acc, null, Mutant.NONE)) { "L" -> held++; else -> acc.add(w) }
        }
        h.chk("Z1d-repeticao-legitima-distante", "ASW1Z",
            "0 retidas; terceira 'a gente' distante admitida",
            "held=$held admitidas=${acc.map { it.surface }} unresHeld=${st.unresolvedLoopHeld}",
            held == 0 && acc.size == 2 && st.unresolvedLoopHeld == 0,
            note = "ASW1Z SS3.1: vizinhanca local (16 palavras/12 s) nao pega repeticao legitima distante")
    }
    // Z1e (negativo): numeros repetidos (duas vezes 'novecentos e noventa e nove') nao sao loop.
    run {
        val st = StreamState()
        fun wd(s: String, i: Int) = Word(s, Contract.norm(s), 0, i * 300L * 16, (i + 1) * 300L * 16, false, 1000, 1, true)
        val seq = listOf("novecentos", "e", "noventa", "e", "nove", "reais") +
            listOf("novecentos", "e", "noventa", "e", "nove", "reais") + listOf("dois", "dois")
        val acc = mutableListOf<Word>()
        var held = 0
        for ((i, s) in seq.withIndex()) {
            val w = wd(s, 100 + i)
            when (admitWord(st, w, acc, null, Mutant.NONE)) { "L" -> held++; else -> acc.add(w) }
        }
        h.chk("Z1e-numeros-repetidos-nao-sao-loop", "ASW1Z",
            "0 retidas; repeticao de numeros admitida",
            "held=$held admitidas=${acc.size}/${seq.size}",
            held == 0 && acc.size == seq.size,
            note = "ASW1Z SS3.1: repeticao legitima de numeros nao e padrao degenerado")
    }
    // Z1f (mutante): guarda SO na hipotese -- o loop montado em passadas volta a entrar em COMMITTED.
    run {
        val st = StreamState()
        val base = listOf("e", "o", "que", "eu", "vou", "fazer", "é")
        base.forEachIndexed { i, s ->
            val w = Word(s, Contract.norm(s), 0, i * 400L * 16, (i + 1) * 400L * 16, false, 6000, 14, true)
            st.committed.add(w); st.committedInWindow.add(w)
        }
        val tail = listOf("que", "eu", "vou", "fazer", "o", "que", "eu", "vou", "fazer")
        val seq = mutableListOf<String>()
        for (k in tail.indices) {
            seq.add(tail[k])
            val raw = base + seq
            drive(st, inp(raw, 0, 12000, Reason.STREAMING, "SEGMENT", mutant = Mutant.LOOP_GUARD_HYPOTHESIS_ONLY,
                segments = raw.mapIndexed { i, s -> seg(s, i * 400L, (i + 1) * 400L) }))
        }
        h.chk("Z1f-mutante-guarda-so-na-hipotese", "ASW1Z",
            "mutante DETECTADO: 'que eu' 3x em COMMITTED",
            "queEu=${bigramCount(st, "que", "eu")} committedFim='${st.committedText()}'",
            bigramCount(st, "que", "eu") >= 3,
            note = "ASW1Z SS3.1: guarda so na hipotese nao impede o loop montado aos poucos (mutante executavel)")
    }
    // Z1g (mutante): guarda que reescreve o confirmado.
    run {
        val st = StreamState()
        val base = listOf("e", "o", "que", "eu", "vou", "fazer", "é")
        base.forEachIndexed { i, s ->
            val w = Word(s, Contract.norm(s), 0, i * 400L * 16, (i + 1) * 400L * 16, false, 6000, 14, true)
            st.committed.add(w); st.committedInWindow.add(w)
        }
        val tail = listOf("que", "eu", "vou", "fazer", "o", "que", "eu", "vou", "fazer")
        val seq = mutableListOf<String>()
        for (k in tail.indices) {
            seq.add(tail[k])
            val raw = base + seq
            drive(st, inp(raw, 0, 12000, Reason.STREAMING, "SEGMENT", mutant = Mutant.LOOP_GUARD_REWRITE,
                segments = raw.mapIndexed { i, s -> seg(s, i * 400L, (i + 1) * 400L) }))
        }
        h.chk("Z1g-mutante-reescreve-confirmado", "ASW1Z",
            "mutante DETECTADO: reescrita de COMMITTED registrada",
            "rewritten=${st.loopGuardRewritten} committedFim='${st.committedText()}'",
            st.loopGuardRewritten >= 1,
            note = "ASW1Z SS3.1: nada ja confirmado pode ser reescrito (mutante executavel)")
    }
    // Z1h (mutante): guarda que despeja as retidas em forced[].
    run {
        val st = StreamState()
        val base = listOf("e", "o", "que", "eu", "vou", "fazer", "é")
        base.forEachIndexed { i, s ->
            val w = Word(s, Contract.norm(s), 0, i * 400L * 16, (i + 1) * 400L * 16, false, 6000, 14, true)
            st.committed.add(w); st.committedInWindow.add(w)
        }
        val tail = listOf("que", "eu", "vou", "fazer", "o", "que", "eu", "vou", "fazer")
        val seq = mutableListOf<String>()
        for (k in tail.indices) {
            seq.add(tail[k])
            val raw = base + seq
            drive(st, inp(raw, 0, 12000, Reason.STREAMING, "SEGMENT", mutant = Mutant.LOOP_GUARD_FORCES,
                segments = raw.mapIndexed { i, s -> seg(s, i * 400L, (i + 1) * 400L) }))
        }
        h.chk("Z1h-mutante-despeja-em-forced", "ASW1Z",
            "mutante DETECTADO: loop retido apareceu em forced[]",
            "forced='${st.forcedText()}' forcedWords=${st.forced.size}",
            st.forced.isNotEmpty(),
            note = "ASW1Z SS3.1: loop retido nunca vai para forced[] (mutante executavel)")
    }
    // Z2d: margem do detector absoluto (PCM sintetico: -50 dBFS x -46 dBFS; nao e prova acustica).
    run {
        fun pcmConst(n: Int, amp: Int): ShortArray = ShortArray(n) { i -> if (i % 2 == 0) amp.toShort() else (-amp).toShort() }
        val sil = pcmConst(32000, 104)   // ~-50 dBFS
        val low = pcmConst(32000, 190)   // ~-44,7 dBFS (fala baixa, acima do piso -46)
        val evSil = asw1zSilenceAbs(sil, 0, sil.size.toLong())
        val evLow = asw1zSilenceAbs(low, 0, low.size.toLong())
        val evLowMut = asw1zSilenceAbs(low, 0, low.size.toLong(), ceilDbfs = -42.0, speechGateDbfs = -42.0)
        val covSil = Contract.silenceCovers(evSil, 0, sil.size.toLong())
        val covLow = Contract.silenceCovers(evLow, 0, low.size.toLong())
        val covLowMut = Contract.silenceCovers(evLowMut, 0, low.size.toLong())
        h.chk("Z2d-margem-silencio-x-fala-baixa", "ASW1Z",
            "-50 dBFS vira silencio; -46 dBFS nao; mutante de limiar (-42) descarta fala baixa (DETECTADO)",
            "evSil=${evSil.size} covSil=$covSil evLow=${evLow.size} covLow=$covLow covLowMut=$covLowMut (mutante de limiar/gate -42: DETECTADO)",
            covSil && !covLow && covLowMut,
            note = "ASW1Z SS3.2: detector absoluto <= -49 dBFS, corrida >=240 ms; sinais sinteticos rotulados")
    }
    // Z2e (mutante): barreira que descarta por QUALQUER sobreposicao (nao so span inteiramente coberto).
    run {
        val st = StreamState()
        val ev = listOf(Evidence.silence(2000L * 16, 6000L * 16))
        val words = listOf("bom", "dia", "pessoal")
        val wt = listOf(seg("bom", 0, 1200), seg("dia", 900, 2100), seg("pessoal", 1800, 3000))
        drive(st, inp(words, 0, 7000, Reason.FINAL_STOP, "SEGMENT", segments = wt, pad = true,
            wordTimes = wt, mutant = Mutant.SILENCE_GUARD_OVERLAP_ANY).copy(evidenceAbs = ev))
        h.chk("Z2e-mutante-descarta-por-sobreposicao", "ASW1Z",
            "mutante DETECTADO: palavra que cruza a fronteira descartada",
            "committed='${st.committedText()}' discSil=${st.discardedOverSilence}",
            st.discardedOverSilence >= 1 && st.committed.size < 3,
            note = "ASW1Z SS3.2: so span INTEIRAMENTE coberto; sobreposicao parcial nao descarta (mutante executavel)")
    }
    // Z2f (negativo obrigatorio): F-BAIXA-46 (fala baixa) sem silencio absoluto -> nenhum descarte.
    run {
        val st = StreamState()
        val words = listOf("fala", "baixa", "constante", "sem", "silencio")
        drive(st, inp(words, 0, 6000, Reason.FINAL_STOP, "SEGMENT",
            segments = wordSegs(words, 0, 1000), pad = true).copy(evidenceAbs = emptyList()))
        val term = finalize(st)
        h.chk("Z2f-fala-baixa-sem-descarte", "ASW1Z",
            "0 descartes por silencio; fala confirmada; terminal sem barreira",
            "committed='${st.committedText()}' discSil=${st.discardedOverSilence} term=$term",
            st.discardedOverSilence == 0 && st.committed.size == 5 && term == "SUCCESS",
            note = "ASW1Z SS3.2: fala baixa nao e silencio (negativo obrigatorio)")
    }
}

fun casoAsW1ZB(h: Harness) {
    fun wd(s: String, aMs: Long, bMs: Long, tok: Boolean = true, segs: Int = 1) =
        Word(s, Contract.norm(s), 0, aMs * 16L, bMs * 16L, false, 1200, segs, tok)

    // Z3a: FINAL_STOP vazio com pendencia INTEIRAMENTE coberta por evidencia absoluta.
    run {
        val st = StreamState()
        val w = wd("Legenda", 0, 4000, tok = false)
        st.pendingDiv = listOf(w); st.prevTail = listOf(w)
        val ev = listOf(Evidence.silence(0, 12000L * 16))
        drive(st, PassInput(words = emptyList(), wsSample = 0, weSample = 12000L * 16,
            reason = Reason.FINAL_STOP, evidenceAbs = ev, declaredLevel = "SEGMENT"))
        val term = finalize(st)
        h.chk("Z3a-fechamento-vazio-abs-mata", "ASW1ZB",
            "descarte por silencio absoluto; unresolved=0; NO_SPEECH",
            "discSil=${st.discardedOverSilence} discEmpty=${st.discardedOverSilenceEmpty} unres=${st.unresolvedDropped} term=$term",
            st.discardedOverSilence == 1 && st.discardedOverSilenceEmpty == 1 && st.unresolvedDropped == 0 && term == "NO_SPEECH",
            note = "ASW1ZB SS3.1: fechamento usa a evidencia absoluta da barreira 3.2")
    }
    // Z3b: FINAL_STOP com hipotese que confirma outra palavra e pendencia coberta pelo abs.
    run {
        val st = StreamState()
        val pend = wd("Legenda", 0, 2000, tok = false)
        st.pendingDiv = listOf(pend)
        val ev = listOf(Evidence.silence(0, 3000L * 16))
        val raw = listOf("fala")
        val segs = listOf(seg("fala", 5000, 6000))
        drive(st, inp(raw, 0, 7000, Reason.FINAL_STOP, "SEGMENT", segments = segs, pad = true).copy(evidenceAbs = ev))
        val term = finalize(st)
        h.chk("Z3b-fechamento-pendencia-abs", "ASW1ZB",
            "pendencia coberta descartada; 'fala' confirmada; unresolved=0",
            "committed='${st.committedText()}' discSil=${st.discardedOverSilence} discClosure=${st.discardedOverSilenceClosure} unres=${st.unresolvedDropped} term=$term",
            st.discardedOverSilence == 1 && st.discardedOverSilenceClosure == 1 && st.unresolvedDropped == 0 &&
                st.committedText() == "fala" && term == "SUCCESS",
            note = "ASW1ZB SS3.1: so a pendencia inteiramente coberta e descartada")
    }
    // Z3c: saida de janela (exit) com pendencia coberta pelo abs.
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 200)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val pend = wd("cauda", 1200, 1800)
        st.prevTail = listOf(pend)
        val ev = listOf(Evidence.silence(0, 1800L * 16))
        drive(st, inp(listOf("depois"), 2000, 5000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("depois", 2000, 3000))).copy(evidenceAbs = ev))
        h.chk("Z3c-exit-abs-descarta", "ASW1ZB",
            "descarte por abs no exit; nao conta unresolvedExit",
            "discSil=${st.discardedOverSilence} discExit=${st.discardedOverSilenceExit} unresExit=${st.unresolvedExit} committed='${st.committedText()}'",
            st.discardedOverSilence == 1 && st.discardedOverSilenceExit == 1 && st.unresolvedExit == 0,
            note = "ASW1ZB SS3.1: saida de janela consulta a evidencia absoluta")
    }
    // Z3d (negativo): palavra que CRUZA a fronteira do silencio nao e descartada.
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 50)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val pend = wd("cruza", 800, 1500)
        st.prevTail = listOf(pend)
        val ev = listOf(Evidence.silence(1000L * 16, 2000L * 16))
        drive(st, inp(listOf("depois"), 1600, 4000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("depois", 1000, 2000))).copy(evidenceAbs = ev))
        h.chk("Z3d-fronteira-exit-nao-descarta", "ASW1ZB",
            "palavra que cruza a fronteira nao e descartada; segue o caminho atual",
            "discSil=${st.discardedOverSilence} unresExit=${st.unresolvedExit}",
            st.discardedOverSilence == 0 && st.unresolvedExit >= 1,
            note = "ASW1ZB SS3.1: so span inteiramente coberto")
    }
    // Z3e (negativo F-BAIXA): sem evidencia absoluta, nada e descartado.
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 100)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val pend = wd("fala", 900, 1300)
        st.prevTail = listOf(pend)
        drive(st, inp(listOf("baixa"), 1600, 4000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("baixa", 1000, 2000))).copy(evidenceAbs = emptyList()))
        h.chk("Z3e-fala-baixa-exit-sem-descarte", "ASW1ZB",
            "0 descartes; pendencia segue unresolved",
            "discSil=${st.discardedOverSilence} unresExit=${st.unresolvedExit}",
            st.discardedOverSilence == 0 && st.unresolvedExit >= 1,
            note = "ASW1ZB SS3.1: fala baixa nao e silencio (negativo obrigatorio)")
    }
    // Z3f (mutante): barreira desligada deixa de descartar no fechamento.
    run {
        val st = StreamState()
        val w = wd("Legenda", 0, 4000, tok = false)
        st.pendingDiv = listOf(w); st.prevTail = listOf(w)
        val ev = listOf(Evidence.silence(0, 12000L * 16))
        drive(st, PassInput(words = emptyList(), wsSample = 0, weSample = 12000L * 16,
            reason = Reason.FINAL_STOP, evidenceAbs = ev, declaredLevel = "SEGMENT",
            mutant = Mutant.SILENCE_BARRIER_OFF))
        h.chk("Z3f-mutante-barreira-off", "ASW1ZB",
            "mutante DETECTADO: sem descarte, unresolved>=1",
            "discSil=${st.discardedOverSilence} unres=${st.unresolvedDropped}",
            st.discardedOverSilence == 0 && st.unresolvedDropped >= 1,
            note = "ASW1ZB SS3.1: a correcao e a evidencia absoluta; desligar a barreira volta a unresolved")
    }
    // Z4a: duplicacao no mesmo audio (caso medido C1/tiny WORD: de/hoje a ~46,4 s e ~47,2 s).
    run {
        val st = StreamState()
        st.committed.add(wd("de", 46380, 46600)); st.committed.add(wd("hoje", 46900, 47230))
        val dupDe = wd("de", 47240, 47390)
        val dupHoje = wd("hoje", 47390, 47910)
        val distant = wd("de", 56000, 56200)
        val ok = spanDuplicate(st, dupDe, emptyList(), Mutant.NONE) &&
            spanDuplicate(st, dupHoje, emptyList(), Mutant.NONE) &&
            !spanDuplicate(st, distant, emptyList(), Mutant.NONE)
        h.chk("Z4a-duplicacao-mesmo-audio", "ASW1ZB",
            "de/hoje a ~47,2 s detectados; mesma palavra a ~56 s nao",
            "dupDe=${spanDuplicate(st, dupDe, emptyList(), Mutant.NONE)} dupHoje=${spanDuplicate(st, dupHoje, emptyList(), Mutant.NONE)} distant=${spanDuplicate(st, distant, emptyList(), Mutant.NONE)}",
            ok, note = "ASW1ZB SS2.4/SS3.2: tolerancia de span pre-registrada (1000 ms)")
    }
    // Z4b (negativo): repeticao legitima em audio distinto (> tolerancia).
    run {
        val st = StreamState()
        st.committed.add(wd("de", 1000, 1200)); st.committed.add(wd("hoje", 1200, 1500))
        val laterDe = wd("de", 3500, 3700); val laterHoje = wd("hoje", 3700, 4000)
        h.chk("Z4b-repeticao-legitima-distante", "ASW1ZB",
            "0 duplicacoes; repeticao falada em faixa distinta preservada",
            "de=${spanDuplicate(st, laterDe, emptyList(), Mutant.NONE)} hoje=${spanDuplicate(st, laterHoje, emptyList(), Mutant.NONE)}",
            !spanDuplicate(st, laterDe, emptyList(), Mutant.NONE) && !spanDuplicate(st, laterHoje, emptyList(), Mutant.NONE),
            note = "ASW1ZB SS3.2: dedupe so no mesmo audio; audio distinto e fala legitima")
    }
    // Z4c (mutante): dedupe so por overlap >=50% deixa passar o caso medido.
    run {
        val st = StreamState()
        st.committed.add(wd("de", 46380, 46600)); st.committed.add(wd("hoje", 46900, 47230))
        h.chk("Z4c-mutante-overlap-only", "ASW1ZB",
            "mutante DETECTADO: nao detecta a duplicacao de ~47,2 s",
            "dupDe=${spanDuplicate(st, wd("de", 47240, 47390), emptyList(), Mutant.DEDUPE_OVERLAP_ONLY)}",
            !spanDuplicate(st, wd("de", 47240, 47390), emptyList(), Mutant.DEDUPE_OVERLAP_ONLY),
            note = "ASW1ZB SS3.2: overlap >=50% sozinho nao pega a reemissao deslocada")
    }
    // Z4d: dedupe contextual -- a frase duplicada cai no mesmo audio, a repeticao
    // legitima de uma palavra comum em faixa distinta nao.
    run {
        val st = StreamState()
        val d0 = wd("de", 46380, 46600); val h0 = wd("hoje", 46900, 47230)
        st.committed.add(d0); st.committed.add(h0)
        val d1 = wd("de", 47240, 47390); val h1 = wd("hoje", 47390, 47910)
        val dupPhrase = spanDuplicateInContext(st, d1, emptyList(), Mutant.NONE, nextContext = h1) &&
            spanDuplicateInContext(st, h1, emptyList(), Mutant.NONE, prevContext = d1)
        val st2 = StreamState()
        st2.committed.add(wd("e", 1000, 1120)); st2.committed.add(wd("o", 1120, 1250))
        st2.committed.add(wd("e", 3500, 3620)); st2.committed.add(wd("o", 3620, 3750))
        val legitDe = spanDuplicateInContext(st2, wd("e", 6000, 6120), emptyList(), Mutant.NONE,
            prevContext = wd("o", 5900, 6000), nextContext = wd("o", 6120, 6250))
        h.chk("Z4d-dedupe-contextual", "ASW1ZB",
            "frase duplicada no mesmo audio detectada; 'e/o' em faixas distintas preservado",
            "dupDe=$dupPhrase legitDe=$legitDe",
            dupPhrase && !legitDe,
            note = "ASW1ZB SS2.4/SS3.2: contexto + faixa da frase; repeticao falada legitima preservada")
    }
    // Z5a: exit confirma a pendente mais antiga com token + presenca >=3.
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 200)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val pend = wd("cauda", 1200, 1800)
        st.pendingDiv = listOf(pend); st.prevTail = listOf(pend)
        repeat(3) { st.hypHistory.add(HypRecord(0, 5000L * 16, listOf(pend.copy()))) }
        drive(st, inp(listOf("depois"), 2000, 5000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("depois", 2000, 3000))))
        h.chk("Z5a-exit-teto-confirma", "ASW1ZB",
            "exitCeilingConfirmed=1; committed contem 'cauda'; unresolvedExit=0",
            "conf=${st.exitCeilingConfirmed} unresExit=${st.unresolvedExit} committed='${st.committedText()}'",
            st.exitCeilingConfirmed == 1 && st.unresolvedExit == 0 && st.committedText().contains("cauda"),
            note = "ASW1ZB SS3.3: mesma evidencia do teto na saida (token+presenca>=3), sem relocacao")
    }
    // Z5b (negativo): presenca 2 nao confirma.
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 200)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val pend = wd("cauda", 1200, 1800)
        st.pendingDiv = listOf(pend); st.prevTail = listOf(pend)
        repeat(2) { st.hypHistory.add(HypRecord(0, 5000L * 16, listOf(pend.copy()))) }
        drive(st, inp(listOf("depois"), 2000, 5000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("depois", 2000, 3000))))
        h.chk("Z5b-exit-presenca-2-nao-confirma", "ASW1ZB",
            "presenca 2 nao confirma; unresolvedExit>=1",
            "conf=${st.exitCeilingConfirmed} presShort=${st.exitCeilingPresenceShort} unresExit=${st.unresolvedExit}",
            st.exitCeilingConfirmed == 0 && st.exitCeilingPresenceShort == 1 && st.unresolvedExit >= 1,
            note = "ASW1ZB SS3.3: REPEAT_MIN_PASSES=3 e obrigatorio")
    }
    // Z5c (negativo): sem token nao confirma (diferenca da confirmacao retroativa proibida).
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 200)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val pend = wd("cauda", 1200, 1800, tok = false)
        st.pendingDiv = listOf(pend); st.prevTail = listOf(pend)
        repeat(3) { st.hypHistory.add(HypRecord(0, 5000L * 16, listOf(pend.copy()))) }
        drive(st, inp(listOf("depois"), 2000, 5000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("depois", 2000, 3000))))
        h.chk("Z5c-exit-sem-token-nao-confirma", "ASW1ZB",
            "sem token: nao confirma; unresolvedExit>=1",
            "conf=${st.exitCeilingConfirmed} noTok=${st.exitCeilingNoToken} unresExit=${st.unresolvedExit}",
            st.exitCeilingConfirmed == 0 && st.exitCeilingNoToken == 1 && st.unresolvedExit >= 1,
            note = "ASW1ZB SS3.3: contraparte sem token e a confirmacao retroativa que a ASW1W SS2.4 proibe")
    }
    // Z5d (negativo): palavra em regiao de loop nao confirma na saida.
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 200)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val pend = wd("cauda", 1200, 1800)
        st.pendingDiv = listOf(pend); st.prevTail = listOf(pend)
        st.loopRegions.add(1000L * 16 to 2000L * 16)
        repeat(3) { st.hypHistory.add(HypRecord(0, 5000L * 16, listOf(pend.copy()))) }
        drive(st, inp(listOf("depois"), 2000, 5000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("depois", 2000, 3000))))
        h.chk("Z5d-exit-loop-nao-confirma", "ASW1ZB",
            "loop: nao confirma; unresolvedExit>=1",
            "conf=${st.exitCeilingConfirmed} loop=${st.exitCeilingLoop} unresExit=${st.unresolvedExit}",
            st.exitCeilingConfirmed == 0 && st.exitCeilingLoop == 1 && st.unresolvedExit >= 1,
            note = "ASW1ZB SS3.3: dentro de regiao de loop segue unresolved")
    }
    // Z5e (mutante): salvar sem token (deve detectar).
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 200)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val pend = wd("cauda", 1200, 1800, tok = false)
        st.pendingDiv = listOf(pend); st.prevTail = listOf(pend)
        repeat(3) { st.hypHistory.add(HypRecord(0, 5000L * 16, listOf(pend.copy()))) }
        drive(st, inp(listOf("depois"), 2000, 5000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("depois", 2000, 3000)), mutant = Mutant.EXIT_CEILING_NO_TOKEN))
        h.chk("Z5e-mutante-salva-sem-token", "ASW1ZB",
            "mutante DETECTADO: confirma sem token",
            "conf=${st.exitCeilingConfirmed} committed='${st.committedText()}'",
            st.exitCeilingConfirmed == 1,
            note = "ASW1ZB SS3.3: mutante executavel que ignora a prova de token")
    }
    // Z5f (mutante): salvar com presenca 2 (deve detectar).
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 200)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val pend = wd("cauda", 1200, 1800)
        st.pendingDiv = listOf(pend); st.prevTail = listOf(pend)
        repeat(2) { st.hypHistory.add(HypRecord(0, 5000L * 16, listOf(pend.copy()))) }
        drive(st, inp(listOf("depois"), 2000, 5000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("depois", 2000, 3000)), mutant = Mutant.EXIT_CEILING_PRESENCE2))
        h.chk("Z5f-mutante-presenca-2", "ASW1ZB",
            "mutante DETECTADO: confirma com presenca 2",
            "conf=${st.exitCeilingConfirmed} committed='${st.committedText()}'",
            st.exitCeilingConfirmed == 1,
            note = "ASW1ZB SS3.3: mutante executavel que afrouxa REPEAT_MIN_PASSES")
    }
    // Z5g: so a MAIS ANTIGA pendente e confirmada (ordem preservada, sem lacuna).
    run {
        val st = StreamState()
        val prev = wd("antes", 0, 200)
        st.committed.add(prev); st.committedInWindow.add(prev)
        val p1 = wd("cauda", 1200, 1800); val p2 = wd("outra", 1900, 2400)
        st.pendingDiv = listOf(p1, p2); st.prevTail = listOf(p1, p2)
        repeat(3) { st.hypHistory.add(HypRecord(0, 5000L * 16, listOf(p1.copy(), p2.copy()))) }
        drive(st, inp(listOf("depois"), 2600, 5000, Reason.STREAMING, "SEGMENT",
            segments = listOf(seg("depois", 2000, 3000))))
        h.chk("Z5g-exit-so-a-mais-antiga", "ASW1ZB",
            "confirma 1 (a mais antiga); a segunda segue unresolved",
            "conf=${st.exitCeilingConfirmed} unresExit=${st.unresolvedExit} committed='${st.committedText()}'",
            st.exitCeilingConfirmed == 1 && st.unresolvedExit == 1,
            note = "ASW1ZB SS3.3: regra vale so para a pendente mais antiga, sem lacuna e sem relocacao")
    }
}

// ---------------- ASW4: driver (substitui o `main` da referencia) ----------------
/**
 * Executa TODOS os casos da suite ASW1 na mesma ordem do `main` da linha PC,
 * inclusive o toggle de `GuardFlags.spanDedupe` em torno dos SIMs. Devolve a
 * lista de casos para o runner JUnit (um teste por caso).
 */
fun runAllReferenceCases(reproPath: String?): List<CaseResult> {
    val h = Harness()
    casoRepro(h, reproPath)
    casoPcm(h)
    casoR1(h)
    casoR2(h)
    casoR3(h)
    casoR4(h)
    casoGate(h)
    casoMutantes(h)
    casoAdaptadores(h)
    casoPropriedades(h)
    val simDedupe = GuardFlags.spanDedupe
    GuardFlags.spanDedupe = false
    try {
        casoSims(h)
    } finally {
        GuardFlags.spanDedupe = simDedupe
    }
    casoAsW1R(h)
    casoAsW1S(h)
    casoAsW1T(h)
    casoAsW1U(h)
    casoAsW1V(h)
    casoAsW1W(h)
    casoAsW1Z(h)
    casoAsW1ZB(h)
    return h.cases.toList()
}
