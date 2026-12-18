package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5C §2.1 — **duplicação no fecho (N1-B)** no núcleo portado.
 *
 * O contraexemplo sintético da classe: uma passada de fluxo confirma um trecho
 * (aqui "depois"/"paramos" em 37,26–38,60 s, mais a cauda até "tudo" em 46,50 s);
 * a `FINAL_STOP` começa dentro desse trecho (janela 37,26–48,00 s) e o texto
 * bruto reemite as mesmas palavras confirmadas com contexto alterado — o sufixo
 * exato do pool não casa (`finalCommittedPrefixCut = 0`) e os spans da
 * reemissão deslocam o bastante para o dedupe de span não acusar.
 *
 * Regra ASW5C: na `FINAL_STOP`, quando o corte por sufixo não encontra
 * alinhamento, a palavra do bruto cujo span termina antes do fim do último
 * confirmado (`committedCoverageEnd`) menos a tolerância pré-registrada de
 * incerteza de span ([Contract.FINAL_PREFIX_REEMIT_TOL_MS] = 2 ×
 * [Contract.DUP_SPAN_TOL_MS]) é reemissão do prefixo: não é anexada, conta em
 * `finalPrefixReemitDropped` e nunca reescreve `COMMITTED`.
 *
 * Negativos cobertos: fala nova logo após o confirmado e frase repetida pelo
 * falante em áudio novo (C4) têm de entrar; F1 (ASW3F C2 / C1) continua igual.
 * O mutante `FINAL_PREFIX_TEXT_ONLY` (corte só por texto) deixa a duplicação
 * passar — é o que o caso positivo acima detecta.
 */
class LiveFinalPrefixReemitTest {

    private fun word(s: String, aMs: Long, bMs: Long): Word =
        Word(s, Contract.norm(s), -1, aMs * 16, bMs * 16, false, bMs - aMs, 1, false)

    private fun seg(s: String, aMs: Long, bMs: Long): SegmentTime =
        SegmentTime(s, aMs.toDouble(), bMs.toDouble())

    /**
     * Estado do N1-B: "depois"/"paramos" confirmados em 37,26–38,60 s e a cauda
     * confirmada até "tudo" em 46,50 s (o último confirmado). Janela da FINAL_STOP
     * 37,26–48,00 s, como no recibo do aparelho.
     */
    private fun estadoN1b(): StreamState {
        val st = StreamState()
        val committed = listOf(
            word("de", 36000, 36200),
            word("festa", 36200, 36600),
            word("e", 36600, 36700),
            word("depois", 37260, 37800),
            word("paramos", 37800, 38600),
            word("para", 38600, 39000),
            word("tomar", 39000, 39500),
            word("um", 39500, 39700),
            word("cafe", 39700, 40200),
            word("no", 40200, 40400),
            word("posto", 40400, 41000),
            word("a", 45000, 45200),
            word("tarde", 45200, 45600),
            word("terminou", 45600, 46000),
            word("sem", 46000, 46200),
            word("pressa", 46200, 46400),
            word("tudo", 46400, 46500),
        )
        st.committed.addAll(committed.map { it.copy() })
        st.committedInWindow.addAll(committed.map { it.copy() })
        return st
    }

    /** `FINAL_STOP` 37,26–48,00 s: "depois paramos" com span deslocado (39,5–40,4 s) + cauda nova em 46,7 s. */
    private fun fechoN1b(mutant: Mutant): Pair<StreamState, PassResult> {
        val st = estadoN1b()
        val words = listOf("depois", "paramos", "e", "certo", "por", "hoje")
        val absoluteTimes = listOf(
            39500L to 39900L,
            39900L to 40400L,
            46700L to 46800L,
            46800L to 47000L,
            47000L to 47100L,
            47100L to 47250L,
        )
        val wt = absoluteTimes.map { (a, b) -> seg("", (a - 37260), (b - 37260)) }
        val inp = PassInput(
            generation = 1,
            wsSample = 37260L * 16,
            weSample = 48000L * 16,
            words = words,
            segments = listOf(seg(words.joinToString(" "), 2240, 9990)),
            reason = Reason.FINAL_STOP,
            declaredLevel = "SEGMENT",
            decodeEndSample = 48000L * 16,
            decodeHadPad = true,
            wordTimes = wt,
            mutant = mutant,
        )
        val r = onPass(st, inp)
        return st to r
    }

    @Test
    fun fechoNaoDuplicaReemissaoDoPrefixo() {
        val (st, r) = fechoN1b(Mutant.NONE)
        assertEquals(listOf("e", "certo", "por", "hoje"), r.delta)
        assertFalse(
            "reemissão do prefixo não pode ser anexada: ${st.committedText()}",
            st.committedText().contains("tudo depois paramos e"),
        )
        assertTrue(st.committedText().endsWith("tudo e certo por hoje"))
        assertEquals(2, st.finalPrefixReemitDropped)
    }

    @Test
    fun mutanteCorteSoPorTextoDeixaADuplicacaoPassar() {
        val (st, r) = fechoN1b(Mutant.FINAL_PREFIX_TEXT_ONLY)
        assertTrue(
            "mutante text-only anexa 'depois paramos' (duplicação)",
            st.committedText().contains("tudo depois paramos e"),
        )
        assertEquals(0, st.finalPrefixReemitDropped)
        assertTrue(r.delta.containsAll(listOf("depois", "paramos")))
    }

