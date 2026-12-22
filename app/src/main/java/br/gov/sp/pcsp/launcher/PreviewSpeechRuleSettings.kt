package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule

/**
 * ASW7E §2.1 — regra de fala/pausa do modo "Streaming emulado".
 *
 * A decisão do revisor da ASW7D2 fechou a regra única: pausa por energia
 * relativa (`p10+8 dB`, histerese 4 dB, 800 ms, piso 2 s, sem gate de início),
 * teto de 20 s com corte no início do último silêncio (≥ 15 quadros quietos nos
 * últimos 10 s; senão o quadro de menor energia dos últimos 2 s) e porta Silero
 * por bloco (`WhisperNative.filterVad`, modo 1, nível 1). [SELECTED] é o único
 * ponto de ligação ao [PreviewBlockSession]; [PreviewBlockSpeechRule.ASW7A2_LEGACY]
 * fica só como controle dos testes das 36 geometrias e nunca é selecionável no app.
 *
 * A disponibilidade do detector fica na admissão do modo
 * ([PreviewDetectorAvailability]): modelo Silero ou `filterVad` ausente deixa o
 * Streaming emulado indisponível com motivo, sem fallback e sem tocar a escolha.
 */
object PreviewSpeechRuleSettings {
    val SELECTED: PreviewBlockSpeechRule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO

    /** A regra efetiva decide `NO_SPEECH` pela porta de fala por bloco (não pelo segmentador). */
    fun usesBlockGate(rule: PreviewBlockSpeechRule): Boolean =
        rule == PreviewBlockSpeechRule.CORTE_NO_SILENCIO
}
