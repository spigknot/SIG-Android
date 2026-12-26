package br.gov.sp.pcsp.launcher

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Persistência da tabela do benchmark local, por modo e agrupável por modelo.
 *
 * A última rodada concluída de cada modo é gravada em JSON versionado
 * (escrita atômica temporário+rename, como [LocalAsrInstallStore]); reler
 * nunca altera [LocalAsrSettings] — o valor aplicado continua decisão do
 * usuário na tabela. Pontos guardam todos os campos medidos (inclusive
 * `firstTextSeconds`/`firstTextMs`/`threads`); velocidade, RTF e percentis
 * são derivados na leitura, não serializados. Corrompido ou de outra versão
 * lê como `null`, nunca como ponto zerado.
 */
class LocalAsrBenchmarkStore(private val storeDir: File) {

    /** Rodada offline salva, com o instante da gravação. */
    data class StoredOffline(
        val savedAtMs: Long,
        val points: List<LocalAsrRecommendation.OfflinePoint>,
        val winner: LocalAsrRecommendation.Winner?,
        val loadSecondsByRoute: Map<String, Double>
    ) {
        /** Pontos agrupados por modelo (uma linha de tabela por modelo). */
        fun pointsByModel(): Map<String, List<LocalAsrRecommendation.OfflinePoint>> =
            points.groupBy { it.modelId }
    }

    /** Rodada streaming salva, com o instante da gravação. */
    data class StoredStreaming(
        val savedAtMs: Long,
        val points: List<LocalAsrRecommendation.StreamPoint>,
        val winner: LocalAsrRecommendation.Winner?,
        val allDelayed: Boolean
    ) {
        /** Pontos agrupados por modelo/variante (uma linha de tabela por modelo). */
        fun pointsByModel(): Map<String, List<LocalAsrRecommendation.StreamPoint>> =
            points.groupBy { it.modelId }
    }

    /**
     * INT-4B §5.3 — resultado guardado **por modelo e rota** com data e
     * threads. Testar um item não apaga os outros; arquivos antigos (v1) são
     * lidos e viram entradas com a data do arquivo.
     */
    data class OfflineEntry(
        val routeId: String,
        val modelId: String,
        val savedAtMs: Long,
        val points: List<LocalAsrRecommendation.OfflinePoint>,
        val loadSecondsByRoute: Map<String, Double> = emptyMap(),
        val incomplete: Boolean = false,
        val incompleteReason: String = "",
    )

    data class StreamingEntry(
        val routeId: String,
        val modelId: String,
        val savedAtMs: Long,
        val points: List<LocalAsrRecommendation.StreamPoint>,
        val allDelayed: Boolean = false,
        val incomplete: Boolean = false,
        val incompleteReason: String = "",
    )

    init {
        storeDir.mkdirs()
    }

    private fun offlineFile(): File = File(storeDir, "benchmark-offline.json")

    private fun streamingFile(): File = File(storeDir, "benchmark-streaming.json")

    private fun offlineEntriesFile(): File = File(storeDir, "benchmark-offline-entries.json")

    private fun streamingEntriesFile(): File = File(storeDir, "benchmark-streaming-entries.json")

    /**
     * Grava a rodada offline como a mais recente por **rota** (merge), sem
     * apagar resultados de rotas que não foram testadas agora.
     */
    fun saveOffline(
        run: LocalAsrBenchmark.OfflineRun,
        nowMs: Long = System.currentTimeMillis()
    ): StoredOffline {
        val novas = run.points.groupBy { it.routeId }.map { (routeId, pontos) ->
            OfflineEntry(
                routeId = routeId,
                modelId = pontos.first().modelId,
                savedAtMs = nowMs,
                points = pontos,
                loadSecondsByRoute = run.loadSecondsByRoute
                    .filterKeys { it == routeId },
                incomplete = routeId in run.incompleteRoutes,
                incompleteReason = run.incompleteRoutes[routeId].orEmpty(),
            )
        }
        saveOfflineEntries(novas)
        val stored = StoredOffline(nowMs, run.points, run.winner, run.loadSecondsByRoute)
        // O arquivo v1 continua sendo escrito para leitores antigos (e para uma
        // rodada vazia, que não gera entrada por rota).
        writeAtomic(offlineFile(), encodeOffline(stored))
        return stored
    }

