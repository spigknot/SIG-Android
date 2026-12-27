package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * INT-6A — provas de aparelho (e de emulador no §2.3).
 *
 * Arg `rotas=modelo:rota,modelo:rota` (ex.: `tiny:ort-cpu`, `v3turbo:ort-npu`,
 * `v3turbo:ort-hybrid`). Os testes só medem e registram o que veem: resultados
 * em `{externalFilesDir}/int6a-resultados.txt`, textos/eventos em
 * `int6a-textos/`, capturas em `int6a-capturas/`.
 */
@RunWith(AndroidJUnit4::class)
class Int6AAceiteAparelhoTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(inst)
    private val pkg: String get() = app.packageName
    private val args get() = InstrumentationRegistry.getArguments()
    private val outDir: File get() = File(app.getExternalFilesDir(null), "int6a-capturas").apply { mkdirs() }
    private val textosDir: File get() = File(app.getExternalFilesDir(null), "int6a-textos").apply { mkdirs() }
    private val log: File get() = File(app.getExternalFilesDir(null), "int6a-resultados.txt")
    private val wav30: File get() = File(app.getExternalFilesDir(null), "n1a30.wav")
    private val wavFull: File get() = File(app.getExternalFilesDir(null), "N1-A.wav")
    private val wavLong: File get() = File(app.getExternalFilesDir(null), "LONG-300S.wav")

    @Before
    fun setUp() {
        check(pkg.endsWith(".asracceptance")) { "rode com -PlocalAsrAcceptance=true: $pkg" }
        runCatching { device.wakeUp() }
        listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.POST_NOTIFICATIONS",
        ).forEach { p -> runCatching { inst.uiAutomation.executeShellCommand("pm grant $pkg $p").close() } }
        runCatching {
            inst.uiAutomation.executeShellCommand("appops set $pkg MANAGE_EXTERNAL_STORAGE allow").close()
        }
        app.getSharedPreferences("acceptance_int3a", 0).edit().clear().commit()
        assertTrue("n1a30.wav ausente", wav30.isFile && wav30.length() > 900_000L)
    }

    private fun await(message: String, timeoutMs: Long = 60_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { predicate() }.getOrDefault(false)) return
            SystemClock.sleep(100)
        }
        throw AssertionError("$message (tempo esgotado)")
    }

    private fun awaitObject(message: String, timeoutMs: Long = 120_000, find: () -> UiObject2?): UiObject2 {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            find()?.let { return it }
            SystemClock.sleep(150)
        }
        throw AssertionError("$message (tempo esgotado)")
    }

    /** INT-6C §5 (E3) — comando de shell pelo UiAutomation (lê logcat/dumpsys sem ADB). */
    private fun shell(cmd: String): String {
        val pfd = inst.uiAutomation.executeShellCommand(cmd)
        return try {
            java.io.FileInputStream(pfd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            runCatching { pfd.close() }
        }
    }

    private fun awaitView(message: String, timeoutMs: Long, find: () -> UiObject2?): UiObject2 =
        awaitObject(message, timeoutMs, find)

    private fun snap(name: String) {
        runCatching { device.takeScreenshot(File(outDir, "$name.png")) }
    }

    private fun registrar(chave: String, valor: String) {
        log.appendText("$chave=$valor\n", Charsets.UTF_8)
    }

    private fun salvarTexto(nome: String, texto: String) {
        File(textosDir, "$nome.txt").writeText(texto, Charsets.UTF_8)
    }

    private fun salvarEventosLive(nome: String) {
        // INT-6C §3 — o log é JSONL estrito e cada execução tem o seu próprio
        // arquivo (`eventos-live-<run>.jsonl`): salva o(s) mais recente(s),
        // sem misturar e sem apagar brutos antigos.
        val arquivos = app.filesDir.listFiles { f ->
            f.isFile && f.name.startsWith("eventos-live-") && f.name.endsWith(".jsonl")
        }.orEmpty().toList()
        if (arquivos.isEmpty()) return
        val maisNovo = arquivos.maxOf { it.lastModified() }
        val recentes = arquivos.filter { it.lastModified() >= maisNovo - 2_000L }.sortedBy { it.name }
        recentes.forEachIndexed { i, f ->
            val destino = if (recentes.size == 1) "eventos-live-$nome.jsonl" else "eventos-live-$nome-${i + 1}.jsonl"
            File(textosDir, destino).writeText(f.readText(), Charsets.UTF_8)
            runCatching { f.delete() }
        }
    }

    private fun texto(nome: String, padrao: String = ""): String = args.getString(nome) ?: padrao

    private fun modelArg(): WhisperLocalModel =
        WhisperLocalModel.fromKey(texto("model")) ?: error("model ausente/inválido: ${texto("model")}")

    private fun routeArg(): PreviewBlockRoute =
        PreviewBlockRoute.entries.firstOrNull { it.id == texto("route") }
            ?: error("route ausente/inválido: ${texto("route")}")

    private fun audioFile(): File = when (val a = texto("audio", "n1a30")) {
        "n1a" -> wavFull
        "long300" -> wavLong
        "n1a30" -> wav30
        // INT-6D §5.2 — fixture externo (ex.: N1A-CORTE.wav em getExternalFilesDir):
        // nome de arquivo no diretório externo do app, sem áudio no repositório.
        else -> File(app.getExternalFilesDir(null), a)
    }

    private fun byRes(id: String): UiObject2? = device.findObject(By.res(pkg, id))

    private fun finishActivity(a: Activity) {
        runCatching { inst.runOnMainSync { a.finish() } }
        SystemClock.sleep(350)
    }

    private fun widgetText(a: Activity, id: Int): String {
        var value = ""
        inst.runOnMainSync { value = a.findViewById<TextView>(id)?.text?.toString().orEmpty() }
        return value
    }

    private fun thermalStatus(): Int {
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        return power.currentThermalStatus
    }

    private fun chooseDialogPositive(label: String) {
        val button = awaitObject("botão '$label' do diálogo", 60_000) {
            device.findObjects(By.res("android:id/button1"))
                .firstOrNull { it.text?.equals(label, ignoreCase = true) == true }
                ?: device.findObjects(By.res("android", "button1"))
                    .firstOrNull { it.text?.equals(label, ignoreCase = true) == true }
        }
        button.click()
        SystemClock.sleep(300)
    }

    private fun dismissNativePrompt() {
        val no = device.findObject(By.text("AGORA NÃO")) ?: device.findObject(By.text("Agora não"))
        if (no != null) {
            runCatching { no.click() }
            SystemClock.sleep(250)
        }
    }

    private fun ensureRouteReady(model: WhisperLocalModel, route: PreviewBlockRoute) {
        val facts = WhisperLocalRouteFacts.collect(app, model)
        assertEquals(
            "rota ${route.id} de ${model.key} não está pronta: ${WhisperLocalRoutes.decide(model, route, facts).reason}",
            WhisperRouteStatus.PRONTA,
            WhisperLocalRoutes.decide(model, route, facts).status,
        )
    }

    // ------------------------------------------------------------- telas
    private fun openModels(category: String): LocalAsrModelsActivity {
        val intent = Intent(app, LocalAsrModelsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(LocalAsrModelsActivity.EXTRA_CATEGORY, category)
        val a = inst.startActivitySync(intent) as LocalAsrModelsActivity
        await("cartões da tela de modelos", 120_000) {
            dismissNativePrompt()
            cardTitles(a).isNotEmpty()
        }
        return a
    }

    private fun cardTitles(a: LocalAsrModelsActivity): List<String> {
        var titles = emptyList<String>()
        inst.runOnMainSync {
            val container = a.findViewById<android.widget.LinearLayout>(R.id.models_cards)
            titles = (0 until container.childCount).map {
                container.getChildAt(it).findViewById<TextView>(R.id.item_title)?.text?.toString().orEmpty()
            }
        }
        return titles
    }

    private fun openSettings(): ModelSettingsActivity {
        val a = inst.startActivitySync(
            Intent(app, ModelSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ModelSettingsActivity
        await("seletores de Configurações carregados", 120_000) {
            dismissNativePrompt()
            val white = spinnerLabels(a, R.id.stt_rest_selector)
            val red = spinnerLabels(a, R.id.stt_stream_selector)
            white.isNotEmpty() && red.isNotEmpty() &&
                white.none { it.contains("Carregando modelos locais") } &&
                red.none { it.contains("Carregando modelos locais") }
        }
        SystemClock.sleep(900)
        return a
    }

    private fun spinnerLabels(a: Activity, id: Int): List<String> {
        var labels = emptyList<String>()
        inst.runOnMainSync {
            val adapter = a.findViewById<Spinner>(id)?.adapter ?: return@runOnMainSync
            labels = (0 until adapter.count).map { adapter.getItem(it)?.toString().orEmpty() }
        }
        return labels
    }

    private fun openDetail(model: WhisperLocalModel): WhisperLocalModelActivity {
        val intent = Intent(app, WhisperLocalModelActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(WhisperLocalModelActivity.EXTRA_MODEL_ID, model.offlineId)
        val a = inst.startActivitySync(intent) as WhisperLocalModelActivity
        await("tela de rotas de ${model.key}", 120_000) {
            dismissNativePrompt()
            routeNames(a).isNotEmpty()
        }
        return a
    }

    private fun routeNames(a: WhisperLocalModelActivity): List<String> {
        var names = emptyList<String>()
        inst.runOnMainSync {
            val container = a.findViewById<android.widget.LinearLayout>(R.id.whisper_routes)
            names = (0 until container.childCount).map {
                container.getChildAt(it).findViewById<TextView>(R.id.route_name)?.text?.toString().orEmpty()
            }
        }
        return names
    }

    /** Deve rodar na thread principal. */
    private fun routeRowLive(a: WhisperLocalModelActivity, name: String): View? {
        val container = a.findViewById<android.widget.LinearLayout>(R.id.whisper_routes) ?: return null
        for (i in 0 until container.childCount) {
            val row = container.getChildAt(i)
            if (row.findViewById<TextView>(R.id.route_name)?.text?.toString() == name) return row
        }
        return null
    }

    private fun routeState(a: WhisperLocalModelActivity, name: String): String {
        var state = ""
        inst.runOnMainSync {
            state = routeRowLive(a, name)
                ?.findViewById<TextView>(R.id.route_state)?.text?.toString().orEmpty()
        }
        return state
    }

    private fun findButton(root: View, text: String): Button? {
        var found: Button? = null
        fun visit(x: View) {
            if (found != null) return
            if (x is Button && x.text?.toString().equals(text, ignoreCase = true)) {
                found = x
                return
            }
            if (x is ViewGroup) for (i in 0 until x.childCount) visit(x.getChildAt(i))
        }
        visit(root)
        return found
    }

    private fun clickRouteAction(a: WhisperLocalModelActivity, name: String, action: String) {
        await("ação '$action' na rota $name", 120_000) {
            var ready = false
            inst.runOnMainSync {
                val row = routeRowLive(a, name) ?: return@runOnMainSync
                val b = findButton(row, action)
                ready = b != null && b.isShown && b.isEnabled
            }
            ready
        }
        var clicked = false
        inst.runOnMainSync {
            val row = routeRowLive(a, name) ?: return@runOnMainSync
            val b = findButton(row, action)
            if (b != null && b.isShown && b.isEnabled) {
                b.performClick()
                clicked = true
            }
        }
        assertTrue("não cliquei '$action' da rota $name", clicked)
        SystemClock.sleep(300)
    }

    private fun instalarViaTela(model: WhisperLocalModel, route: PreviewBlockRoute) {
        val nome = WhisperLocalRoutes.screenName(route)
        val a = openDetail(model)
        try {
            if (routeState(a, nome) == "Pronta") {
                registrar("INSTALA_${model.key}_${route.id}", "ja-pronta")
                return
            }
            val ops = LocalAsrHost.operations()
            val key = WhisperModelKey.forModel(model)
            val antes = ops.stateOf(key)
            clickRouteAction(a, nome, "Instalar")
            snap("instalar-${model.key}-${route.id}-plano")
            chooseDialogPositive("Instalar")
            snap("instalar-${model.key}-${route.id}-baixando")
            await("instalação de ${model.key}/${route.id} iniciou", 120_000) {
                routeState(a, nome) == "Pronta" || ops.stateOf(key) != antes
            }
            await("instalação de ${model.key}/${route.id} terminou", 3_600_000) {
                routeState(a, nome) == "Pronta" ||
                    ops.stateOf(key) == "FAILED" || ops.stateOf(key) == "CANCELLED"
            }
            if (routeState(a, nome) != "Pronta") {
                throw AssertionError(
                    "instalação de ${model.key}/${route.id} falhou: estado=${ops.stateOf(key)} " +
                        "msg=${ops.workMessage(key)} detalhe=${ops.technicalDetail(key)}"
                )
            }
            snap("pronta-${model.key}-${route.id}")
            registrar("INSTALA_${model.key}_${route.id}", "Pronta")
            val facts = WhisperLocalRouteFacts.collect(app, model)
            assertEquals(
                "decisão da rota após instalar",
                WhisperRouteStatus.PRONTA,
                WhisperLocalRoutes.decide(model, route, facts).status,
            )
        } finally {
            finishActivity(a)
        }
    }

    /** Args: `rotas=tiny:ort-cpu,base:ort-npu,v3turbo:ort-hybrid` (pela tela). */
    @Test(timeout = 7_200_000)
    fun instalarRotas() {
        val pedidas = texto("rotas").split(',').mapNotNull { item ->
            val p = item.split(':')
            if (p.size != 2) return@mapNotNull null
            val model = WhisperLocalModel.fromKey(p[0].trim()) ?: return@mapNotNull null
            val route = PreviewBlockRoute.entries.firstOrNull { it.id == p[1].trim() }
                ?: return@mapNotNull null
            model to route
        }
        assertTrue("rotas vazias/inválidas: ${texto("rotas")}", pedidas.isNotEmpty())
        for ((model, route) in pedidas) {
            val r = route ?: error("rota desconhecida")
            registrar("INSTALAR_${model.key}_${r.id}_INICIO", "sim")
            instalarViaTela(model, r)
            ensureRouteReady(model, r)
            registrar("INSTALAR_${model.key}_${r.id}_FIM", "Pronta")
        }
    }

    @Test(timeout = 300_000)
    fun definirThreads() {
        val n = texto("threads").toIntOrNull() ?: error("threads ausente/inválido")
        val antes = WhisperOrtRoute.threadsEfetivos(app)
        WhisperOrtRoute.setThreads(app, n)
        val depois = WhisperOrtRoute.threadsEfetivos(app)
        registrar("THREADS_ANTES", antes.toString())
        registrar("THREADS_DEPOIS", depois.toString())
        assertEquals(n, depois)
    }

    /** Prepara o lote/rota do arquivo longo para o ensaio de tela apagada via shell. */
    @Test(timeout = 120_000)
    fun prepararArquivoLongo() {
        val model = WhisperLocalModel.fromKey(texto("model", "base")) ?: WhisperLocalModel.BASE
        val route = routeArgOrCpp()
        LocalAsrSettings.setBatchIds(listOf(model.offlineId))
        LocalAsrSettings.setBatchSerial(true)
        LocalAsrSettings.selectWhisperRoute(model, route.id)
        commitSettingsSync()
        registrar("PREPARO_ARQUIVO_LONGO", "${model.key}/${route.id}")
    }

    /** Prepara o microfone vermelho (ocorrência) para o ensaio de tela apagada. */
    @Test(timeout = 120_000)
    fun prepararAoVivo() {
        val model = WhisperLocalModel.fromKey(texto("model", "base")) ?: WhisperLocalModel.BASE
        val route = routeArgOrCpp()
        LocalAsrSettings.setStreamId(model.streamId)
        LocalAsrSettings.selectWhisperRoute(model, route.id)
        commitSettingsSync()
        registrar("PREPARO_AO_VIVO", "${model.key}/${route.id}")
    }

    /**
     * INT-6B — `LocalAsrSettings` grava com `apply()`; a Activity aberta por
     * shell (outro processo) só lê o que chegou ao disco. O commit síncrono
     * garante que a preparação esteja persistida antes do teste terminar.
     */
    private fun commitSettingsSync() {
        app.getSharedPreferences("model_api_settings", Context.MODE_PRIVATE).edit().commit()
    }

    private fun routeArgOrCpp(): PreviewBlockRoute =
        PreviewBlockRoute.entries.firstOrNull { it.id == texto("route") }
            ?: PreviewBlockRoute.WHISPER_CPP

    // -------------------------------------------------------- transcrição
    private fun transcreverArquivo(model: WhisperLocalModel, route: PreviewBlockRoute, audio: File, key: String) {
        ensureRouteReady(model, route)
        val original = LocalAsrSettings.readStateRaw()
        val originalSerial = LocalAsrSettings.batchSerial()
        var activity: Activity? = null
        try {
            LocalAsrSettings.setBatchIds(listOf(model.offlineId))
            LocalAsrSettings.setBatchSerial(true)
            LocalAsrSettings.selectWhisperRoute(model, route.id)
            val uri = FileProvider.getUriForFile(app, "$pkg.fileprovider", audio)
            val intent = Intent(app, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_TRANSCRIPTION)
                .setAction(Intent.ACTION_SEND)
                .setType("audio/wav")
                .putExtra(Intent.EXTRA_STREAM, uri)
            val started = System.nanoTime()
            activity = inst.startActivitySync(intent)
            dismissNativePrompt()
            awaitView("arquivo selecionado por $key", 60_000) {
                byRes("selected_file")?.takeIf { it.text == "1 arquivo selecionado" }
            }
            snap("arquivo-$key-selecionado")
            registrar("ARQUIVO_${key}_THERMAL_ANTES", thermalStatus().toString())
            awaitView("botão transcrever habilitado por $key", 60_000) {
                byRes("button_transcribe")?.takeIf { it.isEnabled }
            }.click()
            snap("arquivo-$key-transcrevendo")
            await("transcrição de $key concluída", 1_800_000) {
                val acoes = byRes("output_actions")
                val status = byRes("status")?.text.orEmpty()
                (acoes != null && !acoes.visibleBounds.isEmpty) ||
                    status.contains("Concluído") || status.contains("concluído")
            }
            await("texto final de $key", 60_000) {
                byRes("live_transcript_text")?.text?.isNotBlank() == true
            }
            val txt = byRes("live_transcript_text")!!.text.toString()
            val ms = (System.nanoTime() - started) / 1_000_000L
            snap("arquivo-$key-resultado")
            salvarTexto("arquivo-$key", txt)
            registrar("ARQUIVO_${key}_MS", ms.toString())
            registrar("ARQUIVO_${key}_CHARS", txt.length.toString())
            registrar("ARQUIVO_${key}_THERMAL_DEPOIS", thermalStatus().toString())
            assertTrue("texto de $key curto demais: ${txt.take(100)}", txt.trim().length > 80)
        } finally {
            activity?.let { runCatching { inst.runOnMainSync { it.finish() } } }
            SystemClock.sleep(300)
            LocalAsrSettings.setBatchIds(original.batchIds)
            LocalAsrSettings.setBatchSerial(originalSerial)
        }
    }

    @Test(timeout = 2_700_000)
    fun arquivoTranscricao() {
        val model = modelArg()
        val route = routeArg()
        val audio = audioFile()
        val key = "${model.key}-${route.id}-${texto("audio", "n1a30")}"
        transcreverArquivo(model, route, audio, key)
    }

    private fun microfoneVermelho(model: WhisperLocalModel, route: PreviewBlockRoute, audio: File, key: String) {
        ensureRouteReady(model, route)
        val original = LocalAsrSettings.readStateRaw()
        var activity: RemoteSttActivity? = null
        try {
            LocalAsrSettings.setStreamId(model.streamId)
            LocalAsrSettings.selectWhisperRoute(model, route.id)
            val all = LocalAsrPcm.readWav(audio).samples
            val samples = if (audio == wav30) all.copyOf(minOf(all.size, 480_000)) else all.copyOf()
            activity = inst.startActivitySync(
                Intent(app, RemoteSttActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
            ) as RemoteSttActivity
            val act = activity!!
            dismissNativePrompt()
            fun click(id: Int) {
                val name = app.resources.getResourceEntryName(id)
                await("controle indisponível: $name", 90_000) {
                    var ready = false
                    inst.runOnMainSync {
                        val v = act.findViewById<View>(id)
                        ready = v.isShown && v.isEnabled
                    }
                    ready
                }
                inst.runOnMainSync { assertTrue(name, act.findViewById<View>(id).performClick()) }
            }
            fun textNow(): String {
                var value = ""
                inst.runOnMainSync {
                    value = act.findViewById<TextView>(R.id.live_transcript_text)?.text?.toString().orEmpty()
                }
                return value
            }
            inst.runOnMainSync { act.injectLocalReplay(samples) }
            val t0 = SystemClock.elapsedRealtime()
            click(R.id.button_live_mic_stop)
            if (textNow().isNotBlank()) {
                val by = By.text("Deseja sobrescrever?")
                if (device.wait(Until.hasObject(by), 3000)) {
                    device.findObject(By.res("android", "button1"))?.click()
                }
            }
            await("PCM do vermelho chegou", 60_000) { act.replaySamples >= 22_400 }
            snap("vermelho-$key-gravando")
            var lastText = ""
            var firstTextMs = -1L
            var lastChangeAt = t0
            var maxGapMs = 0L
            while (act.replaySamples < samples.size) {
                val now = SystemClock.elapsedRealtime()
                val cur = textNow()
                if (cur.isNotBlank() && cur != lastText) {
                    if (firstTextMs < 0) firstTextMs = now - t0
                    maxGapMs = maxOf(maxGapMs, now - lastChangeAt)
                    lastChangeAt = now
                    lastText = cur
                }
                if (now - t0 > 900_000) break
                SystemClock.sleep(100)
            }
            snap("vermelho-$key-antes-de-parar")
            await("botão de parar do vermelho", 30_000) {
                var ready = false
                inst.runOnMainSync { ready = act.findViewById<View>(R.id.button_live_mic_stop).isShown }
                ready
            }
            val tStopClick = SystemClock.elapsedRealtime()
            maxGapMs = maxOf(maxGapMs, tStopClick - lastChangeAt)
            inst.runOnMainSync {
                assertTrue("parar do vermelho", act.findViewById<View>(R.id.button_live_mic_stop).performClick())
            }
            await("texto definitivo do vermelho", 600_000) { act.replayFinals >= 1 }
            val tFinal = SystemClock.elapsedRealtime()
            inst.waitForIdleSync()
            val txt = act.findViewById<TextView>(R.id.live_transcript_text).text?.toString().orEmpty()
            snap("vermelho-$key-resultado")
            salvarTexto("vermelho-$key", txt)
            registrar("VERMELHO_${key}_PRIMEIRO_TEXTO_MS", firstTextMs.toString())
            registrar("VERMELHO_${key}_MAIOR_INTERVALO_MS", maxGapMs.toString())
            registrar("VERMELHO_${key}_T2_MS", (tFinal - tStopClick).toString())
            registrar("VERMELHO_${key}_CHARS", txt.length.toString())
            assertTrue("texto do vermelho curto demais: ${txt.take(100)}", txt.trim().length > 80)
        } finally {
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(300)
            LocalAsrSettings.setStreamId(original.streamId)
        }
    }

    /** Args: model, route, audio, threads (opcional), execucao (rótulo). */
    @Test(timeout = 2_700_000)
    fun microfoneVermelho() {
        val model = modelArg()
        val route = routeArg()
        val audio = audioFile()
        val originalThreads = WhisperOrtRoute.threadsEfetivos(app)
        val threads = texto("threads").toIntOrNull()
        if (threads != null) WhisperOrtRoute.setThreads(app, threads)
        val usadas = WhisperOrtRoute.threadsEfetivos(app)
        registrar("VERMELHO_USADAS_THREADS", usadas.toString())
        registrar("VERMELHO_THERMAL_ANTES", thermalStatus().toString())
        // INT-6C §3 P3 — candidato E é o padrão do produto; o par D usa o
        // desligamento de aceite da MESMA barreira, no mesmo APK.
        val policy = texto("previewPolicy", "E").uppercase()
        registrar("VERMELHO_PREVIEW_POLICY", policy)
        val policyAnterior = WhisperLiveSessions.acceptancePreviewAdmissionGuardOff
        WhisperLiveSessions.acceptancePreviewAdmissionGuardOff = policy == "D"
        val key = "${model.key}-${route.id}-${texto("audio", "n1a30")}-t$usadas-${texto("execucao", "1")}"
        try {
            microfoneVermelho(model, route, audio, key)
        } finally {
            salvarEventosLive(key)
            WhisperLiveSessions.acceptancePreviewAdmissionGuardOff = policyAnterior
            if (threads != null) WhisperOrtRoute.setThreads(app, originalThreads)
        }
    }

    /**
     * INT-6C §5 (E3) — **Cancelar pelo PendingIntent publicado na notificação
     * ativa** (não por `am startservice` reconstruído), com a tela comprovadamente
     * apagada antes do disparo. Antes, uma geração antiga enviada à mão é
     * ignorada e não cancela o trabalho novo.
     *
     * Este é o ÚNICO teste do bloco que instrumenta o cancelar; E1/E2 seguem sem
     * instrumentation. Roda com o arquivo LONG-300S real.
     */
    @Test(timeout = 600_000)
    fun cancelarPelaNotificacaoAtiva() {
        val model = modelArg()
        val route = routeArg()
        val audio = wavLong
        assertTrue("LONG-300S.wav ausente", audio.isFile && audio.length() > 9_000_000L)
        ensureRouteReady(model, route)
        val original = LocalAsrSettings.readStateRaw()
        val originalSerial = LocalAsrSettings.batchSerial()
        var activity: Activity? = null
        try {
            LocalAsrSettings.setBatchIds(listOf(model.offlineId))
            LocalAsrSettings.setBatchSerial(true)
            LocalAsrSettings.selectWhisperRoute(model, route.id)
            commitSettingsSync()
            val uri = FileProvider.getUriForFile(app, "$pkg.fileprovider", audio)
            val intent = Intent(app, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_TRANSCRIPTION)
                .setAction(Intent.ACTION_SEND)
                .setType("audio/wav")
                .putExtra(Intent.EXTRA_STREAM, uri)
            activity = inst.startActivitySync(intent)
            dismissNativePrompt()
            awaitView("arquivo longo selecionado (E3)", 60_000) {
                byRes("selected_file")?.takeIf { it.text == "1 arquivo selecionado" }
            }
            val baseLog = shell("logcat -d -s RemoteSttJob:I WhisperJob:I").lines().filter { it.isNotBlank() }.toHashSet()
            awaitView("botão transcrever habilitado (E3)", 60_000) {
                byRes("button_transcribe")?.takeIf { it.isEnabled }
            }.click()
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            fun notifJob() = nm.activeNotifications.firstOrNull {
                it.id == WhisperJobService.NOTIFICATION_ID &&
                    it.notification.actions?.any { a -> a.title?.toString() == "Cancelar" } == true
            }
            await("notificação ativa do job (E3)", 120_000) { notifJob() != null }
            val logAteAdmissao = shell("logcat -d -s RemoteSttJob:I WhisperJob:I")
            val gen = Regex("file_job_admitido gen=(\\d+)").find(logAteAdmissao)?.groupValues?.get(1)?.toLongOrNull()
            registrar("E3_GERACAO_ARQUIVO", gen?.toString() ?: "?")
            registrar("E3_NOTIFICACAO_ID", WhisperJobService.NOTIFICATION_ID.toString())
            registrar("E3_ACAO_NOTIFICACAO", "Cancelar")

            fun novasLinhas(): List<String> {
                val atual = shell("logcat -d -s RemoteSttJob:I WhisperJob:I").lines().filter { it.isNotBlank() }
                return atual.filter { it !in baseLog }
            }

            // Geração antiga sintética (só aqui): NÃO pode cancelar o trabalho novo.
            val genAntiga = (gen ?: 2L) - 1L
            val velho = Intent(app, WhisperJobService::class.java).apply {
                action = WhisperJobService.ACTION_CANCEL
                putExtra(WhisperJobService.EXTRA_GENERATION, genAntiga)
            }
            app.startService(velho)
            SystemClock.sleep(1_800)
            assertTrue("geração antiga não cancela o trabalho novo", notifJob() != null)
            registrar("E3_GERACAO_ANTIGA_IGNORADA", genAntiga.toString())

            // Tela apagada ANTES do disparo; lê a notificação ativa agora e
            // dispara o PendingIntent ORIGINAL da ação Cancelar.
            device.sleep()
            await("tela apagada antes de disparar o Cancelar (E3)", 20_000) { !device.isScreenOn }
            registrar("E3_TELA_APAGADA_ANTES", "true")
            val sbn = notifJob() ?: error("notificação do job sumiu antes do Cancelar")
            val acao = sbn.notification.actions.first { it.title?.toString() == "Cancelar" }
            registrar("E3_NOTIF_ID_ATIVA", sbn.id.toString())
            acao.actionIntent.send()
            registrar("E3_PENDINGINTENT_DA_NOTIFICACAO_ENVIADO", "sim")
            await("notificação some depois do Cancelar (E3)", 90_000) { notifJob() == null }
            await("serviço WhisperJobService termina (E3)", 60_000) {
                !shell("dumpsys activity services $pkg").contains("WhisperJobService")
            }
            val cancelado = Regex("(file_job_terminal|job_terminal).*terminal=CANCELLED|terminal=CANCELLED.*(file_job_terminal|job_terminal)")
            await("terminal CANCELLED novo nos logs (E3)", 30_000) {
                novasLinhas().any { cancelado.containsMatchIn(it) }
            }
            val novas = novasLinhas().filter { it.contains("CANCELLED") || it.contains("job_cancel") }
            registrar("E3_TERMINAIS_NOVOS", novas.joinToString(" || ").take(1800))
            // Não pode haver terminal novo de sucesso do mesmo job.
            val sucesso = novasLinhas().filter { it.contains("terminal=SUCCESS") }
            assertTrue("cancelamento não pode gerar resultado completo: $sucesso", sucesso.isEmpty())
        } finally {
            runCatching { device.wakeUp() }
            activity?.let { runCatching { inst.runOnMainSync { it.finish() } } }
            SystemClock.sleep(300)
            LocalAsrSettings.setBatchIds(original.batchIds)
            LocalAsrSettings.setBatchSerial(originalSerial)
        }
    }

    // ----------------------------------------------------------- benchmark
    private fun abrirSelecaoBenchmark(act: LocalAsrModelsActivity) {
        await("Recomendar habilitado", 120_000) {
            var ready = false
            inst.runOnMainSync { ready = act.findViewById<Button>(R.id.models_recommend)?.isEnabled == true }
            ready
        }
        inst.runOnMainSync { act.findViewById<Button>(R.id.models_recommend).performClick() }
        awaitObject("lista de seleção do benchmark", 120_000) {
            device.findObject(By.textContains("Escolha o que testar nesta categoria:"))
        }
    }

    private fun checkboxes(): List<UiObject2> =
        device.findObjects(By.clazz(CheckBox::class.java.name))

    private fun aguardarTabela(timeoutMs: Long = 2_400_000): String {
        awaitObject("tabela do benchmark", timeoutMs) { device.findObject(By.textContains("Medido em")) }
        snap("benchmark-tabela-${System.currentTimeMillis()}")
        val textos = device.findObjects(By.clazz(TextView::class.java.name)).mapNotNull { it.text }
        return textos.filter { it.contains("Medido em") || it.startsWith("Sugestão") || it.startsWith("Incompleto") }
            .joinToString(" | ")
    }

    private fun talvezBaixarAmostra() {
        val title = By.textContains("Amostra de benchmark")
        if (device.wait(Until.hasObject(title), 3_000)) {
            val button = device.findObject(By.text("BAIXAR AMOSTRA"))
                ?: device.findObject(By.text("Baixar amostra"))
            if (button != null) {
                runCatching { button.click() }
                SystemClock.sleep(500)
            }
        }
    }

    private fun esperarTermicaNaoGrave(key: String) {
        await("térmica grave baixar antes de continuar $key", 900_000) { thermalStatus() < 3 }
        registrar("THERMAL_APOS_ESPERA_$key", thermalStatus().toString())
    }

    private fun fecharDialogo(label: String = "Fechar") {
        val b = device.findObject(By.text(label)) ?: return
        runCatching { b.click() }
        SystemClock.sleep(400)
    }

    /**
     * Args: categoria (offline|streaming), model, route. Roda UMA rota, espera a
     * térmica sair do grave entre rotas e registra a espera na linha do tempo.
     */
    @Test(timeout = 7_200_000)
    fun benchmarkRota() {
        // INT-6B — o extra de categoria é "OFFLINE"/"STREAMING" (LocalAsrModelCards);
        // antes o teste mandava "offline"/"streaming" em minúsculas e a tela abria
        // sempre OFFLINE (o benchmark de streaming nunca rodava de verdade).
        val categoria = texto("categoria", "offline").lowercase()
        val categoriaTela = if (categoria == "streaming") {
            LocalAsrModelCards.CATEGORY_STREAMING
        } else {
            LocalAsrModelCards.CATEGORY_OFFLINE
        }
        val model = modelArg()
        val route = routeArg()
        val routeLabel = WhisperLocalRoutes.screenName(route)
        val key = "${model.key}-${route.id}-$categoria"
        val act = openModels(categoriaTela)
        try {
            abrirSelecaoBenchmark(act)
            val boxes = checkboxes()
            registrar("BENCH_LISTA_${key}", boxes.joinToString(" | ") { it.text.orEmpty() })
            for (cb in boxes) {
                val label = cb.text.orEmpty()
                // INT-6B — o rótulo da caixa já começa por `model.title`
                // ("Local (Whisper Tiny) — …"); o antigo "Whisper ${model.title}"
                // não casava com nada e a seleção nunca ficava só na rota pedida.
                val alvo = label.contains(model.title, ignoreCase = true) &&
                    label.contains(routeLabel, ignoreCase = true)
                if (alvo != cb.isChecked) {
                    cb.click()
                    SystemClock.sleep(150)
                }
            }
            await("só ${model.key}/${route.id} marcado", 30_000) {
                val bs = checkboxes()
                bs.any { it.text.orEmpty().contains(model.title, true) && it.isChecked } &&
                    bs.filter { it.isChecked }.all {
                        it.text.orEmpty().contains(model.title, true) &&
                            it.text.orEmpty().contains(routeLabel, true)
                    }
            }
            snap("benchmark-$key-selecao")
            registrar("BENCH_THERMAL_ANTES_$key", thermalStatus().toString())
            awaitObject("botão Testar", 30_000) { device.findObject(By.text("Testar")) }.click()
            talvezBaixarAmostra()
            registrar("BENCH_THERMAL_INICIO_$key", thermalStatus().toString())
            val sum = aguardarTabela()
            registrar("BENCH_TABELA_$key", sum)
            registrar("BENCH_THERMAL_FIM_$key", thermalStatus().toString())
            val store = LocalAsrHost.benchmarkStore(app)
            if (categoria == "streaming") {
                val e = store.loadStreamingEntries().filter { it.routeId.contains("whisper:${model.key}:") }
                registrar("BENCH_ENTRADAS_$key", e.joinToString(";") { "${it.routeId}@${it.savedAtMs}:incompleto=${it.incomplete}" })
            } else {
                val e = store.loadOfflineEntries().filter { it.routeId.contains("whisper:${model.key}:") }
                registrar("BENCH_ENTRADAS_$key", e.joinToString(";") { "${it.routeId}@${it.savedAtMs}:incompleto=${it.incomplete}" })
            }
            fecharDialogo()
            esperarTermicaNaoGrave(key)
        } finally {
            finishActivity(act)
        }
    }

    // ---------------------------------------------------------------- ajuda
    /** Args: model, route. Exige uma entrada de streaming recente com custo. */
    @Test(timeout = 600_000)
    fun ajudaStreaming() {
        val model = modelArg()
        val route = routeArg()
        val threads = WhisperOrtRoute.threadsEfetivos(app)
        val store = LocalAsrHost.benchmarkStore(app)
        val entries = store.loadStreamingEntries()
        val cost = WhisperBlockMeasurement.deviceCost(entries, model, route, threads)
        assertNotNull("sem custo de streaming para ${model.key}/${route.id}", cost)
        registrar("AJUDA_CUSTO_FONTE", cost!!.source.orEmpty())
        registrar("AJUDA_CUSTO_20S", cost.cost20sMaxS.toString())
        LocalAsrSettings.setStreamId(model.streamId)
        LocalAsrSettings.setWhisperRoute(model, route.id)
        val settings = openSettings()
        try {
            await("linha Streaming emulado visível", 60_000) {
                var vis = false
                inst.runOnMainSync {
                    vis = settings.findViewById<View>(R.id.stt_whisper_emulated_row)?.isShown == true
                }
                vis
            }
            inst.runOnMainSync { settings.findViewById<View>(R.id.stt_whisper_emulated_help).performClick() }
            val dialogo = awaitObject("ajuda do Streaming emulado", 30_000) {
                device.findObject(By.textContains("teste no aparelho em"))
            }
            val msgs = device.findObjects(By.clazz(TextView::class.java.name)).mapNotNull { it.text }
                .filter { it.contains("teste no aparelho em") }
            registrar("AJUDA_TEXTO", dialogo.text ?: msgs.joinToString(" | "))
            assertTrue("ajuda cita teste no aparelho em: $msgs", msgs.isNotEmpty())
            snap("streaming-emulado-com-data")
            fecharDialogo()
        } finally {
            finishActivity(settings)
        }
    }

    // -------------------------------------------------- diagnóstico ORT (PC)
    /** §2.3 no emulador: mesmo áudio e rota, pelo motor da rota (sem UI). */
    @Test(timeout = 2_400_000)
    fun diagnosticoOrt() {
        val model = modelArg()
        val route = routeArg()
        ensureRouteReady(model, route)
        val threads = WhisperOrtRoute.threadsEfetivos(app)
        registrar("DIAG_THREADS", threads.toString())
        for ((tag, file) in listOf("n1a30" to wav30, "n1a" to wavFull)) {
            val opened = WhisperOfflineEngines.open(app, model.offlineId, route, "pt", threads)
            val engine = when (opened) {
                is WhisperOfflineEngines.Open.Ready -> opened.engine
                is WhisperOfflineEngines.Open.Refused -> error("abertura recusada: ${opened.reason}")
            }
            try {
                val outcome = engine.transcribe(file, { false }, {})
                val report = engine.lastReport
                val txt = outcome.text
                val words = txt.split(Regex("\\s+")).filter { it.isNotBlank() }.size
                val bens = Regex("(?i)\\bbem\\b").findAll(txt).count()
                registrar("DIAG_${model.key}_${route.id}_${tag}_STATUS", outcome.status.name)
                registrar("DIAG_${model.key}_${route.id}_${tag}_PARTIAL", outcome.partial.toString())
                registrar("DIAG_${model.key}_${route.id}_${tag}_CHARS", txt.length.toString())
                registrar("DIAG_${model.key}_${route.id}_${tag}_WORDS", words.toString())
                registrar("DIAG_${model.key}_${route.id}_${tag}_BENS", bens.toString())
                registrar("DIAG_${model.key}_${route.id}_${tag}_MS", (report?.elapsedMs ?: -1L).toString())
                registrar("DIAG_${model.key}_${route.id}_${tag}_PARAMS", report?.params?.toString() ?: "null")
                registrar("DIAG_${model.key}_${route.id}_${tag}_CHUNKS", report?.chunks?.joinToString(";") { "r=${it.route},replay=${it.replay}" } ?: "null")
                salvarTexto("diag-${model.key}-${route.id}-$tag", txt)
            } finally {
                runCatching { engine.close() }
            }
        }
    }

    /**
     * INT-6C §4.3 (P1) — após reabrir a tela de modelos, o botão "Ver último
     * teste" está visível nas duas categorias e mostra a tabela salva (datas
     * e sugerida/incompleta), sem precisar medir de novo. Lê os dois arquivos
     * de resultado e registra o resumo para confronto automático com os JSONs.
     */
    @Test(timeout = 300_000)
    fun verUltimoTesteSalvo() {
        for (cat in listOf(LocalAsrModelCards.CATEGORY_OFFLINE, LocalAsrModelCards.CATEGORY_STREAMING)) {
            val a = openModels(cat)
            try {
                await("botão Ver último teste visível em $cat", 30_000) {
                    var vis = false
                    inst.runOnMainSync {
                        vis = a.findViewById<Button>(R.id.models_last_test)?.isShown == true
                    }
                    vis
                }
                inst.runOnMainSync { a.findViewById<Button>(R.id.models_last_test).performClick() }
                awaitObject("tabela do último teste em $cat", 30_000) {
                    device.findObject(By.textContains("Medido em"))
                }
                val textos = device.findObjects(By.clazz(TextView::class.java.name)).mapNotNull { it.text }
                val sum = textos.filter {
                    it.contains("Medido em") || it.contains("Incompleto") ||
                        it.contains("Sugestão") || it.contains("datas")
                }.joinToString(" | ")
                registrar("ULTIMO_TESTE_$cat", sum.take(4000))
                // INT-6C §4.3 — texto integral do diálogo para confronto automático
                // das seis rotas/datas contra os JSONs (não só a data do topo).
                registrar("ULTIMO_TESTE_TEXTO_$cat", textos.joinToString(" | ").take(8000))
                snap("ultimo-teste-$cat")
                fecharDialogo()
            } finally {
                finishActivity(a)
            }
        }
    }

    /**
     * INT-6C §5 — repete SÓ o recorte de 30 s da N1-A (prefixo de 67 palavras)
     * em Tiny × ORT CPU, pelo motor do produto e com as threads efetivas da
     * configuração salva (8). Sela status/terminal, parcial/guarda, contagem
     * e texto; o WER pelo avaliador da INT-4 é cálculo externo sobre o texto.
     */
    /**
     * INT-6D §5.3 — 60 s de microfone real em silêncio com a tela apagada e
     * Parar ao acordar. Termina sem fala, sem `[PARCIAL …]`, e o serviço some.
     * Args: model, route, threads, execucao, previewPolicy.
     */
    @Test(timeout = 600_000)
    fun silencioRealTelaApagada() {
        val model = modelArg()
        val route = routeArg()
        ensureRouteReady(model, route)
        val original = LocalAsrSettings.readStateRaw()
        val originalThreads = WhisperOrtRoute.threadsEfetivos(app)
        val threads = texto("threads").toIntOrNull()
        if (threads != null) WhisperOrtRoute.setThreads(app, threads)
        val usadas = WhisperOrtRoute.threadsEfetivos(app)
        val policy = texto("previewPolicy", "D").uppercase()
        val policyAnterior = WhisperLiveSessions.acceptancePreviewAdmissionGuardOff
        WhisperLiveSessions.acceptancePreviewAdmissionGuardOff = policy == "D"
        val key = texto("execucao", "silencio-real")
        registrar("SILENCIO_REAL_THREADS", usadas.toString())
        registrar("SILENCIO_REAL_POLICY", policy)
        registrar("SILENCIO_REAL_PKG", pkg)
        registrar("SILENCIO_REAL_THERMAL_ANTES", thermalStatus().toString())
        var activity: RemoteSttActivity? = null
        try {
            LocalAsrSettings.setStreamId(model.streamId)
            LocalAsrSettings.selectWhisperRoute(model, route.id)
            activity = inst.startActivitySync(
                Intent(app, RemoteSttActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
            ) as RemoteSttActivity
            val act = activity!!
            dismissNativePrompt()
            await("botão vermelho habilitado", 90_000) {
                var ready = false
                inst.runOnMainSync {
                    val v = act.findViewById<View>(R.id.button_live_mic_stop)
                    ready = v.isShown && v.isEnabled
                }
                ready
            }
            val t0 = SystemClock.elapsedRealtime()
            inst.runOnMainSync {
                assertTrue("iniciar microfone real", act.findViewById<View>(R.id.button_live_mic_stop).performClick())
            }
            await("microfone real abriu", 120_000) {
                widgetText(act, R.id.status).contains("Ouvindo")
            }
            registrar("SILENCIO_REAL_ABERTURA_MS", (SystemClock.elapsedRealtime() - t0).toString())
            registrar("SILENCIO_REAL_STATUS_OUVINDO", widgetText(act, R.id.status).replace('\n', ' '))
            // O helper shell() do UiAutomation não aplica pipes: filtrar em Kotlin.
            val svcAntes = shell("dumpsys activity services $pkg").contains("WhisperJobService")
            registrar("SILENCIO_REAL_SERVICO_ANTES", svcAntes.toString())
            // Tela apagada durante 60 s de silêncio real.
            inst.uiAutomation.executeShellCommand("input keyevent 26").close()
            SystemClock.sleep(1500)
            val tApagou = SystemClock.elapsedRealtime()
            registrar(
                "SILENCIO_REAL_WAKE_AO_APAGAR",
                shell("dumpsys power").lines().firstOrNull { it.contains("mWakefulness=") }?.trim().orEmpty(),
            )
            SystemClock.sleep(60_000)
            registrar("SILENCIO_REAL_TELA_APAGADA_MS", (SystemClock.elapsedRealtime() - tApagou).toString())
            // Acorda e toca em Parar.
            inst.uiAutomation.executeShellCommand("input keyevent 224").close()
            SystemClock.sleep(800)
            runCatching { inst.uiAutomation.executeShellCommand("wm dismiss-keyguard").close() }
            SystemClock.sleep(400)
            await("botão vermelho depois de acordar", 30_000) {
                var ready = false
                inst.runOnMainSync {
                    val v = act.findViewById<View>(R.id.button_live_mic_stop)
                    ready = v.isShown && v.isEnabled
                }
                ready
            }
            val tStop = SystemClock.elapsedRealtime()
            snap("silencio-real-$key-parar")
            inst.runOnMainSync {
                assertTrue("parar do silêncio real", act.findViewById<View>(R.id.button_live_mic_stop).performClick())
            }
            // Terminal: status fora dos estados de andamento e serviço ausente.
            await("finalizou silêncio real", 600_000) {
                val st = widgetText(act, R.id.status)
                val concluido = !st.contains("Ouvindo") && !st.contains("Carregando") &&
                    !st.contains("Em conclusão") && !st.contains("Aguarde")
                val servindo = shell("dumpsys activity services $pkg").contains("WhisperJobService")
                concluido && !servindo
            }
            val tFinal = SystemClock.elapsedRealtime()
            inst.waitForIdleSync()
            val txt = widgetText(act, R.id.live_transcript_text)
            val status = widgetText(act, R.id.status)
            salvarTexto("silencio-real-$key", txt)
            registrar("SILENCIO_REAL_T2_MS", (tFinal - tStop).toString())
            registrar("SILENCIO_REAL_CHARS", txt.length.toString())
            registrar("SILENCIO_REAL_STATUS", status.replace('\n', ' '))
            registrar("SILENCIO_REAL_TEXTO", txt.replace('\n', ' ').take(400))
            registrar("SILENCIO_REAL_THERMAL_DEPOIS", thermalStatus().toString())
            snap("silencio-real-$key-resultado")
            assertFalse("não pode sair parcial: $txt", txt.contains("[PARCIAL"))
            assertTrue("sem fala: o texto precisa ficar vazio: ${txt.take(120)}", txt.trim().isEmpty())
            assertFalse("status não pode indicar parcial: $status", status.contains("parcial", ignoreCase = true))
            assertTrue(
                "o serviço WhisperJobService precisa sumir",
                !shell("dumpsys activity services $pkg").contains("WhisperJobService"),
            )
        } finally {
            runCatching { inst.uiAutomation.executeShellCommand("input keyevent 224").close() }
            runCatching { salvarEventosLive(key) }
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(300)
            WhisperLiveSessions.acceptancePreviewAdmissionGuardOff = policyAnterior
            if (threads != null) WhisperOrtRoute.setThreads(app, originalThreads)
            LocalAsrSettings.setStreamId(original.streamId)
        }
    }

    @Test(timeout = 600_000)
    fun tinyOrtCpu30() {
        val model = WhisperLocalModel.TINY
        val route = PreviewBlockRoute.ORT_CPU
        ensureRouteReady(model, route)
        val threads = WhisperOrtRoute.threadsEfetivos(app)
        registrar("TINY30_THREADS", threads.toString())
        registrar("TINY30_WAV_BYTES", wav30.length().toString())
        val opened = WhisperOfflineEngines.open(app, model.offlineId, route, "pt", threads)
        val engine = when (opened) {
            is WhisperOfflineEngines.Open.Ready -> opened.engine
            is WhisperOfflineEngines.Open.Refused -> error("abertura recusada: ${opened.reason}")
        }
        try {
            val t0 = SystemClock.elapsedRealtime()
            val outcome = engine.transcribe(wav30, { false }, {})
            val dt = SystemClock.elapsedRealtime() - t0
            val words = outcome.text.split(Regex("\\s+")).filter { it.isNotBlank() }
            registrar("TINY30_STATUS", outcome.status.name)
            registrar("TINY30_PARTIAL", outcome.partial.toString())
            registrar("TINY30_PHASE", outcome.phase)
            registrar("TINY30_MESSAGE", outcome.message.take(400))
            registrar("TINY30_MS", dt.toString())
            registrar("TINY30_CHARS", outcome.text.length.toString())
            registrar("TINY30_WORDS", words.size.toString())
            registrar("TINY30_BEM", Regex("(?i)\\bbem\\b").findAll(outcome.text).count().toString())
            registrar(
                "TINY30_GUARDA_INDICADA",
                if (outcome.partial && (outcome.message.contains("loop", true) ||
                        outcome.message.contains("repet", true) || outcome.message.contains("parcial", true))) {
                    "parcial:" + outcome.message.take(200)
                } else if (outcome.status != TranscriptionOutcome.Status.SUCCESS) {
                    "terminal=" + outcome.status.name
                } else {
                    "sem_aborto_indicado_no_terminal"
                },
            )
            val rep = engine.lastReport
            registrar("TINY30_REPORT_CHUNKS", rep?.chunks?.joinToString(";") { "${it.route}:${it.replay}" }.orEmpty())
            registrar("TINY30_REPORT_CAPACITY", rep?.capacityNotes?.joinToString(";").orEmpty().take(1000))
            registrar("TINY30_REPORT_CUTNOTES", rep?.cutNotes?.joinToString(";").orEmpty().take(1000))
            salvarTexto("tiny-ort-cpu-n1a30", outcome.text)
        } finally {
            runCatching { engine.close() }
        }
    }
}
