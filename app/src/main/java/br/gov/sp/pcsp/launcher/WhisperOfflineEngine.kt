package br.gov.sp.pcsp.launcher

import android.content.Context
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Um trecho do arquivo com a rota que efetivamente o produziu (sem texto). */
data class WhisperOfflineChunkDecision(
    val index: Int,
    val route: String,
    val replay: String? = null,
)

/**
 * Relatório de uma transcrição de ARQUIVO, sem texto nem áudio. É o "recibo"
 * do motor novo: rota efetiva, parâmetros, divisões e replays de capacidade.
 */
data class WhisperOfflineReport(
    val modelId: String,
    val routeId: String,
    val language: String,
    val params: Map<String, Any?>,
    val chunks: List<WhisperOfflineChunkDecision>,
    val forcedCuts: Int,
    val capacityNotes: List<String>,
    val elapsedMs: Long,
)

internal sealed class WhisperOfflineChunk {
    data class Text(
        val text: String,
        val route: String,
        val replay: String? = null,
        val partial: Boolean = false,
        val noSpeech: Boolean = false,
    ) : WhisperOfflineChunk()

    data class Failure(
        val reason: String,
        val phase: String,
        val origemHtp: Boolean = false,
    ) : WhisperOfflineChunk()

    data class Cancelled(val reason: String = "") : WhisperOfflineChunk()
}

/** Fronteira de motor do arquivo (ORT ou whisper.cpp), testável por fake. */
internal interface WhisperOfflineBackend {
    val routeLabel: String
    val params: Map<String, Any?>

    fun transcribeChunk(
        pcm: FloatArray,
        cancel: () -> Boolean,
        onPartialText: (String) -> Unit,
    ): WhisperOfflineChunk

    /**
     * Caminho de arquivo inteiro para motores que aceitam o WAV diretamente
     * (whisper.cpp). `null` = o motor quer o laço de blocos (ORT).
     */
    fun transcribeFile(
        file: File,
        info: WhisperPcm16Wav.Info,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onPartialText: (String) -> Unit,
    ): TranscriptionOutcome? = null

    fun close()
}

/**
 * INT-2B §3 — motor de arquivos do Whisper atrás de [OfflineEngine].
 *
 * Não converte, não aplica VAD e não faz reserva (`LocalAsrOperations.reserve`
 * fica com o chamador). O WAV PCM16 mono 16 kHz é lido streaming; a rota ORT é
 * dividida em blocos de até 20 min (preferindo silêncio) e a rota whisper.cpp
 * passa o arquivo inteiro à sessão nativa, como a página atual.
 */
