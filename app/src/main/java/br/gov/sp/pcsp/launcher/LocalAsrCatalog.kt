package br.gov.sp.pcsp.launcher

/** Catálogo fechado do ASR local e remoto por finalidade.
 *
 * IDs estáveis da matriz (§0): dois offline no branco/arquivos e três online
 * no vermelho. Um local nunca é URL fictícia nem `Config` remoto.
 *
 * INT-1 (§3.1/§3.2): os 8 IDs do Whisper local entram pela lista parametrizada
 * (`offlineIds`/`onlineIds` e os `*Descriptors`), sempre atrás da **única**
 * trava de liberação do produto, [WHISPER_PRODUCT_ENABLED], hoje `false`.
 * Com ela desligada, `OFFLINE_IDS`/`ONLINE_IDS` e as listas das telas são as
 * mesmas do commit base; só os testes ligam a trava, por parâmetro. A INT-3
 * decide quando ligar.
 *
 * Falha fechada: um `local.*` desconhecido nunca vira `API`, `SERVER` nem
 * backend `nemotron` — vira [Kind.UNKNOWN_LOCAL] e backend `unknown-local`.
 */
object LocalAsrCatalog {
    /** Finalidade de uso da rota no app. */
    enum class Purpose { WHITE_REST, RED_STREAM, FILES, UNKNOWN }

    /** Tipo explícito de transporte da rota. */
    enum class Kind { SERVER, API, DEVICE_OFFLINE, DEVICE_STREAM, UNKNOWN_LOCAL }

    /** Descritor de uma rota com capacidades, backend e prontidão. */
    data class Descriptor(
        val id: String,
        val title: String,
        val purpose: Purpose,
        val kind: Kind,
        val backend: String,
        val ready: Boolean
    )

    /**
     * INT-1 §3.1 — **única** trava de liberação do Whisper no produto.
     *
     * Desligada nesta rodada: nada do Whisper aparece nas telas de Ocorrência,
     * Transcrição, Configurações e Modelos locais. Só os testes ligam a trava,
     * passando `incluirWhisper = true` (ou o parâmetro equivalente). A INT-3
     * decide quando ligar.
     */
    const val WHISPER_PRODUCT_ENABLED: Boolean = false

    /** ID legado pré-separação (backend em [LocalAsrSettings.qualcommBackend]); só migração. */
    const val QUALCOMM_ID = "local.qualcomm"
    const val QUALCOMM_CPU_ID = "local.qualcomm-cpu"
    const val QUALCOMM_NPU_ID = "local.qualcomm-npu"
    const val TAGARELA_ID = "local.tagarela"
    const val N320_ID = "local.n320"
    const val N560_ID = "local.n560"
    const val N1120_ID = "local.n1120"
    const val PARAKEET_PTBR_30S_ID = "local.parakeet-ptbr-30s"

    /** IDs do Whisper local (§2): mesmo modelo, offline e microfone vermelho. */
    const val WHISPER_TINY_ID = WhisperLocalIds.TINY
    const val WHISPER_BASE_ID = WhisperLocalIds.BASE
    const val WHISPER_SMALL_ID = WhisperLocalIds.SMALL
    const val WHISPER_V3TURBO_ID = WhisperLocalIds.V3TURBO
    const val WHISPER_TINY_STREAM_ID = WhisperLocalIds.TINY_STREAM
    const val WHISPER_BASE_STREAM_ID = WhisperLocalIds.BASE_STREAM
    const val WHISPER_SMALL_STREAM_ID = WhisperLocalIds.SMALL_STREAM
    const val WHISPER_V3TURBO_STREAM_ID = WhisperLocalIds.V3TURBO_STREAM

    /** IDs Qualcomm pós-separação: o backend é o próprio ID, sem preferência paralela. */
    val QUALCOMM_IDS: List<String> = listOf(QUALCOMM_CPU_ID, QUALCOMM_NPU_ID)

    /** Ordem fixa dos 4 models do Whisper (Tiny, Base, Small, Large V3 Turbo). */
    val WHISPER_MODELS: List<WhisperLocalModel> = WhisperLocalCatalog.models
    val WHISPER_OFFLINE_IDS: List<String> = WhisperLocalCatalog.offlineIds
    val WHISPER_ONLINE_IDS: List<String> = WhisperLocalCatalog.streamIds
    val WHISPER_ALL_IDS: List<String> = WhisperLocalCatalog.allIds

