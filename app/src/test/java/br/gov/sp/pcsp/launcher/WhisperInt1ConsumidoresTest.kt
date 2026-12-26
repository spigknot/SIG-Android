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
    fun motoresAceitamWhisperComATravaLigadaERecusamComParametroFalse() {
        // INT-4B §4: trava ligada no produto; o parâmetro false mantém a
        // recusa clara da INT-1 (usada por telas que ainda escondem a rota).
        assertNull(LocalAsrEngines.refusalFor(LocalAsrCatalog.WHISPER_TINY_ID))
        assertNull(LocalAsrEngines.refusalFor(LocalAsrCatalog.WHISPER_V3TURBO_STREAM_ID))
        val recusa = LocalAsrEngines.refusalFor(
            LocalAsrCatalog.WHISPER_TINY_ID, whisperEnabled = false,
        )
        assertNotNull(recusa)
        assertTrue(recusa!!.contains("Whisper"))
        assertTrue(recusa.contains("INT-2"))
        assertTrue(recusa.contains(LocalAsrCatalog.WHISPER_TINY_ID))
        val recusaStream = LocalAsrEngines.refusalFor(
            LocalAsrCatalog.WHISPER_V3TURBO_STREAM_ID, whisperEnabled = false,
        )
        assertNotNull(recusaStream)
        assertNull(LocalAsrEngines.refusalFor(LocalAsrCatalog.TAGARELA_ID))
        assertNull(LocalAsrEngines.refusalFor(null))
        // O instalador legado do host não é o caminho do Whisper (INT-4A usa
        // WhisperLocalAndroid); continua sem pacote aqui.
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