class WhisperOfflineEngine internal constructor(
    private val modelId: String,
    private val route: PreviewBlockRoute,
    private val language: String,
    private val backend: WhisperOfflineBackend,
    private val maxChunkSamples: Int = DEFAULT_MAX_CHUNK_SAMPLES,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : OfflineEngine {

    private val closed = AtomicBoolean(false)
    @Volatile
    var lastReport: WhisperOfflineReport? = null
        private set

    override fun transcribe(source: File, cancel: () -> Boolean, progress: (Int) -> Unit): TranscriptionOutcome =
        transcribe(source, cancel, progress, {}, {})

    override fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onFirstText: () -> Unit,
    ): TranscriptionOutcome = transcribe(source, cancel, progress, onFirstText, {})

    override fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onFirstText: () -> Unit,
        onPartialText: (String) -> Unit,
    ): TranscriptionOutcome {
        if (closed.get()) return TranscriptionOutcome.failure("fechado", "motor de arquivo ja fechado")
        val started = clockMs()
        val info = try {
            WhisperPcm16Wav.info(source)
        } catch (t: Throwable) {
            return TranscriptionOutcome.failure("audio", t.message ?: t.javaClass.simpleName)
        }
        val accumulated = StringBuilder()
        var firstNotified = false
        var lastEmitted = ""
        fun emit(text: String) {
            val t = text.trim()
            if (t.isNotEmpty() && !firstNotified) {
                firstNotified = true
                onFirstText()
            }
            if (t.isNotEmpty() && t != lastEmitted) {
                lastEmitted = t
                onPartialText(t)
            }
        }

        // whisper.cpp aceita o WAV inteiro e preserva o texto da página atual.
        val native = try {
            backend.transcribeFile(source, info, cancel, progress) { emit(it) }
        } catch (t: Throwable) {
            lastReport = WhisperOfflineReport(
                modelId, route.id, language, backend.params,
                emptyList(), 0, emptyList(), clockMs() - started,
            )
            return TranscriptionOutcome.failure(
                "transcricao", t.message ?: t.javaClass.simpleName,
            )
        }
        if (native != null) {
            // Backend que só devolve texto final (sem callback de segmento) não
            // pode pular onFirstText/onPartialText do contrato.
            if (!firstNotified && native.text.isNotBlank()) emit(native.text)
            lastReport = WhisperOfflineReport(
                modelId, route.id, language, backend.params,
                listOf(WhisperOfflineChunkDecision(1, backend.routeLabel)),
                0, emptyList(), clockMs() - started,
            )
            return native
        }

        var start = 0L
        var chunks = 0
        var forcedCuts = 0
        var allNoSpeech = true
        val decisions = ArrayList<WhisperOfflineChunkDecision>()
        val capacityNotes = ArrayList<String>()
        val total = info.samples
        try {
            progress(0)
            while (start < total) {
                if (cancel()) return TranscriptionOutcome.cancelled()
                val readCount = minOf(maxChunkSamples.toLong(), total - start).toInt()
                val pcm = WhisperPcm16Wav.readSamples(source, info, start, readCount)
                var cut = readCount
                if (readCount.toLong() == maxChunkSamples.toLong() && start + readCount < total) {
                    val boundary = lastSilenceBoundary(pcm)
                    if (boundary != null) {
                        cut = boundary
                    } else {
                        forcedCuts++
                    }
                }
                val chunk = if (cut == readCount) pcm else pcm.copyOf(cut)
                chunks++
                var partialChunk = ""
                val result = backend.transcribeChunk(chunk, cancel) { partial ->
                    partialChunk = partial
                    val combined = joinText(accumulated.toString(), partial)
                    if (combined.isNotEmpty()) emit(combined)
                }
                when (result) {
                    is WhisperOfflineChunk.Cancelled -> return TranscriptionOutcome.cancelled()
                    is WhisperOfflineChunk.Failure -> {
                        val base = accumulated.toString()
                        val message = buildString {
                            append(result.phase).append(": ").append(result.reason)
                            if (capacityNotes.isNotEmpty()) {
                                append("; ").append(capacityNotes.joinToString("; "))
                            }
                        }
                        return if (base.isNotBlank()) {
                            TranscriptionOutcome.partial(base).copy(message = message)
                        } else {
                            TranscriptionOutcome.failure(result.phase, message)
                        }
                    }
                    is WhisperOfflineChunk.Text -> {
                        if (result.noSpeech || result.text.isBlank()) {
                            // trecho sem fala não altera o texto acumulado
                        } else {
                            allNoSpeech = false
                            if (accumulated.isNotEmpty()) accumulated.append(' ')
                            accumulated.append(result.text.trim())
                        }
                        result.replay?.let { motivo ->
                            capacityNotes += "trecho $chunks: $motivo"
                        }
                        decisions += WhisperOfflineChunkDecision(chunks, result.route, result.replay)
                        emit(accumulated.toString())
                        if (result.partial) {
                            val base = accumulated.toString()
                            val message = buildString {
                                append("parcial na rota ").append(result.route)
                                if (capacityNotes.isNotEmpty()) {
                                    append("; ").append(capacityNotes.joinToString("; "))
                                }
                            }
                            return if (base.isNotBlank()) {
                                TranscriptionOutcome.partial(base).copy(message = message)
                            } else {
                                TranscriptionOutcome.failure("transcricao", message)
                            }
                        }
                    }
                }
                start += cut
                progress(chunks)
            }
        } catch (t: Throwable) {
            val base = accumulated.toString()
            val message = "${t.javaClass.simpleName}: ${t.message ?: ""}".trim()
            return if (base.isNotBlank()) {
                TranscriptionOutcome.partial(base).copy(message = message)
            } else {
                TranscriptionOutcome.failure("transcricao", message)
            }
        } finally {
            lastReport = WhisperOfflineReport(
                modelId, route.id, language, backend.params, decisions.toList(),
                forcedCuts, capacityNotes.toList(), clockMs() - started,
            )
        }

        if (cancel()) return TranscriptionOutcome.cancelled()
        val finalText = accumulated.toString().trim()
        val message = capacityNotes.joinToString("; ")
        return when {
            finalText.isNotEmpty() -> TranscriptionOutcome.success(finalText).copy(message = message)
            allNoSpeech -> TranscriptionOutcome.noSpeech()
            else -> TranscriptionOutcome.noSpeech()
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { backend.close() }
        }
    }

    internal fun isClosed(): Boolean = closed.get()

    companion object {
        /** 20 min de PCM 16 kHz — mesmo teto que a rota ORT recusava (MAX_AMOSTRAS). */
        const val DEFAULT_MAX_CHUNK_SAMPLES: Int = 20 * 60 * 16_000
        private const val FRAME_SAMPLES = 480
        private const val SILENCE_PEAK = 0.01f
        private const val MIN_SPLIT_SAMPLES = 60 * 16_000

        private fun joinText(a: String, b: String): String =
            listOf(a.trim(), b.trim()).filter { it.isNotEmpty() }.joinToString(" ")

        /**
         * Fim do último quadro silencioso do bloco (>= 1 min), ou `null` se não
         * houver silêncio aproveitável. O corte não descarta nem repete amostra:
         * é o índice exato onde o próximo bloco começa.
         */
        internal fun lastSilenceBoundary(pcm: FloatArray): Int? {
            var offset = 0
            var last: Int? = null
            while (offset + FRAME_SAMPLES <= pcm.size) {
                var peak = 0f
                for (i in offset until offset + FRAME_SAMPLES) {
                    val v = kotlin.math.abs(pcm[i])
                    if (v > peak) peak = v
                }
                if (peak <= SILENCE_PEAK) last = offset + FRAME_SAMPLES
                offset += FRAME_SAMPLES
            }
            return last?.takeIf { it >= MIN_SPLIT_SAMPLES && it < pcm.size }
        }
    }
}