    const val QUALCOMM_TITLE = "Local (Qualcomm Parakeet)"
    const val QUALCOMM_CPU_TITLE = "Local (Qualcomm Parakeet) - CPU"
    const val QUALCOMM_NPU_TITLE = "Local (Qualcomm Parakeet) - NPU"
    const val TAGARELA_TITLE = "Local (TAGARELA PT-BR)"
    const val N320_TITLE = "Local (Nemotron 320 ms)"
    const val N560_TITLE = "Local (Nemotron 560 ms)"
    const val N1120_TITLE = "Local (Nemotron 1120 ms)"
    const val PARAKEET_PTBR_30S_TITLE = "Local (Parakeet PT-BR 30s)"

    /** Offline no branco e em arquivos, na ordem da matriz base (CPU antes da NPU). */
    val OFFLINE_IDS: List<String> =
        listOf(QUALCOMM_CPU_ID, QUALCOMM_NPU_ID, TAGARELA_ID, PARAKEET_PTBR_30S_ID)

    /** Online no vermelho, na ordem da matriz base. */
    val ONLINE_IDS: List<String> = listOf(N320_ID, N560_ID, N1120_ID)

    /**
     * IDs offline que a tela deve oferecer: matriz base e, com a trava ligada
     * (parâmetro), os 4 modelos Whisper na ordem Tiny, Base, Small, Turbo.
     */
    fun offlineIds(includeWhisper: Boolean = WHISPER_PRODUCT_ENABLED): List<String> =
        if (includeWhisper) OFFLINE_IDS + WHISPER_OFFLINE_IDS else OFFLINE_IDS

    /** IDs online (microfone vermelho) com a mesma regra de trava. */
    fun onlineIds(includeWhisper: Boolean = WHISPER_PRODUCT_ENABLED): List<String> =
        if (includeWhisper) ONLINE_IDS + WHISPER_ONLINE_IDS else ONLINE_IDS

    /** `true` para um dos 8 IDs conhecidos do Whisper local (offline ou vermelho). */
    fun isWhisper(id: String?): Boolean = WhisperLocalCatalog.isWhisperId(id)

    /**
     * INT-3 §3.1 — trava de produto em TEMPO DE EXECUÇÃO.
     *
     * No app normal continua desligada: só a variante de aceite
     * (`applicationId` com sufixo `.asracceptance`) liga o Whisper, e os testes
     * podem forçar `override`. A constante [WHISPER_PRODUCT_ENABLED] segue
     * `false` (o apk de produção não muda de comportamento).
     */
    fun runtimeEnabled(packageName: String? = null, override: Boolean? = null): Boolean =
        override ?: runtimeEnabledFrom(packageName, WHISPER_PRODUCT_ENABLED)

    /**
     * INT-3A §3.6 — núcleo testável da trava: a constante
     * [WHISPER_PRODUCT_ENABLED] **ou** a variante de aceite ligam o Whisper.
     * A constante continua `false`; ligar a trava na INT-4 passa a ter efeito.
     */
    internal fun runtimeEnabledFrom(packageName: String?, productEnabled: Boolean): Boolean =
        productEnabled || packageName?.endsWith(".asracceptance") == true

    /** Modelo Whisper correspondente ao ID; `null` se o ID não for do Whisper. */
    fun whisperModelFor(id: String?): WhisperLocalModel? = WhisperLocalCatalog.modelFor(id)

    /** Finalidade canônica por ID local; remotos variam por canal. */
    fun purposeFor(id: String): Purpose = when (id) {
        QUALCOMM_ID, QUALCOMM_CPU_ID, QUALCOMM_NPU_ID, TAGARELA_ID,
        PARAKEET_PTBR_30S_ID -> Purpose.FILES
        N320_ID, N560_ID, N1120_ID -> Purpose.RED_STREAM
        WHISPER_TINY_ID, WHISPER_BASE_ID, WHISPER_SMALL_ID, WHISPER_V3TURBO_ID -> Purpose.FILES
        WHISPER_TINY_STREAM_ID, WHISPER_BASE_STREAM_ID, WHISPER_SMALL_STREAM_ID,
        WHISPER_V3TURBO_STREAM_ID -> Purpose.RED_STREAM
        else -> if (id.startsWith(LOCAL_PREFIX)) Purpose.UNKNOWN else Purpose.FILES
    }

