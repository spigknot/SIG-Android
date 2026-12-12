package br.gov.sp.pcsp.launcher

import android.content.Context
import org.json.JSONArray

/** Persistência das escolhas STT separadas (§2): branco, vermelho e lote.
 *
 * Mesmo domínio privado de [GrokApiSettings]. Migração única e transacional a
 * partir da preferência legada bruta `transcription_model`: nunca repete em
 * `onResume`, nunca persiste o rótulo dinâmico do servidor e nunca toca nas
 * chaves de API. A validação pura de threads/migração é testável em JVM.
 */
object LocalAsrSettings {
    const val KEY_REST_ID = "stt.rest.id"
    const val KEY_STREAM_ID = "stt.stream.id"
    const val KEY_FILES_IDS = "stt.files.ids"
    const val KEY_FILES_SERIAL = "stt.files.serial"
    const val KEY_QUALCOMM_BACKEND = "stt.qualcomm.backend"
    const val KEY_QUALCOMM_THREADS = "stt.qualcomm.threads"
    const val KEY_TAGARELA_THREADS = "stt.tagarela.threads"
    const val KEY_SPLIT_VERSION = "stt.split.version"

    const val SPLIT_VERSION = 1
    const val DEFAULT_QUALCOMM_THREADS = 2
    const val DEFAULT_TAGARELA_THREADS = 4
    const val MIN_THREADS = 1
    const val MAX_THREADS = 64

    /** Estado das três escolhas independentes. */
    data class State(
        val restId: String = TranscriptionModelStore.SERVER_NAME,
        val streamId: String = TranscriptionModelStore.SERVER_NAME,
        val batchIds: List<String> = listOf(TranscriptionModelStore.SERVER_NAME)
    )

    private fun preferences() = SigApplication.appInstance.getSharedPreferences(
        "model_api_settings",
        Context.MODE_PRIVATE
    )

    /** Núcleos disponíveis ao processo no aparelho (`C` da matriz §0). */
    fun cores(): Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    /** Threads automáticas do Nemotron: `max(1, C-1)`, sem override. */
    fun nemotronThreads(cores: Int): Int = maxOf(1, cores.coerceAtLeast(1) - 1)

    /** Aviso exibido sempre que o valor escolhido supera `C`. */
    fun needsThreadWarning(value: Int, cores: Int): Boolean = value > cores.coerceAtLeast(1)

    /** Texto obrigatório do aviso de threads (§6.3), com `C` substituído. */
    fun threadWarningText(cores: Int): String =
        "Atenção: seu aparelho tem ${cores.coerceAtLeast(1)} núcleos disponíveis. " +
            "Usar mais threads pode não trazer ganho e até piorar bastante o desempenho."

    /** Aceita somente inteiro decimal em `1..64` (sem sinal, decimal ou overflow). */
    fun validateThreads(text: String): Boolean = parseThreads(text) != null

