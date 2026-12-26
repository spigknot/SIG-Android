package br.gov.sp.pcsp.launcher

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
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
 * INT-4B §5.2/§5.3 — prova no emulador do benchmark com motor REAL:
 * Tiny em CPU (whisper.cpp e ORT CPU), offline e streaming, marcação só de um
 * item, guarda por modelo+rota, sair/voltar e custo do bloco de 20 s valendo
 * no Streaming emulado. Sem cenário simulado (`acceptance_int3a` limpo).
 *
 * Exige a variante `.asracceptance` e provisiona o que falta pelo próprio
 * caminho de instalação/benchmark do app (sem chave, sem telefone).
 */
@RunWith(AndroidJUnit4::class)
class Int4bBenchmarkAceiteTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(inst)
    private val pkg: String get() = app.packageName
    private val outDir: File get() = File(app.getExternalFilesDir(null), "int4b-benchmark").apply { mkdirs() }
    private val log: File get() = File(app.getExternalFilesDir(null), "int4b-resultados.txt")

    @Before
    fun setUp() {
        check(pkg.endsWith(".asracceptance")) { "rode com -PlocalAsrAcceptance=true: $pkg" }
        runCatching { device.wakeUp() }
        runCatching { device.pressHome() }
        // Nenhum cenário simulado do motor/rotas pode estar ativo.
        app.getSharedPreferences("acceptance_int3a", 0).edit().clear().commit()
        ensureRoute(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP)
        ensureRoute(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU)
        ensureBenchmarkAudio()
    }

    private fun ensureRoute(model: WhisperLocalModel, route: PreviewBlockRoute) {
        val facts = WhisperLocalRouteFacts.collect(app, model)
        if (WhisperLocalRoutes.decide(model, route, facts).status == WhisperRouteStatus.PRONTA) return
        val ops = LocalAsrHost.operations()
        val key = WhisperModelKey.forModel(model)
        val handle = WhisperLocalAndroid.startInstallJob(
            app, model, route, ops, key, "install:$key",
        )
        if (handle != null) {
            // O estado DONE/FAILED da rota anterior usa a MESMA chave; espera o
            // job de agora terminar em vez de ler o estado antigo.
            runCatching { handle.awaitResult(900, java.util.concurrent.TimeUnit.SECONDS) }
        } else {
            await("instalação concorrente de $key", 900_000) {
                ops.stateOf(key) != "INSTALLING"
            }
        }
        await("instalação ${route.id} de ${model.key}", 900_000) {
            val st = ops.stateOf(key)
            st == "DONE" || st == "FAILED" || st == "CANCELLED"
        }
        val st = ops.stateOf(key)
        assertTrue(
            "instalação ${route.id}: $st — ${ops.workMessage(key)} — ${ops.technicalDetail(key)}",
            st == "DONE",
        )
        val depois = WhisperLocalRouteFacts.collect(app, model)
        assertEquals(
            "rota ${route.id} não ficou pronta após instalar: ${WhisperLocalRoutes.decide(model, route, depois).reason}",
            WhisperRouteStatus.PRONTA, WhisperLocalRoutes.decide(model, route, depois).status,
        )
    }

    private fun ensureBenchmarkAudio() {
        if (LocalAsrHost.benchmarkAudioFile(app) != null) return
        val file = LocalAsrHost.downloadBenchmarkAudio(app) { false }
        assertNotNull("amostra de benchmark não baixou", file)
        assertTrue(file!!.isFile && file.length() > 100_000L)
    }

    private fun await(message: String, timeoutMs: Long = 300_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
        assertTrue(message, predicate())
    }

    private fun awaitObject(message: String, timeoutMs: Long = 120_000, find: () -> UiObject2?): UiObject2 {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var found: UiObject2? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            found = find()
            if (found != null) return found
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

    private fun openModels(category: String): LocalAsrModelsActivity {
        val intent = Intent(app, LocalAsrModelsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(LocalAsrModelsActivity.EXTRA_CATEGORY, category)
        return inst.startActivitySync(intent) as LocalAsrModelsActivity
    }

    private fun openSelection(act: LocalAsrModelsActivity) {
        await("Recomendar habilitado", 120_000) {
            var ready = false
            inst.runOnMainSync {
                ready = act.findViewById<Button>(R.id.models_recommend)?.isEnabled == true
            }
            ready
        }
        inst.runOnMainSync { act.findViewById<Button>(R.id.models_recommend).performClick() }
        awaitObject("lista de seleção do benchmark", 60_000) {
            device.findObject(By.textContains("Escolha o que testar nesta categoria:"))
        }
    }

    private fun checkbox(part: String): UiObject2 =
        awaitObject("caixa '$part'", 30_000) {
            device.findObjects(By.clazz("android.widget.CheckBox"))
                .firstOrNull { it.text?.contains(part) == true }
        }

    private fun waitTable(timeoutMs: Long = 600_000): String {
        awaitObject("tabela do benchmark", timeoutMs) { device.findObject(By.textContains("1º token")) }
        snap("tabela-${System.currentTimeMillis()}")
        return device.findObjects(By.clazz("android.widget.TextView"))
            .mapNotNull { it.text }
            .firstOrNull { it.startsWith("Medido em") || it.startsWith("Sugestão") || it.startsWith("Nenhuma medição") }
            .orEmpty()
    }

    private fun clickText(text: String) {
        awaitObject("botão '$text'", 30_000) { device.findObject(By.text(text)) }.click()
        SystemClock.sleep(200)
    }

    @Test(timeout = 900_000)
    fun offlineWhisperCppDepoisOrtCpuGuardaCadaRotaEPersiste() {
        val store = LocalAsrHost.benchmarkStore(app)
        store.clear()
        app.getSharedPreferences("benchmark_selection", Context.MODE_PRIVATE).edit().clear().commit()
        val cores = LocalAsrSettings.cores()
        val threads = WhisperOrtRoute.threadsEfetivos(app)
        val keyCpp = WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP)
        val keyOrt = WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU)
        var act: LocalAsrModelsActivity? = null
        try {
            act = openModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
            openSelection(act)
            snap("offline-selecao")
            val cpp = checkbox("CPU (whisper.cpp)")
            val ort = checkbox("CPU (Onnx RT)")
            assertFalse("primeira vez: nada marcado", cpp.isChecked)
            assertFalse("primeira vez: nada marcado", ort.isChecked)
            cpp.click()
            await("total com tempo desconhecido", 10_000) {
                device.findObject(By.textContains("Total estimado:"))?.text?.contains("tempo desconhecido") == true
            }
            clickText("Testar")
            val resumo = waitTable()
            registrar("OFFLINE_CPP_RESUMO", resumo)
            // Só a rota marcada foi medida.
            val e1 = store.loadOfflineEntries()
            assertEquals("só whisper.cpp foi medido", setOf(keyCpp), e1.map { it.routeId }.toSet())
            val p1 = e1.first()
            assertEquals("um ponto por threads do plano", WhisperBenchmarkPlanner.threadsForRoute(
                PreviewBlockRoute.WHISPER_CPP, threads, cores,
            ).size, p1.points.size)
            assertTrue("medição válida: ${p1.points}", p1.points.all { it.valid })
            assertTrue("compute positivo", p1.points.all { it.computeSeconds > 0.0 })
            assertTrue("1º texto medido", p1.points.all { it.firstTextSeconds != null })
            val savedCpp = p1.savedAtMs
            snap("offline-whispercpp-tabela")
            clickText("Fechar")

            // Sair e voltar: o resultado salvo continua acessível e a última escolha lembrada.
            inst.runOnMainSync { act?.finish() }
            val relido = openModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
            act = relido
            openSelection(relido)
            assertTrue("última escolha lembrada", checkbox("CPU (whisper.cpp)").isChecked)
            // INT-5 §2.2 — "Ver último teste" agora fica na tela, fora do diálogo.
            clickText("Fechar")
            clickText("Ver último teste")
            waitTable(60_000)
            snap("offline-religado-tabela")
            clickText("Fechar")

            // Agora só ORT CPU: o whisper.cpp salvo não pode ser apagado.
            openSelection(act)
            val cpp2 = checkbox("CPU (whisper.cpp)")
            if (cpp2.isChecked) cpp2.click()
            val ort2 = checkbox("CPU (Onnx RT)")
            if (!ort2.isChecked) ort2.click()
            clickText("Testar")
            waitTable()
            snap("offline-ortcpu-tabela")
            val e2 = store.loadOfflineEntries()
            assertEquals("as duas rotas guardadas", setOf(keyCpp, keyOrt), e2.map { it.routeId }.toSet())
            assertEquals("whisper.cpp anterior preservado", savedCpp, e2.first { it.routeId == keyCpp }.savedAtMs)
            assertTrue("ort cpu medido depois", e2.first { it.routeId == keyOrt }.savedAtMs >= savedCpp)
            assertTrue("ort cpu válido", e2.first { it.routeId == keyOrt }.points.all { it.valid })
            registrar("OFFLINE_ENTRADAS", e2.joinToString(";") { "${it.routeId}@${it.savedAtMs}:${it.points.size}" })
            clickText("Fechar")
        } finally {
            act?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
        }
    }

    @Test(timeout = 600_000)
    fun cancelarNoMeioNaoGravaNemApaga() {
        val store = LocalAsrHost.benchmarkStore(app)
        store.clear()
        app.getSharedPreferences("benchmark_selection", Context.MODE_PRIVATE).edit().clear().commit()
        var act: LocalAsrModelsActivity? = null
        try {
            act = openModels(LocalAsrModelsActivity.CATEGORY_OFFLINE)
            openSelection(act)
            checkbox("CPU (whisper.cpp)").click()
            checkbox("CPU (Onnx RT)").click()
            clickText("Testar")
            awaitObject("progresso com Cancelar", 120_000) { device.findObject(By.text("Cancelar")) }
            snap("offline-em-andamento")
            device.findObject(By.text("Cancelar"))?.click()
            await("progresso fechou após cancelar", 30_000) {
                device.findObject(By.text("Cancelar")) == null
            }
            SystemClock.sleep(1500)
            assertTrue(
                "teste cancelado no meio não pode gravar resultado: " +
                    store.loadOfflineEntries().joinToString { it.routeId },
                store.loadOfflineEntries().isEmpty(),
            )
            snap("offline-cancelado")
        } finally {
            act?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
        }
    }

    @Test(timeout = 900_000)
    fun streamingWhisperCppEOrtCpuAlimentamOCustoDoBloco() {
        val store = LocalAsrHost.benchmarkStore(app)
        store.clear()
        app.getSharedPreferences("benchmark_selection", Context.MODE_PRIVATE).edit().clear().commit()
        val threads = WhisperOrtRoute.threadsEfetivos(app)
        val keyCpp = WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP)
        val keyOrt = WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU)
        var act: LocalAsrModelsActivity? = null
        try {
            act = openModels(LocalAsrModelsActivity.CATEGORY_STREAMING)
            openSelection(act)
            snap("streaming-selecao")
            checkbox("CPU (whisper.cpp)").click()
            clickText("Testar")
            waitTable()
            snap("streaming-whispercpp-tabela")
            val s1 = store.loadStreamingEntries()
            assertEquals(setOf(keyCpp), s1.map { it.routeId }.toSet())
            val cpp = s1.first()
            assertTrue("bloco de 20 s", cpp.points.all { it.chunkMs == 20_000 && it.burstsMs.size == 1 })
            assertTrue("custo positivo", cpp.points.all { it.burstsMs.first() > 0.0 })
            val savedCpp = cpp.savedAtMs
            clickText("Fechar")

            // Mede a rota ORT CPU: a de whisper.cpp continua guardada.
            openSelection(act)
            val cpp2 = checkbox("CPU (whisper.cpp)")
            if (cpp2.isChecked) cpp2.click()
            val ort2 = checkbox("CPU (Onnx RT)")
            if (!ort2.isChecked) ort2.click()
            clickText("Testar")
            waitTable()
            snap("streaming-ortcpu-tabela")
            val s2 = store.loadStreamingEntries()
            assertEquals(setOf(keyCpp, keyOrt), s2.map { it.routeId }.toSet())
            assertEquals("whisper.cpp anterior preservado", savedCpp, s2.first { it.routeId == keyCpp }.savedAtMs)
            clickText("Fechar")

            // O custo medido no aparelho vale no Streaming emulado, com a data no motivo.
            val cost = WhisperBlockMeasurement.deviceCost(s2, WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, threads)
            assertNotNull("custo do bloco medido no aparelho", cost)
            assertTrue("fonte com teste no aparelho: ${cost!!.source}", cost.source!!.contains("teste no aparelho em"))
            val admissao = PreviewBlockRouteAdmission.decideWithCost(
                WhisperLocalModel.TINY.previewModel, PreviewBlockRoute.WHISPER_CPP,
                cost.cost20sMaxS, cost.source, cost.sessionMeasured, cost.note,
            )
            assertTrue("motivo cita o teste no aparelho: ${admissao.displayText()}",
                admissao.displayText().contains("teste no aparelho em"))
            val state = StreamingEmuladoOption.state(
                LocalAsrCatalog.WHISPER_TINY_STREAM_ID, PreviewBlockRoute.WHISPER_CPP,
                storedPreference = null, whisperEnabled = true, deviceCost = cost,
            )
            assertTrue("opção habilitada pelo custo do aparelho: ${state.motivo}",
                state.habilitada || !state.motivo.contains("custo não medido"))
            assertTrue("motivo da opção com a fonte do aparelho: ${state.motivo}",
                state.motivo.contains("teste no aparelho em"))
            registrar("STREAMING_CUSTO_20S", cost.cost20sMaxS.toString())
            registrar("STREAMING_FONTE", cost.source.orEmpty())
        } finally {
            act?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
        }
    }
}
