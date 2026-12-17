package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5B §2.6 — **disponibilidade de perfil sem benchmark**.
 *
 * Defeito da ASW5 §1.6: a disponibilidade dos perfis dependia só do benchmark de
 * streaming persistido. O diretório estava vazio no aparelho, o custo caía em
 * `0 ms` ("sem benchmark") e **nenhum** perfil ficava indisponível — o "Rápido"
 * nunca aparecia indisponível, mesmo com `small` NPU ativo.
 *
 * Regra corrigida ([LiveRouteReferenceCost]): benchmark medido manda; sem ele,
 * vale a referência versionada por rota/modelo (R1 da ASW3C/ASW3D; `small` NPU
 * ~2,7 s em 12 s da ASW3C); rota fora da tabela = `NAO_MEDIDO` declarado.
 */
class LiveRouteReferenceCostTest {

    @Test
    fun smallNpuAtivoDeixaORapidoIndisponivelComMotivoEOrigem() {
        val rota = LiveRouteReferenceCost.resolve(modelLabel = "small", hardware = "NPU")
        assertEquals(LiveRouteReferenceCost.SMALL_NPU.decodeMsPerWindow, rota.decodeMsPerWindow)
        assertTrue("origem declarada", rota.source.contains("ASW3C"))
        assertTrue("tabela versionada", rota.source.contains(LiveRouteReferenceCost.VERSION))

        val opcoes = LiveStreamingGovernor.options(rota)
        val rapido = opcoes.first { it.profile == LiveCadenceProfile.FAST }
        assertFalse("Rápido indisponível", rapido.available)
        assertTrue("motivo com os dois números", rapido.reason.contains("2700") && rapido.reason.contains("1250"))
        // A UI nunca esconde o perfil: ele aparece com o motivo.
        assertEquals(3, opcoes.size)
        assertTrue(opcoes.none { it.available })
    }

    @Test
    fun rotaR1MantemOsTresPerfisDisponiveis() {
        val rota = LiveRouteReferenceCost.resolve(modelLabel = "base", hardware = "CPU")
        assertEquals(LiveRouteReferenceCost.R1.decodeMsPerWindow, rota.decodeMsPerWindow)
        assertTrue(rota.source.contains("ASW3C/ASW3D"))
        assertTrue(LiveStreamingGovernor.options(rota).all { it.available })
        assertTrue(LiveStreamingGovernor.supported(LiveCadenceProfile.FAST, rota))
    }

    @Test
    fun modeloForaDaTabelaFicaNaoMedidoSemEsconderPerfil() {
        // `v3Turbo` NÃO tem número medido nesta rota: não se inventa custo.
        val turbo = LiveRouteReferenceCost.resolve(modelLabel = "v3Turbo", hardware = "GPU")
        assertEquals(0L, turbo.decodeMsPerWindow)
        assertEquals("NAO_MEDIDO", turbo.source)
        assertTrue(LiveStreamingGovernor.options(turbo).all { it.available })

        val desconhecido = LiveRouteReferenceCost.resolve(modelLabel = "modelo-novo", hardware = "GPU")
        assertEquals(0L, desconhecido.decodeMsPerWindow)
        assertEquals("NAO_MEDIDO", desconhecido.source)
        assertTrue(LiveStreamingGovernor.options(desconhecido).all { it.available })

        val semModelo = LiveRouteReferenceCost.resolve(modelLabel = null, hardware = "NPU")
        assertEquals("NAO_MEDIDO", semModelo.source)
    }

    @Test
    fun benchmarkMedidoSubstituiAReferencia() {
        val rota = LiveRouteReferenceCost.resolve(
            modelLabel = "small",
            hardware = "NPU",
            benchmarkMs = 1_100L,
            benchmarkSource = "small-npu-ort (BALANCED)",
        )
        assertEquals(1_100L, rota.decodeMsPerWindow)
        assertTrue(rota.source.startsWith("benchmark"))
        assertTrue(rota.source.contains("small-npu-ort"))
        // Com o número medido, o Rápido volta a caber.
        assertTrue(LiveStreamingGovernor.supported(LiveCadenceProfile.FAST, rota))
    }

    @Test
    fun entradaDaTabelaDeclaraJanelaEOrigem() {
        assertEquals(12L, LiveRouteReferenceCost.R1.windowSeconds)
        assertEquals(12L, LiveRouteReferenceCost.SMALL_NPU.windowSeconds)
        assertTrue(LiveRouteReferenceCost.R1.origin.contains("ASW3C/ASW3D"))
        assertTrue(LiveRouteReferenceCost.SMALL_NPU.origin.contains("ASW3C"))
        // Duas entradas medidas, nenhuma inventada.
        assertEquals(2, listOf(LiveRouteReferenceCost.R1, LiveRouteReferenceCost.SMALL_NPU).size)
    }
}
