package br.gov.sp.pcsp.launcher

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bundle das três sessões do Qualcomm publicado atomicamente (§R02-04). */
internal class QualcommSessions<E : AutoCloseable, D : AutoCloseable, J : AutoCloseable>(
    val encoder: E,
    val decoder: D,
    val joint: J
) {
    /** Fecha na ordem inversa de abertura, ignorando falhas individuais. */
    fun closeAll() {
        runCatching { joint.close() }
        runCatching { decoder.close() }
        runCatching { encoder.close() }
    }
}

/**
 * Abre encoder → decoder → joint como UMA transacao: se qualquer abertura
 * falhar, as sessões já abertas são fechadas (rollback) e a exceção propaga
 * sem publicar bundle parcial — o motor nunca fica com encoder vazado nem
 * preso em "presente, decoder ausente".
 */
internal fun <E : AutoCloseable, D : AutoCloseable, J : AutoCloseable> transactionalQualcommSessions(
    openEncoder: () -> E,
    openDecoder: () -> D,
    openJoint: () -> J
): QualcommSessions<E, D, J> {
    var encoder: E? = null
    var decoder: D? = null
    try {
        val openedEncoder = openEncoder()
        encoder = openedEncoder
        val openedDecoder = openDecoder()
        decoder = openedDecoder
        val openedJoint = openJoint()
        return QualcommSessions(openedEncoder, openedDecoder, openedJoint)
    } catch (error: Throwable) {
        runCatching { decoder?.close() }
        runCatching { encoder?.close() }
        throw error
    }
}

/** Motor Qualcomm Parakeet (CPU ou HTP->CPU hibrido) transcrevendo por janelas K1+W2.
 *
 * Encoder aberto por caminho (o `.data` de 2,37 GB nunca entra em memoria como
 * bytes): CPU com `setIntraOpNumThreads` efetivo em cada sessao CPU; NPU com
 * contexto HTP v81, `session.disable_cpu_ep_fallback=1` so no encoder e
 * decoder/joint em CPU (threads governam a parte CPU). Uma sessao por
 * `(modelo, hardware, threads)`; tensores fechados em `finally`; o ambiente
 * ORT global do app nunca e fechado. Sem segunda passada.
 */
