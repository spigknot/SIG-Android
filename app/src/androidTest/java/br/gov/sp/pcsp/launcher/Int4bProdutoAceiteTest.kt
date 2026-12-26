package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * INT-4B §4 — roteiro no **APK de produto** (sem sufixo `.asracceptance`) em
 * instalação limpa, com `WHISPER_PRODUCT_ENABLED = true`:
 *
 * 1. sem pacote Whisper, os seletores de Configurações não mostram Whisper e a
 *    tela de modelos oferece os quatro (Tiny, Base, Small, Large V3 Turbo);
 *    os cartões dos outros modelos continuam lá;
 * 2. instala o Tiny na rota CPU (whisper.cpp) pela tela de rotas;
 * 3. transcreve o WAV de 30 s da N1-A por um arquivo compartilhado (motor real
 *    Tiny/whisper.cpp, sem cenário simulado);
 * 4. remove a rota do Tiny pela tela de rotas;
 * 5. a página antiga do Whisper continua abrindo.
 *
 * O provedor nativo é o mesmo dos primeiros passos do app (`NativeDependencyManager.install`),
 * chamado aqui no preparo porque o teste roda sem o diálogo de primeira abertura.
 * Nenhum cenário de aceite é configurado neste APK. Requer `n1a30.wav` em
 * `{externalFilesDir}` (provisionado por adb).
 */
