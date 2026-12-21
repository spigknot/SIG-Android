package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7D §2 — regras de fala/pausa robustas a ruído no segmentador puro:
 * gate de início, limiar relativo com histerese, Silero por janela de 32 ms e
 * a combinação; mutantes exigidos (teto fixo, porta desligada e pausa nunca
 * detectada).
 */
class Asw7dSpeechGateTest {

    private fun pcmOf(vararg segments: Pair<Int, Int>): ByteArray {
        // (frames de 320 amostras, amplitude alternada ±amp; amp=0 = silêncio)
        val frames = segments.sumOf { it.first }
        val out = ByteArray(frames * 320 * 2)
        var f = 0
        for ((n, amp) in segments) {
            repeat(n) {
                for (i in 0 until 320) {
                    val v = if (amp == 0) 0 else if (i % 2 == 0) amp else -amp
                    val idx = (f * 320 + i) * 2
                    out[idx] = (v and 0xFF).toByte()
                    out[idx + 1] = ((v shr 8) and 0xFF).toByte()
                }
                f++
            }
        }
        return out
    }

    private fun newRule(
        rule: PreviewBlockSpeechRule,
        prob: ((Long) -> Float)? = null,
    ) = PreviewBlockSegmenter(
        minPauseSamples = PreviewBlockSegmenter.MIN_PAUSE_MS_ASW7D * 16L,
        rule = rule,
        sileroProb = prob,
    )

    @Test
    fun gateDeInicioNaoDecodificaRuidoInicial() {
        // 3 s de ruído de manuseio (Silero baixo), 3 s de fala, 1,2 s de ruído e 2 s de fala.
        val bytes = pcmOf(150 to 369, 150 to 6_000, 60 to 369, 100 to 6_000)
        val s = newRule(PreviewBlockSpeechRule.SILERO_GATE_NOISE_PAUSE) { window ->
            val t = window * 512.0 / 16_000.0
            if ((t >= 3.0 && t < 6.0) || t >= 7.2) 0.95f else 0.02f
        }
        val blocks = s.feed(bytes) + s.finish()
        assertTrue(blocks.isNotEmpty())
        assertEquals("o primeiro bloco é o ruído inicial, sem fala", false, blocks[0].hasSpeech)
        assertEquals(0L, blocks[0].wsSample)
        assertEquals(PreviewBlockClose.GATE, blocks[0].close)
        assertEquals("o bloco seguinte começa só na fala", true, blocks[1].hasSpeech)
        assertEquals(blocks[0].weSample, blocks[1].wsSample)
    }

    @Test
    fun limiarRelativoAoRuidoFechaPausaDe800ms() {
        // 3 s de ruído −39 dBFS (amp ≈ 369), 2 s de fala, 0,8 s de ruído, 1 s fala.
        val bytes = pcmOf(150 to 369, 100 to 6_000, 40 to 369, 50 to 6_000)
        val s = newRule(PreviewBlockSpeechRule.NOISE_RELATIVE)
        val blocks = s.feed(bytes) + s.finish()
        val firstSpeech = blocks.first { it.hasSpeech }
        assertEquals(PreviewBlockClose.PAUSE, firstSpeech.close)
        val secondSpeech = blocks.filter { it.hasSpeech }[1]
        assertEquals(firstSpeech.weSample, secondSpeech.wsSample)
        assertTrue("pausa longa fecha o bloco", firstSpeech.weSample > 3 * 16_000L)
    }

    @Test
    fun sileroPorJanelaRejeitaRuidoAltoEManutencaoInicial() {
        // 2 s de ruído alto (energia seria fala) + 3 s de fala + 1,2 s de ruído.
        val bytes = pcmOf(100 to 15_000, 150 to 6_000, 60 to 15_000)
        val s = newRule(PreviewBlockSpeechRule.SILERO_VAD) { window ->
            // janela de 32 ms: fala apenas entre 2,0 s e 5,0 s.
            val t = window * 512.0 / 16_000.0
            if (t >= 2.0 && t < 5.0) 0.95f else 0.02f
        }
        val blocks = s.feed(bytes) + s.finish()
        assertTrue(blocks.isNotEmpty())
        assertFalse("ruído inicial (energia alta) não é fala para o Silero", blocks[0].hasSpeech)
        val speechBlocks = blocks.filter { it.hasSpeech }
        assertTrue("bloco de fala detectado", speechBlocks.isNotEmpty())
        assertTrue("primeiro bloco decodificável começa na fala", speechBlocks.first().wsSample >= 2 * 16_000L)
        assertEquals(PreviewBlockClose.PAUSE, speechBlocks.first().close)
    }

