package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 C01: frontend (silencio/mascara) e tokenizer (acentos/especiais). */
class ParakeetFrontendTest {

    @Test
    fun silence_1s_featuresLength100_maskAndNormalizedZeros() {
        val frontend = ParakeetFrontend()
        val result = frontend.call(FloatArray(16000))
        assertEquals(100, result.featuresLength)
        assertEquals(101, result.mask.size)
        assertEquals(1, result.mask[0])
        assertEquals(1, result.mask[99])
        assertEquals(0, result.mask[100])
        // Silencio: media = log(2^-24) em todos os frames -> normalizado 0.
        for (m in 0 until 128) {
            assertEquals(0.0, result.features[0][m].toDouble(), 1e-6)
        }
        val mel = frontend.logMel(FloatArray(16000))
        assertEquals(-16.6355323, mel[0][0].toDouble(), 1e-4)
    }

    @Test
    fun length13p2_minusOneSample_featLenBoundary() {
        val frontend = ParakeetFrontend()
        // 13,2 s = 211200 amostras -> 1320 frames validos; -1 amostra -> 1319.
        assertEquals(1320, frontend.call(FloatArray(211200)).featuresLength)
        assertEquals(1319, frontend.call(FloatArray(211199)).featuresLength)
    }

    @Test
    fun tokenizer_accentsSpecialsAndOutOfRange() {
        val vocab = ArrayList<String>()
        vocab.add("<blank>")
        vocab.add("▁olá")
        vocab.add("▁mundo")
        vocab.add("<unk>")
        val tokenizer = ParakeetTokenizer(vocab, setOf(0, 3))
        assertEquals("olá mundo", tokenizer.decode(listOf(1, 2)))
        assertEquals("olá", tokenizer.decode(listOf(0, 1, 3)))
        var threw = false
        try {
            tokenizer.decode(listOf(99))
        } catch (expected: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(tokenizer.decode(emptyList()).isNotEmpty())
    }

    @Test
    fun tokenizer_loadRejectsWrongVocabSize() {
        var threw = false
        try {
            ParakeetTokenizer.load(
                "a\nb\n".byteInputStream(),
                "0\n".byteInputStream()
            )
        } catch (expected: Exception) {
            threw = true
        }
        assertTrue(threw)
    }
}
