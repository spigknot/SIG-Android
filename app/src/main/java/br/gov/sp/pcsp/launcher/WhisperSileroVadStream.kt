package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewSileroVad
import android.util.Log

/**
 * ASW7D §2 — adaptador de produção do Silero VAD por janela de 32 ms usando o
 * caminho nativo já empacotado no `libsig_whisper.so`
 * (`whisper_vad_detect_speech_no_reset` + `whisper_vad_probs`).
 *
 * Cada janela de 512 amostras é enviada ao contexto persistente (o LSTM não é
 * reiniciado); a probabilidade devolvida é guardada por índice de janela e o
 * segmentador a consulta para o quadro de 20 ms que termina depois da janela.
 * O custo é o do Silero em CPU (declarado no relatório da ASW7D); não há
 * fallback silencioso: se o nativo/modelo falhar, o chamador decide o que fazer.
 */
class WhisperSileroVadStream private constructor(
    private val handle: Long,
) : PreviewSileroVad {

    private var carry: Int = -1
    private val partial = ShortArray(WINDOW_SAMPLES)
    private var partialLen = 0
    private var nextWindow: Long = 0L
    private val probs = ArrayList<Float>()
    private var closed = false

    override fun accept(pcm16le: ByteArray, offset: Int, length: Int) {
        if (closed) return
        require(offset >= 0 && length >= 0 && offset + length <= pcm16le.size) { "recorte inválido" }
        var i = offset
        val end = offset + length
        while (i < end) {
            var b = pcm16le[i++].toInt() and 0xFF
            if (carry >= 0) {
                b = carry or (b shl 8)
                carry = -1
                appendSample(b.toShort())
            } else if (i < end) {
                val hi = pcm16le[i++].toInt() and 0xFF
                appendSample((b or (hi shl 8)).toShort())
            } else {
                carry = b
            }
        }
    }

    private fun appendSample(sample: Short) {
        partial[partialLen++] = sample
        if (partialLen == WINDOW_SAMPLES) {
            val floats = FloatArray(WINDOW_SAMPLES) { partial[it] / 32768.0f }
            val p = runCatching { WhisperNative.vadStreamFeed(handle, floats) }.getOrNull()
            if (p != null && p.isNotEmpty()) {
                probs.add(p[0].coerceIn(0f, 1f))
            } else {
                probs.add(Float.NaN)
            }
            nextWindow++
            partialLen = 0
        }
    }

    override fun probability(windowIndex: Long): Float {
        if (windowIndex < 0L) return Float.NaN
        val idx = windowIndex.toInt()
        return if (idx < probs.size) probs[idx] else Float.NaN
    }

    override fun reset() {
        if (closed) return
        carry = -1
        partialLen = 0
        nextWindow = 0L
        probs.clear()
        runCatching { WhisperNative.vadStreamReset(handle) }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { WhisperNative.vadStreamClose(handle) }
    }

    companion object {
        const val WINDOW_SAMPLES: Int = 512

        /**
         * Abre o contexto Silero nativo. Devolve `null` (observável) se o modelo
         * não existe ou o contexto nativo falhar; o chamador registra o motivo.
         */
        fun open(modelPath: String, threads: Int = 4): WhisperSileroVadStream? {
            if (modelPath.isBlank()) return null
            val handle = runCatching { WhisperNative.vadStreamOpen(modelPath, threads) }.getOrDefault(0L)
            if (handle == 0L) {
                Log.e("SIGWhisper", "ASW7D: falha ao abrir Silero VAD em $modelPath")
                return null
            }
            return WhisperSileroVadStream(handle)
        }
    }
}
