package br.gov.sp.pcsp.launcher

/** Catálogo fechado do ASR local e remoto por finalidade.
 *
 * IDs estáveis da matriz (§0): dois offline no branco/arquivos e três online
 * no vermelho. Um local nunca é URL fictícia nem `Config` remoto.
 */
object LocalAsrCatalog {
    /** Finalidade de uso da rota no app. */
    enum class Purpose { WHITE_REST, RED_STREAM, FILES }

    /** Tipo explícito de transporte da rota. */
    enum class Kind { SERVER, API, DEVICE_OFFLINE, DEVICE_STREAM }

    /** Descritor de uma rota com capacidades, backend e prontidão. */
    data class Descriptor(
        val id: String,
        val title: String,
        val purpose: Purpose,
        val kind: Kind,
        val backend: String,
        val ready: Boolean
    )

    const val QUALCOMM_ID = "local.qualcomm"
    const val TAGARELA_ID = "local.tagarela"
    const val N320_ID = "local.n320"
    const val N560_ID = "local.n560"
    const val N1120_ID = "local.n1120"

    const val QUALCOMM_TITLE = "Local (Qualcomm Parakeet)"
    const val TAGARELA_TITLE = "Local (TAGARELA PT-BR)"
    const val N320_TITLE = "Local (Nemotron 320 ms)"
    const val N560_TITLE = "Local (Nemotron 560 ms)"
    const val N1120_TITLE = "Local (Nemotron 1120 ms)"

    /** Offline no branco e em arquivos, na ordem da matriz. */
    val OFFLINE_IDS: List<String> = listOf(QUALCOMM_ID, TAGARELA_ID)

    /** Online no vermelho, na ordem da matriz. */
    val ONLINE_IDS: List<String> = listOf(N320_ID, N560_ID, N1120_ID)

    /** Finalidade canônica por ID local; remotos variam por canal. */
    fun purposeFor(id: String): Purpose = when (id) {
        QUALCOMM_ID, TAGARELA_ID -> Purpose.FILES
        N320_ID, N560_ID, N1120_ID -> Purpose.RED_STREAM
        else -> Purpose.FILES
    }

    /** Tipo canônico por ID local. */
    fun kindFor(id: String): Kind = when (id) {
        QUALCOMM_ID, TAGARELA_ID -> Kind.DEVICE_OFFLINE
        N320_ID, N560_ID, N1120_ID -> Kind.DEVICE_STREAM
        "servidor" -> Kind.SERVER
        else -> Kind.API
    }

    /** Título legível por ID local. */
    fun titleFor(id: String): String = when (id) {
        QUALCOMM_ID -> QUALCOMM_TITLE
        TAGARELA_ID -> TAGARELA_TITLE
        N320_ID -> N320_TITLE
        N560_ID -> N560_TITLE
        N1120_ID -> N1120_TITLE
        else -> id
    }

    /** Descritores offline instalados, na ordem da matriz. */
    fun offlineDescriptors(installed: Set<String>): List<Descriptor> =
        OFFLINE_IDS.filter { it in installed }.map { id ->
            Descriptor(id, titleFor(id), Purpose.FILES, Kind.DEVICE_OFFLINE, backendFor(id), ready = true)
        }

    /** Descritores online instalados, na ordem da matriz. */
    fun onlineDescriptors(installed: Set<String>): List<Descriptor> =
        ONLINE_IDS.filter { it in installed }.map { id ->
            Descriptor(id, titleFor(id), Purpose.RED_STREAM, Kind.DEVICE_STREAM, backendFor(id), ready = true)
        }

    private fun backendFor(id: String): String = when (id) {
        QUALCOMM_ID -> "qualcomm"
        TAGARELA_ID -> "tagarela"
        else -> "nemotron"
    }
}