@RunWith(AndroidJUnit4::class)
class Int4bProdutoAceiteTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(inst)
    private val pkg: String get() = app.packageName
    private val outDir: File get() = File(app.getExternalFilesDir(null), "int4b-produto-capturas").apply { mkdirs() }
    private val log: File get() = File(app.getExternalFilesDir(null), "int4b-produto-resultados.txt")
    private val wav: File get() = File(app.getExternalFilesDir(null), "n1a30.wav")
    private var act: Activity? = null

    private val rotaCpu = "CPU (whisper.cpp)"

    @Before
    fun setUp() {
        assertTrue("rode no APK de produto (sem sufixo): $pkg", pkg == "br.gov.sp.pcsp.launcher")
        assertTrue("a trava precisa estar ligada", LocalAsrCatalog.WHISPER_PRODUCT_ENABLED)
        assertTrue("runtimeEnabled do produto", LocalAsrCatalog.runtimeEnabled(pkg))
        listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.POST_NOTIFICATIONS",
        ).forEach { p -> runCatching { inst.uiAutomation.executeShellCommand("pm grant $pkg $p").close() } }
        runCatching {
            inst.uiAutomation.executeShellCommand("appops set $pkg MANAGE_EXTERNAL_STORAGE allow").close()
        }
        runCatching { device.wakeUp() }
        runCatching { device.pressHome() }
        if (!NativeDependencyManager.isInstalled(app)) {
            val instalado = NativeDependencyManager.install(app) {}
            assertTrue(
                "componentes nativos não baixaram: ${instalado.exceptionOrNull()}",
                instalado.isSuccess,
            )
        }
        assertTrue("componentes nativos não ativaram", NativeDependencyManager.activateIfInstalled(app))
        assertTrue(
            "n1a30.wav ausente em ${wav.absolutePath} (provisionar por adb)",
            wav.isFile && wav.length() > 900_000L,
        )
        log.writeText(
            "PACOTE=$pkg\nWHISPER_PRODUCT_ENABLED=${LocalAsrCatalog.WHISPER_PRODUCT_ENABLED}\n" +
                "RUNTIME_ENABLED=${LocalAsrCatalog.runtimeEnabled(pkg)}\n",
            Charsets.UTF_8,
        )
    }

    @After
    fun tearDown() {
        runCatching { inst.runOnMainSync { act?.finish() } }
    }

    // ---------------------------------------------------------------- apoio

    private fun await(message: String, timeoutMs: Long = 60_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (runCatching { predicate() }.getOrDefault(false)) return
            SystemClock.sleep(150)
        }
        throw AssertionError("$message (tempo esgotado)")
    }

    private fun awaitObject(message: String, timeoutMs: Long, find: () -> UiObject2?): UiObject2 {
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

    private fun byRes(id: String): UiObject2? = device.findObject(By.res(pkg, id))

    private fun dismissNativePrompt(): Boolean {
        val no = device.findObject(By.text("AGORA NÃO")) ?: device.findObject(By.text("Agora não"))
        if (no != null) {
            runCatching { no.click() }
            SystemClock.sleep(250)
            return true
        }
        return false
    }

    private fun finishActivity(a: Activity) {
        runCatching { inst.runOnMainSync { a.finish() } }
        SystemClock.sleep(350)
    }

    private fun widgetText(a: Activity, id: Int): String {
        var value = ""
        inst.runOnMainSync {
            value = a.findViewById<TextView>(id)?.text?.toString().orEmpty()
        }
        return value
    }

    private fun assertSemRotaWhisperPronta(momento: String) {
        for (model in WhisperLocalModel.entries) {
            val facts = WhisperLocalRouteFacts.collect(app, model)
            val prontas = WhisperLocalRoutes.decideAll(model, facts)
                .filter { it.status == WhisperRouteStatus.PRONTA }
            assertTrue(
                "$momento: $model não deveria ter rota Whisper pronta: ${prontas.map { it.route.id }}",
                prontas.isEmpty(),
            )
        }
    }

    // ------------------------------------------------------------ modelos UI

    private fun openModels(): LocalAsrModelsActivity {
        val intent = Intent(app, LocalAsrModelsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(LocalAsrModelsActivity.EXTRA_CATEGORY, LocalAsrModelsActivity.CATEGORY_OFFLINE)
        val a = inst.startActivitySync(intent) as LocalAsrModelsActivity
        act = a
        await("cartões da tela de modelos", 60_000) {
            dismissNativePrompt()
            cardTitles(a).isNotEmpty()
        }
        return a
    }

    private fun cardTitles(a: LocalAsrModelsActivity): List<String> {
        var titles = emptyList<String>()
        inst.runOnMainSync {
            val container = a.findViewById<LinearLayout>(R.id.models_cards)
            titles = (0 until container.childCount).map {
                container.getChildAt(it).findViewById<TextView>(R.id.item_title)?.text?.toString().orEmpty()
            }
        }
        return titles
    }

    private fun scrollModelsToBottom(a: LocalAsrModelsActivity) {
        inst.runOnMainSync {
            var v: View? = a.findViewById(R.id.models_cards)
            while (v != null && v !is ScrollView) v = v.parent as? View
            (v as? ScrollView)?.fullScroll(View.FOCUS_DOWN)
        }
        SystemClock.sleep(400)
    }

    // -------------------------------------------------------- seletoras/UI

    private fun openSettings(): ModelSettingsActivity {
        val a = inst.startActivitySync(
            Intent(app, ModelSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ModelSettingsActivity
        act = a
        await("seletores de Configurações carregados", 60_000) {
            dismissNativePrompt()
            val white = spinnerLabels(a, R.id.stt_rest_selector)
            val red = spinnerLabels(a, R.id.stt_stream_selector)
            white.isNotEmpty() && red.isNotEmpty() &&
                white.none { it.contains("Carregando modelos locais") } &&
                red.none { it.contains("Carregando modelos locais") }
        }
        return a
    }

    private fun spinnerLabels(a: ModelSettingsActivity, id: Int): List<String> {
        var labels = emptyList<String>()
        inst.runOnMainSync {
            val adapter = a.findViewById<Spinner>(id)?.adapter ?: return@runOnMainSync
            labels = (0 until adapter.count).map { adapter.getItem(it)?.toString().orEmpty() }
        }
        return labels
    }

    // ------------------------------------------------------ detalhe/rotas

    private fun openDetail(): WhisperLocalModelActivity {
        val intent = Intent(app, WhisperLocalModelActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(WhisperLocalModelActivity.EXTRA_MODEL_ID, LocalAsrCatalog.WHISPER_TINY_ID)
        val a = inst.startActivitySync(intent) as WhisperLocalModelActivity
        act = a
        await("tela de rotas do Tiny", 60_000) {
            dismissNativePrompt()
            rotaVisivel(a)
        }
        return a
    }

    private fun rotaVisivel(a: WhisperLocalModelActivity): Boolean {
        var found = false
        inst.runOnMainSync { found = routeRowLive(a, rotaCpu) != null }
        return found
    }

    /** Deve rodar na thread principal. */
    private fun routeRowLive(a: WhisperLocalModelActivity, nome: String): View? {
        val container = a.findViewById<LinearLayout>(R.id.whisper_routes) ?: return null
        for (i in 0 until container.childCount) {
            val row = container.getChildAt(i)
            if (row.findViewById<TextView>(R.id.route_name)?.text?.toString() == nome) return row
        }
        return null
    }

    private fun routeState(a: WhisperLocalModelActivity, nome: String): String {
        var state = ""
        inst.runOnMainSync {
            state = routeRowLive(a, nome)
                ?.findViewById<TextView>(R.id.route_state)?.text?.toString().orEmpty()
        }
        return state
    }

    private fun buttonTexts(v: View): List<String> {
        val out = mutableListOf<String>()
        fun visit(x: View) {
            if (x is Button) out += x.text?.toString().orEmpty()
            if (x is ViewGroup) for (i in 0 until x.childCount) visit(x.getChildAt(i))
        }
        visit(v)
        return out
    }

    private fun clickRouteAction(a: WhisperLocalModelActivity, nome: String, action: String) {
        await("ação '$action' na rota $nome", 60_000) {
            var ready = false
            inst.runOnMainSync {
                val row = routeRowLive(a, nome) ?: return@runOnMainSync
                val b = findButton(row, action)
                ready = b != null && b.isShown && b.isEnabled
            }
            ready
        }
        var clicked = false
        inst.runOnMainSync {
            val row = routeRowLive(a, nome) ?: return@runOnMainSync
            val b = findButton(row, action)
            if (b != null && b.isShown && b.isEnabled) {
                b.performClick()
                clicked = true
            }
        }
        assertTrue("não cliquei '$action' da rota $nome", clicked)
        SystemClock.sleep(300)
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

    private fun clickDialogPositive(text: String) {
        val button = awaitObject("botão '$text' do diálogo", 30_000) {
            device.findObjects(By.res("android:id/button1"))
                .firstOrNull { it.text?.equals(text, ignoreCase = true) == true }
                ?: device.findObjects(By.res("android", "button1"))
                    .firstOrNull { it.text?.equals(text, ignoreCase = true) == true }
        }
        button.click()
        SystemClock.sleep(400)
    }

    // ------------------------------------------------------------- arquivo

    private fun transcreverArquivo() {
        val original = LocalAsrSettings.readStateRaw()
        val originalSerial = LocalAsrSettings.batchSerial()
        var activity: Activity? = null
        try {
            LocalAsrSettings.setBatchIds(listOf(LocalAsrCatalog.WHISPER_TINY_ID))
            LocalAsrSettings.setBatchSerial(true)
            val uri = FileProvider.getUriForFile(app, "$pkg.fileprovider", wav)
            val intent = Intent(app, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_TRANSCRIPTION)
                .setAction(Intent.ACTION_SEND)
                .setType("audio/wav")
                .putExtra(Intent.EXTRA_STREAM, uri)
            val started = System.nanoTime()
            activity = inst.startActivitySync(intent)
            act = activity
            awaitObject("arquivo selecionado pelo envio", 30_000) {
                byRes("selected_file")?.takeIf { it.text == "1 arquivo selecionado" }
            }
            snap("07-arquivo-selecionado")
            awaitObject("botão transcrever habilitado", 30_000) {
                byRes("button_transcribe")?.takeIf { it.isEnabled }
            }.click()
            snap("08-arquivo-transcrevendo")
            await("transcrição do arquivo concluída", 900_000) {
                val acoes = byRes("output_actions")
                val status = byRes("status")?.text.orEmpty()
                (acoes != null && !acoes.visibleBounds.isEmpty) || status.contains("Concluído")
            }
            await("texto final preenchido", 30_000) {
                byRes("live_transcript_text")?.text?.isNotBlank() == true
            }
            val texto = byRes("live_transcript_text")!!.text.toString()
            val ms = (System.nanoTime() - started) / 1_000_000L
            snap("09-arquivo-resultado")
            registrar("ARQUIVO_TEXTO", texto.replace('\n', ' '))
            registrar("ARQUIVO_MS", ms.toString())
            assertTrue("texto do arquivo parece eco do nome", texto.trim() != wav.name)
            assertTrue("texto do arquivo curto demais: ${texto.take(100)}", texto.trim().length > 80)
        } finally {
            runCatching { inst.runOnMainSync { activity?.finish() } }
            SystemClock.sleep(300)
            LocalAsrSettings.setBatchIds(original.batchIds)
            LocalAsrSettings.setBatchSerial(originalSerial)
        }
    }

    // -------------------------------------------------------------- roteiro

    @Test(timeout = 2_400_000)
    fun roteiroProdutoLimpo() {
        // 1) Instalação limpa: nenhuma rota Whisper pronta.
        assertSemRotaWhisperPronta("instalação limpa")
        registrar("LIMPO_SEM_ROTA_WHISPER", "OK")

        // 2) Tela de modelos oferece os quatro Whisper e mantém os demais.
        val models = openModels()
        val titulosEsperados = listOf(
            "Local (Whisper Tiny)", "Local (Whisper Base)",
            "Local (Whisper Small)", "Local (Whisper Large V3 Turbo)",
        )
        await("os quatro cartões Whisper na tela de modelos", 90_000) {
            val titles = cardTitles(models)
            titulosEsperados.all { it in titles }
        }
        val titles = cardTitles(models)
        assertTrue("outros modelos continuam na tela: $titles", titles.any { !it.contains("Whisper") })
        registrar("MODELOS_TITULOS", titles.joinToString(" | "))
        snap("01-modelos-topo")
        scrollModelsToBottom(models)
        snap("02-modelos-whisper")
        finishActivity(models)

        // 3) Seletores de Configurações não mostram Whisper (instalação limpa).
        val settings = openSettings()
        val white = spinnerLabels(settings, R.id.stt_rest_selector)
        val red = spinnerLabels(settings, R.id.stt_stream_selector)
        val labels = white + red
        registrar("SELETORES_LIMPO_BRANCO", white.joinToString(" | "))
        registrar("SELETORES_LIMPO_VERMELHO", red.joinToString(" | "))
        assertTrue("seletores precisam ter opções", labels.isNotEmpty())
        assertFalse("Whisper não pode aparecer no seletor branco: $white", white.any { it.contains("Whisper", true) })
        assertFalse("Whisper não pode aparecer no seletor vermelho: $red", red.any { it.contains("Whisper", true) })
        assertFalse("Whisper não pode aparecer nos dois seletores: $labels", labels.any { it.contains("Whisper", true) })
        var emulatedVisivel = true
        inst.runOnMainSync {
            emulatedVisivel = settings.findViewById<View>(R.id.stt_whisper_emulated_row)?.isShown == true
        }
        assertFalse("linha 'Streaming emulado' não pode aparecer sem Whisper no vermelho", emulatedVisivel)
        snap("03-configuracoes-sem-whisper")
        finishActivity(settings)

        // 4) Instala o Tiny na rota CPU (whisper.cpp) pela tela de rotas.
        val detail = openDetail()
        assertEquals("rota não deve estar pronta antes de instalar", "Não instalada", routeState(detail, rotaCpu))
        registrar("ROTAS_ANTES", buttonTexts(detail.findViewById(R.id.whisper_routes)).joinToString(" | "))
        clickRouteAction(detail, rotaCpu, "Instalar")
        snap("04-instalar-plano")
        clickDialogPositive("Instalar")
        snap("05-instalando-tiny-cpu")
        await("Tiny CPU (whisper.cpp) pronta", 1_200_000) {
            routeState(detail, rotaCpu) == "Pronta"
        }
        snap("06-tiny-cpu-pronta")
        val facts = WhisperLocalRouteFacts.collect(app, WhisperLocalModel.TINY)
        assertEquals(
            "decisão da rota whisper.cpp após instalar",
            WhisperRouteStatus.PRONTA,
            WhisperLocalRoutes.decide(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, facts).status,
        )
        registrar("TINY_CPU_WHISPER_CPP", "Pronta")
        finishActivity(detail)

        // 5) Transcrição real por arquivo com o Tiny/whisper.cpp.
        LocalAsrSettings.selectWhisperRoute(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP.id)
        transcreverArquivo()

        // 6) Remove a rota pela tela de rotas.
        val detail2 = openDetail()
        await("rota pronta para remover", 60_000) { routeState(detail2, rotaCpu) == "Pronta" }
        clickRouteAction(detail2, rotaCpu, "Remover")
        snap("10-remover-plano")
        clickDialogPositive("Remover")
        snap("11-removendo-tiny")
        await("rota whisper.cpp removida", 120_000) { routeState(detail2, rotaCpu) != "Pronta" }
        snap("12-apos-remover-tiny")
        val facts2 = WhisperLocalRouteFacts.collect(app, WhisperLocalModel.TINY)
        assertNotEquals(
            "rota não pode continuar pronta após remover",
            WhisperRouteStatus.PRONTA,
            WhisperLocalRoutes.decide(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, facts2).status,
        )
        registrar("TINY_APOS_REMOVER", "removida")
        finishActivity(detail2)

        // 7) Sem rota instalada, os seletores voltam a não mostrar Whisper.
        val settings2 = openSettings()
        val labels2 = spinnerLabels(settings2, R.id.stt_rest_selector) +
            spinnerLabels(settings2, R.id.stt_stream_selector)
        assertFalse("Whisper apareceu no seletor após remover: $labels2", labels2.any { it.contains("Whisper", true) })
        registrar("SELETORES_APOS_REMOVER", labels2.joinToString(" | "))
        finishActivity(settings2)

        // 8) INT-5 §5 — a página antiga do Whisper foi aposentada: a classe não
        // existe no APK de produto e abrir a activity falha por não existir.
        val classeAntiga = runCatching {
            Class.forName("br.gov.sp.pcsp.launcher.WhisperActivity")
        }.getOrNull()
        assertNull("WhisperActivity não pode existir no APK de produto", classeAntiga)
        val abrirAntiga = runCatching {
            inst.startActivitySync(
                Intent()
                    .setClassName(app.packageName, "br.gov.sp.pcsp.launcher.WhisperActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        assertTrue("abrir a página aposentada tem de falhar: $abrirAntiga", abrirAntiga.isFailure)
        registrar("PAGINA_ANTIGA", "ausente")

        registrar("ROTEIRO", "OK")
        registrar("FIM_MS", System.currentTimeMillis().toString())
    }
}
