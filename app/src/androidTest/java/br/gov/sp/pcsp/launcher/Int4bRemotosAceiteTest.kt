package br.gov.sp.pcsp.launcher

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-4B §3 — prova do fluxo remoto ao vivo com servidor simulado local.
 *
 * Só a variante de aceite (`-PlocalAsrAcceptance=true`) compila o ponto de
 * aceite que redireciona HTTP/WebSocket para o `MockWebServer`; o APK de
 * produção continua inerte. As chaves são fictícias e plausíveis (nunca reais).
 * O áudio é o do microfone do emulador (pode ser silêncio): o servidor simulado
 * responde por conta própria, como o PRD da rodada permite.
 *
 * Os quatro casos (Parar com sucesso, falha do servidor, conexão caída durante
 * a conclusão e cancelamento) rodam para Grok, Deepgram, Gemini e o servidor
 * próprio (REST). O cancelamento usa o caminho disponível no fluxo remoto:
 * botão Voltar → confirmação "Cancelar e sair?" → reabrir a tela (o rascunho
 * restaura o texto e o microfone vermelho; nova gravação começa em seguida).
 * O botão "Cancelar transcrição" da conclusão pertence ao Whisper e NÃO pode
 * aparecer neste fluxo.
 */
@RunWith(AndroidJUnit4::class)
class Int4bRemotosAceiteTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(inst)
    private val pkg: String get() = app.packageName
    private lateinit var server: MockWebServer
    private lateinit var dispatcher: RemotoDispatcher
    private var act: RemoteSttActivity? = null

    private val dirResultados: File get() =
        File(app.getExternalFilesDir(null), "int4b-remotos").apply { mkdirs() }

    private enum class Remoto(val id: String, val isWs: Boolean, val path: String) {
        GROK(GrokApiSettings.TRANSCRIPTION_NAME, true, "/v1/stt"),
        DEEPGRAM(GrokApiSettings.DEEPGRAM_TRANSCRIPTION_NAME, true, "/v1/listen"),
        GEMINI(GrokApiSettings.GEMINI_TRANSCRIPTION_NAME, true, "/ws/"),
        SERVIDOR(TranscriptionModelStore.SERVER_NAME, false, "/transcribe"),
    }

    private enum class Caso { SUCESSO, FALHA, QUEDA, CANCELAR }

    /** Servidor simulado: protocolo mínimo de cada provedor e de cada caso. */
    private class RemotoDispatcher : Dispatcher() {
        @Volatile var provider: Remoto = Remoto.GROK
        @Volatile var caso: Caso = Caso.SUCESSO
        @Volatile var marker: String = ""
        @Volatile var handshakeFail: Boolean = false
        val connections = AtomicInteger()
        val transcribeCount = AtomicInteger()
        val healthCount = AtomicInteger()
        val dropCount = AtomicInteger()
        val logs = CopyOnWriteArrayList<String>()

        fun configurar(p: Remoto, c: Caso, m: String) {
            provider = p
            caso = c
            marker = m
            handshakeFail = false
            connections.set(0)
            transcribeCount.set(0)
            healthCount.set(0)
            dropCount.set(0)
            logs.clear()
        }

        fun recuperar() {
            caso = Caso.SUCESSO
            handshakeFail = false
        }

        private fun json(body: String): MockResponse =
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body)

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty().substringBefore('?')
            logs += "${request.method} $path"
            if (path == "/health") {
                healthCount.incrementAndGet()
                return json("""{"model":"granite-speech-4.1-2b-nar"}""")
            }
            if (path == "/transcribe" || path == "/v1/audio/transcriptions") {
                val n = transcribeCount.incrementAndGet()
                return when (caso) {
                    Caso.FALHA -> if (n == 1) {
                        json(JSONObject().put("text", marker).toString())
                    } else {
                        MockResponse().setResponseCode(500).setBody("""{"error":"falha simulada"}""")
                    }
                    Caso.QUEDA -> if (n == 1) {
                        json(JSONObject().put("text", marker).toString())
                    } else {
                        dropCount.incrementAndGet()
                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                    }
                    else -> json(JSONObject().put("text", marker).toString())
                }
            }
            if (provider.isWs) {
                if (!path.startsWith(provider.path)) return MockResponse().setResponseCode(404)
                if (handshakeFail) return MockResponse().setResponseCode(500).setBody("falha simulada")
                return MockResponse().withWebSocketUpgrade(Ws(provider))
            }
            return MockResponse().setResponseCode(404)
        }

        private inner class Ws(val p: Remoto) : WebSocketListener() {
            private val finishSeen = AtomicBoolean(false)
            private var markerSent = false
            private var erroEnviado = false

            override fun onOpen(webSocket: WebSocket, response: Response) {
                connections.incrementAndGet()
                logs += "WS open ${p.name}"
                when (p) {
                    Remoto.GROK -> {
                        webSocket.send("""{"type":"transcript.created"}""")
                        enviarMarcador(webSocket)
                        talvezFalhar(webSocket)
                    }
                    Remoto.DEEPGRAM -> {
                        webSocket.send("""{"type":"Metadata"}""")
                        enviarMarcador(webSocket)
                        talvezFalhar(webSocket)
                    }
                    Remoto.GEMINI -> Unit // espera o setup do cliente
                    else -> Unit
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                when (p) {
                    Remoto.GEMINI -> {
                        if (!markerSent && text.contains("\"setup\"")) {
                            webSocket.send("""{"setupComplete":{}}""")
                            enviarMarcador(webSocket)
                            talvezFalhar(webSocket)
                        } else if (text.contains("audioStreamEnd")) {
                            concluir(webSocket)
                        }
                    }
                    Remoto.GROK -> if (text.contains("\"audio.done\"")) concluir(webSocket)
                    Remoto.DEEPGRAM -> if (text.contains("CloseStream")) concluir(webSocket)
                    else -> Unit
                }
            }

            private fun enviarMarcador(webSocket: WebSocket) {
                markerSent = true
                val payload = when (p) {
                    Remoto.GROK -> JSONObject().put("type", "transcript.partial")
                        .put("text", marker).put("is_final", true).toString()
                    Remoto.DEEPGRAM -> JSONObject().put("type", "Results")
                        .put(
                            "channel",
                            JSONObject().put(
                                "alternatives",
                                JSONArray().put(JSONObject().put("transcript", marker)),
                            ),
                        )
                        .put("is_final", true).toString()
                    Remoto.GEMINI -> JSONObject().put(
                        "serverContent",
                        JSONObject().put("inputTranscription", JSONObject().put("text", marker)),
                    ).toString()
                    else -> return
                }
                webSocket.send(payload)
            }

            private fun talvezFalhar(webSocket: WebSocket) {
                if (caso != Caso.FALHA || erroEnviado) return
                erroEnviado = true
                if (p == Remoto.GEMINI) {
                    webSocket.send("""{"error":{"message":"falha simulada"}}""")
                } else {
                    // As reconexões seguintes falham no handshake para o app
                    // esgotar as 7 tentativas e voltar ao microfone vermelho.
                    handshakeFail = true
                    webSocket.send("""{"type":"error","message":"falha simulada"}""")
                }
            }

            private fun concluir(webSocket: WebSocket) {
                if (!finishSeen.compareAndSet(false, true)) return
                logs += "finish ${p.name} caso=$caso"
                when (caso) {
                    Caso.SUCESSO -> Thread {
                        // Janela para o teste conferir que o botão do Whisper
                        // não aparece durante a conclusão remota.
                        Thread.sleep(700)
                        val payload = when (p) {
                            Remoto.GROK -> JSONObject().put("type", "transcript.done")
                                .put("text", marker).toString()
                            Remoto.DEEPGRAM -> JSONObject().put("type", "Results")
                                .put(
                                    "channel",
                                    JSONObject().put(
                                        "alternatives",
                                        JSONArray().put(JSONObject().put("transcript", marker)),
                                    ),
                                )
                                .put("is_final", true).put("speech_final", true).toString()
                            Remoto.GEMINI -> JSONObject().put(
                                "serverContent",
                                JSONObject().put("turnComplete", true),
                            ).toString()
                            else -> return@Thread
                        }
                        webSocket.send(payload)
                    }.start()
                    Caso.QUEDA -> webSocket.close(1011, "queda simulada")
                    else -> Unit
                }
            }
        }
    }

    // --------------------------------------------------------------- ciclo

    @Before
    fun setUp() {
        check(pkg.endsWith(".asracceptance")) { "rode com -PlocalAsrAcceptance=true: $pkg" }
        listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.POST_NOTIFICATIONS",
        ).forEach { p ->
            runCatching { inst.uiAutomation.executeShellCommand("pm grant $pkg $p").close() }
        }
        runCatching { device.wakeUp() }
        // O cancelar/sair do fluxo remoto chama FFmpegKit.cancel(). Como o app
        // de produto oferece os componentes nativos na primeira abertura (e
        // aqui eles ainda podem não existir), instala pelo próprio caminho do
        // app uma vez por aparelho. §4 também precisa deles (Tiny/whisper.cpp).
        if (!NativeDependencyManager.isInstalled(app)) {
            val instalado = NativeDependencyManager.install(app) {}
            check(instalado.isSuccess) {
                "não foi possível instalar os componentes nativos: ${instalado.exceptionOrNull()}"
            }
        }
        check(NativeDependencyManager.activateIfInstalled(app)) {
            "componentes nativos não ativaram"
        }
        runCatching {
            val valid = (TranscriptionModelStore.remoteNames() +
                LocalAsrCatalog.offlineIds(true) + LocalAsrCatalog.onlineIds(true)).toSet()
            LocalAsrSettings.ensureMigrated(valid)
        }
        // Chaves FICTÍCIAS e plausíveis (regras de tamanho dos provedores).
        GrokApiSettings.setXaiApiKey("xai-" + "a".repeat(80))
        GrokApiSettings.setDeepgramApiKey("a".repeat(40))
        GrokApiSettings.setGoogleAiStudioApiKey("AIza" + "a".repeat(35))
        server = MockWebServer()
        dispatcher = RemotoDispatcher()
        server.dispatcher = dispatcher
        server.start()
        app.getSharedPreferences("acceptance_int3a", Context.MODE_PRIVATE).edit()
            .putString("token", "remotos-${System.currentTimeMillis()}")
            .putString("remote_base", server.url("/").toString().trimEnd('/'))
            .putString("routes", "")
            .putString("red", "")
            .putString("white", "")
            .putString("log", "")
            .commit()
    }

    @After
    fun tearDown() {
        runCatching { inst.runOnMainSync { act?.finish() } }
        SystemClock.sleep(300)
        runCatching { server.shutdown() }
    }

    // ------------------------------------------------------------ utilidades

    private fun byText(text: String): UiObject2? =
        device.findObject(By.text(text)) ?: device.findObject(By.text(text.uppercase()))

    private fun awaitObject(description: String, timeoutMs: Long, find: () -> UiObject2?): UiObject2 {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            find()?.let { return it }
            SystemClock.sleep(100)
        }
        throw AssertionError("$description (tempo esgotado)")
    }

    private fun await(description: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return
            SystemClock.sleep(100)
        }
        throw AssertionError("$description (tempo esgotado)")
    }

    private fun textOf(a: RemoteSttActivity, id: Int): String {
        var value = ""
        inst.runOnMainSync {
            value = (a.findViewById<View>(id) as? TextView)?.text?.toString().orEmpty()
        }
        return value
    }

    private fun descOf(a: RemoteSttActivity, id: Int): String {
        var value = ""
        inst.runOnMainSync { value = a.findViewById<View>(id)?.contentDescription?.toString().orEmpty() }
        return value
    }

    private fun visibleOf(a: RemoteSttActivity, id: Int): Boolean {
        var value = false
        inst.runOnMainSync {
            val v = a.findViewById<View>(id)
            value = v != null && v.visibility == View.VISIBLE && v.isShown
        }
        return value
    }

    private fun clickView(a: RemoteSttActivity, id: Int) {
        await("view $id visível", 15_000) { visibleOf(a, id) }
        inst.runOnMainSync {
            val v = a.findViewById<View>(id)
            check(v != null && v.isShown && v.isEnabled) { "view $id não está clicável" }
            v.performClick()
        }
    }

    private fun dismissNativePrompt(): Boolean {
        val no = byText("AGORA NÃO") ?: byText("Agora não") ?: byText("Agora NÃO")
        if (no != null) {
            runCatching { no.click() }
            SystemClock.sleep(250)
            return true
        }
        return false
    }

    /** Abre a tela de Ocorrência e espera o microfone vermelho, sem diálogo na frente. */
    private fun openOccurrence(): RemoteSttActivity {
        val intent = Intent(app, RemoteSttActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
        val a = inst.startActivitySync(intent) as RemoteSttActivity
        act = a
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (dismissNativePrompt()) continue
            if (visibleOf(a, R.id.button_live_mic_stop)) return a
            SystemClock.sleep(100)
        }
        throw AssertionError("microfone vermelho não apareceu na abertura")
    }

    /** Inicia a gravação vermelha, confirmando "Sim" no diálogo de rascunho. */
    private fun iniciarGravacao(a: RemoteSttActivity) {
        val precisaSim = textOf(a, R.id.live_transcript_text).isNotBlank()
        clickView(a, R.id.button_live_mic_stop)
        if (precisaSim) {
            val sim = awaitObject("diálogo Deseja sobrescrever?", 5_000) { byText("Sim") }
            runCatching { sim.click() }
            SystemClock.sleep(300)
        }
    }

    private fun parar(a: RemoteSttActivity) {
        clickView(a, R.id.button_live_mic_stop)
    }

    private fun awaitMarcador(a: RemoteSttActivity, marker: String, timeoutMs: Long = 25_000) {
        await("texto do servidor '$marker'", timeoutMs) {
            textOf(a, R.id.live_transcript_text).contains(marker)
        }
    }

    /**
     * O microfone vermelho está de volta, o botão de pausa/cancelar está
     * escondido e a conclusão terminou de fato. O reset dos botões acontece no
     * Parar, antes da resposta final; por isso o status de "Recebendo/Enviando"
     * também precisa sair — senão uma nova gravação bate em "Aguarde a
     * transcrição definitiva terminar".
     */
    private fun awaitPronto(a: RemoteSttActivity, timeoutMs: Long = 60_000) {
        await("microfone vermelho de volta e conclusão terminada", timeoutMs) {
            val status = textOf(a, R.id.status)
            visibleOf(a, R.id.button_live_mic_stop) &&
                descOf(a, R.id.button_live_mic_stop) == "Transcrição ao vivo" &&
                !visibleOf(a, R.id.button_live_mic_test) &&
                !status.contains("Recebendo a transcrição final") &&
                !status.contains("Enviando áudio integral") &&
                !status.contains("Aguarde a transcrição definitiva")
        }
    }

    private fun assertSemWhisper(a: RemoteSttActivity) {
        val status = textOf(a, R.id.status)
        val progresso = textOf(a, R.id.live_ai_progress)
        val transcript = textOf(a, R.id.live_transcript_text)
        assertFalse("status vazou Whisper: $status", status.contains("Whisper", ignoreCase = true))
        assertFalse("transcript vazou Whisper: $transcript", transcript.contains("Whisper", ignoreCase = true))
        assertFalse(
            "indicador do Whisper no fluxo remoto: $progresso",
            progresso.contains("Whisper", ignoreCase = true) || progresso.contains("Em conclusão"),
        )
        assertNotEquals(
            "botão Cancelar do Whisper apareceu no fluxo remoto",
            "Cancelar transcrição", descOf(a, R.id.button_live_mic_test),
        )
    }

    private fun conferirConclusaoSemWhisper(a: RemoteSttActivity) {
        val status = textOf(a, R.id.status)
        assertFalse(
            "botão Cancelar do Whisper visível na conclusão remota (status=$status)",
            visibleOf(a, R.id.button_live_mic_test),
        )
        assertNotEquals("Cancelar transcrição", descOf(a, R.id.button_live_mic_test))
        val progresso = textOf(a, R.id.live_ai_progress)
        assertFalse("indicador do Whisper na conclusão remota: $progresso", progresso.contains("Em conclusão"))
    }

    private fun contarConexaoOuChunk(prov: Remoto): Int =
        if (prov.isWs) dispatcher.connections.get() else dispatcher.transcribeCount.get()

    /** Nova gravação: começa, o servidor recebe e o Parar devolve o microfone. */
    private fun novaGravacao(a: RemoteSttActivity, prov: Remoto, marker: String) {
        val antes = contarConexaoOuChunk(prov)
        iniciarGravacao(a)
        await("nova gravação chegou ao servidor", 20_000) {
            contarConexaoOuChunk(prov) > antes
        }
        awaitMarcador(a, marker)
        parar(a)
        awaitPronto(a)
        assertTrue("texto sumiu depois da nova gravação", textOf(a, R.id.live_transcript_text).contains(marker))
    }

    private fun registrar(prov: Remoto, caso: Caso, marker: String) {
        val f = File(dirResultados, "resultados.txt")
        f.appendText(
            "${prov.name};${caso.name};$marker;ws=${dispatcher.connections.get()};" +
                "transcribe=${dispatcher.transcribeCount.get()};health=${dispatcher.healthCount.get()};" +
                "queda=${dispatcher.dropCount.get()}\n",
        )
    }

    // ------------------------------------------------------- cenários

    private fun executar(prov: Remoto, caso: Caso) {
        val marker = "INT4B-${prov.name}-${caso.name}-${System.currentTimeMillis()}"
        dispatcher.configurar(prov, caso, marker)
        LocalAsrSettings.setStreamId(prov.id)
        var a = openOccurrence()
        try {
            iniciarGravacao(a)
            awaitMarcador(a, marker)
            when (caso) {
                Caso.SUCESSO -> {
                    parar(a)
                    if (prov.isWs) {
                        await("status de conclusão remota", 6_000) {
                            textOf(a, R.id.status).contains("Recebendo a transcrição final")
                        }
                        conferirConclusaoSemWhisper(a)
                    }
                    awaitPronto(a)
                    assertTrue("texto perdido no sucesso", textOf(a, R.id.live_transcript_text).contains(marker))
                    novaGravacao(a, prov, marker)
                }
                Caso.FALHA -> {
                    if (prov == Remoto.SERVIDOR) {
                        await("servidor respondeu 500 no chunk", 20_000) {
                            dispatcher.transcribeCount.get() >= 2 &&
                                textOf(a, R.id.status).contains("O servidor está indisponível")
                        }
                        assertTrue("texto perdido na falha", textOf(a, R.id.live_transcript_text).contains(marker))
                        parar(a)
                        awaitPronto(a)
                    } else {
                        awaitPronto(a, 75_000)
                        assertTrue(
                            "texto perdido na falha: ${textOf(a, R.id.live_transcript_text)}",
                            textOf(a, R.id.live_transcript_text).contains(marker),
                        )
                    }
                    dispatcher.recuperar()
                    novaGravacao(a, prov, marker)
                }
                Caso.QUEDA -> {
                    if (prov.isWs) {
                        parar(a)
                        awaitPronto(a, 75_000)
                        assertTrue(
                            "texto perdido na queda da conclusão: ${textOf(a, R.id.live_transcript_text)}",
                            textOf(a, R.id.live_transcript_text).contains(marker),
                        )
                    } else {
                        await("queda do servidor no chunk em voo", 20_000) {
                            dispatcher.dropCount.get() >= 1
                        }
                        parar(a)
                        awaitPronto(a)
                        assertTrue(
                            "texto perdido na queda: ${textOf(a, R.id.live_transcript_text)}",
                            textOf(a, R.id.live_transcript_text).contains(marker),
                        )
                    }
                    dispatcher.recuperar()
                    novaGravacao(a, prov, marker)
                }
                Caso.CANCELAR -> {
                    clickView(a, R.id.btnBack)
                    val sim = awaitObject("diálogo Cancelar e sair?", 10_000) { byText("Sim") }
                    runCatching { sim.click() }
                    await("atividade encerrada pelo cancelar", 10_000) { a.isFinishing || a.isDestroyed }
                    SystemClock.sleep(400)
                    dispatcher.recuperar()
                    val reaberta = openOccurrence()
                    a = reaberta
                    assertTrue(
                        "texto recebido não se perdeu no cancelamento",
                        textOf(reaberta, R.id.live_transcript_text).contains(marker),
                    )
                    awaitPronto(reaberta)
                    novaGravacao(reaberta, prov, marker)
                }
            }
            assertSemWhisper(a)
            registrar(prov, caso, marker)
        } finally {
            runCatching { inst.runOnMainSync { a.finish() } }
        }
    }

    // Grok
    @Test(timeout = 240_000) fun grok_sucesso() = executar(Remoto.GROK, Caso.SUCESSO)
    @Test(timeout = 240_000) fun grok_falhaServidor() = executar(Remoto.GROK, Caso.FALHA)
    @Test(timeout = 240_000) fun grok_quedaConclusao() = executar(Remoto.GROK, Caso.QUEDA)
    @Test(timeout = 240_000) fun grok_cancelamento() = executar(Remoto.GROK, Caso.CANCELAR)

    // Deepgram
    @Test(timeout = 240_000) fun deepgram_sucesso() = executar(Remoto.DEEPGRAM, Caso.SUCESSO)
    @Test(timeout = 240_000) fun deepgram_falhaServidor() = executar(Remoto.DEEPGRAM, Caso.FALHA)
    @Test(timeout = 240_000) fun deepgram_quedaConclusao() = executar(Remoto.DEEPGRAM, Caso.QUEDA)
    @Test(timeout = 240_000) fun deepgram_cancelamento() = executar(Remoto.DEEPGRAM, Caso.CANCELAR)

    // Gemini
    @Test(timeout = 240_000) fun gemini_sucesso() = executar(Remoto.GEMINI, Caso.SUCESSO)
    @Test(timeout = 240_000) fun gemini_falhaServidor() = executar(Remoto.GEMINI, Caso.FALHA)
    @Test(timeout = 240_000) fun gemini_quedaConclusao() = executar(Remoto.GEMINI, Caso.QUEDA)
    @Test(timeout = 240_000) fun gemini_cancelamento() = executar(Remoto.GEMINI, Caso.CANCELAR)

    // Servidor próprio (REST)
    @Test(timeout = 240_000) fun servidor_sucesso() = executar(Remoto.SERVIDOR, Caso.SUCESSO)
    @Test(timeout = 240_000) fun servidor_falhaServidor() = executar(Remoto.SERVIDOR, Caso.FALHA)
    @Test(timeout = 240_000) fun servidor_quedaConclusao() = executar(Remoto.SERVIDOR, Caso.QUEDA)
    @Test(timeout = 240_000) fun servidor_cancelamento() = executar(Remoto.SERVIDOR, Caso.CANCELAR)
}
