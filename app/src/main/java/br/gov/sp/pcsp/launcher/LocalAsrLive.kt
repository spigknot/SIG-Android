package br.gov.sp.pcsp.launcher

import java.io.Closeable

/**
 * INT-2 §2.2 — estado terminal de um bloco na trilha final do Whisper.
 *
 * Espelha [br.gov.sp.pcsp.launcher.livestream.PreviewBlockState] no recorte
 * terminal: um bloco só é publicado como "final" quando está resolvido.
 */
enum class BlockTerminal { SUCCESS, NO_SPEECH, PARTIAL, FAILED, CANCELLED }

/**
 * INT-2 §2.2 / desenho §5.2 — atualizações monotônicas da sessão ao vivo,
 * independentes de tela e de motor.
 *
 * Ordem de entrega do Whisper (na MESMA thread): texto da tela, blocos finais
 * em ordem de áudio, T1 (uma vez, no Parar) e T2 (uma vez, com o texto final
 * completo). Se não há pendência de conclusão, T1 e T2 saem com o mesmo texto.
 */
interface PreviewSink {
    /** Prévia do bloco aberto (opcional; o Whisper usa [onDisplayText]). */
    fun onProvisionalPreview(previewId: Long, text: String, startMs: Long?, endMs: Long?) {}

    /** Texto da tela já composto por [PreviewModeDisplay]. */
    fun onDisplayText(display: PreviewModeDisplay.Composed, inConclusion: Boolean) {}

    /** Bloco final, com posição em amostras e estado terminal. */
    fun onFinalBlock(
        blockId: Long,
        text: String,
        startMs: Long,
        endMs: Long,
        terminal: BlockTerminal,
    )

    /** T1 (Parar): emitido uma única vez. [t1] é o resultado até aqui. */
    fun onConclusionPending(t1: TranscriptionOutcome) {}

    /** T2: emitido uma única vez com o texto final completo. */
    fun onConclusionFinished(outcome: TranscriptionOutcome, finalText: String, t2Ms: Long)

    /**
     * INT-2B §2.7 — falha imediata da rota (ex.: NPU) num trecho: o trecho sai
     * parcial com [reason] e a sessão segue na mesma rota. Método opcional;
     * quem não o implementa ignora o aviso. O aviso chega na thread da sessão.
     */
    fun onRouteFailure(route: String, reason: String) {}

    /**
     * Aviso da rota (diferente de falha): trecho refeito na CPU por limite do
     * modelo, com o intervalo e o motivo. Método opcional; quem não o
     * implementa ignora o aviso.
     */
    fun onRouteNotice(route: String, reason: String) {}
}

/**
 * INT-2 §2.2 — contrato de sessão ao vivo que a tela usa sem saber o motor.
 *
 * - [offer] entrega PCM16 16 kHz e devolve `true` só quando o áudio foi
 *   aceito (a sessão nunca segura o microfone);
 * - [setPaused] liga/desliga a pausa: áudio pausado não entra na sessão e os
 *   blocos seguem contíguos;
 * - [stop] devolve o T1 (uma vez) sem cancelar a conclusão em curso; o texto
 *   completo chega pelo T2. **Pode esperar**: não chame na thread da tela;
 * - [requestCancel] pede o cancelamento SEM bloquear (seguro na thread da
 *   tela) e [cancel] é a variante que espera o terminal;
 * - [setPreviewSink] liga o sink de atualizações; quem chega depois recebe o
 *   texto atual e os terminais já emitidos, uma vez cada;
 * - [close] libera motor, arquivos temporários e reserva; idempotente. **Também
 *   pode esperar**: não chame na thread da tela. Ao sair da tela, use
 *   [requestCancel]; a sessão libera tudo sozinha no fim do worker.
 */
interface LocalAsrLive : Closeable {
    fun offer(pcm: ShortArray): Boolean
    fun setPaused(paused: Boolean)
    fun stop(): TranscriptionOutcome
    fun cancel(): TranscriptionOutcome

    /** INT-2A §2.11 — pedido de cancelamento não bloqueante (thread da tela). */
    fun requestCancel()

    /**
     * INT-3 §3.3 — falha do produtor de entrada (microfone/replay). Nemotron e
     * Whisper compartilham a mesma interface; o motor decide o terminal.
     */
    fun producerFailed(error: Exception) {}

    /** INT-3 §3.3 — o produtor terminou de oferecer amostras (não fecha o motor). */
    fun producerClose() {}

    fun setPreviewSink(sink: PreviewSink?)
    override fun close()
}

/**
 * INT-3A §3.2 — "Refazer na CPU" no microfone vermelho: a gravação é
 * preservada; o texto anterior só sai da tela quando o novo resultado da CPU
 * estiver pronto e COMPLETO. Parcial, cancelamento, falha ou vazio mantêm o
 * texto anterior e explicam o motivo no status.
 */
