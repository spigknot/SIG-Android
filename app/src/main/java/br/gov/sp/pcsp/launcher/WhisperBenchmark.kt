package br.gov.sp.pcsp.launcher

import android.content.Context
import android.os.Build
import android.os.PowerManager
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import java.io.File

/**
 * INT-4B §5.2 — **benchmark do Whisper** com os motores do produto.
 *
 * Offline usa `WhisperOfflineEngines.open` (mesmo motor de arquivo por rota,
 * com as threads do ponto); streaming usa o **decodificador da sessão ao vivo**
 * (o mesmo de `WhisperLiveSessions.open`) sobre um bloco de 20 s montado com a
 * amostra repetida, na mesma regra de contexto do produto. Um aquecimento e uma
 * medida por ponto de threads. A rota gravada nunca é alterada.
 *
 * Limites: 3 min por rota; térmica grave (`THERMAL_STATUS_SEVERE` ou acima)
 * para; cancelamento do usuário para. O que foi medido fica guardado e a rota
 * é marcada como incompleta.
 */
object WhisperBenchmark {

    data class OfflineRouteRun(
        val points: List<LocalAsrRecommendation.OfflinePoint>,
        val loadSeconds: Map<String, Double>,
        val incompleteReason: String = "",
        val cancelled: Boolean = false,
    )

    data class StreamingRouteRun(
        val points: List<LocalAsrRecommendation.StreamPoint>,
        val incompleteReason: String = "",
        val cancelled: Boolean = false,
    )

    class BlockHandle(
        val decode: (ByteArray, () -> Boolean) -> PreviewBlockDecode,
        val close: () -> Unit,
    )

    fun routeKey(model: WhisperLocalModel, route: PreviewBlockRoute): String =
        WhisperBenchmarkIds.routeKey(model, route)

    /**
     * Mede uma rota offline. [openEngine] devolve o motor já configurado para
     * as threads do ponto (produção: `WhisperOfflineEngines.open`).
     */
    fun runOffline(
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        threadsPlan: List<Int>,
        sampleWav: File,
        audioSeconds: Double,
        clockMs: () -> Long,
        thermal: () -> Int,
        cancel: () -> Boolean,
        openEngine: (threads: Int, cancel: () -> Boolean) -> OfflineEngine?,
        onStage: (threads: Int, pointIndex: Int, totalPoints: Int, stage: String) -> Unit = { _, _, _, _ -> },
    ): OfflineRouteRun {
        val points = mutableListOf<LocalAsrRecommendation.OfflinePoint>()
        val load = mutableMapOf<String, Double>()
        val key = routeKey(model, route)
        val routeStart = clockMs()
        var incomplete = ""
        var cancelled = false
        val total = threadsPlan.size
        for ((index, threads) in threadsPlan.withIndex()) {
            val stop = WhisperBenchmarkPlanner.stopReason(clockMs() - routeStart, thermal(), cancel())
            if (stop != WhisperBenchmarkPlanner.Stop.NONE) {
                if (stop == WhisperBenchmarkPlanner.Stop.CANCELLED) cancelled = true
                else incomplete = WhisperBenchmarkPlanner.reasonText(stop)
                break
            }
            val cancelPoint = {
                val s = WhisperBenchmarkPlanner.stopReason(clockMs() - routeStart, thermal(), cancel())
                if (s == WhisperBenchmarkPlanner.Stop.CANCELLED) cancelled = true
                if (s == WhisperBenchmarkPlanner.Stop.THERMAL ||
                    s == WhisperBenchmarkPlanner.Stop.ROUTE_LIMIT
                ) incomplete = WhisperBenchmarkPlanner.reasonText(s)
                cancel() || s != WhisperBenchmarkPlanner.Stop.NONE
            }
            onStage(threads, index + 1, total, "Carregando motor…")
            val aberto = runCatching { openEngine(threads, cancelPoint) }
            val engine = aberto.getOrNull()
            if (engine == null) {
                points += LocalAsrRecommendation.OfflinePoint(
                    key, model.offlineId, route.id, threads,
                    computeSeconds = 0.0, audioSeconds = audioSeconds,
                    valid = false, error = if (cancelled) "cancelado" else "motor indisponível",
                )
                // INT-6C §4.2 — abertura nula OU exceção REGISTRA a falta e
                // marca a rota incompleta (o store só preserva o completo se
                // a nova entrada vier marcada como incompleta).
                if (!cancelled) {
                    incomplete = incomplete.ifBlank { "incompleto: falha na abertura do motor" }
                }
                break
            }
            try {
                onStage(threads, index + 1, total, "Aquecimento")
                val warmStart = clockMs()
                val warm = engine.transcribe(sampleWav, cancelPoint, {})
                if (key !in load) load[key] = (clockMs() - warmStart) / 1000.0
                if (cancelled || warm.status == TranscriptionOutcome.Status.CANCELLED && cancel()) {
                    cancelled = true
                    break
                }
                onStage(threads, index + 1, total, "Medindo")
                val start = clockMs()
                var firstTextMs: Long? = null
                val outcome = engine.transcribe(sampleWav, cancelPoint, {}, {
                    if (firstTextMs == null) firstTextMs = clockMs() - start
                })
                val seconds = (clockMs() - start) / 1000.0
                if (cancelled) break
                val ok = outcome.status == TranscriptionOutcome.Status.SUCCESS
                points += LocalAsrRecommendation.OfflinePoint(
                    routeId = key,
                    modelId = model.offlineId,
                    backend = route.id,
                    threads = threads,
                    computeSeconds = if (ok) seconds else 0.0,
                    audioSeconds = audioSeconds,
                    valid = ok,
                    error = if (ok) "" else outcome.message.ifBlank { "falha" },
                    firstTextSeconds = if (ok) (firstTextMs?.let { it / 1000.0 } ?: seconds) else null,
                )
                if (!ok) incomplete = incomplete.ifBlank { "falha na medição" }
                if (incomplete.isNotBlank()) break
                if (WhisperBenchmarkPlanner.stopReason(clockMs() - routeStart, thermal(), cancel()) !=
                    WhisperBenchmarkPlanner.Stop.NONE
                ) {
                    incomplete = WhisperBenchmarkPlanner.reasonText(
                        WhisperBenchmarkPlanner.stopReason(clockMs() - routeStart, thermal(), cancel())
                    )
                    break
                }
            } finally {
                runCatching { engine.close() }
            }
        }
        return OfflineRouteRun(points, load, incomplete, cancelled)
    }

