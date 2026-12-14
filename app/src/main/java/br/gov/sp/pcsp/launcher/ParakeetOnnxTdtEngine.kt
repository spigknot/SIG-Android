package br.gov.sp.pcsp.launcher

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/**
 * Motor offline do Parakeet TDT v3 PT-BR 30s (onnx-asr, INT8) em ORT CPU.
 *
 * O pacote tem tres grafos, nao o layout Sherpa do TAGARELA:
 * `nemo128.onnx` (PCM -> 128 mel), `encoder-model.int8.onnx` (mel ->
 * `[1,1024,T]`) e `decoder_joint-model.int8.onnx` (decoder LSTM + joint
 * fundidos, saida `[1,T,1,8198]`). O runtime vem de
 * [NativeDependencyManager.loadOrtRuntime]; nenhum ZIP nativo muda.
 *
 * Audios longos usam [TagarelaBlocks] (nucleos <=30 s + 1 s de contexto,
 * corte no silencio) lidos por faixa via [LocalAsrPcm]. Palavras sao
 * agrupadas por ` ` e atribuidas ao nucleo pelo timestamp absoluto do
 * primeiro frame (`frame * 8 * 160` = 80 ms), sem duplicar fala na borda.
 * O loop TDT puro vive em [ParakeetTdt] com [ParakeetTdt.Stepper] injetavel.
 */
class ParakeetOnnxTdtEngine(
    private val backendFactory: () -> FusedBackend,
    @Suppress("UNUSED_PARAMETER") private val threads: Int = 4
) : OfflineEngine {

    /** Decodificacao de um bloco pelo backend fundido (ORT real ou fake). */
    interface FusedBackend {
        /** Token nao-blank com frame de 80 ms no feed e duracao TDT. */
        data class Token(val id: Int, val frame: Int, val dur: Int)

        /** Decodifica o PCM do feed; cancelamento/falha viram excecao. */
        fun decode(pcm: FloatArray, cancel: () -> Boolean): List<Token>

        /** Texto SentencePiece do id (vazio para especiais/blank). */
        fun tokenText(id: Int): String

        fun close()
    }

    private data class Word(val text: String, val startFrame: Int)

    private var backend: FusedBackend? = null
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
        if (closed) return TranscriptionOutcome.failure("load", "motor fechado")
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
            if (cancel()) return TranscriptionOutcome.cancelled()
            val tokens = try {
                val pcm = LocalAsrPcm.readRangeFloat(
                    source, block.feedStart.toLong(), block.feedEnd.toLong()
                )
                activeBackend.decode(pcm, cancel)
            } catch (_: CancellationException) {
                return TranscriptionOutcome.cancelled()
            } catch (error: Exception) {
                return TranscriptionOutcome.failure("decode", error.message ?: error.javaClass.simpleName)
            }
            for (word in groupWords(tokens, activeBackend)) {
                val absoluteStart = block.feedStart.toLong() +
                    word.startFrame.toLong() * FRAME_SAMPLES
                if (TagarelaBlocks.assignWord(absoluteStart, block)) {
                    words += word.text
                }
            }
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

    /**
     * Agrupa tokens SentencePiece em palavras: ` ` abre palavra; o frame do
     * primeiro token e o timestamp dela. Especiais/blank nao viram texto.
     */
    private fun groupWords(tokens: List<FusedBackend.Token>, backend: FusedBackend): List<Word> {
        val words = mutableListOf<Word>()
        var current = StringBuilder()
        var startFrame = 0
        fun flush() {
            // U+2581 (marcador de espaco do SentencePiece) vira espaco; um
            // replace espaco->espaco e no-op e vazaria '▁' no texto final.
            val text = current.toString().replace("▁", " ").trim()
            if (text.isNotEmpty()) words += Word(text, startFrame)
            current = StringBuilder()
        }
        for (token in tokens) {
            val raw = backend.tokenText(token.id)
            if (raw.isEmpty()) continue
            val startsWord = raw.startsWith(" ")
            if (startsWord && current.isNotEmpty()) flush()
            if (current.isEmpty()) startFrame = token.frame
            current.append(raw)
        }
        flush()
        return words
    }

    override fun close() {
        if (closed) return
        closed = true
        backend?.close()
        backend = null
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val HOP = 160
        const val SUBSAMPLING = 8

        /** 80 ms por frame do encoder (subsampling 8 x hop 160). */
        const val FRAME_SAMPLES = HOP * SUBSAMPLING
        const val VOCAB_SIZE = 8193
        const val BLANK = 8192
        const val NUM_DURATIONS = 5
        const val JOINT_OUT = VOCAB_SIZE + NUM_DURATIONS
        const val LSTM_LAYERS = 2
        const val LSTM_HIDDEN = 640
        const val ENCODER_DIM = 1024
        const val NEMO_FEATURES = 128

        /** Backend ORT real sobre os cinco arquivos do bloco instalado. */
        fun ortBackend(
            nemo: File,
            encoder: File,
            decoderJoint: File,
            vocab: File,
            threads: Int
        ): FusedBackend = OrtFusedBackend(nemo, encoder, decoderJoint, vocab, threads)
    }
}

