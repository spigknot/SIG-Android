package br.gov.sp.pcsp.launcher

/**
 * ASW7A §2.8 — status HONESTO ao fim de uma transcrição ORT de arquivo.
 *
 * A rota ORT emitia progresso ("preparando áudio…", "lendo áudio…") e, no
 * desfecho, não atualizava o `status.text` do produto: depois do `SUCCESS` o
 * usuário continuava vendo "ORT: lendo áudio…" até outro evento. A ASW6B5
 * observou isso no cenário `s14` (o wrapper esperava o `hard_cap`). Aqui a
 * tradução desfecho→texto é pura e testável; a Activity só a publica.
 */
object WhisperOrtStatusText {

    /** Texto final de um `Result.Done`; nunca promove parcial/erro a sucesso. */
    fun forDone(outcome: String, chars: Int): String = when (outcome) {
        "SUCCESS" -> "Transcrição concluída com sucesso! ($chars caracteres)"
        "NO_SPEECH" -> "Sem fala detectada no áudio."
        "PARTIAL" -> "Transcrição parcial (retenção declarada)."
        else -> "ORT terminou com desfecho $outcome (ver resumo)."
    }

    /** Texto final de um cancelamento (parcial ou imediato). */
    fun forCancelled(partial: Boolean): String =
        if (partial) "Transcrição cancelada (parcial)." else "Transcrição cancelada."

    /** Texto de recusa da porta: o motivo vem da rota, sem trocar de motor. */
    fun forRefused(reason: String): String =
        "ORT recusado: ${reason.ifBlank { "motivo não informado" }}"

    /** Texto de falha da rota. */
    fun forFailed(reason: String): String =
        "ORT: erro: ${reason.ifBlank { "falha na transcrição" }}"
}
