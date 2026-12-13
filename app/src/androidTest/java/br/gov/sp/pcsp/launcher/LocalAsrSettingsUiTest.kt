package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Spinner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Aceite R02-08 (Configurações STT: canais independentes).
 *
 * Exercita a tela REAL de [ModelSettingsActivity]: troca o seletor do branco
 * (REST/offline) e do vermelho (streaming) pelos spinners, prova que as
 * escolhas são independentes e sobrevivem a fechar/reabrir a Activity.
 * O Parakeet aparece como IDs separados CPU/NPU (título com `- CPU`/`- NPU`)
 * e não há mais UI de hardware/threads nesta tela. Abre as telas de modelos
 * pelos botões "+ Adicionar" e prova que o streaming Nemotron não ganha
 * campo de threads.
 *
 * Nada é pulado: sem modelo offline instalado ou sem Nemotron instalado, o
 * teste FALHA nomeando o provisionamento (Configurações → Modelos locais).
 * Todas as preferências alteradas são restauradas no `finally`.
 *
 * Sobrevivência é provada por reabertura da Activity (nova instância lê as
 * SharedPreferences); morte de processo/rotação física não são simuladas.
 */
@RunWith(AndroidJUnit4::class)
class LocalAsrSettingsUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context get() = instrumentation.targetContext
    private val pkg: String get() = context.packageName

    private data class OfflineChoice(val routeId: String, val labelPart: String, val backend: String?)

    private class Originals(
        val state: LocalAsrSettings.State,
        val qualcommThreads: Int,
        val cpuThreads: Int,
        val npuThreads: Int,
        val tagarelaThreads: Int,
        val backend: String
    ) {
        fun restore() {
            LocalAsrSettings.setRestId(state.restId)
            LocalAsrSettings.setStreamId(state.streamId)
            LocalAsrSettings.setBatchIds(state.batchIds)
            LocalAsrSettings.setQualcommThreads(qualcommThreads)
            LocalAsrSettings.setQualcommThreadsFor("cpu", cpuThreads)
            LocalAsrSettings.setQualcommThreadsFor("npu", npuThreads)
            LocalAsrSettings.setTagarelaThreads(tagarelaThreads)
            LocalAsrSettings.setQualcommBackend(backend)
        }
    }

    @Test
    fun channelsAreIndependent_andPersistAcrossReopen() {
        val choice = requireInstalledOffline()
        val originals = captureOriginals()
        var activity: Activity? = null
        try {
            choice.backend?.let { LocalAsrSettings.setQualcommBackend(it) }
            val streamBefore = originals.state.streamId
            val batchBefore = originals.state.batchIds

            activity = openSettings()
            awaitInventoryReady(activity)

            // Branco := offline instalado (via spinner real). Vermelho e lote intactos.
            selectSpinnerItem("stt_rest_selector", choice.labelPart)
            await("restId persistido pelo listener do spinner") {
                LocalAsrSettings.readStateRaw().restId == choice.routeId
            }
            assertEquals(
                "mudar o branco não pode tocar o vermelho",
                streamBefore, LocalAsrSettings.readStateRaw().streamId
            )
            assertEquals(
                "mudar o branco não pode tocar o lote",
                batchBefore, LocalAsrSettings.readStateRaw().batchIds
            )

            // Vermelho := servidor (via spinner real). Branco intacto.
            selectSpinnerItem("stt_stream_selector", "servidor")
            await("streamId persistido pelo listener do spinner") {
                LocalAsrSettings.readStateRaw().streamId == TranscriptionModelStore.SERVER_NAME
            }
            assertEquals(
                "mudar o vermelho não pode tocar o branco",
                choice.routeId, LocalAsrSettings.readStateRaw().restId
            )
            assertEquals(
                "mudar o vermelho não pode tocar o lote",
                batchBefore, LocalAsrSettings.readStateRaw().batchIds
            )

            // Reabertura: nova Activity lê as mesmas escolhas da persistência.
            finishQuietly(activity)
            activity = openSettings()
            awaitInventoryReady(activity)
            await("restId restaurado na reabertura") {
                spinnerSelectedText(activity, "stt_rest_selector")?.contains(choice.labelPart) == true
            }
            assertEquals(choice.routeId, LocalAsrSettings.readStateRaw().restId)
            assertEquals(TranscriptionModelStore.SERVER_NAME, LocalAsrSettings.readStateRaw().streamId)
            assertEquals(batchBefore, LocalAsrSettings.readStateRaw().batchIds)
        } finally {
            activity?.let { finishQuietly(it) }
            originals.restore()
        }
    }

    @Test
    fun addButtonsOpenLocalModelsScreens() {
        val originals = captureOriginals()
        var activity: Activity? = null
        try {
            activity = openSettings()
            awaitInventoryReady(activity)

            awaitObject("adicionar offline") { byRes("stt_add_offline") }.click()
            await("tela Modelos locais offline aberta") {
                windowTexts().contains("Modelos locais") && windowTexts().contains("offline")
            }
            device.pressBack()
            await("volta às Configurações após offline") { byRes("stt_rest_selector") != null }

            awaitObject("adicionar streaming") { byRes("stt_add_stream") }.click()
            await("tela Modelos locais streaming aberta") {
                windowTexts().contains("Modelos locais") && windowTexts().contains("streaming")
            }
            device.pressBack()
            await("volta às Configurações após streaming") { byRes("stt_rest_selector") != null }
        } finally {
            activity?.let { finishQuietly(it) }
            originals.restore()
        }
    }

    @Test
    fun nemotronStream_hasNoThreadsFieldAnywhere() {
        val nemotron = requireInstalledOnline()
        val choice = requireInstalledOffline()
        val originals = captureOriginals()
        var activity: Activity? = null
        try {
            choice.backend?.let { LocalAsrSettings.setQualcommBackend(it) }
            activity = openSettings()
            awaitInventoryReady(activity)

            // Branco = servidor.
            selectSpinnerItem("stt_rest_selector", "servidor")
            await("restId = servidor") {
                LocalAsrSettings.readStateRaw().restId == TranscriptionModelStore.SERVER_NAME
            }

            // Vermelho = Nemotron local: nenhum campo de threads existe na tela.
            selectSpinnerItem("stt_stream_selector", nemotron.second)
            await("streamId = Nemotron") { LocalAsrSettings.readStateRaw().streamId == nemotron.first }
            assertNull(
                "Configurações não pode ter campo de threads",
                byRes("stt_threads_input")
            )
            assertTrue(
                "nenhum campo de threads no layout inteiro",
                device.findObjects(By.res(pkg, "stt_threads_input")).isEmpty()
            )

            // Branco volta a offline local (Parakeet separado ou TAGARELA).
            selectSpinnerItem("stt_rest_selector", choice.labelPart)
            await("restId = offline local") { LocalAsrSettings.readStateRaw().restId == choice.routeId }
            assertEquals(
                "trocar branco e vermelho não pode tocar o lote",
                originals.state.batchIds, LocalAsrSettings.readStateRaw().batchIds
            )
        } finally {
            activity?.let { finishQuietly(it) }
            originals.restore()
        }
    }

    // ---------- pré-requisitos duros (nunca Assume) ----------

    private fun requireInstalledOffline(): OfflineChoice {
        val manifest = LocalAsrHost.manifest(context)
        val installer = LocalAsrHost.installer(context)
        if (installer.packageInstalled("tagarela", manifest)) {
            return OfflineChoice(LocalAsrCatalog.TAGARELA_ID, "TAGARELA", null)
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

    /** Primeiro Nemotron instalado: par (routeId, trecho do rótulo no spinner). */
    private fun requireInstalledOnline(): Pair<String, String> {
        val manifest = LocalAsrHost.manifest(context)
        val installer = LocalAsrHost.installer(context)
        val candidates = listOf(
            "nemotron-320ms" to (LocalAsrCatalog.N320_ID to "Nemotron 320"),
            "nemotron-560ms" to (LocalAsrCatalog.N560_ID to "Nemotron 560"),
            "nemotron-1120ms" to (LocalAsrCatalog.N1120_ID to "Nemotron 1120")
        )
        return candidates.firstOrNull { installer.packageInstalled(it.first, manifest) }?.second
            ?: throw AssertionError(
                "Nenhum Nemotron local instalado (nemotron-320ms/560ms/1120ms). " +
                    "Provisionar em Configurações → Modelos locais (streaming) antes do aceite §9."
            )
    }

    private fun captureOriginals(): Originals = Originals(
        state = LocalAsrSettings.readStateRaw(),
        qualcommThreads = LocalAsrSettings.qualcommThreads(),
        cpuThreads = LocalAsrSettings.qualcommThreadsFor("cpu"),
        npuThreads = LocalAsrSettings.qualcommThreadsFor("npu"),
        tagarelaThreads = LocalAsrSettings.tagarelaThreads(),
        backend = LocalAsrSettings.qualcommBackend()
    )

    // ---------- tela real: abertura e interações ----------

    private fun openSettings(): Activity {
        val activity = instrumentation.startActivitySync(
            Intent(context, ModelSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        device.waitForWindowUpdate(pkg, 5_000)
        return activity
    }

    private fun finishQuietly(activity: Activity) {
        runCatching { instrumentation.runOnMainSync { activity.finish() } }
        runCatching { instrumentation.waitForIdleSync() }
    }

    private fun awaitInventoryReady(activity: Activity) {
        await("seletores com inventário local carregado") {
            val rest = spinnerSelectedText(activity, "stt_rest_selector")
            val stream = spinnerSelectedText(activity, "stt_stream_selector")
            !rest.isNullOrBlank() && !stream.isNullOrBlank() &&
                !rest.contains("Carregando") && !stream.contains("Carregando")
        }
    }

    private fun selectSpinnerItem(resId: String, labelPart: String) {
        awaitObject("spinner $resId") { byRes(resId) }.click()
        val item = awaitObject("item '$labelPart' no dropdown de $resId") { byTextContains(labelPart) }
        item.click()
        await("dropdown fechado após escolher '$labelPart'") { byTextContains(labelPart) == null ||
            device.currentPackageName == pkg && byRes(resId) != null }
    }

    private fun spinnerSelectedText(activity: Activity, resId: String): String? {
        var text: String? = null
        runCatching {
            instrumentation.runOnMainSync {
                val spinner = activity.findViewById<Spinner>(context.resources.getIdentifier(resId, "id", pkg))
                text = spinner.selectedItem?.toString()
            }
        }
        return text
    }

    // ---------- UiAutomator helpers ----------

    private fun byRes(resId: String): UiObject2? = device.findObject(By.res(pkg, resId))

    private fun byTextContains(part: String): UiObject2? = device.findObject(By.textContains(part))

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