/** Fábrica do motor de arquivos por modelo e rota explícita. */
object WhisperOfflineEngines {

    sealed class Open {
        data class Ready(val engine: WhisperOfflineEngine) : Open()
        data class Refused(val reason: String) : Open()
    }

    /**
     * Abre um motor para [modelId] na [route] explícita. A rota vem de
     * [WhisperLocalRoutes] (fatos do aparelho), o pacote ORT de `openVersion`
     * (nunca `active`) e a reserva fica com o chamador.
     */
    fun open(
        app: Context,
        modelId: String,
        route: PreviewBlockRoute,
        language: String = "pt",
        threads: Int = WhisperOrtRoute.threadsEfetivos(app),
        /** INT-2B §6.3 — cancelamento cooperativo da abertura (checkpoints). */
        cancelled: () -> Boolean = { false },
    ): Open {
        if (cancelled()) return Open.Refused("abertura cancelada")
        val model = WhisperLocalCatalog.modelFor(modelId)
            ?: return Open.Refused("modelo Whisper local desconhecido: $modelId")
        val facts = WhisperLocalRouteFacts.collect(app, model)
        if (cancelled()) return Open.Refused("abertura cancelada")
        val decision = WhisperLocalRoutes.decide(model, route, facts)
        if (decision.status != WhisperRouteStatus.PRONTA) {
            return Open.Refused("rota ${WhisperLocalRoutes.screenName(route)} de ${model.title}: ${decision.reason}")
        }
        return when (route) {
            PreviewBlockRoute.WHISPER_CPP -> openCpp(app, model, language, cancelled)
            PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.ORT_NPU, PreviewBlockRoute.ORT_HYBRID ->
                openOrt(app, model, route, language, threads, cancelled)
        }
    }

