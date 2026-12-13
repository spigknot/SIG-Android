package br.gov.sp.pcsp.launcher

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File

/** Planejamento de blocos do TAGARELA (§5.4): nucleos de ate 30 s com 1 s de
 *  contexto de cada lado; corte preferido no silencio mais proximo nos
 *  ultimos 2 s (minimo RMS em janelas de 20 ms; empate, o mais tarde). */
object TagarelaBlocks {
    const val SAMPLE_RATE = 16000
    const val MAX_CORE = 30 * SAMPLE_RATE
    const val CONTEXT = SAMPLE_RATE
    const val FRAME = 320
    const val SEARCH_LAST = 2 * SAMPLE_RATE

    /** Nucleo `[coreStart, coreEnd)` com alimentacao `[feedStart, feedEnd)`. */
    data class Block(
        val coreStart: Int,
        val coreEnd: Int,
        val feedStart: Int,
        val feedEnd: Int
    )

    fun plan(totalSamples: Int, rmsAt: (frameStart: Int) -> Double): List<Block> {
        if (totalSamples <= 0) return emptyList()
        val blocks = mutableListOf<Block>()
        var start = 0
        while (start < totalSamples) {
            var coreEnd = start + minOf(totalSamples - start, MAX_CORE)
            if (coreEnd < totalSamples) {
                val zoneStart = maxOf(start + 1, coreEnd - SEARCH_LAST)
                var bestFrame = -1
                var bestRms = Double.POSITIVE_INFINITY
                var frame = ((zoneStart + FRAME - 1) / FRAME) * FRAME
                while (frame <= coreEnd && frame <= totalSamples - FRAME) {
                    val rms = rmsAt(frame)
                    if (rms <= bestRms) {
                        bestRms = rms
                        bestFrame = frame
                    }
                    frame += FRAME
                }
                if (bestFrame > start) coreEnd = bestFrame
            }
            blocks += Block(
                coreStart = start,
                coreEnd = coreEnd,
                feedStart = maxOf(0, start - CONTEXT),
                feedEnd = coreEnd + minOf(totalSamples - coreEnd, CONTEXT)
            )
            start = coreEnd
        }
        return blocks
    }

    /** A palavra pertence ao nucleo quando seu timestamp absoluto cai nele. */
    fun assignWord(wordStartSample: Long, block: Block): Boolean =
        wordStartSample >= block.coreStart && wordStartSample < block.coreEnd
}

/** Motor TAGARELA PT-BR (Sherpa offline CPU, greedy, 4 caminhos, 80 mel).
 *
 * Le o PCM em fluxo por blocos de ate 30 s (+1 s de contexto); nunca carrega
 * o audio longo inteiro. Palavras sao atribuidas por timestamps absolutos ao
 * nucleo dono; sem timestamps confiaveis, o nucleo e redecodificado sem
 * overlap e juntado por espaco, sem deduplicar fala legitima.
 */
