package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prova o corte em janelas, a junção de texto e o terminal tipado
 * (ORT1-D07/F06) sem sessão ONNX: o backend é roteirizado por janela.
 */
class WhisperOrtTranscriberTest {

    private fun tokenizer(): WhisperOrtTokenizer = WhisperOrtTokenizer.fromSubset(
        mapOf("a" to 65, "b" to 66, "\u0120" to 220, "z" to 51_865),
    )

    private fun transcriber() = WhisperOrtTranscriber(tokenizer())

    @Test
    fun `silencio digital responde NO_SPEECH sem gastar encoder`() {
        val backend = WhisperOrtFakeBackend(emptyList())
        val result = transcriber().transcribe(backend, FloatArray(16_000))
        assertEquals(WhisperOrtOutcome.NO_SPEECH, result.outcome)
        assertEquals(0, backend.encodeCalls)
        assertEquals("", result.text)
    }

    @Test
    fun `pcm vazio responde NO_AUDIO`() {
        val backend = WhisperOrtFakeBackend(emptyList())
        val result = transcriber().transcribe(backend, FloatArray(0))
        assertEquals(WhisperOrtOutcome.NO_AUDIO, result.outcome)
        assertEquals(0, backend.encodeCalls)
    }

    @Test
    fun `uma janela com fala termina em SUCCESS e preserva tempos`() {
        val backend = WhisperOrtFakeBackend(listOf(listOf(65, 220, 66, WhisperOrtPrompt.END_OF_TEXT)))
        val pcm = FloatArray(16_000) { 0.1f }
        val result = transcriber().transcribe(backend, pcm)
        assertEquals(WhisperOrtOutcome.SUCCESS, result.outcome)
        assertEquals("a b", result.text)
        assertEquals(1, result.plannedWindows)
        assertEquals(1, backend.encodeCalls)
        assertTrue(result.audioMillis >= 1_000)
        assertTrue(result.totalMillis >= 0)
        assertFalse(backend.closed)
    }

    @Test
    fun `audio longo vira duas janelas e o texto e juntado na ordem`() {
        val backend = WhisperOrtFakeBackend(
            listOf(
                listOf(65, WhisperOrtPrompt.END_OF_TEXT),
                listOf(66, WhisperOrtPrompt.END_OF_TEXT),
            ),
        )
        val pcm = FloatArray(WhisperOrtFrontend.N_SAMPLES + 16_000) { 0.1f }
        val result = transcriber().transcribe(backend, pcm)
        assertEquals(2, result.plannedWindows)
        assertEquals(2, backend.encodeCalls)
        assertEquals("a b", result.text)
        // Com passo de 26 s a segunda janela comeca em 416000 e cobre ate o fim.
        assertEquals(80_000, result.windows[1].window.usableSamples)
        assertEquals(416_000, result.windows[1].window.offsetSamples)
        assertTrue(result.windows[1].window.partial)
        assertEquals(WhisperOrtOutcome.SUCCESS, result.outcome)
    }

    @Test
    fun `janela que bate o teto torna o resultado PARCIAL`() {
        val generatorPolicy = WhisperOrtGenerationPolicy(
            config = WhisperOrtGenerationConfig(
                suppressTokens = emptySet(),
                beginSuppressTokens = emptySet(),
                maxLength = 4 + 2,
                eosTokenId = WhisperOrtPrompt.END_OF_TEXT,
                decoderStartTokenId = WhisperOrtPrompt.START_OF_TRANSCRIPT,
            ),
        )
        val transcriber = WhisperOrtTranscriber(tokenizer(), generatorPolicy)
        val backend = WhisperOrtFakeBackend(listOf(listOf(65, 65, 65)))
        val result = transcriber.transcribe(backend, FloatArray(16_000) { 0.1f })
        assertEquals(WhisperOrtOutcome.PARTIAL, result.outcome)
        assertEquals(WhisperOrtStopReason.MAX_TOKENS, result.stop)
        assertEquals("aa", result.text)
    }

    @Test
    fun `falha do backend contamina o resultado com erro tipado`() {
        val backend = WhisperOrtFakeBackend(listOf(listOf(65)), failEncodeTimes = Int.MAX_VALUE)
        val result = transcriber().transcribe(backend, FloatArray(16_000) { 0.1f })
        assertEquals(WhisperOrtOutcome.ERROR, result.outcome)
        assertNotNull(result.error)
        assertEquals("", result.text)
    }

    @Test
    fun `falha do backend e terminal e nao reabre sessao`() {
        // Sem classe recuperavel demonstrada na arquitetura de 3 sessoes: erro de
        // runtime encerra a janela e nao ha retry nem reabertura.
        val backend = WhisperOrtFakeBackend(
            listOf(listOf(65, 220, 66, WhisperOrtPrompt.END_OF_TEXT)),
            failEncodeTimes = 1,
        )
        val result = transcriber().transcribe(backend, FloatArray(16_000) { 0.1f })
        assertEquals(0, backend.reopenCalls)
        assertEquals(1, backend.encodeCalls)
        assertEquals(WhisperOrtOutcome.ERROR, result.outcome)
        assertEquals("", result.text)
    }

