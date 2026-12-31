package br.gov.sp.pcsp.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * INT-36 — instrumento da prova no PJA110/PJA, SÓ na variante `.asracceptance`.
 *
 * Um caso por invocação (`int36_case`):
 *  - `replay`   : replay em tempo real pelo microfone vermelho do servidor local
 *                 (igual ao INT-35) com servidor real, simulado (`empty` = 200
 *                 vazio, `500` = erro) ou `refused` (porta fechada = falta de
 *                 conexão). `int36_proxy=1` usa um proxy local que encaminha ao
 *                 servidor real e registra cada pedido (bytes do WAV etc.).
 *  - `cancel`   : replay com proxy que atrasa os DEFINITIVOS; ao Parar, espera
 *                 ficar STOPPING e toca em Cancelar; confere recibo, tela,
 *                 botão de refinar e chama o refino da gravação inteira.
 *  - `refine`   : replay curto; depois de concluir, chama o refino (mesmo
 *                 `startRefinement` do diálogo) pelo proxy e registra os pedidos.
 *  - `file`     : transcreve um arquivo inteiro pelo mesmo `sendSingleToServer`
 *                 do fluxo de arquivo, pelo proxy, e registra os pedidos.
 *  - `mic`      : microfone real (sem replay). `int36_auto=1`: toca o microfone,
 *                 espera `int36_lead_ms` + `int36_len_ms` + `int36_tail_ms` e toca
 *                 Parar; `int36_auto=0`: espera toques humanos (ACTIVE e depois
 *                 CONCLUDED). Copia a gravação inteira para o recibo.
 *
 * Recibos e capturas vão para a pasta INTERNA do app (`files/int36/...`):
 * no Android 13 (PJA110) a pasta externa criada por `adb shell` dá EACCES;
 * a leitura no PC é por `adb exec-out run-as <pkg> cat`.
 */
@RunWith(AndroidJUnit4::class)
class Int36LiveServerProofTest {

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    @Test(timeout = 1_500_000)
    fun medir() {
        check(app.packageName.endsWith(".asracceptance")) { "variante de aceite obrigatória: ${app.packageName}" }
        val case = args.getString("int36_case") ?: "replay"
        val out = args.getString("int36_out") ?: "$case-${SystemClock.elapsedRealtime()}"
        val shots = args.getString("int36_shots") == "1"
        val root = File(app.filesDir, "int36")
        val receipts = File(root, "receipts").apply { mkdirs() }
        val screens = File(root, "screens").apply { mkdirs() }
        val recordedDir = File(root, "audio-recorded").apply { mkdirs() }
        val receiptFile = File(receipts, "$out.json")
        val rec = JSONObject()
            .put("schema", "sig-int36-recibo/v1")
            .put("case", case)
            .put("out", out)
            .put("pkg", app.packageName)
            .put("device", android.os.Build.MODEL)
            .put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("versionName", versionName())
            .put("receiptsDir", receipts.absolutePath)
        val screenshots = JSONArray()
        val errors = JSONArray()
        val prefs = app.getSharedPreferences("acceptance_int3a", Context.MODE_PRIVATE)
        val savedPrefs = HashMap<String, String?>()
        for (k in listOf("remote_base", "routes", "red", "white", "token", "log")) savedPrefs[k] = prefs.getString(k, null)
        val previousState = LocalAsrSettings.readStateRaw()
        var server: MockWebServer? = null
        var activity: RemoteSttActivity? = null
        try {
            rec.put("healthBefore", fetchHealth())
            prefs.edit().remove("routes").remove("red").remove("white").remove("remote_base")
                .putString("token", "int36-$out-${SystemClock.elapsedRealtime()}").commit()
            LocalAsrSettings.setRestId(TranscriptionModelStore.SERVER_NAME)
            LocalAsrSettings.setStreamId(TranscriptionModelStore.SERVER_NAME)

            when (case) {
                "replay" -> server = runReplay(rec, screenshots, shots, out)
                "cancel" -> server = runCancel(rec, screenshots, shots, out, recordedDir)
                "refine" -> server = runRefine(rec, screenshots, shots, out, recordedDir)
                "file" -> server = runFile(rec, screenshots, shots, out)
                "mic" -> runMic(rec, screenshots, shots, out, recordedDir)
                else -> error("int36_case inválido: $case")
            }
            rec.put("healthAfter", fetchHealth())
        } catch (e: Throwable) {
            errors.put("${e.javaClass.name}: ${e.message}")
            try {
                val a = activity
                if (a != null) {
                    rec.put("receiptOnError", JSONObject(a.liveServerReceiptJson()))
                    rec.put("phaseOnError", a.liveServerPhaseName())
                    rec.put("statusOnError", a.liveServerStatusTextForProof())
                }
            } catch (_: Throwable) {
            }
            throw e
        } finally {
            try {
                activity?.finish()
            } catch (_: Throwable) {
            }
            try {
                server?.shutdown()
            } catch (_: Throwable) {
            }
            prefs.edit().also { e ->
                for ((k, v) in savedPrefs) {
                    if (v == null) e.remove(k) else e.putString(k, v)
                }
            }.commit()
            LocalAsrSettings.setRestId(previousState.restId)
            LocalAsrSettings.setStreamId(previousState.streamId)
            rec.put("screenshots", screenshots)
            rec.put("errors", errors)
            receiptFile.writeText(rec.toString(2), Charsets.UTF_8)
            assertTrue("erros no instrumento: $errors", errors.length() == 0)
        }
    }

