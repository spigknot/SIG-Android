package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW6B §1.1 / ASW6A §5.3 — os três defeitos de integridade do comportamento
 * DEFAULT apontados na auditoria da ASW6A, com os contraexemplos exatos:
 *
 * (a) `LivePublicationOrder` publica uma palavra `FORCED` antes de uma
 *     `COMMITTED` que começa antes dela: `COMMITTED a [0,100)` e
 *     `FORCED x [50,150)`;
 * (b) com nível efetivo `NONE` na `FINAL_STOP`, o dedupe é pulado e a mesma
 *     palavra no mesmo span entra em `COMMITTED` e continua em `forced`;
 * (c) com o separador em nível `NONE` (dedupe desligado), uma nova cópia pode
 *     entrar em `forced` no mesmo span.
 */
class Asw6bForcedIntegrityTest {

    private fun w(surface: String, t0: Long, t1: Long, seg: Int = 0) =
        Word(surface, surface.lowercase(), seg, t0, t1)

    @Test
    fun forcadaNaoPublicaAntesDeCommittedQueComecaAntes() {
        // (a) COMMITTED a [0,100) + FORCED x [50,150): x não pode sair antes de a.
        val a = w("a", 0, 100)
        val x = w("x", 50, 150)
        val ordem = LivePublicationOrder.order(listOf(a), listOf(x))
        assertTrue("há posição no áudio", ordem.timestamped)
        assertEquals(
            "a para FORCED que só começa depois de uma COMMITTED não pode sair antes dela",
            listOf("a", "x"),
            ordem.tokens.map { it.surface },
        )
        assertEquals(
            listOf("COMMITTED", "FORCED"),
            ordem.tokens.map { it.className },
        )
    }

    @Test
    fun finalStopNivelNoneNaoDuplicaPalavraJaForcada() {
        // (b) st.forced preenchido, forcedInWindow vazio, nível efetivo NONE
        // (segmentos vazios), FINAL_STOP e raw=["ola"].
        val st = StreamState()
        val t0 = 0L
        val t1 = 16_000L
        st.forced.add(w("ola", t0, t1, seg = -1))
        val r = onPass(
            st,
            PassInput(
                wsSample = t0,
                weSample = t1,
                words = listOf("ola"),
                segments = emptyList(),
                reason = Reason.FINAL_STOP,
                declaredLevel = "SEGMENT",
            ),
        )
        assertTrue("a final confirma a palavra: k=${r.kCommit}", r.kCommit == 1)
        assertEquals(
            "nível NONE não pode duplicar a forçada em COMMITTED: ${st.committed.map { it.surface }}",
            0,
            st.committed.count { it.surface == "ola" },
        )
        assertEquals(
            "a palavra continua só em forced",
            1,
            st.forced.count { it.surface == "ola" },
        )
    }

    @Test
    fun separadorNivelNoneNaoDuplicaEmForced() {
        // (c) separador em nível NONE: a mesma palavra/span já em forced não
        // pode ganhar uma nova cópia em forced.
        val st = StreamState()
        val t0 = 0L
        val t1 = 16_000L
        val ola = w("ola", t0, t1, seg = -1)
        st.forced.add(ola.copy())
        st.pendingDiv = listOf(ola.copy())
        val movidas = separateUnconfirmedBefore(st, t1)
        assertFalse("o candidato não pode voltar para forced", movidas > 0)
        assertEquals(
            "uma única cópia em forced: ${st.forced.map { it.surface + "@" + it.approxStartSample + "-" + it.approxEndSample }}",
            1,
            st.forced.count { it.surface == "ola" },
        )
    }
}
