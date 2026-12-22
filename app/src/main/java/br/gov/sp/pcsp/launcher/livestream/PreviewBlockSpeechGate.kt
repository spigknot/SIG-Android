package br.gov.sp.pcsp.launcher.livestream

import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * ASW7E §2.1 — porta de fala **por bloco já fechado** do Streaming emulado.
 *
 * O segmentador decide a pausa só por energia; cada bloco fechado passa por
 * esta porta, que usa o mesmo caminho nativo do app
 * (`WhisperNative.filterVad`, o mesmo de `LocalVad`), modo [MODE_SILERO_CPU] = 1,
 * nível [LEVEL_DEFAULT] = 1: `Silero VAD (CPU)` com `threshold=0,50`,
 * `min_speech=200 ms`, `min_silence=350 ms`, `speech_pad=120 ms`,
 * `samples_overlap=0` no `whisper.cpp` ([PreviewBlockFilterVadGate] chama
 * `filterVad` com esses parâmetros).
 *
 * Contrato da resposta:
 * - `OK|...|N|...` com `N > 0` ⇒ [PreviewBlockGateOutcome.Speech];
 * - `OK|...|0|...` ⇒ [PreviewBlockGateOutcome.NoSpeech] (defensivo);
 * - `ERRO|Silero VAD não encontrou fala` ⇒ [PreviewBlockGateOutcome.NoSpeech]
 *   (o nativo devolve ERRO quando o filtro fica vazio; não é falha);
 * - qualquer outro `ERRO|`, exceção (`UnsatisfiedLinkError` inclusive),
 *   resposta vazia/malformada ou modelo ausente ⇒ [PreviewBlockGateOutcome.Failure]:
 *   **o trecho conta como fala e é decodificado**, com a falha e o trecho
 *   registrados no recibo.
 *
 * [PreviewBlockFilterVadGate] é JVM-testável (escrita de WAV + chamada nativa
 * injetadas); sem Android e sem I/O implícito. Os WAVs temporários são
 * apagados sempre, inclusive em erro e cancelamento.
 */
sealed class PreviewBlockGateOutcome {
    data object Speech : PreviewBlockGateOutcome()
    data object NoSpeech : PreviewBlockGateOutcome()
    data class Failure(val reason: String) : PreviewBlockGateOutcome()
}

/** Resultado da porta: decisão + tempo gasto (entra na telemetria/custo do bloco). */
data class PreviewBlockGateEvaluation(
    val outcome: PreviewBlockGateOutcome,
    val elapsedS: Double,
)

/** Porta de fala do bloco já fechado; PCM16LE mono 16 kHz do bloco inteiro. */
fun interface PreviewBlockSpeechGate {
    fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation
}

/** ASW7E §2.1 — leitura da resposta textual de `WhisperNative.filterVad`. */
object PreviewBlockFilterVadReply {
    const val NO_SPEECH_MESSAGE: String = "Silero VAD não encontrou fala"

    fun parse(reply: String): PreviewBlockGateOutcome {
        val text = reply.trim()
        if (text.isEmpty()) return PreviewBlockGateOutcome.Failure("resposta vazia do filterVad")
        if (text.startsWith("OK|")) {
            val parts = text.split('|')
            if (parts.size < 4) return PreviewBlockGateOutcome.Failure("resposta OK malformada: $text")
            val segments = parts[3].toIntOrNull()
                ?: return PreviewBlockGateOutcome.Failure("contagem de segmentos inválida: $text")
            return if (segments > 0) PreviewBlockGateOutcome.Speech else PreviewBlockGateOutcome.NoSpeech
        }
        if (text.startsWith("ERRO|")) {
            val message = text.removePrefix("ERRO|").trim()
            if (message == NO_SPEECH_MESSAGE) return PreviewBlockGateOutcome.NoSpeech
            return PreviewBlockGateOutcome.Failure(message.ifBlank { "filterVad retornou ERRO vazio" })
        }
        return PreviewBlockGateOutcome.Failure("resposta desconhecida do filterVad: $text")
    }
}