    /** Tipo canônico por ID local. `local.*` desconhecido falha fechado. */
    fun kindFor(id: String): Kind = when (id) {
        QUALCOMM_ID, QUALCOMM_CPU_ID, QUALCOMM_NPU_ID, TAGARELA_ID,
        PARAKEET_PTBR_30S_ID -> Kind.DEVICE_OFFLINE
        N320_ID, N560_ID, N1120_ID -> Kind.DEVICE_STREAM
        WHISPER_TINY_ID, WHISPER_BASE_ID, WHISPER_SMALL_ID, WHISPER_V3TURBO_ID ->
            Kind.DEVICE_OFFLINE
        WHISPER_TINY_STREAM_ID, WHISPER_BASE_STREAM_ID, WHISPER_SMALL_STREAM_ID,
        WHISPER_V3TURBO_STREAM_ID -> Kind.DEVICE_STREAM
        "servidor" -> Kind.SERVER
        else -> if (id.startsWith(LOCAL_PREFIX)) Kind.UNKNOWN_LOCAL else Kind.API
    }

    /** Título legível por ID local. */
    fun titleFor(id: String): String = when (id) {
        QUALCOMM_ID -> QUALCOMM_TITLE
        QUALCOMM_CPU_ID -> QUALCOMM_CPU_TITLE
        QUALCOMM_NPU_ID -> QUALCOMM_NPU_TITLE
        TAGARELA_ID -> TAGARELA_TITLE
        N320_ID -> N320_TITLE
        N560_ID -> N560_TITLE
        N1120_ID -> N1120_TITLE
        PARAKEET_PTBR_30S_ID -> PARAKEET_PTBR_30S_TITLE
        else -> WhisperLocalCatalog.modelFor(id)?.title ?: id
    }

    /** True para os IDs Qualcomm (inclui o legado pré-separação). */
    fun isQualcomm(id: String): Boolean =
        id == QUALCOMM_ID || id == QUALCOMM_CPU_ID || id == QUALCOMM_NPU_ID

    /**
     * Backend de execução do ID: `cpu`/`npu` nos IDs separados; no legado
     * [QUALCOMM_ID] o backend salvo é quem decide (compat de migração).
     *
     * Whisper = `whisper` (a rota é escolhida à parte); `local.*` desconhecido
     * nunca vira `nemotron` (falha fechada).
     */
    fun backendFor(id: String, legacyBackend: String = "cpu"): String = when (id) {
        QUALCOMM_CPU_ID -> "cpu"
        QUALCOMM_NPU_ID -> "npu"
        QUALCOMM_ID -> if (legacyBackend == "npu") "npu" else "cpu"
        TAGARELA_ID -> "tagarela"
        PARAKEET_PTBR_30S_ID -> "parakeet-ptbr-30s"
        else -> when {
            WhisperLocalCatalog.isWhisperId(id) -> "whisper"
            id.startsWith(LOCAL_PREFIX) -> UNKNOWN_LOCAL_BACKEND
            else -> "nemotron"
        }
    }

    /**
     * Migração pura do legado: [QUALCOMM_ID] + backend salvo vira o ID
     * separado correspondente; IDs novos e demais valores passam intactos.
     */
    fun migratedQualcommId(id: String, legacyBackend: String): String = when (id) {
        QUALCOMM_CPU_ID, QUALCOMM_NPU_ID -> id
        QUALCOMM_ID -> if (legacyBackend == "npu") QUALCOMM_NPU_ID else QUALCOMM_CPU_ID
        else -> id
    }

    /**
     * Descritores offline instalados, na ordem da matriz. Com a trava ligada
     * (parâmetro), os 4 Whisper entram depois da matriz base.
     */
    fun offlineDescriptors(
        installed: Set<String>,
        includeWhisper: Boolean = WHISPER_PRODUCT_ENABLED,
    ): List<Descriptor> =
        offlineIds(includeWhisper).filter { it in installed }.map { id ->
            Descriptor(id, titleFor(id), Purpose.FILES, Kind.DEVICE_OFFLINE, backendFor(id), ready = true)
        }

    /** Descritores online instalados, na ordem da matriz; mesma trava. */
    fun onlineDescriptors(
        installed: Set<String>,
        includeWhisper: Boolean = WHISPER_PRODUCT_ENABLED,
    ): List<Descriptor> =
        onlineIds(includeWhisper).filter { it in installed }.map { id ->
            Descriptor(id, titleFor(id), Purpose.RED_STREAM, Kind.DEVICE_STREAM, backendFor(id), ready = true)
        }

    /** Prefixo reservado dos IDs locais (o que distingue local de remoto). */
    const val LOCAL_PREFIX: String = "local."

    /** Backend estável de um `local.*` desconhecido — nunca outro motor/remoto. */
    const val UNKNOWN_LOCAL_BACKEND: String = "unknown-local"
}
