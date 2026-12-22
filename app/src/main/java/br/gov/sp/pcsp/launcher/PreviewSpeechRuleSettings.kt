package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule

/**
 * ASW7D §2 + ASW7D2 §2/§3.2 — regra de fala/pausa do modo "Streaming emulado".
 *
 * A ASW7D2 remediu as quatro células com o proxy correto; **nenhuma** atendeu
 * a todos os critérios (tabela no relatório ASW7D2), então a seleção continua
 * a da ASW7D: [PreviewBlockSpeechRule.SILERO_VAD] (célula b, que exige o
 * adaptador contínuo `vadStream*`/`WhisperSileroVadStream`). A escolha final
 * da regra fica com Gustavo; o ponto único continua sendo [SELECTED].
 *
 * A disponibilidade do detector fica na admissão do modo
 * ([PreviewDetectorAvailability]); detector ausente deixa o Streaming emulado
 * indisponível com motivo (nada de fallback silencioso para o limiar relativo).
 */
object PreviewSpeechRuleSettings {
    val SELECTED: PreviewBlockSpeechRule = PreviewBlockSpeechRule.SILERO_VAD

    /** Regras que usam o Silero por quadro (fala e/ou pausa). */
    fun usesSilero(rule: PreviewBlockSpeechRule): Boolean =
        rule == PreviewBlockSpeechRule.SILERO_VAD ||
            rule == PreviewBlockSpeechRule.SILERO_GATE_NOISE_PAUSE

    /** Gate de início de 12 quadros de fala (regras novas da ASW7D; o controle não tem). */
    fun usesStartGate(rule: PreviewBlockSpeechRule): Boolean =
        rule == PreviewBlockSpeechRule.NOISE_RELATIVE || usesSilero(rule)
}
