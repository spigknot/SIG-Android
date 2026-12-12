package br.gov.sp.pcsp.launcher

/** Plano imutável capturado antes de iniciar a execução STT.
 *
 * Congela geração, finalidade, entradas e IDs, opções de áudio, rota
 * local/remota, idioma, diarização e keywords. Nenhum worker relê a
 * preferência global nem muda o plano durante a execução.
 */
data class SttRunPlan(
    val generation: Long,
    val whiteId: String,
    val redId: String,
    val batchIds: List<String>,
    val language: String,
    val diarization: Boolean,
    val keywords: String,
    val whiteUrl: String?,
    val isWhiteLocal: Boolean,
    val isRedLocal: Boolean
) {
    /** O transporte recebe somente o descritor e as opções admitidos. A lista atual serve apenas para revogar. */
    class RemoteAction<T>(
        private val config: TranscriptionModelStore.Config,
        private val frozen: T,
        private val available: () -> List<TranscriptionModelStore.Config>,
        private val authorized: (TranscriptionModelStore.Config, T) -> Boolean
    ) {
        fun <R> dispatch(transport: (TranscriptionModelStore.Config, T) -> R): R {
            val current = TranscriptionModelStore.exactConfig(config.name, available())
            check(current != null && current.modelName == config.modelName &&
                current.copy(parameters = config.parameters, selected = config.selected) == config &&
                authorized(config, frozen)) {
                "Provedor indisponível ou credencial alterada: ${config.name}"
            }
            return transport(config, frozen)
        }
    }

    companion object {
        /** Retorna exatamente a chave validada, sem segunda leitura das preferências. */
        fun checkedKey(expected: ByteArray?, current: String): String {
            check(expected != null && current.isNotBlank() && java.security.MessageDigest.isEqual(
                expected, java.security.MessageDigest.getInstance("SHA-256").digest(current.toByteArray())
            )) { "Credencial removida ou alterada." }
            return current
        }

        /** Captura o plano com a rota resolvida; local nunca carrega URL. */
        fun capture(
            generation: Long,
            whiteId: String,
            redId: String,
            batchIds: List<String>,
            language: String,
            diarization: Boolean,
            keywords: String,
            whiteUrl: String? = null,
            redUrl: String? = null
        ): SttRunPlan {
            val whiteLocal = SttRoutePolicy.isLocalId(whiteId)
            val redLocal = SttRoutePolicy.isLocalId(redId)
            return SttRunPlan(
                generation = generation,
                whiteId = whiteId,
                redId = redId,
                batchIds = batchIds.toList(),
                language = language,
                diarization = diarization,
                keywords = keywords,
                whiteUrl = if (whiteLocal) null else whiteUrl,
                isWhiteLocal = whiteLocal,
                isRedLocal = redLocal
            )
        }
    }
}
