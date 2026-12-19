package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5L §3 — candidatas B1/B2 e verificador de ordem/reescrita (JVM pura).
 *
 * Negativos obrigatórios do prompt:
 * - presença sem token nunca vira COMMITTED (B1 preserva em forced, não confirma);
 * - C4 com repetição legítima 3x preservada, sem duplicar no forced;
 * - mutante que joga presença sem token em forced SEM dedupe precisa falhar;
 * - mutante que poupa toda a região de loop precisa falhar no caso F-PAR-B /
 *   DEF-ORT-004 (aqui reconstruído em JVM como loop de bigrama "o que" x3).
 */
class Asw5lCandidatesTest {

    private fun w(surface: String, aMs: Long, bMs: Long, token: Boolean = false, seg: Int = 0): Word =
        Word(surface, Contract.norm(surface), seg, aMs * 16L, bMs * 16L, false, 1000L, 1, token)

    private fun hyp(wsMs: Long, weMs: Long, words: List<Word>): HypRecord =
        HypRecord(wsMs * 16L, weMs * 16L, words.map { it.copy() })

    private fun presenca(st: StreamState, words: List<Word>) {
        repeat(Contract.REPEAT_MIN_PASSES) { st.hypHistory.add(hyp(0L, 10_000L, words)) }
    }

    @Test
    fun presencaSemTokenNuncaViraCommittedESaiEmForced() {
        val st = StreamState(generation = 1)
        val w = w("apoio", 1_000, 2_000)
        presenca(st, listOf(w))
        st.pendingDiv = listOf(w.copy())
        val movidas = separateUnconfirmedBefore(st, 10_000L * 16L, "?", Mutant.ASW5L_B1, emptyList())
        assertEquals("presença sem token vai para forced", 1, movidas)
        assertEquals("em forced", listOf("apoio"), st.forced.map { it.surface })
        assertEquals("nunca COMMITTED", 0, st.committed.size)
        assertEquals("não conta unresolved na origem", 0, st.unresolvedDropped)
        assertEquals("contador B1", 1, st.presenceForced)

        // Nova passada com a mesma palavra não pode confirmá-la depois de forçada.
        val inp = PassInput(
            generation = 1, wsSample = 0L, weSample = 10_000L * 16L,
            words = listOf("apoio"), segments = emptyList(), reason = Reason.STREAMING,
            declaredLevel = "SEGMENT", decodeEndSample = 10_000L * 16L, mutant = Mutant.ASW5L_B1,
        )
        st.hypHistory.clear()
        onPass(st, inp)
        assertTrue("COMMITTED continua vazio", st.committed.isEmpty())
    }

    @Test
    fun repeticaoLegitima3xPreservadaSemDuplicarNoForced() {
        val st = StreamState(generation = 1)
        val a = w("repite", 1_000, 2_000)
        val b = w("repite", 3_000, 4_000)
        val c = w("repite", 5_000, 6_000)
        presenca(st, listOf(a, b, c))
        // a mesma ocorrência repetida no pendente (mesma norma/span) não duplica.
        st.pendingDiv = listOf(a.copy(), b.copy(), c.copy(), a.copy())
        val movidas = separateUnconfirmedBefore(st, 10_000L * 16L, "?", Mutant.ASW5L_B1, emptyList())
        assertEquals("as 3 repetições legítimas preservadas", 3, movidas)
        assertEquals(3, st.forced.size)
        assertEquals(listOf("repite", "repite", "repite"), st.forced.map { it.surface })
        assertEquals("a cópia repetida do pendente é filtrada por chave", 0, st.batchDupSkipped)
        assertTrue("nada virou COMMITTED", st.committed.isEmpty())
    }

    @Test
    fun mutantePresencasSemDedupeFalhaQuandoJaContabilizada() {
        val w = w("apoio", 1_000, 2_000)
        fun cenario(mutant: Mutant): StreamState {
            val st = StreamState(generation = 1)
            presenca(st, listOf(w))
            st.forced.add(w.copy())
            st.forcedInWindow.add(w.copy())
            st.everForced = true
            st.pendingDiv = listOf(w.copy())
            separateUnconfirmedBefore(st, 10_000L * 16L, "?", mutant, emptyList())
            return st
        }
        val b1 = cenario(Mutant.ASW5L_B1)
        assertEquals("B1 continua com dedupe contra forced", 1, b1.forced.size)
        val mut = cenario(Mutant.ASW5L_MUT_B1_NO_DEDUPE)
        assertEquals("mutante sem dedupe duplica (deve FALHAR o invariante)", 2, mut.forced.size)
    }

    private fun loopFParB(): Pair<StreamState, Word> {
        val st = StreamState(generation = 1)
        // F-PAR-B / DEF-ORT-004: loop degenerado "o que e" x3 (bigrama "o que" x3).
        val loop = listOf(
            w("o", 0, 1_000), w("que", 1_000, 2_000), w("e", 2_000, 3_000),
            w("o", 3_000, 4_000), w("que", 4_000, 5_000), w("e", 5_000, 6_000),
            w("o", 6_000, 7_000), w("que", 7_000, 8_000), w("e", 8_000, 9_000),
        )
        st.hypHistory.add(hyp(0L, 9_000L, loop))
        // palavra retida dentro da região do loop (token repetido "que" da 2a volta).
        val alvo = w("que", 4_000, 5_000)
        st.pendingDiv = listOf(alvo.copy())
        return st to alvo
    }

