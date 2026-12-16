/*
 * PORTE ASW4 - copia da suite de referencia da linha PC.
 * Origem: harness-fix2\AsW3FTestMain.kt
 * SHA-256: 00DFE8715ECCA1FFD25C6BDC9CA89B5FBC2E866F8C4E102F458C7DC65B6FA057
 * Diferenca: package do app, import de exitProcess removido e main removido (o driver e JUnit).
 */
package br.gov.sp.pcsp.launcher.livestream

import java.io.File

/**
 * ASW3F — testes focais do fecho do Parar (correção SS3.2).
 * F1 é o vermelho/verde do menor contraexemplo (console de pool x cauda);
 * F2/F2m exercitam a guarda de loop no FINAL_STOP e o mutante LOOP_SAVES_REPEAT;
 * F3 cobre a barreira de silêncio; F4 cobre fala no fim do arquivo com pad.
 */
fun asw3fWord(s: String, aMs: Long, bMs: Long): Word =
    Word(s, Contract.norm(s), -1, aMs * 16, bMs * 16, false, bMs - aMs, 1, false)

fun asw3fSeg(s: String, aMs: Long, bMs: Long): SegmentTime =
    SegmentTime(s, aMs.toDouble(), bMs.toDouble())

data class F1Out(val delta: List<String>, val unresolved: Int, val terminal: String, val committed: Int)

fun asw3fF1(): F1Out {
    val st = StreamState()
    val pool = listOf(
        asw3fWord("verificar", 15520, 16160), asw3fWord("a", 16160, 16230),
        asw3fWord("denuncia", 17080, 17670), asw3fWord("de", 18270, 18530),
        asw3fWord("som", 18530, 18930), asw3fWord("alto.", 17050, 17560),
    )
    st.committed.addAll(pool.map { it.copy() })
    st.committedInWindow.addAll(pool.map { it.copy() })
    st.prevTail = listOf(
        asw3fWord("A", 19300, 19380), asw3fWord("viatura", 19300, 19940),
        asw3fWord("segue", 19940, 20370), asw3fWord("em", 20380, 20440),
    )
    val words = listOf("A", "viatura", "segue", "em", "patrulhamento", "permanente.")
    val segs = listOf(asw3fSeg(words.joinToString(" "), 0, 5740))
    val wt = listOf(
        asw3fSeg("A", 0, 210), asw3fSeg("viatura", 310, 1840), asw3fSeg("segue", 1177, 1913),
        asw3fSeg("em", 2930, 3300), asw3fSeg("patrulhamento", 3560, 5700),
        asw3fSeg("permanente.", 4121, 5740),
    )
    val inp = PassInput(
        generation = 1, wsSample = 15760L * 16, weSample = 21500L * 16, words = words, segments = segs,
        reason = Reason.FINAL_STOP, declaredLevel = "SEGMENT", decodeEndSample = 21500L * 16,
        decodeHadPad = true, wordTimes = wt,
    )
    val r = onPass(st, inp)
    val term = finalize(st)
    return F1Out(r.delta, st.unresolvedDropped, term, st.committed.size)
}

fun asw3fLoop(mutant: Mutant, guardOn: Boolean): Triple<Int, Int, String> {
    val old = GuardFlags.loop
    GuardFlags.loop = guardOn
    try {
        val st = StreamState()
        val words = listOf("oi", "ruido", "ruido", "ruido", "ruido")
        val inp = PassInput(
            wsSample = 0L, weSample = 3000L * 16, words = words,
            segments = listOf(asw3fSeg(words.joinToString(" "), 0, 2900)),
            reason = Reason.FINAL_STOP, declaredLevel = "SEGMENT",
            decodeEndSample = 3000L * 16, decodeHadPad = true, mutant = mutant,
        )
        onPass(st, inp)
        val term = finalize(st)
        return Triple(st.committed.size, st.unresolvedDropped, term)
    } finally {
        GuardFlags.loop = old
    }
}