    /** Grava a rodada streaming como a mais recente por rota (merge). */
    fun saveStreaming(
        run: LocalAsrBenchmark.StreamingRun,
        nowMs: Long = System.currentTimeMillis()
    ): StoredStreaming {
        val novas = run.points.groupBy { it.routeId }.map { (routeId, pontos) ->
            StreamingEntry(
                routeId = routeId,
                modelId = pontos.first().modelId,
                savedAtMs = nowMs,
                points = pontos,
                allDelayed = run.allDelayed,
                incomplete = routeId in run.incompleteRoutes,
                incompleteReason = run.incompleteRoutes[routeId].orEmpty(),
            )
        }
        saveStreamingEntries(novas)
        val stored = StoredStreaming(nowMs, run.points, run.winner, run.allDelayed)
        writeAtomic(streamingFile(), encodeStreaming(stored))
        return stored
    }

    /**
     * Merge das entradas: resultado incompleto **não** substitui uma entrada
     * completa da mesma rota (INT-4B §5.4).
     */
    fun saveOfflineEntries(novas: List<OfflineEntry>) {
        val merged = LinkedHashMap<String, OfflineEntry>()
        for (e in loadOfflineEntries()) merged[e.routeId] = e
        for (nova in novas) {
            val atual = merged[nova.routeId]
            if (atual != null && !atual.incomplete && nova.incomplete) continue
            merged[nova.routeId] = nova
        }
        writeAtomic(offlineEntriesFile(), encodeOfflineEntries(merged.values.toList()))
    }

    fun saveStreamingEntries(novas: List<StreamingEntry>) {
        val merged = LinkedHashMap<String, StreamingEntry>()
        for (e in loadStreamingEntries()) merged[e.routeId] = e
        for (nova in novas) {
            val atual = merged[nova.routeId]
            if (atual != null && !atual.incomplete && nova.incomplete) continue
            merged[nova.routeId] = nova
        }
        writeAtomic(streamingEntriesFile(), encodeStreamingEntries(merged.values.toList()))
    }

    /** Última rodada offline salva; `null` se ausente ou ilegível. */
    fun loadOffline(): StoredOffline? {
        val entries = loadOfflineEntries()
        if (entries.isNotEmpty()) {
            val points = entries.flatMap { it.points }
            val load = entries.flatMap { it.loadSecondsByRoute.entries }.associate { it.key to it.value }
            val incomplete = entries.filter { it.incomplete }.associate { it.routeId to it.incompleteReason }
            return StoredOffline(
                savedAtMs = entries.maxOf { it.savedAtMs },
                points = points,
                winner = LocalAsrRecommendation.compareOffline(points),
                loadSecondsByRoute = load,
            )
        }
        val file = offlineFile()
        if (!file.isFile) return null
        return runCatching { decodeOffline(file.readText()) }.getOrNull()
    }

    /** Última rodada streaming salva; `null` se ausente ou ilegível. */
    fun loadStreaming(): StoredStreaming? {
        val entries = loadStreamingEntries()
        if (entries.isNotEmpty()) {
            val points = entries.flatMap { it.points }
            val validPoints = points.filter { it.valid }
            val allDelayed = validPoints.isNotEmpty() && validPoints.none { it.apto }
            return StoredStreaming(
                savedAtMs = entries.maxOf { it.savedAtMs },
                points = points,
                winner = LocalAsrRecommendation.compareStreaming(points),
                allDelayed = allDelayed,
            )
        }
        val file = streamingFile()
        if (!file.isFile) return null
        return runCatching { decodeStreaming(file.readText()) }.getOrNull()
    }

    /** Entradas offline por rota: arquivo novo (v2) ou arquivo antigo (v1). */
    fun loadOfflineEntries(): List<OfflineEntry> {
        val file = offlineEntriesFile()
        if (file.isFile) {
            val decoded = runCatching { decodeOfflineEntries(file.readText()) }.getOrNull()
            if (decoded != null) return decoded
        }
        val legado = offlineFile().takeIf { it.isFile }?.let {
            runCatching { decodeOffline(it.readText()) }.getOrNull()
        } ?: return emptyList()
        return legado.points.groupBy { it.routeId }.map { (routeId, pontos) ->
            OfflineEntry(
                routeId = routeId,
                modelId = pontos.first().modelId,
                savedAtMs = legado.savedAtMs,
                points = pontos,
                loadSecondsByRoute = legado.loadSecondsByRoute.filterKeys { it == routeId },
            )
        }
    }

    /** Entradas streaming por rota: arquivo novo (v2) ou arquivo antigo (v1). */
    fun loadStreamingEntries(): List<StreamingEntry> {
        val file = streamingEntriesFile()
        if (file.isFile) {
            val decoded = runCatching { decodeStreamingEntries(file.readText()) }.getOrNull()
            if (decoded != null) return decoded
        }
        val legado = streamingFile().takeIf { it.isFile }?.let {
            runCatching { decodeStreaming(it.readText()) }.getOrNull()
        } ?: return emptyList()
        return legado.points.groupBy { it.routeId }.map { (routeId, pontos) ->
            StreamingEntry(
                routeId = routeId,
                modelId = pontos.first().modelId,
                savedAtMs = legado.savedAtMs,
                points = pontos,
                allDelayed = legado.allDelayed,
            )
        }
    }

