package br.gov.sp.pcsp.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * INT-35 — instrumento da prova no CPH2747, SÓ na variante `.asracceptance`:
 * alimenta o ao vivo do microfone vermelho pelo servidor local por replay em
 * tempo real (1600 amostras = 100 ms a cada 100 ms, sem microfone), toca
 * Parar no fim do áudio (ou num offset fixado), espera a conclusão e grava o
 * recibo JSON do estado (Activity) + o texto da tela + capturas.
 *
 * O MESMO test APK roda no APK base (com o harness de replay do braço base) e
 * no APK corrigido: o instrumento só usa métodos que ambos expõem
 * (`injectLiveServerReplay`, `liveServerReplaySamples`, `liveServerReceiptJson`,
 * `liveServerPhaseName`). Argumentos (`am instrument -e`):
 *   int35_sid        N1..T6 / LONGA           (arquivo files/int27/audio/<sid>.wav)
 *   int35_offset_ms  offset no WAV (default 0)
 *   int35_len_ms     duração a injetar (default: até o fim)
 *   int35_t_ms       intervalo de prévia t= (default 1000)
 *   int35_mode       full (default) | stop_at
 *   int35_stop_ms    alvo de Parar (modo stop_at), relativo ao início do replay
 *   int35_out        nome do recibo (default <sid>-t<t>-<mode>)
 *   int35_fail       "1" = servidor falso local responde 500 (falha simulada)
 *   int35_shots      "1" = tira PNG durante a fala e na conclusão
 */