object WhisperRedCpuRetry {
    data class Decision(
        val replaceText: Boolean,
        val newText: String?,
        val status: String,
    )

    fun decide(
        previousText: String,
        outcome: TranscriptionOutcome,
        ofereceRefinar: Boolean = false,
    ): Decision {
        val previous = previousText.trim()
        val keeps = if (previous.isBlank()) "Nenhum texto anterior." else "Texto anterior preservado."
        return when (outcome.status) {
            TranscriptionOutcome.Status.SUCCESS -> {
                val text = outcome.text.trim()
                when {
                    outcome.partial -> {
                        val frase = WhisperPartialText.paraOutcome(outcome, ofereceRefinar)
                        Decision(false, null, "Refeito na CPU saiu parcial. $frase $keeps")
                    }
                    text.isEmpty() ->
                        Decision(false, null, "Refazer na CPU não reconheceu fala. $keeps")
                    else -> Decision(true, text, "Refeito na CPU.")
                }
            }
            TranscriptionOutcome.Status.NO_SPEECH ->
                Decision(false, null, "Refazer na CPU não reconheceu fala. $keeps")
            TranscriptionOutcome.Status.CANCELLED ->
                Decision(false, null, "Refazer na CPU cancelado. $keeps")
            TranscriptionOutcome.Status.FAILURE -> {
                val motivo = outcome.message.trim().ifBlank { outcome.phase.trim().ifBlank { "falha desconhecida" } }
                Decision(false, null, "Falha ao refazer na CPU: $motivo. $keeps")
            }
        }
    }
}

/**
 * INT-3A §3.4/§3.8 — título do aviso de falha do Whisper local conforme a
 * origem (nunca "Whisper local indisponível" para falha durante a fala) e o
 * marcador de parcial que mantém o texto já transcrito na tela.
 */
object WhisperFailurePolicy {
    const val TITLE_OPEN: String = "Whisper local indisponível"
    const val TITLE_SPEECH: String = "Falha na transcrição local"
    const val TITLE_NPU: String = "Falha na rota NPU"

    fun title(phase: String): String = when (phase.trim()) {
        "npu" -> TITLE_NPU
        "load", "abertura", "abrir" -> TITLE_OPEN
        else -> TITLE_SPEECH
    }

    fun partialReason(phase: String, message: String): String {
        return message.trim().ifBlank {
            phase.trim().ifBlank { "falha desconhecida" }
        }
    }

    fun partialStatus(
        phase: String,
        message: String,
        ofereceRefinar: Boolean = false,
    ): String = WhisperPartialText.falhaDoMotor(phase, message, ofereceRefinar)
}

/**
 * INT-4 §2.6 — indicador único da tela do microfone vermelho no Whisper; fica
 * perto do texto (o mesmo campo `live_ai_progress` onde o streaming dizia
 * "Transcrevendo"). A conclusão (T2) mostra "Em conclusão…" e o estado terminal
 * muda depois de concluir, cancelar ou refazer na CPU. Seam puro, sem Android.
 */
enum class WhisperLiveIndicatorState {
    RUNNING,
    CONCLUSION,
    RETRYING,
    DONE,
    CANCELLED,
    FAILED,
}

object WhisperLiveIndicator {
    fun text(state: WhisperLiveIndicatorState): String = when (state) {
        WhisperLiveIndicatorState.RUNNING -> "Transcrevendo"
        WhisperLiveIndicatorState.CONCLUSION -> "Em conclusão…"
        WhisperLiveIndicatorState.RETRYING -> "Refazendo na CPU…"
        WhisperLiveIndicatorState.DONE -> "Concluído"
        WhisperLiveIndicatorState.CANCELLED -> "Cancelado"
        WhisperLiveIndicatorState.FAILED -> "Falhou"
    }

    /** Estado terminal do desfecho (T2 ou refazer na CPU). */
    fun fromOutcome(outcome: TranscriptionOutcome): WhisperLiveIndicatorState =
        when (outcome.status) {
            TranscriptionOutcome.Status.SUCCESS,
            TranscriptionOutcome.Status.NO_SPEECH -> WhisperLiveIndicatorState.DONE
            TranscriptionOutcome.Status.CANCELLED -> WhisperLiveIndicatorState.CANCELLED
            TranscriptionOutcome.Status.FAILURE -> WhisperLiveIndicatorState.FAILED
        }
}