class QualcommParakeetEngine(
    private val commonDir: File,
    private val encoderModelFile: File,
    private val backend: String,
    private val threads: Int,
    private val htpOptions: Map<String, String> = emptyMap(),
    private val prepareAdspPath: () -> Unit = {}
) : OfflineEngine {

    private var encoderSession: OrtSession? = null
    private var decoderSession: OrtSession? = null
    private var jointSession: OrtSession? = null
    private var tokenizer: ParakeetTokenizer? = null
    private var frontend: ParakeetFrontend? = null
    private var closed = false

    /** Backend efetivo do encoder para diagnostico/recibo. */
    fun encoderBackendLabel(): String = if (backend == "npu") "qnn-htp" else "cpu"

    private fun ensureSessions() {
        if (encoderSession != null && decoderSession != null && jointSession != null) return
        val env = OrtEnvironment.getEnvironment()
        // Transacional (R02-04): as três sessões abrem ou todas fecham; os
        // campos só são publicados depois de tokenizer/frontend também prontos.
        val bundle = transactionalQualcommSessions(
            openEncoder = { createEncoderSession(env) },
            openDecoder = { cpuSession(File(commonDir, "decoder.onnx")) },
            openJoint = { cpuSession(File(commonDir, "joint.onnx")) }
        )
        try {
            val loadedTokenizer = ParakeetTokenizer.load(
                File(commonDir, "vocab.txt").inputStream(),
                File(commonDir, "especiais.txt").inputStream()
            )
            val loadedFrontend = ParakeetFrontend()
            encoderSession = bundle.encoder
            decoderSession = bundle.decoder
            jointSession = bundle.joint
            tokenizer = loadedTokenizer
            frontend = loadedFrontend
        } catch (error: Throwable) {
            bundle.closeAll()
            throw error
        }
    }

    private fun createEncoderSession(env: OrtEnvironment): OrtSession {
        val encoderOptions = OrtSession.SessionOptions()
        try {
            if (backend == "npu") {
                // Espelho do buildHtpReload da bancada: ADSP antes, fallback
                // CPU desligado so no encoder, fp16 HTP e QNN com as opcoes
                // do chamador (backend_path/htp_arch/vtcm/offload/profiling).
                prepareAdspPath()
                encoderOptions.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                encoderOptions.addConfigEntry("enable_htp_fp16_precision", "1")
                encoderOptions.addQnn(htpOptions)
            } else {
                encoderOptions.addCPU(true)
                encoderOptions.setIntraOpNumThreads(threads.coerceIn(1, 64))
            }
            return env.createSession(encoderModelFile.absolutePath, encoderOptions)
        } finally {
            encoderOptions.close()
        }
    }

    private fun cpuSession(model: File): OrtSession {
        if (!model.isFile() || model.length() == 0L) {
            throw IllegalStateException("modelo ausente: ${model.absolutePath}")
        }
        val options = OrtSession.SessionOptions()
        try {
            options.addCPU(true)
            options.setIntraOpNumThreads(threads.coerceIn(1, 64))
            return OrtEnvironment.getEnvironment().createSession(model.absolutePath, options)
        } finally {
            options.close()
        }
    }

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
    ): TranscriptionOutcome = transcribe(source, cancel, progress, onFirstText) { }

    override fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onFirstText: () -> Unit,
        onPartialText: (String) -> Unit
    ): TranscriptionOutcome {
        if (closed) return TranscriptionOutcome.failure("load", "motor fechado")
        val total = try {
            LocalAsrPcm.sampleCount(source).toInt()
        } catch (error: Exception) {
            return TranscriptionOutcome.failure("abrir", error.message ?: "WAV invalido")
        }
        if (total <= 0) return TranscriptionOutcome.noSpeech()
        try {
            ensureSessions()
        } catch (error: Exception) {
            return TranscriptionOutcome.failure("load", error.message ?: error.javaClass.simpleName)
        }
        val encoder = encoderSession ?: return TranscriptionOutcome.failure("load", "encoder ausente")
        val decoder = decoderSession ?: return TranscriptionOutcome.failure("load", "decoder ausente")
        val joint = jointSession ?: return TranscriptionOutcome.failure("load", "joint ausente")
        val activeTokenizer = tokenizer ?: return TranscriptionOutcome.failure("load", "tokenizer ausente")
        val activeFrontend = frontend ?: return TranscriptionOutcome.failure("load", "frontend ausente")
        val env = OrtEnvironment.getEnvironment()
        val stepper = OrtStepper(env, decoder, joint)
        var firstTextSignaled = false
        var stitchedPrefix = ""
        val currentWindowIds = mutableListOf<Int>()
        var lastPartialPublishedAt = 0L
        var lastPublishedText = ""
        fun publishPartial(force: Boolean = false) {
            val now = System.nanoTime()
            if (!force && now - lastPartialPublishedAt < 100_000_000L) return
            val tail = if (currentWindowIds.isEmpty()) "" else activeTokenizer.decode(currentWindowIds).trim()
            val combined = listOf(stitchedPrefix, tail).filter { it.isNotBlank() }.joinToString(" ")
            if (combined.isNotBlank() && combined != lastPublishedText) {
                lastPublishedText = combined
                lastPartialPublishedAt = now
                onPartialText(combined)
            }
        }
        val tdt = ParakeetTdt(stepper) { id ->
            // Registra a emissão no decoder, não a conclusão da janela inteira.
            if (!firstTextSignaled && activeTokenizer.decode(listOf(id)).isNotBlank()) {
                firstTextSignaled = true
                onFirstText()
            }
            currentWindowIds += id
            publishPartial()
        }

        val janelas = ParakeetWindows.planeja(total)
        val toksPorJanela = mutableListOf<List<ParakeetStitch.Tok>>()
        for (janela in janelas) {
            if (cancel()) return TranscriptionOutcome.cancelled()
            currentWindowIds.clear()
            val trecho = try {
                LocalAsrPcm.readRangeFloat(source, janela.fs.toLong(), janela.fe.toLong())
            } catch (error: Exception) {
                return TranscriptionOutcome.failure("ler-audio", error.message ?: "falha de leitura")
            }
            val features = activeFrontend.call(trecho)
            val validFrames = minOf(features.featuresLength / 8, ParakeetTdt.ENC_FRAMES)
            val encOut = try {
                inferEncoder(
                    env, encoder,
                    ParakeetFrontend.flatten1320(ParakeetFrontend.padTo1320(features.features)),
                    ParakeetFrontend.padMask1320(features.mask)
                )
            } catch (error: Exception) {
                return TranscriptionOutcome.failure("encoder", error.message ?: error.javaClass.simpleName)
            }
            if (encOut.size != ParakeetTdt.ENC_FRAMES * ParakeetTdt.HIDDEN) {
                return TranscriptionOutcome.failure("encoder", "dimensão inesperada: ${encOut.size}")
            }
            if (encOut.any { it.isNaN() || it.isInfinite() }) {
                return TranscriptionOutcome.failure("encoder", "saida do encoder nao finita")
            }
            val outcome = tdt.decode(encOut, validFrames, cancel)
            if (outcome.cancelled) return TranscriptionOutcome.cancelled()
            if (outcome.failed) {
                return TranscriptionOutcome.failure("tdt", outcome.error.ifBlank { "decode falhou" })
            }
            toksPorJanela += outcome.tokens.map { token ->
                ParakeetStitch.Tok(token.id, token.frame, token.dur, activeTokenizer.idToToken(token.id))
            }
            val doneWindows = janelas.subList(0, toksPorJanela.size)
            val partialEnd = doneWindows.last().fe
            val partialBorders = ParakeetWindows.fronteiras(doneWindows, partialEnd)
            val partialArrays = doneWindows.map { intArrayOf(it.indice, it.fs, it.fe) }
            val partialWords = ParakeetStitch.w2(partialArrays, toksPorJanela, partialBorders, partialEnd.toLong())
            stitchedPrefix = activeTokenizer.decode(partialWords.flatMap { it.toks }).trim()
            currentWindowIds.clear()
            publishPartial(force = true)
            progress(janela.indice + 1)
        }
        val fronteiras = ParakeetWindows.fronteiras(janelas, total)
        val windowArrays = janelas.map { intArrayOf(it.indice, it.fs, it.fe) }
        val palavras = ParakeetStitch.w2(windowArrays, toksPorJanela, fronteiras, total.toLong())
        val ids = palavras.flatMap { it.toks }
        val text = activeTokenizer.decode(ids)
        return if (text.isEmpty()) TranscriptionOutcome.noSpeech() else TranscriptionOutcome.success(text)
    }

    private fun inferEncoder(env: OrtEnvironment, session: OrtSession, feats: FloatArray, mask: IntArray): FloatArray {
        val feed = LinkedHashMap<String, OnnxTensor>()
        val featsTensor = floatTensor(env, feats, longArrayOf(1, ParakeetFrontend.MAX_FRAMES.toLong(), ParakeetFrontend.FEATURE_SIZE.toLong()))
        val maskTensor = intTensor(env, mask, longArrayOf(1, ParakeetFrontend.MAX_FRAMES.toLong()))
        try {
            feed["input_features"] = featsTensor
            feed["attention_mask"] = maskTensor
            session.run(feed).use { result ->
                return readAllFloats(result.get(0) as OnnxTensor)
            }
        } finally {
            featsTensor.close()
            maskTensor.close()
        }
    }

    /** Stepper ORT real: decoder/joint em CPU, tensores fechados por passo. */
    private class OrtStepper(
        private val env: OrtEnvironment,
        private val decoder: OrtSession,
        private val joint: OrtSession
    ) : ParakeetTdt.Stepper {
        private val stateShape = longArrayOf(
            ParakeetTdt.LSTM_LAYERS.toLong(), 1, ParakeetTdt.HIDDEN.toLong()
        )
        private val frameShape = longArrayOf(1, 1, ParakeetTdt.HIDDEN.toLong())

        override fun decoder(
            token: Int, h: FloatArray, c: FloatArray
        ): Triple<FloatArray, FloatArray, FloatArray> {
            val tokenTensor = intTensor(env, intArrayOf(token), longArrayOf(1, 1))
            val hTensor = floatTensor(env, h, stateShape)
            val cTensor = floatTensor(env, c, stateShape)
            try {
                val feed = LinkedHashMap<String, OnnxTensor>()
                feed["token_id"] = tokenTensor
                feed["h_in"] = hTensor
                feed["c_in"] = cTensor
                decoder.run(feed).use { result ->
                    val decOut = readFloatsN(result.get(0) as OnnxTensor, ParakeetTdt.HIDDEN)
                    val nextH = readFloatsN(result.get(1) as OnnxTensor, ParakeetTdt.LSTM_LAYERS * ParakeetTdt.HIDDEN)
                    val nextC = readFloatsN(result.get(2) as OnnxTensor, ParakeetTdt.LSTM_LAYERS * ParakeetTdt.HIDDEN)
                    return Triple(decOut, nextH, nextC)
                }
            } finally {
                tokenTensor.close()
                hTensor.close()
                cTensor.close()
            }
        }

        override fun joint(encFrame: FloatArray, decOut: FloatArray): FloatArray {
            val encTensor = floatTensor(env, encFrame, frameShape)
            val decTensor = floatTensor(env, decOut, frameShape)
            try {
                val feed = LinkedHashMap<String, OnnxTensor>()
                feed["enc_frame"] = encTensor
                feed["dec_out"] = decTensor
                joint.run(feed).use { result ->
                    return readAllFloats(result.get(0) as OnnxTensor)
                }
            } finally {
                encTensor.close()
                decTensor.close()
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { encoderSession?.close() }
        runCatching { decoderSession?.close() }
        runCatching { jointSession?.close() }
        encoderSession = null
        decoderSession = null
        jointSession = null
    }

    companion object {
        internal fun floatTensor(env: OrtEnvironment, data: FloatArray, shape: LongArray): OnnxTensor {
            val buffer = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder())
            buffer.asFloatBuffer().put(data)
            buffer.position(0)
            buffer.limit(data.size * 4)
            return OnnxTensor.createTensor(env, buffer.asFloatBuffer(), shape)
        }

        internal fun intTensor(env: OrtEnvironment, data: IntArray, shape: LongArray): OnnxTensor {
            val buffer = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder())
            buffer.asIntBuffer().put(data)
            buffer.position(0)
            buffer.limit(data.size * 4)
            return OnnxTensor.createTensor(env, buffer, shape, OnnxJavaType.INT32)
        }

        internal fun readAllFloats(tensor: OnnxTensor): FloatArray {
            val value = tensor.value
            when (value) {
                is FloatArray -> return value
                is Array<*> -> {
                    // float[][] / float[][][] achatados como na bancada.
                    val flat = mutableListOf<Float>()
                    fun collect(node: Any?) {
                        when (node) {
                            is FloatArray -> node.forEach { flat += it }
                            is Array<*> -> node.forEach { collect(it) }
                        }
                    }
                    collect(value)
                    return flat.toFloatArray()
                }
                else -> {
                    val buffer = tensor.floatBuffer
                    buffer.rewind()
                    val out = FloatArray(buffer.remaining())
                    buffer.get(out)
                    return out
                }
            }
        }

        internal fun readFloatsN(tensor: OnnxTensor, n: Int): FloatArray {
            val all = readAllFloats(tensor)
            return if (all.size >= n) all.copyOf(n) else all
        }
    }
}
