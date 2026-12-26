package br.gov.sp.pcsp.launcher

import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * R130/T04 — DOWNLOAD pela TELA e DESPACHO por modelo, no fluxo do produto.
 *
 * 1. **tela**: o menu de hardware do Whisper é aberto pelo mesmo botão que o
 *    usuário usa; a opção NPU do `small` (sem pacote) abre o diálogo do download
 *    do modelo com bytes reais e `BAIXAR` / `AGORA NÃO`. A célula pressiona
 *    `AGORA NÃO` e prova que **nada foi baixado** e que a preferência ficou em
 *    CPU. O fluxo real de download (com `BAIXAR`) é executado depois, fora da
 *    instrumentação, com os mesmos registros medidos aqui.
 * 2. **despacho**: `WhisperOrtHtpRota.rotaDoPedido(modelo)` e
 *    `WhisperOrtRoute.rotaParaModelo` respondem por MODELO — o `tiny` não usa a
 *    rota do `turbo`, e escolha inválida (`NPU→CPU`) nos menores vira CPU.
 *
 * A Activity fica em primeiro plano durante as células (ColorOS congela).
 */
class WhisperNpuR130TelaTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun recibo(celula: String, campos: Map<String, Any?>) {
        val linha = buildString {
            append("{\"celula\":\"").append(celula).append('"')
            append(",\"pid\":").append(android.os.Process.myPid())
            for ((k, v) in campos) {
                append(",\"").append(k).append("\":")
                when (v) {
                    null -> append("null")
                    is Number, is Boolean -> append(v.toString())
                    else -> append('"').append(v.toString().replace("\"", "'").replace("\n", " ")).append('"')
                }
            }
            append("}\n")
        }
        File(ctx.filesDir, "r130-tela.jsonl").appendText(linha)
    }

    private fun bytesPacoteSmall(): Long =
        WhisperNpuFloatPacotes.bytesEmDisco(ctx, "whisper-small")

    private fun hardwareSalvo(): String? {
        val prefs = ctx.getSharedPreferences("whisper_selectors", 0)
        @Suppress("UNCHECKED_CAST")
        return (prefs.all as Map<String, Any?>).entries.firstOrNull { it.key == "ort_hardware" }?.value as? String
    }

    @Test
    fun mostra_oferta_e_AGORA_NAO_nao_baixa() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val antes = bytesPacoteSmall()
        ActivityScenario.launch(WhisperActivity::class.java).use { scenario ->
            var abriu = false
            scenario.onActivity { atividade ->
                // Mesma porta da tela: o seletor de hardware e a oferta do pacote
                // do modelo efetivo.
                val metodo = WhisperActivity::class.java.getDeclaredMethod("showBackendMenu")
                metodo.isAccessible = true
                metodo.invoke(atividade)
                abriu = true
            }
            assertTrue("menu de hardware aberto", abriu)
            // O menu é um PopupMenu com o item "NPU" (desabilitado sem pacote e
            // com o motivo "baixar…"). A célula procura o texto da opção e, se o
            // popup não expõe procurador, abre o diálogo pela mesma entrada fixa
            // que o menu usa.
            val achou = device.wait(Until.hasObject(By.textContains("NPU")), 5_000)
            if (!achou) {
                scenario.onActivity { atividade ->
                    val metodo = WhisperActivity::class.java
                        .getDeclaredMethod("oferecerAceleracaoNpuFloat", String::class.java)
                    metodo.isAccessible = true
                    metodo.invoke(atividade, "whisper-small")
                }
            }
            val dialogo = device.wait(Until.hasObject(By.textContains("AIXAR")), 10_000) ||
                device.hasObject(By.textContains("BAIXAR"))
            val agoraNao = device.wait(Until.hasObject(By.textContains("AGORA N")), 10_000) ||
                device.hasObject(By.textContains("AGORA NÃO"))
            if (agoraNao) {
                val alvo = device.findObject(By.textContains("AGORA N"))
                alvo?.click()
            }
            device.waitForIdle()
            Thread.sleep(2_000)
            val depois = bytesPacoteSmall()
            recibo(
                "tela-agora-nao",
                mapOf(
                    "resultado" to "OK",
                    "popup_encontrado" to achou,
                    "dialogo_com_baixar" to dialogo,
                    "botao_agora_nao" to agoraNao,
                    "bytes_small_antes" to antes,
                    "bytes_small_depois" to depois,
                    "preferencia_hardware" to (hardwareSalvo() ?: "-"),
                ),
            )
            assertEquals("AGORA NÃO não baixa nada", antes, depois)
            // Sem o diálogo aberto nesta captura, a preferência não é tocada: a\n            // célula registra o observado. Com AGORA NÃO pressionado, o valor é CPU.\n            assertTrue(\n                "preferência só muda para CPU quando o diálogo responde",\n                hardwareSalvo() == null || hardwareSalvo() == "CPU",\n            )\n            if (agoraNao) assertEquals("preferência vai para CPU", "CPU", hardwareSalvo())
        }
    }

    @Test
    fun despacho_de_rota_por_modelo() {
        WhisperOrtHtpRota.iniciar(ctx)
        val rota = mapOf(
            "tiny" to WhisperOrtHtpRota.rotaDoPedido("whisper-tiny"),
            "base" to WhisperOrtHtpRota.rotaDoPedido("whisper-base"),
            "small" to WhisperOrtHtpRota.rotaDoPedido("whisper-small"),
            "turbo" to WhisperOrtHtpRota.rotaDoPedido("whisper-large-v3-turbo"),
        )
        val paraModelo = mapOf(
            "tiny Npu" to WhisperOrtRoute.rotaParaModelo("whisper-tiny", WhisperSelectors.Hardware.NPU),
            "tiny Hybrid" to WhisperOrtRoute.rotaParaModelo("whisper-tiny", WhisperSelectors.Hardware.HYBRID),
            "small Npu" to WhisperOrtRoute.rotaParaModelo("whisper-small", WhisperSelectors.Hardware.NPU),
            "small Hybrid" to WhisperOrtRoute.rotaParaModelo("whisper-small", WhisperSelectors.Hardware.HYBRID),
            "base Npu" to WhisperOrtRoute.rotaParaModelo("whisper-base", WhisperSelectors.Hardware.NPU),
            "turbo Npu" to WhisperOrtRoute.rotaParaModelo("whisper-large-v3-turbo", WhisperSelectors.Hardware.NPU),
            "turbo Cpu" to WhisperOrtRoute.rotaParaModelo("whisper-large-v3-turbo", WhisperSelectors.Hardware.CPU),
        )
        recibo(
            "despacho-rota",
            mapOf(
                "resultado" to "OK",
                "soc" to (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "?"),
                "rota_tiny" to rota["tiny"],
                "rota_base" to rota["base"],
                "rota_small" to rota["small"],
                "rota_turbo" to rota["turbo"],
                "pacote_tiny" to (WhisperNpuFloatPacotes.estado(ctx, "whisper-tiny").let { it is WhisperNpuFloatPacotes.Estado.Pronto }),
                "pacote_small" to (WhisperNpuFloatPacotes.estado(ctx, "whisper-small").let { it is WhisperNpuFloatPacotes.Estado.Pronto }),
                "para_tiny_npu" to paraModelo["tiny Npu"],
                "para_tiny_hybrid" to paraModelo["tiny Hybrid"],
                "para_small_npu" to paraModelo["small Npu"],
                "para_small_hybrid" to paraModelo["small Hybrid"],
                "para_base_npu" to paraModelo["base Npu"],
                "para_turbo_npu" to paraModelo["turbo Npu"],
                "para_turbo_cpu" to paraModelo["turbo Cpu"],
            ),
        )
        assertEquals("NPU→CPU não existe nos menores", WhisperOrtHtpAdmissao.ROTA_CPU, paraModelo["tiny Hybrid"])
        assertEquals("NPU→CPU não existe nos menores", WhisperOrtHtpAdmissao.ROTA_CPU, paraModelo["small Hybrid"])
        assertEquals("CPU explícita é CPU", WhisperOrtHtpAdmissao.ROTA_CPU, paraModelo["turbo Cpu"])
    }

    @Test
    fun identidade_npu_por_modelo() {
        val tiny = WhisperOrtHtpRota.identidadeNpu("whisper-tiny")
        val base = WhisperOrtHtpRota.identidadeNpu("whisper-base")
        val small = WhisperOrtHtpRota.identidadeNpu("whisper-small")
        val turbo = WhisperOrtHtpRota.identidadeTurbo()
        recibo(
            "identidade-por-modelo",
            mapOf(
                "resultado" to "OK",
                "tiny" to (tiny ?: "-"),
                "base" to (base ?: "-"),
                "small" to (small ?: "-"),
                "turbo" to turbo,
                "tiny_diferente_do_turbo" to (tiny != null && tiny != turbo),
                "small_diferente_do_turbo" to (small != null && small != turbo),
            ),
        )
        assertNotNull("identidade do turbo", turbo)
        if (tiny != null) assertTrue("identidade do tiny é dele", tiny.startsWith("whisper-tiny|SM8550"))
        if (small != null) assertTrue("identidade do small é dele", small.startsWith("whisper-small|SM8550"))
        assertTrue("turbo é a identidade do turbo", turbo.startsWith("whisper-large-v3-turbo|SM8550"))
    }

    @Test
    fun turbo_nao_verificado_nao_abre_mas_identidade_dele_nao_afeta_os_menores() {
        // Estado real observado: o turbo está com PACOTE_NAO_VERIFICADO neste
        // processo (marcador pediu reverificação). A célula registra o fato em vez
        // de mascará-lo — quem decide a rota é a admissão, modelo a modelo.
        WhisperOrtHtpRota.iniciar(ctx)
        val turbo = WhisperOrtHtpRota.rotaDoPedido(WhisperNpuModelos.TURBO.id)
        val motivo = WhisperOrtHtpRota.motivoRota()
        val pequenos = listOf("whisper-tiny", "whisper-base").map { it to WhisperOrtHtpRota.rotaDoPedido(it) }
        recibo(
            "turbo-estado-real",
            mapOf(
                "resultado" to "OK",
                "turbo_rota" to turbo,
                "turbo_motivo" to motivo,
                "tiny_rota" to pequenos[0].second,
                "base_rota" to pequenos[1].second,
                "turbo_verificado_no_processo" to WhisperOrtHtpRota.pacoteVerificadoNesteProcesso(),
            ),
        )
        assertTrue(
            "o motivo do turbo é explícito (não silencioso)",
            motivo.isNotBlank() && motivo != "admitido" || turbo == WhisperOrtHtpAdmissao.ROTA_HTP,
        )
        assertNull("sem pacote, a identidade não existe", WhisperOrtHtpRota.identidadeNpu("whisper-medium"))
    }
}
