package br.gov.sp.pcsp.launcher

import android.app.Activity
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * INT-6 — provas no aparelho (PJA110) da validação do Whisper local:
 * telas/instalação/seletores, transcrição por arquivo/branco/vermelho,
 * benchmark e Streaming emulado. A documentação e os critérios estão no
 * pré-registro da rodada; este teste só mede e registra o que vê.
 *
 * Args (InstrumentationRegistry):
 * - model=tiny|base  route=whisper.cpp|ort-cpu|ort-npu|ort-hybrid
 * - audio=n1a30|n1a|long300 (arquivo ou replay); audio default n1a30.
 *
 * Resultados: `{externalFilesDir}/int6-resultados.txt`,
 * textos em `{externalFilesDir}/int6-textos/`, capturas em
 * `{externalFilesDir}/int6-capturas/`.
 */
@RunWith(AndroidJUnit4::class)
class Int6AceiteAparelhoTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(inst)
    private val pkg: String get() = app.packageName
    private val args get() = InstrumentationRegistry.getArguments()
    private val outDir: File get() = File(app.getExternalFilesDir(null), "int6-capturas").apply { mkdirs() }
    private val textosDir: File get() = File(app.getExternalFilesDir(null), "int6-textos").apply { mkdirs() }
    private val log: File get() = File(app.getExternalFilesDir(null), "int6-resultados.txt")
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
        // Nenhum cenário simulado do motor/rotas pode estar ativo.
        app.getSharedPreferences("acceptance_int3a", 0).edit().clear().commit()
        assertTrue("n1a30.wav ausente", wav30.isFile && wav30.length() > 900_000L)
    }

    // ---------------------------------------------------------------- apoio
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

    private fun snap(name: String) {
        runCatching { device.takeScreenshot(File(outDir, "$name.png")) }
    }

    private fun registrar(chave: String, valor: String) {
        log.appendText("$chave=$valor\n", Charsets.UTF_8)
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

    private fun audioFile(): File = when (texto("audio", "n1a30")) {
        "n1a" -> wavFull
        "long300" -> wavLong
        else -> wav30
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

    private fun opState(model: WhisperLocalModel): String? =
        LocalAsrHost.operations().stateOf(WhisperModelKey.forModel(model))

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

    // ----------------------------------------------------- telas (A1–A3/A6)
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

    private fun instalarViaTela(model: WhisperLocalModel, route: PreviewBlockRoute) {
        val nome = WhisperLocalRoutes.screenName(route)
        val a = openDetail(model)
        try {
            snap("rotas-${model.key}-antes")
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
            await("instalação de ${model.key}/${route.id} terminou", 2_400_000) {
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

    private fun selectSpinnerAndWait(
        a: ModelSettingsActivity,
        spinnerId: Int,
        label: String,
        white: Boolean,
    ) {
        val labels = spinnerLabels(a, spinnerId)
        val index = labels.indexOf(label)
        assertTrue("'$label' não está no seletor: $labels", index >= 0)
        inst.runOnMainSync {
            a.findViewById<Spinner>(spinnerId).setSelection(index, true)
        }
        val model = WhisperLocalModel.fromKey(
            label.removePrefix("Local (Whisper ").removeSuffix(")").lowercase()
        ) ?: error("rótulo inesperado: $label")
        val esperadoId = if (white) model.offlineId else model.streamId
        await("seletor ${if (white) "branco" else "vermelho"} aplicou '$label'", 30_000) {
            val state = LocalAsrSettings.readStateRaw()
            (if (white) state.restId else state.streamId) == esperadoId
        }
    }

    @Test(timeout = 1_200_000)
    fun telasIniciais() {
        registrar("THERMAL_INICIO", thermalStatus().toString())
        // A1 — Ferramentas sem Whisper.
        val tools = inst.startActivitySync(
            Intent(app, ToolsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ToolsActivity
        try {
            await("tela Ferramentas", 60_000) { device.findObject(By.text("Ferramentas")) != null }
            await("cartões de ferramentas", 60_000) { device.findObject(By.res(pkg, "button_transcription")) != null }
            val whisperNodes = device.findObjects(By.textContains("Whisper"))
            assertTrue("Ferramentas não pode ter Whisper: ${whisperNodes.map { it.text }}", whisperNodes.isEmpty())
            registrar("A1_FERRAMENTAS_SEM_WHISPER", "OK")
            snap("01-ferramentas-sem-whisper")
        } finally {
            finishActivity(tools)
        }
        // A3 — a tela de modelos oferece os quatro Whisper.
        val models = openModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
        try {
            val esperados = listOf(
                "Local (Whisper Tiny)", "Local (Whisper Base)",
                "Local (Whisper Small)", "Local (Whisper Large V3 Turbo)",
            )
            await("os quatro cartões Whisper", 90_000) {
                val titles = cardTitles(models)
                esperados.all { it in titles }
            }
            registrar("A3_CARTOES", cardTitles(models).joinToString(" | "))
            snap("02-modelos-quatro-whisper")
        } finally {
            finishActivity(models)
        }
        // A2 — Configurações tem os dois seletores (sem Whisper ainda, se nada instalado).
        val settings = openSettings()
        try {
            val white = spinnerLabels(settings, R.id.stt_rest_selector)
            val red = spinnerLabels(settings, R.id.stt_stream_selector)
            assertTrue("seletor branco vazio", white.isNotEmpty())
            assertTrue("seletor vermelho vazio", red.isNotEmpty())
            registrar("A2_SELETOR_BRANCO", white.joinToString(" | "))
            registrar("A2_SELETOR_VERMELHO", red.joinToString(" | "))
            snap("03-configuracoes-seletores")
        } finally {
            finishActivity(settings)
        }
        // A6 — rotas de Tiny: HYBRID incompatível com motivo; as 3 demais oferecidas.
        val detail = openDetail(WhisperLocalModel.TINY)
        try {
            val nomes = routeNames(detail)
            registrar("A6_ROTAS_TINY", nomes.joinToString(" | "))
            val hibrido = WhisperLocalRoutes.screenName(PreviewBlockRoute.ORT_HYBRID)
            assertTrue("rota HYBRID precisa aparecer para explicar a incompatibilidade", hibrido in nomes)
            assertEquals("Incompatível", routeState(detail, hibrido))
            val motivo = routeReason(detail, hibrido)
            registrar("A6_MOTIVO_HYBRID", motivo)
            assertTrue("motivo da incompatibilidade: $motivo", motivo.contains("só para o Large V3 Turbo"))
            for (r in listOf(PreviewBlockRoute.WHISPER_CPP, PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.ORT_NPU)) {
                assertTrue("rota $r deve estar oferecida", WhisperLocalRoutes.screenName(r) in nomes)
                assertFalse("rota $r não pode estar incompatível",
                    routeState(detail, WhisperLocalRoutes.screenName(r)) == "Incompatível")
            }
            snap("04-rotas-tiny-incompativel-hybrid")
        } finally {
            finishActivity(detail)
        }
    }

    @Test(timeout = 7_200_000)
    fun roteiroInstalacaoESeletores() {
        // Os seletores partem do servidor para que a escolha no branco seja um
        // evento real de UI (e não um spinner já posicionado em Tiny).
        LocalAsrSettings.setRestId(TranscriptionModelStore.SERVER_NAME)
        LocalAsrSettings.setStreamId(TranscriptionModelStore.SERVER_NAME)
        // Estado inicial (nada instalado): nenhuma rota gravada.
        val rotaInicialTiny = LocalAsrSettings.whisperRouteId(WhisperLocalModel.TINY)
        val rotaInicialBase = LocalAsrSettings.whisperRouteId(WhisperLocalModel.BASE)
        registrar("A8_ROTA_INICIAL_TINY", rotaInicialTiny ?: "AUSENTE")
        registrar("A8_ROTA_INICIAL_BASE", rotaInicialBase ?: "AUSENTE")

        // A4/A8 — Tiny só em whisper.cpp; instalar NÃO grava rota.
        instalarViaTela(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP)
        assertNull("instalar não pode escolher rota de Tiny", LocalAsrSettings.whisperRouteId(WhisperLocalModel.TINY))
        registrar("A8_INSTALAR_NAO_GRAVA_ROTA_TINY", "OK")

        // A7 — seletor branco com UMA rota pronta: ela é usada (dinâmica) e o
        // restId fica Tiny; nenhuma rota é GRAVADA (não há escolha explícita).
        val s1 = openSettings()
        try {
            selectSpinnerAndWait(s1, R.id.stt_rest_selector, "Local (Whisper Tiny)", white = true)
            assertNull(
                "com uma única rota pronta, não pode haver rota gravada (não há escolha explícita)",
                LocalAsrSettings.whisperRouteId(WhisperLocalModel.TINY),
            )
            assertEquals(
                "restId após selecionar Tiny no branco",
                WhisperLocalModel.TINY.offlineId,
                LocalAsrSettings.readStateRaw().restId,
            )
            registrar("A7_BRANCO_TINY_UNICA_ROTA", "restId=${LocalAsrSettings.readStateRaw().restId}/rotaGravada=AUSENTE")
            snap("05-seletor-branco-tiny-unica-rota")
        } finally {
            finishActivity(s1)
        }

        // A4/A8 — instalar ORT CPU (2ª rota de Tiny) NÃO grava rota nem muda o restId.
        instalarViaTela(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU)
        assertNull("instalar 2ª rota não pode escolher rota de Tiny", LocalAsrSettings.whisperRouteId(WhisperLocalModel.TINY))
        assertEquals("restId não muda ao instalar", WhisperLocalModel.TINY.offlineId, LocalAsrSettings.readStateRaw().restId)
        registrar("A8_INSTALAR_ORT_CPU_TINY_SEM_ROTA", "OK")

        // A7/A8 — seletor vermelho com 2 rotas prontas e sem rota gravada: pede
        // escolha sem sugerir nem gravar; escolha explícita grava whisper.cpp.
        val s2 = openSettings()
        try {
            val labels = spinnerLabels(s2, R.id.stt_stream_selector)
            val idx = labels.indexOf("Local (Whisper Tiny)")
            assertTrue("Tiny deve estar no seletor vermelho: $labels", idx >= 0)
            inst.runOnMainSync { s2.findViewById<Spinner>(R.id.stt_stream_selector).setSelection(idx, true) }
            awaitObject("diálogo 'Escolha a rota de Local (Whisper Tiny)'", 30_000) {
                device.findObject(By.textContains("Escolha a rota de"))
            }
            assertNull("diálogo não pode sugerir/gravar rota antes do toque",
                LocalAsrSettings.whisperRouteId(WhisperLocalModel.TINY))
            snap("06-escolha-rota-tiny-sem-sugestao")
            device.findObject(By.text("CPU (whisper.cpp)")).click()
            await("rota whisper.cpp gravada pelo diálogo", 30_000) {
                LocalAsrSettings.whisperRouteId(WhisperLocalModel.TINY) == PreviewBlockRoute.WHISPER_CPP.id
            }
            assertEquals("streamId após escolher Tiny no vermelho",
                WhisperLocalModel.TINY.streamId, LocalAsrSettings.readStateRaw().streamId)
            registrar("A7_VERMELHO_TINY", "streamId=${LocalAsrSettings.readStateRaw().streamId}/rota=whisper.cpp")
            snap("07-seletor-vermelho-tiny-whispercpp")
        } finally {
            finishActivity(s2)
        }

        // A4/A8 — instalar a 3ª rota de Tiny (NPU) NÃO muda a rota escolhida.
        instalarViaTela(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_NPU)
        assertEquals("instalar ort-npu não muda a rota gravada de Tiny",
            PreviewBlockRoute.WHISPER_CPP.id, LocalAsrSettings.whisperRouteId(WhisperLocalModel.TINY))
        assertEquals("instalar ort-npu não muda o restId",
            WhisperLocalModel.TINY.offlineId, LocalAsrSettings.readStateRaw().restId)
        assertEquals("instalar ort-npu não muda o streamId",
            WhisperLocalModel.TINY.streamId, LocalAsrSettings.readStateRaw().streamId)
        registrar("A8_TINY_ROTA_APOS_INSTALAR_ORT_NPU", "whisper.cpp")

        // Base: whisper.cpp + ORT CPU; instalar não grava rota.
        instalarViaTela(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP)
        assertNull("instalar não pode escolher rota de Base", LocalAsrSettings.whisperRouteId(WhisperLocalModel.BASE))
        instalarViaTela(WhisperLocalModel.BASE, PreviewBlockRoute.ORT_CPU)
        assertNull("instalar 2ª rota não pode escolher rota de Base", LocalAsrSettings.whisperRouteId(WhisperLocalModel.BASE))
        registrar("A8_INSTALAR_BASE_SEM_ROTA", "OK")

        // A7/A8 — seletor branco (Base, 2 rotas, sem rota gravada): pede escolha;
        // escolha explícita grava whisper.cpp; streamId (Tiny) não muda.
        val s3 = openSettings()
        try {
            val labels = spinnerLabels(s3, R.id.stt_rest_selector)
            val idx = labels.indexOf("Local (Whisper Base)")
            assertTrue("Base deve estar no seletor branco: $labels", idx >= 0)
            inst.runOnMainSync { s3.findViewById<Spinner>(R.id.stt_rest_selector).setSelection(idx, true) }
            awaitObject("diálogo 'Escolha a rota de Local (Whisper Base)'", 30_000) {
                device.findObject(By.textContains("Escolha a rota de"))
            }
            assertNull("diálogo não pode sugerir/gravar rota de Base antes do toque",
                LocalAsrSettings.whisperRouteId(WhisperLocalModel.BASE))
            snap("08-escolha-rota-base-sem-sugestao")
            device.findObject(By.text("CPU (whisper.cpp)")).click()
            await("rota whisper.cpp gravada para Base", 30_000) {
                LocalAsrSettings.whisperRouteId(WhisperLocalModel.BASE) == PreviewBlockRoute.WHISPER_CPP.id
            }
            assertEquals("restId após escolher Base no branco",
                WhisperLocalModel.BASE.offlineId, LocalAsrSettings.readStateRaw().restId)
            assertEquals("streamId não muda ao escolher Base no branco",
                WhisperLocalModel.TINY.streamId, LocalAsrSettings.readStateRaw().streamId)
            registrar("A7_BRANCO_BASE", "restId=${LocalAsrSettings.readStateRaw().restId}/rota=whisper.cpp")
            snap("09-seletor-branco-base-whispercpp")
        } finally {
            finishActivity(s3)
        }

        // A4/A8 — instalar a 3ª rota de Base (NPU) NÃO muda a rota escolhida.
        instalarViaTela(WhisperLocalModel.BASE, PreviewBlockRoute.ORT_NPU)
        assertEquals("instalar ort-npu não muda a rota gravada de Base",
            PreviewBlockRoute.WHISPER_CPP.id, LocalAsrSettings.whisperRouteId(WhisperLocalModel.BASE))
        assertEquals("instalar ort-npu não muda o restId",
            WhisperLocalModel.BASE.offlineId, LocalAsrSettings.readStateRaw().restId)
        assertEquals("instalar ort-npu não muda o streamId",
            WhisperLocalModel.TINY.streamId, LocalAsrSettings.readStateRaw().streamId)
        registrar("A8_BASE_ROTA_APOS_INSTALAR_ORT_NPU", "whisper.cpp")

        // Os dois seletores mostram os dois modelos Whisper; rotas seguem gravadas.
        val s4 = openSettings()
        try {
            val white = spinnerLabels(s4, R.id.stt_rest_selector)
            val red = spinnerLabels(s4, R.id.stt_stream_selector)
            assertTrue("seletor branco deve ter Tiny e Base: $white",
                white.any { it.contains("Whisper Tiny") } && white.any { it.contains("Whisper Base") })
            assertTrue("seletor vermelho deve ter Tiny e Base: $red",
                red.any { it.contains("Whisper Tiny") } && red.any { it.contains("Whisper Base") })
            registrar("A7_SELETOR_BRANCO_FINAL", white.joinToString(" | "))
            registrar("A7_SELETOR_VERMELHO_FINAL", red.joinToString(" | "))
            snap("10-seletores-finais")
        } finally {
            finishActivity(s4)
        }

        // Todas as 6 rotas prontas.
        for (model in listOf(WhisperLocalModel.TINY, WhisperLocalModel.BASE)) {
            for (route in listOf(PreviewBlockRoute.WHISPER_CPP, PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.ORT_NPU)) {
                val facts = WhisperLocalRouteFacts.collect(app, model)
                assertEquals(
                    "rota ${route.id} de ${model.key} deveria estar pronta",
                    WhisperRouteStatus.PRONTA,
                    WhisperLocalRoutes.decide(model, route, facts).status,
                )
            }
        }
        registrar("A4_ROTAS_PRONTA", "tiny:3,base:3")
    }

    // -------------------------------------------------- transcrição (B1–B7)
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
            awaitView("botão transcrever habilitado por $key", 60_000) {
                byRes("button_transcribe")?.takeIf { it.isEnabled }
            }.click()
            snap("arquivo-$key-transcrevendo")
            registrar("B1_THERMAL_ANTES_$key", thermalStatus().toString())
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
            registrar("B1_ARQUIVO_${key}_MS", ms.toString())
            registrar("B1_ARQUIVO_${key}_CHARS", txt.length.toString())
            registrar("B1_THERMAL_DEPOIS_$key", thermalStatus().toString())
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

    private fun microfoneBranco(model: WhisperLocalModel, route: PreviewBlockRoute, key: String) {
        ensureRouteReady(model, route)
        val original = LocalAsrSettings.readStateRaw()
        var activity: RemoteSttActivity? = null
        try {
            LocalAsrSettings.setRestId(model.offlineId)
            LocalAsrSettings.selectWhisperRoute(model, route.id)
            val samples = LocalAsrPcm.readWav(wav30).samples.copyOf(minOf(LocalAsrPcm.readWav(wav30).samples.size, 480_000))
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
            inst.runOnMainSync { act.injectLocalReplay(samples) }
            val t0 = SystemClock.elapsedRealtime()
            click(R.id.button_recording_action)
            await("PCM do branco chegou", 60_000) { act.replaySamples >= 22_400 }
            snap("branco-$key-gravando")
            await("replay do branco terminou", 300_000) { act.replaySamples == samples.size }
            click(R.id.button_recording_action)
            await("resultado definitivo do branco", 1_200_000) { act.replayFinals >= 1 }
            inst.waitForIdleSync()
            val txt = act.findViewById<TextView>(R.id.live_transcript_text).text?.toString().orEmpty()
            val ms = SystemClock.elapsedRealtime() - t0
            snap("branco-$key-resultado")
            salvarTexto("branco-$key", txt)
            registrar("B3_BRANCO_${key}_MS", ms.toString())
            registrar("B3_BRANCO_${key}_CHARS", txt.length.toString())
            assertTrue("texto do branco curto demais: ${txt.take(100)}", txt.trim().length > 80)
        } finally {
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(300)
            LocalAsrSettings.setRestId(original.restId)
        }
    }

    @Test(timeout = 2_700_000)
    fun microfoneBranco() {
        val model = modelArg()
        val route = routeArg()
        microfoneBranco(model, route, "${model.key}-${route.id}")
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
                if (device.wait(androidx.test.uiautomator.Until.hasObject(by), 3000)) {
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
            registrar("B4_VERMELHO_${key}_PRIMEIRO_TEXTO_MS", firstTextMs.toString())
            registrar("B4_VERMELHO_${key}_MAIOR_INTERVALO_MS", maxGapMs.toString())
            registrar("B6_VERMELHO_${key}_T2_MS", (tFinal - tStopClick).toString())
            registrar("B4_VERMELHO_${key}_CHARS", txt.length.toString())
            assertTrue("texto do vermelho curto demais: ${txt.take(100)}", txt.trim().length > 80)
        } finally {
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(300)
            LocalAsrSettings.setStreamId(original.streamId)
        }
    }

    @Test(timeout = 2_700_000)
    fun microfoneVermelho() {
        val model = modelArg()
        val route = routeArg()
        val audio = audioFile()
        val key = "${model.key}-${route.id}-${texto("audio", "n1a30")}"
        microfoneVermelho(model, route, audio, key)
    }

    private fun pssKb(): Int {
        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info = manager.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))
        return info.firstOrNull()?.totalPss ?: -1
    }

    /**
     * D3/D4 — 5 sessões ao vivo em sequência NO MESMO PROCESSO (a instrumentação
     * fica ativa). O baseline é depois de abrir e fechar uma tela sem carga.
     * PSS pelo ActivityManager (mesmo método em todas as medidas).
     */
    @Test(timeout = 2_400_000)
    fun memoriaCincoSessoes() {
        ensureRouteReady(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP)
        var a: RemoteSttActivity? = inst.startActivitySync(
            Intent(app, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE),
        ) as RemoteSttActivity
        SystemClock.sleep(1500)
        inst.runOnMainSync { a?.finish() }
        a = null
        SystemClock.sleep(3000)
        registrar("D3_PSS_BASELINE_KB", pssKb().toString())
        registrar("D3_THERMAL_BASELINE", thermalStatus().toString())
        for (i in 1..5) {
            microfoneVermelho(
                WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, wav30, "memoria-$i",
            )
            SystemClock.sleep(3000)
            registrar("D4_PSS_FECHAMENTO_${i}_KB", pssKb().toString())
            registrar("D4_THERMAL_FECHAMENTO_${i}", thermalStatus().toString())
        }
        registrar("D4_SESSOES", "5")
    }

    @Test(timeout = 180_000)
    fun prepararArquivoLongo() {
        LocalAsrSettings.setBatchIds(listOf(WhisperLocalModel.BASE.offlineId))
        LocalAsrSettings.setBatchSerial(true)
        LocalAsrSettings.selectWhisperRoute(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP.id)
        registrar("PREPARO_ARQUIVO_LONGO", "base/whisper.cpp")
    }

    /**
     * E2 — sessão ao vivo de 5 min (LONG-300S por replay) com a tela apagada.
     * A instrumentação fica ativa (é o jeito de injetar o áudio, já que não há
     * voz no microfone do aparelho a partir do PC); a tela é apagada por
     * `input keyevent 26` e só volta no finally. Mede T2/fim e o texto.
     */
    @Test(timeout = 1_500_000)
    fun microfoneVermelhoTelaApagada() {
        val model = modelArg()
        val route = routeArg()
        ensureRouteReady(model, route)
        val original = LocalAsrSettings.readStateRaw()
        val samples = LocalAsrPcm.readWav(wavLong).samples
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
                inst.runOnMainSync { ready = act.findViewById<View>(R.id.button_live_mic_stop).isShown }
                ready
            }
            inst.runOnMainSync { act.injectLocalReplay(samples) }
            val t0 = SystemClock.elapsedRealtime()
            inst.runOnMainSync {
                assertTrue("iniciar vermelho", act.findViewById<View>(R.id.button_live_mic_stop).performClick())
            }
            await("replay iniciou", 120_000) { act.replaySamples >= 22_400 }
            await("sessão ao vivo abriu", 60_000) {
                widgetText(act, R.id.status).contains("Ouvindo")
            }
            inst.uiAutomation.executeShellCommand("input keyevent 26").close()
            SystemClock.sleep(1500)
            // A confirmação de mWakefulness=Asleep é coletada pelo host; aqui
            // só enviamos o power keyevent e seguimos com o replay de 5 min.
            await("replay de 5 min terminou", 420_000) { act.replaySamples == samples.size }
            val tStop = SystemClock.elapsedRealtime()
            inst.runOnMainSync {
                assertTrue("parar vermelho", act.findViewById<View>(R.id.button_live_mic_stop).performClick())
            }
            await("texto final da tela apagada", 600_000) { act.replayFinals >= 1 }
            val tFinal = SystemClock.elapsedRealtime()
            inst.waitForIdleSync()
            val txt = widgetText(act, R.id.live_transcript_text)
            salvarTexto("tela-apagada-ao-vivo", txt)
            registrar("E2_TELA_APAGADA_TOTAL_MS", (tFinal - t0).toString())
            registrar("E2_TELA_APAGADA_T2_MS", (tFinal - tStop).toString())
            registrar("E2_TELA_APAGADA_CHARS", txt.length.toString())
            assertTrue("sem texto na sessão ao vivo com tela apagada", txt.trim().isNotEmpty())
        } finally {
            runCatching { inst.uiAutomation.executeShellCommand("input keyevent 224").close() }
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(400)
            LocalAsrSettings.setStreamId(original.streamId)
        }
    }

    @Test(timeout = 600_000)
    fun microfoneRealSanidade() {
        val model = WhisperLocalModel.TINY
        val route = PreviewBlockRoute.WHISPER_CPP
        ensureRouteReady(model, route)
        val original = LocalAsrSettings.readStateRaw()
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
                inst.runOnMainSync { ready = act.findViewById<View>(R.id.button_live_mic_stop).isShown }
                ready
            }
            inst.runOnMainSync { act.findViewById<View>(R.id.button_live_mic_stop).performClick() }
            await("microfone real abriu", 120_000) {
                var ouvindo = false
                inst.runOnMainSync {
                    ouvindo = act.findViewById<TextView>(R.id.status).text?.toString()
                        .orEmpty().contains("Ouvindo")
                }
                ouvindo
            }
            SystemClock.sleep(3000)
            snap("real-sanidade-aberto")
            registrar("B9_ABERTURA", "Ouvindo")
            inst.runOnMainSync { act.findViewById<View>(R.id.button_live_mic_stop).performClick() }
            await("microfone real encerrou", 300_000) {
                var finalizado = false
                inst.runOnMainSync {
                    val s = act.findViewById<TextView>(R.id.status).text?.toString().orEmpty()
                    finalizado = !s.contains("Ouvindo") && !s.contains("Carregando") &&
                        !s.contains("Em conclusão") && !s.contains("Aguarde")
                }
                finalizado
            }
            snap("real-sanidade-encerrado")
            registrar("B9_STATUS_FINAL", widgetText(act, R.id.status))
        } finally {
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(300)
            LocalAsrSettings.setStreamId(original.streamId)
        }
    }

    // --------------------------------------------------- benchmark (C1–C7)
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

    private fun marcarSomente(prefixo: String) {
        val boxes = checkboxes()
        assertTrue("nenhuma caixa no benchmark", boxes.isNotEmpty())
        for (cb in boxes) {
            val label = cb.text.orEmpty()
            val alvo = label.contains(prefixo, ignoreCase = true)
            if (alvo != cb.isChecked) cb.click()
        }
    }

    /** Rola o diálogo de seleção até achar o rótulo. */
    private fun scrollSelectionAte(contem: String) {
        if (checkboxes().any { it.text.orEmpty().contains(contem, ignoreCase = true) }) return
        repeat(6) {
            device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4,
                device.displayWidth / 2, device.displayHeight / 3, 30)
            SystemClock.sleep(400)
            if (checkboxes().any { it.text.orEmpty().contains(contem, ignoreCase = true) }) return@repeat
        }
    }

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

    /** C7: térmica grave interrompe o benchmark; espera baixar antes de seguir. */
    private fun esperarTermicaNaoGrave(key: String) {
        await("térmica grave baixar antes de continuar $key", 600_000) { thermalStatus() < 3 }
        registrar("C7_THERMAL_APOS_ESPERA_$key", thermalStatus().toString())
    }

    private fun fecharDialogo(label: String = "Fechar") {
        val b = device.findObject(By.text(label)) ?: return
        runCatching { b.click() }
        SystemClock.sleep(400)
    }

    private fun verUltimoTeste(act: LocalAsrModelsActivity): String {
        await("botão Ver último teste", 60_000) {
            var vis = false
            inst.runOnMainSync { vis = act.findViewById<View>(R.id.models_last_test)?.isShown == true }
            vis
        }
        inst.runOnMainSync { act.findViewById<Button>(R.id.models_last_test).performClick() }
        val summary = aguardarTabela(120_000)
        snap("ver-ultimo-teste-${System.currentTimeMillis()}")
        return summary
    }

    @Test(timeout = 7_200_000)
    fun benchmarkOffline() {
        // Usa threads=1 para que "Aplicar" mude o valor de forma observável.
        val threadsAntes = WhisperOrtRoute.threadsEfetivos(app)
        WhisperOrtRoute.setThreads(app, 1)
        registrar("C5_THREADS_ANTES_DO_TESTE", threadsAntes.toString())
        registrar("C5_THREADS_1_ANTES_DO_BENCHMARK", WhisperOrtRoute.threadsEfetivos(app).toString())
        val restAntes = LocalAsrSettings.readStateRaw().restId
        val streamAntes = LocalAsrSettings.readStateRaw().streamId
        val rotasAntes = WhisperLocalModel.entries.associateWith { LocalAsrSettings.whisperRouteId(it) }
        val store = LocalAsrHost.benchmarkStore(app)
        store.clear()
        app.getSharedPreferences("benchmark_selection", Context.MODE_PRIVATE).edit().clear().commit()
        var act: LocalAsrModelsActivity? = null
        try {
            act = openModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
            // Tiny: 3 rotas
            abrirSelecaoBenchmark(act)
            registrar("C1_LISTA_OFFLINE", checkboxes().joinToString(" | ") { it.text.orEmpty() })
            marcarSomente("Local (Whisper Tiny)")
            await("só Tiny marcado", 30_000) {
                val bs = checkboxes()
                bs.any { it.text.orEmpty().contains("Whisper Tiny") && it.isChecked } &&
                    bs.all { it.isChecked == it.text.orEmpty().contains("Whisper Tiny") }
            }
            snap("benchmark-offline-selecao-tiny")
            registrar("C1_SELECAO_TINY", "OK")
            awaitObject("botão Testar", 30_000) { device.findObject(By.text("Testar")) }.click()
            talvezBaixarAmostra()
            registrar("C7_THERMAL_OFFLINE_TINY_INICIO", thermalStatus().toString())
            val sumTiny = aguardarTabela()
            registrar("C4_TABELA_TINY", sumTiny)
            registrar("C7_THERMAL_OFFLINE_TINY_FIM", thermalStatus().toString())
            val eTiny = store.loadOfflineEntries()
            registrar("C2_OFFLINE_TINY_ENTRADAS", eTiny.joinToString(";") { "${it.routeId}@${it.savedAtMs}" })
            val tinyRotas = eTiny.count { it.routeId.contains("whisper:tiny") }
            registrar("C2_OFFLINE_TINY_ROTAS", tinyRotas.toString())
            assertTrue("offline Tiny não foi salvo", tinyRotas >= 1)
            fecharDialogo()
            // C7: se a térmica grave interrompeu, ela fica registrada e o próximo
            // bloco só começa quando a térmica deixar de ser grave.
            esperarTermicaNaoGrave("OFFLINE")

            // Base: 3 rotas; Tiny precisa continuar salvo.
            abrirSelecaoBenchmark(act)
            scrollSelectionAte("Whisper Base")
            marcarSomente("Local (Whisper Base)")
            await("só Base marcado", 30_000) {
                val bs = checkboxes()
                bs.any { it.text.orEmpty().contains("Whisper Base") && it.isChecked } &&
                    bs.all { it.isChecked == it.text.orEmpty().contains("Whisper Base") }
            }
            snap("benchmark-offline-selecao-base")
            awaitObject("botão Testar", 30_000) { device.findObject(By.text("Testar")) }.click()
            talvezBaixarAmostra()
            val sumBase = aguardarTabela()
            registrar("C4_TABELA_BASE", sumBase)
            val eBase = store.loadOfflineEntries()
            registrar("C2_OFFLINE_ENTRADAS_FINAIS", eBase.joinToString(";") { "${it.routeId}@${it.savedAtMs}" })
            val tinyFinal = eBase.count { it.routeId.contains("whisper:tiny") }
            val baseFinal = eBase.count { it.routeId.contains("whisper:base") }
            registrar("C2_OFFLINE_ENTRADAS_FINAIS_ROTAS", "tiny=$tinyFinal;base=$baseFinal")
            assertTrue("Base não foi salvo", baseFinal >= 1)
            assertTrue("Tiny preservado", tinyFinal >= 1)
            registrar("C3_OFFLINE_TINY_PRESERVADO", "OK")
            fecharDialogo()

            // "Ver último teste" com datas; ainda sem Aplicar, threads = 1.
            val sumSaved = verUltimoTeste(act)
            registrar("C4_VER_ULTIMO_TESTE", sumSaved)
            assertEquals("sem toque em Aplicar, threads continuam 1", 1, WhisperOrtRoute.threadsEfetivos(app))
            registrar("C5_THREADS_ANTES_DO_TOQUE", WhisperOrtRoute.threadsEfetivos(app).toString())
            snap("benchmark-ver-ultimo-teste-antes-aplicar")
            val sugerido = Regex("Sugestão Whisper:\\s*(\\d+)\\s*threads").find(sumSaved)
                ?.groupValues?.get(1)?.toIntOrNull()
            registrar("C5_THREADS_SUGERIDOS", sugerido?.toString() ?: "NAO_LIDO")
            assertNotNull("a tabela precisa sugerir threads do Whisper: $sumSaved", sugerido)
            // Se o valor corrente já for o sugerido (ex.: NPU em 1 thread), muda o
            // corrente como preparo para o toque provar a mudança. O que se mede é
            // que nada mudou sem o toque e que o toque aplica o sugerido.
            if (WhisperOrtRoute.threadsEfetivos(app) == sugerido) {
                WhisperOrtRoute.setThreads(app, if (sugerido == 1) 8 else 1)
            }
            val antesDoToque = WhisperOrtRoute.threadsEfetivos(app)
            registrar("C5_THREADS_ANTES_DO_TOQUE_AJUSTADO", antesDoToque.toString())
            // Aplicar muda threads; nada de rota muda.
            awaitObject("botão Aplicar", 30_000) { device.findObject(By.text("Aplicar")) }.click()
            await("threads aplicadas após o toque", 30_000) { WhisperOrtRoute.threadsEfetivos(app) == sugerido }
            val threadsDepois = WhisperOrtRoute.threadsEfetivos(app)
            registrar("C5_THREADS_DEPOIS_DO_TOQUE", threadsDepois.toString())
            assertTrue("Aplicar precisa mudar o valor corrente ($antesDoToque -> $threadsDepois)",
                threadsDepois != antesDoToque)
            assertEquals("restId não muda", restAntes, LocalAsrSettings.readStateRaw().restId)
            assertEquals("streamId não muda", streamAntes, LocalAsrSettings.readStateRaw().streamId)
            assertEquals("rotas gravadas não mudam", rotasAntes,
                WhisperLocalModel.entries.associateWith { LocalAsrSettings.whisperRouteId(it) })
            registrar("C5_ROTAS_INALTERADAS", "OK")
            snap("benchmark-depois-aplicar")
        } finally {
            act?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(300)
        }
    }

    @Test(timeout = 7_200_000)
    fun benchmarkStreaming() {
        val threads = WhisperOrtRoute.threadsEfetivos(app)
        registrar("C6_THREADS_NO_STREAMING", threads.toString())
        val store = LocalAsrHost.benchmarkStore(app)
        app.getSharedPreferences("benchmark_selection", Context.MODE_PRIVATE).edit().clear().commit()
        var act: LocalAsrModelsActivity? = null
        try {
            act = openModels(LocalAsrModelsActivity.CATEGORY_STREAMING)
            abrirSelecaoBenchmark(act)
            registrar("C1_LISTA_STREAMING", checkboxes().joinToString(" | ") { it.text.orEmpty() })
            marcarSomente("Local (Whisper Tiny)")
            await("só Tiny marcado no streaming", 30_000) {
                val bs = checkboxes()
                bs.any { it.text.orEmpty().contains("Whisper Tiny") && it.isChecked } &&
                    bs.all { it.isChecked == it.text.orEmpty().contains("Whisper Tiny") }
            }
            snap("benchmark-streaming-selecao-tiny")
            awaitObject("botão Testar", 30_000) { device.findObject(By.text("Testar")) }.click()
            talvezBaixarAmostra()
            registrar("C7_THERMAL_STREAMING_TINY_INICIO", thermalStatus().toString())
            val sumTiny = aguardarTabela()
            registrar("C4_TABELA_STREAMING_TINY", sumTiny)
            registrar("C7_THERMAL_STREAMING_TINY_FIM", thermalStatus().toString())
            val s1 = store.loadStreamingEntries()
            registrar("C2_STREAMING_TINY_ENTRADAS", s1.joinToString(";") { "${it.routeId}@${it.savedAtMs}" })
            val tinyStreaming = s1.count { it.routeId.contains("whisper:tiny") }
            registrar("C2_STREAMING_TINY_ROTAS", tinyStreaming.toString())
            assertTrue("streaming Tiny não foi salvo", tinyStreaming >= 1)
            fecharDialogo()
            esperarTermicaNaoGrave("STREAMING")

            abrirSelecaoBenchmark(act)
            scrollSelectionAte("Whisper Base")
            marcarSomente("Local (Whisper Base)")
            await("só Base marcado no streaming", 30_000) {
                val bs = checkboxes()
                bs.any { it.text.orEmpty().contains("Whisper Base") && it.isChecked } &&
                    bs.all { it.isChecked == it.text.orEmpty().contains("Whisper Base") }
            }
            snap("benchmark-streaming-selecao-base")
            awaitObject("botão Testar", 30_000) { device.findObject(By.text("Testar")) }.click()
            talvezBaixarAmostra()
            val sumBase = aguardarTabela()
            registrar("C4_TABELA_STREAMING_BASE", sumBase)
            val s2 = store.loadStreamingEntries()
            registrar("C2_STREAMING_ENTRADAS_FINAIS", s2.joinToString(";") { "${it.routeId}@${it.savedAtMs}" })
            val tinyFinal = s2.count { it.routeId.contains("whisper:tiny") }
            val baseFinal = s2.count { it.routeId.contains("whisper:base") }
            registrar("C2_STREAMING_ENTRADAS_FINAIS_ROTAS", "tiny=$tinyFinal;base=$baseFinal")
            assertTrue("streaming Base não foi salvo", baseFinal >= 1)
            assertTrue("streaming Tiny preservado", tinyFinal >= 1)
            registrar("C3_STREAMING_TINY_PRESERVADO", "OK")
            fecharDialogo()
            val sumSaved = verUltimoTeste(act)
            registrar("C4_STREAMING_VER_ULTIMO_TESTE", sumSaved)
            fecharDialogo()

            // C6 — Streaming emulado cita o teste no aparelho e libera/bloqueia com o custo.
            LocalAsrSettings.setStreamId(WhisperLocalModel.TINY.streamId)
            LocalAsrSettings.setWhisperRoute(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP.id)
            val entries = store.loadStreamingEntries()
            val cost = WhisperBlockMeasurement.deviceCost(
                entries, WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, threads,
            )
            assertNotNull("sem custo de streaming para Tiny/whisper.cpp", cost)
            registrar("C6_CUSTO_FONTE", cost!!.source.orEmpty())
            registrar("C6_CUSTO_20S", cost.cost20sMaxS.toString())
            assertTrue("fonte deve citar teste no aparelho em: ${cost.source}", cost.source!!.contains("teste no aparelho em"))
            val settings = openSettings()
            try {
                await("linha Streaming emulado visível", 60_000) {
                    var vis = false
                    inst.runOnMainSync {
                        vis = settings.findViewById<View>(R.id.stt_whisper_emulated_row)?.isShown == true
                    }
                    vis
                }
                val enabled = settings.findViewById<CheckBox>(R.id.stt_whisper_emulated).isEnabled
                registrar("C6_EMULADO_HABILITADO", enabled.toString())
                inst.runOnMainSync { settings.findViewById<View>(R.id.stt_whisper_emulated_help).performClick() }
                // A linha "Streaming emulado" já existe atrás do diálogo; esperar
                // pelo TEXTO da ajuda evita casar o rótulo da tela antes de o
                // AlertDialog terminar de montar a mensagem.
                val dialogo = awaitObject("ajuda do Streaming emulado", 30_000) {
                    device.findObject(By.textContains("teste no aparelho em"))
                }
                val msgs = device.findObjects(By.clazz(TextView::class.java.name)).mapNotNull { it.text }
                    .filter { it.contains("teste no aparelho em") }
                registrar("C6_AJUDA_TEXTO", dialogo.text ?: msgs.joinToString(" | "))
                assertTrue("ajuda cita teste no aparelho em: $msgs", msgs.isNotEmpty())
                snap("streaming-emulado-com-data")
                dialogo
                fecharDialogo()
            } finally {
                finishActivity(settings)
            }
        } finally {
            act?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            SystemClock.sleep(300)
        }
    }

    @Test(timeout = 600_000)
    fun telaFechada() {
        val a = inst.startActivitySync(
            Intent(app, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE),
        )
        SystemClock.sleep(1500)
        runCatching { inst.runOnMainSync { a.finish() } }
        SystemClock.sleep(2500)
        registrar("PSS_BASELINE_MARCA", "telas-fechadas")
    }

    // ---------------------------------------------------- telas de apoio
    private fun awaitView(message: String, timeoutMs: Long, find: () -> UiObject2?): UiObject2 =
        awaitObject(message, timeoutMs, find)
}
