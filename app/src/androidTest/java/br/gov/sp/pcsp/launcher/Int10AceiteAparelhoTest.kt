package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

/**
 * INT-10 — Small/Turbo no PJA110: instalação pela tela, arquivo (N1-A), ao vivo
 * (replay N1-A) com PSS a cada 10 s, estado de rotas e remoção pela tela.
 *
 * Args: model=small|v3turbo route=whisper.cpp|ort-cpu|ort-npu audio=n1a|n1a30
 * Resultados em {externalFilesDir}/int10-resultados.txt; textos em int10-textos/;
 * capturas em int10-capturas/.
 */
@RunWith(AndroidJUnit4::class)
class Int10AceiteAparelhoTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(inst)
    private val pkg: String get() = app.packageName
    private val args get() = InstrumentationRegistry.getArguments()
    private val outDir: File get() = File(app.getExternalFilesDir(null), "int10-capturas").apply { mkdirs() }
    private val textosDir: File get() = File(app.getExternalFilesDir(null), "int10-textos").apply { mkdirs() }
    private val log: File get() = File(app.getExternalFilesDir(null), "int10-resultados.txt")
    private val wav30: File get() = File(app.getExternalFilesDir(null), "n1a30.wav")
    private val wavFull: File get() = File(app.getExternalFilesDir(null), "N1-A.wav")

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
        assertTrue("N1-A.wav ausente", wavFull.isFile && wavFull.length() > 1_700_000L)
        assertTrue("n1a30.wav ausente", wav30.isFile && wav30.length() > 900_000L)
        WhisperOrtRoute.setThreads(app, 8)
        registrar("THREADS", WhisperOrtRoute.threadsEfetivos(app).toString())
        registrar("THERMAL_INICIO", thermalStatus().toString())
    }

    private fun await(message: String, timeoutMs: Long = 60_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { predicate() }.getOrDefault(false)) return
            SystemClock.sleep(100)
        }
        throw AssertionError("$message (tempo esgotado)")
    }

    private fun awaitView(message: String, timeoutMs: Long = 60_000, find: () -> UiObject2?): UiObject2 {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            find()?.let { return it }
            SystemClock.sleep(150)
        }
        throw AssertionError("$message (tempo esgotado)")
    }

    private fun snap(name: String) {
        runCatching { device.takeScreenshot(File(outDir, "$name.png")) }
    }

    private fun registrar(chave: String, valor: String) {
        synchronized(log) { log.appendText("$chave=$valor\n", Charsets.UTF_8) }
    }

    private fun salvarTexto(nome: String, texto: String) {
        File(textosDir, "$nome.txt").writeText(texto, Charsets.UTF_8)
    }

    private fun texto(nome: String, padrao: String = ""): String = args.getString(nome) ?: padrao

    private fun modelArg(): WhisperLocalModel =
        WhisperLocalModel.fromKey(texto("model")) ?: error("model ausente/inválido: ${texto("model")}")

    private fun routeArg(): PreviewBlockRoute =
        PreviewBlockRoute.entries.firstOrNull { it.id == texto("route") }
            ?: error("route ausente/inválido: ${texto("route")}")

    private fun audioFile(): File = if (texto("audio", "n1a") == "n1a30") wav30 else wavFull

    private fun byRes(id: String): UiObject2? = device.findObject(By.res(pkg, id))

    private fun finishActivity(a: Activity) {
        runCatching { inst.runOnMainSync { a.finish() } }
        SystemClock.sleep(350)
    }

    private fun thermalStatus(): Int {
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        return power.currentThermalStatus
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

    private fun routeReason(a: WhisperLocalModelActivity, name: String): String {
        var reason = ""
        inst.runOnMainSync {
            reason = routeRowLive(a, name)
                ?.findViewById<TextView>(R.id.route_reason)?.text?.toString().orEmpty()
        }
        return reason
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

    private fun chooseDialogPositive(label: String) {
        val button = awaitView("botão '$label' do diálogo", 60_000) {
            device.findObjects(By.res("android:id/button1"))
                .firstOrNull { it.text?.equals(label, ignoreCase = true) == true }
                ?: device.findObjects(By.res("android", "button1"))
                    .firstOrNull { it.text?.equals(label, ignoreCase = true) == true }
        }
        button.click()
        SystemClock.sleep(300)
    }

    @Test(timeout = 600_000)
    fun estadoRotas() {
        val model = modelArg()
        val a = openDetail(model)
        try {
            for (name in routeNames(a)) {
                registrar("ROTA_${model.key}_$name", "estado=${routeState(a, name)} motivo=${routeReason(a, name)}")
            }
            snap("estado-${model.key}")
        } finally {
            finishActivity(a)
        }
    }

    @Test(timeout = 3_600_000)
    fun instalar() {
        val model = modelArg()
        val route = routeArg()
        val nome = WhisperLocalRoutes.screenName(route)
        val a = openDetail(model)
        try {
            val antes = routeState(a, nome)
            registrar("INSTALAR_${model.key}_${route.id}_ANTES", antes)
            if (antes == "Pronta") {
                registrar("INSTALAR_${model.key}_${route.id}", "ja-pronta")
                snap("instalar-${model.key}-${route.id}-ja-pronta")
                return
            }
            if (antes.contains("Incompat", ignoreCase = true)) {
                registrar("INSTALAR_${model.key}_${route.id}", "INCOMPATIVEL motivo=${routeReason(a, nome)}")
                snap("instalar-${model.key}-${route.id}-incompativel")
                return
            }
            val ops = LocalAsrHost.operations()
            val key = WhisperModelKey.forModel(model)
            val stateBefore = ops.stateOf(key)
            clickRouteAction(a, nome, "Instalar")
            snap("instalar-${model.key}-${route.id}-plano")
            chooseDialogPositive("Instalar")
            snap("instalar-${model.key}-${route.id}-baixando")
            await("instalação de ${model.key}/${route.id} iniciou", 120_000) {
                routeState(a, nome) == "Pronta" || ops.stateOf(key) != stateBefore
            }
            await("instalação de ${model.key}/${route.id} terminou", 3_000_000) {
                routeState(a, nome) == "Pronta" ||
                    ops.stateOf(key) == "FAILED" || ops.stateOf(key) == "CANCELLED"
            }
            val depois = routeState(a, nome)
            snap("instalar-${model.key}-${route.id}-fim")
            registrar("INSTALAR_${model.key}_${route.id}_DEPOIS", "$depois motivo=${routeReason(a, nome)}")
            if (depois != "Pronta") {
                throw AssertionError(
                    "instalação de ${model.key}/${route.id} falhou: estado=${ops.stateOf(key)} " +
                        "msg=${ops.workMessage(key)} detalhe=${ops.technicalDetail(key)}"
                )
            }
            ensureRouteReady(model, route)
            registrar("INSTALAR_${model.key}_${route.id}", "Pronta")
        } finally {
            finishActivity(a)
        }
    }

    @Test(timeout = 600_000)
    fun remover() {
        val model = modelArg()
        val route = routeArg()
        val nome = WhisperLocalRoutes.screenName(route)
        // Rota de modelo local selecionada nos dois microfones fica "Em uso" e
        // o produto recusa remover; volta o seletor para o servidor remoto
        // (mesmo caminho da INT-6) para que a remoção pela tela fique disponível.
        LocalAsrSettings.setRestId(TranscriptionModelStore.SERVER_NAME)
        LocalAsrSettings.setStreamId(TranscriptionModelStore.SERVER_NAME)
        val a = openDetail(model)
        try {
            val antes = routeState(a, nome)
            registrar("REMOVER_${model.key}_${route.id}_ANTES", antes)
            if (antes == "Pronta") {
                clickRouteAction(a, nome, "Remover")
                snap("remover-${model.key}-${route.id}-dialogo")
                chooseDialogPositive("Remover")
                await("rota ${model.key}/${route.id} removida", 300_000) {
                    routeState(a, nome) != "Pronta"
                }
            }
            val depois = routeState(a, nome)
            snap("remover-${model.key}-${route.id}-fim")
            registrar("REMOVER_${model.key}_${route.id}_DEPOIS", "$depois motivo=${routeReason(a, nome)}")
        } finally {
            finishActivity(a)
        }
    }

    @Test(timeout = 2_700_000)
    fun arquivoN1A() {
        arquivoN1AExec()
    }

    private fun arquivoN1AExec() {
        val model = modelArg()
        val route = routeArg()
        val audio = audioFile()
        val tag = "${model.key}-${route.id}"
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
            awaitView("arquivo selecionado por $tag", 60_000) {
                byRes("selected_file")?.takeIf { it.text == "1 arquivo selecionado" }
            }
            snap("arquivo-$tag-selecionado")
            awaitView("botão transcrever habilitado por $tag", 60_000) {
                byRes("button_transcribe")?.takeIf { it.isEnabled }
            }.click()
            snap("arquivo-$tag-transcrevendo")
            registrar("ARQUIVO_${tag}_THERMAL_ANTES", thermalStatus().toString())
            await("transcrição de $tag concluída", 1_800_000) {
                val acoes = byRes("output_actions")
                val status = byRes("status")?.text.orEmpty()
                (acoes != null && !acoes.visibleBounds.isEmpty) ||
                    status.contains("Concluído") || status.contains("concluído")
            }
            await("texto final de $tag", 60_000) {
                byRes("live_transcript_text")?.text?.isNotBlank() == true
            }
            val txt = byRes("live_transcript_text")!!.text.toString()
            val ms = (System.nanoTime() - started) / 1_000_000L
            snap("arquivo-$tag-resultado")
            salvarTexto("arquivo-$tag", txt)
            registrar("ARQUIVO_${tag}_MS", ms.toString())
            registrar("ARQUIVO_${tag}_CHARS", txt.length.toString())
            registrar("ARQUIVO_${tag}_THERMAL_DEPOIS", thermalStatus().toString())
            assertTrue("texto de $tag curto demais: ${txt.take(100)}", txt.trim().length > 80)
        } finally {
            activity?.let { runCatching { inst.runOnMainSync { it.finish() } } }
            SystemClock.sleep(300)
            LocalAsrSettings.setBatchIds(original.batchIds)
            LocalAsrSettings.setBatchSerial(originalSerial)
        }
    }

    @Test(timeout = 900_000)
    fun removerModelo() {
        val model = modelArg()
        // Nada de modelo local selecionado nos microfones para a remoção do
        // modelo inteiro (as rotas restantes são compartilhadas entre si).
        LocalAsrSettings.setRestId(TranscriptionModelStore.SERVER_NAME)
        LocalAsrSettings.setStreamId(TranscriptionModelStore.SERVER_NAME)
        val a = openDetail(model)
        try {
            await("botão Remover modelo", 120_000) {
                var ready = false
                inst.runOnMainSync {
                    val b = a.findViewById<View>(R.id.whisper_remove_model)
                    ready = b != null && b.isShown && b.isEnabled
                }
                ready
            }
            inst.runOnMainSync {
                assertTrue(
                    "clique Remover modelo",
                    a.findViewById<View>(R.id.whisper_remove_model).performClick(),
                )
            }
            snap("remover-modelo-${model.key}-dialogo")
            chooseDialogPositive("Remover")
            snap("remover-modelo-${model.key}-depois")
            await("modelo ${model.key} sem rotas prontas", 300_000) {
                val names = routeNames(a)
                names.isNotEmpty() && names.all { routeState(a, it) != "Pronta" }
            }
            registrar("REMOVER_MODELO_${model.key}", "OK")
            for (name in routeNames(a)) {
                registrar("REMOVER_MODELO_${model.key}_$name", "estado=${routeState(a, name)}")
            }
        } finally {
            finishActivity(a)
        }
    }

    private fun pssKb(): Int {
        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info = manager.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))
        return info.firstOrNull()?.totalPss ?: -1
    }

    @Test(timeout = 2_700_000)
    fun aoVivoN1A() {
        val model = modelArg()
        val route = routeArg()
        val audio = audioFile()
        val tag = "${model.key}-${route.id}-${texto("audio", "n1a")}-exec${texto("exec", "1")}"
        ensureRouteReady(model, route)
        val original = LocalAsrSettings.readStateRaw()
        val stopPss = AtomicBoolean(false)
        val pssValues = mutableListOf<Int>()
        val pssThread = Thread {
            while (!stopPss.get()) {
                val pss = runCatching { pssKb() }.getOrDefault(-1)
                if (pss >= 0) {
                    synchronized(pssValues) { pssValues.add(pss) }
                    registrar("PSS_${tag}_KB", "${SystemClock.elapsedRealtime()} $pss")
                    registrar("TERMICO_${tag}", "${SystemClock.elapsedRealtime()} ${thermalStatus()}")
                }
                SystemClock.sleep(10_000)
            }
        }
        var activity: RemoteSttActivity? = null
        try {
            LocalAsrSettings.setStreamId(model.streamId)
            LocalAsrSettings.selectWhisperRoute(model, route.id)
            val all = LocalAsrPcm.readWav(audio).samples
            val samples = all.copyOf()
            pssThread.start()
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
                if (device.wait(androidx.test.uiautomator.Until.hasObject(by), 3000)) {
                    device.findObject(By.res("android", "button1"))?.click()
                }
            }
            await("PCM do vermelho chegou", 80_000) {
                if (act.replaySamples >= 22_400) return@await true
                // Rota não admitida no Streaming emulado: o produto mostra o
                // aviso "Streaming direto" com "Continuar" antes de gravar.
                val continuar = device.findObject(
                    By.text(Pattern.compile("continuar", Pattern.CASE_INSENSITIVE))
                )
                if (continuar != null) {
                    registrar("AOVIVO_${tag}_AVISO_STREAMING_DIRETO", "Continuar")
                    runCatching { continuar.click() }
                    SystemClock.sleep(250)
                }
                false
            }
            snap("aovivo-$tag-gravando")
            var lastText = ""
            var firstTextMs = -1L
            var lastChangeAt = t0
            var maxGapMs = 0L
            var interrompidaTermica = false
            while (act.replaySamples < samples.size) {
                val now = SystemClock.elapsedRealtime()
                val cur = textNow()
                if (cur.isNotBlank() && cur != lastText) {
                    if (firstTextMs < 0) firstTextMs = now - t0
                    maxGapMs = maxOf(maxGapMs, now - lastChangeAt)
                    lastChangeAt = now
                    lastText = cur
                }
                if (thermalStatus() >= 3) {
                    interrompidaTermica = true
                    registrar("AOVIVO_${tag}_INTERROMPIDA_TERMICA", "sim")
                    break
                }
                if (now - t0 > 900_000) break
                SystemClock.sleep(100)
            }
            snap("aovivo-$tag-antes-de-parar")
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
            var stopShown = true
            inst.runOnMainSync { stopShown = act.findViewById<View>(R.id.button_live_mic_stop).isShown }
            snap("aovivo-$tag-resultado")
            salvarTexto("aovivo-$tag", txt)
            registrar("AOVIVO_${tag}_PRIMEIRO_TEXTO_MS", firstTextMs.toString())
            registrar("AOVIVO_${tag}_MAIOR_INTERVALO_MS", maxGapMs.toString())
            registrar("AOVIVO_${tag}_T2_MS", (tFinal - tStopClick).toString())
            registrar("AOVIVO_${tag}_CHARS", txt.length.toString())
            registrar("AOVIVO_${tag}_PARAR_AINDA_VISIVEL", stopShown.toString())
            registrar("AOVIVO_${tag}_INTERROMPIDA_TERMICA", interrompidaTermica.toString())
            registrar("AOVIVO_${tag}_PID", android.os.Process.myPid().toString())
            registrar("AOVIVO_${tag}_THERMAL_DEPOIS", thermalStatus().toString())
            val pico = synchronized(pssValues) { pssValues.maxOrNull() ?: -1 }
            registrar("AOVIVO_${tag}_PSS_PICO_KB", pico.toString())
            assertTrue("texto do vermelho curto demais: ${txt.take(100)}", txt.trim().length > 80)
        } finally {
            stopPss.set(true)
            runCatching { pssThread.join(2_000) }
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(300)
            LocalAsrSettings.setStreamId(original.streamId)
        }
    }
}
