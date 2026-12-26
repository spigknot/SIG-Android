package br.gov.sp.pcsp.launcher

/**
 * O1-R1 B2 (DEF-ORT-001) — decisão única do pacote ORT para arquivo, branco e
 * vermelho, em regra pura.
 *
 * Tabela:
 * - `Pronto` → gravar/transcrever direto.
 * - `Ausente` + `temVersaoInstalada=true` → oferecer ATIVAR (sem redownload);
 *   aceito, ativa e inicia na mesma seleção.
 * - `Ausente` + `temVersaoInstalada=false` → oferecer BAIXAR.
 * - `Invalido` → bloqueia com o motivo nomeado (p.ex. `IDENTIDADE`).
 * - `ModeloNaoSuportado` → bloqueia com pedido + detalhe.
 *
 * Recusar o diálogo mantém estado e mensagem; nenhuma ativação ou download
 * acontece sem aceite. A Activity só chama.
 */
object WhisperOrtPackageDecision {

    sealed class Acao {
        data object Pronto : Acao()
        data object Ativar : Acao()
        data object Baixar : Acao()
        data class Bloquear(val motivo: String) : Acao()
    }

    fun decidir(
        estado: WhisperOrtPackageFlow.Estado,
        temVersaoInstalada: Boolean,
    ): Acao = when (estado) {
        is WhisperOrtPackageFlow.Estado.Pronto -> Acao.Pronto
        is WhisperOrtPackageFlow.Estado.Ausente ->
            if (temVersaoInstalada) Acao.Ativar else Acao.Baixar
        // IDENTIDADE com versão válida em disco: ativar sem redownload
        // (é o que o arquivo já faz; branco/vermelho passam a fazer igual).
        // Inválido sem versão instalada: bloqueia com o motivo nomeado.
        is WhisperOrtPackageFlow.Estado.Invalido ->
            if (temVersaoInstalada) Acao.Ativar else Acao.Bloquear(estado.motivo)
        is WhisperOrtPackageFlow.Estado.ModeloNaoSuportado ->
            Acao.Bloquear("pedido=${estado.pedido} detalhe=${estado.detalhe}")
    }
}
