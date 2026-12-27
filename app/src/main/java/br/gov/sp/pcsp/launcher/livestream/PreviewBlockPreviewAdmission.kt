package br.gov.sp.pcsp.launcher.livestream

/**
 * INT-6C §3 — política candidata **E** (admissão da prévia do bloco aberto).
 *
 * A política D só barra a prévia quando há bloco fechado esperando; a prévia
 * pode começar perto demais do próximo corte e ser interrompida (ou atrasar o
 * decode definitivo que vem logo depois). E adiciona uma barreira de
 * **orçamento de tempo**, pura e determinística:
 *
 * - a duração esperada do bloco aberto é a mediana dos últimos 3 blocos
 *   fechados por PAUSE/CEILING (com fala) desta sessão;
 * - o custo estimado da prévia é o maior entre o estimador de custo do bloco
 *   aberto e o custo observado das últimas prévias (decodeS), com margem de
 *   500 ms;
 * - se o tempo restante estimado até o próximo corte não comporta a prévia,
 *   ela NÃO começa: o motor fica livre para o bloco definitivo. Sem histórico
 *   suficiente, permite (comportamento D).
 *
 * A energia/corte não mudam; a prévia continua existindo e volta a ser
 * permitida assim que houver folga (bloco novo/jovem). Sem Android, sem I/O.
 */
object PreviewBlockPreviewAdmission {
    const val SAFETY_MS: Long = 500L
    const val HISTORY_BLOCKS: Int = 3

    data class Decision(
        val allow: Boolean,
        val reason: String,
        val ageMs: Long,
        val expectedBlockMs: Long?,
        val remainingMs: Long?,
        val estimatedPassMs: Long?,
    )

    fun decide(
        ageMs: Long,
        recentClosedBlockDurationsMs: List<Long>,
        estimatedPassMs: Double?,
        safetyMs: Long = SAFETY_MS,
    ): Decision {
        val recent = recentClosedBlockDurationsMs
            .takeLast(HISTORY_BLOCKS)
            .filter { it > 0L }
            .sorted()
        if (estimatedPassMs == null || estimatedPassMs <= 0.0 || recent.isEmpty()) {
            return Decision(true, "sem_historico", ageMs, null, null, estimatedPassMs?.toLong())
        }
        val expected = recent[recent.size / 2]
        val remaining = expected - ageMs
        val estimated = estimatedPassMs.toLong()
        val allow = remaining > estimated + safetyMs
        return Decision(
            allow = allow,
            reason = if (allow) "folga" else "atrasaria_bloco",
            ageMs = ageMs,
            expectedBlockMs = expected,
            remainingMs = remaining,
            estimatedPassMs = estimated,
        )
    }
}