    /**
     * ASW5H §1 — vermelho (antes): loop abortado cujo prefixo não forma segmento
     * (tokens [ts, ts, R] → segmentos vazios, texto bruto "R") era promovido a
     * ERROR "juncao devolveu texto vazio com fala produzida nas janelas".
     * Verde: resultado vazio, PARCIAL, `loopAbortado`/`truncated=true`, sem erro;
     * o caminho ao vivo o aplica como decode vazio que não consome cobertura.
     */
    /** Backend de sequência com logits baixos fora do alvo (massa de timestamps não vence). */
    private class SeqBackend(private val seq: IntArray, private val vocab: Int) : WhisperOrtBackend {
        private var pos = 0
        private fun logits(peak: Int): FloatArray {
            val out = FloatArray(vocab) { -100f }
            out[peak] = 10f
            return out
        }
        override fun encode(logMel: FloatArray): FloatArray = FloatArray(1_500 * 1_280)
        override fun start(hidden: FloatArray, prompt: IntArray): FloatArray =
            logits(if (seq.isEmpty()) WhisperOrtPrompt.END_OF_TEXT else seq[0])
        override fun step(token: Int): FloatArray {
            pos += 1
            return logits(if (pos < seq.size) seq[pos] else WhisperOrtPrompt.END_OF_TEXT)
        }
        override fun close() {}
    }

    @Test
    fun `loop abortado sem segmento vira parcial vazio truncado e nao ERROR`() {
        // "Ġ" (id 220) é o token de espaço (decodifica branco); "R" (82).
        val tokens = mapOf("\u0120" to 220, "R" to 82, "a" to 1, "b" to 2, "c" to 3)
        val tok = WhisperOrtTokenizer.fromSubset(
            tokens,
            specialIds = (50257 until 51866).toSet(),
            eosId = WhisperOrtPrompt.END_OF_TEXT,
        )
        val policy = WhisperOrtGenerationPolicy(
            prompt = WhisperOrtPrompt.portugueseWithTimestamps(),
            transcribeTokenId = WhisperOrtPrompt.TRANSCRIBE,
            translateTokenId = WhisperOrtPrompt.TRANSLATE,
            timestampMode = true,
            config = WhisperOrtGenerationConfig(
                suppressTokens = emptySet(),
                beginSuppressTokens = emptySet(),
                maxLength = 448,
                eosTokenId = WhisperOrtPrompt.END_OF_TEXT,
                decoderStartTokenId = WhisperOrtPrompt.START_OF_TRANSCRIPT,
            ),
        )
        // Prefixo válido no modo timestamp: ts0, espaço, ts1, ts2, "R" (ts1,ts2
        // fecham o par; o segmento [ts0..ts2] decodifica só espaço → vira vazio
        // após trim; "R" fica na cauda pendente) e o ciclo "a b c" repetido 4x
        // dispara o detector mantendo só [ts0, espaço, ts1, ts2, "R"].
        val script = listOf(
            50365, 220, 50366, 50367, 82,
            1, 2, 3, 1, 2, 3, 1, 2, 3, 1, 2, 3,
        )
        val backend = SeqBackend(script.toIntArray(), tok.vocabSize)
        val transcriber = WhisperOrtTranscriber(tok, policy, aoVivo = true)
        val r = transcriber.transcribe(backend, FloatArray(16_000) { 0.1f })
        assertEquals(WhisperOrtOutcome.PARTIAL, r.outcome)
        assertEquals("prefixo que não forma segmento devolve texto vazio", "", r.text)
        assertTrue("loop abortado registrado", r.loopAbortado)
        assertTrue("truncated=true", r.truncated)
        assertNull("não é ERROR de junção", r.error)
        // Mutante: o mesmo tipo de junção vazia SEM loop abortado continua sendo
        // ERROR de junção (a coerência texto vazio × fala produzida não foi
        // desligada para os demais casos).
        val semLoop = SeqBackend(
            intArrayOf(50365, 220, 50366, 50367, 82),
            tok.vocabSize,
        )
        val r2 = WhisperOrtTranscriber(tok, policy, aoVivo = false)
            .transcribe(semLoop, FloatArray(16_000) { 0.1f })
        assertEquals(WhisperOrtOutcome.ERROR, r2.outcome)
        assertNotNull(r2.error)
        assertTrue(r2.error!!.contains("juncao"))
    }

    @Test
    fun `cancelamento antes do compute nao inventa texto`() {
        val backend = WhisperOrtFakeBackend(listOf(listOf(65, WhisperOrtPrompt.END_OF_TEXT)))
        // R02: nomear `isCancelled` (trailing ligaria em `onPartialText`).
        val result = transcriber().transcribe(backend, FloatArray(16_000) { 0.1f }, isCancelled = { true })
        assertEquals(WhisperOrtOutcome.CANCELLED, result.outcome)
        assertEquals(0, backend.encodeCalls)
        assertEquals("", result.text)
    }
}
