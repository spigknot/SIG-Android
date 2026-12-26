package br.gov.sp.pcsp.launcher

/**
 * O1-R4/B3 — acumulador das rotas EFETIVAS do ao vivo (`htp`, `cpu`,
 * `htp-cpu`), na ordem de aparição e com a CONTAGEM de trechos por rota.
 *
 * O cartão do ao vivo precisa do hardware efetivo **e** de quantos trechos cada
 * rota atendeu (`NPU (HTP FP16) · 2 trechos + CPU · 1 trecho`). O acumulador
 * anterior era um `Set` na Activity: cada rota aparecia no máximo uma vez e a
 * contagem saía sempre `1 trecho`, mesmo em jobs de dezenas de trechos (K1 no
 * aparelho: 9 trechos `htp` no logcat, `1 trecho` no cartão).
 *
 * Regras:
 *  - a ordem é a da PRIMEIRA aparição (empate de contagem preserva essa ordem);
 *  - rota em branco ou nula não entra (nunca polui a composição);
 *  - `registrar` é chamado do worker de decode e `rotas` do caminho do cartão:
 *    o acesso é sincronizado (o acumulador não vive na main thread);
 *  - [rotas] devolve a lista EXPANDIDA (uma entrada por trecho), que é o
 *    contrato de [WhisperResumo.comporHardware]; [contagem] devolve o mapa
 *    ordenado rota→trechos para diagnóstico e teste.
 */
internal class LiveRotasAcumulador {

    private val contagem = LinkedHashMap<String, Int>()

    /** Começa um job novo: nada da rota anterior sobrevive. */
    @Synchronized
    fun limpar() {
        contagem.clear()
    }

    /**
     * Registra UM trecho atendido por [rota]. Chamado uma vez por chunk que
     * concluiu de verdade (`onRotaEfetiva`), nunca por palpite.
     */
    @Synchronized
    fun registrar(rota: String) {
        val limpa = rota.trim()
        if (limpa.isEmpty()) return
        contagem[limpa] = (contagem[limpa] ?: 0) + 1
    }

    /** Rotas acumuladas, expandidas na ordem de primeira aparição. */
    @Synchronized
    fun rotas(): List<String> = buildList {
        for ((rota, n) in contagem) repeat(n) { add(rota) }
    }

    /** Contagem por rota, na ordem de primeira aparição (leitura, nunca mutação). */
    @Synchronized
    fun contagem(): Map<String, Int> = LinkedHashMap(contagem)

    /** Total de trechos registrados. */
    @Synchronized
    fun total(): Int = contagem.values.sum()
}
