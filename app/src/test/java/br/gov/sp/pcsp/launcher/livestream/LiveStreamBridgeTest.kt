package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import br.gov.sp.pcsp.launcher.LiveSegmentTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW4 — ponte do pipeline ao vivo para o contrato (chave de lab ligada) e
 * leitura térmica por headroom.
 */
class LiveStreamBridgeTest {

    private fun seg(texto: String, t0: Long, t1: Long) = LiveSegmentTime(texto, t0, t1)

    @Test
    fun janelaFinalComSegmentosConfirmaTextoIntegral() {
        val bridge = LiveStreamBridge(generation = 3)
        val r = bridge.onWindow(
            text = "ultima palavra fim",
            segments = listOf(seg("ultima palavra fim", 0, 1900)),
            wsSample = 5000L * 16,
            weSample = 9000L * 16,
            reason = Reason.FINAL_STOP,
        )
        assertFalse(r.dropped)
        val receipt = bridge.stop()
        assertEquals(JobTerminalState.SUCCESS, receipt.terminal)
        assertEquals("ultima palavra fim", bridge.committedText())
        assertEquals(1, receipt.terminalCount)
        assertEquals("", receipt.provisionalAtExport)
    }

    @Test
    fun silencioAbsolutoNoPcmViraNoSpeechHonesto() {
        val bridge = LiveStreamBridge(generation = 1)
        val pcm = ShortArray(2000 * 16) // silêncio digital
        bridge.onWindow(
            text = "fala fim",
            segments = listOf(seg("fala fim", 0, 1900)),
            wsSample = 0L,
            weSample = 2000L * 16,
            reason = Reason.FINAL_STOP,
            pcm = pcm,
            pcmStartSample = 0L,
        )
        val receipt = bridge.stop()
        assertEquals(JobTerminalState.NO_SPEECH, receipt.terminal)
        assertEquals(0, receipt.committedWords)
        assertTrue(receipt.discardedOverSilence > 0)
    }

    @Test
    fun janelaInvalidaNaoMexeNoEstado() {
        val bridge = LiveStreamBridge(generation = 1)
        val r = bridge.onWindow(text = "x", wsSample = 1000, weSample = 1000)
        assertTrue(r.dropped)
        assertEquals(0, bridge.committer.state.committed.size)
    }

    @Test
    fun pcmForaDaJanelaNaoGeraEvidenciaNegativa() {
        val bridge = LiveStreamBridge(generation = 1)
        val pcm = ShortArray(1600)
        val r = bridge.onWindow(
            text = "ok",
            segments = listOf(seg("ok", 0, 900)),
            wsSample = 0L,
            weSample = 1000L * 16,
            pcm = pcm,
            pcmStartSample = 5000L * 16, // PCM não cobre a janela
        )
        assertFalse(r.dropped)
        assertEquals(0, bridge.committer.state.discardedOverSilence)
    }

    @Test
    fun perfilDeCadenciaEntraNoReciboComMotivo() {
        val bridge = LiveStreamBridge(generation = 1)
        val rota = LiveRouteCost(decodeMsPerWindow = 1_500L)
        val d = bridge.cadenceFor(LiveCadenceProfile.FAST, rota)
        assertEquals("route", d.adjustedBy)
        assertEquals(LiveCadenceProfile.BALANCED, d.effective)
        assertEquals(1, bridge.cadence.entries.size)
        assertEquals("route", bridge.cadence.entries[0].adjustedBy)
        assertEquals(listOf("route"), bridge.cadence.adjustReasons())
    }

    @Test
    fun headroomNoLimiarDesaceleraMesmoComPerfilRapido() {
        val quente = LiveThermalReading(thermalStatus = 0, source = "headroom", headroom = 1.02)
        assertTrue(quente.atLimit)
        val d = LiveStreamingGovernor.decide(
            requested = LiveCadenceProfile.FAST,
            route = LiveRouteCost(decodeMsPerWindow = 900L),
            thermal = quente,
        )
        assertEquals("thermal_limite", d.adjustedBy)
        assertEquals(LiveCadenceProfile.LONG, d.effective)
    }

    @Test
    fun headroomDeAvisoNaoTrocaCadencia() {
        // ASW5B §2.5 — aviso em 0,80; troca em 0,85. O aviso (0,82) NÃO troca.
        val morno = LiveThermalReading(thermalStatus = 2, source = "headroom", headroom = 0.82)
        assertFalse(morno.atLimit)
        assertTrue(morno.warn)
        val d = LiveStreamingGovernor.decide(
            requested = LiveCadenceProfile.FAST,
            route = LiveRouteCost(decodeMsPerWindow = 900L),
            thermal = morno,
        )
        assertEquals("thermal_aviso", d.adjustedBy)
        assertEquals(LiveCadenceProfile.FAST, d.effective)
    }

    @Test
    fun perfilPersistidoAusenteOuInvalidoCaiNoPadraoEquilibrado() {
        assertEquals(LiveCadenceProfile.BALANCED, LiveCadenceSettings.fromStored(null))
        assertEquals(LiveCadenceProfile.BALANCED, LiveCadenceSettings.fromStored("qualquer"))
        assertEquals(LiveCadenceProfile.LONG, LiveCadenceSettings.fromStored("LONG"))
        assertEquals("LONG", LiveCadenceSettings.toStored(LiveCadenceProfile.LONG))
        assertEquals(LiveCadenceProfile.BALANCED, LiveCadenceSettings.defaultProfile)
    }
}