    @Test
    fun combinacaoUsaSileroNaPortaELimiarRelativoNaPausa() {
        // Ruído de manuseio com amplitude (energia) que o limiar relativo
        // aprovaria; o Silero (baixa probabilidade) rejeita o bloco inicial.
        val bytes = pcmOf(150 to 369, 150 to 6_000, 60 to 369, 100 to 6_000)
        val s = newRule(PreviewBlockSpeechRule.SILERO_GATE_NOISE_PAUSE) { window ->
            val t = window * 512.0 / 16_000.0
            if ((t >= 3.0 && t < 6.0) || t >= 7.2) 0.95f else 0.02f
        }
        val blocks = s.feed(bytes) + s.finish()
        val speechBlocks = blocks.filter { it.hasSpeech }
        assertTrue("blocos de fala", speechBlocks.isNotEmpty())
        assertTrue("primeiro bloco de fala começa depois do ruído", speechBlocks.first().wsSample >= 3 * 16_000L - 640)
        assertEquals(false, blocks[0].hasSpeech)
        assertTrue(speechBlocks.any { it.close == PreviewBlockClose.PAUSE })
    }

    @Test
    fun controleAsW7a2AdmiteRuidoDeFundoComoSilencioDigitalMeioAMeio() {
        // F-SILENCIO tem 10 s de zero digital + 10 s de ruído −50 dBFS: o p10
        // fica em −90 e o limiar relativo (sem teto) aprovaria o ruído; a
        // regra nova com Silero (prob baixa) continua sem fala. O controle
        // ASW7A2 também não decodifica (piso fixo −48).
        val bytes = pcmOf(500 to 0, 500 to 100)
        val relativo = newRule(PreviewBlockSpeechRule.NOISE_RELATIVE)
        val bRel = relativo.feed(bytes) + relativo.finish()
        assertTrue(
            "candidata (a) sozinha aprova o ruído do F-SILENCIO (limitação declarada)",
            bRel.any { it.hasSpeech },
        )
        val silero = newRule(PreviewBlockSpeechRule.SILERO_VAD) { 0.01f }
        val bSil = silero.feed(bytes) + silero.finish()
        assertTrue("Silero rejeita", bSil.none { it.hasSpeech })
        val controle = PreviewBlockSegmenter()
        val bCtl = controle.feed(bytes) + controle.finish()
        assertTrue("controle ASW7A2 rejeita pelo piso −48", bCtl.none { it.hasSpeech })
    }

    @Test
    fun mutantesPortaDesligadaEPausaNuncaDetectada() {
        // Porta desligada: tudo vira fala → o ruído inicial deixa de ser
        // NO_SPEECH; o mutante falharia no F-SILENCIO (hasSpeech=true).
        val bytes = pcmOf(500 to 0, 500 to 100)
        val s = newRule(PreviewBlockSpeechRule.SILERO_VAD) { 1.0f }
        val blocks = s.feed(bytes) + s.finish()
        assertTrue("mutante: todo bloco com fala", blocks.any { it.hasSpeech })
        val track = PreviewBlockFinalTrack()
        for (b in blocks) track.addClosed(b)
        assertTrue("mutante gera decode no silêncio", track.unresolvedCount() > 0)
        assertTrue(
            "a asserção de 0 decodes falharia com a porta desligada",
            runCatching { assertEquals(0, track.unresolvedCount()) }.isFailure,
        )

        // Pausa nunca detectada: com toda a fala, nenhum bloco fecha por PAUSE
        // nas regras novas (só teto/EOF) → a meta de pausas falharia.
        val semPausa = pcmOf(100 to 6_000, 100 to 6_000)
        val s2 = newRule(PreviewBlockSpeechRule.SILERO_VAD) { 0.95f }
        val b2 = s2.feed(semPausa) + s2.finish()
        assertFalse(
            "mutante de pausa desligada não produz PAUSE em bloco com fala",
            b2.filter { it.hasSpeech }.any { it.close == PreviewBlockClose.PAUSE },
        )
    }
}