/** Backend ORT: tres sessoes CPU, tensores fechados por chamada. */
private class OrtFusedBackend(
    private val nemoFile: File,
    private val encoderFile: File,
    private val decoderJointFile: File,
    private val vocabFile: File,
    private val threads: Int
) : ParakeetOnnxTdtEngine.FusedBackend {

    private data class EncoderOut(val flat: FloatArray, val frames: Int, val valid: Int)
    private data class DecoderStep(val joint: FloatArray, val h: FloatArray, val c: FloatArray)

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private var nemoSession: OrtSession? = null
    private var encoderSession: OrtSession? = null
    private var decoderSession: OrtSession? = null
    private var tokenizer: ParakeetTokenizer? = null
    private var closed = false

    private fun openSession(file: File): OrtSession {
        check(file.isFile && file.length() > 0L) { "modelo ausente: ${file.absolutePath}" }
        val options = OrtSession.SessionOptions()
        try {
            options.addCPU(true)
            options.setIntraOpNumThreads(threads.coerceIn(1, 64))
            return env.createSession(file.absolutePath, options)
        } finally {
            options.close()
        }
    }

    private fun ensureSessions() {
        if (nemoSession != null && encoderSession != null && decoderSession != null) return
        val opened = mutableListOf<OrtSession>()
        try {
            nemoSession = openSession(nemoFile).also { opened += it }
            encoderSession = openSession(encoderFile).also { opened += it }
            decoderSession = openSession(decoderJointFile).also { opened += it }
            tokenizer = loadTokenizer(vocabFile)
        } catch (error: Throwable) {
            opened.reversed().forEach { session -> runCatching { session.close() } }
            nemoSession = null
            encoderSession = null
            decoderSession = null
            tokenizer = null
            throw error
        }
    }

    private fun loadTokenizer(file: File): ParakeetTokenizer {
        check(file.isFile && file.length() > 0L) { "vocab.txt ausente: ${file.absolutePath}" }
        val lines = file.readLines(Charsets.UTF_8)
        require(lines.size == ParakeetOnnxTdtEngine.VOCAB_SIZE) {
            "vocab.txt com ${lines.size} linhas, esperado ${ParakeetOnnxTdtEngine.VOCAB_SIZE}"
        }
        val pieces = lines.mapIndexed { index, line ->
            val cut = line.lastIndexOf(' ')
            require(cut > 0) { "linha de vocab invalida: $index" }
            val id = line.substring(cut + 1).toIntOrNull()
            require(id == index) { "id de vocab divergente na linha $index" }
            line.substring(0, cut)
        }
        val specials = (0..9).toSet() + ParakeetOnnxTdtEngine.BLANK
        return ParakeetTokenizer(pieces, specials)
    }

    override fun tokenText(id: Int): String =
        tokenizer?.idToToken(id).orEmpty()

    override fun decode(
        pcm: FloatArray,
        cancel: () -> Boolean
    ): List<ParakeetOnnxTdtEngine.FusedBackend.Token> {
        if (closed) throw IllegalStateException("motor fechado")
        ensureSessions()
        if (cancel()) throw CancellationException("cancelado")
        val (features, featureFrames, featureLength) = runPreprocessor(pcm)
        if (cancel()) throw CancellationException("cancelado")
        val encoded = runEncoder(features, featureFrames, featureLength)
        if (cancel()) throw CancellationException("cancelado")
        encoderFlat = encoded.flat
        encoderFrames = encoded.frames
        val stepper = OrtFusedStepper(encoded.frames) { token, h, c ->
            runDecoder(token, h, c)
        }
        val tdt = ParakeetTdt(
            stepper = stepper,
            vocabSize = ParakeetOnnxTdtEngine.VOCAB_SIZE,
            numDurations = ParakeetOnnxTdtEngine.NUM_DURATIONS,
            lstmLayers = ParakeetOnnxTdtEngine.LSTM_LAYERS,
            encoderDim = ParakeetOnnxTdtEngine.ENCODER_DIM,
            lstmHidden = ParakeetOnnxTdtEngine.LSTM_HIDDEN,
            decStart = ParakeetOnnxTdtEngine.BLANK,
            blankId = ParakeetOnnxTdtEngine.BLANK,
            maxFrames = encoded.frames
        )
        val outcome = tdt.decode(encoded.flat, encoded.valid, cancel)
        if (outcome.cancelled) throw CancellationException("cancelado")
        if (outcome.failed) throw IllegalStateException(outcome.error.ifBlank { "decode TDT falhou" })
        return outcome.tokens.map { token ->
            ParakeetOnnxTdtEngine.FusedBackend.Token(token.id, token.frame, token.dur)
        }
    }

    /** nemo128: PCM float -> features [1,128,T] + comprimento valido. */
    private fun runPreprocessor(pcm: FloatArray): Triple<FloatArray, Int, Long> {
        val session = nemoSession ?: error("nemo128 ausente")
        val wave = QualcommParakeetEngine.floatTensor(
            env, pcm, longArrayOf(1, pcm.size.toLong())
        )
        val length = longTensor(env, longArrayOf(pcm.size.toLong()), longArrayOf(1))
        try {
            val feed = mapOf("waveforms" to wave, "waveforms_lens" to length)
            session.run(feed).use { result ->
                val featuresTensor = result.get(0) as OnnxTensor
                val shape = featuresTensor.info.shape
                val frames = shape[2].toInt()
                val features = QualcommParakeetEngine.readAllFloats(featuresTensor)
                val lengths = readLongs(result.get(1) as OnnxTensor)
                return Triple(features, frames, lengths.firstOrNull() ?: frames.toLong())
            }
        } finally {
            runCatching { wave.close() }
            runCatching { length.close() }
        }
    }

    /** Encoder conformer: [1,128,T] -> [1,1024,T'] + frames validos. */
    private fun runEncoder(features: FloatArray, frames: Int, featureLength: Long): EncoderOut {
        val session = encoderSession ?: error("encoder ausente")
        val signal = QualcommParakeetEngine.floatTensor(
            env, features,
            longArrayOf(1, ParakeetOnnxTdtEngine.NEMO_FEATURES.toLong(), frames.toLong())
        )
        val length = longTensor(env, longArrayOf(featureLength), longArrayOf(1))
        try {
            val feed = mapOf("audio_signal" to signal, "length" to length)
            session.run(feed).use { result ->
                val outTensor = result.get(0) as OnnxTensor
                val shape = outTensor.info.shape
                val outFrames = shape[2].toInt()
                val flat = QualcommParakeetEngine.readAllFloats(outTensor)
                val lengths = readLongs(result.get(1) as OnnxTensor)
                val valid = (lengths.firstOrNull() ?: outFrames.toLong())
                    .toInt().coerceIn(0, outFrames)
                return EncoderOut(flat, outFrames, valid)
            }
        } finally {
            runCatching { signal.close() }
            runCatching { length.close() }
        }
    }

    /** decoder_joint fundido: um token + estados -> joint de todos os frames. */
    private fun runDecoder(token: Int, h: FloatArray, c: FloatArray): DecoderStep {
        val session = decoderSession ?: error("decoder_joint ausente")
        val encoder = encoderFlat ?: error("encoder nao executado")
        val frames = encoderFrames
        val target = QualcommParakeetEngine.intTensor(
            env, intArrayOf(token), longArrayOf(1, 1)
        )
        val targetLength = QualcommParakeetEngine.intTensor(
            env, intArrayOf(1), longArrayOf(1)
        )
        val stateShape = longArrayOf(
            ParakeetOnnxTdtEngine.LSTM_LAYERS.toLong(), 1,
            ParakeetOnnxTdtEngine.LSTM_HIDDEN.toLong()
        )
        val hTensor = QualcommParakeetEngine.floatTensor(env, h, stateShape)
        val cTensor = QualcommParakeetEngine.floatTensor(env, c, stateShape)
        val encoderTensor = QualcommParakeetEngine.floatTensor(
            env, encoder,
            longArrayOf(1, ParakeetOnnxTdtEngine.ENCODER_DIM.toLong(), frames.toLong())
        )
        try {
            val feed = mapOf(
                "encoder_outputs" to encoderTensor,
                "targets" to target,
                "target_length" to targetLength,
                "input_states_1" to hTensor,
                "input_states_2" to cTensor
            )
            session.run(feed).use { result ->
                val joint = QualcommParakeetEngine.readAllFloats(result.get(0) as OnnxTensor)
                val nextH = QualcommParakeetEngine.readAllFloats(result.get(2) as OnnxTensor)
                val nextC = QualcommParakeetEngine.readAllFloats(result.get(3) as OnnxTensor)
                return DecoderStep(joint, nextH, nextC)
            }
        } finally {
            runCatching { target.close() }
            runCatching { targetLength.close() }
            runCatching { hTensor.close() }
            runCatching { cTensor.close() }
            runCatching { encoderTensor.close() }
        }
    }

    private var encoderFlat: FloatArray? = null
    private var encoderFrames: Int = 0

    private fun readLongs(tensor: OnnxTensor): LongArray {
        val value = tensor.value
        if (value is LongArray) return value
        val buffer = tensor.longBuffer
        buffer.rewind()
        val out = LongArray(buffer.remaining())
        buffer.get(out)
        return out
    }

    private fun longTensor(env: OrtEnvironment, data: LongArray, shape: LongArray): OnnxTensor {
        val buffer = ByteBuffer.allocateDirect(data.size * 8).order(ByteOrder.nativeOrder())
        buffer.asLongBuffer().put(data)
        buffer.position(0)
        buffer.limit(data.size * 8)
        return OnnxTensor.createTensor(env, buffer.asLongBuffer(), shape)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { nemoSession?.close() }
        runCatching { encoderSession?.close() }
        runCatching { decoderSession?.close() }
        nemoSession = null
        encoderSession = null
        decoderSession = null
        tokenizer = null
        encoderFlat = null
    }

    /** Stepper fundido: `decoder` guarda o joint de todos os frames. */
    private inner class OrtFusedStepper(
        private val frames: Int,
        private val decoderCall: (Int, FloatArray, FloatArray) -> DecoderStep
    ) : ParakeetTdt.Stepper {
        private var jointFlat: FloatArray? = null

        override fun decoder(
            token: Int,
            h: FloatArray,
            c: FloatArray
        ): Triple<FloatArray, FloatArray, FloatArray> {
            val step = decoderCall(token, h, c)
            jointFlat = step.joint
            return Triple(FloatArray(0), step.h, step.c)
        }

        override fun joint(encFrame: FloatArray, decOut: FloatArray): FloatArray =
            error("decoder_joint fundido exige o indice do frame")

        override fun joint(encFrame: FloatArray, decOut: FloatArray, frameIndex: Int): FloatArray {
            val flat = jointFlat ?: error("decoder_joint nao inicializado")
            val from = frameIndex * ParakeetOnnxTdtEngine.JOINT_OUT
            require(frameIndex in 0 until frames && from >= 0 && from + ParakeetOnnxTdtEngine.JOINT_OUT <= flat.size) {
                "frame fora do joint: $frameIndex/$frames"
            }
            return flat.copyOfRange(from, from + ParakeetOnnxTdtEngine.JOINT_OUT)
        }
    }
}