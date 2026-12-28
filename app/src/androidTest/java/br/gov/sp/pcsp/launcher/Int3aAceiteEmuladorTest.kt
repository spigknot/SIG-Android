package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * INT-3A §4 — roteiro de aceite no EMULADOR da variante `.asracceptance`
 * (simulador de motor/rotas em `src/main/loader-acceptance`), com captura de
 * cada estado. Prova visual + asserts de UI/estado.
 */
@RunWith(AndroidJUnit4::class)
class Int3aAceiteEmuladorTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(inst)
    private val pkg: String get() = app.packageName
    private lateinit var capturas: File

    @Before
    fun setUp() {
        check(pkg.endsWith(".asracceptance")) { "rode com -PlocalAsrAcceptance=true: $pkg" }
        capturas = File(app.getExternalFilesDir(null) ?: app.filesDir, "capturas")
        capturas.mkdirs()
        // A primeira migração do estado escolhe os padrões; force-a ANTES de
        // fixar as preferências do cenário (senão o teste é sobrescrito).
        runCatching {
            val valid = (TranscriptionModelStore.remoteNames() +
                LocalAsrCatalog.offlineIds(true) +
                LocalAsrCatalog.onlineIds(true)).toSet()
            LocalAsrSettings.ensureMigrated(valid)
        }
        runCatching { device.wakeUp() }
        runCatching { inst.uiAutomation.waitForIdle(500, 5000) }
    }

    // ------------------------------------------------------------- helpers

    private fun prefs() = app.getSharedPreferences("acceptance_int3a", Context.MODE_PRIVATE)

    private fun scenario(routes: String = "", red: String = "", white: String = ""): String {
        val token = "int3a-${System.currentTimeMillis()}"
        prefs().edit()
            .putString("token", token)
            .putString("routes", routes)
            .putString("red", red)
            .putString("white", white)
            .putString("log", "")
            .commit()
        LocalAsrSettings.setWhisperEmulated(true)
        return token
    }

    private fun setWhiteScenario(value: String) {
        prefs().edit().putString("white", value).commit()
    }

    private fun log(): String = prefs().getString("log", "").orEmpty()

    private fun clearRoutes() {
        for (m in WhisperLocalModel.entries) LocalAsrSettings.setWhisperRoute(m, null)
    }

    private fun shot(name: String) {
        runCatching { inst.uiAutomation.waitForIdle(200, 1_000) }
        val bmp: Bitmap = inst.uiAutomation.takeScreenshot()
        FileOutputStream(File(capturas, "$name.png")).use {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun await(description: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return
            Thread.sleep(100)
        }
        throw AssertionError(
            "Estado não observado em ${timeoutMs}ms: $description\n" +
                "log(acceptance)=\n${log()}\n" +
                "janela:\n${windowTexts()}",
        )
    }

    private fun windowTexts(): String {
        val out = ArrayList<String>()
        fun walk(node: android.view.accessibility.AccessibilityNodeInfo?) {
            if (node == null) return
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        runCatching { walk(inst.uiAutomation.rootInActiveWindow) }
        return out.joinToString("\n").take(3000)
    }

    private fun byRes(resId: String): UiObject2? = device.findObject(By.res(pkg, resId))

    private fun byText(text: String): UiObject2? =
        device.findObject(By.text(text)) ?: device.findObject(By.text(text.uppercase()))

    private fun byTextContains(part: String): UiObject2? =
        device.findObject(By.textContains(part)) ?: device.findObject(By.textContains(part.uppercase()))

    private fun awaitObject(description: String, timeoutMs: Long = 20_000, find: () -> UiObject2?): UiObject2 {
        await(description, timeoutMs) { find() != null }
        return find() ?: throw AssertionError("objeto não encontrado: $description")
    }

    private fun clickTextExact(text: String, timeoutMs: Long = 20_000) {
        awaitObject("texto exato '$text'", timeoutMs) { byText(text) }.click()
    }

    private fun clickTextContains(text: String, timeoutMs: Long = 20_000) {
        awaitObject("texto contém '$text'", timeoutMs) { byTextContains(text) }.click()
    }

    private fun textOf(act: Activity, id: Int): String {
        var value = ""
        inst.runOnMainSync {
            value = (act.findViewById<View>(id) as? TextView)?.text?.toString().orEmpty()
        }
        return value
    }

    private fun visibleOf(act: Activity, id: Int): Boolean {
        var value = false
        inst.runOnMainSync {
            val v = act.findViewById<View>(id)
            value = v != null && v.visibility == View.VISIBLE && v.isShown
        }
        return value
    }

    private fun clickView(act: Activity, id: Int) {
        await("view $id clicável") { visibleOf(act, id) }
        inst.runOnMainSync {
            val v = act.findViewById<View>(id)
            check(v != null && v.isShown && v.isEnabled) { "view $id não está clicável" }
            v.performClick()
        }
    }

    private fun finishQuietly(act: Activity) {
        runCatching { inst.runOnMainSync { act.finish() } }
        SystemClock.sleep(300)
    }

    private fun currentResumed(): Activity? {
        var found: Activity? = null
        inst.runOnMainSync {
            found = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .lastOrNull { !it.isFinishing }
        }
        return found
    }

    /**
     * O app de produto oferece baixar os componentes nativos a cada abertura
     * enquanto eles não existem; no aceite simulado o roteiro recusa ("Agora
     * não") para não baixar 56 MB nem bloquear o teste.
     */
    private fun dismissNativePrompt(timeoutMs: Long = 2_500) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val no = byText("AGORA NÃO") ?: byText("Agora não") ?: byTextContains("AGORA N")
            if (no != null) {
                runCatching { no.click() }
                SystemClock.sleep(300)
                return
            }
            if (byRes("button_live_mic_stop") != null || byRes("button_recording_action") != null ||
                byRes("stt_rest_selector") != null || byRes("selected_file") != null
            ) {
                // A tela do teste já está viva; o diálogo de nativos pode ainda
                // estar abrindo — espera mais um pouco por ele.
            }
            SystemClock.sleep(100)
        }
    }

    private fun launchRemote(intent: Intent): RemoteSttActivity {
        app.startActivity(intent)
        var act: RemoteSttActivity? = null
        await("RemoteSttActivity aberta", 30_000) {
            val cur = currentResumed()
            if (cur is RemoteSttActivity && !cur.isFinishing) {
                act = cur
                true
            } else false
        }
        dismissNativePrompt()
        return act!!
    }

    private fun openOccurrence(): RemoteSttActivity = launchRemote(
        Intent(app, RemoteSttActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE),
    )

    private fun openTranscription(): RemoteSttActivity = launchRemote(
        Intent(app, RemoteSttActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_TRANSCRIPTION),
    )

    private fun testPcm(samples: Int = 16_000): ShortArray = ShortArray(samples) { i ->
        (if ((i / 160) % 4 == 3) 30 else (6000 * if (i % 2 == 0) 1 else -1)).toShort()
    }

    private fun awaitStatusContains(act: Activity, part: String, timeoutMs: Long = 20_000) {
        await("status contém '$part'", timeoutMs) {
            textOf(act, R.id.status).contains(part, ignoreCase = true)
        }
    }

    private fun awaitTextContains(act: Activity, part: String, timeoutMs: Long = 20_000) {
        await("texto contém '$part'", timeoutMs) {
            textOf(act, R.id.live_transcript_text).contains(part)
        }
    }

    private fun injectReplay(act: RemoteSttActivity, samples: ShortArray) {
        inst.runOnMainSync { act.injectLocalReplay(samples) }
    }

    private fun waitReplay(act: RemoteSttActivity, samples: ShortArray, timeoutMs: Long = 30_000) {
        await("replay ${samples.size} amostras", timeoutMs) { act.replaySamples >= samples.size }
    }

    /** Inicia o microfone vermelho confirmando "Sim" se houver rascunho anterior. */
    private fun startRedMic(act: Activity) {
        clickView(act, R.id.button_live_mic_stop)
        val deadline = SystemClock.elapsedRealtime() + 900
        while (SystemClock.elapsedRealtime() < deadline) {
            if (byText("Deseja sobrescrever?") != null) {
                clickTextExact("Sim")
                SystemClock.sleep(250)
                return
            }
            SystemClock.sleep(50)
        }
    }

    private fun runWhiteRecording(act: RemoteSttActivity, samples: ShortArray) {
        injectReplay(act, samples)
        clickView(act, R.id.button_recording_action)
        waitReplay(act, samples)
        clickView(act, R.id.button_recording_action)
    }

    private fun wavFile(name: String, samples: ShortArray = testPcm(16_000)): File {
        val file = File(app.cacheDir, name)
        val floats = FloatArray(samples.size) { samples[it] / 32768f }
        WhisperPcm16Wav.write(file, WhisperPcm16Wav.floatsToPcm16(floats))
        return file
    }

    // ---------------------------------------------------- Configurações

    @Test
    fun t01_configuracoesEstados() {
        // 1) nenhuma rota pronta (zero modelos locais/rotas)
        scenario(routes = "")
        clearRoutes()
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        openSettingsUi()
        try {
            val s = awaitSettingsActivity()
            await("config sem rota do Base") {
                visibleOf(s, R.id.stt_rest_unavailable) &&
                    textOf(s, R.id.stt_rest_unavailable).contains("Modelo indisponível")
            }
            shot("config-sem-rota")
        } finally {
            closeSettingsUi()
        }

        // 2) uma rota pronta
        scenario(routes = "base:cpp")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        openSettingsUi()
        try {
            val s = awaitSettingsActivity()
            await("rota única visível") {
                textOf(s, R.id.stt_rest_route).contains("Rota: CPU (whisper.cpp)")
            }
            shot("config-uma-rota")
        } finally {
            closeSettingsUi()
        }

        // 3) várias rotas: escolha, escolhida e cancelamento
        scenario(routes = "tiny:cpp,base:cpp,base:ort_cpu")
        clearRoutes()
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_TINY_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_TINY_STREAM_ID)
        openSettingsUi()
        try {
            val s = awaitSettingsActivity()
            selectSpinnerUi(s, "Whisper Base")
            await("diálogo de escolha de rota") {
                byTextContains("Escolha a rota de Local (Whisper Base)") != null
            }
            shot("config-varias-rotas-escolha")
            clickTextExact("CPU (Onnx RT)")
            await("rota escolhida Onnx RT") {
                textOf(s, R.id.stt_rest_route).contains("Rota: CPU (Onnx RT)")
            }
            assertEquals(PreviewBlockRoute.ORT_CPU, LocalAsrSettings.whisperRoute(WhisperLocalModel.BASE))
            shot("config-varias-rotas-escolhida")

            // Cancelar volta à seleção anterior (Tiny) sem trocar a rota salva.
            LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, null)
            selectSpinnerUi(s, "Whisper Tiny")
            await("Tiny aplicado") { textOf(s, R.id.stt_rest_route).contains("CPU (whisper.cpp)") }
            selectSpinnerUi(s, "Whisper Base")
            await("chooser reaberto") {
                byTextContains("Escolha a rota de Local (Whisper Base)") != null
            }
            shot("config-varias-rotas-escolha-2")
            clickTextExact("Cancelar")
            await("diálogo fechado") { byTextContains("Escolha a rota de") == null }
            await("seleção anterior mantida") {
                LocalAsrSettings.readStateRaw().restId == LocalAsrCatalog.WHISPER_TINY_ID
            }
            shot("config-cancelar-mantem-anterior")
        } finally {
            closeSettingsUi()
        }

        // 4) rota gravada sumiu (NPU não está pronta): escolha com motivo
        scenario(routes = "tiny:cpp,base:cpp")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.ORT_NPU.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_TINY_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_TINY_STREAM_ID)
        openSettingsUi()
        try {
            val s = awaitSettingsActivity()
            selectSpinnerUi(s, "Whisper Base")
            await("diálogo de rota indisponível") { byTextContains("Rota indisponível") != null }
            await("motivo da rota NPU") { byTextContains("NPU") != null }
            shot("config-rota-sumiu")
            clickTextExact("Cancelar")
            await("diálogo de rota fechado") { byTextContains("Rota indisponível") == null }
        } finally {
            closeSettingsUi()
        }

        // 5) Streaming emulado habilitado (Base × whisper.cpp medido) e "?"
        scenario(routes = "tiny:cpp,base:cpp,base:ort_cpu")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_TINY_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        openSettingsUi()
        try {
            val s = awaitSettingsActivity()
            await("linha do Streaming emulado visível") {
                visibleOf(s, R.id.stt_whisper_emulated_row)
            }
            await("checkbox marcada e habilitada") {
                val cb = s.findViewById<android.widget.CheckBox>(R.id.stt_whisper_emulated)
                visibleOf(s, R.id.stt_whisper_emulated_row) && cb.isEnabled && cb.isChecked
            }
            shot("config-streaming-emulado")
            clickView(s, R.id.stt_whisper_emulated_help)
            await("ajuda da rota whisper.cpp") {
                byTextContains("Streaming emulado (whisper.cpp)") != null
            }
            await("números medidos na ajuda") {
                byTextContains("23 a 24 s") != null && byTextContains("6,0 a 7,6 s") != null
            }
            shot("config-ajuda-emulado")
            runCatching { device.pressBack() }
            await("ajuda fechada") { byTextContains("Streaming emulado (whisper.cpp)") == null }
        } finally {
            closeSettingsUi()
        }
    }

    private fun awaitSettingsActivity(): ModelSettingsActivity {
        var found: ModelSettingsActivity? = null
        await("ModelSettingsActivity ativa") {
            val cur = currentResumed()
            if (cur is ModelSettingsActivity && !cur.isFinishing) {
                found = cur
                true
            } else false
        }
        return found!!
    }

    private fun spinnerItems(act: Activity, id: Int): List<String> {
        var items: List<String> = emptyList()
        inst.runOnMainSync {
            val sp = act.findViewById<Spinner>(id)
            val ad = sp?.adapter
            items = if (ad == null) emptyList() else (0 until ad.count).map { ad.getItem(it).toString() }
        }
        return items
    }

    private fun openSettingsUi() {
        app.startActivity(
            Intent(app, ModelSettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        awaitSettingsActivity()
        await("Configurações visível") { byRes("stt_rest_selector") != null }
    }

    private fun closeSettingsUi() {
        repeat(3) {
            if (currentResumed() is ModelSettingsActivity) runCatching { device.pressBack() }
            SystemClock.sleep(300)
        }
        await("Configurações fechada", 10_000) { currentResumed() !is ModelSettingsActivity }
    }

    private fun selectSpinnerUi(act: ModelSettingsActivity, labelPart: String) {
        await("opção '$labelPart' no seletor de modelos", 30_000) {
            spinnerItems(act, R.id.stt_rest_selector).any { it.contains(labelPart) }
        }
        SystemClock.sleep(700)
        inst.runOnMainSync {
            val sp = act.findViewById<Spinner>(R.id.stt_rest_selector)
            val idx = (0 until sp.adapter.count).first {
                sp.adapter.getItem(it).toString().contains(labelPart)
            }
            sp.setSelection(idx)
        }
        SystemClock.sleep(200)
    }
    // ---------------------------------------------------- microfone branco

    @Test
    fun t02_brancoCompletoEParcial() {
        scenario(routes = "base:cpp", white = "complete")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        var act = openOccurrence()
        try {
            val pcm = testPcm(16_000)
            runWhiteRecording(act, pcm)
            await("progresso branco") {
                textOf(act, R.id.status).contains("(30%)") ||
                    textOf(act, R.id.status).contains("(70%)")
            }
            shot("branco-progresso")
            awaitTextContains(act, "Texto branco completo simulado.", 20_000)
            shot("branco-completo")
        } finally {
            finishQuietly(act)
        }

        scenario(routes = "base:cpp", white = "partial")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        act = openOccurrence()
        try {
            runWhiteRecording(act, testPcm(16_000))
            awaitTextContains(act, "Texto branco parcial simulado.")
            awaitStatusContains(act, "Transcrição incompleta: faltam trechos do que foi falado.")
            shot("branco-parcial")
        } finally {
            finishQuietly(act)
        }
    }

    @Test
    fun t03_brancoFalhaNpuUmaEDuasRotasEErroAbertura() {
        // 1 rota de CPU: diálogo de confirmação
        scenario(routes = "base:cpp", white = "npu_fail_once")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        var act = openOccurrence()
        try {
            runWhiteRecording(act, testPcm(16_000))
            await("diálogo falha NPU") { byText("Falha na rota NPU") != null }
            await("mensagem com reason + CPU") { byTextContains("falha NPU simulada") != null }
            shot("branco-falha-npu-1-rota")
            clickTextExact("Refazer na CPU")
            awaitTextContains(act, "Texto branco refeito na CPU.", 20_000)
            shot("branco-refeito-cpu")
        } finally {
            finishQuietly(act)
        }

        // 2 rotas de CPU: escolher
        scenario(routes = "base:cpp,base:ort_cpu", white = "npu_fail_once")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        act = openOccurrence()
        try {
            runWhiteRecording(act, testPcm(16_000))
            await("diálogo falha NPU 2 rotas") { byText("Falha na rota NPU") != null }
            shot("branco-falha-npu-2-rotas")
            clickTextExact("Escolher rota")
            await("diálogo de escolha da CPU") { byText("Rota de CPU para refazer") != null }
            shot("branco-escolher-rota")
            clickTextExact("CPU (Onnx RT)")
            awaitTextContains(act, "Texto branco refeito na CPU.", 20_000)
            shot("branco-refeito-cpu-2rotas")
        } finally {
            finishQuietly(act)
        }

        // erro de abertura: título próprio (não é falha de NPU)
        scenario(routes = "base:cpp", white = "open_error")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        act = openOccurrence()
        try {
            runWhiteRecording(act, testPcm(16_000))
            await("diálogo de abertura") { byText("Whisper local indisponível") != null }
            await("motivo da abertura") { byTextContains("Falha simulada ao abrir") != null }
            assertTrue("não pode virar Falha na rota NPU", byText("Falha na rota NPU") == null)
            shot("branco-erro-abertura")
        } finally {
            finishQuietly(act)
        }

        // NPU no meio do arquivo: mostra parcial e oferece refazer
        scenario(routes = "base:cpp", white = "npu_partial_once")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        act = openOccurrence()
        try {
            runWhiteRecording(act, testPcm(64_000))
            awaitTextContains(act, "Texto antes da falha NPU.", 30_000)
            awaitStatusContains(act, "Transcrição parcial: npu caiu no meio", 30_000)
            await("diálogo de refazer no parcial NPU") { byText("Falha na rota NPU") != null }
            shot("branco-parcial-npu")
            clickTextExact("Refazer na CPU")
            awaitTextContains(act, "Texto refeito na CPU após parcial.", 20_000)
            shot("branco-parcial-npu-refeito")
        } finally {
            finishQuietly(act)
        }
    }

    // ---------------------------------------------------- microfone vermelho

    @Test
    fun t04_vermelhoFalaConclusaoEFinal() {
        scenario(routes = "base:cpp", red = "full")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        val act = openOccurrence()
        try {
            injectReplay(act, testPcm(16_000))
            startRedMic(act)
            awaitTextContains(act, "Texto ao vivo simulado durante a fala.", 20_000)
            shot("vermelho-fala")
            clickView(act, R.id.button_live_mic_stop)
            awaitStatusContains(act, "Em conclusão")
            // Na conclusão não há Pausar: o botão é Cancelar visível.
            await("botão Cancelar visível na conclusão") {
                var d = ""
                inst.runOnMainSync {
                    d = act.findViewById<View>(R.id.button_live_mic_test).contentDescription?.toString().orEmpty()
                }
                d == "Cancelar transcrição" && visibleOf(act, R.id.button_live_mic_test)
            }
            shot("vermelho-conclusao")
            awaitTextContains(act, "Texto final simulado do microfone vermelho.", 20_000)
            shot("vermelho-final")
        } catch (e: AssertionError) {
            shot("vermelho-falha")
            throw e
        } finally {
            finishQuietly(act)
        }
    }

    @Test
    fun t05_vermelhoParcialCancelarECarga() {
        // parcial
        scenario(routes = "base:cpp", red = "partial")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        var act = openOccurrence()
        try {
            injectReplay(act, testPcm(16_000))
            startRedMic(act)
            awaitTextContains(act, "Texto ao vivo simulado durante a fala.", 20_000)
            clickView(act, R.id.button_live_mic_stop)
            awaitStatusContains(act, "Em conclusão")
            awaitStatusContains(act, "Transcrição incompleta: faltam trechos do que foi falado.", 20_000)
            awaitTextContains(act, "Texto final parcial simulado.", 20_000)
            shot("vermelho-parcial")
        } finally {
            finishQuietly(act)
        }

        // cancelar na carga
        scenario(routes = "base:cpp", red = "slow_open")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        act = openOccurrence()
        try {
            injectReplay(act, testPcm(8_000))
            startRedMic(act)
            awaitStatusContains(act, "Carregando modelo local")
            shot("vermelho-carga")
            clickView(act, R.id.button_live_mic_stop)
            awaitStatusContains(act, "Carregamento local cancelado")
            shot("vermelho-carga-cancelada")
        } finally {
            finishQuietly(act)
        }

        // cancelar na fala (caminho de cancelamento sem gravar nova gravação)
        scenario(routes = "base:cpp", red = "full")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        act = openOccurrence()
        try {
            injectReplay(act, testPcm(16_000))
            startRedMic(act)
            awaitTextContains(act, "Texto ao vivo simulado durante a fala.", 20_000)
            shot("vermelho-antes-cancelar-fala")
            inst.runOnMainSync {
                val m = act.javaClass.getDeclaredMethod(
                    "stopLocalLiveMicTranscription", Boolean::class.javaPrimitiveType,
                )
                m.isAccessible = true
                m.invoke(act, false)
            }
            awaitStatusContains(act, "Transcrição ao vivo encerrada", 15_000)
            shot("vermelho-cancelar-fala")
        } finally {
            finishQuietly(act)
        }

        // cancelar na conclusão pelo botão visível
        scenario(routes = "base:cpp", red = "full")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        act = openOccurrence()
        try {
            injectReplay(act, testPcm(16_000))
            startRedMic(act)
            awaitTextContains(act, "Texto ao vivo simulado durante a fala.", 20_000)
            clickView(act, R.id.button_live_mic_stop)
            awaitStatusContains(act, "Em conclusão")
            awaitObject("Cancelar transcrição (desc)") {
                device.findObject(By.desc("Cancelar transcrição"))
            }
            shot("vermelho-conclusao-cancelar-visivel")
            awaitObject("toque no Cancelar") { device.findObject(By.desc("Cancelar transcrição")) }.click()
            awaitStatusContains(act, "Transcrição ao vivo encerrada", 15_000)
            assertTrue("cancelamento da conclusão registrado", log().contains("live_request_cancel"))
            shot("vermelho-conclusao-cancelada")
        } finally {
            finishQuietly(act)
        }
    }

    @Test
    fun t06_vermelhoFalhaNpuRefazMesmoAudioESair() {
        scenario(routes = "base:ort_npu,base:cpp", red = "npu_fail", white = "red_retry")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.ORT_NPU.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        val act = openOccurrence()
        try {
            val pcm = testPcm(48_000)
            injectReplay(act, pcm)
            startRedMic(act)
            awaitTextContains(act, "Texto em andamento antes da falha da NPU.", 20_000)
            await("diálogo falha NPU no vermelho") { byText("Falha na rota NPU") != null }
            shot("vermelho-falha-npu")
            SystemClock.sleep(300)
            if (byText("Escolher rota") != null) {
                clickTextExact("Escolher rota")
                await("rota de CPU do refazer") { byText("Rota de CPU para refazer") != null }
                shot("vermelho-escolher-rota")
                clickTextExact("CPU (whisper.cpp)")
            } else {
                clickTextExact("Refazer na CPU")
            }
            await("motor da CPU abriu o áudio gravado") { log().contains("offline_call") }
            SystemClock.sleep(400)
            val gravadas = act.replaySamples
            awaitTextContains(act, "Refeito na CPU com ", 20_000)
            await("texto novo completo na tela") {
                textOf(act, R.id.live_transcript_text).startsWith("Refeito na CPU com ")
            }
            val novo = textOf(act, R.id.live_transcript_text)
            val m = Regex("Refeito na CPU com (\\d+) amostras").find(novo)
            assertNotNull("texto do refazer sem contagem: $novo", m)
            val amostras = m!!.groupValues[1].toInt()
            assertTrue("áudio gravado preservado: $amostras amostras (replay=$gravadas)", amostras > 0)
            assertEquals("o refazer usou o mesmo áudio gravado", gravadas, amostras)
            assertTrue("refazer registrado no simulador", log().contains("offline_call"))
            shot("vermelho-refeito-cpu")
        } finally {
            finishQuietly(act)
        }

        // sair da tela (portrait fixo): encerra a sessão e cancela o produtor
        scenario(routes = "base:cpp", red = "full")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        val act2 = openOccurrence()
        try {
            injectReplay(act2, testPcm(16_000))
            startRedMic(act2)
            awaitTextContains(act2, "Texto ao vivo simulado durante a fala.", 20_000)
            shot("vermelho-antes-sair-da-tela")
            inst.runOnMainSync { act2.finish() }
            await("saída cancelou a sessão") {
                val l = log()
                l.contains("live_request_cancel") || l.contains("live_cancel") || l.contains("live_close")
            }
            SystemClock.sleep(300)
        } finally {
            SystemClock.sleep(300)
        }
    }

    // ---------------------------------------------------- arquivo, lote e refinamento

    private fun sendFiles(files: List<File>, multiple: Boolean): RemoteSttActivity {
        val uris = ArrayList<Uri>()
        for (f in files) {
            uris += FileProvider.getUriForFile(app, "$pkg.fileprovider", f)
        }
        val intent = Intent(app, RemoteSttActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_TRANSCRIPTION)
        if (multiple) {
            intent.setAction(Intent.ACTION_SEND_MULTIPLE).setType("audio/wav")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        } else {
            intent.setAction(Intent.ACTION_SEND).setType("audio/wav")
                .putExtra(Intent.EXTRA_STREAM, uris.single())
        }
        app.startActivity(intent)
        var act: RemoteSttActivity? = null
        await("RemoteSttActivity aberta (arquivos)", 30_000) {
            val cur = currentResumed()
            if (cur is RemoteSttActivity && !cur.isFinishing) {
                act = cur
                true
            } else false
        }
        dismissNativePrompt()
        return act!!
    }

    private fun runBatchThroughUi() {
        val act = openTranscription()
        await("botão transcrever habilitado") {
            byRes("button_transcribe")?.isEnabled == true
        }
        byRes("button_transcribe")!!.click()
        act
    }

    @Test
    fun t07_arquivoELote() {
        // Arquivo único completo
        scenario(routes = "base:cpp", white = "complete")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setBatchIds(listOf(LocalAsrCatalog.WHISPER_BASE_ID))
        LocalAsrSettings.setBatchSerial(true)
        var act = sendFiles(listOf(wavFile("int3a-a.wav")), multiple = false)
        try {
            await("1 arquivo selecionado") { byRes("selected_file")?.text?.contains("1") == true }
            clickTextExact("Enviar como está")
            await("transcrever habilitado") { byRes("button_transcribe")?.isEnabled == true }
            byRes("button_transcribe")!!.click()
            awaitTextContains(act, "Texto branco completo simulado.", 20_000)
            shot("arquivo-completo")
        } finally {
            finishQuietly(act)
        }

        // Arquivo único parcial
        scenario(routes = "base:cpp", white = "partial")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setBatchIds(listOf(LocalAsrCatalog.WHISPER_BASE_ID))
        act = sendFiles(listOf(wavFile("int3a-b.wav")), multiple = false)
        try {
            await("1 arquivo selecionado (parcial)") { byRes("selected_file")?.text?.contains("1") == true }
            clickTextExact("Enviar como está")
            await("transcrever habilitado") { byRes("button_transcribe")?.isEnabled == true }
            byRes("button_transcribe")!!.click()
            awaitTextContains(act, "Texto branco parcial simulado.", 20_000)
            await("status parcial do arquivo") {
                textOf(act, R.id.status).contains("parcial", ignoreCase = true) ||
                    windowTexts().contains("parcial", ignoreCase = true)
            }
            shot("arquivo-parcial")
        } finally {
            finishQuietly(act)
        }

        // Lote: falha NPU em uma célula; refaz só ela
        scenario(routes = "base:cpp", white = "batch_mixed")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setBatchIds(listOf(LocalAsrCatalog.WHISPER_BASE_ID))
        LocalAsrSettings.setBatchSerial(true)
        act = sendFiles(
            listOf(wavFile("int3a-l1.wav"), wavFile("int3a-l2.wav")), multiple = true,
        )
        try {
            await("2 arquivos selecionados") { byRes("selected_file")?.text?.contains("2") == true }
            clickTextExact("Enviar como está")
            clickView(act, R.id.button_transcribe)
            await("diálogo de falha NPU do lote") { byText("Falha na rota NPU") != null }
            await("motivo no lote") { byTextContains("falha NPU simulada no lote") != null }
            shot("lote-falha-npu")
            val callsBefore = Regex("offline_call .* batch_mixed #(\\d+)").findAll(log()).count()
            assertEquals("duas células transcritas no início", 2, callsBefore)
            clickTextExact("Refazer na CPU")
            await("lote concluído após retry") {
                textOf(act, R.id.status).contains("Lote concluído")
            }
            await("retry só da célula que falhou") {
                Regex("offline_call .* batch_mixed #(\\d+)").findAll(log()).count() == 3
            }
            val callsAfter = Regex("offline_call .* batch_mixed #(\\d+)").findAll(log()).count()
            assertEquals("só uma célula refeita", 3, callsAfter)
            await("saída do lote visível") { byRes("output_actions") != null }
            shot("lote-refeito")
        } finally {
            finishQuietly(act)
        }

        // Lote parcial: não vira completo
        scenario(routes = "base:cpp", white = "batch_partial")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setBatchIds(listOf(LocalAsrCatalog.WHISPER_BASE_ID))
        LocalAsrSettings.setBatchSerial(true)
        act = sendFiles(
            listOf(wavFile("int3a-p1.wav"), wavFile("int3a-p2.wav")), multiple = true,
        )
        try {
            await("2 arquivos selecionados (lote parcial)") {
                byRes("selected_file")?.text?.contains("2") == true
            }
            clickTextExact("Enviar como está")
            clickView(act, R.id.button_transcribe)
            await("lote parcial concluído") {
                textOf(act, R.id.status).contains("Lote concluído")
            }
            await("marca de parcial visível") {
                textOf(act, R.id.status).contains("parcial", ignoreCase = true) ||
                    windowTexts().contains("parcial", ignoreCase = true)
            }
            assertTrue("sem oferta de NPU no parcial sem origem NPU", byText("Falha na rota NPU") == null)
            shot("lote-parcial")
        } finally {
            finishQuietly(act)
        }
    }

    @Test
    fun t08_refinamentoCompletoEParcialNaoSubstitui() {
        scenario(routes = "base:cpp", red = "full", white = "complete")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        var act = openOccurrence()
        try {
            injectReplay(act, testPcm(16_000))
            startRedMic(act)
            awaitTextContains(act, "Texto ao vivo simulado durante a fala.", 20_000)
            clickView(act, R.id.button_live_mic_stop)
            awaitStatusContains(act, "Em conclusão")
            awaitTextContains(act, "Texto final simulado do microfone vermelho.", 20_000)
            await("botão refinar visível") { visibleOf(act, R.id.button_refine_recording) }
            setWhiteScenario("refine_complete")
            clickView(act, R.id.button_refine_recording)
            await("texto refinado substitui") {
                textOf(act, R.id.live_transcript_text).contains("Texto refinado completo simulado.")
            }
            awaitStatusContains(act, "Refinado com")
            shot("refinamento-completo")
        } finally {
            finishQuietly(act)
        }

        // Parcial preserva o texto anterior
        scenario(routes = "base:cpp", red = "full", white = "complete")
        clearRoutes()
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_BASE_ID)
        LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_BASE_STREAM_ID)
        act = openOccurrence()
        try {
            injectReplay(act, testPcm(16_000))
            startRedMic(act)
            awaitTextContains(act, "Texto ao vivo simulado durante a fala.", 20_000)
            clickView(act, R.id.button_live_mic_stop)
            awaitTextContains(act, "Texto final simulado do microfone vermelho.", 20_000)
            await("botão refinar visível (parcial)") { visibleOf(act, R.id.button_refine_recording) }
            setWhiteScenario("refine_partial")
            clickView(act, R.id.button_refine_recording)
            await("refinamento parcial recusado") {
                textOf(act, R.id.status).contains("Texto preservado")
            }
            assertTrue(
                "texto anterior permanece",
                textOf(act, R.id.live_transcript_text).contains("Texto final simulado do microfone vermelho."),
            )
            assertFalse(
                "parcial não substitui",
                textOf(act, R.id.live_transcript_text).contains("Texto refinado parcial"),
            )
            shot("refinamento-parcial-preserva")
        } finally {
            finishQuietly(act)
        }
    }
}
