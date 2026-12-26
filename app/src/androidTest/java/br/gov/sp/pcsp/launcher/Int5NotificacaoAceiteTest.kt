package br.gov.sp.pcsp.launcher

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * INT-5 §6.3 — a notificação de trabalho do `WhisperJobService` abre a
 * ferramenta **Ocorrência** (`RemoteSttActivity`), não a página aposentada.
 *
 * Roda no APK de PRODUTO (sem sufixo): o título da tela é o discriminador
 * (`Ocorrência` × `Transcrição`), porque a mesma Activity serve as duas.
 */
@RunWith(AndroidJUnit4::class)
class Int5NotificacaoAceiteTest {

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext.applicationContext
    private lateinit var device: UiDevice

    @Before
    fun setUp() {
        assertTrue("rode no APK de produto (sem sufixo): ${app.packageName}",
            app.packageName == "br.gov.sp.pcsp.launcher")
        device = UiDevice.getInstance(inst)
        runCatching {
            inst.uiAutomation
                .executeShellCommand("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
                .close()
        }
        runCatching { device.wakeUp() }
        runCatching { device.pressHome() }
    }

    @Test
    fun notificacaoDoJobAbreAOcorrencia() {
        // App em primeiro plano: a FGS do job é permitida.
        val principal = inst.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        SystemClock.sleep(600)

        val geracao = 9_500_000L + (SystemClock.elapsedRealtime() % 100_000L)
        val inicio = WhisperJobService.startJobOutcome(
            app, geracao, WhisperJobLifecycle.KIND_FILE, "Preparando (INT-5 §6.3)…",
        )
        assertTrue(
            "job FGS não iniciou: $inicio",
            inicio != WhisperJobService.StartOutcome.ADMISSAO_RECUSADA,
        )

        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        var notificacao: Notification? = null
        val limite = SystemClock.elapsedRealtime() + 20_000L
        while (SystemClock.elapsedRealtime() < limite) {
            val ativas = runCatching { nm.activeNotifications }.getOrDefault(emptyArray())
            notificacao = ativas
                .firstOrNull { it.id == WhisperJobService.NOTIFICATION_ID }
                ?.notification
            if (notificacao != null) break
            SystemClock.sleep(200)
        }
        assertNotNull("notificação do job não apareceu", notificacao)
        val abrir = notificacao!!.contentIntent
        assertNotNull("notificação sem contentIntent", abrir)
        abrir!!.send()

        val abriu = device.wait(Until.hasObject(By.text("Ocorrência")), 20_000)
        assertTrue(
            "a notificação do job não abriu a Ocorrência (título da tela)",
            abriu,
        )

        runCatching { WhisperJobService.finishJob(geracao, "CANCELLED") }
        runCatching { app.stopService(Intent(app, WhisperJobService::class.java)) }
        runCatching { inst.runOnMainSync { principal.finish() } }
    }
}
