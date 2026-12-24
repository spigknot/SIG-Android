package br.gov.sp.pcsp.launcher.livestream

/**
 * INT-3 §2.2 — orçamento adaptativo de UMA passada do streaming direto.
 *
 * Uma passada presa no nativo (laço/repetição) prendia a tela até o Parar. A
 * regra não usa limite fixo: o normal depende do TAMANHO DA JANELA e da
 * velocidade REAL da rota/aparelho, medida nas passadas concluídas desta
 * sessão.
 *
 * O modelo calibrado no PC (whisper.cpp base, contexto completo, 4 threads,
 * N1-A) é `baseMs + msPorAudioMs × janelaMs`: 4,5 s + 0,36 s por segundo de
 * áudio. A margem `fator` (1,5×) cobre a variação normal observada (razões
 * medidas em N1-A: primeira passada curta até 1,17× o modelo; 16 s até 9,27 s
 * contra 10,26 s do modelo; a passada final não consulta esta regra). Se a
 * rota/aparelho for mais lenta, a razão medida (EWMA) eleva o orçamento
 * proporcionalmente — nunca um teto fixo de 6 s, que cortou passadas normais de
 * 8–12 s no PC e perdeu texto.
 *
 * A passada FINAL do Parar não consulta esta classe (nunca é interrompida).
 */
class LivePassStallGuard(
    /** Custo fixo normal de uma passada (por janela), em ms. */
    private val baseMs: Double = 4_500.0,
    /** Custo normal por milissegundo de áudio na janela (0,36 = 0,36 s/s). */
    private val msPorAudioMs: Double = 0.36,
    /** Margem sobre o normal para considerar a passada PRESA (1,5×). */
    private val fator: Double = 1.5,
    /** Peso da medida nova na EWMA da razão observada (0,35). */
    private val alfa: Double = 0.35,
) {
    private var razaoEwma: Double? = null

    private fun modeloMs(windowSamples: Long): Double {
        val janelaMs = windowSamples.coerceAtLeast(0L) * 1000.0 / 16_000.0
        return baseMs + msPorAudioMs * janelaMs
    }

    /** Normal esperado para a janela, já ajustado pela velocidade medida. */
    fun esperadoMs(windowSamples: Long): Double {
        val modelo = modeloMs(windowSamples)
        val razao = razaoEwma?.coerceAtLeast(1.0) ?: 1.0
        return modelo * razao
    }

    /** Prazo (ms) antes de interromper no nativo uma passada NÃO final. */
    fun orcamentoMs(windowSamples: Long): Long =
        (esperadoMs(windowSamples) * fator).toLong().coerceAtLeast(1L)

    /** Registra uma passada CONCLUÍDA (sucesso, vazio ou falha não presa). */
    fun registrar(windowSamples: Long, decorridoMs: Long) {
        if (decorridoMs <= 0L) return
        val modelo = modeloMs(windowSamples).coerceAtLeast(1.0)
        val razao = decorridoMs / modelo
        razaoEwma = razaoEwma?.let { (1.0 - alfa) * it + alfa * razao } ?: razao
    }

    /** Razão medida para diagnóstico/recibo (null = nenhuma passada ainda). */
    fun razaoMedida(): Double? = razaoEwma
}
