package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockCostMeasurement
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission

/**
 * INT-1 §3.6 — estado puro da opção **"Streaming emulado"** em Configurações,
 * para o modelo e a rota escolhidos no **microfone vermelho**.
 *
 * Responde, sem Android e sem layout:
 * - a caixa aparece? (só com um dos IDs `-stream` do Whisper local e com a
 *   trava do produto ligada por parâmetro — na INT-1 a trava está desligada);
 * - está habilitada? (só quando [PreviewBlockRouteAdmission] admite a rota;
 *   indisponível/`NAO_MEDIDO` = desabilitada com motivo);
 * - está marcada? (preferência gravada, ausente = `true`; desabilitar por rota
 *   **não** apaga a escolha);
 * - motivo e texto do "?" ([StreamingEmuladoHelp]).
 *
 * Reaproveita [StreamingEmuladoDecision] para pedido/liberado/bloqueado e os
 * campos de recibo, e [StreamingEmuladoHelp] para o diálogo do "?". Sem troca
 * silenciosa de rota: a admissão só diz disponível/indisponível.
 */
data class StreamingEmuladoOptionState(
    /** A opção existe para a seleção atual (modelo Whisper no vermelho + trava). */
    val visivel: Boolean,
    /** A caixa aceita marcação (rota admitida). */
    val habilitada: Boolean,
    /** Preferência efetiva exibida (false gravado vence o default true). */
    val marcada: Boolean,
    /** Motivo/fonte da admissão para a linha de ajuda; vazio quando invisível. */
    val motivo: String,
    /** Texto do botão "?" (base + motivo quando indisponível). */
    val ajuda: String,
    /** Linha curta da checkbox (a mesma da decisão anterior). */
    val ajudaCurta: String,
    /** Decisão reutilizada (pedido/liberado/bloqueado/motivo e campos do recibo). */
    val decisao: StreamingEmuladoDecision,
)

/** Implementação pura do estado da opção "Streaming emulado" (§3.6). */
object StreamingEmuladoOption {

    /**
     * @param selectedModelId ID do seletor do microfone vermelho (espera um dos
     *   IDs `local.whisper-*-stream`); outro valor esconde a opção.
     * @param route rota gravada do modelo (`stt.whisper.<modelo>.route`), ou
     *   `null` se ainda não escolhida (a admissão fica `NAO_MEDIDO`).
     * @param storedPreference valor gravado de `stt.whisper.emulated`; ausente = default true.
     * @param whisperEnabled trava do produto; só testes ligam.
     */
    fun state(
        selectedModelId: String?,
        route: PreviewBlockRoute?,
        storedPreference: Boolean?,
        whisperEnabled: Boolean = LocalAsrCatalog.WHISPER_PRODUCT_ENABLED,
        /** INT-4B §5.4 — custo do bloco de 20 s medido no aparelho, se houver. */
        deviceCost: PreviewBlockCostMeasurement? = null,
    ): StreamingEmuladoOptionState {
        val model = WhisperLocalModel.fromCatalogId(selectedModelId)
        val visible = whisperEnabled && model != null && model.streamId == selectedModelId
        if (!visible || model == null) {
            val decisao = StreamingEmuladoDecision.decidir(
                storedPreference, null, PreviewBlockRouteAdmission.decide(null, null),
            )
            return StreamingEmuladoOptionState(
                visivel = false,
                habilitada = false,
                marcada = decisao.preferencia,
                motivo = "",
                ajuda = StreamingEmuladoHelp.text(null),
                ajudaCurta = WhisperPreviewModeSettings.HELP,
                decisao = decisao,
            )
        }
        val admissao = if (deviceCost != null) {
            PreviewBlockRouteAdmission.decideWithCost(
                model.previewModel, route,
                deviceCost.cost20sMaxS, deviceCost.source,
                deviceCost.sessionMeasured, deviceCost.note,
            )
        } else {
            PreviewBlockRouteAdmission.decide(model.previewModel, route)
        }
        val decisao = StreamingEmuladoDecision.decidir(
            storedPreference, model.previewModel.label, admissao,
        )
        return StreamingEmuladoOptionState(
            visivel = true,
            habilitada = admissao.available,
            marcada = decisao.preferencia,
            motivo = admissao.displayText(),
            ajuda = StreamingEmuladoHelp.text(admissao),
            ajudaCurta = WhisperPreviewModeSettings.HELP,
            decisao = decisao,
        )
    }
}