    /** Apaga as tabelas salvas (nenhum valor de Settings é tocado). */
    fun clear() {
        offlineFile().delete()
        streamingFile().delete()
        offlineEntriesFile().delete()
        streamingEntriesFile().delete()
    }

    private fun writeAtomic(target: File, payload: String) {
        storeDir.mkdirs()
        val tmp = File(storeDir, target.name + ".tmp")
        tmp.writeText(payload)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        private const val VERSION = 1

        /** Serializa a rodada offline (puro, testável sem Android). */
        fun encodeOffline(stored: StoredOffline): String {
            val points = JSONArray()
            for (point in stored.points) {
                points.put(
                    JSONObject()
                        .put("routeId", point.routeId)
                        .put("modelId", point.modelId)
                        .put("backend", point.backend)
                        .put("threads", point.threads)
                        .put("computeSeconds", point.computeSeconds)
                        .put("audioSeconds", point.audioSeconds)
                        .put("firstTextSeconds", point.firstTextSeconds ?: JSONObject.NULL)
                        .put("valid", point.valid)
                        .put("error", point.error)
                )
            }
            val loadSeconds = JSONObject()
            for ((routeId, seconds) in stored.loadSecondsByRoute) {
                loadSeconds.put(routeId, seconds)
            }
            return JSONObject()
                .put("version", VERSION)
                .put("kind", "offline")
                .put("savedAtMs", stored.savedAtMs)
                .put("points", points)
                .put("winner", encodeWinner(stored.winner))
                .put("loadSecondsByRoute", loadSeconds)
                .toString()
        }

        /** Serializa a rodada streaming (puro, testável sem Android). */
        fun encodeStreaming(stored: StoredStreaming): String {
            val points = JSONArray()
            for (point in stored.points) {
                val bursts = JSONArray()
                for (burst in point.burstsMs) bursts.put(burst)
                points.put(
                    JSONObject()
                        .put("routeId", point.routeId)
                        .put("modelId", point.modelId)
                        .put("chunkMs", point.chunkMs)
                        .put("threads", point.threads)
                        .put("burstsMs", bursts)
                        .put("firstPreviewMs", point.firstPreviewMs ?: JSONObject.NULL)
                        .put("firstTextMs", point.firstTextMs ?: JSONObject.NULL)
                        .put("finishMs", point.finishMs)
                        .put("finishComputeMs", point.finishComputeMs)
                        .put("audioSeconds", point.audioSeconds)
                        .put("valid", point.valid)
                        .put("error", point.error)
                )
            }
            return JSONObject()
                .put("version", VERSION)
                .put("kind", "streaming")
                .put("savedAtMs", stored.savedAtMs)
                .put("points", points)
                .put("winner", encodeWinner(stored.winner))
                .put("allDelayed", stored.allDelayed)
                .toString()
        }

        /** Lê a rodada offline; versão/tipo divergentes viram exceção aqui. */
        fun decodeOffline(jsonText: String): StoredOffline {
            val json = JSONObject(jsonText)
            require(json.optInt("version") == VERSION && json.optString("kind") == "offline") {
                "benchmark offline salvo em formato desconhecido"
            }
            val array = json.optJSONArray("points") ?: JSONArray()
            val points = List(array.length()) { index ->
                val point = array.getJSONObject(index)
                LocalAsrRecommendation.OfflinePoint(
                    routeId = point.optString("routeId"),
                    modelId = point.optString("modelId"),
                    backend = point.optString("backend"),
                    threads = point.optInt("threads"),
                    computeSeconds = point.optDouble("computeSeconds"),
                    audioSeconds = point.optDouble("audioSeconds"),
                    valid = point.optBoolean("valid"),
                    error = point.optString("error"),
                    firstTextSeconds = point.optionalDouble("firstTextSeconds")
                )
            }
            val loadJson = json.optJSONObject("loadSecondsByRoute") ?: JSONObject()
            val loadSeconds = mutableMapOf<String, Double>()
            for (routeId in loadJson.keys()) {
                loadSeconds[routeId] = loadJson.optDouble(routeId)
            }
            return StoredOffline(
                savedAtMs = json.optLong("savedAtMs"),
                points = points,
                winner = decodeWinner(json),
                loadSecondsByRoute = loadSeconds
            )
        }

        /** Lê a rodada streaming; versão/tipo divergentes viram exceção aqui. */
        fun decodeStreaming(jsonText: String): StoredStreaming {
            val json = JSONObject(jsonText)
            require(json.optInt("version") == VERSION && json.optString("kind") == "streaming") {
                "benchmark streaming salvo em formato desconhecido"
            }
            val array = json.optJSONArray("points") ?: JSONArray()
            val points = List(array.length()) { index ->
                val point = array.getJSONObject(index)
                val burstsJson = point.optJSONArray("burstsMs") ?: JSONArray()
                val bursts = List(burstsJson.length()) { burstsJson.optDouble(it) }
                LocalAsrRecommendation.StreamPoint(
                    routeId = point.optString("routeId"),
                    modelId = point.optString("modelId"),
                    chunkMs = point.optInt("chunkMs"),
                    burstsMs = bursts,
                    firstPreviewMs = point.optionalDouble("firstPreviewMs"),
                    finishMs = point.optDouble("finishMs"),
                    valid = point.optBoolean("valid"),
                    error = point.optString("error"),
                    threads = point.optInt("threads"),
                    firstTextMs = point.optionalDouble("firstTextMs"),
                    audioSeconds = point.optDouble("audioSeconds"),
                    finishComputeMs = point.optDouble("finishComputeMs")
                )
            }
            return StoredStreaming(
                savedAtMs = json.optLong("savedAtMs"),
                points = points,
                winner = decodeWinner(json),
                allDelayed = json.optBoolean("allDelayed")
            )
        }

        /** Serializa as entradas offline (v2, por rota). */
        fun encodeOfflineEntries(entries: List<OfflineEntry>): String {
            val array = JSONArray()
            for (entry in entries) {
                val points = JSONArray()
                for (point in entry.points) {
                    points.put(
                        JSONObject()
                            .put("routeId", point.routeId)
                            .put("modelId", point.modelId)
                            .put("backend", point.backend)
                            .put("threads", point.threads)
                            .put("computeSeconds", point.computeSeconds)
                            .put("audioSeconds", point.audioSeconds)
                            .put("firstTextSeconds", point.firstTextSeconds ?: JSONObject.NULL)
                            .put("valid", point.valid)
                            .put("error", point.error)
                    )
                }
                val load = JSONObject()
                for ((routeId, seconds) in entry.loadSecondsByRoute) load.put(routeId, seconds)
                array.put(
                    JSONObject()
                        .put("routeId", entry.routeId)
                        .put("modelId", entry.modelId)
                        .put("savedAtMs", entry.savedAtMs)
                        .put("points", points)
                        .put("loadSecondsByRoute", load)
                        .put("incomplete", entry.incomplete)
                        .put("incompleteReason", entry.incompleteReason)
                )
            }
            return JSONObject()
                .put("version", 2)
                .put("kind", "offline-entries")
                .put("entries", array)
                .toString()
        }

        fun decodeOfflineEntries(jsonText: String): List<OfflineEntry> {
            val json = JSONObject(jsonText)
            require(json.optInt("version") == 2 && json.optString("kind") == "offline-entries") {
                "benchmark offline por rota em formato desconhecido"
            }
            val array = json.optJSONArray("entries") ?: JSONArray()
            return List(array.length()) { index ->
                val entry = array.getJSONObject(index)
                val pointsJson = entry.optJSONArray("points") ?: JSONArray()
                val points = List(pointsJson.length()) { p ->
                    val point = pointsJson.getJSONObject(p)
                    LocalAsrRecommendation.OfflinePoint(
                        routeId = point.optString("routeId"),
                        modelId = point.optString("modelId"),
                        backend = point.optString("backend"),
                        threads = point.optInt("threads"),
                        computeSeconds = point.optDouble("computeSeconds"),
                        audioSeconds = point.optDouble("audioSeconds"),
                        valid = point.optBoolean("valid"),
                        error = point.optString("error"),
                        firstTextSeconds = point.optionalDouble("firstTextSeconds")
                    )
                }
                val loadJson = entry.optJSONObject("loadSecondsByRoute") ?: JSONObject()
                val load = mutableMapOf<String, Double>()
                for (routeId in loadJson.keys()) load[routeId] = loadJson.optDouble(routeId)
                OfflineEntry(
                    routeId = entry.optString("routeId"),
                    modelId = entry.optString("modelId"),
                    savedAtMs = entry.optLong("savedAtMs"),
                    points = points,
                    loadSecondsByRoute = load,
                    incomplete = entry.optBoolean("incomplete"),
                    incompleteReason = entry.optString("incompleteReason"),
                )
            }
        }

        /** Serializa as entradas streaming (v2, por rota). */
        fun encodeStreamingEntries(entries: List<StreamingEntry>): String {
            val array = JSONArray()
            for (entry in entries) {
                val points = JSONArray()
                for (point in entry.points) {
                    val bursts = JSONArray()
                    for (burst in point.burstsMs) bursts.put(burst)
                    points.put(
                        JSONObject()
                            .put("routeId", point.routeId)
                            .put("modelId", point.modelId)
                            .put("chunkMs", point.chunkMs)
                            .put("threads", point.threads)
                            .put("burstsMs", bursts)
                            .put("firstPreviewMs", point.firstPreviewMs ?: JSONObject.NULL)
                            .put("firstTextMs", point.firstTextMs ?: JSONObject.NULL)
                            .put("finishMs", point.finishMs)
                            .put("finishComputeMs", point.finishComputeMs)
                            .put("audioSeconds", point.audioSeconds)
                            .put("valid", point.valid)
                            .put("error", point.error)
                    )
                }
                array.put(
                    JSONObject()
                        .put("routeId", entry.routeId)
                        .put("modelId", entry.modelId)
                        .put("savedAtMs", entry.savedAtMs)
                        .put("points", points)
                        .put("allDelayed", entry.allDelayed)
                        .put("incomplete", entry.incomplete)
                        .put("incompleteReason", entry.incompleteReason)
                )
            }
            return JSONObject()
                .put("version", 2)
                .put("kind", "streaming-entries")
                .put("entries", array)
                .toString()
        }

        fun decodeStreamingEntries(jsonText: String): List<StreamingEntry> {
            val json = JSONObject(jsonText)
            require(json.optInt("version") == 2 && json.optString("kind") == "streaming-entries") {
                "benchmark streaming por rota em formato desconhecido"
            }
            val array = json.optJSONArray("entries") ?: JSONArray()
            return List(array.length()) { index ->
                val entry = array.getJSONObject(index)
                val pointsJson = entry.optJSONArray("points") ?: JSONArray()
                val points = List(pointsJson.length()) { p ->
                    val point = pointsJson.getJSONObject(p)
                    val burstsJson = point.optJSONArray("burstsMs") ?: JSONArray()
                    val bursts = List(burstsJson.length()) { burstsJson.optDouble(it) }
                    LocalAsrRecommendation.StreamPoint(
                        routeId = point.optString("routeId"),
                        modelId = point.optString("modelId"),
                        chunkMs = point.optInt("chunkMs"),
                        burstsMs = bursts,
                        firstPreviewMs = point.optionalDouble("firstPreviewMs"),
                        finishMs = point.optDouble("finishMs"),
                        valid = point.optBoolean("valid"),
                        error = point.optString("error"),
                        threads = point.optInt("threads"),
                        firstTextMs = point.optionalDouble("firstTextMs"),
                        audioSeconds = point.optDouble("audioSeconds"),
                        finishComputeMs = point.optDouble("finishComputeMs")
                    )
                }
                StreamingEntry(
                    routeId = entry.optString("routeId"),
                    modelId = entry.optString("modelId"),
                    savedAtMs = entry.optLong("savedAtMs"),
                    points = points,
                    allDelayed = entry.optBoolean("allDelayed"),
                    incomplete = entry.optBoolean("incomplete"),
                    incompleteReason = entry.optString("incompleteReason"),
                )
            }
        }

        private fun encodeWinner(winner: LocalAsrRecommendation.Winner?): Any =
            winner?.let {
                JSONObject()
                    .put("routeId", it.routeId)
                    .put("modelId", it.modelId)
                    .put("backend", it.backend)
                    .put("threads", it.threads ?: JSONObject.NULL)
                    .put("label", it.label)
            } ?: JSONObject.NULL

        private fun decodeWinner(json: JSONObject): LocalAsrRecommendation.Winner? {
            if (json.isNull("winner")) return null
            val winner = json.optJSONObject("winner") ?: return null
            return LocalAsrRecommendation.Winner(
                routeId = winner.optString("routeId"),
                modelId = winner.optString("modelId"),
                backend = winner.optString("backend"),
                threads = winner.optionalInt("threads"),
                label = winner.optString("label")
            )
        }

        private fun JSONObject.optionalDouble(name: String): Double? =
            if (isNull(name) || !has(name)) null else optDouble(name)

        private fun JSONObject.optionalInt(name: String): Int? =
            if (isNull(name) || !has(name)) null else optInt(name)
    }
}