    /** Converte o campo de threads; `null` = inválido, nada deve ser gravado. */
    fun parseThreads(text: String): Int? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.any { it !in '0'..'9' }) return null
        val value = trimmed.toLongOrNull() ?: return null
        return if (value in MIN_THREADS..MAX_THREADS) value.toInt() else null
    }

    /** Threads efetivas entregues ao motor para a rota/backend escolhidos. */
    fun effectiveThreads(id: String, backend: String, stored: Int, cores: Int): Int {
        return when (id) {
            LocalAsrCatalog.N320_ID, LocalAsrCatalog.N560_ID, LocalAsrCatalog.N1120_ID ->
                nemotronThreads(cores)
            LocalAsrCatalog.QUALCOMM_ID ->
                // CPU direta ou CPU auxiliar do modo NPU: governa a parte CPU.
                stored.takeIf { it in MIN_THREADS..MAX_THREADS } ?: DEFAULT_QUALCOMM_THREADS
            LocalAsrCatalog.TAGARELA_ID ->
                stored.takeIf { it in MIN_THREADS..MAX_THREADS } ?: DEFAULT_TAGARELA_THREADS
            else -> stored.coerceIn(MIN_THREADS, MAX_THREADS)
        }
    }

    /** Migração pura (§2.3): semeia os três canais a partir do legado válido. */
    fun migrateLegacy(
        rawLegacy: String?,
        hasRest: Boolean,
        hasStream: Boolean,
        hasBatch: Boolean,
        validNames: Set<String>,
        existingRest: String? = null,
        existingStream: String? = null,
        existingBatch: List<String>? = null
    ): State {
        val server = TranscriptionModelStore.SERVER_NAME
        val seed = rawLegacy?.takeIf { it in validNames }
            ?: if (server in validNames) server else validNames.firstOrNull() ?: server
        fun preserved(has: Boolean, existing: String?): String =
            if (has) existing?.takeIf { it.isNotBlank() } ?: seed else seed
        val batch = if (hasBatch && existingBatch != null) {
            existingBatch.distinct()
        } else {
            listOf(seed)
        }
        return State(
            restId = preserved(hasRest, existingRest),
            streamId = preserved(hasStream, existingStream),
            batchIds = batch
        )
    }

    /** Nova seleção do branco sem tocar vermelho nem lote. */
    fun withRestId(state: State, id: String): State = state.copy(restId = id)

    /** Nova seleção do vermelho sem tocar branco nem lote. */
    fun withStreamId(state: State, id: String): State = state.copy(streamId = id)

    /** Remove só o ID sumido do lote, preservando a ordem dos demais. */
    fun pruneBatch(batchIds: List<String>, removedId: String): List<String> =
        batchIds.filter { it != removedId }

    /** Poda o lote para IDs ainda disponíveis, sem redirecionar para a nuvem. */
    fun pruneToAvailable(state: State, availableIds: Set<String>): State =
        state.copy(batchIds = state.batchIds.filter { it in availableIds }.distinct())

    // ---- Persistência (domínio privado compartilhado) ----

    /** Leitura bruta do estado atual, sem migrar (usada pela migração). */
    fun readStateRaw(): State {
        val prefs = preferences()
        val batchJson = prefs.getString(KEY_FILES_IDS, null)
        val batch = if (batchJson.isNullOrBlank()) {
            listOf(TranscriptionModelStore.SERVER_NAME)
        } else {
            runCatching {
                val array = JSONArray(batchJson)
                List(array.length()) { index -> array.optString(index) }
                    .filter { it.isNotBlank() }
                    .distinct()
            }.getOrDefault(listOf(TranscriptionModelStore.SERVER_NAME))
        }
        return State(
            restId = prefs.getString(KEY_REST_ID, TranscriptionModelStore.SERVER_NAME)
                ?: TranscriptionModelStore.SERVER_NAME,
            streamId = prefs.getString(KEY_STREAM_ID, TranscriptionModelStore.SERVER_NAME)
                ?: TranscriptionModelStore.SERVER_NAME,
            batchIds = batch
        )
    }

    /**
     * Migração única transacional (§2.3). Deve ser chamada antes de qualquer
     * leitura/escrita legada que normalize a seleção; idempotente depois.
     */
    fun ensureMigrated(validNames: Set<String>): State {
        val prefs = preferences()
        if (prefs.getInt(KEY_SPLIT_VERSION, 0) >= SPLIT_VERSION) return readStateRaw()
        val rawLegacy = prefs.getString(GrokApiSettings.KEY_TRANSCRIPTION_RAW, null)
        val current = readStateRaw()
        val migrated = migrateLegacy(
            rawLegacy = rawLegacy,
            hasRest = prefs.contains(KEY_REST_ID),
            hasStream = prefs.contains(KEY_STREAM_ID),
            hasBatch = prefs.contains(KEY_FILES_IDS),
            validNames = validNames,
            existingRest = current.restId,
            existingStream = current.streamId,
            existingBatch = current.batchIds
        )
        prefs.edit()
            .putString(KEY_REST_ID, migrated.restId)
            .putString(KEY_STREAM_ID, migrated.streamId)
            .putString(KEY_FILES_IDS, JSONArray(migrated.batchIds).toString())
            .putInt(KEY_SPLIT_VERSION, SPLIT_VERSION)
            .apply()
        return migrated
    }

    fun setRestId(id: String) {
        preferences().edit().putString(KEY_REST_ID, id).apply()
    }

    fun setStreamId(id: String) {
        preferences().edit().putString(KEY_STREAM_ID, id).apply()
    }

    fun setBatchIds(ids: List<String>) {
        val distinct = ids.filter { it.isNotBlank() }.distinct()
        preferences().edit().putString(KEY_FILES_IDS, JSONArray(distinct).toString()).apply()
    }

    fun batchSerial(): Boolean = preferences().getBoolean(KEY_FILES_SERIAL, true)

    fun setBatchSerial(value: Boolean) {
        preferences().edit().putBoolean(KEY_FILES_SERIAL, value).apply()
    }

    fun qualcommBackend(): String =
        preferences().getString(KEY_QUALCOMM_BACKEND, "cpu") ?: "cpu"

    fun setQualcommBackend(value: String) {
        if (value == "cpu" || value == "npu") {
            preferences().edit().putString(KEY_QUALCOMM_BACKEND, value).apply()
        }
    }

    fun qualcommThreads(): Int = preferences().getInt(KEY_QUALCOMM_THREADS, DEFAULT_QUALCOMM_THREADS)
        .takeIf { it in MIN_THREADS..MAX_THREADS } ?: DEFAULT_QUALCOMM_THREADS

    fun setQualcommThreads(value: Int): Boolean {
        if (value !in MIN_THREADS..MAX_THREADS) return false
        preferences().edit().putInt(KEY_QUALCOMM_THREADS, value).apply()
        return true
    }

    fun tagarelaThreads(): Int = preferences().getInt(KEY_TAGARELA_THREADS, DEFAULT_TAGARELA_THREADS)
        .takeIf { it in MIN_THREADS..MAX_THREADS } ?: DEFAULT_TAGARELA_THREADS

    fun setTagarelaThreads(value: Int): Boolean {
        if (value !in MIN_THREADS..MAX_THREADS) return false
        preferences().edit().putInt(KEY_TAGARELA_THREADS, value).apply()
        return true
    }
}
