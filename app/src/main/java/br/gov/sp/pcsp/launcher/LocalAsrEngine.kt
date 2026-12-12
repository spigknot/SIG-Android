package br.gov.sp.pcsp.launcher

import java.io.File

/** Resultado tipado de uma transcricao local. Texto de erro nunca e transcricao. */
data class TranscriptionOutcome(
    val status: Status,
    val text: String = "",
    val phase: String = "",
    val message: String = ""
) {
    enum class Status { SUCCESS, NO_SPEECH, CANCELLED, FAILURE }

    companion object {
        fun success(text: String) = TranscriptionOutcome(Status.SUCCESS, text.trim())
        fun noSpeech() = TranscriptionOutcome(Status.NO_SPEECH)
        fun cancelled() = TranscriptionOutcome(Status.CANCELLED)
        fun failure(phase: String, message: String) =
            TranscriptionOutcome(Status.FAILURE, "", phase, message)
    }
}

/** Motor offline de arquivo/gravacao: uma chamada, um texto final nativo. */
interface OfflineEngine {
    /** Transcreve o WAV de [source]; `progress` recebe 0..total de blocos/janelas. */
    fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit
    ): TranscriptionOutcome

    /** Libera sessoes/recognizers; idempotente. */
    fun close()
}

/** Motor streaming ao vivo: amostras reais em sequencia, final nativo no stop. */
interface StreamingEngine {
    /** Aceita PCM16 16 kHz (a conversao /32768 e do motor). */
    fun accept(pcm: ShortArray)

    /** Encerra pelo caminho nativo e devolve o final uma unica vez. */
    fun finish(): TranscriptionOutcome

    /** Recria somente o stream/estabilizador, nunca o recognizer. */
    fun reset()

    /** Libera stream antes do recognizer; idempotente. */
    fun close()
}
