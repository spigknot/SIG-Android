package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5F §2.2 — seam puro do laço ao vivo: teto dinâmico de tokens (K=7,5
 * com folga 2,05× sobre a maior taxa natural medida nos arquivos do R1) e
 * detector de ciclos de 2–6 tokens repetidos ≥4 vezes consecutivas.
 *
 * Os vetores de tokens de N1-A, N1-B, C1, C4, C5 e F-BAIXA-46 são os do
 * tokenizer do export large-v3-turbo (`whisper_loop_refs.txt`), gerados a
 * partir das referências normalizadas do R1.
 */
class WhisperOrtLiveLoopTest {

    private fun ids(nome: String): IntArray {
        val txt = javaClass.classLoader.getResourceAsStream("whisper_loop_refs.txt")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val linha = txt.lines().first { it.startsWith("$nome ") }
        return linha.substringAfter(' ').split(',').map { it.trim().toInt() }.toIntArray()
    }

    private fun tokenizer(idsExtras: Collection<Int> = emptyList()): WhisperOrtTokenizer {
        val mapa = LinkedHashMap<String, Int>()
        for (i in 1..200) mapa["w$i"] = i
        for (i in idsExtras) if (i < 50257) mapa["w$i"] = i
        return WhisperOrtTokenizer.fromSubset(
            mapa,
            specialIds = (50257 until 51866).toSet(),
            eosId = WhisperOrtPrompt.END_OF_TEXT,
        )
    }

    private fun policy(timestampMode: Boolean = false) = WhisperOrtGenerationPolicy(
        prompt = if (timestampMode) WhisperOrtPrompt.portugueseWithTimestamps() else WhisperOrtPrompt.portuguese(),
        transcribeTokenId = WhisperOrtPrompt.TRANSCRIBE,
        translateTokenId = WhisperOrtPrompt.TRANSLATE,
        timestampMode = timestampMode,
        config = WhisperOrtGenerationConfig(
            suppressTokens = emptySet(),
            beginSuppressTokens = emptySet(),
            maxLength = 448,
            eosTokenId = WhisperOrtPrompt.END_OF_TEXT,
            decoderStartTokenId = WhisperOrtPrompt.START_OF_TRANSCRIPT,
        ),
    )

    private class SeqBackend(
        private val seq: IntArray,
        private val vocab: Int = 51_866,
    ) : WhisperOrtBackend {
        private var pos = 0
        private fun logits(peak: Int): FloatArray {
            val out = FloatArray(vocab) { 0f }
            out[peak] = 10f
            return out
        }
        override fun encode(logMel: FloatArray): FloatArray = FloatArray(0)
        override fun start(hidden: FloatArray, prompt: IntArray): FloatArray =
            logits(if (seq.isEmpty()) WhisperOrtPrompt.END_OF_TEXT else seq[0])
        override fun step(token: Int): FloatArray {
            pos += 1
            return logits(if (pos < seq.size) seq[pos] else WhisperOrtPrompt.END_OF_TEXT)
        }
        override fun close() {}
    }

    @Test
    fun tetoDeTokensPreRegistradoFicaAbaixoDe199Posicoes() {
        // K=7,5 tokens/s; maior taxa natural medida (C1) = 275/75 = 3,667 tok/s.
        assertTrue(WhisperOrtLiveLoop.TOKENS_POR_SEGUNDO >= 2.0 * 3.667)
        assertEquals(195, WhisperOrtLiveLoop.limiteNovosTokens(30_000L, 3))
        assertEquals(195, WhisperOrtLiveLoop.limiteNovosTokens(32_000L, 3))
        assertEquals(90, WhisperOrtLiveLoop.limiteNovosTokens(12_000L, 3))
        assertEquals(40, WhisperOrtLiveLoop.limiteNovosTokens(2_000L, 3)) // piso pré-registrado 40
        assertEquals(194, WhisperOrtLiveLoop.limiteNovosTokens(30_000L, 4))
        for (prompt in 3..4) {
            for (dur in longArrayOf(2_000L, 12_000L, 20_000L, 30_000L, 32_000L)) {
                val lim = WhisperOrtLiveLoop.limiteNovosTokens(dur, prompt)
                assertTrue("total prompt+novos < 199 em dur=$dur prompt=$prompt", prompt + lim < 199)
            }
        }
    }

    @Test
    fun falaNaturalLongaRapidaNaoDisparaDetector() {
        // Negativos com as taxas medidas do R1: nenhum dos áudios naturais tem
        // ciclo de 2..6 tokens repetido 4× consecutivas.
        for (nome in listOf("N1-A", "N1-B", "C1", "C4", "C5", "F-BAIXA-46")) {
            val seq = ids(nome)
            assertNull("detector não pode abortar $nome", WhisperOrtLiveLoop.detectar(seq))
        }
        // C5 = 422 tokens de texto em 121,01 s = 3,487 tok/s.
        val c5 = ids("C5")
        assertEquals(422, c5.size)
        assertTrue(WhisperOrtLiveLoop.TOKENS_POR_SEGUNDO >= 3.487 * 2.0 - 0.01)
    }

