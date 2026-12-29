package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * INT-28 — apoio aos testes de aceite no aparelho. Usa somente caminhos reais
 * do app (instalação, arquivo em lote, ao vivo por replay, recusa) e grava os
 * recibos no sandbox da variante `.asracceptance`. Não limpa preferências nem
 * diretórios alheios; quem chama preserva/restaura o que alterar.
 */
internal object Int28Apoio {
    val app: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    val inst get() = InstrumentationRegistry.getInstrumentation()
    val device: UiDevice get() = UiDevice.getInstance(inst)

    fun checkAcceptance(c: Context = app) {
        check(c.packageName.endsWith(".asracceptance")) { "rode com -PlocalAsrAcceptance=true: ${c.packageName}" }
    }

    fun dir(rel: String): File = File(app.filesDir, "int28/$rel").apply { parentFile?.mkdirs() }

    fun reciboDir(): File = dir("recibos").apply { mkdirs() }

    fun json(nome: String, obj: JSONObject) {
        val f = File(reciboDir(), nome)
        f.parentFile?.mkdirs()
        f.writeText(obj.toString(2), Charsets.UTF_8)
    }

    fun jsonl(nome: String, obj: JSONObject) {
        val f = File(reciboDir(), nome)
        f.parentFile?.mkdirs()
        f.appendText(obj.toString() + "\n", Charsets.UTF_8)
    }

    fun texto(nome: String): String {
        val f = File(reciboDir(), nome)
        f.parentFile?.mkdirs()
        f.writeText(nome + "\n", Charsets.UTF_8)
        return f.absolutePath
    }

    fun audio(sid: String): File = File(app.filesDir, "int27/audio/$sid.wav").also {
        check(it.isFile && it.length() > 1000L) { "áudio ausente: $it" }
    }

    fun audioCompartilhavel(sid: String): File {
        val src = audio(sid)
        val dst = File(app.cacheDir, "int28/audio/${src.name}").apply { parentFile?.mkdirs() }
        if (!dst.isFile || dst.length() != src.length()) src.copyTo(dst, overwrite = true)
        return dst
    }