    private fun openCpp(
        app: Context,
        model: WhisperLocalModel,
        language: String,
        cancelled: () -> Boolean,
    ): Open {
        val ggml = WhisperLocalRouteFacts.ggmlFile(app, model)
            ?: return Open.Refused("ggml ausente/corrompido para ${model.title}")
        val opened = WhisperProductNative.open(ggml.absolutePath, cancelled) { msg ->
            android.util.Log.w("WhisperOfflineEngine", msg)
        }
        val generation = when (opened) {
            is WhisperProductNative.Open.Ready -> opened.generation
            is WhisperProductNative.Open.Refused ->
                return Open.Refused("abertura do ${model.title} em whisper.cpp: ${opened.reason}")
        }
        if (cancelled()) {
            WhisperProductNative.release(generation, 10_000L) { msg ->
                android.util.Log.w("WhisperOfflineEngine", msg)
            }
            return Open.Refused("abertura cancelada depois da carga do ggml")
        }
        return try {
            Open.Ready(
                WhisperOfflineEngine(
                    modelId = model.offlineId,
                    route = PreviewBlockRoute.WHISPER_CPP,
                    language = language,
                    backend = CppOfflineBackend(
                        generation, language, app.cacheDir,
                        controller = WhisperProductNative.controller,
                    ),
                )
            )
        } catch (t: Throwable) {
            WhisperProductNative.release(generation, 10_000L) { msg ->
                android.util.Log.w("WhisperOfflineEngine", msg)
            }
            Open.Refused("falha ao abrir motor whisper.cpp: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun openOrt(
        app: Context,
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        language: String,
        threads: Int,
        cancelled: () -> Boolean,
    ): Open {
        if (cancelled()) return Open.Refused("abertura cancelada")
        val ids = WhisperOrtModelCatalog.taskIdsPara(model.ortModel)
        val prompt = WhisperOrtPrompt.forLanguageWithTimestamps(language, ids.transcribe)
            ?: return Open.Refused(
                "Onnx RT aceita português, inglês ou espanhol; idioma recusado: $language"
            )
        val nativas = NativeDependencyManager.loadOrtRuntime(app)
        if (nativas.isFailure) {
            return Open.Refused("nativo ORT indisponível: ${nativas.exceptionOrNull()?.message}")
        }
        if (cancelled()) return Open.Refused("abertura cancelada")
        val root = File(app.filesDir, "ort-model")
        val opened = WhisperOrtPackageInstaller.openVersion(
            root,
            WhisperOrtModelCatalog.identity(model.ortModel),
            WhisperOrtModelCatalog.conjuntoPara(model.ortModel),
        )
        val pkg = when (opened) {
            is WhisperOrtPackageInstaller.Outcome.Ready -> opened.validated
            is WhisperOrtPackageInstaller.Outcome.Refused ->
                return Open.Refused("abertura da versão ${model.title}: ${opened.reason} — ${opened.detail}")
        }
        if (cancelled()) {
            runCatching { pkg.close() }
            return Open.Refused("abertura cancelada depois de abrir a versão")
        }
        try {
            WhisperOrtHtpRota.iniciar(app)
            val hardware = when (route) {
                PreviewBlockRoute.ORT_CPU -> WhisperSelectors.Hardware.CPU
                PreviewBlockRoute.ORT_NPU -> WhisperSelectors.Hardware.NPU
                PreviewBlockRoute.ORT_HYBRID -> WhisperSelectors.Hardware.HYBRID
                else -> return Open.Refused("rota não suportada pelo motor ORT: $route")
            }
            val rota = WhisperOrtRoute.rotaParaModelo(model.ortModel, hardware)
            val esperada = when (route) {
                PreviewBlockRoute.ORT_CPU -> WhisperOrtHtpAdmissao.ROTA_CPU
                PreviewBlockRoute.ORT_NPU -> WhisperOrtHtpAdmissao.ROTA_HTP
                PreviewBlockRoute.ORT_HYBRID -> WhisperOrtHtpAdmissao.ROTA_HTP_CPU
                else -> WhisperOrtHtpAdmissao.ROTA_CPU
            }
            if (rota != esperada) {
                runCatching { pkg.close() }
                return Open.Refused(
                    "rota ${WhisperLocalRoutes.screenName(route)} não admitida para ${model.title}: " +
                        "efetiva=$rota motivo=${WhisperOrtHtpRota.motivoRota()}"
                )
            }
            val identity = if (WhisperOrtHtpAdmissao.isHtp(rota)) {
                WhisperOrtHtpRota.identidadeNpu(model.ortModel).orEmpty()
            } else ""
            val snapshot = if (WhisperOrtHtpAdmissao.isHtp(rota)) {
                WhisperOrtHtpRota.snapshotDoModelo(model.ortModel)
            } else null
            val config = WhisperOrtGenerationConfig.parse(pkg.generationConfig.readText(Charsets.UTF_8))
            val vocab = JSONObject(pkg.vocab.readText(Charsets.UTF_8))
            val mapa = HashMap<String, Int>(vocab.length())
            for (key in vocab.keys()) mapa[key] = vocab.getInt(key)
            val tokenizer = WhisperOrtTokenizer.fromVocab(
                mapa, WhisperOrtModelCatalog.especiaisPara(model.ortModel),
            )
            val policy = WhisperOrtGenerationPolicy(
                prompt = prompt,
                config = config,
                timestampMode = true,
                transcribeTokenId = ids.transcribe,
                translateTokenId = ids.translate,
                noTimestampsTokenId = ids.noTimestamps,
            )
            val backend = OrtOfflineBackend(
                producer = WhisperOrtRoute.criarProdutorParaArquivo(tokenizer),
                pkg = pkg,
                policy = policy,
                threads = threads,
                rota = rota,
                identity = identity,
                snapshot = snapshot,
                params = mapOf(
                    "rota" to rota,
                    "threads" to threads,
                    "language" to language,
                    "timestamp_mode" to true,
                    "max_length" to config.maxLength,
                    "prompt_tokens" to prompt.size,
                ),
            )
            if (cancelled()) {
                runCatching { backend.close() }
                return Open.Refused("abertura cancelada depois de montar o motor ORT")
            }
            return Open.Ready(
                WhisperOfflineEngine(
                    modelId = model.offlineId,
                    route = route,
                    language = language,
                    backend = backend,
                )
            )
        } catch (t: Throwable) {
            runCatching { pkg.close() }
            return Open.Refused("falha ao abrir motor ORT: ${t.message ?: t.javaClass.simpleName}")
        }
    }
}

/** Backend ORT de arquivo: o produtor comum, com o pacote já aberto por versão. */
internal class OrtOfflineBackend(
    private val producer: WhisperOrtTranscriptionProducer,
    private val pkg: WhisperOrtPackageInstaller.Validated,
    private val policy: WhisperOrtGenerationPolicy,
    private val threads: Int,
    private val rota: String,
    private val identity: String,
    private val snapshot: WhisperNpuSnapshot.Verificado?,
    override val params: Map<String, Any?>,
    /** Injetável no teste JVM; produção usa o cache global da rota ORT. */
    private val closeCache: () -> Boolean = { WhisperOrtRoute.fecharSessoesOrt() },
) : WhisperOfflineBackend {

    private val jobId = "whisper-offline-${UUID.randomUUID()}"
    private val attempt = AtomicLong(0L)

    override val routeLabel: String = rota

    override fun transcribeChunk(
        pcm: FloatArray,
        cancel: () -> Boolean,
        onPartialText: (String) -> Unit,
    ): WhisperOfflineChunk {
        val request = WhisperOrtTranscriptionProducer.Request(
            jobId = jobId,
            attempt = attempt.incrementAndGet(),
            pcm = pcm,
            policy = policy,
            threads = threads,
            isCancelled = cancel,
            onPartialText = onPartialText,
            rota = rota,
            identidadeNpu = identity,
            snapshotNpu = snapshot,
            aoVivo = false,
            permitirReplayCpuPorFalhaHtp = false,
            permitirReplayCpuPorReplanejado = false,
        )
        return when (val r = producer.transcribe(pkg, request)) {
            is WhisperOrtTranscriptionProducer.Outcome.Done -> {
                val t = r.transcript
                when (t.outcome) {
                    WhisperOrtOutcome.CANCELLED -> WhisperOfflineChunk.Cancelled()
                    WhisperOrtOutcome.ERROR -> WhisperOfflineChunk.Failure(
                        t.error ?: "transcriber devolveu ERROR sem detalhe",
                        phase = "transcricao",
                    )
                    WhisperOrtOutcome.PARTIAL -> WhisperOfflineChunk.Text(
                        text = t.text,
                        route = r.rotaEfetiva,
                        replay = r.replay,
                        partial = true,
                    )
                    WhisperOrtOutcome.NO_SPEECH, WhisperOrtOutcome.NO_AUDIO -> WhisperOfflineChunk.Text(
                        text = "",
                        route = r.rotaEfetiva,
                        replay = r.replay,
                        noSpeech = true,
                    )
                    WhisperOrtOutcome.SUCCESS -> WhisperOfflineChunk.Text(
                        text = t.text,
                        route = r.rotaEfetiva,
                        replay = r.replay,
                    )
                }
            }
            is WhisperOrtTranscriptionProducer.Outcome.Cancelled -> WhisperOfflineChunk.Cancelled()
            is WhisperOrtTranscriptionProducer.Outcome.Failed -> WhisperOfflineChunk.Failure(
                reason = r.error,
                phase = if (r.origemHtp) "npu" else "transcricao",
                origemHtp = r.origemHtp,
            )
            is WhisperOrtTranscriptionProducer.Outcome.Busy -> WhisperOfflineChunk.Failure(
                "sessão ocupada: ${r.reason}", phase = "rota",
            )
            is WhisperOrtTranscriptionProducer.Outcome.Capacidade -> WhisperOfflineChunk.Failure(
                "limite de cache sem replay: ${r.motivo}", phase = "rota",
            )
            is WhisperOrtTranscriptionProducer.Outcome.Replanejado -> WhisperOfflineChunk.Failure(
                "pacote trocado durante o uso: ${r.motivo}", phase = "rota",
            )
        }
    }

    override fun close() {
        // INT-2B §2.8 — primeiro fecha as sessões (modelo sai da memória), depois
        // o registro de uso do pacote; a reserva é do chamador.
        var fechou = runCatching { closeCache() }.getOrDefault(false)
        if (!fechou) {
            // uso/compute ainda ativo: espera limitada, nunca libera o pacote antes
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!fechou && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(10L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                fechou = runCatching { closeCache() }.getOrDefault(false)
            }
            if (!fechou) {
                android.util.Log.w("WhisperOfflineEngine", "fecharSessoesOrt recusou (uso ativo); pacote nao fechado")
            }
        }
        if (fechou) runCatching { pkg.close() }
    }
}

/** Backend whisper.cpp de arquivo: a mesma sessão nativa do produto. */
internal class CppOfflineBackend(
    private val generation: Long,
    private val language: String,
    private val workDir: File,
    private val controller: WhisperSessionController,
) : WhisperOfflineBackend {

    override val routeLabel: String = "cpp"

    override val params: Map<String, Any?> = mapOf(
        "rota" to "cpp",
        "backend" to "cpu",
        "flash_attention" to false,
        "beam_size" to 5,
        "best_of" to 5,
        "word_timestamps" to false,
        "vad_filter" to false,
        "language" to language,
    )

    override fun transcribeChunk(
        pcm: FloatArray,
        cancel: () -> Boolean,
        onPartialText: (String) -> Unit,
    ): WhisperOfflineChunk = WhisperOfflineChunk.Failure(
        "whisper.cpp de arquivo usa o WAV inteiro; laço de blocos não se aplica",
        phase = "transcricao",
    )

    override fun transcribeFile(
        file: File,
        info: WhisperPcm16Wav.Info,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onPartialText: (String) -> Unit,
    ): TranscriptionOutcome {
        if (cancel()) return TranscriptionOutcome.cancelled()
        val running = AtomicBoolean(true)
        val watcher = Thread({
            while (running.get() && !cancel()) {
                try {
                    Thread.sleep(20L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (running.get() && cancel()) {
                WhisperProductNative.cancel(generation)
            }
        }, "whisper-offline-cancel").apply {
            isDaemon = true
            start()
        }
        val accumulated = StringBuilder()
        val callback = object : WhisperNative.Callback {
            override fun onSegment(text: String, startMs: Long, endMs: Long) {
                val t = text.trim()
                if (t.isEmpty()) return
                if (accumulated.isNotEmpty()) accumulated.append(' ')
                accumulated.append(t)
                onPartialText(accumulated.toString())
            }

            override fun onProgress(progresso: Int) {
                progress(progresso)
            }

            override fun onNativeLog(line: String) {}
        }
        return try {
            val (raw, status) = controller.transcribeAndStatus(
                generation,
                file.absolutePath,
                language,
                beamSize = 5,
                bestOf = 5,
                wordTimestamps = false,
                vadFilter = false,
                vadModelPath = "",
                callback = callback,
            )
            if (cancel()) return TranscriptionOutcome.cancelled()
            when (val parsed = WhisperResultParser.parse(raw, status)) {
                is WhisperTranscriptResult.Success ->
                    if (parsed.text.isBlank()) TranscriptionOutcome.noSpeech()
                    else TranscriptionOutcome.success(parsed.text)
                WhisperTranscriptResult.NoSpeech -> TranscriptionOutcome.noSpeech()
                is WhisperTranscriptResult.Cancelled -> TranscriptionOutcome.cancelled()
                is WhisperTranscriptResult.Error ->
                    TranscriptionOutcome.failure("transcricao", parsed.message)
            }
        } catch (t: Throwable) {
            TranscriptionOutcome.failure("transcricao", "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            running.set(false)
            watcher.interrupt()
            runCatching { watcher.join(500L) }
        }
    }

    override fun close() {
        WhisperProductNative.release(generation, 10_000L) { msg ->
            android.util.Log.w("WhisperOfflineEngine", msg)
        }
    }
}
