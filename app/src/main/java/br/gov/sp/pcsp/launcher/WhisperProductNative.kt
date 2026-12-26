package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import java.io.File

/**
 * INT-2B §4 — porta única do `whisper.cpp` no produto.
 *
 * Ao vivo e arquivos usam a MESMA sessão nativa de processo
 * ([WhisperSessions.shared]); cada abertura reserva uma geração lógica e a
 * liberação usa o token do binding, então um release atrasado de A nunca
 * derruba B. [controller] é substituível só para testes; em produção é o
 * singleton.
 */
internal object WhisperProductNative {

    @Volatile
    var controller: WhisperSessionController = WhisperSessions.shared

    /** Restaura o singleton de produção (testes/lab). */
    fun reset() {
        controller = WhisperSessions.shared
    }

    sealed class Open {
        data class Ready(val generation: Long) : Open()
        data class Refused(val reason: String) : Open()
    }

    /**
     * Abre uma geração e carrega o ggml em CPU com os padrões da página
     * (`backendKind=0`, flash attention desligado). Abertura pode ser cancelada
     * antes/depois da espera pela carga; em falha, a geração é invalidada e o
     * release é enfileirado (o modelo não fica preso a uma sessão morta).
     */
    fun open(
        modelPath: String,
        cancel: () -> Boolean = { false },
        log: (String) -> Unit = {},
    ): Open {
        if (!File(modelPath).isFile) return Open.Refused("modelo ggml ausente: $modelPath")
        val c = controller
        val generation = c.beginSession()
        if (cancel()) {
            c.invalidateOwner(generation)
            c.releaseAndAwait(generation, 5_000L)
            return Open.Refused("abertura cancelada antes de carregar o modelo")
        }
        val loaded = c.loadModelDetailed(generation, modelPath, 0, false)
        if (!loaded.ok) {
            val reason = loaded.refusal.ifBlank {
                loaded.nativeError.ifBlank { "falha ao carregar o modelo ggml" }
            }
            c.invalidateOwner(generation)
            val released = c.releaseAndAwait(generation, 5_000L)
            if (!released) log("release da carga falhou em 5000ms (geracao $generation)")
            return Open.Refused(reason)
        }
        return Open.Ready(generation)
    }

    /**
     * Invalida a geração (callbacks tardios morrem) e espera a saída física do
     * modelo com teto. `false` = não confirmou a saída; o chamador registra e
     * não devolve a reserva como se o modelo tivesse saído.
     */
    fun release(generation: Long, timeoutMs: Long = 10_000L, log: (String) -> Unit = {}): Boolean {
        val c = controller
        c.invalidateOwner(generation)
        val ok = c.releaseAndAwait(generation, timeoutMs)
        if (!ok) log("release do modelo nao confirmou em ${timeoutMs}ms (geracao $generation)")
        return ok
    }

    fun cancel(generation: Long) {
        controller.cancel(generation)
    }

    fun transcribe(
        generation: Long,
        wavPath: String,
        language: String,
        beamSize: Int,
        bestOf: Int,
        wordTimestamps: Boolean,
        vadFilter: Boolean,
        vadModelPath: String,
        callback: WhisperNative.Callback,
        audioCtxWindowSamples: Long = 0L,
    ): Pair<String, String> = controller.transcribeAndStatus(
        generation, wavPath, language, beamSize, bestOf, wordTimestamps,
        vadFilter, vadModelPath, callback, audioCtxWindowSamples,
    )
}

/**
 * Decoder `whisper.cpp` do produto para o controlador ao vivo. Cada janela/bloco
 * vira um WAV temporário no cache do app; o arquivo é apagado em qualquer saída.
 * A sessão nativa é a geração aberta por [WhisperProductNative.open].
 */
