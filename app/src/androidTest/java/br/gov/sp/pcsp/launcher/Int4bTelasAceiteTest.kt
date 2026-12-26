package br.gov.sp.pcsp.launcher

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * INT-4B §2/§6 — capturas dos estados de UI novos da variante de aceite:
 * download pausado (`ggml-base.bin.part`) na lista e no detalhe do Whisper
 * (Continuar/E apagar). O arquivo parcial é criado pelo próprio teste, sem
 * tocar no Tiny instalado.
 */
@RunWith(AndroidJUnit4::class)
class Int4bTelasAceiteTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(inst)
    private val outDir: File get() = File(app.getExternalFilesDir(null), "int4b-s2").apply { mkdirs() }

    @Before
    fun setUp() {
        check(app.packageName.endsWith(".asracceptance"))
        runCatching { device.wakeUp() }
        val dir = WhisperLocalAndroid.ggmlDir(app)
        val part = File(dir, "ggml-base.bin.part")
        if (!part.isFile) {
            dir.mkdirs()
            part.outputStream().use { out -> out.write(ByteArray(1_000_000)) }
        }
        assertTrue("Base não pode estar instalado para o estado pausado: ${File(dir, "ggml-base.bin")}",
            !File(dir, "ggml-base.bin").isFile)
    }

    private fun awaitObject(message: String, timeoutMs: Long = 60_000, find: () -> UiObject2?): UiObject2 {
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

    @Test
    fun listaMostraDownloadPausadoDoBase() {
        val intent = Intent(app, LocalAsrModelsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(LocalAsrModelsActivity.EXTRA_CATEGORY, LocalAsrModelsActivity.CATEGORY_OFFLINE)
        val act = inst.startActivitySync(intent)
        try {
            awaitObject("lista carregou", 90_000) {
                device.findObject(By.textContains("Modelos locais")) ?: device.findObject(By.textContains("Download pausado"))
            }
            var achou = device.findObject(By.textContains("Download pausado"))
            var tentativas = 0
            while (achou == null && tentativas < 12) {
                device.swipe(540, 1900, 540, 700, 30)
                SystemClock.sleep(500)
                achou = device.findObject(By.textContains("Download pausado"))
                tentativas++
            }
            awaitObject("estado de download pausado", 30_000) { device.findObject(By.textContains("Download pausado")) }
            snap("s2-lista-base-pausado")
            assertTrue("o texto do pausado precisa dizer o que falta",
                device.findObjects(By.clazz("android.widget.TextView"))
                    .any { it.text?.contains("Download pausado") == true && it.text?.contains("falta") == true })
        } finally {
            inst.runOnMainSync { act.finish() }
        }
    }

    @Test
    fun detalheDoBaseMostraPausadoContinuarEApagar() {
        val intent = Intent(app, WhisperLocalModelActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(WhisperLocalModelActivity.EXTRA_MODEL_ID, LocalAsrCatalog.WHISPER_BASE_ID)
        val act = inst.startActivitySync(intent)
        try {
            awaitObject("detalhe pausado", 60_000) { device.findObject(By.textContains("Download pausado")) }
            awaitObject("botão Continuar", 20_000) { device.findObject(By.textContains("Continuar")) }
            awaitObject("botão Apagar download", 20_000) { device.findObject(By.textContains("Apagar download")) }
            snap("s2-detalhe-base-pausado")
        } finally {
            inst.runOnMainSync { act.finish() }
        }
    }
}
