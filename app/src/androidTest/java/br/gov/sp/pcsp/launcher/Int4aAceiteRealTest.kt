package br.gov.sp.pcsp.launcher

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * INT-4A §4 passo 4 — prova real no emulador da transcrição com o Tiny em
 * CPU (whisper.cpp), **sem cenário simulado**:
 * - por arquivo (intent de compartilhamento com o WAV da N1-A de 30 s,
 *   caminho real de arquivo do app, motor real);
 * - pelo microfone branco (modo Ocorrência, restId = Tiny);
 * - pelo microfone vermelho (modo Ocorrência, streamId = Tiny, rota
 *   whisper.cpp real).
 *
 * O áudio dos dois microfones é injetado com `injectLocalReplay`, o mesmo
 * mecanismo de `LocalAsrMicReplayTest`. Exige o Tiny instalado e a rota
 * whisper.cpp escolhida (passos 2/3 do roteiro) e o WAV
 * `{externalFilesDir}/n1a30.wav`. Escreve texto e capturas em
 * `{externalFilesDir}/int4a-capturas/` e `int4a-resultados.txt`.
 */
@RunWith(AndroidJUnit4::class)
class Int4aAceiteRealTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(inst)
    private val pkg: String get() = app.packageName
    private val outDir: File get() = File(app.getExternalFilesDir(null), "int4a-capturas").apply { mkdirs() }
    private val resultados: File get() = File(app.getExternalFilesDir(null), "int4a-resultados.txt")
    private val wav: File get() = File(app.getExternalFilesDir(null), "n1a30.wav")

    @Before
    fun setUp() {
        check(pkg.endsWith(".asracceptance")) { "rode com -PlocalAsrAcceptance=true: $pkg" }
        runCatching { device.wakeUp() }
        runCatching { inst.uiAutomation.waitForIdle(500, 5000) }
        assertTrue(
            "n1a30.wav ausente em ${wav.absolutePath} (provisionar por adb)",
            wav.isFile && wav.length() > 900_000L,
        )
        // Nenhum cenário simulado pode estar configurado.
        app.getSharedPreferences("acceptance_int3a", 0).edit().clear().commit()
        // Rota explícita para a prova (padrão whisper.cpp; os testes do passo 5
        // passam -e rota ort-cpu).
        val rota = InstrumentationRegistry.getArguments().getString("rota")
            ?: PreviewBlockRoute.WHISPER_CPP.id
        LocalAsrSettings.setWhisperRoute(WhisperLocalModel.TINY, rota)
    }

    private fun await(message: String, timeoutMs: Long = 600_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
        assertTrue(message, predicate())
    }

    private fun awaitView(message: String, timeoutMs: Long = 600_000, find: () -> UiObject2?): UiObject2 {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var found: UiObject2? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            found = find()
            if (found != null) return found
            SystemClock.sleep(100)
        }
        throw AssertionError("$message (tempo esgotado)")
    }

    private fun byRes(resId: String): UiObject2? = device.findObject(By.res(pkg, resId))

    private fun snap(name: String) {
        runCatching { device.takeScreenshot(File(outDir, "$name.png")) }
    }

    private fun registrar(chave: String, valor: String) {
        resultados.appendText("$chave=$valor\n", Charsets.UTF_8)
    }

    @Test
    fun arquivoN1A30sComTinyWhisperCpp() {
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
            awaitView("arquivo selecionado pelo envio", 30_000) {
                byRes("selected_file")?.takeIf { it.text == "1 arquivo selecionado" }
            }
            snap("10-arquivo-selecionado")
            awaitView("botão transcrever habilitado", 30_000) {
                byRes("button_transcribe")?.takeIf { it.isEnabled }
            }.click()
            snap("11-arquivo-transcrevendo")
            // No Onnx RT o texto vai aparecendo durante o processamento; o
            // fim é a barra de ações de saída ou o status "Concluído".
            await("transcrição do arquivo concluída", 600_000) {
                val acoes = byRes("output_actions")
                val status = byRes("status")?.text.orEmpty()
                (acoes != null && !acoes.visibleBounds.isEmpty) || status.contains("Concluído")
            }
            await("texto final preenchido", 30_000) {
                byRes("live_transcript_text")?.text?.isNotBlank() == true
            }
            val texto = byRes("live_transcript_text")!!.text.toString()
            snap("12-arquivo-resultado")
            val ms = (System.nanoTime() - started) / 1_000_000L
            registrar("ARQUIVO_TEXTO", texto.replace('\n', ' '))
            registrar("ARQUIVO_MS", ms.toString())
            assertTrue("texto do arquivo parece eco do nome", texto.trim() != wav.name)
            assertTrue("texto do arquivo curto demais: $texto", texto.trim().length > 80)
        } finally {
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            LocalAsrSettings.setBatchIds(original.batchIds)
            LocalAsrSettings.setBatchSerial(originalSerial)
        }
    }

    @Test
    fun microfoneBrancoN1A30sComTinyWhisperCpp() = microfone(red = false)

    @Test
    fun microfoneVermelhoN1A30sComTinyWhisperCpp() = microfone(red = true)

    /**
     * INT-4A §2.1/§4 — depois de uma sessão do Whisper no microfone vermelho,
     * o microfone branco (outra tarefa) não pode herdar o indicador
     * "Concluído": a tela deve mostrar o próprio andamento.
     */
    @Test
    fun microfoneBrancoDepoisDoVermelhoNaoHerdaIndicador() {
        val original = LocalAsrSettings.readStateRaw()
        var activity: RemoteSttActivity? = null
        try {
            LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_TINY_ID)
            LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_TINY_STREAM_ID)
            val samples = LocalAsrPcm.readWav(wav).samples.let { it.copyOf(minOf(it.size, 160_000)) }
            activity = inst.startActivitySync(
                Intent(app, RemoteSttActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
            ) as RemoteSttActivity
            val act = activity
            fun click(id: Int) {
                val name = app.resources.getResourceEntryName(id)
                await("Controle indisponível: $name", 60_000) {
                    var ready = false
                    inst.runOnMainSync {
                        val view = act.findViewById<View>(id)
                        ready = view.isShown && view.isEnabled
                    }
                    ready
                }
                inst.runOnMainSync { act.findViewById<View>(id).performClick() }
            }
            // Vermelho até o T2: o indicador fica "Concluído".
            inst.runOnMainSync { act.injectLocalReplay(samples) }
            click(R.id.button_live_mic_stop)
            await("PCM do vermelho", 30_000) { act.replaySamples >= 22_400 }
            await("replay do vermelho terminou", 60_000) { act.replaySamples == samples.size }
            click(R.id.button_live_mic_stop)
            await("vermelho concluiu", 300_000) { act.replayFinals >= 1 }
            snap("40-vermelho-concluido")
            // Agora o microfone branco: outra tarefa limpa o indicador.
            inst.runOnMainSync { act.injectLocalReplay(samples) }
            click(R.id.button_recording_action)
            await("PCM do branco", 30_000) { act.replaySamples >= 22_400 }
            SystemClock.sleep(400)
            val indicador = act.findViewById<TextView>(R.id.live_ai_progress).text?.toString().orEmpty()
            snap("41-branco-depois-do-vermelho")
            val status = act.findViewById<TextView>(R.id.status).text?.toString().orEmpty()
            registrar("BRANCO_DEPOIS_VERMELHO_INDICADOR", indicador.replace('\n', ' '))
            registrar("BRANCO_DEPOIS_VERMELHO_STATUS", status.replace('\n', ' '))
            assertTrue(
                "o microfone branco herdou o indicador do Whisper: '$indicador'",
                !indicador.contains("Concluído"),
            )
            click(R.id.button_recording_action)
        } finally {
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            LocalAsrSettings.setRestId(original.restId)
            LocalAsrSettings.setStreamId(original.streamId)
        }
    }

    /**
     * INT-4A §3.4/§4 — pedir remoção enquanto há transcrição em andamento:
     * o job em segundo plano (aqui uma transcrição real de arquivo) segura a
     * reserva de uso; a tela recusa com o motivo e não apaga nada.
     */
    @Test
    fun remocaoDuranteTranscricaoERecusada() {
        val original = LocalAsrSettings.readStateRaw()
        val originalSerial = LocalAsrSettings.batchSerial()
        var transcricao: RemoteSttActivity? = null
        var detalhe: Activity? = null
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
            transcricao = inst.startActivitySync(intent) as RemoteSttActivity
            awaitView("arquivo selecionado", 30_000) {
                byRes("selected_file")?.takeIf { it.text == "1 arquivo selecionado" }
            }
            awaitView("transcrever habilitado", 30_000) {
                byRes("button_transcribe")?.takeIf { it.isEnabled }
            }.click()
            // A transcrição real está em curso e segura a reserva; abre o
            // detalhe do Tiny sem esperar o fim.
            detalhe = inst.startActivitySync(
                Intent(app, WhisperLocalModelActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(WhisperLocalModelActivity.EXTRA_MODEL_ID, LocalAsrCatalog.WHISPER_TINY_ID)
            )
            await("Remover modelo visível no detalhe", 30_000) {
                var visible = false
                inst.runOnMainSync {
                    val b = detalhe!!.findViewById<View>(R.id.whisper_remove_model)
                    visible = b.isShown && b.isEnabled
                }
                visible
            }
            inst.runOnMainSync { detalhe!!.findViewById<View>(R.id.whisper_remove_model).performClick() }
            val remover = awaitView("diálogo de remoção do modelo", 20_000) {
                device.findObject(By.res("android", "button1"))
                    ?.takeIf { it.text.equals("Remover", ignoreCase = true) }
            }
            snap("50-remover-modelo-dialogo")
            remover.click()
            val recusa = awaitView("remoção recusada durante transcrição", 20_000) {
                device.findObject(By.textContains("Transcrição em andamento"))
                    ?: device.findObject(By.textContains("Não removi nada"))
            }
            snap("51-remocao-durante-transcricao-recusada")
            registrar("REMOCAO_DURANTE_TRANSCRICAO", recusa.text.orEmpty().replace('\n', ' '))
            val ok = device.findObject(By.text("OK"))
            if (ok != null) ok.click()
        } finally {
            detalhe?.let { d -> runCatching { inst.runOnMainSync { d.finish() } } }
            transcricao?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            LocalAsrSettings.setBatchIds(original.batchIds)
            LocalAsrSettings.setBatchSerial(originalSerial)
        }
    }

    private fun microfone(red: Boolean) {
        val original = LocalAsrSettings.readStateRaw()
        var activity: RemoteSttActivity? = null
        try {
            LocalAsrSettings.setRestId(LocalAsrCatalog.WHISPER_TINY_ID)
            LocalAsrSettings.setStreamId(LocalAsrCatalog.WHISPER_TINY_STREAM_ID)
            val samples = LocalAsrPcm.readWav(wav).samples.let { it.copyOf(minOf(it.size, 480_000)) }
            activity = inst.startActivitySync(
                Intent(app, RemoteSttActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
            ) as RemoteSttActivity
            val act = activity
            val mic = if (red) R.id.button_live_mic_stop else R.id.button_recording_action
            fun click(id: Int) {
                val name = app.resources.getResourceEntryName(id)
                await("Controle indisponível: $name", 60_000) {
                    var ready = false
                    inst.runOnMainSync {
                        val view = act.findViewById<View>(id)
                        ready = view.isShown && view.isEnabled
                    }
                    ready
                }
                inst.runOnMainSync { assertTrue(name, act.findViewById<View>(id).performClick()) }
            }
            fun text(id: Int): String {
                var value = ""
                inst.runOnMainSync { value = act.findViewById<TextView>(id).text.toString() }
                return value
            }
            inst.runOnMainSync { act.injectLocalReplay(samples) }
            val t0 = SystemClock.elapsedRealtime()
            click(mic)
            if (red && text(R.id.live_transcript_text).isNotBlank()) {
                val by = By.text("Deseja sobrescrever?")
                if (device.wait(Until.hasObject(by), 3000)) {
                    device.findObject(By.res("android", "button1"))?.click()
                }
            }
            await("PCM não chegou ao produtor", 30_000) { act.replaySamples >= 22_400 }
            val prefixo = if (red) "20-vermelho" else "30-branco"
            snap("$prefixo-gravando")
            fun pauseTest() = click(R.id.button_live_mic_test)
            pauseTest()
            SystemClock.sleep(300)
            val amostrasPausadas = act.replaySamples
            SystemClock.sleep(400)
            assertTrue("pausa não parou o replay", amostrasPausadas == act.replaySamples)
            snap("$prefixo-pausado")
            pauseTest()
            await("replay terminou", 120_000) { act.replaySamples == samples.size }
            click(mic)
            await("sem resultado definitivo", 600_000) { act.replayFinals >= 1 }
            inst.waitForIdleSync()
            val texto = text(R.id.live_transcript_text)
            snap("$prefixo-resultado")
            val chave = if (red) "VERMELHO" else "BRANCO"
            registrar("${chave}_TEXTO", texto.replace('\n', ' '))
            registrar("${chave}_MS", (SystemClock.elapsedRealtime() - t0).toString())
            assertTrue("texto do $chave curto demais: $texto", texto.trim().length > 80)
            if (red) {
                // O indicador do microfone vermelho e o retorno ao estado normal
                // ficam no recorte da captura; o texto definitivo prova o T2.
                assertTrue("microfone vermelho não voltou ao estado normal", act.findViewById<View>(mic).isShown)
            }
        } finally {
            activity?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            LocalAsrSettings.setRestId(original.restId)
            LocalAsrSettings.setStreamId(original.streamId)
        }
    }
}
