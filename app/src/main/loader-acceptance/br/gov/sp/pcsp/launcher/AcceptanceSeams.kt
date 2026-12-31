package br.gov.sp.pcsp.launcher

import android.content.Context
import android.os.Build
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicBoolean

/**
 * INT-3A §4 — **simulador de motor e rotas da variante de aceite**
 * (`-PlocalAsrAcceptance=true`).
 *
 * Este arquivo só é compilado no source set `src/main/loader-acceptance`; o
 * APK de produção usa o `AcceptanceSeams` inerte de `src/main/loader-default`
 * (não contém este simulador). O roteiro define o cenário nas
 * SharedPreferences `acceptance_int3a` (`token`, `routes`, `red`, `white`) e o
 * simulador responde fatos de rota, motor de arquivos e sessão ao vivo.
 *
 * Nada aqui altera a regra de negócio: os mesmos caminhos do produto (Activity,
 * controlador, seletores, admissão, lote, refinamento) rodam; só o motor e os
 * fatos do aparelho são trocados.
 */
object AcceptanceSeams {

    /**
     * INT-35 — a variante de aceite (`-PlocalAsrAcceptance=true`) aceita o
     * replay do ao vivo pelo servidor local sem microfone, só pela entrada
     * interna da Activity (`injectLiveServerReplay`), que exige o pacote
     * `.asracceptance`. O APK de produção não compila este arquivo.
     */
    fun liveServerReplayAllowed(): Boolean = true

    private const val PREFS = "acceptance_int3a"
    private val lock = Any()
    private var token: String = ""
    private val counters = HashMap<String, Int>()
    private val emitted = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun prefs(app: Context) = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun touch(app: Context) {
        val t = prefs(app).getString("token", "").orEmpty()
        synchronized(lock) {
            if (t != token) {
                token = t
                counters.clear()
                emitted.clear()
            }
        }
    }

    private fun scenario(app: Context, key: String): String =
        prefs(app).getString(key, "").orEmpty().trim()

    private fun bump(key: String): Int = synchronized(lock) {
        val n = counters[key] ?: 0
        counters[key] = n + 1
        n
    }

    private fun once(key: String): Boolean = synchronized(lock) {
        if (emitted.containsKey(key)) false else { emitted[key] = true; true }
    }

    private fun log(app: Context, line: String) {
        val p = prefs(app)
        val cur = p.getString("log", "").orEmpty()
        p.edit().putString("log", cur + line + "\n").commit()
    }

    @Volatile private var appContext: Context? = null

    fun install(app: Context) {
        appContext = app.applicationContext ?: app
        touch(app)
    }

    /**
     * INT-4B §3 — ponto de aceite do cliente HTTP/WebSocket. Com
     * `acceptance_int3a.remote_base = http://127.0.0.1:<porta>`, as chamadas
     * aos provedores remotos (Grok, Deepgram, Gemini), ao servidor próprio
     * (`servidor`/`avare`/`:8100`) e ao loopback local são redirecionadas para
     * o servidor simulado do `androidTest`. Sem a chave, devolve o builder
     * intacto — e o APK de produção nem compila este arquivo.
     */
    fun httpClient(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        // O client da Activity é montado no construtor, antes do attach; por
        // isso o contexto vem do install() do SigApplication, não do parâmetro.
        val app = appContext ?: return builder
        touch(app)
        val base = scenario(app, "remote_base")
        if (base.isEmpty()) return builder
        val destino = base.toHttpUrlOrNull() ?: return builder
        val hosts = setOf(
            "api.x.ai", "api.deepgram.com", "generativelanguage.googleapis.com",
            "servidor", "avare", "127.0.0.1", "localhost",
        )
        return builder.addInterceptor { chain ->
            val req = chain.request()
            val u = req.url
            val redirecionar = u.host.lowercase() in hosts || u.port == 8100
            if (!redirecionar) {
                chain.proceed(req)
            } else {
                // wss:// e https:// viram http:// no servidor simulado local;
                // o OkHttp faz o Upgrade WebSocket normalmente sobre http.
                val novo = u.newBuilder()
                    .scheme("http")
                    .host(destino.host)
                    .port(destino.port)
                    .build()
                chain.proceed(req.newBuilder().url(novo).build())
            }
        }
    }

    // ------------------------------------------------------------- fatos

    private fun routeOf(raw: String): PreviewBlockRoute? = when (raw.trim().lowercase()) {
        "cpp", "whisper.cpp", "whisper_cpp" -> PreviewBlockRoute.WHISPER_CPP
        "ort_cpu", "cpu", "ort-cpu" -> PreviewBlockRoute.ORT_CPU
        "ort_npu", "npu", "ort-npu" -> PreviewBlockRoute.ORT_NPU
        "ort_hybrid", "hybrid", "ort-hybrid" -> PreviewBlockRoute.ORT_HYBRID
        else -> null
    }

