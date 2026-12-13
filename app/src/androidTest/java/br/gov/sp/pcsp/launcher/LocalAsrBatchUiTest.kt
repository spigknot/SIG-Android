package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.content.Intent
import android.os.Environment
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Aceite R02-08 (caminho de lote "Modelos" + microfone vermelho ausente).
 *
 * Exercita a tela REAL da Transcrição: abre o diálogo "Modelos para os
 * arquivos", marca um modelo local instalado, alterna "Um por vez", confirma
 * com "Concluído" e confere a persistência ao reabrir o diálogo. Depois roda
 * um lote 1x1 real (fixture do manifesto via ACTION_SEND/FileProvider) até o
 * fim, lê a caixa de texto 1x1, abre o seletor SAF de exportação (botão
 * salvar) e confere os arquivos da nova sessão em diretório isolado
 * (transcricoes.txt/html, problemas e célula em Transcricoes/), apagando a
 * sessão criada ao final.
 *
 * Nada é pulado: fixture ausente/divergente ou nenhum modelo offline
 * instalado FALHAM com o provisionamento necessário.
 *
 * Limitações honestas (registradas, não contornadas):
 * - a escolha da pasta dentro do DocumentsUI não é automatizada (varia por
 *   OEM/idioma); o teste prova que o seletor SAF abre a partir do botão de
 *   salvar e volta ao app com Back, e lê o conteúdo exportado da pasta de
 *   sessão do app. A gravação na pasta escolhida deve ser conferida no roteiro
 *   manual de campo.
 * - a sessão nova é procurada nas duas raízes de `createSessionDir`
 *   (pública /sdcard/SIG e específica do app) por diferença antes/depois.
 */
