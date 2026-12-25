package br.gov.sp.pcsp.launcher

/**
 * INT-1 §3.1/§4.2 — lista pura de cartões da tela Modelos locais.
 *
 * A matriz base (Nemotron/Qualcomm/TAGARELA/Parakeet) é exatamente a do commit
 * base. Com a trava do produto ligada por parâmetro (só testes na INT-1), os
 * 4 modelos do Whisper entram **um por modelo** (sem sufixo de rota) na ordem
 * Tiny, Base, Small, Large V3 Turbo, tanto no offline quanto no streaming; a
 * rota é escolhida no detalhe do modelo (INT-2/INT-4).
 *
 * Sem Android, sem I/O e sem relógio.
 */
data class LocalAsrModelCard(
    val packageId: String,
    val modelId: String,
    val title: String,
    val description: String,
    val backend: String = "",
)

/** Cartões fixos por categoria, com o Whisper atrás da trava de liberação. */
object LocalAsrModelCards {
    const val CATEGORY_OFFLINE = "OFFLINE"
    const val CATEGORY_STREAMING = "STREAMING"

    /** Cartões da categoria; `includeWhisper=true` acrescenta os 4 modelos Whisper. */
    fun forCategory(
        category: String,
        includeWhisper: Boolean = LocalAsrCatalog.WHISPER_PRODUCT_ENABLED,
    ): List<LocalAsrModelCard> {
        val base = if (category == CATEGORY_STREAMING) streaming() else offline()
        if (!includeWhisper) return base
        val whisper = WhisperLocalModel.entries.map { model ->
            val modelId = if (category == CATEGORY_STREAMING) model.streamId else model.offlineId
            LocalAsrModelCard(
                // INT-4 §4.1 — um download só para os dois usos: a chave é do
                // modelo, nunca o ID da categoria.
                packageId = WhisperModelKey.forModel(model),
                modelId = modelId,
                title = model.title,
                description = "Whisper local: a rota (whisper.cpp/Onnx RT) é escolhida no detalhe do modelo.",
                backend = "whisper",
            )
        }
        return base + whisper
    }

    private fun streaming(): List<LocalAsrModelCard> = listOf(
        LocalAsrModelCard(
            "nemotron-320ms", LocalAsrCatalog.N320_ID, "Local (Nemotron 320 ms)",
            "Atualizações mais frequentes. Mais pesado."
        ),
        LocalAsrModelCard(
            "nemotron-560ms", LocalAsrCatalog.N560_ID, "Local (Nemotron 560 ms)",
            "Bom equilíbrio entre atualizações e peso no CPU."
        ),
        LocalAsrModelCard(
            "nemotron-1120ms", LocalAsrCatalog.N1120_ID, "Local (Nemotron 1120 ms)",
            "Blocos maiores. Mais leve."
        ),
    )

    private fun offline(): List<LocalAsrModelCard> = listOf(
        LocalAsrModelCard(
            "qualcomm-cpu", LocalAsrCatalog.QUALCOMM_CPU_ID,
            LocalAsrCatalog.QUALCOMM_CPU_TITLE,
            "Transcrição full CPU.", backend = "cpu"
        ),
        LocalAsrModelCard(
            "qualcomm-npu", LocalAsrCatalog.QUALCOMM_NPU_ID,
            LocalAsrCatalog.QUALCOMM_NPU_TITLE,
            "Encode na NPU e decoder na CPU.",
            backend = "npu"
        ),
        LocalAsrModelCard(
            "tagarela", LocalAsrCatalog.TAGARELA_ID, "Local (TAGARELA PT-BR)",
            "Ajustado para pt-BR. Full CPU."
        ),
        LocalAsrModelCard(
            "parakeet-ptbr-30s", LocalAsrCatalog.PARAKEET_PTBR_30S_ID,
            LocalAsrCatalog.PARAKEET_PTBR_30S_TITLE,
            "Ajustado para pt-BR. Full CPU (ONNX Runtime)."
        ),
    )
}