@RunWith(AndroidJUnit4::class)
class Int35LiveServerReplayTest {

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    @Test(timeout = 1_500_000)
    fun medir() {
        check(app.packageName.endsWith(".asracceptance")) { "variante de aceite obrigatória: ${app.packageName}" }
        val sid = args.getString("int35_sid") ?: error("int35_sid ausente")
        val tMs = args.getString("int35_t_ms")?.toLongOrNull() ?: 1_000L
        val mode = args.getString("int35_mode") ?: "full"
        val stopMs = args.getString("int35_stop_ms")?.toLongOrNull() ?: -1L
        val fail = args.getString("int35_fail") == "1"
        val shots = args.getString("int35_shots") == "1"
        val out = args.getString("int35_out") ?: "$sid-t${tMs}-${if (mode == "stop_at") "stop$stopMs" else mode}"
        val offsetMs = args.getString("int35_offset_ms")?.toLongOrNull() ?: 0L
        val lenMs = args.getString("int35_len_ms")?.toLongOrNull() ?: 0L

        val wav = File(app.filesDir, "int27/audio/$sid.wav")
        check(wav.isFile) { "áudio ausente: $wav" }
        val startSamples = offsetMs * 16L
        val samples = readWav(wav, startSamples, if (lenMs > 0) lenMs * 16L else Long.MAX_VALUE)
        check(samples.isNotEmpty()) { "recorte vazio de $sid" }
        val pcmBytes = pcm16(samples)
        val audioSha = sha256(pcmBytes)

        val root = File(app.getExternalFilesDir(null), "int35")
        val receipts = File(root, "receipts").apply { mkdirs() }
        val screens = File(root, "screens").apply { mkdirs() }
        val receiptFile = File(receipts, "$out.json")
        val rec = JSONObject()
            .put("schema", "sig-int35-recibo/v1")
            .put("out", out)
            .put("sid", sid)
            .put("offsetMs", offsetMs)
            .put("lenMs", lenMs)
            .put("tMs", tMs)
            .put("mode", mode)
            .put("stopMs", stopMs)
            .put("fail", fail)
            .put("pkg", app.packageName)
            .put("device", android.os.Build.MODEL)
            .put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("audioSamples", samples.size)
            .put("audioMs", samples.size * 1000L / 16_000L)
            .put("audioSha256", audioSha)
            .put("versionName", versionName())
        val screenshots = JSONArray()
        val errors = JSONArray()

        val prefs = app.getSharedPreferences("acceptance_int3a", Context.MODE_PRIVATE)
        val savedPrefs = HashMap<String, String?>()
        for (k in listOf("remote_base", "routes", "red", "white", "token", "log")) {
            savedPrefs[k] = prefs.getString(k, null)
        }
        val previousState = LocalAsrSettings.readStateRaw()
        var failServer: MockWebServer? = null
        var activity: RemoteSttActivity? = null
        try {
            // Health real do servidor (direto, sem o seam de aceite), antes de qualquer redirecionamento.
            rec.put("health", fetchHealth())
            // cenário limpo do seam de aceite
            prefs.edit().remove("routes").remove("red").remove("white").remove("remote_base").putString("token", "int35-$out-${SystemClock.elapsedRealtime()}").commit()
            if (fail) {
                val server = MockWebServer()
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse().setResponseCode(500).setBody("falha simulada INT-35")
                }
                server.start()
                failServer = server
                prefs.edit().putString("remote_base", "http://127.0.0.1:${server.port}").commit()
                rec.put("failServer", "MockWebServer 500 em loopback")
            }
            LocalAsrSettings.setRestId(TranscriptionModelStore.SERVER_NAME)
            LocalAsrSettings.setStreamId(TranscriptionModelStore.SERVER_NAME)

            val started = inst.startActivitySync(
                Intent(app, RemoteSttActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
            ) as RemoteSttActivity
            activity = started
            var startedClock = 0L
            try {
                inst.waitForIdleSync()
                inst.runOnMainSync { started.findViewById<TextView>(R.id.live_transcript_text).text = "" }
                inst.runOnMainSync {
                    started.findViewById<android.widget.CheckBox?>(R.id.checkbox_live_diarize)?.isChecked = false
                    started.findViewById<android.widget.CheckBox?>(R.id.checkbox_live_timestamps)?.isChecked = false
                }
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
                startedClock = SystemClock.elapsedRealtime()
                click(started, R.id.button_live_mic_stop)
                await("ao vivo ativo", 15_000) { started.liveServerPhaseName() == "ACTIVE" }
                rec.put("startElapsed", startedClock)

                val target = if (mode == "stop_at") stopMs * 16L else samples.size.toLong()
                var stopped = false
                var stopTap = 0L
                var stopReplaySamples = 0L
                var liveShot = false
                val deadline = SystemClock.elapsedRealtime() + samples.size * 1000L / 16_000L + 180_000L
                while (!stopped) {
                    check(SystemClock.elapsedRealtime() < deadline) {
                        "timeout sem chegar ao ponto de Parar: replay=${started.liveServerReplaySamples}/$target fase=${started.liveServerPhaseName()}"
                    }
                    val fed = started.liveServerReplaySamples
                    if (shots && !liveShot && fed >= 3_000L * 16L) {
                        liveShot = true
                        screenshots.put(saveScreenshot(inst, File(screens, "$out-durante.png")))
                    }
                    if (fed >= target) {
                        stopReplaySamples = fed.toLong()
                        stopTap = SystemClock.elapsedRealtime()
                        click(started, R.id.button_live_mic_stop)
                        stopped = true
                    } else {
                        SystemClock.sleep(20)
                    }
                }
                rec.put("stopReplaySamples", stopReplaySamples)
                rec.put("stopTapElapsed", stopTap)

                await("conclusão do engine", 120_000) { started.liveServerPhaseName() == "CONCLUDED" }
                val concludedClock = SystemClock.elapsedRealtime()
                rec.put("concludedElapsed", concludedClock)
                rec.put("conclusionMs", concludedClock - stopTap)

                // Texto da tela aparece no handler de conclusão (e o arquivo é escrito em paralelo).
                var screenText = ""
                val textDeadline = SystemClock.elapsedRealtime() + 20_000L
                while (SystemClock.elapsedRealtime() < textDeadline) {
                    inst.runOnMainSync { screenText = started.findViewById<TextView>(R.id.live_transcript_text).text.toString() }
                    val receiptNow = JSONObject(started.liveServerReceiptJson())
                    val expected = receiptNow.optString("displayText", "")
                    if (screenText.trim() == expected.trim()) break
                    SystemClock.sleep(50)
                }
                val textClock = SystemClock.elapsedRealtime()
                rec.put("textVisibleElapsed", textClock)
                rec.put("textVisibleMs", textClock - stopTap)
                rec.put("screenText", screenText)
                if (shots) {
                    SystemClock.sleep(400)
                    screenshots.put(saveScreenshot(inst, File(screens, "$out-conclusao.png")))
                }
                SystemClock.sleep(600)
                rec.put("receipt", JSONObject(started.liveServerReceiptJson()))
                rec.put("packageVersionName", versionName())
            } catch (e: Throwable) {
                errors.put("${e.javaClass.name}: ${e.message}")
                try {
                    rec.put("receiptOnError", JSONObject(started.liveServerReceiptJson()))
                    rec.put("phaseOnError", started.liveServerPhaseName())
                    screenshots.put(saveScreenshot(inst, File(screens, "$out-erro.png")))
                } catch (_: Throwable) {
                }
                throw e
            } finally {
                try {
                    if (shots && fail) screenshots.put(saveScreenshot(inst, File(screens, "$out-falha.png")))
                } catch (_: Throwable) {
                }
                try {
                    inst.runOnMainSync { started.finish() }
                } catch (_: Throwable) {
                }
            }
        } finally {
            try {
                failServer?.shutdown()
            } catch (_: Throwable) {
            }
            // restaura cenário e rota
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

    /** Leva o seletor t= até o valor pedido (botão + do layout de Ocorrência). */
    private fun setPreviewInterval(activity: RemoteSttActivity, tMs: Long) {
        val target = "t = " + String.format(java.util.Locale.US, "%.1f", tMs / 1000.0)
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

    private fun saveScreenshot(inst: android.app.Instrumentation, file: File): String {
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
}
