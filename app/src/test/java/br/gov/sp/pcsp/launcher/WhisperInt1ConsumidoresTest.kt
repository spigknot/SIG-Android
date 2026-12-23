package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-1 §3.2 — consumidores que precisam de guarda imediata para o ID do
 * Whisper: o motor de produto recusa com mensagem clara (até a INT-2) e o
 * refinamento nunca envia um `local.*` para a rede.
 */
class WhisperInt1ConsumidoresTest {

    @Test
    fun motoresRecusamWhisperComMensagemClaraAteAInt2() {
        val recusa = LocalAsrEngines.refusalFor(LocalAsrCatalog.WHISPER_TINY_ID)
        assertNotNull(recusa)
        assertTrue(recusa!!.contains("Whisper"))
        assertTrue(recusa.contains("INT-2"))
        assertTrue(recusa.contains(LocalAsrCatalog.WHISPER_TINY_ID))
        assertNotNull(LocalAsrEngines.refusalFor(LocalAsrCatalog.WHISPER_V3TURBO_STREAM_ID))
        assertNull(LocalAsrEngines.refusalFor(LocalAsrCatalog.TAGARELA_ID))
        assertNull(LocalAsrEngines.refusalFor(null))
        // Nesta rodada não há pacote de modelo Whisper no host/instalador.
        assertTrue(LocalAsrHost.packagesForModel(LocalAsrCatalog.WHISPER_TINY_ID).isEmpty())
        assertTrue(LocalAsrHost.packagesForModel(LocalAsrCatalog.WHISPER_V3TURBO_STREAM_ID).isEmpty())
    }

    @Test
    fun refinamentoDeLocalDesconhecidoNuncaVaiParaRest() {
        val result = refinementRoute(
            "local.desconhecido",
            offline = { "offline:$it" },
            rest = { error("não pode chamar rede") },
        )
        assertEquals("offline:local.desconhecido", result)
        val whisper = refinementRoute(
            LocalAsrCatalog.WHISPER_TINY_STREAM_ID,
            offline = { "offline:$it" },
            rest = { error("não pode chamar rede") },
        )
        assertEquals("offline:${LocalAsrCatalog.WHISPER_TINY_STREAM_ID}", whisper)
    }

    @Test
    fun localDesconhecidoNuncaExigeRede() {
        assertFalse(SttControlPolicy.requiresNetwork(LocalAsrCatalog.Kind.UNKNOWN_LOCAL))
        assertFalse(SttControlPolicy.requiresNetwork(LocalAsrCatalog.Kind.DEVICE_OFFLINE))
        assertFalse(SttControlPolicy.requiresNetwork(LocalAsrCatalog.Kind.DEVICE_STREAM))
        assertTrue(SttControlPolicy.requiresNetwork(LocalAsrCatalog.Kind.API))
        assertTrue(SttControlPolicy.requiresNetwork(LocalAsrCatalog.Kind.SERVER))
    }
}