    @Test
    fun falaNovaLogoAposOConfirmadoEntra() {
        val st = estadoN1b()
        val words = listOf("meu", "filho", "chegou")
        val wt = listOf(
            seg("", 46700 - 37260, 47000 - 37260),
            seg("", 47000 - 37260, 47400 - 37260),
            seg("", 47400 - 37260, 47800 - 37260),
        )
        val inp = PassInput(
            wsSample = 37260L * 16, weSample = 48000L * 16, words = words,
            segments = listOf(seg(words.joinToString(" "), 9440, 9990)),
            reason = Reason.FINAL_STOP, declaredLevel = "SEGMENT",
            decodeEndSample = 48000L * 16, decodeHadPad = true, wordTimes = wt,
        )
        val r = onPass(st, inp)
        assertEquals(words, r.delta)
        assertEquals(0, st.finalPrefixReemitDropped)
        assertTrue(st.committedText().endsWith("tudo meu filho chegou"))
    }

    @Test
    fun falaNovaDentroDaCoberturaConfirmadaEntra() {
        // U7 (ASW1U) / C4 21,5 s: palavra nova cujo span cai antes do fim do
        // último confirmado NÃO é reemissão — não pode ser descartada só pelo span.
        val st = estadoN1b()
        val words = listOf("mano", "chegou")
        val wt = listOf(
            seg("", 40000 - 37260, 40400 - 37260),
            seg("", 46700 - 37260, 47100 - 37260),
        )
        val inp = PassInput(
            wsSample = 37260L * 16, weSample = 48000L * 16, words = words,
            segments = listOf(seg(words.joinToString(" "), 2740, 9990)),
            reason = Reason.FINAL_STOP, declaredLevel = "SEGMENT",
            decodeEndSample = 48000L * 16, decodeHadPad = true, wordTimes = wt,
        )
        val r = onPass(st, inp)
        assertEquals(words, r.delta)
        assertEquals(0, st.finalPrefixReemitDropped)
        assertTrue(st.committedText().endsWith("tudo mano chegou"))
    }

    @Test
    fun fraseRepetidaPeloFalanteEmAudioNovoEntra() {
        val st = estadoN1b()
        // C4: a mesma frase confirmada ("depois paramos"), agora em áudio novo (47,0–48,0 s).
        val words = listOf("depois", "paramos")
        val wt = listOf(
            seg("", 47000 - 37260, 47450 - 37260),
            seg("", 47450 - 37260, 47900 - 37260),
        )
        val inp = PassInput(
            wsSample = 37260L * 16, weSample = 48000L * 16, words = words,
            segments = listOf(seg(words.joinToString(" "), 9740, 10640)),
            reason = Reason.FINAL_STOP, declaredLevel = "SEGMENT",
            decodeEndSample = 48000L * 16, decodeHadPad = true, wordTimes = wt,
        )
        val r = onPass(st, inp)
        assertEquals(words, r.delta)
        assertEquals(0, st.finalPrefixReemitDropped)
        assertTrue(st.committedText().endsWith("tudo depois paramos"))
    }

    @Test
    fun palavraNovaComMesmaNormaLongeDaConfirmadaNaoEhReemissao() {
        // ASW5E §2.4 — a norma "tranquilo" existe em COMMITTED às 10 s, mas a
        // fala nova do fecho (25–26 s, antes do piso de 2 s do último
        // confirmado às 30,5 s) está longe do span confirmado e não está entre
        // as 8 últimas confirmadas. A regra antiga ("norma em qualquer ponto")
        // a descartava; a contraparte local a mantém.
        val st = StreamState()
        val committed = mutableListOf(word("tranquilo", 10000, 10500))
        for (i in 0 until 12) {
            committed.add(word("palavra$i", 12000 + i * 1000L, 12500 + i * 1000L))
        }
        committed.add(word("fim", 30000, 30500))
        st.committed.addAll(committed.map { it.copy() })
        st.committedInWindow.addAll(committed.map { it.copy() })
        val ws = 25000L * 16
        val we = 31000L * 16
        val inp = PassInput(
            generation = 1,
            wsSample = ws,
            weSample = we,
            words = listOf("tranquilo"),
            segments = listOf(seg("tranquilo", 0, 1000)),
            reason = Reason.FINAL_STOP,
            declaredLevel = "SEGMENT",
            decodeEndSample = we,
            decodeHadPad = false,
            wordTimes = emptyList(),
        )
        val r = onPass(st, inp)
        assertEquals(0, st.finalPrefixReemitDropped)
        assertTrue("fala nova tem de entrar", r.delta.contains("tranquilo"))
        assertEquals(2, st.committed.count { it.norm == "tranquilo" })
    }

    @Test
    fun c1Asw3fC2ContinuaIgual() {
        val f1 = asw3fF1()
        assertEquals(listOf("A", "viatura", "segue", "em", "patrulhamento", "permanente."), f1.delta)
        assertEquals(0, f1.unresolved)
        assertEquals("SUCCESS", f1.terminal)
        assertEquals(12, f1.committed)
    }
}
