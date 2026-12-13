package br.gov.sp.pcsp.launcher

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/** Sessao Nemotron isolada (§5.5): CPU INT8 online, sem Qualcomm, sem servidor.
 *
 * Amostras reais em sequencia (`/32768f`), dreno `while(isReady) decode` sem
 * polling vazio, `language=pt-BR` em todo stream novo, endpoint desligado.
 * O stop publica somente o final nativo, uma vez; erro de flush e falha
 * explicita, nunca sucesso com a previa antiga. `reset` recria so o stream
 * e o estabilizador, nunca o recognizer.
 */
class NemotronEngine(
    private val backendFactory: () -> StreamingBackend,
    private val chunkMs: Int,
    private val threads: Int,
    private val onPreview: (stable: String, tail: String) -> Unit = { _, _ -> },
    private val clockNanos: () -> Long = System::nanoTime
) : StreamingEngine {

    /** Transporte Sherpa (real ou fake de teste). */
    interface StreamingBackend {
        fun accept(pcm: FloatArray)
        /** Decodes executados no ultimo accept (dreno while isReady). */
        fun drainDecodeCount(): Int = 0
        fun drainPartial(): String
        fun finishNative(): String
        fun newStream()
        fun closeStream()
        fun closeAll()
    }

    private var backend: StreamingBackend? = null
    private var stabilizer = NemotronWordStabilizer()
    private var started = false
    private var cancelled = false
    private var closed = false
    private var finishedOutcome: TranscriptionOutcome? = null
    @Volatile private var broken: TranscriptionOutcome? = null

    // Metricas de rajada real (R02-07): so ticks com decode viram rajada;
    // o tempo e o do accept+dreno medido aqui dentro, nunca do ritmo (pace).
    private val bursts = mutableListOf<Double>()
    private var acceptedSamplesTotal = 0L
    private var procNanosTotal = 0L
    private var peakDelayMsValue = 0.0

    /** Abre recognizer+stream uma unica vez; falha vira FAILURE tipado. */
    fun start(): TranscriptionOutcome {
        if (closed) return TranscriptionOutcome.failure("load", "motor fechado")
        if (started) return TranscriptionOutcome.success("")
        return try {
            backend = backendFactory()
            started = true
            TranscriptionOutcome.success("")
        } catch (error: Exception) {
            TranscriptionOutcome.failure("load", error.message ?: error.javaClass.simpleName)
        }
    }

    override fun accept(pcm: ShortArray) {
        acceptSamples(pcm)
    }

    /**
     * Normaliza, drena o pronto e publica estavel/cauda separadas.
     * A previa so e lida/publicada quando houve decode neste tick (protocolo
     * da bancada); ticks vazios nao contam como rajada.
     */
    fun acceptSamples(pcm: ShortArray) {
        if (!started || cancelled || finishedOutcome != null || broken != null) return
        val active = backend ?: return
        try {
            val startNs = clockNanos()
            active.accept(LocalAsrPcm.shortsToFloat(pcm))
            val decodes = active.drainDecodeCount()
            val elapsedNs = clockNanos() - startNs
            acceptedSamplesTotal += pcm.size
            if (decodes > 0) {
                val elapsedMs = elapsedNs / 1e6
                bursts += elapsedMs
                procNanosTotal += elapsedNs
                val audioMs = acceptedSamplesTotal * 1000.0 / 16000.0
                val delayMs = procNanosTotal / 1e6 - audioMs
                if (delayMs > peakDelayMsValue) peakDelayMsValue = delayMs
                val partial = active.drainPartial()
                val (stable, tail) = stabilizer.novaParcial(partial)
                onPreview(stable, tail)
            }
        } catch (error: Exception) {
            broken = TranscriptionOutcome.failure(
                "decode", error.message ?: error.javaClass.simpleName
            )
        }
    }

    /** Falha terminal registrada durante o decode, se houver. */
    fun terminalFailure(): TranscriptionOutcome? = broken

    /** Duracoes (ms) das rajadas reais de decode, em ordem. */
    fun burstsMs(): List<Double> = bursts.toList()

    /** Maior atraso acumulado (compute total - audio aceito), em ms. */
    fun peakDelayMs(): Double = peakDelayMsValue

    override fun finish(): TranscriptionOutcome {
        finishedOutcome?.let { return it }
        if (cancelled) {
            val outcome = TranscriptionOutcome.cancelled()
            finishedOutcome = outcome
            return outcome
        }
        broken?.let {
            finishedOutcome = it
            return it
        }
        val active = backend
            ?: return TranscriptionOutcome.failure("load", "sessao nao iniciada").also {
                finishedOutcome = it
            }
        val outcome = try {
            val native = active.finishNative().trim()
            if (native.isEmpty()) {
                TranscriptionOutcome.noSpeech()
            } else {
                TranscriptionOutcome.success(native)
            }
        } catch (error: Exception) {
            TranscriptionOutcome.failure("flush", error.message ?: error.javaClass.simpleName)
        }
        finishedOutcome = outcome
        return outcome
    }

    override fun reset() {
        backend?.newStream()
        stabilizer = NemotronWordStabilizer()
        bursts.clear()
        acceptedSamplesTotal = 0L
        procNanosTotal = 0L
        peakDelayMsValue = 0.0
        finishedOutcome = null
        broken = null
        cancelled = false
    }

    /** Cancela a sessao: saida nao confirmada e descartada no finish. */
    fun cancel() {
        cancelled = true
    }

    fun stableText(): String = stabilizer.stableText()
    fun tailText(): String = stabilizer.tailText()
    fun chunkMs(): Int = chunkMs
    fun threads(): Int = threads

    override fun close() {
        if (closed) return
        closed = true
        backend?.closeAll()
        backend = null
        started = false
    }

    companion object {
        /** Backend Sherpa real do modelo instalado (arquivos absolutos). */
        fun sherpaBackend(
            encoder: File, decoder: File, joiner: File, tokens: File, threads: Int
        ): StreamingBackend =
            SherpaStreamingBackend(encoder, decoder, joiner, tokens, threads)
    }
}

