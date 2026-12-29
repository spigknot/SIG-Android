package br.gov.sp.pcsp.launcher

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * INT-27 §4 — regressão SM8550 no PJA110. Compilado contra o código novo, mas
 * usa apenas APIs que já existem na base 5a08b50 (roda igual no APK base e no
 * APK novo para comparar o MESMO teste). Os pacotes publicados entram pelo
 * download normal do app (`startInstallJob`), não por ZIP local.
 */
@RunWith(AndroidJUnit4::class)
class Int27PjaRegressaoTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext
    private val modelos = listOf(
        WhisperLocalModel.TINY, WhisperLocalModel.BASE,
        WhisperLocalModel.SMALL, WhisperLocalModel.V3TURBO,
    )

    private fun checkPja() {
        check(app.packageName.endsWith(".asracceptance"))
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { "SOC_MODEL exige API 31+" }
        assertEquals("PJA110/SM8550", "SM8550", Build.SOC_MODEL)
    }

    @Test(timeout = 7_200_000)
    fun instalarPublicadosSm8550() {
        checkPja()
        val recibo = JSONObject()
        for (model in modelos) {
            val antes = WhisperLocalRouteFacts.collect(app, model)
            val a = WhisperLocalRoutes.decide(model, PreviewBlockRoute.ORT_NPU, antes)
            val res = if (a.status == WhisperRouteStatus.PRONTA) "ja-pronta"
            else Int27Apoio.prepararInstalacao(model, PreviewBlockRoute.ORT_NPU, 7_000_000L)
            val depois = WhisperLocalRouteFacts.collect(app, model)
            val d = WhisperLocalRoutes.decide(model, PreviewBlockRoute.ORT_NPU, depois)
            assertEquals("rota NPU $model não pronta: ${d.reason}; inst=$res",
                WhisperRouteStatus.PRONTA, d.status)
            Int27Apoio.afirmarPastasSm8550(model)
            recibo.put("$model", JSONObject().put("instalador", res).put("rota", d.status.name)
                .put("motivo", d.reason))
        }
        Int27Apoio.json("pja-instalacao-sm8550.json", recibo)
    }

    private fun openDetail(model: WhisperLocalModel): WhisperLocalModelActivity {
        val i = Intent(app, WhisperLocalModelActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(WhisperLocalModelActivity.EXTRA_MODEL_ID, model.offlineId)
        val a = inst.startActivitySync(i) as WhisperLocalModelActivity
        Int27Apoio.aguardar("tela de rotas ${model.key}", 180_000) {
            Int27Apoio.dismissNative()
            routeNames(a).isNotEmpty()
        }
        return a
    }

    private fun routeNames(a: WhisperLocalModelActivity): List<String> {
        var names = emptyList<String>()
        inst.runOnMainSync {
            val c = a.findViewById<LinearLayout>(R.id.whisper_routes)
            names = (0 until c.childCount).map {
                c.getChildAt(it).findViewById<TextView>(R.id.route_name)?.text?.toString().orEmpty()
            }
        }
        return names
    }

    private fun row(a: WhisperLocalModelActivity, name: String): View? {
        val c = a.findViewById<LinearLayout>(R.id.whisper_routes)
        for (i in 0 until c.childCount) {
            val r = c.getChildAt(i)
            if (r.findViewById<TextView>(R.id.route_name)?.text?.toString() == name) return r
        }
        return null
    }

    private fun texts(a: WhisperLocalModelActivity, name: String): JSONObject {
        val o = JSONObject()
        inst.runOnMainSync {
            val r = row(a, name)
            o.put("estado", r?.findViewById<TextView>(R.id.route_state)?.text?.toString().orEmpty())
            o.put("motivo", r?.findViewById<TextView>(R.id.route_reason)?.text?.toString().orEmpty())
            o.put("aviso", r?.findViewById<TextView>(R.id.route_warning)?.text?.toString().orEmpty())
            o.put("tamanho", r?.findViewById<TextView>(R.id.route_size)?.text?.toString().orEmpty())
        }
        return o
    }

    @Test(timeout = 1_200_000)
    fun telaSm8550() {
        checkPja()
        // Em processo novo a rota HTP só existe depois de iniciar/app conferir
        // o pacote; a produção faz isso ao transcrever (WhisperOrtRoute). Sem
        // isto, rotaParaModelo devolve CPU por estado ainda não avaliado.
        WhisperOrtHtpRota.iniciar(app)
        Int27Apoio.aguardar("rota HTP do Turbo inicializada no PJA", 120_000) {
            WhisperOrtHtpRota.rotaDoPedido(WhisperLocalModel.V3TURBO.ortModel) ==
                WhisperOrtHtpAdmissao.ROTA_HTP
        }
        val recibo = JSONObject()
        for (model in modelos) {
            val a = openDetail(model)
            try {
                var aviso = ""
                inst.runOnMainSync {
                    aviso = a.findViewById<TextView>(R.id.whisper_detail_precision_warning).text?.toString().orEmpty()
                }
                val npu = texts(a, "NPU (Onnx RT)")
                val hibrido = texts(a, "NPU + CPU (Onnx RT)")
                val cpu = texts(a, "CPU (Onnx RT)")
                val cpp = texts(a, "CPU (whisper.cpp)")
                assertEquals("NPU pronta $model", "Pronta", npu.optString("estado"))
                assertEquals("CPU pronta $model", "Pronta", cpu.optString("estado"))
                if (model == WhisperLocalModel.V3TURBO) {
                    assertEquals("híbrido do Turbo disponível no SM8550", "Pronta", hibrido.optString("estado"))
                }
                if (model == WhisperLocalModel.BASE) {
                    assertTrue("aviso Base whisper.cpp 16s/6-7s: $cpp",
                        cpp.optString("aviso").contains("16 s") && cpp.optString("aviso").contains("6 a 7 s"))
                }
                if (model == WhisperLocalModel.SMALL) {
                    assertTrue("aviso Small CPU 4 em cada 10: $cpu",
                        cpu.optString("aviso").contains("4 em cada 10 palavras"))
                    assertTrue("aviso Small whisper.cpp 7 min: $cpp",
                        cpp.optString("aviso").contains("7 min e 35 s"))
                }
                if (model == WhisperLocalModel.V3TURBO) {
                    assertTrue("aviso Turbo CPU 26s: $cpu", cpu.optString("aviso").contains("26 s"))
                }
                Int27Apoio.snap("pja-tela-${model.key}")
                recibo.put("$model", JSONObject().put("aviso", aviso)
                    .put("npu", npu).put("hibrido", hibrido).put("cpu", cpu).put("cpp", cpp))
            } finally {
                runCatching { inst.runOnMainSync { a.finish() } }
                SystemClock.sleep(250)
            }
        }
        // Regras de versão/híbrido continuam as do SM8550.
        assertEquals(WhisperOrtHtpAdmissao.RotaNpu.PONTA_A_PONTA,
            WhisperOrtHtpAdmissao.rotaDaVersao("3"))
        assertEquals(WhisperOrtHtpAdmissao.RotaNpu.ENCODER_HTP,
            WhisperOrtHtpAdmissao.rotaDaVersao("2"))
        val rota = WhisperOrtRoute.rotaParaModelo(
            WhisperLocalModel.V3TURBO.ortModel, WhisperSelectors.Hardware.HYBRID,
        )
        assertEquals("Turbo híbrido continua oferecido no SM8550", "htp-cpu", rota)
        val facts = WhisperLocalRouteFacts.collect(app, WhisperLocalModel.V3TURBO)
        assertEquals(WhisperRouteStatus.PRONTA,
            WhisperLocalRoutes.decide(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_HYBRID, facts).status)
        recibo.put("regras", JSONObject().put("rota_v2", "ENCODER_HTP")
            .put("rota_v3", "PONTA_A_PONTA").put("turbo_hibrido", rota))
        Int27Apoio.json("pja-tela-sm8550.json", recibo)
    }

    @Test(timeout = 3_600_000)
    fun arquivoQuatroModelosS1T4T6() {
        checkPja()
        val prefs = Int27Apoio.snapshotPrefs("model_api_settings", "whisper")
        val recibo = JSONObject()
        try {
            for (model in modelos) LocalAsrSettings.selectWhisperRoute(model, PreviewBlockRoute.ORT_NPU.id)
            val lote = Int27Apoio.rodarLote(
                "pja-4modelos-S1-T4-T6", modelos.map { it.offlineId },
                listOf("S1", "T4", "T6"), 2_400_000,
            )
            assertEquals("esperado 12 textos no PJA", 12, lote.textos.size)
            assertTrue("texto vazio no PJA", lote.textos.values.all { it.isNotBlank() })
            assertTrue("lote PJA não concluiu: ${lote.status}", lote.status.contains("Lote concluído"))
            recibo.put("lote", JSONObject().put("textos", lote.textos.size).put("ms", lote.duracaoMs)
                .put("pss_pico_kb", lote.pssPicoKb).put("thermal_antes", lote.thermalAntes)
                .put("thermal_depois", lote.thermalDepois).put("status", lote.status))
        } finally {
            for (p in prefs.reversed()) p.restore()
        }
        Int27Apoio.json("pja-arquivo-sm8550.json", recibo)
    }
}