internal class WhisperCppLiveDecoder(
    private val generation: Long,
    private val language: String,
    private val beamSize: Int,
    private val bestOf: Int,
    private val workDir: File,
    private val controller: WhisperSessionController = WhisperProductNative.controller,
    /** INT-6A §4.3 — threads do seletor (0 = não sobrepor a política nativa). */
    private val threads: Int = 0,
) : WhisperLiveDecoder {

    override val windowRoute: String = "cpp"
    override val blockRoute: String = "cpp/arquivo"

    override fun decodeWindow(
        pcm: ByteArray,
        wsSample: Long,
        weSample: Long,
        cancel: () -> Boolean,
    ): LiveChunkResult = decode(pcm, cancel, blocos = false)

    override fun decodeBlock(
        pcm: ByteArray,
        blockIndex: Int,
        cancel: () -> Boolean,
    ): PreviewBlockDecode {
        val t0 = System.nanoTime() / 1_000_000L
        val r = decode(pcm, cancel, blocos = true)
        val s = (System.nanoTime() / 1_000_000L - t0) / 1000.0
        return when (r) {
            is LiveChunkResult.Success -> if (r.text.isBlank()) {
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, decodeS = s, route = blockRoute)
            } else {
                PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, r.text.trim(), decodeS = s, route = blockRoute)
            }
            is LiveChunkResult.NoSpeech ->
                PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, decodeS = s, route = blockRoute)
            is LiveChunkResult.Cancelled ->
                PreviewBlockDecode(PreviewBlockDecodeKind.CANCELLED, error = r.reason, decodeS = s, route = blockRoute)
            is LiveChunkResult.Failed ->
                PreviewBlockDecode(PreviewBlockDecodeKind.FAILED, error = r.reason, decodeS = s, route = blockRoute)
        }
    }

    private fun decode(
        pcm: ByteArray,
        cancel: () -> Boolean,
        blocos: Boolean,
    ): LiveChunkResult {
        if (pcm.isEmpty() || pcm.size % 2 != 0) {
            return LiveChunkResult.Failed("PCM16 vazio ou com numero impar de bytes")
        }
        if (cancel()) return LiveChunkResult.Cancelled("cpp cancelado antes do decode")
        val wav = File(workDir, "produto-cpp-${generation}-${System.nanoTime()}.wav")
        val segments = ArrayList<LiveSegmentTime>()
        // INT-6A §4.3 — o controller só aplica o pedido de threads quando
        // `threadsForJob` está armado. Sem isto o whisper.cpp ao vivo usava a
        // política nativa e ignorava o valor aplicado no seletor.
        val threadsAnteriores = controller.threadsForJob
        if (threads > 0) controller.threadsForJob = { threads }
        return try {
            WhisperPcm16Wav.write(wav, pcm)
            val cb = object : WhisperNative.Callback {
                override fun onSegment(text: String, startMs: Long, endMs: Long) {
                    // INT-4B §2.1 — anotação de som do whisper.cpp nunca entra
                    // no texto (nem na prévia); bloco só com anotação é sem fala.
                    val t = WhisperCppAnnotations.strip(text).trim()
                    if (!blocos && t.isNotEmpty() && startMs >= 0 && endMs >= startMs) {
                        segments += LiveSegmentTime(t, startMs, endMs)
                    }
                }
                override fun onProgress(progress: Int) {}
                override fun onNativeLog(line: String) {}
            }
            val (raw, status) = controller.transcribeAndStatus(
                generation, wav.absolutePath, language, beamSize, bestOf,
                wordTimestamps = false,
                vadFilter = false,
                vadModelPath = "",
                callback = cb,
                // INT-3 §2.1 — TODA janela que pode virar texto final usa o
                // contexto completo (audio_ctx default = 1.500 posições). O
                // contexto reduzido (win=window) só vale em prévia descartável
                // (`WhisperActivity.transcribeLivePreviewCpp`): aqui a janela
                // vira texto final e o modelo entrava em laço de até 54 s.
                audioCtxWindowSamples = 0L,
            )
            if (cancel()) return LiveChunkResult.Cancelled("cpp cancelado depois do decode")
            when (val parsed = WhisperResultParser.parse(raw, status)) {
                is WhisperTranscriptResult.Success -> {
                    val limpo = WhisperCppAnnotations.strip(parsed.text).trim()
                    if (limpo.isEmpty()) LiveChunkResult.NoSpeech("texto vazio ou só anotação de som")
                    else LiveChunkResult.Success(limpo, segments)
                }
                WhisperTranscriptResult.NoSpeech -> LiveChunkResult.NoSpeech("no_speech do modelo")
                is WhisperTranscriptResult.Cancelled -> LiveChunkResult.Cancelled(parsed.message)
                is WhisperTranscriptResult.Error -> LiveChunkResult.Failed(parsed.message)
            }
        } catch (t: Throwable) {
            LiveChunkResult.Failed("${t.javaClass.simpleName}: ${t.message}")
        } finally {
            controller.threadsForJob = threadsAnteriores
            runCatching { wav.delete() }
        }
    }
}
