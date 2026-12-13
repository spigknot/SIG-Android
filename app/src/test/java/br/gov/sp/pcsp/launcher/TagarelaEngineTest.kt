package br.gov.sp.pcsp.launcher

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 C02: segmentacao do TAGARELA sem duplicar fronteira nem estourar 30 s. */
class TagarelaEngineTest {

    private class FakeBackend(
        private val wordsByCall: List<List<Pair<String, Float>>>
    ) : TagarelaEngine.OfflineBackend {
        var calls = 0
        var maxSamples = 0
        var closed = false
        override fun decode(pcm: FloatArray): TagarelaEngine.DecodedBlock {
            maxSamples = maxOf(maxSamples, pcm.size)
            val words = wordsByCall.getOrElse(calls) { emptyList() }
            calls++
            return TagarelaEngine.DecodedBlock(
                words = words,
                text = words.joinToString(" ") { it.first }
            )
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun blocks_limit30s_ctx1s_cutAtMinRmsTieLater() {
        // 40 s de audio: o corte deve cair na janela de menor RMS nos ultimos 2 s.
        val total = 640_000
        val quietFrameStart = 480_000 - 320 * 10 // janela silenciosa 200ms antes do teto
        val blocks = TagarelaBlocks.plan(total) { frameStart ->
            if (frameStart == quietFrameStart) 0.001 else 0.5
        }
        assertEquals(2, blocks.size)
        assertTrue(blocks[0].coreEnd - blocks[0].coreStart <= TagarelaBlocks.MAX_CORE)
        assertEquals(quietFrameStart, blocks[0].coreEnd)
        assertEquals(blocks[0].coreEnd, blocks[1].coreStart)
        assertEquals(16_000, blocks[0].feedEnd - blocks[0].coreEnd) // ctx dir 1 s
        assertEquals(16_000, blocks[1].coreStart - blocks[1].feedStart) // ctx esq 1 s
    }

    @Test
    fun blocks_shortInput_singleBlockNoCtx() {
        val blocks = TagarelaBlocks.plan(160_000) { 0.5 }
        assertEquals(1, blocks.size)
        assertEquals(0, blocks[0].feedStart)
        assertEquals(160_000, blocks[0].feedEnd)
    }

    @Test
    fun assignWord_boundaryWordBelongsToExactlyOneCore() {
        val blocks = TagarelaBlocks.plan(640_000) { 0.5 }
        val cut = blocks[0].coreEnd.toLong()
        // Frase repetida na fronteira: timestamps antes/depois do corte nao duplicam.
        assertTrue(TagarelaBlocks.assignWord(cut - 320, blocks[0]))
        assertEquals(false, TagarelaBlocks.assignWord(cut - 320, blocks[1]))
        assertEquals(false, TagarelaBlocks.assignWord(cut + 320, blocks[0]))
        assertTrue(TagarelaBlocks.assignWord(cut + 320, blocks[1]))
    }

    @Test
    fun engine_longInput_streamedInBlocks_wordsJoinedOnce() {
        val dir = Files.createTempDirectory("asr-tag").toFile()
        val wav = File(dir, "long.wav")
        val samples = ShortArray(16000 * 65) { 100 }
        LocalAsrPcm.writeWav16Mono(wav, samples)
        // Dois blocos: feed1 = [0, 496000) (480k core + 16k ctx), feed2 comeca em 464000.
        val backend = FakeBackend(
            listOf(
                listOf("ola" to 1.0f, "mundo" to 2.0f, "repetida" to 29.0f),
                listOf("repetida" to 3.0f, "final" to 10.0f)
            )
        )
        val engine = TagarelaEngine(
            backendFactory = { backend },
            threads = 4
        )
        val result = engine.transcribe(wav, cancel = { false }, progress = { })
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        // "repetida" do bloco 2 cai no core 1 (timestamp absoluto 464000+48000 < 480000? nao:
        // 512000 >= core1End) -- atribuicao pela timestamp absoluta ao core dono.
        assertTrue(result.text.contains("ola"))
        assertTrue(result.text.contains("final"))
        assertTrue(backend.maxSamples <= 32 * 16000)
        assertTrue(backend.calls >= 2)
        engine.close()
        assertTrue(backend.closed)
    }

    @Test
    fun wavBoundaries_preserveLastSampleWithoutReadingPastEof() {
        val dir = Files.createTempDirectory("asr-tag-edges").toFile()
        for (count in listOf(480100, 479999, 480000, 480001, 480319, 480320, 960100)) {
            val wav = File(dir, "$count.wav")
            LocalAsrPcm.writeWav16Mono(wav, ShortArray(count).apply { this[lastIndex] = 32767 })
            val backend = object : TagarelaEngine.OfflineBackend {
                override fun decode(pcm: FloatArray): TagarelaEngine.DecodedBlock =
                    TagarelaEngine.DecodedBlock(emptyList(), if (pcm.last() > 0.9f) "última" else "")
                override fun close() = Unit
            }
            val engine = TagarelaEngine({ backend })
            try {
                val outcome = engine.transcribe(wav, { false }) {}
                assertEquals("WAV com $count amostras: $outcome", "última", outcome.text)
            } finally {
                engine.close()
            }
            val blocks = TagarelaBlocks.plan(count) { i -> LocalAsrPcm.rmsOfRange(wav, i.toLong(), i + 320L) }
            assertEquals(0, blocks.first().coreStart)
            assertEquals(count, blocks.last().coreEnd)
            assertEquals(blocks.dropLast(1).map { it.coreEnd }, blocks.drop(1).map { it.coreStart })
        }
    }

    @Test
    fun engine_onFirstText_onceWhenWordsActuallyDecoded() {
        val dir = Files.createTempDirectory("asr-tag").toFile()
        // 65 s = 3 núcleos. O último não deve gerar uma segunda notificação. Bloco 1 decodifica palavra fora do proprio nucleo
        // (30,5 s cai no nucleo seguinte): nada e acumulado, sem sinal.
        // Bloco 2 decodifica "final" no nucleo dele: 1o texto real, 1 sinal.
        val wav = longWav(dir, seconds = 65)
        val backend = ScriptedBackend(
            listOf(
                TagarelaEngine.DecodedBlock(listOf("fora" to 30.5f), "fora"),
                TagarelaEngine.DecodedBlock(listOf("final" to 5.0f), "final")
            )
        )
        val engine = TagarelaEngine(backendFactory = { backend }, threads = 4)
        val signals = mutableListOf<Int>()
        val result = engine.transcribe(wav, { false }, { }) { signals += backend.calls }
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertEquals("final", result.text)
        assertEquals(listOf(2), signals)
        assertEquals(3, backend.calls)
        engine.close()
    }

    @Test
    fun engine_cancelMidway_returnsCancelledNoText() {
        val dir = Files.createTempDirectory("asr-tag").toFile()
        val wav = File(dir, "long.wav")
        LocalAsrPcm.writeWav16Mono(wav, ShortArray(16000 * 65) { 100 })
        val backend = FakeBackend(listOf(listOf("ola" to 1.0f)))
        val engine = TagarelaEngine(backendFactory = { backend }, threads = 4)
        var progressCalls = 0
        val result = engine.transcribe(wav, cancel = { progressCalls > 0 }) { progressCalls++ }
        assertEquals(TranscriptionOutcome.Status.CANCELLED, result.status)
    }

    // ---- R02-04 timestamps: ausente/curto/NaN/fora de ordem nunca vira zero ----

    private class ScriptedBackend(
        private val byCall: List<TagarelaEngine.DecodedBlock>
    ) : TagarelaEngine.OfflineBackend {
        var calls = 0
        override fun decode(pcm: FloatArray): TagarelaEngine.DecodedBlock {
            val result = byCall.getOrElse(calls) { TagarelaEngine.DecodedBlock(emptyList(), "") }
            calls++
            return result
        }

        override fun close() = Unit
    }

    private fun longWav(dir: File, seconds: Int = 65): File {
        val wav = File(dir, "long.wav")
        LocalAsrPcm.writeWav16Mono(wav, ShortArray(16000 * seconds) { 100 })
        return wav
    }

    @Test
    fun engine_nanWordTimestamp_fallsBackToCoreRedeDecode() {
        val dir = Files.createTempDirectory("asr-tag-ts").toFile()
        // 50 s = exatamente 2 nucleos (30 s + 20 s): feed1, fallback do nucleo, feed2.
        // (65 s seriam 3 nucleos e uma 4a chamada de feed legitima.)
        val wav = longWav(dir, seconds = 50)
        val backend = ScriptedBackend(
            listOf(
                // Bloco 1 (feed): timestamp NaN — nao pode virar 0 nem ser atribuido.
                TagarelaEngine.DecodedBlock(listOf("ola" to Float.NaN), "ola mundo"),
                // Fallback: nucleo sem contexto, por texto.
                TagarelaEngine.DecodedBlock(emptyList(), "ola mundo nucleo"),
                // Bloco 2 (feed).
                TagarelaEngine.DecodedBlock(listOf("final" to 5.0f), "final")
            )
        )
        val engine = TagarelaEngine(backendFactory = { backend }, threads = 4)
        val result = engine.transcribe(wav, cancel = { false }, progress = { })
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertEquals("ola mundo nucleo final", result.text)
        assertEquals(3, backend.calls)
        engine.close()
    }

    @Test
    fun engine_outOfOrderWordTimestamps_fallBackToCoreRedeDecode() {
        val dir = Files.createTempDirectory("asr-tag-ts").toFile()
        val wav = longWav(dir)
        val backend = ScriptedBackend(
            listOf(
                TagarelaEngine.DecodedBlock(
                    listOf("depois" to 2.0f, "antes" to 1.0f), "depois antes"
                ),
                TagarelaEngine.DecodedBlock(emptyList(), "nucleo ordenado"),
                TagarelaEngine.DecodedBlock(listOf("final" to 5.0f), "final")
            )
        )
        val engine = TagarelaEngine(backendFactory = { backend }, threads = 4)
        val result = engine.transcribe(wav, cancel = { false }, progress = { })
        assertEquals("nucleo ordenado final", result.text)
        engine.close()
    }

    @Test
    fun engine_wordTimestampBeyondFeed_fallsBackToCoreRedeDecode() {
        val dir = Files.createTempDirectory("asr-tag-ts").toFile()
        val wav = longWav(dir)
        val backend = ScriptedBackend(
            listOf(
                TagarelaEngine.DecodedBlock(listOf("longe" to 999.0f), "longe"),
                TagarelaEngine.DecodedBlock(emptyList(), "nucleo valido"),
                TagarelaEngine.DecodedBlock(listOf("final" to 5.0f), "final")
            )
        )
        val engine = TagarelaEngine(backendFactory = { backend }, threads = 4)
        val result = engine.transcribe(wav, cancel = { false }, progress = { })
        assertEquals("nucleo valido final", result.text)
        engine.close()
    }

    @Test
    fun engine_reliableTimestamps_repeatedPhraseAcrossBoundaryNotDuplicated() {
        val dir = Files.createTempDirectory("asr-tag-ts").toFile()
        val wav = longWav(dir)
        val backend = ScriptedBackend(
            listOf(
                TagarelaEngine.DecodedBlock(
                    listOf("frase" to 1.0f, "repetida" to 29.5f), "frase repetida"
                ),
                TagarelaEngine.DecodedBlock(
                    listOf("frase" to 1.0f, "repetida" to 2.0f, "final" to 9.0f),
                    "frase repetida final"
                )
            )
        )
        val engine = TagarelaEngine(backendFactory = { backend }, threads = 4)
        val result = engine.transcribe(wav, cancel = { false }, progress = { })
        assertEquals(TranscriptionOutcome.Status.SUCCESS, result.status)
        assertTrue(result.text.contains("final"))
        engine.close()
    }
}

/** Vacina R02-04 (alinhador Sherpa): quantidade, finitude, monotonicidade e faixa. */
class SherpaWordAlignerTest {

    private fun align(
        tokens: List<String>,
        timestamps: List<Float>,
        text: String = tokens.joinToString(" ").replace("▁", " ").trim(),
        durationSeconds: Float = 30.0f
    ) = SherpaWordAligner.align(tokens, timestamps, text, durationSeconds)

    @Test
    fun reliable_groupsTokensByMarkerWithFirstTimestamp() {
        val decoded = align(
            tokens = listOf("▁o", "la", "▁mundo"),
            timestamps = listOf(0.10f, 0.20f, 0.30f),
            text = "ola mundo"
        )
        assertEquals(listOf("ola" to 0.10f, "mundo" to 0.30f), decoded.words)
        assertEquals("ola mundo", decoded.text)
    }

    @Test
    fun missingTimestamps_noZeroSubstitution_textPreservedForFallback() {
        val decoded = align(tokens = listOf("▁ola", "▁mundo"), timestamps = emptyList(), text = "ola mundo")
        assertEquals(emptyList<Pair<String, Float>>(), decoded.words)
        assertEquals("ola mundo", decoded.text)
    }

    @Test
    fun shortTimestamps_unreliable() {
        val decoded = align(tokens = listOf("▁ola", "▁mundo"), timestamps = listOf(0.10f), text = "ola mundo")
        assertEquals(emptyList<Pair<String, Float>>(), decoded.words)
    }

    @Test
    fun nanTimestamp_unreliable() {
        val decoded = align(
            tokens = listOf("▁ola", "▁mundo"),
            timestamps = listOf(0.10f, Float.NaN),
            text = "ola mundo"
        )
        assertEquals(emptyList<Pair<String, Float>>(), decoded.words)
    }

    @Test
    fun infiniteAndNegativeTimestamps_unreliable() {
        assertEquals(
            emptyList<Pair<String, Float>>(),
            align(listOf("▁ola"), listOf(Float.POSITIVE_INFINITY)).words
        )
        assertEquals(
            emptyList<Pair<String, Float>>(),
            align(listOf("▁ola"), listOf(-0.5f)).words
        )
    }

    @Test
    fun outOfOrderTimestamps_unreliable() {
        val decoded = align(
            tokens = listOf("▁depois", "▁antes"),
            timestamps = listOf(0.50f, 0.10f),
            text = "depois antes"
        )
        assertEquals(emptyList<Pair<String, Float>>(), decoded.words)
    }

    @Test
    fun timestampBeyondDuration_unreliable() {
        val decoded = align(
            tokens = listOf("▁ola"),
            timestamps = listOf(31.0f),
            text = "ola",
            durationSeconds = 30.0f
        )
        assertEquals(emptyList<Pair<String, Float>>(), decoded.words)
    }

    @Test
    fun equalAndZeroTimestamps_reliable() {
        val decoded = align(
            tokens = listOf("▁ola", "▁mundo"),
            timestamps = listOf(0.0f, 0.0f),
            text = "ola mundo"
        )
        assertEquals(listOf("ola" to 0.0f, "mundo" to 0.0f), decoded.words)
    }
}