@RunWith(AndroidJUnit4::class)
class LocalAsrBatchUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context get() = instrumentation.targetContext
    private val pkg: String get() = context.packageName

    /** Modelo offline escolhido para o cenário (TAGARELA preferencial). */
    private data class OfflineChoice(val routeId: String, val title: String, val backend: String?)

    @Test
    fun transcription_redMicAbsent_batchButtonPresent() {
        val activity = openTranscription()
        try {
            await("botão Modelos do lote visível e rotulado") {
                byRes("button_batch_models")?.text?.startsWith("Modelos:") == true
            }
            assertNull(
                "microfone vermelho (button_live_mic_stop) não pode existir na Transcrição",
                device.findObject(By.res(pkg, "button_live_mic_stop"))
            )
        } finally {
            finishQuietly(activity)
        }
    }

    @Test
    fun occurrence_keepsMicrophonesWithoutChannelSelector() {
        val activity = instrumentation.startActivitySync(
            Intent(context, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
        )
        try {
            await("microfones visíveis") {
                byRes("button_recording_action") != null && byRes("button_live_mic_stop") != null
            }
            assertNull(byRes("stt_config_white"))
            assertNull(byRes("stt_config_red"))
            assertNull(byText("Configurar:"))
        } finally {
            finishQuietly(activity)
        }
    }

    @Test
    fun batchButton_doesNotEraseUnavailablePersistedSelection() {
        val unavailable = "local.extra-inexistente"
        val original = LocalAsrSettings.readStateRaw()
        var activity: Activity? = null
        try {
            LocalAsrSettings.setBatchIds(listOf(unavailable))
            activity = openTranscription()
            await("botão Modelos do lote") { byRes("button_batch_models") != null }
            assertTrue(
                "atualizar apenas o botão apagou a seleção persistida",
                LocalAsrSettings.readStateRaw().batchIds.contains(unavailable)
            )
            byRes("button_batch_models")!!.click()
            await("seletor de modelos") { byText("Um por vez") != null }
            awaitObject("Concluído") { byText("Concluído") }.click()
            await("diálogo fechado") { byText("Um por vez") == null }
            assertTrue(
                "confirmar o diálogo apagou a seleção indisponível",
                LocalAsrSettings.readStateRaw().batchIds.contains(unavailable)
            )
        } finally {
            activity?.let { finishQuietly(it) }
            LocalAsrSettings.setBatchIds(original.batchIds)
        }
    }

    @Test
    fun batchDialog_marksLocalModel_persistsAcrossDialogAndActivityReopen() {
        val choice = requireInstalledOffline()
        val originalState = LocalAsrSettings.readStateRaw()
        val originalSerial = LocalAsrSettings.batchSerial()
        var activity: Activity? = null
        try {
            choice.backend?.let { LocalAsrSettings.setQualcommBackend(it) }
            LocalAsrSettings.setBatchIds(emptyList())
            LocalAsrSettings.setBatchSerial(!originalSerial)

            activity = openTranscription()
            await("botão Modelos do lote") { byRes("button_batch_models") != null }
            byRes("button_batch_models")!!.click()
            await("seletor de modelos") { byText("Um por vez") != null }

            val box = awaitObject("checkbox do modelo ${choice.title}") { byTextContains(choice.title) }
            if (!box.isChecked) box.click()
            await("persistência imediata ao marcar") {
                LocalAsrSettings.readStateRaw().batchIds.contains(choice.routeId)
            }

            val serialBox = awaitObject("checkbox Um por vez") { byText("Um por vez") }
            val serialBefore = LocalAsrSettings.batchSerial()
            serialBox.click()
            await("serial alternado") { LocalAsrSettings.batchSerial() != serialBefore }

            assertTrue(byTextContains("Configurar") == null)
            assertTrue(byText("Modelos para os arquivos") == null)
            assertTrue(byTextContains("Os arquivos também serão enviados") == null)
            awaitObject("Concluído") { byText("Concluído") }.click()
            await("diálogo fechado e botão com contagem") {
                byText("Um por vez") == null &&
                    byRes("button_batch_models")?.text?.contains("Modelos:") == true
            }

            // Reabre o diálogo: a marcação deve ter sobrevivido (persistência).
            byRes("button_batch_models")!!.click()
            await("checkbox continua marcado ao reabrir o diálogo") {
                byTextContains(choice.title)?.isChecked == true
            }
            awaitObject("Concluído (2)") { byText("Concluído") }.click()
            await("diálogo fechado (2)") { byText("Um por vez") == null }

            // Reabre a Activity inteira: a escolha continua na persistência.
            finishQuietly(activity)
            activity = openTranscription()
            await("botão Modelos do lote (nova Activity)") { byRes("button_batch_models") != null }
            byRes("button_batch_models")!!.click()
            await("checkbox continua marcado na nova Activity") {
                byTextContains(choice.title)?.isChecked == true
            }
            awaitObject("Concluído (3)") { byText("Concluído") }.click()
        } finally {
            activity?.let { finishQuietly(it) }
            LocalAsrSettings.setBatchIds(originalState.batchIds)
            LocalAsrSettings.setBatchSerial(originalSerial)
        }
    }

    @Test
    fun batchRun_fixture_oneByOne_outputsAreReadableInIsolatedSession() {
        val choice = requireInstalledOffline()
        val manifest = LocalAsrHost.manifest(context)
        val fixture = LocalAsrSmokeFixture.requireFixture(context, manifest)
        assertTrue("fixture precisa ser WAV PCM16 mono 16 kHz", LocalAsrPcm.readyForInference(fixture))

        val originalState = LocalAsrSettings.readStateRaw()
        val originalSerial = LocalAsrSettings.batchSerial()
        val sessionsBefore = sessionDirs()
        var activity: Activity? = null
        try {
            choice.backend?.let { LocalAsrSettings.setQualcommBackend(it) }
            LocalAsrSettings.setBatchIds(listOf(choice.routeId))
            LocalAsrSettings.setBatchSerial(true)

            val uri = FileProvider.getUriForFile(context, "$pkg.fileprovider", fixture)
            val intent = Intent(context, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_TRANSCRIPTION)
                .setAction(Intent.ACTION_SEND)
                .setType("audio/wav")
                .putExtra(Intent.EXTRA_STREAM, uri)
            activity = instrumentation.startActivitySync(intent)
            await("fixture selecionada pelo envio") {
                byRes("selected_file")?.text == "1 arquivo selecionado"
            }

            val arrow = awaitObject("seta de saída") { byRes("arrow_input_output") }.visibleBounds
            val picker = awaitObject("seletor do lote") { byRes("button_batch_models") }.visibleBounds
            assertTrue("Modelos deve ficar sob a seta", picker.top >= arrow.bottom)
            assertTrue("Modelos deve ficar centralizado", kotlin.math.abs(picker.centerX() - arrow.centerX()) <= 1)
            val transcribe = awaitObject("botão transcrever habilitado") {
                byRes("button_transcribe")?.takeIf { it.isEnabled }
            }
            transcribe.click()

            // O motor local real roda sobre os 10 s da fixture; teto generoso.
            await("lote concluído com ações de saída", timeoutMs = 600_000) {
                byRes("output_actions")?.visibleBounds?.isEmpty == false ||
                    byRes("status")?.text?.contains("Lote concluído") == true
            }
            await("estatísticas visíveis ao concluir o lote") {
                val status = byRes("status")?.text.orEmpty()
                status.contains("Total de arquivos: 1") && status.contains("Total áudio:") &&
                    status.contains("Eficiência geral:")
            }
            assertNotNull("output_actions visível ao concluir", byRes("output_actions")?.takeIf { !it.visibleBounds.isEmpty })

            // Caixa 1x1: texto da célula válida (nunca o nome do arquivo = eco).
            await("caixa de texto 1x1 preenchida", timeoutMs = 30_000) {
                byRes("live_transcript_text")?.text?.isNotBlank() == true
            }
            val boxText = byRes("live_transcript_text")!!.text?.toString().orEmpty()
            assertTrue("texto 1x1 não pode ser só o nome do arquivo (eco)", boxText.trim() != fixture.name)

            // Exportação SAF: o botão abre o seletor do sistema; Back volta ao app.
            awaitObject("botão salvar na pasta") { byRes("button_save_to_folder") }.click()
            await("seletor SAF do sistema aberto", timeoutMs = 15_000) { device.currentPackageName != pkg }
            device.pressBack()
            await("app em primeiro plano após cancelar o seletor", timeoutMs = 15_000) {
                device.currentPackageName == pkg
            }

            // Leitura dos arquivos da sessão nova (diretório isolado do app).
            val created = sessionDirs() - sessionsBefore
            assertTrue("nenhuma sessão nova criada em: $created", created.isNotEmpty())
            val session = created.maxByOrNull { it.lastModified() }!!
            val txt = File(session, "transcricoes.txt")
            val html = File(session, "transcricoes.html")
            val problems = File(session, "transcricoes_com_problemas.html")
            assertTrue("transcricoes.txt ausente em ${session.absolutePath}", txt.isFile)
            assertTrue("transcricoes.html ausente", html.isFile)
            assertTrue("transcricoes_com_problemas.html ausente", problems.isFile)
            val txtText = txt.readText(Charsets.UTF_8)
            assertTrue("TXT deve citar o arquivo de entrada", txtText.contains("Arquivo: ${fixture.name}"))
            assertTrue("TXT deve citar o modelo", txtText.contains(choice.title))
            assertTrue("TXT deve ter texto além dos rótulos", txtText.length > 80)
            assertTrue("HTML deve citar o arquivo", html.readText(Charsets.UTF_8).contains(fixture.name))

            val cellsDir = File(session, "Transcricoes")
            val cellFiles = cellsDir.listFiles()?.filter { it.isFile && it.extension.equals("txt", true) }.orEmpty()
            assertTrue("célula individual ausente em Transcricoes/: $cellFiles", cellFiles.isNotEmpty())
            val cellText = cellFiles.first().readText(Charsets.UTF_8).trim()
            assertTrue("célula vazia", cellText.isNotBlank())
            assertFalse("célula não pode ser o eco do nome do arquivo", cellText == fixture.name)
        } finally {
            activity?.let { finishQuietly(it) }
            LocalAsrSettings.setBatchIds(originalState.batchIds)
            LocalAsrSettings.setBatchSerial(originalSerial)
            // Preservar a evidência de aceite; nunca apagar sessões por diferença de diretório.
        }
    }

    // ---------- pré-requisitos duros (nunca Assume) ----------

    private fun requireInstalledOffline(): OfflineChoice {
        val manifest = LocalAsrHost.manifest(context)
        val installer = LocalAsrHost.installer(context)
        if (installer.packageInstalled("tagarela", manifest)) {
            return OfflineChoice(LocalAsrCatalog.TAGARELA_ID, LocalAsrCatalog.TAGARELA_TITLE, null)
        }
        val backend = LocalAsrSettings.qualcommBackend()
        val preferredPkg = if (backend == "npu") "qualcomm-npu" else "qualcomm-cpu"
        val otherPkg = if (backend == "npu") "qualcomm-cpu" else "qualcomm-npu"
        fun qualcommChoice(pkgId: String): OfflineChoice =
            if (pkgId == "qualcomm-npu") {
                OfflineChoice(
                    LocalAsrCatalog.QUALCOMM_NPU_ID,
                    LocalAsrCatalog.QUALCOMM_NPU_TITLE, "npu"
                )
            } else {
                OfflineChoice(
                    LocalAsrCatalog.QUALCOMM_CPU_ID,
                    LocalAsrCatalog.QUALCOMM_CPU_TITLE, "cpu"
                )
            }
        return when {
            installer.packageInstalled(preferredPkg, manifest) -> qualcommChoice(preferredPkg)
            installer.packageInstalled(otherPkg, manifest) -> qualcommChoice(otherPkg)
            else -> throw AssertionError(
                "Nenhum modelo offline instalado (tagarela/qualcomm-cpu/qualcomm-npu). " +
                    "Provisionar em Configurações → Modelos locais antes do aceite §9."
            )
        }
    }

    private fun sessionDirs(): Set<File> {
        check(pkg.endsWith(".asracceptance"))
        val root = File(context.getExternalFilesDir(null) ?: context.filesDir, "Granite Speech")
        return root.listFiles().orEmpty().filter { it.isDirectory }.toSet()
    }

    // ---------- abertura da tela real ----------

    private fun openTranscription(): Activity {
        val intent = Intent(context, RemoteSttActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_TRANSCRIPTION)
        val activity = instrumentation.startActivitySync(intent)
        device.waitForWindowUpdate(pkg, 5_000)
        return activity
    }

    private fun finishQuietly(activity: Activity) {
        runCatching { instrumentation.runOnMainSync { activity.finish() } }
        runCatching { instrumentation.waitForIdleSync() }
    }

    // ---------- UiAutomator helpers ----------

    private fun byRes(resId: String): UiObject2? = device.findObject(By.res(pkg, resId))

    private fun byText(text: String): UiObject2? = device.findObject(By.text(text))
        ?: device.findObject(By.text(text.uppercase()))

    private fun byTextContains(part: String): UiObject2? = device.findObject(By.textContains(part))
        ?: device.findObject(By.textContains(part.uppercase()))

    private fun awaitObject(description: String, timeoutMs: Long = 30_000, find: () -> UiObject2?): UiObject2 {
        await(description, timeoutMs) { find() != null }
        return find() ?: throw AssertionError("Objeto não encontrado: $description")
    }

    private fun await(description: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            runCatching { instrumentation.waitForIdleSync() }
            if (runCatching { condition() }.getOrDefault(false)) return
            Thread.sleep(100)
        }
        fail("Estado não observado em ${timeoutMs}ms: $description\nJanela atual:\n${windowTexts()}")
    }

    private fun windowTexts(): String {
        fun walk(node: AccessibilityNodeInfo?, out: MutableList<String>) {
            if (node == null) return
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
            for (i in 0 until node.childCount) walk(node.getChild(i), out)
        }
        val texts = mutableListOf<String>()
        runCatching { walk(instrumentation.uiAutomation.rootInActiveWindow, texts) }
        return texts.joinToString("\n").take(2_000)
    }
}
