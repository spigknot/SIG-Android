package br.gov.sp.pcsp.launcher

/** Política de rotas STT: separa locais de remotos sem ping bloqueante.
 *
 * Locais prontos entram na ordem da matriz; remotos entram sob exatamente as
 * mesmas condições de chave de [TranscriptionModelStore]. Nenhum local depende
 * de `/health`.
 */
object SttRoutePolicy {
    /** ID local (`local.*`) nunca é servidor nem API. */
    fun isLocalId(id: String): Boolean = id.startsWith("local.")

    /** Servidor anunciando Nemotron não se confunde com os três `local.n*`. */
    fun isServerNemotron(value: String): Boolean =
        !isLocalId(value) && value.contains("nemotron", ignoreCase = true)

    /** Local nunca exige health para aparecer no menu. */
    fun localRequiresHealth(@Suppress("UNUSED_PARAMETER") id: String): Boolean = false

    /** Elegíveis do branco: offline instalados (ordem da matriz), depois remotos. */
    fun eligibleForWhite(
        remote: List<LocalAsrCatalog.Descriptor>,
        installedLocal: Set<String>
    ): List<LocalAsrCatalog.Descriptor> =
        LocalAsrCatalog.offlineDescriptors(installedLocal) + remote.filter { it.ready }

    /** Elegíveis do vermelho: online instalados (ordem da matriz), depois remotos. */
    fun eligibleForRed(
        remote: List<LocalAsrCatalog.Descriptor>,
        installedLocal: Set<String>
    ): List<LocalAsrCatalog.Descriptor> =
        LocalAsrCatalog.onlineDescriptors(installedLocal) + remote.filter { it.ready }

    /** Offline instalados na ordem da matriz; só instalado integral entra. */
    fun eligibleOffline(installedLocal: Set<String>): List<LocalAsrCatalog.Descriptor> =
        LocalAsrCatalog.offlineDescriptors(installedLocal)

    /** Online instalados na ordem da matriz; só instalado integral entra. */
    fun eligibleOnline(installedLocal: Set<String>): List<LocalAsrCatalog.Descriptor> =
        LocalAsrCatalog.onlineDescriptors(installedLocal)

    /** IDs locais derivados dos blocos completos da ABI atual, sem substituir o backend escolhido. */
    fun quickInstalledModelIds(
        abi: String,
        sherpaRuntimeReady: Boolean,
        qualcommBackend: String,
        installedBlocks: Set<String>
    ): Set<String> {
        val sherpaReady = sherpaRuntimeReady && "sherpa-runtime-$abi" in installedBlocks
        val qualcommBlock = when (qualcommBackend) {
            "cpu" -> "qualcomm-cpu"
            "npu" -> "qualcomm-npu"
            else -> null
        }
        val result = mutableSetOf<String>()
        if (qualcommBlock != null && "qualcomm-common" in installedBlocks &&
            qualcommBlock in installedBlocks) {
            result += LocalAsrCatalog.QUALCOMM_ID
        }
        if (sherpaReady && "tagarela" in installedBlocks) {
            result += LocalAsrCatalog.TAGARELA_ID
        }
        if (sherpaReady && "nemotron-common" in installedBlocks) {
            if ("nemotron-320ms" in installedBlocks) result += LocalAsrCatalog.N320_ID
            if ("nemotron-560ms" in installedBlocks) result += LocalAsrCatalog.N560_ID
            if ("nemotron-1120ms" in installedBlocks) result += LocalAsrCatalog.N1120_ID
        }
        return result
    }

    /** Seleção executável do lote: apenas IDs disponíveis, sem alterar a seleção informada. */
    fun batchExecutableIds(selected: List<String>, available: Set<String>): List<String> =
        selected.filter { it in available }.distinct()
}
