package br.gov.sp.pcsp.launcher

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File

/** Fabrica e validacao dos motores sobre os blocos instalados (§4.4, §5).
 *
 * Registra o JNI do Sherpa instalado via [NativeDependencyManager] antes da
 * primeira classe Sherpa e monta cada motor com caminhos absolutos dos
 * blocos compartilhados. QAIRT e pacote nativo globais nunca sao tocados.
 */
object LocalAsrEngines {

    /**
     * INT-1 §3.2 — o Whisper local tem catálogo e rotas, mas ainda **não** tem
     * motor de produto (a INT-2 entrega o contrato/adaptador). Qualquer pedido
     * com ID do Whisper é recusado com mensagem clara, em vez de cair no
     * motor de outro modelo (o `else` de `createNemotron` viraria 1120 ms).
     */
    fun refusalFor(
        modelId: String?,
        whisperEnabled: Boolean = LocalAsrCatalog.WHISPER_PRODUCT_ENABLED,
    ): String? =
        if (LocalAsrCatalog.isWhisper(modelId) && !whisperEnabled) {
            "Whisper local ainda não tem motor de produto nesta versão (INT-2): $modelId"
        } else {
            null
        }

    fun abi(): String {
        val supported = Build.SUPPORTED_ABIS?.toList().orEmpty()
        return when {
            "arm64-v8a" in supported -> "arm64-v8a"
            "x86_64" in supported -> "x86_64"
            else -> "arm64-v8a"
        }
    }

