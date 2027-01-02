package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.liveServerMarkClock
import br.gov.sp.pcsp.launcher.livestream.liveServerSpeechMark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-41 — aviso antes de gerar documento com trecho a conferir.
 *
 * Escrito ANTES da correção contra `cc7ff940e` (a versão RED consultava a
 * classe pura nova por reflexão, para a falha ser de execução e não de
 * compilação); depois da correção as asserções chamam a API diretamente.
 * A detecção só reconhece linhas escritas pelo próprio app: a marca da INT-40
 * (fala não detectada) e os avisos de intervalo sem transcrição do ao vivo
 * pelo servidor e do Whisper; fala comum com "confira" não dispara nada.
 */
class Int41TranscriptReviewTest {

    private fun review(text: String): TranscriptReviewWarnings.Review =
        TranscriptReviewWarnings.review(text)

    private fun count(r: TranscriptReviewWarnings.Review): Int = r.count
    private fun needsReview(r: TranscriptReviewWarnings.Review): Boolean = r.needsReview
    private fun onlyMissingRanges(r: TranscriptReviewWarnings.Review): Boolean = r.onlyMissingRanges
    private fun firstOffset(r: TranscriptReviewWarnings.Review): Int = r.firstOffset
    private fun kinds(r: TranscriptReviewWarnings.Review): List<String> =
        r.findings.map { it.kind.name }

    private fun message(r: TranscriptReviewWarnings.Review): String =
        TranscriptReviewWarnings.message(r)

    private fun speechMark(startMs: Long, endMs: Long): String =
        TranscriptReviewWarnings.speechMark(startMs, endMs)

    private fun markClock(ms: Long): String = TranscriptReviewWarnings.markClock(ms)

    private fun liveGap(reason: String, startMs: Long, endMs: Long): String =
        TranscriptReviewWarnings.liveServerMissingRange(reason, startMs, endMs)

    private fun whisperNote(
        trecho: Int, rota: String, motivo: String, startMs: Long, endMs: Long,
    ): String = TranscriptReviewWarnings.whisperMissingRangeNote(
        trecho, rota, motivo, startMs, endMs,
    )

    private val mensagemGeral =
        "A transcrição tem %d trecho(s) para conferir. Frases ditas em voz muito baixa podem " +
            "estar certas, mas em trechos sem fala o modelo pode ter inventado texto. " +
            "Confira antes de gerar."
    private val mensagemSoIntervalo =
        "A transcrição tem %d trecho(s) para conferir. Falta texto naqueles intervalos. " +
            "Confira antes de gerar."

    private val motivosAoVivo = listOf(
        "falha no servidor", "o servidor não devolveu texto", "cancelado",
    )

    // ---------------------------------------------------------------- casos

    @Test
    fun `uma marca e varias marcas contam os trechos certos`() {
        val uma = "Frase fictícia do trecho.\n" +
            "(confira: o app não detectou fala entre 01:05 e 01:20)"
        val r1 = review(uma)
        assertTrue(needsReview(r1))
        assertEquals(1, count(r1))
        assertEquals(listOf("SPEECH_MARK"), kinds(r1))
        assertEquals(mensagemGeral.format(1), message(r1))
        assertFalse(onlyMissingRanges(r1))

        val tres = listOf(
            "(confira: o app não detectou fala entre 00:01 e 00:09)",
            "Frase comum entre as marcas.",
            "(confira: o app não detectou fala entre 00:10 e 00:20)",
            "(confira: o app não detectou fala entre 1:00:00 e 1:01:30)",
        ).joinToString("\n")
        val r3 = review(tres)
        assertEquals(3, count(r3))
        assertEquals(List(3) { "SPEECH_MARK" }, kinds(r3))
        assertEquals(mensagemGeral.format(3), message(r3))
        assertEquals(uma.indexOf("(confira:"), firstOffset(r1))
    }

    @Test
    fun `formato da marca e o relogio da INT-40`() {
        assertEquals("00:00", markClock(0L))
        assertEquals("01:05", markClock(65_000L))
        assertEquals("1:01:30", markClock(3_690_000L))
        assertEquals(
            "(confira: o app não detectou fala entre 01:05 e 01:20)",
            speechMark(65_000L, 80_999L),
        )
        assertEquals(
            "(confira: o app não detectou fala entre 00:00 e 00:08)",
            liveServerSpeechMark(0L, 8_999L),
        )
        assertEquals("1:01:30", liveServerMarkClock(3_690_000L))
    }

    @Test
    fun `cada motivo do intervalo do ao vivo pelo servidor e reconhecido`() {
        for (motivo in motivosAoVivo) {
            val linha = liveGap(motivo, 0L, 8_000L)
            assertEquals("($motivo; sem transcrição 0-8000 ms)", linha)
            val r = review("Texto fictício antes.\n$linha")
            assertTrue("motivo: $motivo", needsReview(r))
            assertEquals(1, count(r))
            assertEquals(listOf("MISSING_RANGE"), kinds(r))
            assertTrue(onlyMissingRanges(r))
            assertEquals(mensagemSoIntervalo.format(1), message(r))
            assertFalse("não fala em frase inventada: $motivo", message(r).contains("inventad"))
        }
        val duas = listOf(
            liveGap("falha no servidor", 0L, 8_000L),
            liveGap("o servidor não devolveu texto", 8_000L, 16_000L),
        ).joinToString("\n")
        assertEquals(2, count(review(duas)))
        assertEquals(mensagemSoIntervalo.format(2), message(review(duas)))
    }

