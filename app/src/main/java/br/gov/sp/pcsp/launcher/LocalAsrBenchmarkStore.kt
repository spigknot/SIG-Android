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

    init {
        storeDir.mkdirs()
    }

    private fun offlineFile(): File = File(storeDir, "benchmark-offline.json")

    private fun streamingFile(): File = File(storeDir, "benchmark-streaming.json")

    /** Grava a rodada offline como a mais recente e devolve o registro. */
    fun saveOffline(
        run: LocalAsrBenchmark.OfflineRun,
        nowMs: Long = System.currentTimeMillis()
    ): StoredOffline {
        val stored = StoredOffline(nowMs, run.points, run.winner, run.loadSecondsByRoute)
        writeAtomic(offlineFile(), encodeOffline(stored))
        return stored
    }

    /** Grava a rodada streaming como a mais recente e devolve o registro. */
    fun saveStreaming(
        run: LocalAsrBenchmark.StreamingRun,
        nowMs: Long = System.currentTimeMillis()
    ): StoredStreaming {
        val stored = StoredStreaming(nowMs, run.points, run.winner, run.allDelayed)
        writeAtomic(streamingFile(), encodeStreaming(stored))
        return stored
    }

    /** Última rodada offline salva; `null` se ausente ou ilegível. */
    fun loadOffline(): StoredOffline? {
        val file = offlineFile()
        if (!file.isFile) return null
        return runCatching { decodeOffline(file.readText()) }.getOrNull()
    }

    /** Última rodada streaming salva; `null` se ausente ou ilegível. */
    fun loadStreaming(): StoredStreaming? {
        val file = streamingFile()
        if (!file.isFile) return null
        return runCatching { decodeStreaming(file.readText()) }.getOrNull()
    }

    /** Apaga as duas tabelas salvas (nenhum valor de Settings é tocado). */
    fun clear() {
        offlineFile().delete()
        streamingFile().delete()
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
