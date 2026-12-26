package br.gov.sp.pcsp.launcher

/**
 * O1-R1 B3 (DEF-ORT-003) — HYBRID em modelo menor nunca vira CPU sozinho.
 *
 * Causa provada: `effectiveParaModelo` convertia `HYBRID → CPU` nos menores e
 * `ROTA_INVALIDA` só existia em `choiceParaModelo` (menu); o despacho nunca
 * consultava e rodava em CPU com `SUCCESS`.
 *
 * Contrato GREEN: com `HYBRID` salvo e modelo menor, o job (arquivo, branco e
 * vermelho) não inicia em CPU sozinho: recusa explícita
 * "NPU→CPU não existe para `<modelo>`" com escolha explícita entre CPU e NPU
 * (NPU só quando o pacote NPU do modelo está pronto). A escolha do usuário é
 * a que vale e só ela pode gravar a nova preferência. `v3Turbo + HYBRID`
 * continua válido. Nenhuma regravação silenciosa.
 *
 * Puro, sem Android: a Activity exibe o diálogo e grava a preferência só no
 * toque explícito. `tiny+NPU` sem pacote mantém o CPU atual (preservado e
 * nomeado nos testes), `CPU` inalterado.
 */
internal object WhisperHybridDecision {

    sealed class Saida {
        data class Efetivo(val hardware: WhisperSelectors.Hardware) : Saida()
        data class Recusa(
            val modelo: String,
            val pedido: WhisperSelectors.Hardware,
            val opcoes: List<WhisperSelectors.Hardware>,
            val mensagem: String,
        ) : Saida()
    }

    fun resolver(
        modeloEfetivo: String?,
        salvo: WhisperSelectors.Hardware?,
        admitted: Boolean,
        turboVerificado: Int,
        floatPronto: Boolean,
        executaveis: Set<String> = WhisperNpuModelos.EXECUTAVEIS,
    ): Saida {
        if (modeloEfetivo == WhisperSelectors.MODELO_TURBO) {
            // Turbo mantém a regra vigente (HYBRID válido, inalterado).
            val efetivo = WhisperSelectors.effective(salvo, admitted, true, turboVerificado)
            return Saida.Efetivo(efetivo)
        }
        val contrato = WhisperNpuModelos.contratoDe(modeloEfetivo)
        val ehMenorComContrato = contrato != null && contrato.id != WhisperNpuModelos.TURBO.id && contrato.id in executaveis
        if (ehMenorComContrato && salvo == WhisperSelectors.Hardware.HYBRID) {
            val modelo = modeloEfetivo ?: contrato.id
            val opcoes = if (admitted && floatPronto) {
                listOf(WhisperSelectors.Hardware.CPU, WhisperSelectors.Hardware.NPU)
            } else {
                listOf(WhisperSelectors.Hardware.CPU)
            }
            return Saida.Recusa(
                modelo = modelo,
                pedido = WhisperSelectors.Hardware.HYBRID,
                opcoes = opcoes,
                mensagem = "NPU→CPU não existe para $modelo",
            )
        }
        // Demais casos: comportamento atual preservado (CPU inalterado;
        // NPU sem pacote cai para CPU sem reescrever a preferência).
        val efetivo = WhisperSelectors.effectiveParaModelo(
            salvo, admitted, modeloEfetivo, turboVerificado, floatPronto, executaveis,
        )
        return Saida.Efetivo(efetivo)
    }

    /**
     * O1-R3/B3 — RÓTULO da tela (botão "Hardware" e entrada do menu).
     *
     * A tela mostrava `CPU` com `HYBRID` salvo em modelo menor: a escolha do
     * usuário era apagada da UI sem aviso. O rótulo passa a sair da MESMA
     * decisão do despacho ([resolver]): recusa híbrida vira
     * `NPU→CPU (indisponível para <modelo>)`; qualquer outra decisão mostra o
     * hardware efetivo, como antes.
     */
    fun rotuloTela(
        modeloEfetivo: String?,
        salvo: WhisperSelectors.Hardware?,
        admitted: Boolean,
        turboVerificado: Int,
        floatPronto: Boolean,
        executaveis: Set<String> = WhisperNpuModelos.EXECUTAVEIS,
    ): String = when (
        val saida = resolver(modeloEfetivo, salvo, admitted, turboVerificado, floatPronto, executaveis)
    ) {
        is Saida.Efetivo -> saida.hardware.label
        // O1-R3/B3 — recusa híbrida NÃO vira "CPU": a escolha do usuário
        // continua visível e o motivo (o modelo) aparece no próprio rótulo.
        is Saida.Recusa -> "${saida.pedido.label} (indisponível para ${saida.modelo})"
    }
}
