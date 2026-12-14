package br.gov.sp.pcsp.launcher

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina do motor Parakeet PT-BR 30s: blocos >30 s, palavras e 1o texto. */
class ParakeetOnnxTdtEngineTest {

    private class FakeBackend(
        private val script: List<List<ParakeetOnnxTdtEngine.FusedBackend.Token>>,
        private val pieces: Map<Int, String>
    ) : ParakeetOnnxTdtEngine.FusedBackend {
        var calls = 0
        var maxSamples = 0
        var closeCount = 0

        override fun decode(
            pcm: FloatArray,
            cancel: () -> Boolean
        ): List<ParakeetOnnxTdtEngine.FusedBackend.Token> {
            maxSamples = maxOf(maxSamples, pcm.size)
            if (cancel()) throw CancellationException("cancelado")
            val result = script.getOrElse(calls) { emptyList() }
            calls++
            return result
        }

        override fun tokenText(id: Int): String = pieces[id].orEmpty()

        override fun close() {
            closeCount++
        }
    }

    private fun wav(seconds: Int): File {
        val dir = Files.createTempDirectory("asr-parakeet-ptbr").toFile()
        val file = File(dir, "audio.wav")
        LocalAsrPcm.writeWav16Mono(file, ShortArray(16000 * seconds) { 100 })
        return file
    }

    @Test
    fun longAudio_blocks30s_wordsAssignedOnceByAbsoluteFrame() {
        val backend = FakeBackend(
            script = listOf(
                // Nucleo 1 [0, 480000): "ola" e "mundo" dentro; o frame 380
                // (30,4 s) cai no nucleo seguinte e nao pode ser publicado aqui.
                listOf(
                    ParakeetOnnxTdtEngine.FusedBackend.Token(1, 12, 1),
                    ParakeetOnnxTdtEngine.FusedBackend.Token(2, 374, 1)
                ),
                // Feed comeca em 29 s: frame 12 = 29,96 s (nucleo anterior);
                // frame 20 = 30,6 s (nucleo 2).
                listOf(
                    ParakeetOnnxTdtEngine.FusedBackend.Token(2, 12, 1),
                    ParakeetOnnxTdtEngine.FusedBackend.Token(3, 20, 1)
                ),
                listOf(ParakeetOnnxTdtEngine.FusedBackend.Token(4, 20, 1))
            ),
            pieces = mapOf(1 to " ola", 2 to " mundo", 3 to " final", 4 to " fim")
        )
        val engine = ParakeetOnnxTdtEngine({ backend }, threads = 4)
        val progress = mutableListOf<Int>()
        val result = engine.transcribe(wav(65), { false }) { progress += it }
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertEquals("ola mundo final fim", result.text)
        assertEquals(listOf(1, 2, 3), progress)
        assertEquals(3, backend.calls)
        assertTrue("feed limitado a 32 s", backend.maxSamples <= 32 * 16000)
        engine.close()
        assertEquals(1, backend.closeCount)
    }

    @Test
    fun tokensWithoutWordMarker_joinIntoSingleWord() {
        val backend = FakeBackend(
            script = listOf(
                listOf(
                    ParakeetOnnxTdtEngine.FusedBackend.Token(10, 1, 1),
                    ParakeetOnnxTdtEngine.FusedBackend.Token(11, 2, 1),
                    ParakeetOnnxTdtEngine.FusedBackend.Token(12, 3, 1),
                    ParakeetOnnxTdtEngine.FusedBackend.Token(13, 4, 1),
                    ParakeetOnnxTdtEngine.FusedBackend.Token(14, 5, 1)
                )
            ),
            pieces = mapOf(10 to " O", 11 to "b", 12 to "j", 13 to "et", 14 to "ivo")
        )
        val engine = ParakeetOnnxTdtEngine({ backend })
        val result = engine.transcribe(wav(2), { false }) { }
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertEquals("Objetivo", result.text)
        engine.close()
    }

    /**
     * Vacina da validacao de campo (13/12/2026): o marcador U+2581 do
     * SentencePiece nunca chega ao texto final. Um replace espaco->espaco
     * (no-op) deixou '▁O▁objetivo…' vazar na caixa do app.
     */
    @Test
    fun sentencePieceMarker_becomesSpace_neverReachesOutput() {
        val backend = FakeBackend(
            script = listOf(
                listOf(
                    ParakeetOnnxTdtEngine.FusedBackend.Token(10, 1, 1),
                    ParakeetOnnxTdtEngine.FusedBackend.Token(11, 2, 1),
                    ParakeetOnnxTdtEngine.FusedBackend.Token(12, 3, 1),
                    ParakeetOnnxTdtEngine.FusedBackend.Token(13, 4, 1)
                )
            ),
            pieces = mapOf(10 to "▁O", 11 to "▁ob", 12 to "jet", 13 to "ivo")
        )
        val engine = ParakeetOnnxTdtEngine({ backend })
        val result = engine.transcribe(wav(2), { false }) { }
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertEquals("O objetivo", result.text)
        org.junit.Assert.assertFalse("marcador ▁ no texto final", result.text.contains("▁"))
        engine.close()
    }

    @Test
    fun firstText_onlyWhenWordAssignedToCore_signalsOnce() {
        val backend = FakeBackend(
            script = listOf(
                // So contexto do bloco 1: fora do nucleo, nao publica texto.
                listOf(ParakeetOnnxTdtEngine.FusedBackend.Token(1, 380, 1)),
                listOf(ParakeetOnnxTdtEngine.FusedBackend.Token(2, 20, 1)),
                emptyList()
            ),
            pieces = mapOf(1 to " contexto", 2 to " final")
        )
        val engine = ParakeetOnnxTdtEngine({ backend })
        val signals = mutableListOf<Int>()
        val result = engine.transcribe(wav(65), { false }, { }) { signals += backend.calls }
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertEquals("final", result.text)
        assertEquals(listOf(2), signals)
        engine.close()
    }

    @Test
    fun cancelAfterFirstBlock_returnsCancelled() {
        val backend = FakeBackend(
            script = listOf(
                listOf(ParakeetOnnxTdtEngine.FusedBackend.Token(1, 12, 1)),
                listOf(ParakeetOnnxTdtEngine.FusedBackend.Token(2, 12, 1))
            ),
            pieces = mapOf(1 to " ola", 2 to " mundo")
        )
        val engine = ParakeetOnnxTdtEngine({ backend })
        var progressCalls = 0
        val result = engine.transcribe(wav(65), { progressCalls > 0 }) { progressCalls++ }
        assertEquals(TranscriptionOutcome.Status.CANCELLED, result.status)
        engine.close()
    }

    @Test
    fun close_isIdempotent() {
        val backend = FakeBackend(emptyList(), emptyMap())
        val engine = ParakeetOnnxTdtEngine({ backend })
        engine.transcribe(wav(1), { false }) { }
        engine.close()
        engine.close()
        assertEquals(1, backend.closeCount)
    }
}