package br.gov.sp.pcsp.launcher

import android.app.Application
import android.content.Context
import android.util.Log
import br.gov.sp.pcsp.launcher.livestream.LiveSpoolOrphans

/** Application: bootstrap do aplicativo (contexto e inicializacao). */

class SigApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // O onnxruntime-android registra um ContentProvider (ORTTelemetry) que roda
        // ANTES do Application.onCreate(). Ele chama System.loadLibrary("onnxruntime")
        // e falha se as libs externas do R2 ainda não estiverem registradas no
        // classloader. Por isso o registro do diretório nativo precisa acontecer aqui,
        // o mais cedo possível no processo.
        appInstance = this
        NativeDependencyManager.activateIfInstalled(this)
    }

    override fun onCreate() {
        super.onCreate()
        AcceptanceSeams.install(this)
        RedMicAudio.cleanOrphans(cacheDir)
        // ASW5G §2.1 — crash/morte do processo deixa o spool do caminho ao vivo
        // no cache privado; remove só o padrão exclusivo do spool e registra.
        val spoolOrfaos = LiveSpoolOrphans.sweep(cacheDir)
        if (spoolOrfaos.removed.isNotEmpty() || spoolOrfaos.failed.isNotEmpty()) {
            Log.i(
                TAG,
                "live_spool_orphans origem=app removidos=${spoolOrfaos.removed.size} " +
                    "falhas=${spoolOrfaos.failed.size} nomes=${spoolOrfaos.removed}"
            )
            WhisperLabSeams.event(
                "live_spool_orphans_removed",
                "{\"origem\":\"app\",\"removidos\":${spoolOrfaos.removed.size}," +
                    "\"falhas\":${spoolOrfaos.failed.size}}"
            )
        }
        Thread {
            // INT-5 §4 — migração única das preferências antigas do Whisper,
            // fora da tela e na abertura do app; nunca derruba o app.
            WhisperPrefsMigrationRunner.runOnAppOpen(applicationContext)
            AppCacheManager.cleanOlderThanOneDay(this)
            PromptTemplateStore.ensureDefaults()
            NameDatabaseStore.ensureDefault(this)
        }.start()
    }

    companion object {
        private const val TAG = "SigApplication"
        lateinit var appInstance: Application
            private set
    }
}