class TagarelaEngine(
    private val backendFactory: () -> OfflineBackend,
    @Suppress("UNUSED_PARAMETER") private val threads: Int = 4
) : OfflineEngine {

    /** Backend de inferencia (Sherpa real ou fake de teste). */
    interface OfflineBackend {
        /** Decodifica o PCM do feed; palavras com timestamp em segundos do feed. */
        fun decode(pcm: FloatArray): DecodedBlock
        fun close()
    }

    /** Saida de um bloco decodificado. */
    data class DecodedBlock(val words: List<Pair<String, Float>>, val text: String)

    private var backend: OfflineBackend? = null
    private var closed = false

    override fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit
    ): TranscriptionOutcome = transcribe(source, cancel, progress) { }

    override fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onFirstText: () -> Unit
    ): TranscriptionOutcome {
        val totalLong = try {
            LocalAsrPcm.sampleCount(source)
        } catch (error: Exception) {
            return TranscriptionOutcome.failure("abrir", error.message ?: "WAV invalido")
        }
        if (totalLong <= 0L) return TranscriptionOutcome.noSpeech()
        if (totalLong > Int.MAX_VALUE) return TranscriptionOutcome.failure("abrir", "WAV muito longo")
        if (cancel()) return TranscriptionOutcome.cancelled()
        val blocks = try {
            TagarelaBlocks.plan(totalLong.toInt()) { frameStart ->
                LocalAsrPcm.rmsOfRange(source, frameStart.toLong(), frameStart.toLong() + TagarelaBlocks.FRAME)
            }
        } catch (error: Exception) {
            return TranscriptionOutcome.failure("planejar", error.message ?: error.javaClass.simpleName)
        }
        if (cancel()) return TranscriptionOutcome.cancelled()
        val activeBackend = try {
            backend ?: backendFactory().also { backend = it }
        } catch (error: Exception) {
            return TranscriptionOutcome.failure("load", error.message ?: error.javaClass.simpleName)
        } catch (error: LinkageError) {
            return TranscriptionOutcome.failure("load", error.message ?: error.javaClass.simpleName)
        }
        val words = mutableListOf<String>()
        var firstTextSignaled = false
        for ((index, block) in blocks.withIndex()) {
            if (cancel()) {
                return TranscriptionOutcome.cancelled()
            }
            val decoded = try {
                val pcm = LocalAsrPcm.readRangeFloat(source, block.feedStart.toLong(), block.feedEnd.toLong())
                activeBackend.decode(pcm)
            } catch (error: Exception) {
                return TranscriptionOutcome.failure("decode", error.message ?: error.javaClass.simpleName)
            }
            val wordsReliable = decoded.words.isNotEmpty() &&
                wordsTimestampsReliable(decoded.words, block)
            if (wordsReliable) {
                for ((word, timestampSeconds) in decoded.words) {
                    val absolute = block.feedStart + kotlin.math.round(timestampSeconds * TagarelaBlocks.SAMPLE_RATE)
                    if (TagarelaBlocks.assignWord(absolute.toLong(), block) && word.isNotBlank()) {
                        words += word.trim()
                    }
                }
            } else if (decoded.text.isNotBlank()) {
                // Sem timestamps confiaveis: redecodifica so o nucleo, sem overlap.
                val coreDecoded = try {
                    val corePcm = LocalAsrPcm.readRangeFloat(
                        source, block.coreStart.toLong(), block.coreEnd.toLong()
                    )
                    activeBackend.decode(corePcm)
                } catch (error: Exception) {
                    return TranscriptionOutcome.failure("decode", error.message ?: error.javaClass.simpleName)
                }
                val coreText = coreDecoded.text.trim()
                if (coreText.isNotBlank()) words += coreText.split(Regex("\\s+"))
            }
            // 1º texto real: só quando um bloco decodificado rendeu palavra
            // não-vazia já acumulada — o progresso do bloco, sozinho, não conta.
            if (!firstTextSignaled && words.isNotEmpty()) {
                firstTextSignaled = true
                onFirstText()
            }
            progress(index + 1)
            if (cancel()) return TranscriptionOutcome.cancelled()
        }
        val text = words.joinToString(" ").trim()
        return if (text.isEmpty()) TranscriptionOutcome.noSpeech() else TranscriptionOutcome.success(text)
    }

    override fun close() {
        if (closed) return
        closed = true
        backend?.close()
        backend = null
    }

    /**
     * Timestamps so sao confiaveis com finitude, monotonicidade e faixa
     * dentro do feed; qualquer desvio cai no fallback de nucleo sem
     * contexto — nunca vira zero.
     */
    private fun wordsTimestampsReliable(
        words: List<Pair<String, Float>>,
        block: TagarelaBlocks.Block
    ): Boolean {
        var previous = Float.NEGATIVE_INFINITY
        for ((word, timestampSeconds) in words) {
            if (word.isBlank()) continue
            if (!timestampSeconds.isFinite()) return false
            if (timestampSeconds < previous) return false
            previous = timestampSeconds
            val absolute = block.feedStart +
                kotlin.math.round(timestampSeconds * TagarelaBlocks.SAMPLE_RATE)
            if (absolute < block.feedStart || absolute > block.feedEnd) return false
        }
        return true
    }

    companion object {
        /** Backend Sherpa real: registrador de runtime chamado antes da 1a classe Sherpa. */
        fun sherpaBackend(
            encoder: File, decoder: File, joiner: File, tokens: File, threads: Int
        ): OfflineBackend =
            SherpaOfflineBackend(encoder, decoder, joiner, tokens, threads)
    }
}