/** Backend Sherpa online (`OnlineRecognizer(null, cfg)`, `nemo_transducer`). */
internal class SherpaStreamingBackend(
    private val encoderFile: File,
    private val decoderFile: File,
    private val joinerFile: File,
    private val tokensFile: File,
    private val threads: Int
) : NemotronEngine.StreamingBackend {
    private val recognizer: OnlineRecognizer by lazy {
        val enc = encoderFile
        val dec = decoderFile
        val join = joinerFile
        val tok = tokensFile
        val transducerCfg = OnlineTransducerModelConfig().apply {
            encoder = encoderFile.absolutePath
            decoder = decoderFile.absolutePath
            joiner = joinerFile.absolutePath
        }
        val mc = OnlineModelConfig().apply {
            transducer = transducerCfg
            tokens = tokensFile.absolutePath
            numThreads = threads.coerceIn(1, 64)
            provider = "cpu"
            modelType = "nemo_transducer"
            modelingUnit = ""
            bpeVocab = ""
            debug = false
        }
        val config = OnlineRecognizerConfig().apply {
            featConfig = FeatureConfig(16000, 80, 0.0f)
            modelConfig = mc
            decodingMethod = "greedy_search"
            maxActivePaths = 4
            enableEndpoint = false
        }
        OnlineRecognizer(null, config)
    }

    private var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null
    private var closed = false
    private var lastAcceptDecodes = 0

    init {
        newStream()
    }

    override fun accept(pcm: FloatArray) {
        val activeStream = stream ?: throw IllegalStateException("stream fechado")
        activeStream.acceptWaveform(pcm, 16000)
        var decodes = 0
        while (recognizer.isReady(activeStream)) {
            recognizer.decode(activeStream)
            decodes++
        }
        lastAcceptDecodes = decodes
    }

    override fun drainDecodeCount(): Int = lastAcceptDecodes

    override fun drainPartial(): String {
        val activeStream = stream ?: return ""
        return recognizer.getResult(activeStream).text?.trim().orEmpty()
    }

    override fun finishNative(): String {
        val activeStream = stream ?: throw IllegalStateException("stream fechado")
        activeStream.inputFinished()
        while (recognizer.isReady(activeStream)) {
            recognizer.decode(activeStream)
        }
        return recognizer.getResult(activeStream).text?.trim().orEmpty()
    }

    override fun newStream() {
        closeStream()
        lastAcceptDecodes = 0
        val created = recognizer.createStream("")
        created.setOption("language", "pt-BR")
        stream = created
    }

    override fun closeStream() {
        stream?.let { runCatching { it.release() } }
        stream = null
    }

    override fun closeAll() {
        if (closed) return
        closed = true
        closeStream()
        runCatching { recognizer.release() }
    }
}