fun asw3fSilenceTail(): Triple<Int, Int, String> {
    val st = StreamState()
    val words = listOf("fala", "fim")
    val inp = PassInput(
        wsSample = 0L, weSample = 2000L * 16, words = words,
        segments = listOf(asw3fSeg(words.joinToString(" "), 0, 1900)),
        reason = Reason.FINAL_STOP, declaredLevel = "SEGMENT",
        decodeEndSample = 2000L * 16, decodeHadPad = true,
        evidence = listOf(Evidence.silence(0, 2000L * 16)),
        evidenceAbs = listOf(Evidence.silence(0, 2000L * 16)),
    )
    onPass(st, inp)
    val term = finalize(st)
    return Triple(st.committed.size, st.discardedOverSilence, term)
}

fun asw3fSpeechEnd(): Triple<Int, Int, String> {
    val st = StreamState()
    val words = listOf("ultima", "palavra", "fim")
    val inp = PassInput(
        wsSample = 5000L * 16, weSample = 9000L * 16, words = words,
        segments = listOf(asw3fSeg(words.joinToString(" "), 0, 3900)),
        reason = Reason.FINAL_STOP, declaredLevel = "SEGMENT",
        decodeEndSample = 9000L * 16, decodeHadPad = true,
    )
    onPass(st, inp)
    val term = finalize(st)
    return Triple(st.committed.size, st.unresolvedDropped, term)
}

// ---------------- ASW4: driver (substitui o `main` da referencia) ----------------
/** Executa os cinco casos focais F1-F4 e devolve a lista para o runner JUnit. */
fun runAllAsw3fChecks(): List<CaseResult> {
    val h = Harness()

    val f1 = asw3fF1()
    val f1ok = f1.delta == listOf("A", "viatura", "segue", "em", "patrulhamento", "permanente.") &&
        f1.unresolved == 0 && f1.terminal == "SUCCESS" && f1.committed == 12
    h.chk("F1-cut-cauda-final", "ASW3F", "delta=6 palavras da cauda, unresolved=0, term=SUCCESS, committed=12",
        "delta=${f1.delta.size} ${f1.delta} unres=${f1.unresolved} term=${f1.terminal} committed=${f1.committed}",
        f1ok, layer = "correcao-SS3.2", note = "menor contraexemplo: pool 'verificar a denuncia de som alto' x raw 'A viatura segue em patrulhamento permanente'")

    val loop = asw3fLoop(Mutant.NONE, true)
    val loopOk = loop.first == 1 && loop.second == 4 && loop.third == "PARTIAL"
    h.chk("F2-loop-final", "ASW3F", "guarda de loop no FINAL_STOP: so 'oi' confirmado, 4 unresolved, PARTIAL",
        "committed=${loop.first} unres=${loop.second} term=${loop.third}", loopOk, layer = "guarda-loop",
        note = "raw 'oi ruido x4' no FINAL_STOP")

    val loopMut = asw3fLoop(Mutant.LOOP_SAVES_REPEAT, false)
    val loopMutOk = loopMut.first >= 4 && loopMut.second == 0 && loopMut.third == "SUCCESS"
    h.chk("F2m-mutante-confirma-loop", "ASW3F", "mutante LOOP_SAVES_REPEAT confirma o loop (detectado: >=4 palavras, 0 unresolved, SUCCESS)",
        "committed=${loopMut.first} unres=${loopMut.second} term=${loopMut.third}", loopMutOk,
        layer = "mutante-loop", note = "mutante confirma 5 palavras; o teste F2 o detecta")

    val sil = asw3fSilenceTail()
    val silOk = sil.first == 0 && sil.second > 0 && sil.third == "NO_SPEECH"
    h.chk("F3-silencio-cauda", "ASW3F", "barreira de silencio: nenhuma palavra confirmada; NO_SPEECH",
        "committed=${sil.first} discarded=${sil.second} term=${sil.third}", silOk,
        layer = "barreira-silencio", note = "raw 'fala fim' coberto por silencio absoluto")

    val end = asw3fSpeechEnd()
    val endOk = end.first == 3 && end.second == 0 && end.third == "SUCCESS"
    h.chk("F4-fala-fim-arquivo", "ASW3F", "fala no fim do arquivo com pad: 3 confirmadas, unresolved=0, SUCCESS",
        "committed=${end.first} unres=${end.second} term=${end.third}", endOk, layer = "pad-fim",
        note = "janela final [5s,9s] + 300ms, decodeHadPad=true")

    return h.cases.toList()
}
