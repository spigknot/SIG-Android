package br.gov.sp.pcsp.launcher

import android.content.Context
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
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
    const val KEY_QUALCOMM_CPU_THREADS = "stt.qualcomm.cpu.threads"
    const val KEY_QUALCOMM_NPU_THREADS = "stt.qualcomm.npu.threads"
    const val KEY_TAGARELA_THREADS = "stt.tagarela.threads"
    const val KEY_PARAKEET_PTBR_30S_THREADS = "stt.parakeet-ptbr-30s.threads"
    const val KEY_NEMOTRON_THREADS_PREFIX = "stt.nemotron."
    const val KEY_SPLIT_VERSION = "stt.split.version"

    /** INT-1 §2/§3.5 — rota escolhida por modelo do Whisper: `stt.whisper.<modelo>.route`. */
    const val KEY_WHISPER_ROUTE_PREFIX = "stt.whisper."
    const val KEY_WHISPER_ROUTE_SUFFIX = ".route"
    /** INT-1 §2/§3.5 — "Streaming emulado" (default `true`, decisão do §2). */
    const val KEY_WHISPER_EMULATED = "stt.whisper.emulated"
    const val WHISPER_EMULATED_DEFAULT = true
    /** INT-5 §4 — versão própria da migração única das preferências antigas do Whisper. */
    const val KEY_WHISPER_MIGRATION_VERSION = "stt.whisper.migration.version"
    const val WHISPER_MIGRATION_VERSION = 1

    // v2: separação Parakeet CPU/NPU — quem já estava em v1 com o ID legado
    // `local.qualcomm` precisa remigrar para `local.qualcomm-cpu`/`-npu`.
    const val SPLIT_VERSION = 2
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

    /** Threads padrão de todos os modelos locais no Android: `max(1, C - 1)`. */
    fun defaultThreads(cores: Int = cores()): Int = maxOf(1, cores.coerceAtLeast(1) - 1)

    /** Threads automáticas do Nemotron: `max(1, C-1)` quando não há override. */
    fun nemotronThreads(cores: Int): Int = defaultThreads(cores)

    /** É uma variante Nemotron (320/560/1120) com threads manuais próprias? */
    fun isNemotronRoute(routeId: String): Boolean = routeId in setOf(
        LocalAsrCatalog.N320_ID, LocalAsrCatalog.N560_ID, LocalAsrCatalog.N1120_ID
    )

    private fun nemotronThreadsKey(modelId: String): String =
        KEY_NEMOTRON_THREADS_PREFIX + modelId + ".threads"

    /**
     * Threads efetivas da variante Nemotron (pura): o manual salvo por modelo
     * (`stored` em 1..64) vence; ausente/inválido volta ao automático `C-1`
     * daquela variante. `stored` nulo ou <= 0 significa "automático".
     */
    fun effectiveNemotronThreads(modelId: String, cores: Int, stored: Int?): Int =
        stored?.takeIf { it in MIN_THREADS..MAX_THREADS } ?: nemotronThreads(cores)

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
                // Manual por variante quando o chamador passou o stored dela;
                // stored fora de 1..64 (ex.: 0) = automático C-1 da variante.
                effectiveNemotronThreads(
                    id, cores, stored.takeIf { it in MIN_THREADS..MAX_THREADS }
                )
            LocalAsrCatalog.QUALCOMM_ID, LocalAsrCatalog.QUALCOMM_CPU_ID,
            LocalAsrCatalog.QUALCOMM_NPU_ID ->
                // CPU direta ou CPU auxiliar do modo NPU: governa a parte CPU.
                stored.takeIf { it in MIN_THREADS..MAX_THREADS } ?: defaultThreads(cores)
            LocalAsrCatalog.TAGARELA_ID ->
                stored.takeIf { it in MIN_THREADS..MAX_THREADS } ?: defaultThreads(cores)
            LocalAsrCatalog.PARAKEET_PTBR_30S_ID ->
                stored.takeIf { it in MIN_THREADS..MAX_THREADS } ?: defaultThreads(cores)
            else -> stored.coerceIn(MIN_THREADS, MAX_THREADS)
        }
    }

    /**
     * Migração pura (§2.3): semeia os três canais a partir do legado válido.
     * O ID legado `local.qualcomm` vira `local.qualcomm-cpu`/`-npu` conforme
     * [legacyQualcommBackend] (mapeado antes da validação em [validNames],
     * que já não contém o legado), em seed, canais preservados e lote.
     */
    fun migrateLegacy(
        rawLegacy: String?,
        hasRest: Boolean,
        hasStream: Boolean,
        hasBatch: Boolean,
        validNames: Set<String>,
        existingRest: String? = null,
        existingStream: String? = null,
        existingBatch: List<String>? = null,
        legacyQualcommBackend: String = "cpu"
    ): State {
        fun mapId(id: String): String =
            LocalAsrCatalog.migratedQualcommId(id, legacyQualcommBackend)
        val server = TranscriptionModelStore.SERVER_NAME
        val seed = rawLegacy?.let(::mapId)?.takeIf { it in validNames }
            ?: if (server in validNames) server else validNames.firstOrNull() ?: server
        fun preserved(has: Boolean, existing: String?): String =
            if (has) existing?.let(::mapId)?.takeIf { it.isNotBlank() } ?: seed else seed
        val batch = if (hasBatch && existingBatch != null) {
            existingBatch.map(::mapId).distinct()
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

    /**
     * Leitura bruta do estado atual, sem migrar (usada pela migração).
     * O ID legado `local.qualcomm` é normalizado na leitura (idempotente)
     * para o ID separado do backend salvo — quem lê nunca recebe o legado.
     */
    fun readStateRaw(): State {
        val prefs = preferences()
        val legacyBackend = prefs.getString(KEY_QUALCOMM_BACKEND, "cpu") ?: "cpu"
        fun mapId(id: String): String =
            LocalAsrCatalog.migratedQualcommId(id, legacyBackend)
        val batchJson = prefs.getString(KEY_FILES_IDS, null)
        val batch = if (batchJson.isNullOrBlank()) {
            listOf(TranscriptionModelStore.SERVER_NAME)
        } else {
            runCatching {
                val array = JSONArray(batchJson)
                List(array.length()) { index -> array.optString(index) }
                    .filter { it.isNotBlank() }
                    .map(::mapId)
                    .distinct()
            }.getOrDefault(listOf(TranscriptionModelStore.SERVER_NAME))
        }
        return State(
            restId = mapId(
                prefs.getString(KEY_REST_ID, TranscriptionModelStore.SERVER_NAME)
                    ?: TranscriptionModelStore.SERVER_NAME
            ),
            streamId = mapId(
                prefs.getString(KEY_STREAM_ID, TranscriptionModelStore.SERVER_NAME)
                    ?: TranscriptionModelStore.SERVER_NAME
            ),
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
            existingBatch = current.batchIds,
            legacyQualcommBackend = prefs.getString(KEY_QUALCOMM_BACKEND, "cpu") ?: "cpu"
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

    fun qualcommThreads(): Int {
        val prefs = preferences()
        val stored = if (prefs.contains(KEY_QUALCOMM_THREADS)) prefs.getInt(KEY_QUALCOMM_THREADS, 0) else null
        return stored?.takeIf { it in MIN_THREADS..MAX_THREADS } ?: defaultThreads(cores())
    }

    fun setQualcommThreads(value: Int): Boolean {
        if (value !in MIN_THREADS..MAX_THREADS) return false
        preferences().edit().putInt(KEY_QUALCOMM_THREADS, value).apply()
        return true
    }

    /**
     * Resolução pura CPU/NPU independentes: variante válida vence; senão a
     * preferência legada compartilhada; senão o padrão do aparelho (`C - 1`).
     */
    fun resolveQualcommThreads(variantStored: Int?, legacyStored: Int?, cores: Int = cores()): Int =
        variantStored?.takeIf { it in MIN_THREADS..MAX_THREADS }
            ?: legacyStored?.takeIf { it in MIN_THREADS..MAX_THREADS }
            ?: defaultThreads(cores)

    fun qualcommThreadsFor(backend: String): Int {
        val key = when (backend) {
            "npu" -> KEY_QUALCOMM_NPU_THREADS
            "cpu" -> KEY_QUALCOMM_CPU_THREADS
            else -> return qualcommThreads()
        }
        val prefs = preferences()
        val variant = if (prefs.contains(key)) prefs.getInt(key, 0) else null
        val legacy = if (prefs.contains(KEY_QUALCOMM_THREADS)) prefs.getInt(KEY_QUALCOMM_THREADS, 0) else null
        return resolveQualcommThreads(variant, legacy, cores())
    }

    /** Grava só a variante; `false` = nada gravado (backend/valor inválido). */
    fun setQualcommThreadsFor(backend: String, value: Int): Boolean {
        if (value !in MIN_THREADS..MAX_THREADS) return false
        val key = when (backend) {
            "npu" -> KEY_QUALCOMM_NPU_THREADS
            "cpu" -> KEY_QUALCOMM_CPU_THREADS
            else -> return false
        }
        preferences().edit().putInt(key, value).apply()
        return true
    }

    fun tagarelaThreads(): Int {
        val prefs = preferences()
        val stored = if (prefs.contains(KEY_TAGARELA_THREADS)) prefs.getInt(KEY_TAGARELA_THREADS, 0) else null
        return stored?.takeIf { it in MIN_THREADS..MAX_THREADS } ?: defaultThreads(cores())
    }

    fun setTagarelaThreads(value: Int): Boolean {
        if (value !in MIN_THREADS..MAX_THREADS) return false
        preferences().edit().putInt(KEY_TAGARELA_THREADS, value).apply()
        return true
    }

    /** Threads do Parakeet PT-BR 30s (ORT): padrao `C-1` sem override. */
    fun parakeetPtBr30sThreads(): Int {
        val prefs = preferences()
        val stored = if (prefs.contains(KEY_PARAKEET_PTBR_30S_THREADS)) {
            prefs.getInt(KEY_PARAKEET_PTBR_30S_THREADS, 0)
        } else {
            null
        }
        return stored?.takeIf { it in MIN_THREADS..MAX_THREADS } ?: defaultThreads(cores())
    }

    fun setParakeetPtBr30sThreads(value: Int): Boolean {
        if (value !in MIN_THREADS..MAX_THREADS) return false
        preferences().edit().putInt(KEY_PARAKEET_PTBR_30S_THREADS, value).apply()
        return true
    }

    // ---- Threads manuais do Nemotron, por variante (320/560/1120) ----

    /** Manual salvo da variante; `null` = automático (`C-1`) daquela variante. */
    fun nemotronThreadsStored(modelId: String): Int? {
        if (!isNemotronRoute(modelId)) return null
        return preferences().getInt(nemotronThreadsKey(modelId), 0)
            .takeIf { it in MIN_THREADS..MAX_THREADS }
    }

    /** Grava o manual da variante; `false` = nada gravado (variante/valor inválido). */
    fun setNemotronThreads(modelId: String, value: Int): Boolean {
        if (!isNemotronRoute(modelId) || value !in MIN_THREADS..MAX_THREADS) return false
        preferences().edit().putInt(nemotronThreadsKey(modelId), value).apply()
        return true
    }

    /** Remove o manual da variante: volta ao automático `C-1` dela. */
    fun clearNemotronThreads(modelId: String): Boolean {
        if (!isNemotronRoute(modelId)) return false
        preferences().edit().remove(nemotronThreadsKey(modelId)).apply()
        return true
    }

    /**
     * Threads efetivas da rota Nemotron lendo o manual salvo dela.
     * Substitui `nemotronThreads(cores())` nos chamadores com a rota em escopo.
     */
    fun nemotronThreads(routeId: String): Int =
        effectiveNemotronThreads(routeId, cores(), nemotronThreadsStored(routeId))

    // ---- INT-1 §3.5 — Whisper local: rota por modelo e "Streaming emulado" ----

    /** Chave estável da rota do [model] (`stt.whisper.<modelo>.route`). */
    fun whisperRouteKey(model: WhisperLocalModel): String =
        KEY_WHISPER_ROUTE_PREFIX + model.key + KEY_WHISPER_ROUTE_SUFFIX

    /** Converte o valor gravado no id conhecido de rota; inválido/ausente = `null`. */
    fun parseWhisperRoute(raw: String?): PreviewBlockRoute? =
        PreviewBlockRoute.entries.firstOrNull { it.id == raw }

    /**
     * Rota gravada do modelo, como texto cru (para a regra pura distinguir
     * "não escolhida" de "gravada e inválida"). `null` = nenhuma escolha.
     */
    fun whisperRouteId(model: WhisperLocalModel): String? =
        preferences().getString(whisperRouteKey(model), null)

    /** Rota conhecida gravada do modelo; `null` se ausente ou não reconhecida. */
    fun whisperRoute(model: WhisperLocalModel): PreviewBlockRoute? =
        parseWhisperRoute(whisperRouteId(model))

    /**
     * Grava a rota do modelo; `null` apaga a escolha. Valor fora das quatro
     * rotas é recusado (nada gravado) — nunca elege outra rota.
     */
    fun setWhisperRoute(model: WhisperLocalModel, routeId: String?): Boolean {
        val prefs = preferences()
        if (routeId == null) {
            prefs.edit().remove(whisperRouteKey(model)).apply()
            return true
        }
        if (parseWhisperRoute(routeId) == null) return false
        prefs.edit().putString(whisperRouteKey(model), routeId).apply()
        return true
    }

    /** Preferência efetiva do "Streaming emulado": ausente = default `true`. */
    fun whisperEmulated(stored: Boolean?): Boolean = stored ?: WHISPER_EMULATED_DEFAULT

    /** Valor gravado do "Streaming emulado"; `null` = ausente (vale o default). */
    fun whisperEmulatedStored(): Boolean? {
        val prefs = preferences()
        return if (prefs.contains(KEY_WHISPER_EMULATED)) {
            prefs.getBoolean(KEY_WHISPER_EMULATED, WHISPER_EMULATED_DEFAULT)
        } else {
            null
        }
    }

    /** Valor efetivo lido das preferências (default `true`). */
    fun whisperEmulated(): Boolean = whisperEmulated(whisperEmulatedStored())

    fun setWhisperEmulated(value: Boolean) {
        preferences().edit().putBoolean(KEY_WHISPER_EMULATED, value).apply()
    }

    /** INT-3 §3.1 — wrappers da tela de Configurações (chamada validada). */
    fun selectWhisperRoute(model: WhisperLocalModel, routeId: String?): Boolean =
        setWhisperRoute(model, routeId)

    fun selectWhisperEmulated(value: Boolean) {
        setWhisperEmulated(value)
    }

    // ---- INT-5 §4 — migração única das preferências antigas do Whisper ----

    /** Versão da migração já gravada (`0` = nunca rodou). */
    fun whisperMigrationVersion(): Int =
        preferences().getInt(KEY_WHISPER_MIGRATION_VERSION, 0)

    /** Valor gravado do seletor branco; `null` = nunca escolhido na tela nova. */
    fun restIdStored(): String? =
        if (preferences().contains(KEY_REST_ID)) preferences().getString(KEY_REST_ID, null) else null

    /** Valor gravado do seletor vermelho; `null` = nunca escolhido na tela nova. */
    fun streamIdStored(): String? =
        if (preferences().contains(KEY_STREAM_ID)) preferences().getString(KEY_STREAM_ID, null) else null

    /**
     * INT-5 §4 — aplica o plano da migração **uma vez**: grava só o que ainda
     * falta (rotas, modo emulado e os dois seletores) e marca a versão no mesmo
     * `apply`. Nunca sobrescreve escolha nova; devolve quantas chaves gravou.
     * O arquivo antigo `whisper` não é tocado.
     */
    fun applyWhisperMigration(plan: WhisperMigrationPlan): Int {
        val prefs = preferences()
        val editor = prefs.edit()
        var writes = 0
        for ((key, routeId) in plan.routes) {
            val model = WhisperLocalModel.fromKey(key) ?: continue
            if (parseWhisperRoute(routeId) == null) continue
            editor.putString(whisperRouteKey(model), routeId)
            writes++
        }
        plan.emulated?.let {
            editor.putBoolean(KEY_WHISPER_EMULATED, it)
            writes++
        }
        plan.restId?.let {
            editor.putString(KEY_REST_ID, it)
            writes++
        }
        plan.streamId?.let {
            editor.putString(KEY_STREAM_ID, it)
            writes++
        }
        editor.putInt(KEY_WHISPER_MIGRATION_VERSION, WHISPER_MIGRATION_VERSION)
        editor.apply()
        return writes
    }
}