    /**
     * Mede uma rota streaming: custo em ms de um bloco de 20 s no
     * decodificador da sessão ao vivo.
     */
    fun runStreaming(
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        threadsPlan: List<Int>,
        pcm20s: ByteArray,
        clockMs: () -> Long,
        thermal: () -> Int,
        cancel: () -> Boolean,
        openBlock: (threads: Int, cancel: () -> Boolean) -> BlockHandle?,
        onStage: (threads: Int, pointIndex: Int, totalPoints: Int, stage: String) -> Unit = { _, _, _, _ -> },
    ): StreamingRouteRun {
        val points = mutableListOf<LocalAsrRecommendation.StreamPoint>()
        val key = routeKey(model, route)
        val routeStart = clockMs()
        var incomplete = ""
        var cancelled = false
        val total = threadsPlan.size
        for ((index, threads) in threadsPlan.withIndex()) {
            val stop = WhisperBenchmarkPlanner.stopReason(clockMs() - routeStart, thermal(), cancel())
            if (stop != WhisperBenchmarkPlanner.Stop.NONE) {
                if (stop == WhisperBenchmarkPlanner.Stop.CANCELLED) cancelled = true
                else incomplete = WhisperBenchmarkPlanner.reasonText(stop)
                break
            }
            val cancelPoint = {
                val s = WhisperBenchmarkPlanner.stopReason(clockMs() - routeStart, thermal(), cancel())
                if (s == WhisperBenchmarkPlanner.Stop.CANCELLED) cancelled = true
                if (s == WhisperBenchmarkPlanner.Stop.THERMAL ||
                    s == WhisperBenchmarkPlanner.Stop.ROUTE_LIMIT
                ) incomplete = WhisperBenchmarkPlanner.reasonText(s)
                cancel() || s != WhisperBenchmarkPlanner.Stop.NONE
            }
            onStage(threads, index + 1, total, "Abrindo o decodificador…")
            val aberto = runCatching { openBlock(threads, cancelPoint) }
            val handle = aberto.getOrNull()
            if (handle == null) {
                points += LocalAsrRecommendation.StreamPoint(
                    key, model.streamId, 20_000,
                    burstsMs = emptyList(), firstPreviewMs = null, finishMs = 0.0,
                    valid = false, error = if (cancelled) "cancelado" else "decodificador indisponível",
                    threads = threads, audioSeconds = 20.0,
                )
                // INT-6C §4.2 — mesma marcação obrigatória da abertura offline.
                if (!cancelled) {
                    incomplete = incomplete.ifBlank { "incompleto: falha na abertura do decodificador" }
                }
                break
            }
            try {
                onStage(threads, index + 1, total, "Aquecimento")
                handle.decode(pcm20s, cancelPoint)
                if (cancelled) break
                onStage(threads, index + 1, total, "Medindo")
                val t0 = clockMs()
                val r = handle.decode(pcm20s, cancelPoint)
                val costMs = (clockMs() - t0).toDouble()
                if (cancelled) break
                val ok = r.kind == PreviewBlockDecodeKind.SUCCESS && r.text.isNotBlank()
                points += LocalAsrRecommendation.StreamPoint(
                    routeId = key,
                    modelId = model.streamId,
                    chunkMs = 20_000,
                    burstsMs = if (ok) listOf(costMs) else emptyList(),
                    firstPreviewMs = null,
                    finishMs = costMs,
                    valid = ok,
                    error = if (ok) "" else r.error ?: "sem texto",
                    threads = threads,
                    firstTextMs = if (ok) costMs else null,
                    audioSeconds = 20.0,
                    finishComputeMs = 0.0,
                )
                if (!ok) incomplete = incomplete.ifBlank { "falha na medição" }
                if (incomplete.isNotBlank()) break
                if (WhisperBenchmarkPlanner.stopReason(clockMs() - routeStart, thermal(), cancel()) !=
                    WhisperBenchmarkPlanner.Stop.NONE
                ) {
                    incomplete = WhisperBenchmarkPlanner.reasonText(
                        WhisperBenchmarkPlanner.stopReason(clockMs() - routeStart, thermal(), cancel())
                    )
                    break
                }
            } finally {
                runCatching { handle.close() }
            }
        }
        return StreamingRouteRun(points, incomplete, cancelled)
    }

