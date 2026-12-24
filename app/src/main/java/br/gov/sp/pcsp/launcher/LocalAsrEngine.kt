package br.gov.sp.pcsp.launcher

import java.io.File

/** Resultado tipado de uma transcricao local. Texto de erro nunca e transcricao.
 *
 * INT-2A §2.9 — `partial` e `pendingConclusion` carregam o estado REAL do ao
 * vivo: um trecho parcial não pode chegar à tela como sucesso pleno, e T1 com
 * conclusão pendente precisa dizer isso (o texto completo chega no T2). Os
 * campos têm default, então os construtores antigos continuam válidos.
 */
data class TranscriptionOutcome(
    val status: Status,
    val text: String = "",
    val phase: String = "",
    val message: String = "",
    val partial: Boolean = false,
    val pendingConclusion: Boolean = false
) {
    enum class Status { SUCCESS, NO_SPEECH, CANCELLED, FAILURE }

    companion object {
        fun success(text: String, pendingConclusion: Boolean = false) =
            TranscriptionOutcome(Status.SUCCESS, text.trim(), pendingConclusion = pendingConclusion)
        fun partial(text: String, pendingConclusion: Boolean = false) =
            TranscriptionOutcome(Status.SUCCESS, text.trim(), partial = true, pendingConclusion = pendingConclusion)
        fun noSpeech(pendingConclusion: Boolean = false) =
            TranscriptionOutcome(Status.NO_SPEECH, pendingConclusion = pendingConclusion)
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

    /**
     * Como o `transcribe` de 3 args, avisando no instante em que a primeira
     * unidade decodificada produz texto não-vazio (1º texto/token real).
     * O aviso dispara no máximo uma vez por chamada e somente com texto real
     * já decodificado — progresso de bloco/janela não conta. Motores sem
     * suporte nunca avisam; o chamador usa então o fim da passada.
     */
    fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onFirstText: () -> Unit
    ): TranscriptionOutcome = transcribe(source, cancel, progress)

    /**
     * Variante com prévia incremental de texto durante a transcrição.
     * Motores que decodificam progressivamente (ex.: Qualcomm Parakeet por
     * janelas/tokens) emitem o texto acumulado em [onPartialText]; demais
     * motores ignoram o callback e seguem pelo caminho padrão.
     */
    fun transcribe(
        source: File,
        cancel: () -> Boolean,
        progress: (Int) -> Unit,
        onFirstText: () -> Unit,
        onPartialText: (String) -> Unit
    ): TranscriptionOutcome = transcribe(source, cancel, progress, onFirstText)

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