/**
 * Alinha tokens do Sherpa em palavras com timestamp (R02-04).
 *
 * Valida quantidade exata (um timestamp por token), finitude, faixa
 * `[0, duracaoDoFeed]` e monotonicidade nao-decrescente. Qualquer desvio
 * devolve `words` vazias preservando `text` — o motor entao redecodifica o
 * nucleo sem contexto. Timestamp ausente NUNCA e substituido por zero.
 */
internal object SherpaWordAligner {

    fun align(
        tokens: List<String>,
        timestamps: List<Float>,
        text: String,
        durationSeconds: Float
    ): TagarelaEngine.DecodedBlock {
        if (tokens.isEmpty()) {
            return TagarelaEngine.DecodedBlock(emptyList(), text)
        }
        if (!timestampsReliable(tokens, timestamps, durationSeconds)) {
            return TagarelaEngine.DecodedBlock(emptyList(), text)
        }
        val words = mutableListOf<Pair<String, Float>>()
        var current = StringBuilder()
        var currentTimestamp = 0f
        fun flush() {
            val wordText = current.toString().trim()
            if (wordText.isNotEmpty()) words += wordText to currentTimestamp
            current = StringBuilder()
        }
        tokens.forEachIndexed { index, token ->
            val piece = token.replace("▁", " ")
            if (piece.startsWith(" ") && current.isNotEmpty()) flush()
            if (current.isEmpty()) {
                currentTimestamp = timestamps[index]
            }
            current.append(piece)
        }
        flush()
        return TagarelaEngine.DecodedBlock(words, text)
    }

    private fun timestampsReliable(
        tokens: List<String>,
        timestamps: List<Float>,
        durationSeconds: Float
    ): Boolean {
        if (timestamps.size != tokens.size) return false
        if (!durationSeconds.isFinite() || durationSeconds <= 0f) return false
        var previous = Float.NEGATIVE_INFINITY
        for (timestamp in timestamps) {
            if (!timestamp.isFinite()) return false
            if (timestamp < 0f || timestamp > durationSeconds) return false
            if (timestamp < previous) return false
            previous = timestamp
        }
        return true
    }
}

/** Backend Sherpa offline sobre arquivos absolutos instalados (provider cpu). */
internal class SherpaOfflineBackend(
    private val encoderFile: File,
    private val decoderFile: File,
    private val joinerFile: File,
    private val tokensFile: File,
    private val threads: Int
) : TagarelaEngine.OfflineBackend {
    private val recognizer: OfflineRecognizer by lazy {
        val enc = encoderFile
        val dec = decoderFile
        val join = joinerFile
        val tok = tokensFile
        val transducerCfg = OfflineTransducerModelConfig().apply {
            encoder = encoderFile.absolutePath
            decoder = decoderFile.absolutePath
            joiner = joinerFile.absolutePath
        }
        val mc = OfflineModelConfig().apply {
            transducer = transducerCfg
            tokens = tokensFile.absolutePath
            numThreads = threads
            provider = "cpu"
            modelType = ""
            debug = false
        }
        val config = OfflineRecognizerConfig().apply {
            featConfig = FeatureConfig(16000, 80, 0.0f)
            modelConfig = mc
            decodingMethod = "greedy_search"
            maxActivePaths = 4
        }
        OfflineRecognizer(null, config)
    }

    private var closed = false

    override fun decode(pcm: FloatArray): TagarelaEngine.DecodedBlock {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(pcm, 16000)
            recognizer.decode(stream)
            val result = recognizer.getResult(stream)
            val tokens = result.tokens?.toList() ?: emptyList()
            val timestamps = result.timestamps?.toList() ?: emptyList()
            val text = result.text?.trim().orEmpty()
            return SherpaWordAligner.align(
                tokens = tokens,
                timestamps = timestamps,
                text = text,
                durationSeconds = pcm.size / 16000.0f
            )
        } finally {
            runCatching { stream.release() }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { recognizer.release() }
    }
}
