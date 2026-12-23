package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ASW7D §4 — instrumentos da bancada: seleção do asw6b-coleta, fim pelo
 * evento, reset do driver estático, abertura sem cenário e cenário clearAll.
 */
class Asw7dLabDriverTest {

    @Test
    fun coletaSelecionaModeloRotaEHardwarePorExtraComDefaultIntacto() {
        // Default: Large V3 Turbo × ORT × NPU, exatamente como antes.
        val (padrao, erroPadrao) = Asw6bLabColeta.selecaoDeExtras(null, null, null)
        assertEquals(null, erroPadrao)
        assertEquals(WhisperOrtModelCatalog.MODEL, padrao!!.model)
        assertEquals(Asw6bLabColeta.ROUTE_ORT, padrao.route)
        assertEquals(WhisperSelectors.Hardware.NPU, padrao.hardware)

        // Escolhas explícitas dos alvos do P8: Tiny × CPU, Small × NPU, Turbo × HYBRID.
        val (tinyCpu, e1) = Asw6bLabColeta.selecaoDeExtras("tiny", "ort", "CPU")
        assertEquals(null, e1)
        assertEquals(WhisperOrtModelCatalog.MODEL_TINY, tinyCpu!!.model)
        assertEquals(WhisperSelectors.Hardware.CPU, tinyCpu.hardware)
        val (smallNpu, e2) = Asw6bLabColeta.selecaoDeExtras("small", null, "NPU")
        assertEquals(null, e2)
        assertEquals(WhisperOrtModelCatalog.MODEL_SMALL, smallNpu!!.model)
        assertEquals(WhisperSelectors.Hardware.NPU, smallNpu.hardware)
        val (turboHybrid, e3) = Asw6bLabColeta.selecaoDeExtras("v3Turbo", "ORT", "HYBRID")
        assertEquals(null, e3)
        assertEquals(WhisperOrtModelCatalog.MODEL, turboHybrid!!.model)
        assertEquals(WhisperSelectors.Hardware.HYBRID, turboHybrid.hardware)

        // Nada de fallback silencioso: desconhecidos/rota fora do ORT = erro.
        val (ruimModelo, e4) = Asw6bLabColeta.selecaoDeExtras("nemotron", "ort", "NPU")
        assertEquals(null, ruimModelo)
        assertTrue(e4!!.startsWith("modelo_invalido:"))
        val (ruimRota, e5) = Asw6bLabColeta.selecaoDeExtras("tiny", "cpp", "NPU")
        assertEquals(null, ruimRota)
        assertEquals("rota_nao_suportada_na_coleta:cpp", e5)
        val (ruimHw, e6) = Asw6bLabColeta.selecaoDeExtras("tiny", "ort", "TPU")
        assertEquals(null, ruimHw)
        assertTrue(e6!!.startsWith("hardware_invalido:"))

        // O mesmo default chega ao LiveSelection (sem troca de rota).
        val sel = Asw6bLabColeta.selecao(Asw6bLabColeta.Opcoes())
        assertEquals(WhisperOrtModelCatalog.MODEL, sel.model)
        assertEquals(WhisperSelectors.Hardware.NPU, sel.hardware)
        assertEquals("pt", sel.language)
    }

    @Test
    fun telaSemCenarioNaoIniciaEScenarioExplicitoExecuta() {
        assertFalse(LabScenarioGate.deveExecutar(null))
        assertFalse(LabScenarioGate.deveExecutar(""))
        assertFalse(LabScenarioGate.deveExecutar("   "))
        assertTrue(LabScenarioGate.deveExecutar("s13"))
        assertTrue(LabScenarioGate.deveExecutar("asw7d-clear-cache"))
        val root = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val src = File(root, "java/br/gov/sp/pcsp/launcher/WhisperLabActivity.kt").readText()
        assertFalse("o default s1 sumiu", src.contains("getStringExtra(\"scenario\") ?: \"s1\""))
        assertTrue(src.contains("if (LabScenarioGate.deveExecutar(scenario))"))
        assertTrue(src.contains("WhisperLabDrive.reset()"))
    }

    @Test
    fun fimDoLabPorEventoENaoPorPrefixoDoStatus() {
        assertTrue(LabScenarioGate.encerrarPorEvento(listOf("preview_final_completo")))
        assertTrue(LabScenarioGate.encerrarPorEvento(listOf("live_stream_terminal")))
        assertFalse(LabScenarioGate.encerrarPorEvento(listOf("live_stream_pass")))
        // ASW7E4 §2.2 — no Streaming emulado o fim é só o preview_final_completo
        // (T2); o modo antigo mantém os dois eventos.
        assertEquals("preview_final_completo", LabScenarioGate.eventosDeFim(true))
        assertEquals("preview_final_completo|live_stream_terminal", LabScenarioGate.eventosDeFim(false))
        val root = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val activity = File(root, "java/br/gov/sp/pcsp/launcher/WhisperLabActivity.kt").readText()
        val drive = File(root, "java/br/gov/sp/pcsp/launcher/WhisperLabDrive.kt").readText()
        assertTrue(drive.contains("finishOnLogEvent"))
        assertTrue(drive.contains("event_verdict"))
        assertTrue(activity.contains("LabScenarioGate.eventosDeFim("))
        assertTrue("live-ort não usa mais o prefixo do status", activity.contains("WhisperLabDrive.finishOnStatusPrefix = null"))
    }

    @Test
    fun falhaDeIoSoDoBlocoComContagemPorBlocoEReset() {
        WhisperLabDrive.reset()
        WhisperLabDrive.active = true
        WhisperLabDrive.blocoIoFalhaIndex = 1
        WhisperLabDrive.blocoIoFalhaVezes = 2
        assertFalse("bloco 0 não falha", WhisperLabSeams.falhaLeituraBloco(0))
        assertTrue("bloco 1, 1ª tentativa falha", WhisperLabSeams.falhaLeituraBloco(1))
        assertTrue("bloco 1, 2ª tentativa falha (uma retentativa)", WhisperLabSeams.falhaLeituraBloco(1))
        assertFalse("bloco 1, 3ª tentativa não falha", WhisperLabSeams.falhaLeituraBloco(1))
        assertFalse("bloco 2 não herda a falha", WhisperLabSeams.falhaLeituraBloco(2))
        WhisperLabDrive.reset()
        assertFalse("driver inativo não injeta", WhisperLabSeams.falhaLeituraBloco(1))
        assertFalse(WhisperLabDrive.active)
        assertFalse(WhisperLabDrive.blocoIoFalhaIndex != -1)
    }

    @Test
    fun cenarioClearAllExisteEUsaOMesmoAppCacheManager() {
        val root = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val src = File(root, "java/br/gov/sp/pcsp/launcher/WhisperLabActivity.kt").readText()
        assertTrue(src.contains("\"asw7d-clear-cache\" -> scenarioAsw7dClearCache()"))
        assertTrue(src.contains("AppCacheManager.clearAll(applicationContext)"))
        assertTrue(src.contains("WhisperSessionAudio.open(cacheDir, sessao)"))
        assertTrue(src.contains("wav_sumiu"))
        assertTrue(src.contains("dir_sumiu"))
    }
}