    private fun modelOf(raw: String): WhisperLocalModel? {
        val k = raw.trim().lowercase()
        return WhisperLocalModel.entries.firstOrNull { m ->
            m.key.lowercase() == k || m.name.lowercase() == k ||
                (k == "v3turbo" && m == WhisperLocalModel.V3TURBO) ||
                (k == "turbo" && m == WhisperLocalModel.V3TURBO)
        }
    }

    fun routeFacts(app: Context, model: WhisperLocalModel?): WhisperRouteFacts? {
        touch(app)
        val spec = scenario(app, "routes")
        if (spec.isEmpty()) return null
        val states = LinkedHashMap<String, WhisperPackageState>()
        states[WhisperPackageKind.NATIVE.id] = WhisperPackageState.PRESENTE
        states[WhisperPackageKind.SILERO.id] = WhisperPackageState.PRESENTE
        states[WhisperPackageKind.QAIRT.id] = WhisperPackageState.PRESENTE
        for (part in spec.split(',')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val pieces = p.split(':')
            if (pieces.size != 2) continue
            val m = modelOf(pieces[0]) ?: continue
            if (model != null && model != m) continue
            val r = routeOf(pieces[1]) ?: continue
            for (pkg in WhisperLocalRoutes.packagesFor(m, r)) {
                states[pkg.id] = WhisperPackageState.PRESENTE
            }
            // O ggml também é exigido pelo whisper.cpp na checagem de fatos.
            if (r == PreviewBlockRoute.WHISPER_CPP) {
                states["ggml:${m.key}"] = WhisperPackageState.PRESENTE
            }
        }
        return WhisperRouteFacts(
            abi = "x86_64",
            sdkInt = maxOf(36, Build.VERSION.SDK_INT),
            socModel = "SM8550",
            socManufacturer = "QTI",
            packageStates = states,
        )
    }

    // ------------------------------------------------------- motor arquivo

    fun offlineOpen(
        app: Context,
        modelId: String,
        route: PreviewBlockRoute,
        language: String,
        cancelled: () -> Boolean,
    ): WhisperOfflineEngines.Open? {
        touch(app)
        val sc = scenario(app, "white")
        if (sc.isEmpty() || sc == "none") return null
        log(app, "offline_open $modelId ${route.id} $sc")
        if (sc == "open_error") {
            return WhisperOfflineEngines.Open.Refused(
                "Falha simulada ao abrir o modelo (${modelId})",
            )
        }
        val openIndex = bump("open:$modelId:$sc")
        val backend = FakeOfflineBackend(app, modelId, route, sc, openIndex)
        val engine = WhisperOfflineEngine(
            modelId = modelId,
            route = route,
            language = language,
            backend = backend,
            maxChunkSamples = if (sc == "npu_partial_once") {
                2 * 16_000
            } else {
                WhisperOfflineEngine.DEFAULT_MAX_CHUNK_SAMPLES
            },
        )
        return WhisperOfflineEngines.Open.Ready(engine)
    }

