package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW4 — perfis de cadência, disponibilidade por rota e proteção térmica
 * acima da escolha do usuário (ESPEC §4).
 */
class LiveStreamingGovernorTest {

    private val rotaRapida = LiveRouteCost(decodeMsPerWindow = 900L, source = "R1 12s ≈ 1,1 s")
    private val rotaTinyCpu = LiveRouteCost(decodeMsPerWindow = 1_500L, source = "tiny CPU")
    private val rotaSmallNpu = LiveRouteCost(decodeMsPerWindow = 2_700L, source = "Small NPU")

    @Test
    fun perfisTemNomeHumanoEAjudaComConsequencia() {
        assertEquals("Rápido — sessões curtas", LiveCadenceProfile.FAST.title)
        assertEquals("Equilibrado — ~5 min", LiveCadenceProfile.BALANCED.title)
        assertEquals("Longo — até ~10 min, menos preciso", LiveCadenceProfile.LONG.title)
        assertTrue(LiveCadenceProfile.LONG.help.contains("erra mais"))
        assertTrue(LiveCadenceProfile.FAST.help.contains("aquece antes"))
    }

    @Test
    fun padraoDeFabricaEhEquilibradoProvisorio() {
        assertEquals(LiveCadenceProfile.BALANCED, LiveCadenceProfile.DEFAULT)
    }

    @Test
    fun disponibilidadeEEditadaPorRotaComMotivo() {
        // Rota com decode de 1,5 s: FAST (1,25 s) não cabe; os demais cabem.
        val opcoes = LiveStreamingGovernor.options(rotaTinyCpu)
        assertFalse(opcoes.first { it.profile == LiveCadenceProfile.FAST }.available)
        assertTrue(opcoes.first { it.profile == LiveCadenceProfile.BALANCED }.available)
        assertTrue(opcoes.first { it.profile == LiveCadenceProfile.LONG }.available)
        assertTrue(opcoes.first { it.profile == LiveCadenceProfile.FAST }.reason.contains("não cabe"))
    }

    @Test
    fun rotaSemNenhumPassoComportadoDeclaraIndisponibilidade() {
        // Small NPU medido em ~2,7 s: nenhum perfil (até 2,5 s) cabe — nada é trocado em silêncio.
        val opcoes = LiveStreamingGovernor.options(rotaSmallNpu)
        assertTrue(opcoes.none { it.available })
        val decisao = LiveStreamingGovernor.decide(LiveCadenceProfile.LONG, rotaSmallNpu)
        assertEquals("route", decisao.adjustedBy)
        assertTrue(decisao.reason.contains("nenhum perfil"))
    }

    @Test
    fun perfilIncompativelAjustaComMotivoRoute() {
        val decisao = LiveStreamingGovernor.decide(
            requested = LiveCadenceProfile.FAST,
            route = rotaTinyCpu,
        )
        assertEquals("route", decisao.adjustedBy)
        assertEquals(LiveCadenceProfile.BALANCED, decisao.effective)
        assertTrue(decisao.reason.contains("rota não comporta"))
    }

    @Test
    fun rotaRapidaMantemPerfilPedido() {
        val decisao = LiveStreamingGovernor.decide(LiveCadenceProfile.FAST, rotaRapida)
        assertEquals(LiveCadenceProfile.FAST, decisao.effective)
        assertNull(decisao.adjustedBy)
        assertEquals(LiveCadenceProfile.FAST.stepMs, decisao.stepMs)
    }

    @Test
    fun protecaoTermicaFicaAcimaDoPerfilDoUsuario() {
        val quente = LiveThermalReading(skinC = 47.0, thermalStatus = 4, source = "sensor")
        val decisao = LiveStreamingGovernor.decide(
            requested = LiveCadenceProfile.FAST,
            route = rotaRapida,
            thermal = quente,
        )
        assertEquals("thermal_limite", decisao.adjustedBy)
        assertEquals(LiveCadenceProfile.LONG, decisao.effective)
        assertTrue(decisao.reason.contains("proteção acima do perfil"))
    }

    @Test
    fun statusSeveroDesaceleraEquilibradoParaG2() {
        val severo = LiveThermalReading(skinC = null, thermalStatus = LIVE_THERMAL_STATUS_SEVERE, source = "status")
        val decisao = LiveStreamingGovernor.decide(
            requested = LiveCadenceProfile.BALANCED,
            route = rotaRapida,
            thermal = severo,
            adaptiveStepMs = 1_050L,
        )
        // ASW4B — Equilibrado é o "governador G0→G2": o passo adaptativo (G0)
        // cede ao G2 (1,75 s) sob proteção, sem ir ao G3.
        assertEquals("thermal_limite", decisao.adjustedBy)
        assertEquals(LiveCadenceProfile.BALANCED, decisao.effective)
        assertEquals(LiveCadenceProfile.BALANCED.stepMs, decisao.stepMs)
        assertFalse(decisao.adaptive)
    }

    @Test
    fun equilibradoSemTermicaUsaPassoAdaptativoG0() {
        val decisao = LiveStreamingGovernor.decide(
            requested = LiveCadenceProfile.BALANCED,
            route = rotaRapida,
            adaptiveStepMs = 1_250L,
        )
        assertTrue(decisao.adaptive)
        assertEquals(1_250L, decisao.stepMs)
        assertNull(decisao.adjustedBy)
    }

    @Test
    fun avisoTermicoNaoTrocaCadenciaMasEntraNoRecibo() {
        val morno = LiveThermalReading(skinC = 45.6, thermalStatus = 2, source = "sensor")
        val decisao = LiveStreamingGovernor.decide(
            requested = LiveCadenceProfile.FAST,
            route = rotaRapida,
            thermal = morno,
        )
        assertEquals("thermal_aviso", decisao.adjustedBy)
        assertEquals(LiveCadenceProfile.FAST, decisao.effective)
    }

    @Test
    fun leituraIndisponivelNuncaEhSilenciosa() {
        val leitura = LiveThermalReading.unavailable()
        assertEquals("NONE", leitura.source)
        assertFalse(leitura.atLimit)
        assertFalse(leitura.warn)
        val decisao = LiveStreamingGovernor.decide(LiveCadenceProfile.BALANCED, rotaRapida, leitura)
        assertEquals("NONE", decisao.thermal.source)
    }

    @Test
    fun reciboRegistraPerfilPedidoCadenciaEfetivaEMotivoPorPassada() {
        val ledger = LiveCadenceLedger()
        ledger.record(0, LiveStreamingGovernor.decide(LiveCadenceProfile.FAST, rotaRapida))
        ledger.record(
            1,
            LiveStreamingGovernor.decide(
                LiveCadenceProfile.FAST,
                rotaRapida,
                LiveThermalReading(skinC = 46.6, thermalStatus = 3, source = "sensor"),
            ),
        )
        assertEquals(2, ledger.entries.size)
        assertEquals("FAST", ledger.entries[0].profile)
        assertEquals("LONG", ledger.entries[1].profile)
        assertEquals(listOf("thermal_limite"), ledger.adjustReasons())
        assertEquals(46.6, ledger.entries[1].skinC!!, 1e-9)
        assertEquals(3, ledger.entries[1].thermalStatus)
    }

    @Test
    fun limiteDePeleDoPja110Eh465() {
        assertEquals(46.5, LIVE_SKIN_LIMIT_C, 1e-9)
        assertTrue(LiveThermalReading(skinC = 46.5).atLimit)
        assertFalse(LiveThermalReading(skinC = 46.4).atLimit)
    }
}
