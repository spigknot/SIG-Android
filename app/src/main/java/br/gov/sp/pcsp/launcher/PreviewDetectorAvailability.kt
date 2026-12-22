package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmission
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmissionStatus
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewSileroVad

/**
 * ASW7D2 §3.2 — disponibilidade do **detector da regra escolhida** na admissão
 * do "Streaming emulado", pela mesma via da admissão por rota
 * ([PreviewBlockAdmission]).
 *
 * A regra continua [PreviewSpeechRuleSettings.SELECTED] (célula b, `SILERO_VAD`):
 * nenhuma das células medidas por esta rodada atendeu a todos os critérios, e
 * a escolha final é de Gustavo. A regra de Silero por quadro exige o **modelo**
 * presente e a **função nativa** `vadStream*` — se faltar algum, o Streaming
 * emulado fica indisponível com motivo e a sessão usa o ao vivo atual; a
 * escolha gravada do usuário não é tocada. Regras sem detector (`ASW7A2_LEGACY`,
 * `NOISE_RELATIVE`) não exigem nada. **Não há fallback** para o limiar relativo.
 *
 * Puro: sem Android, sem I/O e sem relógio.
 */
object PreviewDetectorAvailability {

    enum class Kind { NONE, SILERO_STREAM }

    data class State(val available: Boolean, val reason: String)

    fun kind(rule: PreviewBlockSpeechRule): Kind = when (rule) {
        PreviewBlockSpeechRule.ASW7A2_LEGACY, PreviewBlockSpeechRule.NOISE_RELATIVE -> Kind.NONE
        PreviewBlockSpeechRule.SILERO_VAD, PreviewBlockSpeechRule.SILERO_GATE_NOISE_PAUSE -> Kind.SILERO_STREAM
    }

    /**
     * [sileroModelPresent] = arquivo do modelo válido; [streamNativePresent] =
     * símbolo nativo `WhisperNative.vadStreamOpen` disponível no `.so` atual.
     */
    fun check(
        rule: PreviewBlockSpeechRule,
        sileroModelPresent: Boolean,
        streamNativePresent: Boolean,
    ): State {
        if (kind(rule) == Kind.NONE) return State(true, "detector não exigido por esta regra")
        if (!sileroModelPresent) return State(false, "indisponível: modelo Silero ausente")
        if (!streamNativePresent) {
            return State(false, "indisponível: função nativa WhisperNative.vadStream ausente")
        }
        return State(true, "detector Silero (vadStream) disponível")
    }

    /**
     * Combina a admissão por rota com a do detector: a rota negada mantém o
     * motivo dela; rota liberada + detector ausente vira `INDISPONIVEL` com o
     * motivo do detector (custo e fonte da rota preservados).
     */
    fun combine(admission: PreviewBlockAdmission, state: State): PreviewBlockAdmission {
        if (!admission.available) return admission
        if (state.available) return admission
        return admission.copy(
            status = PreviewBlockAdmissionStatus.INDISPONIVEL,
            available = false,
            reason = state.reason,
        )
    }
}

/**
 * ASW7D2 §3.3 — o Silero do modo só é aberto com o modo ligado: o chamador
 * passa [modeEnabled] (o `previewBlocksMode` da sessão); com o modo desmarcado
 * [open] não é chamado (0 aberturas, contável no teste).
 */
fun openPreviewSileroVadIfMode(
    modeEnabled: Boolean,
    open: () -> PreviewSileroVad?,
): PreviewSileroVad? = if (modeEnabled) open() else null
