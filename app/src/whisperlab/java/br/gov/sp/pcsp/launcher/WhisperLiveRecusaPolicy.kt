package br.gov.sp.pcsp.launcher

/**
 * O1-R1 B1 (DEF-ORT-008) — texto final do status do ao vivo, em regra pura.
 *
 * Causa provada: a recusa de carga gravava `status.text = "Erro no modelo: ..."`
 * e chamava `stopLiveMicTranscription()`, cujo ramo sem snapshot sobrescrevia
 * com "Transcrição ao vivo finalizada.". O motivo de `live_load_refused`
 * existia no JSONL mas nunca chegava à tela.
 *
 * Contrato GREEN:
 * - `ERROR` na fase de carga, sem snapshot: contém o motivo integral
 *   (sem truncar), nunca "finalizada" para sessão que não chegou a `model_ready`.
 * - `CANCELLED` na carga (superseded): continua cancelada, nunca "finalizada".
 * - Com snapshot: a linha do snapshot manda (término normal e teardown).
 * - `SUCCESS` sem snapshot: mantém "Transcrição ao vivo finalizada."
 *   (término normal com o status de sucesso atual).
 * - Bônus: recusa da `WhisperOrtHtpRota` ("hardware NPU indisponível")
 *   carrega o `Motivo` da admissão já calculado (`motivoIndisponivel`,
 *   p.ex. `FALHAS_CONSECUTIVAS`), sem alterar a regra da memória (O2).
 *
 * A Activity só chama; a decisão mora aqui para teste JVM.
 */
object WhisperLiveRecusaPolicy {

    const val FINALIZADA = "Transcrição ao vivo finalizada."

    /**
     * Decide o texto final do status a partir de (fase, desfecho, motivo,
     * snapshot presente). [motivoNpu] é o `motivoRota()` já calculado
     * (p.ex. contendo `FALHAS_CONSECUTIVAS`), ou `null`.
     */
    fun textoFinal(
        fase: LiveJobPhase,
        outcome: LiveJobOutcome,
        motivo: String,
        temSnapshot: Boolean,
        linhaSnapshot: String?,
        motivoNpu: String? = null,
    ): String {
        if (temSnapshot && linhaSnapshot != null) return linhaSnapshot
        val enriquecido = comMotivoNpu(motivo, motivoNpu)
        return when (outcome) {
            LiveJobOutcome.CANCELLED -> "Transcrição ao vivo cancelada durante a carga: $enriquecido"
            LiveJobOutcome.ERROR -> {
                if (fase == LiveJobPhase.LOAD || fase == LiveJobPhase.PREPARATION || fase == LiveJobPhase.SELECTION) {
                    "Erro no modelo: $enriquecido"
                } else {
                    "Erro no ao vivo (${fase.wire}): $enriquecido"
                }
            }
            else -> FINALIZADA
        }
    }

    /**
     * Anexa o motivo NPU ao motivo da recusa, sem truncar e sem duplicar.
     * Só atua quando o motivo fala de NPU indisponível e há motivo extra.
     */
    fun comMotivoNpu(motivo: String, motivoNpu: String?): String {
        val extra = motivoNpu?.trim().orEmpty()
        if (extra.isEmpty() || extra == "admitido" || extra == "nao_avaliado") return motivo
        if (!motivo.contains("NPU", ignoreCase = true)) return motivo
        if (motivo.contains(extra)) return motivo
        return "$motivo (NPU: $extra)"
    }
}
