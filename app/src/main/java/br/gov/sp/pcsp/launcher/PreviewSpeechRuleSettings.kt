package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule

/**
 * ASW7D §2 — regra de fala/pausa escolhida para o modo "Streaming emulado".
 *
 * A vencedora das 4 células pré-registradas é declarada no relatório ASW7D;
 * este ponto único liga a regra ao [PreviewBlockSession] (o controle ASW7A2
 * continua disponível via [PreviewBlockSpeechRule.ASW7A2_LEGACY]). A regra
 * com Silero usa o mesmo modelo nativo já empacotado; se o adaptador não abrir,
 * a sessão cai para o limiar relativo ao ruído e registra a regra efetiva.
 */
object PreviewSpeechRuleSettings {
    val SELECTED: PreviewBlockSpeechRule = PreviewBlockSpeechRule.SILERO_VAD

    fun usesSilero(rule: PreviewBlockSpeechRule): Boolean =
        rule == PreviewBlockSpeechRule.SILERO_VAD ||
            rule == PreviewBlockSpeechRule.SILERO_GATE_NOISE_PAUSE
}