/**
 * ASW7E §2.1 — porta do bloco pelo `filterVad` já publicado no pacote nativo
 * (modo 1 = Silero CPU, nível 1; `aggressiveness` do nativo). Grava o WAV do
 * bloco num arquivo temporário do cache, chama o nativo e apaga os temporários.
 * Falha de INFRAESTRUTURA é [PreviewBlockGateOutcome.Failure] — nunca silêncio.
 */
class PreviewBlockFilterVadGate(
    private val modelPath: () -> String?,
    private val filterVad: (inputWav: String, outputWav: String, modelPath: String, mode: Int, level: Int) -> String,
    private val tempDir: File,
    private val mode: Int = MODE_SILERO_CPU,
    private val level: Int = LEVEL_DEFAULT,
) : PreviewBlockSpeechGate {

    override fun evaluate(pcm16le: ByteArray, wsSample: Long, weSample: Long): PreviewBlockGateEvaluation {
        val t0 = System.nanoTime()
        fun elapsed(): Double = (System.nanoTime() - t0) / 1_000_000_000.0
        val model = modelPath()?.takeIf { it.isNotBlank() }
            ?: return PreviewBlockGateEvaluation(PreviewBlockGateOutcome.Failure("modelo Silero ausente"), elapsed())
        val token = seq.incrementAndGet()
        val input = File(tempDir, "asw7e-gate-$wsSample-$weSample-$token.wav")
        val output = File(tempDir, "asw7e-gate-$wsSample-$weSample-$token.out.wav")
        return try {
            writePcm16Wav(input, pcm16le)
            val reply = filterVad(input.absolutePath, output.absolutePath, model, mode, level)
            PreviewBlockGateEvaluation(PreviewBlockFilterVadReply.parse(reply), elapsed())
        } catch (t: Throwable) {
            PreviewBlockGateEvaluation(
                PreviewBlockGateOutcome.Failure("filterVad: ${t.javaClass.simpleName}: ${t.message ?: ""}".trim()),
                elapsed(),
            )
        } finally {
            runCatching { input.delete() }
            runCatching { output.delete() }
        }
    }

    companion object {
        /** `LocalVad.Mode.SILERO_CPU.nativeMode` — modo 1 (CPU; GPU é o modo 2 e não é usado). */
        const val MODE_SILERO_CPU: Int = 1
        /** Nível 1 do `filterVad`/`LocalVad` (`threshold 0,50`, speech 200 ms, silence 350 ms, pad 120 ms). */
        const val LEVEL_DEFAULT: Int = 1
        private val seq = AtomicLong(0L)

        /** WAV mono 16 kHz PCM16LE (cabeçalho de 44 bytes) do bloco. */
        fun writePcm16Wav(file: File, pcm16le: ByteArray) {
            val dataBytes = pcm16le.size
            val header = ByteArray(44)
            fun putAscii(off: Int, s: String) { for (i in s.indices) header[off + i] = s[i].code.toByte() }
            fun putIntLe(off: Int, v: Int) {
                header[off] = (v and 0xFF).toByte()
                header[off + 1] = ((v shr 8) and 0xFF).toByte()
                header[off + 2] = ((v shr 16) and 0xFF).toByte()
                header[off + 3] = ((v shr 24) and 0xFF).toByte()
            }
            putAscii(0, "RIFF")
            putIntLe(4, 36 + dataBytes)
            putAscii(8, "WAVE")
            putAscii(12, "fmt ")
            putIntLe(16, 16)
            header[20] = 1 // PCM
            header[21] = 0
            header[22] = 1 // mono
            header[23] = 0
            putIntLe(24, 16_000)
            putIntLe(28, 32_000)
            header[32] = 2 // block align
            header[33] = 0
            header[34] = 16 // bits
            header[35] = 0
            putAscii(36, "data")
            putIntLe(40, dataBytes)
            FileOutputStream(file).use { out ->
                out.write(header)
                out.write(pcm16le)
            }
        }
    }
}
