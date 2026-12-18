package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW5E §2.6 — quando clicar no `Parar` para exercitar o **reuso da passada em
 * voo**: o instrumento observa o recibo da passada anterior
 * (`completed_ms - scheduled_ms`) e clica com [TARGET_REMAINING_MS] de folga
 * antes do fim estimado. Assim a passada termina **depois** do clique e dentro
 * do orçamento de [MAX_CLICK_WAIT_MS] (250 ms), em vez de os cliques caírem
 * 44–79 ms antes do fim (ASW5D, sem exercitar o reuso).
 *
 * Se ainda não houver recibo (primeira passada), usa [fallbackMs] e mantém a
 * mesma folga.
 */
object LiveReuseClickTiming {
    const val TARGET_REMAINING_MS: Long = 200L
    const val MAX_CLICK_WAIT_MS: Long = 250L

    fun waitBeforeClickMs(lastPassMs: Long?, fallbackMs: Long): Long {
        val base = lastPassMs?.takeIf { it > 0L } ?: fallbackMs
        return maxOf(0L, base - TARGET_REMAINING_MS)
    }
}