    private class FakeOfflineBackend(
        private val app: Context,
        private val modelId: String,
        private val route: PreviewBlockRoute,
        private val sc: String,
        private val openIndex: Int,
    ) : WhisperOfflineBackend {
        override val routeLabel: String = "sim"
        override val params: Map<String, Any?> = mapOf("rota" to "simulada")
        private var chunks = 0

        override fun close() {}

        override fun transcribeChunk(
            pcm: FloatArray,
            cancel: () -> Boolean,
            onPartialText: (String) -> Unit,
        ): WhisperOfflineChunk = runChunk(pcm, cancel) { }

        override fun transcribeChunk(
            pcm: FloatArray,
            cancel: () -> Boolean,
            onPartialText: (String) -> Unit,
            onProgress: (Int) -> Unit,
        ): WhisperOfflineChunk = runChunk(pcm, cancel, onProgress)

        private fun runChunk(
            pcm: FloatArray,
            cancel: () -> Boolean,
            onProgress: (Int) -> Unit,
        ): WhisperOfflineChunk {
            val call = bump("offline:$modelId:$sc")
            log(app, "offline_call $modelId $sc #$call pcm=${pcm.size} open=$openIndex chunk=$chunks")
            if (cancel()) return WhisperOfflineChunk.Cancelled("cancelado")
            val chunk = chunks++
            fun wait(ms: Long) {
                var left = ms
                while (left > 0 && !cancel()) {
                    Thread.sleep(50)
                    left -= 50
                }
            }
            return when (sc) {
                "complete" -> {
                    onProgress(30); wait(500)
                    onProgress(70); wait(500)
                    WhisperOfflineChunk.Text("Texto branco completo simulado.", "sim")
                }
                "partial" -> {
                    wait(400)
                    WhisperOfflineChunk.Text(
                        "Texto branco parcial simulado.", "sim",
                        partial = true, partialReason = "lacuna 1000-2000 ms",
                    )
                }
                "npu_fail_once" -> {
                    if (call == 0) {
                        WhisperOfflineChunk.Failure("falha NPU simulada", "npu", origemHtp = true)
                    } else {
                        wait(300)
                        WhisperOfflineChunk.Text("Texto branco refeito na CPU.", "sim")
                    }
                }
                "npu_partial_once" -> {
                    if (openIndex == 0) {
                        if (chunk == 0) {
                            wait(200)
                            WhisperOfflineChunk.Text("Texto antes da falha NPU.", "htp")
                        } else {
                            WhisperOfflineChunk.Failure("npn caiu no meio".replace("npn", "npu"), "npu", origemHtp = true)
                        }
                    } else {
                        wait(200)
                        WhisperOfflineChunk.Text("Texto refeito na CPU após parcial.", "sim")
                    }
                }
                "batch_mixed" -> {
                    when (call) {
                        0 -> WhisperOfflineChunk.Failure("falha NPU simulada no lote", "npu", origemHtp = true)
                        1 -> WhisperOfflineChunk.Text("Texto lote dois completo.", "sim")
                        else -> WhisperOfflineChunk.Text("Texto lote um refeito na CPU.", "sim")
                    }
                }
                "batch_partial" -> {
                    if (call == 0) {
                        WhisperOfflineChunk.Text(
                            "Texto lote parcial simulado.", "sim",
                            partial = true, partialReason = "lacuna 1-2 s",
                        )
                    } else {
                        WhisperOfflineChunk.Text("Texto lote dois completo.", "sim")
                    }
                }
                "refine_complete" -> {
                    wait(300)
                    WhisperOfflineChunk.Text("Texto refinado completo simulado.", "sim")
                }
                "refine_partial" -> {
                    wait(300)
                    WhisperOfflineChunk.Text(
                        "Texto refinado parcial.", "sim",
                        partial = true, partialReason = "lacuna 3-4 s",
                    )
                }
                "red_retry" -> {
                    wait(200)
                    WhisperOfflineChunk.Text(
                        "Refeito na CPU com ${pcm.size} amostras.", "sim",
                    )
                }
                else -> WhisperOfflineChunk.Text("Texto simulado ($sc).", "sim")
            }
        }
    }

    // --------------------------------------------------------- sessão viva

    fun liveOpen(
        app: Context,
        modelId: String,
        language: String,
        emulatedPreference: Boolean?,
        routeOverride: PreviewBlockRoute?,
        cancelled: () -> Boolean,
    ): WhisperLiveSessions.Open? {
        touch(app)
        val sc = scenario(app, "red")
        if (sc.isEmpty() || sc == "none") return null
        if (sc == "open_error") {
            log(app, "live_open_error $modelId")
            return WhisperLiveSessions.Open.Refused(
                "Falha simulada ao abrir o Whisper (${modelId})",
            )
        }
        if (sc == "slow_open") {
            log(app, "live_open_slow_begin $modelId")
            var waited = 0
            while (waited < 2500 && !cancelled()) {
                Thread.sleep(50)
                waited += 50
            }
            if (cancelled()) {
                log(app, "live_open_cancelled $modelId")
                return WhisperLiveSessions.Open.Refused("abertura cancelada")
            }
        }
        val route = routeOverride ?: PreviewBlockRoute.WHISPER_CPP
        val session = FakeLiveSession(app, modelId, sc, route)
        log(app, "live_open $modelId $sc route=${route.id}")
        return WhisperLiveSessions.Open.Ready(session, route)
    }