    @Test
    fun c5EmJanelasDe30sPassaSemAbortar() {
        val c5 = ids("C5")
        val tok = tokenizer(c5.toList())
        var off = 0
        var janelas = 0
        while (off < c5.size) {
            val fim = minOf(c5.size, off + 105) // 3,5 tok/s × 30 s
            val slice = c5.copyOfRange(off, fim)
            val r = WhisperOrtGenerator(tok, policy()).generate(
                SeqBackend(slice), FloatArray(0),
                liveLoop = WhisperOrtLiveLoopGuard(),
                duracaoJanelaMs = 30_000L,
            )
            assertEquals(WhisperOrtStopReason.EOS, r.stopReason)
            assertNull("C5 não pode abortar", r.loopAbort)
            assertTrue(slice.size <= WhisperOrtLiveLoop.limiteNovosTokens(30_000L, 4))
            off = fim
            janelas += 1
        }
        assertTrue("C5 cobre 5 janelas de 30 s (121 s)", janelas >= 4)
    }

    @Test
    fun c4TresRepeticoesLegitimasNaoAbortam() {
        val c4 = ids("C4")
        val tok = tokenizer(c4.toList())
        val r = WhisperOrtGenerator(tok, policy()).generate(
            SeqBackend(c4), FloatArray(0),
            liveLoop = WhisperOrtLiveLoopGuard(),
            duracaoJanelaMs = 28_020L,
        )
        assertEquals(WhisperOrtStopReason.EOS, r.stopReason)
        assertNull("C4 tem 3 repetições longas, não 4 ciclos contíguos", r.loopAbort)
        assertEquals(c4.size, r.tokens.size)
    }

    @Test
    fun fBaixaContinuaNaGuardaDoContratoSemAbortoDeLoop() {
        val fb = ids("F-BAIXA-46")
        val tok = tokenizer(fb.toList())
        val r = WhisperOrtGenerator(tok, policy()).generate(
            SeqBackend(fb), FloatArray(0),
            liveLoop = WhisperOrtLiveLoopGuard(),
            duracaoJanelaMs = 11_610L,
        )
        assertEquals(WhisperOrtStopReason.EOS, r.stopReason)
        assertNull("fala baixa não é repetição", r.loopAbort)
        assertEquals(fb.size, r.tokens.size)
        // A guarda do contrato para F-BAIXA-46 permanece a mesma (o detector
        // só olha repetição de tokens; evidência de silêncio/VAD não mudou).
        assertTrue(fb.size <= WhisperOrtLiveLoop.limiteNovosTokens(11_610L, 4))
    }

    @Test
    fun loopDeQuatroRepeticoesAbortaNoInicioEDevolveTextoAnterior() {
        // Fluxo: prefixo 7 e ciclo de 3 tokens repetido até 444+
        val seq = IntArray(600)
        seq[0] = 7
        for (i in 1 until seq.size) seq[i] = ((i - 1) % 3) + 1
        val tok = tokenizer(seq.toList())
        val r = WhisperOrtGenerator(tok, policy()).generate(
            SeqBackend(seq), FloatArray(0),
            liveLoop = WhisperOrtLiveLoopGuard(),
            duracaoJanelaMs = 30_000L,
        )
        assertEquals(WhisperOrtStopReason.LOOP_ABORTED, r.stopReason)
        assertNotNull(r.loopAbort)
        assertEquals(4, r.loopAbort!!.repeticoes)
        assertEquals(3, r.loopAbort!!.nGrama)
        assertEquals(1, r.loopAbort!!.prefixoMantido)
        assertEquals(12, r.loopAbort!!.descartados)
        assertEquals("só o prefixo é preservado", listOf(7), r.tokens)
        assertTrue(r.truncated)
    }

    @Test
    fun semDetectorOTetoDe195CortaPorMaxTokens() {
        // Mutante "sem detector": o mesmo loop NÃO é abortado em ≤4
        // repetições; para no teto de 195 novos tokens (MAX_TOKENS).
        val seq = IntArray(600) { i -> (i % 3) + 1 }
        val tok = tokenizer(seq.toList())
        val r = WhisperOrtGenerator(tok, policy()).generate(
            SeqBackend(seq), FloatArray(0),
            liveLoop = WhisperOrtLiveLoopGuard(detectarLoop = false),
            duracaoJanelaMs = 30_000L,
        )
        assertEquals(WhisperOrtStopReason.MAX_TOKENS, r.stopReason)
        assertNull(r.loopAbort)
        // prompt de 4 tokens (sem timestamps): 198 − 4 = 194 novos.
        assertEquals(194, r.tokens.size)
    }
}