    // ------------------------------------------------------ produção Android

    private fun language(): String = "pt"

    /**
     * INT-6C §4.2 — aplica o override de threads do whisper.cpp e RESTAURA se
     * a abertura lançar; em sucesso o override fica ativo até o close (o
     * chamador o devolve ao valor anterior). Testável sem Android.
     */
    internal fun <T> comThreadsWhisperCpp(threads: Int, abrir: () -> T): T {
        val antes = WhisperSessions.shared.threadsForJob
        WhisperSessions.shared.threadsForJob = { threads }
        return try {
            abrir()
        } catch (t: Throwable) {
            WhisperSessions.shared.threadsForJob = antes
            throw t
        }
    }

    /** Abre o motor de arquivo do produto na rota e threads pedidas. */
    fun openOfflineEngine(
        app: Context,
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        threads: Int,
        cancel: () -> Boolean,
    ): OfflineEngine? {
        val cpp = route == PreviewBlockRoute.WHISPER_CPP
        val antes = if (cpp) WhisperSessions.shared.threadsForJob else null
        val opened = if (cpp) {
            comThreadsWhisperCpp(threads) {
                WhisperOfflineEngines.open(app, model.offlineId, route, language(), threads, cancel)
            }
        } else {
            WhisperOfflineEngines.open(app, model.offlineId, route, language(), threads, cancel)
        }
        if (opened !is WhisperOfflineEngines.Open.Ready) {
            if (cpp) WhisperSessions.shared.threadsForJob = antes
            return null
        }
        return object : OfflineEngine by opened.engine {
            override fun close() {
                runCatching { opened.engine.close() }
                if (cpp) WhisperSessions.shared.threadsForJob = antes
            }
        }
    }