    // --------------------------------------------------------------- casos

    private fun startActivity(mode: String = RemoteSttActivity.MODE_OCCURRENCE): RemoteSttActivity {
        val started = inst.startActivitySync(
            Intent(app, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(RemoteSttActivity.EXTRA_MODE, mode)
        ) as RemoteSttActivity
        inst.waitForIdleSync()
        return started
    }

    private fun applyCleanUi(started: RemoteSttActivity) {
        inst.runOnMainSync {
            started.findViewById<TextView>(R.id.live_transcript_text).text = ""
            started.findViewById<CheckBox?>(R.id.checkbox_live_diarize)?.isChecked = false
            started.findViewById<CheckBox?>(R.id.checkbox_live_timestamps)?.isChecked = false
        }
    }

    private fun setPreviewInterval(activity: RemoteSttActivity, tMs: Long) {
        val target = "t = " + String.format(Locale.US, "%.1f", tMs / 1000.0)
        var text = ""
        inst.runOnMainSync { text = activity.findViewById<TextView>(R.id.input_live_interval)?.text?.toString().orEmpty() }
        if (text == target) return
        await("botão t=+", 15_000) {
            var shown = false
            inst.runOnMainSync {
                shown = activity.findViewById<View>(R.id.button_live_interval_plus)?.isShown == true
            }
            shown
        }
        var guard = 0
        while (text != target && guard < 40) {
            click(activity, R.id.button_live_interval_plus)
            SystemClock.sleep(30)
            inst.runOnMainSync { text = activity.findViewById<TextView>(R.id.input_live_interval)?.text?.toString().orEmpty() }
            guard++
        }
        check(text == target) { "t= não chegou a $target (texto=$text)" }
    }

    private fun runReplay(rec: JSONObject, screenshots: JSONArray, shots: Boolean, out: String): MockWebServer? {
        val sid = args.getString("int36_sid") ?: error("int36_sid ausente")
        val tMs = args.getString("int36_t_ms")?.toLongOrNull() ?: 1_000L
        val mode = args.getString("int36_mode") ?: "full"
        val stopMs = args.getString("int36_stop_ms")?.toLongOrNull() ?: -1L
        val offsetMs = args.getString("int36_offset_ms")?.toLongOrNull() ?: 0L
        val lenMs = args.getString("int36_len_ms")?.toLongOrNull() ?: 0L
        val serverMode = args.getString("int36_server") ?: "real"
        rec.put("sid", sid).put("tMs", tMs).put("mode", mode).put("stopMs", stopMs)
            .put("offsetMs", offsetMs).put("lenMs", lenMs).put("serverMode", serverMode)

        var mock: MockWebServer? = null
        var activeProxy: ProofServer? = null
        when (serverMode) {
            "real" -> {}
            "empty" -> {
                val threshold = args.getString("int36_empty_threshold")?.toLongOrNull()
                    ?: error("int36_empty_threshold ausente")
                val s = MockWebServer()
                s.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val body = request.body.readByteArray()
                        val data = wavDataBytes(body)
                        val text = if (data >= threshold) "" else "prévia simulada do trecho"
                        return MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                            .setBody(JSONObject().put("text", text).toString())
                    }
                }
                s.start()
                mock = s
                prefs().edit().putString("remote_base", "http://127.0.0.1:${s.port}").commit()
                rec.put("serverUrl", "MockWebServer local (200 vazio)")
                rec.put("emptyResponseBody", "{\"text\":\"\"}")
            }
            "500" -> {
                val s = MockWebServer()
                s.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse().setResponseCode(500).setBody("falha simulada INT-36")
                }
                s.start()
                mock = s
                prefs().edit().putString("remote_base", "http://127.0.0.1:${s.port}").commit()
                rec.put("serverUrl", "MockWebServer local (500)")
            }
            "refused" -> {
                prefs().edit().putString("remote_base", "http://127.0.0.1:9").commit()
                rec.put("serverUrl", "porta fechada local (falta de conexão)")
            }
            "proxy" -> {
                val p = ProofServer()
                p.start()
                activeProxy = p
                mock = p.server
                prefs().edit().putString("remote_base", p.baseUrl()).commit()
                rec.put("proxyStarted", true)
                rec.put("proxyAtStart", p.snapshot())
            }
            else -> error("int36_server inválido: $serverMode")
        }
        val proxy = activeProxy

        val wav = File(app.filesDir, "int27/audio/$sid.wav")
        check(wav.isFile) { "áudio ausente: $wav" }
        val samples = readWav(wav, offsetMs * 16L, if (lenMs > 0) lenMs * 16L else Long.MAX_VALUE)
        check(samples.isNotEmpty()) { "recorte vazio de $sid" }
        val audioSha = sha256(pcm16(samples))
        rec.put("audioSamples", samples.size).put("audioMs", samples.size * 1000L / 16_000L)
            .put("audioSha256", audioSha)

        val prefs = prefs()
        prefs.edit().putString("token", "int36-$out-${SystemClock.elapsedRealtime()}").commit()
        val started = startActivity()
        try {
            applyCleanUi(started)
            setPreviewInterval(started, tMs)
            inst.runOnMainSync { started.injectLiveServerReplay(samples) }
            rec.put("replaySamplesInjected", started.liveServerReplaySamples)
            await("botão do microfone vermelho", 30_000) {
                var ok = false
                inst.runOnMainSync {
                    val v = started.findViewById<View>(R.id.button_live_mic_stop)
                    ok = v != null && v.isShown && v.isEnabled
                }
                ok
            }
            val startedClock = SystemClock.elapsedRealtime()
            click(started, R.id.button_live_mic_stop)
            await("ao vivo ativo", 15_000) { started.liveServerPhaseName() == "ACTIVE" }
            rec.put("startElapsed", startedClock)

            val target = if (mode == "stop_at") stopMs * 16L else samples.size.toLong()
            var stopTap = 0L
            var stopReplaySamples = 0L
            var liveShot = false
            var warningSnapshot: JSONObject? = null
            val deadline = SystemClock.elapsedRealtime() + samples.size * 1000L / 16_000L + 180_000L
            while (true) {
                check(SystemClock.elapsedRealtime() < deadline) {
                    "timeout sem chegar ao ponto de Parar: replay=${started.liveServerReplaySamples}/$target fase=${started.liveServerPhaseName()}"
                }
                val fed = started.liveServerReplaySamples
                if (shots && !liveShot && fed >= 3_000L * 16L) {
                    liveShot = true
                    screenshots.put(saveScreenshot(File(screensDir(), "$out-durante.png")))
                }
                if (serverMode == "refused" && warningSnapshot == null) {
                    val rc = JSONObject(started.liveServerReceiptJson())
                    if (rc.optBoolean("connectionWarning", false)) {
                        val snap = JSONObject()
                            .put("receipt", rc)
                            .put("statusText", started.liveServerStatusTextForProof())
                            .put("phase", started.liveServerPhaseName())
                            .put("totalSamples", rc.optLong("totalSamples", 0L))
                            .put("replaySamples", fed)
                            .put("elapsedMs", SystemClock.elapsedRealtime() - startedClock)
                        warningSnapshot = snap
                        rec.put("warningSnapshot", snap)
                        if (shots) screenshots.put(saveScreenshot(File(screensDir(), "$out-aviso-conexao.png")))
                    }
                }
                if (fed >= target) {
                    stopReplaySamples = fed.toLong()
                    stopTap = SystemClock.elapsedRealtime()
                    click(started, R.id.button_live_mic_stop)
                    break
                }
                SystemClock.sleep(20)
            }
            rec.put("stopReplaySamples", stopReplaySamples)
            rec.put("stopTapElapsed", stopTap)
            if (warningSnapshot != null) {
                rec.put("totalSamplesAfterWarning", JSONObject(started.liveServerReceiptJson()).optLong("totalSamples", 0L))
            }

            await("conclusão do engine", 180_000) { started.liveServerPhaseName() == "CONCLUDED" }
            val concludedClock = SystemClock.elapsedRealtime()
            rec.put("concludedElapsed", concludedClock)
            rec.put("conclusionMs", concludedClock - stopTap)
            collectAfterStop(started, rec, screenshots, shots, out, stopTap, recordedDir = null)
            rec.put("receipt", JSONObject(started.liveServerReceiptJson()))
            rec.put("statusText", started.liveServerStatusTextForProof())
            rec.put("refineVisible", started.liveServerRefineVisibleForProof())
            if (proxy != null) rec.put("proxy", proxy.snapshot())
        } finally {
            try {
                inst.runOnMainSync { started.finish() }
            } catch (_: Throwable) {
            }
        }
        return mock
    }

    private fun runCancel(rec: JSONObject, screenshots: JSONArray, shots: Boolean, out: String, recordedDir: File): MockWebServer {
        val sid = args.getString("int36_sid") ?: "T3"
        val tMs = args.getString("int36_t_ms")?.toLongOrNull() ?: 1_000L
        val stopMs = args.getString("int36_stop_ms")?.toLongOrNull() ?: 30_000L
        val delayMs = args.getString("int36_final_delay_ms")?.toLongOrNull() ?: 5_000L
        val p = ProofServer(delayFinalsMs = delayMs)
        p.start()
        prefs().edit().putString("remote_base", p.baseUrl())
            .putString("token", "int36-$out-${SystemClock.elapsedRealtime()}").commit()
        rec.put("sid", sid).put("tMs", tMs).put("stopMs", stopMs).put("finalDelayMs", delayMs)
        val wav = File(app.filesDir, "int27/audio/$sid.wav")
        val samples = readWav(wav, 0L, stopMs * 16L)
        rec.put("audioSamples", samples.size).put("audioSha256", sha256(pcm16(samples)))
        val started = startActivity()
        try {
            applyCleanUi(started)
            setPreviewInterval(started, tMs)
            inst.runOnMainSync { started.injectLiveServerReplay(samples) }
            await("botão do microfone vermelho", 30_000) {
                var ok = false
                inst.runOnMainSync {
                    val v = started.findViewById<View>(R.id.button_live_mic_stop)
                    ok = v != null && v.isShown && v.isEnabled
                }
                ok
            }
            click(started, R.id.button_live_mic_stop)
            await("ao vivo ativo", 15_000) { started.liveServerPhaseName() == "ACTIVE" }
            val target = samples.size.toLong()
            val deadline = SystemClock.elapsedRealtime() + stopMs + 120_000L
            while (started.liveServerReplaySamples < target) {
                check(SystemClock.elapsedRealtime() < deadline) { "replay não chegou ao Parar" }
                SystemClock.sleep(20)
            }
            val stopTap = SystemClock.elapsedRealtime()
            click(started, R.id.button_live_mic_stop)
            rec.put("stopTapElapsed", stopTap)
            await("fase STOPPING (conclusão em curso)", 30_000) { started.liveServerPhaseName() == "STOPPING" }
            rec.put("stoppingElapsed", SystemClock.elapsedRealtime())
            // espera prévias em voo chegarem (os definitivos estão atrasados pelo proxy)
            val previewDeadline = SystemClock.elapsedRealtime() + 2_500L
            while (SystemClock.elapsedRealtime() < previewDeadline) {
                val rc = JSONObject(started.liveServerReceiptJson())
                if (rc.optString("displayText").isNotBlank()) break
                SystemClock.sleep(50)
            }
            rec.put("receiptBeforeCancel", JSONObject(started.liveServerReceiptJson()))
            rec.put("textBeforeCancel", started.liveServerStatusTextForProof())
            click(started, R.id.button_live_mic_test)
            await("fase CANCELLED", 15_000) { started.liveServerPhaseName() == "CANCELLED" }
            rec.put("cancelledElapsed", SystemClock.elapsedRealtime())
            SystemClock.sleep(600)
            val rc = JSONObject(started.liveServerReceiptJson())
            rec.put("receiptAfterCancel", rc)
            rec.put("displayTextAfterCancel", rc.optString("displayText"))
            rec.put("statusTextAfterCancel", started.liveServerStatusTextForProof())
            rec.put("phaseAfterCancel", started.liveServerPhaseName())
            var screenText = ""
            inst.runOnMainSync { screenText = started.findViewById<TextView>(R.id.live_transcript_text)?.text?.toString().orEmpty() }
            rec.put("screenTextAfterCancel", screenText)
            var refineVisible = false
            val refineDeadline = SystemClock.elapsedRealtime() + 5_000L
            while (SystemClock.elapsedRealtime() < refineDeadline) {
                inst.runOnMainSync { refineVisible = started.liveServerRefineVisibleForProof() }
                if (refineVisible) break
                SystemClock.sleep(50)
            }
            rec.put("refineVisible", refineVisible)
            if (shots) screenshots.put(saveScreenshot(File(File(app.filesDir, "int36/screens"), "$out-cancelado.png")))
            val audioFile = copyRecorded(started, recordedDir, out, rec)
            rec.put("recordedAudioPresente", audioFile != null)
            // refino depois de Cancelar: um pedido, áudio inteiro, pelo proxy
            if (refineVisible && audioFile != null) {
                p.clear()
                var ok = false
                inst.runOnMainSync { ok = started.liveServerStartRefineForProof() }
                rec.put("refineStartOk", ok)
                if (ok) {
                    val refineStartTs = SystemClock.elapsedRealtime()
                    rec.put("refineStartTs", refineStartTs)
                    await("refino terminar", 120_000) { !started.liveServerRefiningForProof() }
                    val statusDeadline = SystemClock.elapsedRealtime() + 10_000L
                    while (SystemClock.elapsedRealtime() < statusDeadline &&
                        started.liveServerStatusTextForProof().startsWith("Refinando")
                    ) SystemClock.sleep(50)
                    rec.put("refineMs", SystemClock.elapsedRealtime() - refineStartTs)
                    rec.put("refineStatus", started.liveServerStatusTextForProof())
                    rec.put("proxyRefine", p.snapshot())
                    rec.put("sttCountRefine", p.sttSince(refineStartTs))
                    rec.put("recordedDataBytes", audioFile.length() - 44L)
                    if (shots) screenshots.put(saveScreenshot(File(File(app.filesDir, "int36/screens"), "$out-refinado.png")))
                }
            }
            rec.put("proxyAll", p.snapshot())
        } finally {
            try {
                inst.runOnMainSync { started.finish() }
            } catch (_: Throwable) {
            }
        }
        return p.server
    }

    private fun runRefine(rec: JSONObject, screenshots: JSONArray, shots: Boolean, out: String, recordedDir: File): MockWebServer {
        val sid = args.getString("int36_sid") ?: "T3"
        val lenMs = args.getString("int36_len_ms")?.toLongOrNull() ?: 8_000L
        val p = ProofServer()
        p.start()
        prefs().edit().putString("remote_base", p.baseUrl())
            .putString("token", "int36-$out-${SystemClock.elapsedRealtime()}").commit()
        val wav = File(app.filesDir, "int27/audio/$sid.wav")
        val samples = readWav(wav, 0L, lenMs * 16L)
        val started = startActivity()
        try {
            applyCleanUi(started)
            setPreviewInterval(started, 1_000L)
            inst.runOnMainSync { started.injectLiveServerReplay(samples) }
            await("botão do microfone vermelho", 30_000) {
                var ok = false
                inst.runOnMainSync {
                    val v = started.findViewById<View>(R.id.button_live_mic_stop)
                    ok = v != null && v.isShown && v.isEnabled
                }
                ok
            }
            click(started, R.id.button_live_mic_stop)
            await("ao vivo ativo", 15_000) { started.liveServerPhaseName() == "ACTIVE" }
            val target = samples.size.toLong()
            val waitDeadline = SystemClock.elapsedRealtime() + 120_000L + lenMs
            while (started.liveServerReplaySamples < target) {
                check(SystemClock.elapsedRealtime() < waitDeadline) { "replay não chegou ao fim" }
                SystemClock.sleep(20)
            }
            val stopTap = SystemClock.elapsedRealtime()
            click(started, R.id.button_live_mic_stop)
            await("conclusão do engine", 180_000) { started.liveServerPhaseName() == "CONCLUDED" }
            rec.put("conclusionMs", SystemClock.elapsedRealtime() - stopTap)
            rec.put("receipt", JSONObject(started.liveServerReceiptJson()))
            var refineVisible = false
            val deadline = SystemClock.elapsedRealtime() + 8_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                inst.runOnMainSync { refineVisible = started.liveServerRefineVisibleForProof() }
                if (refineVisible) break
                SystemClock.sleep(50)
            }
            rec.put("refineVisible", refineVisible)
            val audioFile = copyRecorded(started, recordedDir, out, rec)
            check(refineVisible && audioFile != null) { "refino não ficou disponível: visible=$refineVisible audio=${audioFile != null}" }
            p.clear()
            var ok = false
            val refineStartTs = SystemClock.elapsedRealtime()
            inst.runOnMainSync { ok = started.liveServerStartRefineForProof() }
            rec.put("refineStartTs", refineStartTs)
            rec.put("refineStartOk", ok)
            check(ok) { "refino não iniciou" }
            await("refino terminar", 180_000) { !started.liveServerRefiningForProof() }
            val statusDeadline = SystemClock.elapsedRealtime() + 10_000L
            while (SystemClock.elapsedRealtime() < statusDeadline &&
                started.liveServerStatusTextForProof().startsWith("Refinando")
            ) SystemClock.sleep(50)
            rec.put("refineMs", SystemClock.elapsedRealtime() - refineStartTs)
            rec.put("refineStatus", started.liveServerStatusTextForProof())
            rec.put("proxy", p.snapshot())
            rec.put("sttCountRefine", p.sttSince(refineStartTs))
            rec.put("recordedDataBytes", audioFile.length() - 44L)
            if (shots) screenshots.put(saveScreenshot(File(File(app.filesDir, "int36/screens"), "$out-refinado.png")))
        } finally {
            try {
                inst.runOnMainSync { started.finish() }
            } catch (_: Throwable) {
            }
        }
        return p.server
    }

    private fun runFile(rec: JSONObject, screenshots: JSONArray, shots: Boolean, out: String): MockWebServer {
        val sid = args.getString("int36_sid") ?: "T3"
        val p = ProofServer()
        p.start()
        prefs().edit().putString("remote_base", p.baseUrl())
            .putString("token", "int36-$out-${SystemClock.elapsedRealtime()}").commit()
        val wav = File(app.filesDir, "int27/audio/$sid.wav")
        check(wav.isFile) { "áudio ausente: $wav" }
        val started = startActivity()
        try {
            inst.waitForIdleSync()
            p.clear()
            var ok = false
            val fileStartTs = SystemClock.elapsedRealtime()
            inst.runOnMainSync { ok = started.liveServerStartFileForProof(wav) }
            rec.put("fileStartTs", fileStartTs)
            rec.put("fileStartOk", ok)
            check(ok) { "transcrição de arquivo não iniciou" }
            await("transcrição do arquivo terminar", 240_000) { started.liveServerFileForProofDone() }
            rec.put("fileMs", SystemClock.elapsedRealtime() - fileStartTs)
            rec.put("fileText", started.liveServerFileForProofText())
            rec.put("fileBytes", wav.length())
            rec.put("fileDataBytes", wav.length() - 44L)
            rec.put("proxy", p.snapshot())
            rec.put("sttCountFile", p.sttSince(fileStartTs))
            if (shots) screenshots.put(saveScreenshot(File(File(app.filesDir, "int36/screens"), "$out-arquivo.png")))
        } finally {
            try {
                inst.runOnMainSync { started.finish() }
            } catch (_: Throwable) {
            }
        }
        return p.server
    }

    private fun runMic(rec: JSONObject, screenshots: JSONArray, shots: Boolean, out: String, recordedDir: File) {
        val sid = args.getString("int36_sid") ?: "T3"
        val auto = args.getString("int36_auto") != "0"
        val leadMs = args.getString("int36_lead_ms")?.toLongOrNull() ?: 4_000L
        val lenMs = args.getString("int36_len_ms")?.toLongOrNull()
            ?: error("int36_len_ms ausente (duração da sessão sintética tocada)")
        val tailMs = args.getString("int36_tail_ms")?.toLongOrNull() ?: 800L
        val proxyOn = args.getString("int36_proxy") != "0"
        rec.put("sid", sid).put("auto", auto).put("leadMs", leadMs).put("lenMs", lenMs).put("tailMs", tailMs)
            .put("proxyOn", proxyOn)
        val p = if (proxyOn) ProofServer() else null
        p?.start()
        if (p != null) {
            prefs().edit().putString("remote_base", p.baseUrl())
                .putString("token", "int36-$out-${SystemClock.elapsedRealtime()}").commit()
        }
        val started = startActivity()
        try {
            applyCleanUi(started)
            setPreviewInterval(started, 1_000L)
            await("botão do microfone vermelho", 30_000) {
                var ok = false
                inst.runOnMainSync {
                    val v = started.findViewById<View>(R.id.button_live_mic_stop)
                    ok = v != null && v.isShown && v.isEnabled
                }
                ok
            }
            val t0 = SystemClock.elapsedRealtime()
            if (auto) {
                click(started, R.id.button_live_mic_stop)
                await("ao vivo ativo", 15_000) { started.liveServerPhaseName() == "ACTIVE" }
                val activeAt = SystemClock.elapsedRealtime()
                rec.put("activeElapsed", activeAt)
                android.util.Log.i("Int36Proof", "INT36_MIC_READY $out t0=$activeAt")
                if (shots) {
                    SystemClock.sleep(300)
                    screenshots.put(saveScreenshot(File(File(app.filesDir, "int36/screens"), "$out-durante.png")))
                }
                val stopAt = activeAt + leadMs + lenMs + tailMs
                while (SystemClock.elapsedRealtime() < stopAt) SystemClock.sleep(20)
                rec.put("autoStopElapsed", SystemClock.elapsedRealtime())
                click(started, R.id.button_live_mic_stop)
            } else {
                await("toque humano no microfone (ACTIVE)", 120_000) { started.liveServerPhaseName() == "ACTIVE" }
                rec.put("activeElapsed", SystemClock.elapsedRealtime())
                await("toque humano em Parar e conclusão", 300_000) {
                    started.liveServerPhaseName() == "CONCLUDED" || started.liveServerPhaseName() == "CANCELLED"
                }
                rec.put("humanStopOrEndElapsed", SystemClock.elapsedRealtime())
            }
            await("conclusão do engine", 180_000) { started.liveServerPhaseName() == "CONCLUDED" }
            rec.put("concludedElapsed", SystemClock.elapsedRealtime())
            if (auto) rec.put("conclusionMs", SystemClock.elapsedRealtime() - (rec.optLong("autoStopElapsed", t0)))
            var screenText = ""
            val textDeadline = SystemClock.elapsedRealtime() + 20_000L
            while (SystemClock.elapsedRealtime() < textDeadline) {
                inst.runOnMainSync { screenText = started.findViewById<TextView>(R.id.live_transcript_text)?.text?.toString().orEmpty() }
                val expected = JSONObject(started.liveServerReceiptJson()).optString("displayText", "")
                if (screenText.trim() == expected.trim()) break
                SystemClock.sleep(50)
            }
            rec.put("screenText", screenText)
            rec.put("receipt", JSONObject(started.liveServerReceiptJson()))
            rec.put("statusText", started.liveServerStatusTextForProof())
            if (p != null) rec.put("proxy", p.snapshot())
            if (shots) screenshots.put(saveScreenshot(File(File(app.filesDir, "int36/screens"), "$out-conclusao.png")))
            copyRecorded(started, recordedDir, out, rec)
        } finally {
            try {
                inst.runOnMainSync { started.finish() }
            } catch (_: Throwable) {
            }
            try {
                p?.server?.shutdown()
            } catch (_: Throwable) {
            }
        }
    }

    // --------------------------------------------------------------- apoio

    private fun collectAfterStop(
        started: RemoteSttActivity,
        rec: JSONObject,
        screenshots: JSONArray,
        shots: Boolean,
        out: String,
        stopTap: Long,
        recordedDir: File?,
    ) {
        var screenText = ""
        val textDeadline = SystemClock.elapsedRealtime() + 20_000L
        while (SystemClock.elapsedRealtime() < textDeadline) {
            inst.runOnMainSync { screenText = started.findViewById<TextView>(R.id.live_transcript_text)?.text?.toString().orEmpty() }
            val expected = JSONObject(started.liveServerReceiptJson()).optString("displayText", "")
            if (screenText.trim() == expected.trim()) break
            SystemClock.sleep(50)
        }
        rec.put("textVisibleElapsed", SystemClock.elapsedRealtime())
        rec.put("textVisibleMs", SystemClock.elapsedRealtime() - stopTap)
        rec.put("screenText", screenText)
        if (shots) {
            SystemClock.sleep(400)
            screenshots.put(saveScreenshot(File(File(app.filesDir, "int36/screens"), "$out-conclusao.png")))
        }
        if (recordedDir != null) copyRecorded(started, recordedDir, out, rec)
    }

    private fun copyRecorded(started: RemoteSttActivity, dir: File, out: String, rec: JSONObject): File? {
        var file: File? = null
        inst.runOnMainSync { file = started.liveServerRecordedAudioForProof() }
        val src = file ?: return null
        val dst = File(dir, "$out.wav")
        try {
            src.inputStream().use { i -> FileOutputStream(dst).use { o -> i.copyTo(o) } }
            rec.put("recordedAudioBytes", dst.length())
            rec.put("recordedAudioDataBytes", dst.length() - 44L)
            rec.put("recordedAudioSha256", sha256(dst.readBytes()))
            return dst
        } catch (e: Throwable) {
            rec.put("recordedAudioCopyError", e.javaClass.name + ": " + e.message)
            return null
        }
    }

    private fun prefs() = app.getSharedPreferences("acceptance_int3a", Context.MODE_PRIVATE)

    private fun screensDir(): File = File(app.filesDir, "int36/screens").apply { mkdirs() }

    private fun click(activity: RemoteSttActivity, id: Int) {
        inst.runOnMainSync {
            val v = activity.findViewById<View>(id)
            check(v != null && v.performClick()) { "clique falhou: ${activity.resources.getResourceEntryName(id)}" }
        }
    }

    private fun await(message: String, timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < deadline) { "timeout: $message" }
            SystemClock.sleep(20)
        }
    }

    private fun versionName(): String = try {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
    } catch (_: Throwable) {
        "?"
    }

    private fun fetchHealth(): JSONObject {
        return try {
            val request = Request.Builder().url(ServiceEndpoints.GRANITE_STT_REST.trimEnd('/') + "/health").build()
            OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build().newCall(request).execute().use { r ->
                JSONObject().put("http", r.code).put("body", r.body?.string().orEmpty())
            }
        } catch (e: Throwable) {
            JSONObject().put("error", e.javaClass.name)
        }
    }

    private fun saveScreenshot(file: File): String {
        val bmp = inst.uiAutomation.takeScreenshot()
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        return file.name
    }

    private fun pcm16(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Dados do WAV (sem cabeçalho de 44 B) achado no corpo multipart; 0 se não achar. */
    private fun wavDataBytes(body: ByteArray): Int {
        var i = 0
        while (i + 12 <= body.size) {
            if (body[i] == 'R'.code.toByte() && body[i + 1] == 'I'.code.toByte() &&
                body[i + 2] == 'F'.code.toByte() && body[i + 3] == 'F'.code.toByte() &&
                body[i + 8] == 'W'.code.toByte() && body[i + 9] == 'A'.code.toByte() &&
                body[i + 10] == 'V'.code.toByte() && body[i + 11] == 'E'.code.toByte()
            ) {
                val chunk = (body[i + 4].toInt() and 0xFF) or ((body[i + 5].toInt() and 0xFF) shl 8) or
                    ((body[i + 6].toInt() and 0xFF) shl 16) or ((body[i + 7].toInt() and 0xFF) shl 24)
                return chunk - 36
            }
            i++
        }
        return 0
    }

    /** WAV PCM16 16 kHz mono (little endian); lê só o recorte pedido. */
    private fun readWav(file: File, offsetSamples: Long, maxSamples: Long): ShortArray {
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(12)
            raf.readFully(head)
            check(String(head, 0, 4, Charsets.US_ASCII) == "RIFF" && String(head, 8, 4, Charsets.US_ASCII) == "WAVE") {
                "não é WAV: $file"
            }
            var dataOff = -1L
            var dataLen = 0L
            while (raf.filePointer + 8 <= raf.length()) {
                val ch = ByteArray(8)
                raf.readFully(ch)
                val id = String(ch, 0, 4, Charsets.US_ASCII)
                val len = (ch[4].toLong() and 0xFF) or ((ch[5].toLong() and 0xFF) shl 8) or
                    ((ch[6].toLong() and 0xFF) shl 16) or ((ch[7].toLong() and 0xFF) shl 24)
                if (id == "data") {
                    dataOff = raf.filePointer
                    dataLen = len
                    break
                }
                raf.seek(raf.filePointer + len + (len and 1L))
            }
            check(dataOff >= 0) { "WAV sem chunk data: $file" }
            val total = (dataLen / 2L).toInt()
            val start = offsetSamples.coerceAtLeast(0).toInt()
            val n = minOf(total - start, maxSamples.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            check(n > 0) { "recorte inválido: total=$total start=$start" }
            raf.seek(dataOff + start * 2L)
            val raw = ByteArray(n * 2)
            raf.readFully(raw)
            val out = ShortArray(n)
            for (i in 0 until n) {
                out[i] = ((raw[2 * i].toInt() and 0xFF) or (raw[2 * i + 1].toInt() shl 8)).toShort()
            }
            return out
        }
    }

    /**
     * Proxy local de aceite: encaminha cada pedido ao servidor real (DNS do
     * aparelho), registra caminho/bytes/WAV e pode atrasar os pedidos que não
     * são prévias (WAV cujo tamanho não é múltiplo de 32.000 B = 1 s).
     */
    private inner class ProofServer(private val delayFinalsMs: Long = 0L) {
        val server = MockWebServer()
        private val recorded = java.util.Collections.synchronizedList(ArrayList<JSONObject>())
        private val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).callTimeout(180, TimeUnit.SECONDS)
            .build()

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body.readByteArray()
                    val rawPath = request.path ?: "/"
                    val method = request.method ?: "GET"
                    val data = wavDataBytes(body)
                    val isFinal = data > 0 && (data % 32_000) != 0
                    if (delayFinalsMs > 0 && isFinal) Thread.sleep(delayFinalsMs)
                    val target = "http://servidor:8100" + rawPath
                    val rb = Request.Builder().url(target)
                    if (method == "GET" || method == "HEAD") {
                        rb.method(method, null)
                    } else {
                        val ct = request.getHeader("Content-Type") ?: "application/octet-stream"
                        rb.method(method, body.toRequestBody(ct.toMediaType()))
                    }
                    request.headers.names().forEach { name ->
                        val lower = name.lowercase()
                        if (lower != "host" && lower != "content-length" && lower != "connection" && lower != "transfer-encoding") {
                            request.headers.values(name).forEach { v -> runCatching { rb.header(name, v) } }
                        }
                    }
                    try {
                        client.newCall(rb.build()).execute().use { resp ->
                            val rbBody = resp.body?.bytes() ?: ByteArray(0)
                            val entry = JSONObject()
                                .put("path", rawPath.substringBefore('?'))
                                .put("method", method)
                                .put("bytes", body.size)
                                .put("wavDataBytes", data)
                                .put("finalLike", isFinal)
                                .put("status", resp.code)
                                .put("responseBytes", rbBody.size)
                                .put("responseBody", rbBody.toString(Charsets.UTF_8))
                                .put("ts", SystemClock.elapsedRealtime())
                            recorded.add(entry)
                            return MockResponse().setResponseCode(resp.code)
                                .setHeader("Content-Type", resp.header("Content-Type") ?: "application/json")
                                .setBody(Buffer().write(rbBody))
                        }
                    } catch (e: Throwable) {
                        recorded.add(JSONObject().put("path", rawPath.substringBefore('?')).put("method", method)
                            .put("bytes", body.size).put("wavDataBytes", data).put("error", e.javaClass.name)
                            .put("ts", SystemClock.elapsedRealtime()))
                        return MockResponse().setResponseCode(502).setBody("proxy: ${e.javaClass.simpleName}")
                    }
                }
            }
        }

        fun start() = server.start()
        fun baseUrl(): String = "http://127.0.0.1:${server.port}"
        fun clear() = recorded.clear()
        fun sttCount(): Int = recorded.count {
            !it.optString("path").endsWith("/health") && it.optString("method") == "POST"
        }
        fun sttSince(ts: Long): Int = recorded.count {
            it.optLong("ts", -1L) >= ts && !it.optString("path").endsWith("/health") && it.optString("method") == "POST"
        }
        fun snapshot(): JSONArray = JSONArray().also { arr -> synchronized(recorded) { recorded.forEach { arr.put(it) } } }

    }
}
