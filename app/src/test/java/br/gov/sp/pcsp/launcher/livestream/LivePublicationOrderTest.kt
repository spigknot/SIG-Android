package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5B §2.2 — menor contraexemplo do **N1-A**: exibição e export seguem a
 * ordem do áudio e as classes continuam separadas.
 *
 * Reconstrução do defeito real (recibo `c3-asw5-n1a-parar`): 91 palavras
 * `COMMITTED` e 26 **forçadas** por teto de janela; as forçadas vieram das
 * passadas 33/35 (meio do áudio) e foram publicadas DEPOIS das confirmadas das
 * passadas seguintes. O texto terminou em "…uma viatura parada no acostamento"
 * e a frase final sumiu. Reordenar as mesmas palavras: WER 46,15 % → 7,69 %.
 */
class LivePublicationOrderTest {

    private fun w(surface: String, t0: Long, t1: Long) =
        Word(surface, surface.lowercase(), 0, t0, t1)

    @Test
    fun forcadaDoMeioDoAudioNaoVaiParaOFim() {
        // Ordem de PUBLICAÇÃO (como o contrato entrega): confirmadas da janela
        // final primeiro, forçadas da janela do meio depois.
        val committed = listOf(
            w("uma", 0, 800),
            w("viatura", 800, 1_600),
            w("parada", 1_600, 2_400),
            w("Ponto", 9_600, 10_400),
            w("final", 10_400, 11_200),
        )
        val forced = listOf(
            w("no", 2_400, 3_200),
            w("acostamento", 3_200, 4_400),
        )

        // Antes (concatenação por classe): as forçadas iam para o FIM.
        val antes = (committed.map { it.surface } + forced.map { it.surface }).joinToString(" ")
        assertTrue(
            "defeito reproduzido: as forçadas ficavam depois da frase final",
            antes.endsWith("no acostamento")
        )

        val ordem = LivePublicationOrder.order(committed, forced)
        assertTrue(ordem.timestamped)
        assertEquals(
            "uma viatura parada no acostamento Ponto final",
            ordem.text()
        )
        // Separação de classes preservada: cada palavra carrega a sua classe.
        assertEquals(
            listOf("COMMITTED", "COMMITTED", "COMMITTED", "FORCED", "FORCED", "COMMITTED", "COMMITTED"),
            ordem.tokens.map { it.className }
        )
        assertEquals(5, ordem.countByClass()[LivePublishedToken.COMMITTED])
        assertEquals(2, ordem.countByClass()[LivePublishedToken.FORCED])
        assertEquals("Ponto final", ordem.textOf(LivePublishedToken.COMMITTED).substringAfter("parada ").trim())
        assertEquals("no acostamento", ordem.textOf(LivePublishedToken.FORCED))
    }

    @Test
    fun ordemInternaDeCadaClasseNuncaEMudada() {
        val committed = listOf(w("a", 0, 100), w("b", 400, 500), w("c", 900, 1000))
        val forced = listOf(w("x", 200, 300), w("y", 600, 700))
        val ordem = LivePublicationOrder.order(committed, forced)
        assertEquals(listOf("a", "x", "b", "y", "c"), ordem.tokens.map { it.surface })
        assertEquals(
            listOf("a", "b", "c"),
            ordem.tokens.filter { it.className == LivePublishedToken.COMMITTED }.map { it.surface }
        )
        assertEquals(
            listOf("x", "y"),
            ordem.tokens.filter { it.className == LivePublishedToken.FORCED }.map { it.surface }
        )
    }

    @Test
    fun committedEhEspinhaDorsalMesmoComSpanInterpoladoForaDeOrdem() {
        val committed = listOf(
            w("a", 0, 100),
            w("b", 900, 1_000),
            w("c", 400, 500),
        )
        val ordem = LivePublicationOrder.order(committed, emptyList())
        assertTrue("há span, mas a ordem de COMMITTED não muda", ordem.timestamped)
        assertEquals(listOf("a", "b", "c"), ordem.tokens.map { it.surface })
    }

    @Test
    fun ambiguidadeVaiParaOFimDaSequenciaConfirmadaContinua() {
        val committed = listOf(w("a", 0, 100), w("b", 100, 200), w("c", 200, 300))
        val forced = listOf(w("x", 150, 250))
        val ordem = LivePublicationOrder.order(committed, forced)
        // x sobrepõe b/c; não entra no meio da sequência contínua a-b-c.
        assertEquals(listOf("a", "b", "c", "x"), ordem.tokens.map { it.surface })
        assertEquals(
            listOf("COMMITTED", "COMMITTED", "COMMITTED", "FORCED"),
            ordem.tokens.map { it.className },
        )
    }

    @Test
    fun semTempoNaoSeInventaOrdemEZeraDeclarado() {
        val committed = listOf(Word("bom", "bom", 0, 0, 0), Word("dia", "dia", 0, 0, 0))
        val forced = listOf(Word("todos", "todos", 0, 0, 0))
        val ordem = LivePublicationOrder.order(committed, forced)
        assertFalse("sem posição no áudio, a ordem é de publicação", ordem.timestamped)
        assertEquals("bom dia todos", ordem.text())
        assertEquals(3, ordem.tokens.size)
    }

    @Test
    fun caudaProvisoriaFicaNoFimDaSequencia() {
        val committed = listOf(w("primeira", 0, 500))
        val forced = emptyList<Word>()
        val provisoria = listOf(w("ultima", 5_000, 6_000))
        val ordem = LivePublicationOrder.order(committed, forced, provisoria)
        assertEquals(listOf("COMMITTED", "PROVISIONAL"), ordem.tokens.map { it.className })
        assertEquals("primeira ultima", ordem.text())
    }
}
