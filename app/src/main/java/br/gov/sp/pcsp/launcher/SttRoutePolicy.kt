package br.gov.sp.pcsp.launcher

/** Política de rotas STT: separa locais de remotos sem ping bloqueante.
 *
 * Locais prontos entram na ordem da matriz; remotos entram sob exatamente as
 * mesmas condições de chave de [TranscriptionModelStore]. Nenhum local depende
 * de `/health`.
 *
 * INT-1 §3.1: a lista de locais é a da matriz base; os 4 modelos Whisper só
 * entram quando `includeWhisper = true` (trava única em
 * [LocalAsrCatalog.WHISPER_PRODUCT_ENABLED], desligada). Com o default, as
 * listas das telas são idênticas às do commit base.
 */
object SttRoutePolicy {
    /** Item do seletor de STT: o modelo gravado aparece mesmo indisponível. */
    data class SelectorItem(
        val id: String,
        val label: String,
        val unavailable: Boolean = false,
    )

    /**
     * INT-4B §2.6 — composição dos itens dos dois seletores (branco e
     * vermelho). A lista de elegíveis não contém o modelo gravado depois que
     * ele deixa de estar instalado/disponível; nesse caso o modelo gravado
     * entra na lista, marcado como indisponível, e continua sendo a escolha
     * visível — o app nunca mostra outro modelo no lugar do gravado.
     */
    fun selectorItems(
        eligible: List<LocalAsrCatalog.Descriptor>,
        storedId: String?,
        labelOf: (LocalAsrCatalog.Descriptor) -> String,
        labelForMissing: (String) -> String,
    ): List<SelectorItem> {
        val items = eligible.map { SelectorItem(it.id, labelOf(it), false) }.toMutableList()
        if (!storedId.isNullOrBlank() && items.none { it.id == storedId }) {
            items.add(0, SelectorItem(storedId, labelForMissing(storedId), unavailable = true))
        }
        return items
    }

    /** ID local (`local.*`) nunca é servidor nem API. */
    fun isLocalId(id: String): Boolean = id.startsWith(LocalAsrCatalog.LOCAL_PREFIX)

    /** Servidor anunciando Nemotron não se confunde com os três `local.n*`. */
    fun isServerNemotron(value: String): Boolean =
        !isLocalId(value) && value.contains("nemotron", ignoreCase = true)

    /** Local nunca exige health para aparecer no menu. */
    fun localRequiresHealth(@Suppress("UNUSED_PARAMETER") id: String): Boolean = false

    /** Elegíveis do branco: offline instalados (ordem da matriz), depois remotos. */
    fun eligibleForWhite(
        remote: List<LocalAsrCatalog.Descriptor>,
        installedLocal: Set<String>,
        includeWhisper: Boolean = LocalAsrCatalog.WHISPER_PRODUCT_ENABLED,
    ): List<LocalAsrCatalog.Descriptor> =
        LocalAsrCatalog.offlineDescriptors(installedLocal, includeWhisper) + remote.filter { it.ready }

    /** Elegíveis do vermelho: online instalados (ordem da matriz), depois remotos. */
    fun eligibleForRed(
        remote: List<LocalAsrCatalog.Descriptor>,
        installedLocal: Set<String>,
        includeWhisper: Boolean = LocalAsrCatalog.WHISPER_PRODUCT_ENABLED,
    ): List<LocalAsrCatalog.Descriptor> =
        LocalAsrCatalog.onlineDescriptors(installedLocal, includeWhisper) + remote.filter { it.ready }

    /** Offline instalados na ordem da matriz; só instalado integral entra. */
    fun eligibleOffline(
        installedLocal: Set<String>,
        includeWhisper: Boolean = LocalAsrCatalog.WHISPER_PRODUCT_ENABLED,
    ): List<LocalAsrCatalog.Descriptor> =
        LocalAsrCatalog.offlineDescriptors(installedLocal, includeWhisper)

    /** Online instalados na ordem da matriz; só instalado integral entra. */
    fun eligibleOnline(
        installedLocal: Set<String>,
        includeWhisper: Boolean = LocalAsrCatalog.WHISPER_PRODUCT_ENABLED,
    ): List<LocalAsrCatalog.Descriptor> =
        LocalAsrCatalog.onlineDescriptors(installedLocal, includeWhisper)

    /**
     * IDs locais derivados dos blocos completos da ABI atual.
     * CPU e NPU do Parakeet são IDs separados: cada bloco instalado (com o
     * common) certifica o seu ID, sem depender de backend escolhido.
     *
     * Whisper não entra aqui nesta rodada: o catálogo tem os IDs, mas o
     * instalador/checagem rápida dos pacotes Whisper é da INT-4 (INT-1 §3.2).
     */
    fun quickInstalledModelIds(
        abi: String,
        sherpaRuntimeReady: Boolean,
        installedBlocks: Set<String>,
        /** INT-3 §3.5 — modelos Whisper com ao menos uma rota pronta no aparelho. */
        whisperReadyModels: Set<WhisperLocalModel> = emptySet(),
        includeWhisper: Boolean = LocalAsrCatalog.WHISPER_PRODUCT_ENABLED,
    ): Set<String> {
        val sherpaReady = sherpaRuntimeReady && "sherpa-runtime-$abi" in installedBlocks
        val result = mutableSetOf<String>()
        if ("qualcomm-common" in installedBlocks) {
            if ("qualcomm-cpu" in installedBlocks) result += LocalAsrCatalog.QUALCOMM_CPU_ID
            if ("qualcomm-npu" in installedBlocks) result += LocalAsrCatalog.QUALCOMM_NPU_ID
        }
        if (sherpaReady && "tagarela" in installedBlocks) {
            result += LocalAsrCatalog.TAGARELA_ID
        }
        if ("parakeet-ptbr-30s" in installedBlocks) {
            result += LocalAsrCatalog.PARAKEET_PTBR_30S_ID
        }
        if (sherpaReady && "nemotron-common" in installedBlocks) {
            if ("nemotron-320ms" in installedBlocks) result += LocalAsrCatalog.N320_ID
            if ("nemotron-560ms" in installedBlocks) result += LocalAsrCatalog.N560_ID
            if ("nemotron-1120ms" in installedBlocks) result += LocalAsrCatalog.N1120_ID
        }
        if (includeWhisper) {
            for (model in whisperReadyModels) {
                result += model.offlineId
                result += model.streamId
            }
        }
        return result
    }

    /** Seleção executável do lote: apenas IDs disponíveis, sem alterar a seleção informada. */
    fun batchExecutableIds(selected: List<String>, available: Set<String>): List<String> =
        selected.filter { it in available }.distinct()
}