    private class FakeLiveSession(
        private val app: Context,
        private val modelId: String,
        private val sc: String,
        private val route: PreviewBlockRoute,
    ) : LocalAsrLive {

        @Volatile private var sink: PreviewSink? = null
        private val lock = Any()
        private var accepting = true
        private var samples = 0L
        private var textSent = false
        private var failureSent = false
        private var finalScheduled = false
        private var cancelRequested = false
        private var closed = false
        private val t2Emitted = AtomicBoolean(false)

        private fun tag() = "live_${sc}_${modelId}"

        private fun display(text: String) {
            val composed = PreviewModeDisplay.Composed(
                fullText = text,
                finalText = "",
                provisionalText = text,
                finalEndOffset = 0,
                provisionalStartOffset = 0,
                provisionalEndOffset = text.length,
            )
            sink?.onDisplayText(composed, false)
        }

        override fun offer(pcm: ShortArray): Boolean {
            val accepted = synchronized(lock) {
                if (!accepting || closed) false
                else {
                    samples += pcm.size
                    true
                }
            }
            if (!accepted) return false
            AcceptanceSeams.bump(tag() + ":offer")
            val s = synchronized(lock) { samples }
            if (!textSent && s >= 3200) {
                textSent = true
                AcceptanceSeams.log(app, "live_display $modelId $sc samples=$s")
                display(
                    if (sc == "npu_fail") "Texto em andamento antes da falha da NPU."
                    else "Texto ao vivo simulado durante a fala.",
                )
            }
            if (sc == "npu_fail" && !failureSent && s >= 4800) {
                failureSent = true
                AcceptanceSeams.log(app, "live_route_failure $modelId ${route.id}")
                sink?.onRouteFailure(route.id, "NPU simulada caiu durante a fala")
            }
            return true
        }

        override fun setPaused(paused: Boolean) {
            AcceptanceSeams.log(app, "live_paused $modelId $paused")
        }

        override fun stop(): TranscriptionOutcome {
            AcceptanceSeams.log(app, "live_stop $modelId $sc")
            synchronized(lock) { accepting = false }
            if (sc == "npu_fail") return TranscriptionOutcome.cancelled()
            val finalText = if (sc == "partial") "Texto final parcial simulado."
            else "Texto final simulado do microfone vermelho."
            val t1 = if (sc == "partial") {
                TranscriptionOutcome.partial("Texto parcial até o Parar.").copy(pendingConclusion = true)
            } else {
                TranscriptionOutcome.success("Texto até o Parar.", pendingConclusion = true)
            }
            synchronized(lock) {
                if (!finalScheduled) {
                    finalScheduled = true
                    Thread {
                        try {
                            val delay = if (sc == "partial") 1200L else 1800L
                            Thread.sleep(delay)
                            if (finalScheduled && !t2Emitted.get() &&
                                synchronized(lock) { !cancelRequested && !closed }
                            ) {
                                emitT2(finalText, if (sc == "partial") {
                                    TranscriptionOutcome.partial(finalText)
                                        .copy(message = "fala perdida entre 10 e 20 s")
                                } else {
                                    TranscriptionOutcome.success(finalText)
                                })
                            }
                        } catch (_: InterruptedException) {
                        }
                    }.also { it.isDaemon = true; it.start() }
                }
            }
            return t1
        }

        private fun emitT2(finalText: String, outcome: TranscriptionOutcome) {
            if (!t2Emitted.compareAndSet(false, true)) return
            AcceptanceSeams.log(app, "live_t2 $modelId $sc status=${outcome.status} partial=${outcome.partial}")
            sink?.onConclusionFinished(outcome, finalText, if (sc == "partial") 1200L else 1800L)
        }

        override fun cancel(): TranscriptionOutcome {
            AcceptanceSeams.log(app, "live_cancel $modelId $sc")
            synchronized(lock) {
                accepting = false
                cancelRequested = true
            }
            return TranscriptionOutcome.cancelled()
        }

        override fun requestCancel() {
            AcceptanceSeams.log(app, "live_request_cancel $modelId $sc")
            val pending: Boolean
            synchronized(lock) {
                accepting = false
                cancelRequested = true
                pending = finalScheduled
            }
            if (pending) {
                // Cancelar durante a conclusão acorda o T2 como cancelamento.
                Thread {
                    try {
                        Thread.sleep(80)
                    } catch (_: InterruptedException) {
                    }
                    if (!t2Emitted.get()) {
                        emitT2("", TranscriptionOutcome.cancelled())
                    }
                }.also { it.isDaemon = true; it.start() }
            }
        }

        override fun setPreviewSink(sink: PreviewSink?) {
            this.sink = sink
        }

        override fun producerFailed(error: Exception) {
            AcceptanceSeams.log(app, "live_producer_failed $modelId ${error.message}")
            emitT2("", TranscriptionOutcome.failure("captura", error.message ?: "falha"))
        }

        override fun producerClose() {
            synchronized(lock) { accepting = false }
            AcceptanceSeams.log(app, "live_producer_close $modelId $sc")
        }

        override fun close() {
            synchronized(lock) {
                closed = true
                accepting = false
            }
            AcceptanceSeams.log(app, "live_close $modelId $sc")
        }
    }
}
