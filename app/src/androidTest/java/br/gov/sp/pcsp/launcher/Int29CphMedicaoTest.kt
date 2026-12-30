package br.gov.sp.pcsp.launcher

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * INT-29 §2.1 — mede no CPH2747, em PROCESSO NOVO da variante de aceite, quanto
 * a thread principal fica bloqueada ao tocar em gravar (layout Ocorrência) e ao
 * abrir a escolha de modelos do lote (layout Transcrição).
 *
 * O teste é deliberadamente independente do código corrigido: usa os caminhos
 * reais da Activity e mede o retorno de `runOnMainSync` em volta do toque.
 * O recibo vai para `files/int29/medidas/<tag>.json`, no sandbox da variante.
 */
@RunWith(AndroidJUnit4::class)
class Int29CphMedicaoTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context get() = inst.targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    private fun checkAlvo() {
        check(app.packageName.endsWith(".asracceptance")) {
            "rode com -PlocalAsrAcceptance=true: ${app.packageName}"
        }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { "SOC_MODEL exige API 31+" }
        check(Build.SOC_MODEL == "SM8850") { "CPH2747/SM8850 esperado; SOC_MODEL=${Build.SOC_MODEL}" }
    }

    private fun tag(padrao: String): String = args.getString("int29_tag") ?: padrao

    private fun recibo(nome: String, obj: JSONObject) {
        val f = File(app.filesDir, "int29/medidas/$nome.json")
        f.parentFile?.mkdirs()
        f.writeText(obj.toString(2), Charsets.UTF_8)
    }

    private fun tempoNaPrincipal(bloco: () -> Unit): Long {
        val t0 = SystemClock.elapsedRealtime()
        inst.runOnMainSync(bloco)
        return SystemClock.elapsedRealtime() - t0
    }

    private fun limparRotasSimuladas(): Int28Apoio.PrefsSnapshot {
        val snap = Int28Apoio.snapshotPrefs("acceptance_int3a").single()
        val p = app.getSharedPreferences("acceptance_int3a", Context.MODE_PRIVATE)
        check(p.edit().clear().commit()) { "falha ao limpar rotas simuladas para medir o caminho real" }
        return snap
    }

    private fun cabecalho(acao: String) = JSONObject()
        .put("schema", "sig-whisper-int29-medicao-tela/v1")
        .put("acao", acao)
        .put("pkg", app.packageName)
        .put("pid", android.os.Process.myPid())
        .put("soc", Build.SOC_MODEL)
        .put("modelo", Build.MODEL)
        .put("uptime_ms", SystemClock.elapsedRealtime())
        .put("hora_local", System.currentTimeMillis())

    @Test(timeout = 300_000)
    fun medirToqueGravarProcessoNovo() {
        checkAlvo()
        val r = cabecalho("tocar_gravar")
        val tagSaida = tag("antes-toque-gravar")
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper")
        var act: RemoteSttActivity? = null
        try {
            LocalAsrSettings.setStreamId(WhisperLocalModel.SMALL.streamId)
            LocalAsrSettings.selectWhisperRoute(WhisperLocalModel.SMALL, PreviewBlockRoute.ORT_NPU.id)
            LocalAsrSettings.selectWhisperEmulated(true)
            val rotas = limparRotasSimuladas()
            try {
                val t0 = SystemClock.elapsedRealtime()
                act = inst.startActivitySync(
                    Intent(app, RemoteSttActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)
                ) as RemoteSttActivity
                val a = act
                val aberturaMs = SystemClock.elapsedRealtime() - t0
                Int28Apoio.aguardar("botão Gravar visível", 90_000) {
                    var ok = false
                    inst.runOnMainSync {
                        val v = a.findViewById<View>(R.id.button_live_mic_stop)
                        ok = v != null && v.isShown && v.isEnabled
                    }
                    ok
                }
                val audio = LocalAsrPcm.readWav(Int28Apoio.audio("S1")).samples
                inst.runOnMainSync { a.injectLocalReplay(audio) }
                val antesToqueMs = tempoNaPrincipal { }
                var statusDepois = ""
                var painelVisivel = false
                val toqueMs = tempoNaPrincipal {
                    val v = a.findViewById<View>(R.id.button_live_mic_stop)
                    assertTrue("botão Gravar deve estar clicável", v.performClick())
                    statusDepois = a.findViewById<TextView>(R.id.status)?.text?.toString().orEmpty()
                    painelVisivel = a.findViewById<View>(R.id.recording_panel)?.isShown == true
                }
                r.put("abertura_activity_ms", aberturaMs)
                r.put("ronda_principal_antes_ms", antesToqueMs)
                r.put("bloqueio_toque_gravar_ms", toqueMs)
                r.put("status_depois", statusDepois)
                r.put("painel_gravacao_visivel", painelVisivel)
                r.put("memo_float_limpo", false)
            } finally {
                rotas.restore()
            }
        } finally {
            act?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            for (p in prefs.reversed()) p.restore()
        }
        recibo(tagSaida, r)
        assertTrue("tempo de toque deve ser medido", r.has("bloqueio_toque_gravar_ms"))
    }

    @Test(timeout = 300_000)
    fun medirEscolhaModelosLoteProcessoNovo() {
        checkAlvo()
        val r = cabecalho("abrir_escolha_modelos_lote")
        val tagSaida = tag("antes-escolha-lote")
        val prefs = Int28Apoio.snapshotPrefs("model_api_settings", "whisper")
        var act: RemoteSttActivity? = null
        try {
            val rotas = limparRotasSimuladas()
            try {
                val t0 = SystemClock.elapsedRealtime()
                act = inst.startActivitySync(
                    Intent(app, RemoteSttActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_TRANSCRIPTION)
                ) as RemoteSttActivity
                val a = act
                val aberturaMs = SystemClock.elapsedRealtime() - t0
                Int28Apoio.aguardar("botão de modelos do lote visível", 90_000) {
                    var ok = false
                    inst.runOnMainSync {
                        val v = a.findViewById<View>(R.id.button_batch_models)
                        ok = v != null && v.isShown && v.isEnabled
                    }
                    ok
                }
                val textoAntes = app.getSharedPreferences("whisper", Context.MODE_PRIVATE).all.size
                // O onResume da tela de Transcrição já chama quickInstalledModelIds.
                // Para medir o caminho do toque sem esse aquecimento, limpa-se SÓ o
                // memo em memória do processo de teste (não toca em arquivos/prefs).
                WhisperNpuFloatPacotes.reiniciarParaTeste()
                val antesToqueMs = tempoNaPrincipal { }
                val toqueMs = tempoNaPrincipal {
                    val v = a.findViewById<View>(R.id.button_batch_models)
                    assertTrue("botão de modelos deve estar clicável", v.performClick())
                }
                val temDialogo = Int28Apoio.device.wait(
                    androidx.test.uiautomator.Until.hasObject(
                        androidx.test.uiautomator.By.text("Concluído")
                    ), 2_000
                )
                runCatching {
                    Int28Apoio.device.findObject(androidx.test.uiautomator.By.text("Concluído"))?.click()
                }
                r.put("abertura_activity_ms", aberturaMs)
                r.put("ronda_principal_antes_ms", antesToqueMs)
                r.put("bloqueio_abrir_escolha_ms", toqueMs)
                r.put("dialogo_abriu", temDialogo)
                r.put("memo_float_limpo_apos_onresume", true)
                r.put("prefs_whisper_chaves", textoAntes)
            } finally {
                rotas.restore()
            }
        } finally {
            act?.let { a -> runCatching { inst.runOnMainSync { a.finish() } } }
            for (p in prefs.reversed()) p.restore()
        }
        recibo(tagSaida, r)
        assertTrue("tempo de abertura da escolha deve ser medido", r.has("bloqueio_abrir_escolha_ms"))
    }
}
