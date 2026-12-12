package br.gov.sp.pcsp.launcher

import org.json.JSONObject

/** Modelos de transcricao disponiveis e o selecionado.
 *
 * So configuracao/estado persistido; a chamada ao provedor e da Activity.
 */

object TranscriptionModelStore {
    const val SERVER_NAME = "servidor"

    @Volatile private var discoveredGraniteModel = ""

    internal fun graniteModelId(): String = discoveredGraniteModel

    internal fun updateGraniteModel(modelId: String) {
        val normalized = modelId.trim()
        if (normalized.isNotEmpty()) discoveredGraniteModel = normalized
    }

    /** O servidor local está anunciando o motor Nemotron em `/health`?
     *
     * Só classifica o modelo JÁ descoberto ([LocalGraniteModel]); não há outra
     * chamada nem outra fonte de verdade do modelo ativo. */
    fun nemotronActive(): Boolean = LocalGraniteModel.isNemotron(discoveredGraniteModel)

    data class Config(
        val name: String,
        val url: String,
        val parameters: JSONObject,
        val selected: Boolean = false,
        val isGrokApi: Boolean = false,
        val isDeepgramApi: Boolean = false,
        val isAssemblyaiApi: Boolean = false,
        val isElevenlabsApi: Boolean = false,
        val isMetamuseApi: Boolean = false,
        val isGeminiApi: Boolean = false,
        val isAlibabaApi: Boolean = false
    ) {
        val modelName: String get() = parameters.optString("model").ifBlank { "modelo não informado" }
        val displayModelName: String
            get() = if (name == SERVER_NAME) graniteModelId().ifBlank { modelName } else modelName
    }

    /** Nomes remotos elegíveis pelas condições atuais de chave, sem escrever nada. */
    fun remoteNames(): Set<String> = buildRemoteConfigs().map { it.name }.toSet()

    /** Descritores remotos elegíveis na ordem atual de [readConfigs]. */
    fun remoteDescriptors(): List<LocalAsrCatalog.Descriptor> = buildRemoteConfigs().map { config ->
        LocalAsrCatalog.Descriptor(
            id = config.name,
            title = config.name,
            purpose = LocalAsrCatalog.Purpose.FILES,
            kind = if (config.name == SERVER_NAME) LocalAsrCatalog.Kind.SERVER else LocalAsrCatalog.Kind.API,
            backend = config.name,
            ready = true
        )
    }

    /** Admissão pelo ID exato; indisponibilidade nunca redireciona áudio. */
    fun exactConfig(id: String, configs: List<Config> = buildRemoteConfigs()): Config? =
        configs.singleOrNull { it.name == id }

    /** Enumeração independente das seleções por canal e da preferência de migração. */
    fun readConfigs(): List<Config> = buildRemoteConfigs()

    private fun buildRemoteConfigs(): List<Config> {
        val available = mutableListOf(
            Config(SERVER_NAME, ServiceEndpoints.GRANITE_STT_REST, JSONObject().put("model", "granite-speech-4.1-2b-nar"))
        )
        if (GrokApiSettings.isPlausibleXaiKey()) {
            available += Config(
                GrokApiSettings.TRANSCRIPTION_NAME,
                ServiceEndpoints.GROK_STT_REST,
                JSONObject().put("model", "grok-2-audio"),
                isGrokApi = true
            )
        }
        if (GrokApiSettings.hasDeepgramApiKey()) {
            available += Config(
                GrokApiSettings.DEEPGRAM_TRANSCRIPTION_NAME,
                ServiceEndpoints.DEEPGRAM_STT_REST,
                JSONObject().put("model", "nova-3"),
                isDeepgramApi = true
            )
        }
        if (GrokApiSettings.hasAssemblyaiApiKey()) {
            available += Config(
                GrokApiSettings.ASSEMBLYAI_TRANSCRIPTION_NAME,
                ServiceEndpoints.ASSEMBLYAI_STT_REST,
                JSONObject().put("model", "universal-3-5-pro"),
                isAssemblyaiApi = true
            )
        }
        if (GrokApiSettings.hasElevenlabsApiKey()) {
            available += Config(
                GrokApiSettings.ELEVENLABS_TRANSCRIPTION_NAME,
                ServiceEndpoints.ELEVENLABS_STT_REST,
                JSONObject().put("model", "scribe_v2"),
                isElevenlabsApi = true
            )
        }
        if (GrokApiSettings.hasMetamuseApiKey()) {
            available += Config(
                GrokApiSettings.MUSE_TRANSCRIPTION_NAME,
                ServiceEndpoints.MUSE_STT_REST,
                JSONObject().put("model", "muse-voice-transcribe-1.0"),
                isMetamuseApi = true
            )
        }
        if (GrokApiSettings.hasAlibabaApiKey()) {
            available += Config(
                GrokApiSettings.ALIBABA_TRANSCRIPTION_NAME,
                ServiceEndpoints.ALIBABA_STT_REST,
                JSONObject().put("model", "fun-asr-flash-2026-06-15"),
                isAlibabaApi = true
            )
        }
        if (GrokApiSettings.hasGoogleAiStudioApiKey()) {
            available += Config(GrokApiSettings.GEMINI_TRANSCRIPTION_NAME, GeminiSttProtocol.REST_URL,
                JSONObject().put("model", GeminiSttProtocol.REST_MODEL), isGeminiApi = true)
        }
        return available
    }

}