    /**
     * Abre o decodificador da sessão ao vivo para um bloco de 20 s:
     * whisper.cpp usa `WhisperCppLiveDecoder`; ORT usa
     * `WhisperOrtRoute.prepareLiveDecoder(aoVivo=false)` (o bloco do produto).
     */
    fun openBlockDecoder(
        app: Context,
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        threads: Int,
        cancel: () -> Boolean,
    ): BlockHandle? {
        if (cancel()) return null
        if (route == PreviewBlockRoute.WHISPER_CPP) {
            val ggml = WhisperLocalRouteFacts.ggmlFile(app, model) ?: return null
            val opened = WhisperProductNative.open(ggml.absolutePath, cancel) { msg ->
                android.util.Log.w("WhisperBenchmark", msg)
            }
            val generation = when (opened) {
                is WhisperProductNative.Open.Ready -> opened.generation
                is WhisperProductNative.Open.Refused -> return null
            }
            val antes = WhisperSessions.shared.threadsForJob
            WhisperSessions.shared.threadsForJob = { threads }
            val decoder = try {
                WhisperCppLiveDecoder(
                    generation, language(), 5, 5, app.cacheDir, WhisperSessions.shared,
                )
            } catch (t: Throwable) {
                WhisperSessions.shared.threadsForJob = antes
                throw t
            }
            return BlockHandle(
                decode = { pcm, c ->
                    decoder.decodeBlock(pcm, 0, c)
                },
                close = {
                    WhisperSessions.shared.threadsForJob = antes
                    WhisperProductNative.release(generation, 10_000L) { msg ->
                        android.util.Log.w("WhisperBenchmark", msg)
                    }
                },
            )
        }
        val root = File(app.filesDir, "ort-model")
        val opened = WhisperOrtPackageInstaller.openVersion(
            root,
            WhisperOrtModelCatalog.identity(model.ortModel),
            WhisperOrtModelCatalog.conjuntoPara(model.ortModel),
        )
        val pkg = (opened as? WhisperOrtPackageInstaller.Outcome.Ready)?.validated ?: return null
        val hardware = when (route) {
            PreviewBlockRoute.ORT_CPU -> WhisperSelectors.Hardware.CPU
            PreviewBlockRoute.ORT_NPU -> WhisperSelectors.Hardware.NPU
            else -> WhisperSelectors.Hardware.HYBRID
        }
        val function = runCatching {
            val selection = WhisperOrtRoute.LiveSelection(model.ortModel, language(), hardware, threads)
            WhisperOrtRoute.prepareLiveDecoder(
                app, selection, pkg, aoVivo = false,
                permitirReplayCpuPorFalhaHtp = false,
                permitirReplayCpuPorReplanejado = false,
            )
        }.getOrNull()
        if (function == null) {
            runCatching { pkg.close() }
            return null
        }
        val t0Holder = longArrayOf(0L)
        return BlockHandle(
            decode = { pcm, c ->
                val t0 = System.nanoTime() / 1_000_000L
                val r = function(pcm, c)
                val s = (System.nanoTime() / 1_000_000L - t0) / 1000.0
                when (r) {
                    is LiveChunkResult.Success -> if (r.text.isBlank()) {
                        PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, decodeS = s, route = "ORT/arquivo")
                    } else {
                        PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, r.text.trim(), decodeS = s, route = "ORT/arquivo")
                    }
                    is LiveChunkResult.NoSpeech ->
                        PreviewBlockDecode(PreviewBlockDecodeKind.NO_SPEECH, decodeS = s, route = "ORT/arquivo")
                    is LiveChunkResult.Failed -> PreviewBlockDecode(
                        PreviewBlockDecodeKind.FAILED, error = r.reason, decodeS = s, route = "ORT/arquivo",
                        origemHtp = r.origemHtp,
                    )
                    is LiveChunkResult.Cancelled -> PreviewBlockDecode(
                        PreviewBlockDecodeKind.CANCELLED, error = r.reason, decodeS = s, route = "ORT/arquivo",
                    )
                }
            },
            close = {
                runCatching { WhisperOrtRoute.fecharSessoesOrtComEspera() }
                runCatching { pkg.close() }
            },
        )
    }

    /** Amostra de 20 s em PCM16 LE, montada repetindo a amostra de benchmark. */
    fun build20sBlock(sampleWav: File): ByteArray? {
        val total = runCatching { LocalAsrPcm.sampleCount(sampleWav) }.getOrDefault(0L)
        if (total <= 0L) return null
        val samples = runCatching { LocalAsrPcm.readRange(sampleWav, 0L, total) }.getOrNull() ?: return null
        if (samples.isEmpty()) return null
        val need = 20 * 16_000
        val out = ByteArray(need * 2)
        var pos = 0
        while (pos < need) {
            for (s in samples) {
                if (pos >= need) break
                val v = s.toInt()
                out[pos * 2] = (v and 0xff).toByte()
                out[pos * 2 + 1] = ((v shr 8) and 0xff).toByte()
                pos++
            }
        }
        return out
    }

    fun thermalStatus(app: Context): Int = runCatching {
        val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pm.currentThermalStatus
        } else 0
    }.getOrDefault(0)
}