    @Test
    fun `cada tipo de aviso do Whisper e reconhecido`() {
        val cortada = whisperNote(2, "cpu", "repetição cortada", 5_000L, 31_000L)
        assertEquals(
            "trecho 2 parcial na rota cpu (repetição cortada; sem transcrição 5000-31000 ms)",
            cortada,
        )
        val retomada = whisperNote(1, "whisper.cpp", "retomada sem texto", 0L, 4_500L)
        assertEquals(
            "trecho 1 parcial na rota whisper.cpp (retomada sem texto; sem transcrição 0-4500 ms)",
            retomada,
        )
        for (linha in listOf(cortada, retomada)) {
            val r = review("Frase fictícia.\n$linha")
            assertEquals("linha: $linha", 1, count(r))
            assertEquals(listOf("MISSING_RANGE"), kinds(r))
            assertTrue(onlyMissingRanges(r))
            assertEquals(mensagemSoIntervalo.format(1), message(r))
            assertFalse(message(r).contains("inventad"))
        }
    }

    @Test
    fun `mistura de tipos conta todos e usa a mensagem completa`() {
        val texto = listOf(
            "Frase fictícia inicial.",
            speechMark(1_000L, 9_000L),
            "Outra frase fictícia.",
            liveGap("falha no servidor", 9_000L, 17_000L),
            whisperNote(2, "cpu", "resultado parcial", 17_000L, 25_000L),
        ).joinToString("\n")
        val r = review(texto)
        assertEquals(3, count(r))
        assertEquals(listOf("SPEECH_MARK", "MISSING_RANGE", "MISSING_RANGE"), kinds(r))
        assertFalse(onlyMissingRanges(r))
        assertEquals(mensagemGeral.format(3), message(r))
        assertTrue(message(r).contains("em trechos sem fala o modelo pode ter inventado texto"))
    }

    @Test
    fun `texto sem aviso nao pede dialogo`() {
        val comum = "A testemunha disse que conferiu o horário e o app não detectou fala entre 00:01 e 00:05."
        val r = review(comum)
        assertFalse(needsReview(r))
        assertEquals(0, count(r))
        assertFalse(onlyMissingRanges(r))
        assertEquals("", message(r))
        assertEquals(0, firstOffset(r))
        assertEquals(0, count(review("")))
        assertEquals(0, count(review("   \n\n  ")))
    }

    @Test
    fun `fala comum com palavra parecida nao dispara o aviso`() {
        val parecidas = listOf(
            "É bom conferir: o app não detectou fala entre 00:05 e 00:10",
            "(confira: o app não detectou fala entre 00:05 e 00:10) mas eu ouvi",
            "Ela disse: confira isto antes de assinar.",
            "O app nao detectou fala entre 00:05 e 00:10 (sem acento)",
            "(confira: o app não detectou fala entre 0:05 e 00:10)",
            "(confira: o app não detectou fala entre 00:05 e 00:10).",
            "texto (falha no servidor; sem transcrição 0-8000 ms)",
            "(motivo qualquer; sem transcrição 0-8000 ms)",
            "trecho 2 parcial na rota cpu (repetição cortada; sem transcrição 5000-31000 ms) e depois",
            "trecho 2 parcial na rota cpu (repetição cortada; sem transcrição 5000-31000 ms).",
            "trecho x parcial na rota cpu (repetição cortada; sem transcrição 5000-31000 ms)",
            "trecho 2 parcial na rota cpu (repetição cortada; sem transcrição 5000-31000)",
            "trecho 2 parcial na rota cpu (repetição cortada; sem transcricao 5000-31000 ms)",
        )
        for (linha in parecidas) {
            assertEquals("não pode disparar: $linha", 0, count(review("Fala comum.\n$linha")))
        }
        // "confira" isolado, em qualquer caixa, nunca é aviso.
        assertEquals(0, count(review("CONFIRA. Confira! confira...")))
    }

    @Test
    fun `aviso apagado pelo usuario deixa de contar como pendente`() {
        val marca1 = speechMark(0L, 5_000L)
        val marca2 = speechMark(5_000L, 10_000L)
        val texto = "Frase fictícia um.\n$marca1\nFrase fictícia dois.\n$marca2"
        assertEquals(2, count(review(texto)))

        val semUma = texto.replace("\n$marca1", "")
        val r = review(semUma)
        assertEquals(1, count(r))
        assertEquals(listOf("SPEECH_MARK"), kinds(r))

        val semNenhuma = semUma.replace("\n$marca2", "")
        assertEquals(0, count(review(semNenhuma)))
        assertEquals(mensagemGeral.format(1), message(r))

        // Apagar só parte da linha não é "conferir": a linha do aviso continua lá.
        val parcialmenteApagada = texto.replace("01:05", "01:0x")
        assertEquals(2, count(review(parcialmenteApagada)))

        // A detecção é sem estado: repetir a mesma consulta não guarda nada.
        assertEquals(2, count(review(texto)))
        assertEquals(0, count(review(semNenhuma)))
    }

    @Test
    fun `cursor vai para o inicio do primeiro trecho avisado`() {
        val primeira = liveGap("cancelado", 0L, 10_000L)
        val segunda = speechMark(10_000L, 20_000L)
        val texto = "Abertura fictícia.\n$primeira\nMeio.\n$segunda\nFim."
        val r = review(texto)
        assertEquals(2, count(r))
        assertEquals(texto.indexOf(primeira), firstOffset(r))

        val soMarca = "Fala comum.\nOutra linha.\n$segunda\nFim."
        assertEquals(soMarca.indexOf(segunda), firstOffset(review(soMarca)))
    }
}
