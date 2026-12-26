package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmission
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmissionStatus
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule

/**
 * ASW7E §2.1 — disponibilidade do **detector da regra única** na admissão do
 * "Streaming emulado", pela mesma via da admissão por rota
 * ([PreviewBlockAdmission]).
 *
 * A regra efetiva [PreviewSpeechRuleSettings.SELECTED] (pausa por energia +
 * porta Silero por bloco) exige o **modelo** Silero presente e a **função
 * nativa** `WhisperNative.filterVad` — se faltar algum, o Streaming emulado
 * fica indisponível com motivo e a sessão usa o ao vivo atual; a escolha
 * gravada do usuário não é tocada. Não há fallback para limiar relativo.
 * A regra de controle `ASW7A2_LEGACY` não é selecionável no app e não exige
 * detector.
 *
 * Puro: sem Android, sem I/O e sem relógio.
 */
object PreviewDetectorAvailability {

    enum class Kind { NONE, BLOCK_FILTER }

    data class State(val available: Boolean, val reason: String)

    fun kind(rule: PreviewBlockSpeechRule): Kind = when (rule) {
        PreviewBlockSpeechRule.ASW7A2_LEGACY -> Kind.NONE
        PreviewBlockSpeechRule.CORTE_NO_SILENCIO -> Kind.BLOCK_FILTER
    }

    /**
     * [sileroModelPresent] = arquivo do modelo válido; [filterVadPresent] =
     * função nativa `WhisperNative.filterVad` disponível no `.so` atual.
     */
    fun check(
        rule: PreviewBlockSpeechRule,
        sileroModelPresent: Boolean,
        filterVadPresent: Boolean,
    ): State {
        if (kind(rule) == Kind.NONE) return State(true, "detector não exigido por esta regra")
        if (!sileroModelPresent) return State(false, "indisponível: modelo Silero ausente")
        if (!filterVadPresent) {
            return State(false, "indisponível: função nativa WhisperNative.filterVad ausente")
        }
        return State(true, "porta Silero por bloco (filterVad) disponível")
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
