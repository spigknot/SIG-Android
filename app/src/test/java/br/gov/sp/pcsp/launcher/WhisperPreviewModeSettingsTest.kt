package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7A §2.1 + ADENDOS ASW7D-01/02 — preferência do modo "Streaming emulado":
 * chave existente, default true, texto de ajuda fiel (pausa + teto/Parar/fim) e
 * visibilidade por modelo local Whisper.
 */
class WhisperPreviewModeSettingsTest {

    @Test
    fun chaveNovaComDefaultTrue() {
        assertEquals("live_preview_blocks_enabled", WhisperPreviewModeSettings.KEY)
        assertEquals("whisper", WhisperPreviewModeSettings.PREF_NAME)
        assertTrue(WhisperPreviewModeSettings.DEFAULT)
        assertTrue(WhisperPreviewModeSettings.enabled(null))
        assertFalse(WhisperPreviewModeSettings.enabled(false))
        assertTrue(WhisperPreviewModeSettings.enabled(true))
    }

    @Test
    fun ajudaContemOTextoPedidoEQualificaOsOutrosFechamentos() {
        val h = WhisperPreviewModeSettings.HELP
        assertTrue(h.contains("a tela mostra a fala como prévia; o texto final de cada trecho chega na pausa seguinte"))
        assertTrue(h.contains("teto de 20 s"))
        assertTrue(h.contains("Parar"))
        assertTrue(h.contains("fim do áudio"))
    }

    @Test
    fun apareceSoComWhisperLocalSelecionado() {
        for (m in listOf("tiny", "base", "small", "v3Turbo", "modelo-custom.bin")) {
            assertTrue("deve aparecer para $m", WhisperPreviewModeSettings.shouldShow(m))
        }
        assertFalse(WhisperPreviewModeSettings.shouldShow(null))
        assertFalse(WhisperPreviewModeSettings.shouldShow("  "))
        assertEquals("Streaming emulado", WhisperPreviewModeSettings.LABEL)
    }
}
