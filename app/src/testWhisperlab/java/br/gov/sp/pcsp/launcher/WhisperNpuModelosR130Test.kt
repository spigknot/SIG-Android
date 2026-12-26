package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R130/T03 — seleção e despacho com o `small` ligado, e identidade NPU.
 *
 * Prova o que a tela e o despacho passam a ter de decidir junto:
 * `small` executável (CPU ou NPU, nunca `NPU→CPU`), o modelo efetivo mandando na
 * escolha, e a identidade NPU completa exigida para a chave de sessão.
 */
class WhisperNpuModelosR130Test {

    private val admitted = true
    private val turboAusente = 0

    @Test
    fun `small entra no conjunto executavel e tem pacote por modelo`() {
        assertTrue(WhisperNpuModelos.SMALL.id in WhisperNpuModelos.EXECUTAVEIS)
        assertEquals(
            WhisperNpuModelos.SMALL,
            WhisperNpuFloatPacotes.contratoComPacote("whisper-small"),
        )
        assertNotNull(WhisperNpuFloatPacotes.contratoComPacote("whisper-tiny"))
        assertNull(
            "o turbo tem gerenciador proprio",
            WhisperNpuFloatPacotes.contratoComPacote("whisper-large-v3-turbo"),
        )
        assertNull(WhisperNpuFloatPacotes.contratoComPacote(null))
    }

    @Test
    fun `small oferece CPU ou NPU e nunca NPU para CPU`() {
        assertEquals(
            WhisperSelectors.Choice.READY,
            WhisperSelectors.choiceParaModelo(
                "whisper-small", WhisperSelectors.Hardware.NPU, admitted, turboAusente, floatPronto = true,
            ),
        )
        assertEquals(
            WhisperSelectors.Choice.DOWNLOAD,
            WhisperSelectors.choiceParaModelo(
                "whisper-small", WhisperSelectors.Hardware.NPU, admitted, turboAusente, floatPronto = false,
            ),
        )
        assertEquals(
            WhisperSelectors.Choice.ROTA_INVALIDA,
            WhisperSelectors.choiceParaModelo(
                "whisper-small", WhisperSelectors.Hardware.HYBRID, admitted, turboAusente, floatPronto = true,
            ),
        )
        assertEquals(
            WhisperSelectors.Choice.UNSUPPORTED_SOC,
            WhisperSelectors.choiceParaModelo(
                "whisper-small", WhisperSelectors.Hardware.NPU, admitted = false, turboAusente, floatPronto = true,
            ),
        )
    }

    @Test
    fun `hardware efetivo do small segue o pacote pronto`() {
        assertEquals(
            WhisperSelectors.Hardware.NPU,
            WhisperSelectors.effectiveParaModelo(
                null, admitted, "whisper-small", turboAusente, floatPronto = true,
            ),
        )
        assertEquals(
            WhisperSelectors.Hardware.CPU,
            WhisperSelectors.effectiveParaModelo(
                null, admitted, "whisper-small", turboAusente, floatPronto = false,
            ),
        )
        // Escolha híbrida salva é inválida nos menores: CPU, sem regravar.
        assertEquals(
            WhisperSelectors.Hardware.CPU,
            WhisperSelectors.effectiveParaModelo(
                WhisperSelectors.Hardware.HYBRID, admitted, "whisper-small", turboAusente, floatPronto = true,
            ),
        )
    }

    @Test
    fun `cpu explicita nao dispara oferta automatica de download`() {
        val vazio = object : WhisperNpuOferta.Armazenamento {
            override fun recusado() = false
            override fun registrarRecusa() = Unit
        }
        assertTrue(
            WhisperNpuOferta.deveOferecerAutomaticamente(vazio, WhisperNpuOferta.Situacao.AUSENTE),
        )
        assertFalse(
            WhisperNpuOferta.deveOferecerAutomaticamente(
                vazio, WhisperNpuOferta.Situacao.AUSENTE, cpuExplicita = true,
            ),
        )
        assertFalse(
            WhisperNpuOferta.deveOferecerAutomaticamente(vazio, WhisperNpuOferta.Situacao.PRONTO),
        )
    }

    @Test
    fun `identidade npu exige modelo soc versao e sha`() {
        val completa = IdentidadeNpu.de("whisper-small", "1", "ABCDEF0123456789", "sm8550")
        assertNotNull(completa)
        assertEquals("whisper-small|SM8550|v1|abcdef012345", completa!!.chave)
        assertTrue(completa.completa)

        assertNull("sha ausente nao vira chave", IdentidadeNpu.de("whisper-small", "1", "", "sm8550"))
        assertNull("sha curto nao vira chave", IdentidadeNpu.de("whisper-small", "1", "abc", "sm8550"))
        assertNull("modelo desconhecido", IdentidadeNpu.de("whisper-medium", "1", "abcdef012345", "sm8550"))
        // Versão em branco cai na versão do contrato; sem sha continua nula.
        assertNull(IdentidadeNpu.de("whisper-base", "", "", "sm8550"))
        assertEquals(
            "whisper-tiny|SM8550|v1|abcdef012345",
            IdentidadeNpu.de("whisper-tiny", null, "abcdef012345", "sm8550")!!.chave,
        )
    }

    @Test
    fun `plano de download cobre tiny base small e turbo com bytes reais`() {
        for (modelo in listOf("whisper-tiny", "whisper-base", "whisper-small", "whisper-large-v3-turbo")) {
            val plano = WhisperNpuModelos.planoDeDownload(modelo, qairtInstalado = true, bytesQairt = 0)
            val contrato = WhisperNpuModelos.contratoDe(modelo)!!
            assertEquals("$modelo: um item (sem QAIRT)", 1, plano.itens.size)
            assertEquals("$modelo: bytes do ZIP", contrato.zipBytes, plano.totalBytes)
            assertTrue("$modelo: url do objeto", plano.itens[0].url.contains(contrato.familia))
        }
        val semQairt = WhisperNpuModelos.planoDeDownload("whisper-small", qairtInstalado = false, bytesQairt = 123)
        assertEquals(2, semQairt.itens.size)
        assertEquals(
            "ZIP do modelo + QAIRT quando ausente",
            WhisperNpuModelos.SMALL.zipBytes + 123,
            semQairt.totalBytes,
        )
    }
}