    @Test
    fun mutanteQuePoupaTodaRegiaoDeLoopFalhaNoCasoFParB() {
        val (ok, _) = loopFParB()
        val movOk = separateUnconfirmedBefore(ok, 10_000L * 16L, "?", Mutant.NONE, emptyList())
        assertEquals("default retém loop (nunca forced)", 0, movOk)
        assertEquals("default conta loop unresolved", 1, ok.unresolvedLoopHeld)
        assertTrue("default não força loop", ok.forced.isEmpty())

        val (mut, _) = loopFParB()
        val movMut = separateUnconfirmedBefore(mut, 10_000L * 16L, "?", Mutant.ASW5L_MUT_B2_SPARE_LOOP, emptyList())
        assertEquals("mutante que poupa o loop o despeja em forced (falha o caso)", 1, movMut)
        assertFalse("mutante não retém o loop", mut.forced.isEmpty())
    }

    @Test
    fun b2SoResolveTokenNaoRepetidoQuandoHipoteseLimpaCobreOSpan() {
        val (st, alvoRepetido) = loopFParB()
        // hipótese mais recente cobrindo o span, sem padrão de loop.
        val limpa = listOf(
            w("o", 0, 1_000), w("que", 1_000, 2_000), w("e", 2_000, 3_000),
            w("inicio", 3_000, 4_000), w("que", 4_000, 5_000), w("fim", 5_000, 6_000),
        )
        st.hypHistory.add(hyp(0L, 9_000L, limpa))
        val movRep = separateUnconfirmedBefore(st, 10_000L * 16L, "?", Mutant.ASW5L_B2, emptyList())
        assertEquals("token repetido do loop continua retido", 0, movRep)
        assertEquals(1, st.unresolvedLoopHeld)
        assertTrue("token repetido não vai a forced", st.forced.isEmpty())

        // palavra dentro da região de loop, mas que NÃO é token repetido do loop.
        val st2 = StreamState(generation = 1)
        val loop = listOf(
            w("o", 0, 1_000), w("que", 1_000, 2_000), w("e", 2_000, 3_000),
            w("o", 3_000, 4_000), w("que", 4_000, 5_000), w("e", 5_000, 6_000),
            w("o", 6_000, 7_000), w("que", 7_000, 8_000), w("e", 8_000, 9_000),
        )
        st2.hypHistory.add(hyp(0L, 9_000L, loop))
        st2.hypHistory.add(hyp(0L, 9_000L, listOf(
            w("o", 0, 1_000), w("que", 1_000, 2_000), w("e", 2_000, 3_000),
            w("contexto", 4_000, 5_000), w("fim", 5_000, 6_000),
        )))
        val contexto = w("contexto", 4_000, 5_000)
        st2.pendingDiv = listOf(contexto.copy())
        assertTrue("contexto está na região do loop", inLoopRegion(st2, contexto))
        assertFalse("B2 não retém token não repetido", loopHeldAtCeiling(st2, contexto, Mutant.ASW5L_B2))
    }

    /** ASW5L §3 — verificador de COMMITTED imutável + ordem cronológica da publicação. */
    private data class Verif(val reescritas: Int, val violacoesForcedPub: Int, val violacoesForced: Int)

    private fun verificar(committed: List<Word>, forced: List<Word>, antes: List<Word> = emptyList()): Verif {
        var reescritas = 0
        if (antes.isNotEmpty() && (committed.size < antes.size || committed.subList(0, antes.size) != antes)) reescritas++
        val pub = LivePublicationOrder.order(committed, forced).tokens
        // O critério é a ordem causada pelas FORÇADAS (COMMITTED preservado pode ter
        // spans interpolados fora de ordem — regra da LivePublicationOrder).
        var forPub = 0
        for (i in 1 until pub.size) {
            if ((pub[i - 1].className == LivePublishedToken.FORCED || pub[i].className == LivePublishedToken.FORCED) &&
                pub[i].startSample < pub[i - 1].startSample
            ) forPub++
        }
        var forcedOrd = 0
        for (i in 1 until forced.size) if (forced[i].approxStartSample < forced[i - 1].approxStartSample) forcedOrd++
        return Verif(reescritas, forPub, forcedOrd)
    }

    @Test
    fun verificadorDeOrdemEReescritaPassaNoCasoCorretoEFalhaNoNegativo() {
        val a = w("um", 0, 1_000)
        val b = w("dois", 2_000, 3_000)
        val f = w("meio", 1_000, 2_000)
        val ok = verificar(listOf(a, b), listOf(f), antes = listOf(a))
        assertEquals(0, ok.reescritas)
        assertEquals(0, ok.violacoesForcedPub)
        assertEquals(0, ok.violacoesForced)

        // Negativo 1: COMMITTED reescrito (prefixo mudou).
        val reescrito = verificar(listOf(a, w("tres", 2_000, 3_000)), listOf(f), antes = listOf(a, b))
        assertTrue("detecta reescrita de COMMITTED", reescrito.reescritas > 0)
        // Negativo 2: forçadas fora da ordem de span.
        val forcedFora = verificar(listOf(a, b), listOf(w("depois", 4_000, 5_000), w("antes", 1_000, 2_000)))
        assertTrue("detecta forçadas fora de ordem", forcedFora.violacoesForced > 0)
        // Negativo 3: forçada SEM span (< start zero) anexada depois da confirmada
        // cria inversão de publicação atribuível à forçada.
        val forPub = verificar(listOf(b), listOf(w("semtempo", 0, 0)))
        assertTrue("detecta inversão de publicação causada por forçada", forPub.violacoesForcedPub > 0)
    }

    @Test
    fun terminalHonestoForcedMantemPartial() {
        val st = StreamState(generation = 1)
        st.committed.add(w("um", 0, 1_000))
        st.forced.add(w("dois", 1_000, 2_000))
        st.forcedInWindow.add(w("dois", 1_000, 2_000))
        st.everForced = true
        assertEquals("forced > 0 mantém PARTIAL", "PARTIAL", finalize(st))
    }
}