    /**
     * Pre-carrega o JNI do Sherpa por caminho absoluto validado, antes da
     * primeira classe Sherpa tocar o `System.loadLibrary` do AAR.
     * Lib ja carregada neste processo conta como sucesso (idempotente).
     */
    fun preloadSherpaJni(lib: File): Boolean {
        if (!lib.isFile || lib.length() == 0L) return false
        return try {
            System.load(lib.absolutePath)
            true
        } catch (error: UnsatisfiedLinkError) {
            error.message.orEmpty().contains("already loaded", ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Registra o diretorio do JNI Sherpa da ABI, pre-carrega a lib instalada
     * por caminho absoluto e marca o bloco como mapeado neste processo.
     */
    fun ensureSherpaRuntime(runtime: LocalAsrRuntime): Boolean {
        val abi = abi()
        val blockId = "sherpa-runtime-$abi"
        val dir = runtime.installedBlockDir(blockId)
        val lib = File(dir, "libsherpa-onnx-jni.so")
        if (!preloadSherpaJni(lib)) return false
        NativeDependencyManager.registerNativeLibraryDir(dir)
        runtime.markMapped(blockId)
        return true
    }

    /**
     * Resolve [encoder, decoder, joiner, tokens] do Sherpa para validacao,
     * procurando primeiro no staging do bloco e depois nos blocos instalados
     * e nos irmaos em staging (layout em blocos: `nemotron-common` +
     * `nemotron-<chunk>` separados). `null` se algum papel
     * nao existir em lugar nenhum.
     */
    fun resolveSherpaFilesForValidation(
        runtime: LocalAsrRuntime,
        stagingDir: File,
        blockId: String
    ): List<File>? {
        val candidateDirs = mutableListOf(stagingDir, runtime.installedBlockDir(blockId))
        stagingDir.parentFile?.listFiles()?.forEach { dir ->
            if (dir.isDirectory) candidateDirs += dir
        }
        runtime.installedDir.listFiles()?.forEach { dir ->
            if (dir.isDirectory &&
                (dir.name == "tagarela" || dir.name.startsWith("nemotron"))
            ) {
                candidateDirs += dir
            }
        }
        val roles = listOf(
            "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"
        )
        val resolved = mutableListOf<File>()
        for (role in roles) {
            val found = candidateDirs
                .map { dir -> File(dir, role) }
                .firstOrNull { it.isFile }
                ?: return null
            resolved += found
        }
        return resolved
    }

    /** Runtime para validar: o instalado ou o irmao ainda em staging. */
    private fun ensureSherpaRuntimeForValidation(
        runtime: LocalAsrRuntime,
        stagingDir: File
    ): Boolean {
        if (ensureSherpaRuntime(runtime)) return true
        val stagingRoot = stagingDir.parentFile ?: return false
        val siblings = stagingRoot.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("sherpa-runtime-") }
            .orEmpty()
        for (dir in siblings) {
            val lib = File(dir, "libsherpa-onnx-jni.so")
            if (preloadSherpaJni(lib)) {
                NativeDependencyManager.registerNativeLibraryDir(dir)
                runtime.markMapped(dir.name)
                return true
            }
        }
        return false
    }

    private fun blockFile(runtime: LocalAsrRuntime, blockId: String, name: String): File =
        File(runtime.installedBlockDir(blockId), name)

    fun createTagarela(runtime: LocalAsrRuntime, threads: Int): TagarelaEngine =
        TagarelaEngine(
            backendFactory = {
                check(ensureSherpaRuntime(runtime)) { "JNI Sherpa indisponível para ${abi()}" }
                TagarelaEngine.sherpaBackend(
                    encoder = blockFile(runtime, "tagarela", "encoder.int8.onnx"),
                    decoder = blockFile(runtime, "tagarela", "decoder.int8.onnx"),
                    joiner = blockFile(runtime, "tagarela", "joiner.int8.onnx"),
                    tokens = blockFile(runtime, "tagarela", "tokens.txt"),
                    threads = threads.coerceIn(1, 64)
                )
            },
            threads = threads.coerceIn(1, 64)
        )

    fun createParakeetPtBr30s(
        context: Context,
        runtime: LocalAsrRuntime,
        threads: Int,
        graph: Map<String, File>? = null
    ): ParakeetOnnxTdtEngine {
        // ORT antes da primeira classe ai.onnxruntime; o pacote nativo nao muda.
        NativeDependencyManager.loadOrtRuntime(context).getOrThrow()
        val dir = graph?.get("parakeet-ptbr-30s")
            ?: runtime.installedBlockDir("parakeet-ptbr-30s")
        val effectiveThreads = threads.coerceIn(
            LocalAsrSettings.MIN_THREADS, LocalAsrSettings.MAX_THREADS
        )
        return ParakeetOnnxTdtEngine(
            backendFactory = {
                ParakeetOnnxTdtEngine.ortBackend(
                    nemo = File(dir, "nemo128.onnx"),
                    encoder = File(dir, "encoder-model.int8.onnx"),
                    decoderJoint = File(dir, "decoder_joint-model.int8.onnx"),
                    vocab = File(dir, "vocab.txt"),
                    threads = effectiveThreads
                )
            },
            threads = effectiveThreads
        )
    }

    fun createNemotron(
        runtime: LocalAsrRuntime,
        modelId: String,
        chunkMs: Int,
        threads: Int,
        onPreview: (stable: String, tail: String) -> Unit = { _, _ -> }
    ): NemotronEngine {
        refusalFor(modelId)?.let { error(it) }
        val encoderBlock = when (modelId) {
            LocalAsrCatalog.N320_ID -> "nemotron-320ms"
            LocalAsrCatalog.N560_ID -> "nemotron-560ms"
            else -> "nemotron-1120ms"
        }
        val effectiveThreads = threads.coerceIn(
            LocalAsrSettings.MIN_THREADS, LocalAsrSettings.MAX_THREADS
        )
        return NemotronEngine(
            backendFactory = {
                check(ensureSherpaRuntime(runtime)) { "JNI Sherpa indisponível para ${abi()}" }
                NemotronEngine.sherpaBackend(
                    encoder = blockFile(runtime, encoderBlock, "encoder.int8.onnx"),
                    decoder = blockFile(runtime, "nemotron-common", "decoder.int8.onnx"),
                    joiner = blockFile(runtime, "nemotron-common", "joiner.int8.onnx"),
                    tokens = blockFile(runtime, "nemotron-common", "tokens.txt"),
                    threads = effectiveThreads
                )
            },
            chunkMs = chunkMs,
            threads = effectiveThreads,
            onPreview = onPreview
        )
    }

    fun createQualcomm(
        context: Context,
        runtime: LocalAsrRuntime,
        backend: String,
        threads: Int,
        htpProfileFile: File? = null,
        cores: Int = LocalAsrSettings.cores(),
        graph: Map<String, File>? = null
    ): QualcommParakeetEngine {
        require(backend == "cpu" || backend == "npu")
        // Em processo frio o JNI depende de libonnxruntime.so já mapeada no namespace do app.
        NativeDependencyManager.loadOrtRuntime(context).getOrThrow()
        fun block(id: String) = graph?.getValue(id) ?: runtime.installedBlockDir(id)
        val commonDir = block("qualcomm-common")
        val encoderFile = File(block("qualcomm-$backend"), if (backend == "npu") "encoder_ctx.onnx" else "encoder.onnx")
        val qairtLibDir = File(QairtDependencyManager.packageDir(context), "lib")
        val htpOptions = if (backend == "npu") {
            buildMap {
                put("backend_path", File(qairtLibDir, "libQnnHtp.so").absolutePath)
                put("htp_arch", "81")
                put("vtcm_mb", "8")
                put("offload_graph_io_quantization", "0")
                if (htpProfileFile != null) {
                    put("profiling_level", "basic")
                    put("profiling_file_path", htpProfileFile.absolutePath)
                }
            }
        } else {
            emptyMap()
        }
        return QualcommParakeetEngine(
            commonDir = commonDir,
            encoderModelFile = encoderFile,
            backend = backend,
            threads = LocalAsrSettings.effectiveThreads(
                if (backend == "npu") LocalAsrCatalog.QUALCOMM_NPU_ID
                else LocalAsrCatalog.QUALCOMM_CPU_ID,
                backend, threads, cores
            ),
            htpOptions = htpOptions,
            prepareAdspPath = {
                val adsp = qairtLibDir.absolutePath +
                    ";/vendor/lib64;/vendor/lib64/updatable;/system/lib64"
                runCatching { Os.setenv("ADSP_LIBRARY_PATH", adsp, true) }
            }
        )
    }

    /** O instalador fornece arquivos por ID; os motores recebem diretórios por bloco. */
    internal fun validationBlocks(files: Map<String, File>): Map<String, File> = buildMap {
        for (file in files.values) {
            require(file.isFile)
            val dir = requireNotNull(file.parentFile)
            require(put(dir.name, dir)?.let { it == dir } != false) { "Bloco de validação ambíguo" }
        }
    }

    /** Smoke do pacote inteiro. A visão recebida não permite substituir um encoder por outro. */
    fun packageValidator(context: Context, runtime: LocalAsrRuntime): (String, Map<String, File>) -> Boolean =
        { id, files ->
            val graph = validationBlocks(files)
            if (id == "qualcomm-cpu" || id == "qualcomm-npu") {
                val engine = createQualcomm(context, runtime, id.removePrefix("qualcomm-"), 2, graph = graph)
                val wav = File.createTempFile("asr-smoke-", ".wav", context.cacheDir)
                try {
                    LocalAsrPcm.writeWav16Mono(wav, ShortArray(16000))
                    var windows = 0
                    val result = engine.transcribe(wav, { false }) { windows++ }
                    windows > 0 && result.status in setOf(TranscriptionOutcome.Status.SUCCESS, TranscriptionOutcome.Status.NO_SPEECH)
                } finally {
                    try { engine.close() } finally { wav.delete() }
                }
            } else if (id == "parakeet-ptbr-30s") {
                val engine = createParakeetPtBr30s(context, runtime, 2, graph = graph)
                val wav = File.createTempFile("asr-smoke-", ".wav", context.cacheDir)
                try {
                    LocalAsrPcm.writeWav16Mono(wav, ShortArray(16000))
                    val result = engine.transcribe(wav, { false }) { }
                    result.status in setOf(
                        TranscriptionOutcome.Status.SUCCESS,
                        TranscriptionOutcome.Status.NO_SPEECH
                    )
                } finally {
                    try { engine.close() } finally { wav.delete() }
                }
            } else {
                val runtimeId = "sherpa-runtime-${abi()}"
                val dir = graph.getValue(runtimeId)
                check(preloadSherpaJni(File(dir, "libsherpa-onnx-jni.so")))
                NativeDependencyManager.registerNativeLibraryDir(dir)
                runtime.markMapped(runtimeId)
                val encoder = File(graph.getValue(id), "encoder.int8.onnx")
                val common = graph.getValue(if (id == "tagarela") id else "nemotron-common")
                val decoder = File(common, "decoder.int8.onnx")
                val joiner = File(common, "joiner.int8.onnx")
                val tokens = File(common, "tokens.txt")
                if (id == "tagarela") {
                    val backend = TagarelaEngine.sherpaBackend(encoder, decoder, joiner, tokens, 2)
                    try { backend.decode(FloatArray(16000)) } finally { backend.close() }
                } else {
                    require(id in setOf("nemotron-320ms", "nemotron-560ms", "nemotron-1120ms"))
                    val backend = NemotronEngine.sherpaBackend(encoder, decoder, joiner, tokens, 2)
                    try {
                        backend.accept(FloatArray(32000))
                        backend.drainPartial()
                        backend.finishNative()
                    } finally { backend.closeAll() }
                }
                true
            }
        }

    /** Prova de abertura real do bloco em staging (antes da promocao, §4.4). */
    fun blockValidator(
        context: Context,
        runtime: LocalAsrRuntime
    ): (blockId: String, stagingDir: File) -> Boolean = { blockId, stagingDir ->
        runCatching {
            when {
                blockId.startsWith("sherpa-runtime-") -> {
                    val lib = File(stagingDir, "libsherpa-onnx-jni.so")
                    if (!lib.isFile) return@runCatching false
                    try {
                        System.load(lib.absolutePath)
                    } catch (error: UnsatisfiedLinkError) {
                        if (!error.message.orEmpty().contains("already loaded", ignoreCase = true)) {
                            throw error
                        }
                    }
                    true
                }
                blockId == "tagarela" -> {
                    if (!ensureSherpaRuntimeForValidation(runtime, stagingDir)) {
                        return@runCatching false
                    }
                    val files = resolveSherpaFilesForValidation(runtime, stagingDir, blockId)
                        ?: return@runCatching false
                    // TAGARELA e OFFLINE: recognizer offline, decode direto.
                    val backend = TagarelaEngine.sherpaBackend(
                        files[0], files[1], files[2], files[3], 2
                    )
                    try {
                        backend.decode(FloatArray(4000))
                        true
                    } finally {
                        backend.close()
                    }
                }
                blockId.startsWith("nemotron-") -> {
                    if (!ensureSherpaRuntimeForValidation(runtime, stagingDir)) {
                        return@runCatching false
                    }
                    val files = resolveSherpaFilesForValidation(runtime, stagingDir, blockId)
                        ?: return@runCatching false
                    // Nemotron e ONLINE: recognizer streaming (nemo_transducer),
                    // nunca o offline — accept + dreno + finish nativo.
                    val backend = NemotronEngine.sherpaBackend(
                        files[0], files[1], files[2], files[3], 2
                    )
                    try {
                        backend.accept(FloatArray(4000))
                        backend.drainPartial()
                        backend.finishNative()
                        true
                    } finally {
                        backend.closeAll()
                    }
                }
                blockId == "parakeet-ptbr-30s" -> {
                    val engine = createParakeetPtBr30s(
                        context, runtime, 2,
                        graph = mapOf("parakeet-ptbr-30s" to stagingDir)
                    )
                    val wav = File.createTempFile("asr-block-", ".wav", context.cacheDir)
                    try {
                        LocalAsrPcm.writeWav16Mono(wav, ShortArray(16000))
                        val result = engine.transcribe(wav, { false }) { }
                        result.status in setOf(
                            TranscriptionOutcome.Status.SUCCESS,
                            TranscriptionOutcome.Status.NO_SPEECH
                        )
                    } finally {
                        try { engine.close() } finally { wav.delete() }
                    }
                }
                blockId == "qualcomm-common" -> {
                    val env = OrtEnvironment.getEnvironment()
                    listOf("decoder.onnx", "joint.onnx").forEach { name ->
                        val options = OrtSession.SessionOptions()
                        try {
                            options.addCPU(true)
                            env.createSession(File(stagingDir, name).absolutePath, options).use { }
                        } finally {
                            options.close()
                        }
                    }
                    true
                }
                blockId == "qualcomm-cpu" -> {
                    val env = OrtEnvironment.getEnvironment()
                    val options = OrtSession.SessionOptions()
                    try {
                        options.addCPU(true)
                        env.createSession(
                            File(stagingDir, "encoder.onnx").absolutePath, options
                        ).use { }
                    } finally {
                        options.close()
                    }
                    true
                }
                blockId == "qualcomm-npu" -> {
                    val engineOptions = buildMap {
                        val qairtLibDir = File(QairtDependencyManager.packageDir(context), "lib")
                        put("backend_path", File(qairtLibDir, "libQnnHtp.so").absolutePath)
                        put("htp_arch", "81")
                        put("vtcm_mb", "8")
                        put("offload_graph_io_quantization", "0")
                    }
                    val env = OrtEnvironment.getEnvironment()
                    val options = OrtSession.SessionOptions()
                    try {
                        options.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                        options.addQnn(engineOptions)
                        env.createSession(
                            File(stagingDir, "encoder_ctx.onnx").absolutePath, options
                        ).use { }
                    } finally {
                        options.close()
                    }
                    true
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    /** IDs locais cujo bloco(s) estao instalados (checagem rapida via marcador para UI). */
    fun installedModelIdsQuick(
        @Suppress("UNUSED_PARAMETER") runtime: LocalAsrRuntime,
        installer: LocalAsrInstaller,
        manifest: LocalAsrManifest.Manifest,
        /** INT-3 §3.5 — modelos Whisper com ao menos uma rota pronta no aparelho. */
        whisperReadyModels: Set<WhisperLocalModel> = emptySet(),
        includeWhisper: Boolean = LocalAsrCatalog.WHISPER_PRODUCT_ENABLED,
    ): Set<String> {
        val result = mutableSetOf<String>()
        if (installer.packageInstalledQuick("qualcomm-cpu", manifest)) {
            result += LocalAsrCatalog.QUALCOMM_CPU_ID
        }
        if (installer.packageInstalledQuick("qualcomm-npu", manifest)) {
            result += LocalAsrCatalog.QUALCOMM_NPU_ID
        }
        if (installer.packageInstalledQuick("tagarela", manifest)) {
            result += LocalAsrCatalog.TAGARELA_ID
        }
        if (installer.packageInstalledQuick("parakeet-ptbr-30s", manifest)) {
            result += LocalAsrCatalog.PARAKEET_PTBR_30S_ID
        }
        if (installer.packageInstalledQuick("nemotron-320ms", manifest)) result += LocalAsrCatalog.N320_ID
        if (installer.packageInstalledQuick("nemotron-560ms", manifest)) result += LocalAsrCatalog.N560_ID
        if (installer.packageInstalledQuick("nemotron-1120ms", manifest)) result += LocalAsrCatalog.N1120_ID
        if (includeWhisper) {
            for (model in whisperReadyModels) {
                result += model.offlineId
                result += model.streamId
            }
        }
        return result
    }

    /** IDs locais cujo bloco(s) estao instalados e validos (disponibilidade §2.4). */
    fun installedModelIds(
        runtime: LocalAsrRuntime,
        installer: LocalAsrInstaller,
        manifest: LocalAsrManifest.Manifest
    ): Set<String> {
        val result = mutableSetOf<String>()
        if (installer.packageInstalled("qualcomm-cpu", manifest)) {
            result += LocalAsrCatalog.QUALCOMM_CPU_ID
        }
        if (installer.packageInstalled("qualcomm-npu", manifest)) {
            result += LocalAsrCatalog.QUALCOMM_NPU_ID
        }
        if (installer.packageInstalled("tagarela", manifest)) {
            result += LocalAsrCatalog.TAGARELA_ID
        }
        if (installer.packageInstalled("parakeet-ptbr-30s", manifest)) {
            result += LocalAsrCatalog.PARAKEET_PTBR_30S_ID
        }
        if (installer.packageInstalled("nemotron-320ms", manifest)) result += LocalAsrCatalog.N320_ID
        if (installer.packageInstalled("nemotron-560ms", manifest)) result += LocalAsrCatalog.N560_ID
        if (installer.packageInstalled("nemotron-1120ms", manifest)) result += LocalAsrCatalog.N1120_ID
        return result
    }
}