    fun aguardar(msg: String, timeoutMs: Long, cond: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching(cond).getOrDefault(false)) return
            SystemClock.sleep(100)
        }
        throw AssertionError("$msg (tempo esgotado ${timeoutMs}ms)")
    }

    fun aguardarUi(msg: String, timeoutMs: Long, find: () -> UiObject2?): UiObject2 {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            find()?.let { return it }
            SystemClock.sleep(150)
        }
        throw AssertionError("$msg (tempo esgotado ${timeoutMs}ms)")
    }

    fun dismissNative(): Boolean {
        val no = device.findObject(By.text("AGORA NÃO")) ?: device.findObject(By.text("Agora não"))
        if (no == null) return false
        val clicou = try {
            no.click(); true
        } catch (_: Throwable) {
            false
        }
        SystemClock.sleep(200)
        return clicou
    }

    fun snap(nome: String): String {
        val f = File(app.getExternalFilesDir(null), "int28-capturas/$nome.png").apply { parentFile?.mkdirs() }
        runCatching { device.takeScreenshot(f) }
        return f.absolutePath
    }

    fun pssKb(): Int = runCatching {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid())).firstOrNull()?.totalPss ?: -1
    }.getOrDefault(-1)

    fun thermal(): Int = runCatching {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.currentThermalStatus
    }.getOrDefault(0)

    fun bateriaTempC(): Float = runCatching {
        val i = app.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1) / 10f
    }.getOrDefault(-1f)

    /**
     * Snapshot/restauração das preferências que os testes de aceite tocam.
     * Não apaga dados de produção (outra variante) nem `acceptance_int3a`.
     */
    class PrefsSnapshot(private val nome: String, private val valores: Map<String, Any?>) {
        fun restore() {
            val p = app.getSharedPreferences(nome, Context.MODE_PRIVATE)
            val ed = p.edit().clear()
            for ((k, v) in valores) when (v) {
                null -> ed.remove(k)
                is String -> ed.putString(k, v)
                is Int -> ed.putInt(k, v)
                is Long -> ed.putLong(k, v)
                is Float -> ed.putFloat(k, v)
                is Boolean -> ed.putBoolean(k, v)
                is Set<*> -> ed.putStringSet(k, v.filterIsInstance<String>().toSet())
                else -> error("tipo nao suportado em $nome/$k: ${v.javaClass}")
            }
            check(ed.commit()) { "falha ao restaurar preferências $nome" }
        }
    }

    fun snapshotPrefs(vararg nomes: String): List<PrefsSnapshot> = nomes.map { nome ->
        val p = app.getSharedPreferences(nome, Context.MODE_PRIVATE)
        PrefsSnapshot(nome, p.all.toMap())
    }

    fun prepararInstalacao(model: WhisperLocalModel, route: PreviewBlockRoute, timeoutMs: Long = 3_600_000L): String {
        val ops = LocalAsrHost.operations()
        val key = WhisperModelKey.forModel(model)
        val jobKey = "int28-install:$key"
        val handle = WhisperLocalAndroid.startInstallJob(
            app, model, route, ops, key, jobKey,
        ) ?: error("instalação já em andamento para ${model.key}")
        val result = handle.awaitResult(timeoutMs, TimeUnit.MILLISECONDS)
        return "${result.status} ${result.message}"
    }

    /** Caminhos de instalação publicados no SM8550 (sem nível de SoC). */
    fun afirmarPastasSm8550(model: WhisperLocalModel) {
        check(android.os.Build.SOC_MODEL.equals("SM8550", ignoreCase = true)) { "aparelho não é SM8550" }
        val dir = when (model) {
            WhisperLocalModel.TINY -> File(app.noBackupFilesDir, "whisper-npu-float/whisper-tiny/1")
            WhisperLocalModel.BASE -> File(app.noBackupFilesDir, "whisper-npu-float/whisper-base/1")
            WhisperLocalModel.SMALL -> File(app.noBackupFilesDir, "whisper-npu-w8a16/whisper-small/1")
            WhisperLocalModel.V3TURBO -> File(app.noBackupFilesDir, "whisper-npu/3")
        }
        check(dir.isDirectory) { "pasta SM8550 esperada ausente: $dir" }
        check(!File(app.noBackupFilesDir, "whisper-npu-float/SM8850").exists()) { "nível SM8850 inesperado no PJA" }
        check(!File(app.noBackupFilesDir, "whisper-npu/SM8850").exists()) { "nível SM8850 inesperado no PJA" }
    }

    data class Lote(
        val sessionDir: File,
        val txt: File,
        val textos: Map<String, String>,
        val status: String,
        val amostrasAntes: Int,
        val pssPicoKb: Int,
        val thermalAntes: Int,
        val thermalDepois: Int,
        val duracaoMs: Long,
    )

    /**
     * Roda arquivo pelo caminho REAL da tela: ACTION_SEND_MULTIPLE +
     * RemoteSttActivity, botão Transcrever e escrita do relatório de sessão.
     * [modelIds] são IDs de lote (LocalAsrCatalog.*), a rota já escolhida.
     */
    fun rodarLote(
        tag: String,
        modelIds: List<String>,
        sids: List<String>,
        timeoutMs: Long = 1_800_000L,
    ): Lote {
        checkAcceptance()
        val raiz = File(app.getExternalFilesDir(null) ?: app.filesDir, "Granite Speech")
        val antes = raiz.listFiles().orEmpty().filter { it.isDirectory }.toSet()
        val orig = LocalAsrSettings.readStateRaw()
        val origSerial = LocalAsrSettings.batchSerial()
        val pss = mutableListOf<Int>()
        val parar = java.util.concurrent.atomic.AtomicBoolean(false)
        val th = Thread {
            while (!parar.get()) {
                pss.add(pssKb())
                SystemClock.sleep(3000)
            }
        }
        var act: Activity? = null
        try {
            LocalAsrSettings.setBatchIds(modelIds)
            LocalAsrSettings.setBatchSerial(true)
            val uris = sids.map { sid ->
                val f = audioCompartilhavel(sid)
                FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", f)
            }
            val intent = Intent(app, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_TRANSCRIPTION)
                .setAction(Intent.ACTION_SEND_MULTIPLE)
                .setType("audio/wav")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(uris))
            val clip = ClipData.newUri(app.contentResolver, "int28", uris.first())
            for (u in uris.drop(1)) clip.addItem(ClipData.Item(u))
            intent.clipData = clip
            val tAntes = thermal()
            th.start()
            val t0 = SystemClock.elapsedRealtime()
            act = inst.startActivitySync(intent)
            dismissNative()
            aguardarUi("arquivos selecionados no lote $tag", 120_000) {
                device.findObject(By.res(app.packageName, "selected_file"))?.takeIf { it.text?.contains("arquivo") == true }
            }
            snap("lote-$tag-selecionado")
            aguardarUi("botão Transcrever habilitado no lote $tag", 120_000) {
                device.findObject(By.res(app.packageName, "button_transcribe"))?.takeIf { it.isEnabled }
            }
            inst.runOnMainSync {
                val b = act!!.findViewById<View>(R.id.button_transcribe)
                check(b.isEnabled) { "Transcrever desabilitado" }
                check(b.performClick()) { "clique em Transcrever recusado" }
            }
            aguardar("sessão de saída do lote $tag criada", 180_000) {
                raiz.listFiles().orEmpty().any { it.isDirectory && it !in antes }
            }
            val sessao = raiz.listFiles().orEmpty().first { it.isDirectory && it !in antes }
            snap("lote-$tag-inicio")
            aguardar("relatório do lote $tag escrito", timeoutMs) {
                val f = File(sessao, "transcricoes.txt")
                f.isFile && f.length() > 0L && runCatching {
                    val st = act!!.findViewById<TextView>(R.id.status).text?.toString().orEmpty()
                    st.contains("Lote concluído") || st.contains("Transcrição cancelada") ||
                        st.contains("Erro") || st.contains("Falha")
                }.getOrDefault(false)
            }
            val t1 = SystemClock.elapsedRealtime()
            SystemClock.sleep(400)
            var st = ""
            runCatching {
                inst.runOnMainSync { st = act!!.findViewById<TextView>(R.id.status).text?.toString().orEmpty() }
            }
            val dirTxt = File(sessao, "Transcricoes")
            val map = dirTxt.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".txt") }
                .associate { it.name to it.readText(Charsets.UTF_8) }
            val txt = File(sessao, "transcricoes.txt")
            // cópia para o sandbox estável de recibos (o pull do host lê files/int27)
            val dest = dir("recibos/lotes/$tag").apply { mkdirs() }
            txt.copyTo(File(dest, "transcricoes.txt"), overwrite = true)
            File(sessao, "transcricoes.html").takeIf { it.isFile }?.copyTo(File(dest, "transcricoes.html"), overwrite = true)
            File(sessao, "status.txt").writeText(st, Charsets.UTF_8)
            for ((nome, texto) in map) File(dest, "textos/$nome").apply { parentFile?.mkdirs() }.writeText(texto, Charsets.UTF_8)
            File(dest, "recibo.json").writeText(JSONObject().put("sessionDir", sessao.absolutePath)
                .put("modelIds", JSONArray(modelIds)).put("sids", JSONArray(sids))
                .put("status", st).put("ms", t1 - t0).put("pss_pico_kb", pss.maxOrNull() ?: -1)
                .put("thermal_antes", tAntes).put("thermal_depois", thermal())
                .put("textos", map.size).toString(2), Charsets.UTF_8)
            snap("lote-$tag-resultado")
            return Lote(sessao, txt, map, st, modelIds.size, pss.maxOrNull() ?: -1, tAntes, thermal(), t1 - t0)
        } finally {
            parar.set(true)
            runCatching { th.join(2_000) }
            runCatching { act?.let { a -> inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(250)
            LocalAsrSettings.setBatchSerial(origSerial)
            LocalAsrSettings.setBatchIds(orig.batchIds)
            LocalAsrSettings.setStreamId(orig.streamId)
            LocalAsrSettings.setRestId(orig.restId)
        }
    }
}
