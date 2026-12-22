package br.gov.sp.pcsp.launcher

/**
 * ASW7D2 §3.1 — **recibo** das falhas do detector de fala.
 *
 * Toda falha do detector (Silero por quadro devolvendo `NaN`/exceção nas regras
 * históricas, ou `filterVad` retornando erro real / nativo ausente na regra
 * (e) do bloco fechado) vira um trecho `[wsSample, weSample)` com motivo. O
 * trecho **conta como fala e é decodificado**; o recibo declara a falha e o
 * trecho em campos aditivos (`detector_falhas`, `detector_falhas_trechos`,
 * `detector_falhas_motivos`) no `live_preview_blocks_terminal` e no
 * `live_stream_terminal`.
 *
 * Puro (sem Android, sem I/O); o JSON é montado com escape mínimo.
 */
data class PreviewDetectorFailure(
    val wsSample: Long,
    /** Amostra final EXCLUSIVA do trecho falho. */
    val weSample: Long,
    val reason: String,
) {
    val wsMs: Long get() = wsSample / 16L
    val weMs: Long get() = weSample / 16L
}

object PreviewDetectorReceipt {
    private fun escape(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    /** Campos JSON aditivos (sem chaves externas) para o recibo do modo. */
    fun fields(failures: List<PreviewDetectorFailure>): String {
        val trechos = failures.joinToString(",", "[", "]") { "[${it.wsMs},${it.weMs}]" }
        val motivos = failures.joinToString(",", "[", "]") { "\"${escape(it.reason)}\"" }
        return "\"detector_falhas\":${failures.size}," +
            "\"detector_falhas_trechos\":$trechos," +
            "\"detector_falhas_motivos\":$motivos"
    }
}
