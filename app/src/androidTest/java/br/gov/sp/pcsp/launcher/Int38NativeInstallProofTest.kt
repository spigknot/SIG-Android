package br.gov.sp.pcsp.launcher

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFilterVadGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * INT-38 — prova de bancada so na variante `.asracceptance`: abre a Activity
 * (que mostra o dialogo "Componentes nativos"), espera o host aceitar o
 * download pelo proprio dialogo e confirma no recibo que o Silero carregou
 * executando a mesma porta `PreviewBlockFilterVadGate` usada pelo ao vivo.
 */
@RunWith(AndroidJUnit4::class)
class Int38NativeInstallProofTest {

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    @Test(timeout = 1_200_000)
    fun instalar() {
        check(app.packageName.endsWith(".asracceptance")) { "variante de aceite obrigatoria: ${app.packageName}" }
        val receipts = File(app.filesDir, "int38/receipts").apply { mkdirs() }
        val outName = args.getString("int38_out") ?: "instalar"
        val receiptFile = File(receipts, "$outName.json")
        val rec = JSONObject()
            .put("schema", "sig-int38-native/v1")
            .put("pkg", app.packageName)
            .put("device", android.os.Build.MODEL)
            .put("sdk", android.os.Build.VERSION.SDK_INT)
        val started = inst.startActivitySync(
            Intent(app, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
        ) as RemoteSttActivity
        inst.waitForIdleSync()
        try {
            rec.put("installedBefore", NativeDependencyManager.isInstalled(app))
            rec.put("device", android.os.Build.MODEL)
            rec.put("sdk", android.os.Build.VERSION.SDK_INT)
            val deadline = SystemClock.elapsedRealtime() + 1_100_000L
            while (!NativeDependencyManager.isInstalled(app) && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(500)
            }
            val installed = NativeDependencyManager.isInstalled(app)
            val silero = NativeDependencyManager.sileroModelFile(app)
            rec.put("installedAfter", installed)
                .put("sileroModelPresent", silero.isFile)
                .put("sileroModelBytes", if (silero.isFile) silero.length() else 0L)
            if (installed && silero.isFile) {
                val dir = File(app.cacheDir, "int38-native-proof").apply { mkdirs() }
                val gate = PreviewBlockFilterVadGate(
                    modelPath = {
                        NativeDependencyManager.sileroModelFile(app)
                            .takeIf { it.isFile && it.length() > 100_000L }?.absolutePath
                    },
                    filterVad = { input, output, modelPath, mode, level ->
                        WhisperNative.filterVad(input, output, modelPath, mode, level)
                    },
                    tempDir = dir,
                )
                val silence = ByteArray(16_000 * 2)
                val eval = gate.evaluate(silence, 0L, 16_000L)
                rec.put("detectorLoaded", eval.outcome is PreviewBlockGateOutcome.NoSpeech)
                    .put("detectorOutcome", eval.outcome.toString())
                    .put("detectorElapsedMs", (eval.elapsedS * 1000.0).toLong())
                dir.deleteRecursively()
            } else {
                rec.put("detectorLoaded", false)
            }
            val receipt = JSONObject(started.liveServerReceiptJson())
            rec.put("activityReceipt", receipt)
            rec.put("receiptSha256", MessageDigest.getInstance("SHA-256")
                .digest(rec.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) })
        } catch (e: Throwable) {
            rec.put("error", "${e.javaClass.name}: ${e.message}")
            receiptFile.writeText(rec.toString(2), Charsets.UTF_8)
            throw e
        } finally {
            try { inst.runOnMainSync { started.finish() } } catch (_: Throwable) {}
        }
        receiptFile.writeText(rec.toString(2), Charsets.UTF_8)
        assertTrue("componentes nativos nao instalados pelo dialogo", rec.optBoolean("installedAfter", false))
        assertTrue("detector Silero nao carregou", rec.optBoolean("detectorLoaded", false))
    }
}