/**
 * INT-4A §2.1 — **dono do indicador do Whisper**.
 *
 * O indicador perto do texto (`Transcrevendo`/`Em conclusão…`/`Concluído`)
 * pertence só à sessão do Whisper no microfone vermelho. Qualquer outra tarefa
 * (microfone branco, arquivo/lote, Histórico, Oitiva, Partes, outra transcrição
 * ao vivo) o limpa ao começar; o render só o mostra enquanto o dono for o
 * Whisper. Sem Android e sem estado global: o chamador guarda a posse.
 */
object WhisperIndicatorOwnership {
    /** Estado depois que outra tarefa começa: o indicador do Whisper é limpo. */
    @Suppress("UNUSED_PARAMETER")
    fun afterOtherTaskStarts(current: WhisperLiveIndicatorState?): WhisperLiveIndicatorState? = null

    /** O indicador só aparece quando a tarefa dona é a sessão do Whisper. */
    fun visible(state: WhisperLiveIndicatorState?, ownedByWhisper: Boolean): WhisperLiveIndicatorState? =
        if (ownedByWhisper) state else null
}

/**
 * INT-3A §3.3 — decisão pura do texto no microfone vermelho.
 *
 * O retorno do Parar (T1) NUNCA carrega texto gravável: no streaming direto o
 * T1 pode ser apenas a marca `[PARCIAL …]` e o texto em conclusão. O T2 é a
 * ÚNICA fonte do texto final; parcial continua marcado como parcial.
 */
object WhisperRedLivePolicy {
    data class Pending(val statusText: String = "Em conclusão…")

    data class Saved(
        val text: String,
        val partial: Boolean,
        val warning: String,
    )

    /** O que fazer com o retorno do Parar: só sinalizar conclusão. */
    @Suppress("UNUSED_PARAMETER")
    fun fromStop(outcome: TranscriptionOutcome): Pending = Pending()

    /** Texto final só no T2; `null` para cancelamento/falha (sem gravação). */
    fun fromFinal(
        outcome: TranscriptionOutcome,
        finalText: String,
        ofereceRefinar: Boolean = false,
    ): Saved? = when (outcome.status) {
        TranscriptionOutcome.Status.CANCELLED, TranscriptionOutcome.Status.FAILURE -> null
        else -> {
            val text = finalText.trim().ifEmpty { outcome.text.trim() }
            val warning = if (outcome.partial) {
                WhisperPartialText.paraOutcome(outcome, ofereceRefinar)
            } else ""
            Saved(text = text, partial = outcome.partial, warning = warning)
        }
    }
}

/**
 * INT-9 §2 — estado da tarefa de transcrição da tela (IDLE/RUNNING/DONE/ERROR).
 * Era privado da Activity; mora aqui para a regra de falha ser testável sem
 * Android. O render transforma ERROR em "ERRO Transcrevendo" na linha do
 * indicador, como nos outros caminhos de falha da tela.
 */
enum class AssistantTaskState {
    IDLE,
    RUNNING,
    DONE,
    ERROR
}

/**
 * INT-9 §2 — linha visível do indicador de tarefa (a mesma para todos os
 * caminhos de falha). ERROR nunca aparece como "Transcrevendo" sozinho.
 */
object AssistantTaskProgress {
    fun line(label: String, state: AssistantTaskState, elapsedText: String = ""): String =
        when (state) {
            AssistantTaskState.DONE -> "$label$elapsedText"
            AssistantTaskState.ERROR -> "ERRO $label"
            else -> label
        }
}

/**
 * INT-9 §2 — **regra única das três falhas ao abrir o modelo local no ao
 * vivo**: rota do Whisper ausente, abertura do Whisper recusada e falha do
 * motor local que não é Whisper. Em todas a tarefa termina em erro — o
 * indicador nunca fica "Transcrevendo" ao lado do erro —, não há transcrição
 * em andamento nem carga pendente, e as caixas de texto voltam a aceitar
 * edição (a Activity destrava via `updateTextEditorsLock`). Quem chama só
 * aplica [Outcome]; texto de status, diálogo e fim do job seguem específicos
 * de cada caminho.
 */
object LocalLiveOpenFailure {
    /** Os três caminhos que mostram "Falha ao carregar modelo local". */
    enum class Path {
        ROTA_AUSENTE,
        ABERTURA_RECUSADA,
        MOTOR_LOCAL_NAO_WHISPER,
    }

    /** Estado a aplicar na tela depois da falha (sempre o mesmo). */
    data class Outcome(
        val taskState: AssistantTaskState,
        val transcribing: Boolean,
        val loading: Boolean,
    )

    /** A regra: qualquer que seja o caminho, o desfecho é o mesmo. */
    @Suppress("UNUSED_PARAMETER")
    fun afterFailure(path: Path): Outcome =
        Outcome(taskState = AssistantTaskState.ERROR, transcribing = false, loading = false)
}
