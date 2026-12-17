package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5C §2.2 — **custo de referência por rota e modelo**.
 *
 * A tabela da ASW5B errava a rota principal: associava `R1` a `tiny`/`base` com
 * 900 ms ("arquivo de 12 s, CPU") e deixava `v3Turbo` como `NAO_MEDIDO`. No
 * PJA110 o R1 é o `whisper-large-v3-turbo` na **NPU W8A16**: máximo de 1 131 ms
 * em 12 s (ASW3B, 16 posições); `small` NPU: máximo de 2 693 ms em 12 s
 * (ASW3C). `tiny`/`base` não têm custo por janela medido (`NAO_MEDIDO`); R2
 * HYBRID só entra declarado como parcial.
 */
class LiveRouteReferenceCostTest {

    @Test
    fun r1TurboNpuMantemOsTresPerfisDisponiveis() {
        val rota = LiveRouteReferenceCost.resolve(modelLabel = "v3Turbo", hardware = "NPU")
        assertEquals(1_131L, rota.decodeMsPerWindow)
        assertTrue("origem declarada (ASW3B)", rota.source.contains("ASW3B"))
        assertTrue("mediana da ASW3C como informação", rota.source.contains("826"))
        assertTrue("tabela versionada", rota.source.contains(LiveRouteReferenceCost.VERSION))
        assertTrue(LiveRouteReferenceCost.VERSION.startsWith("asw3b-asw3c/"))

        val opcoes = LiveStreamingGovernor.options(rota)
        assertEquals(3, opcoes.size)
        assertTrue("1 131 ms cabe nos três passos", opcoes.all { it.available })
        assertTrue(LiveStreamingGovernor.supported(LiveCadenceProfile.FAST, rota))
        assertTrue(LiveStreamingGovernor.supported(LiveCadenceProfile.BALANCED, rota))
        assertTrue(LiveStreamingGovernor.supported(LiveCadenceProfile.LONG, rota))
    }

    @Test
    fun r1AceitaOsRotulosDoCatalogoOrt() {
        // O catálogo ORT e os relatórios usam o nome completo; o seletor usa o curto.
        assertEquals(
            LiveRouteReferenceCost.R1,
            LiveRouteReferenceCost.entryFor("whisper-large-v3-turbo", "NPU W8A16"),
        )
        assertEquals(
            LiveRouteReferenceCost.R1,
            LiveRouteReferenceCost.entryFor("large-v3-turbo", "HTP"),
        )
        assertEquals(
            LiveRouteReferenceCost.SMALL_NPU,
            LiveRouteReferenceCost.entryFor("whisper-small", "NPU"),
        )
    }

    @Test
    fun smallNpuAtivoDeixaORapidoIndisponivelComMotivoEOrigem() {
        val rota = LiveRouteReferenceCost.resolve(modelLabel = "small", hardware = "NPU")
        assertEquals(2_693L, rota.decodeMsPerWindow)
        assertTrue("origem declarada", rota.source.contains("ASW3C"))
        assertTrue("tabela versionada", rota.source.contains(LiveRouteReferenceCost.VERSION))

        val opcoes = LiveStreamingGovernor.options(rota)
        val rapido = opcoes.first { it.profile == LiveCadenceProfile.FAST }
        assertFalse("Rápido indisponível", rapido.available)
        assertTrue("motivo com os dois números", rapido.reason.contains("2693") && rapido.reason.contains("1250"))
        // A UI nunca esconde o perfil: ele aparece com o motivo.
        assertEquals(3, opcoes.size)
        assertTrue(opcoes.none { it.available })
    }

    @Test
    fun r2HybridSoValeComoParcial() {
        val rota = LiveRouteReferenceCost.resolve(modelLabel = "v3Turbo", hardware = "HYBRID")
        assertEquals(1_598L, rota.decodeMsPerWindow)
        assertTrue("declarado parcial", rota.source.contains("parcial", ignoreCase = true))
        assertTrue("origem ASW3B", rota.source.contains("ASW3B"))
        assertEquals(1_598L, LiveRouteReferenceCost.R2_HYBRID.decodeMsPerWindow)
        assertTrue(LiveRouteReferenceCost.R2_HYBRID.partial)
        // 1 598 ms cabe no Equilibrado/Longo mas não no Rápido.
        assertFalse(LiveStreamingGovernor.supported(LiveCadenceProfile.FAST, rota))
        assertTrue(LiveStreamingGovernor.supported(LiveCadenceProfile.BALANCED, rota))
    }

    @Test
    fun tinyBaseETurboCpuFicamNaoMedidoSemNumero() {
        // `tiny`/`base` não têm custo por janela medido nestas rotas.
        for (modelo in listOf("tiny", "base")) {
            for (hw in listOf("CPU", "NPU", "HYBRID")) {
                val rota = LiveRouteReferenceCost.resolve(modelLabel = modelo, hardware = hw)
                assertEquals("$modelo/$hw", 0L, rota.decodeMsPerWindow)
                assertEquals("NAO_MEDIDO", rota.source)
                assertTrue(LiveStreamingGovernor.options(rota).all { it.available })
                assertNull(LiveRouteReferenceCost.entryFor(modelo, hw))
            }
        }
        val turboCpu = LiveRouteReferenceCost.resolve(modelLabel = "v3Turbo", hardware = "CPU")
        assertEquals(0L, turboCpu.decodeMsPerWindow)
        assertEquals("NAO_MEDIDO", turboCpu.source)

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
            modelLabel = "v3Turbo",
            hardware = "NPU",
            benchmarkMs = 1_100L,
            benchmarkSource = "v3Turbo-npu-ort (BALANCED)",
        )
        assertEquals(1_100L, rota.decodeMsPerWindow)
        assertTrue(rota.source.startsWith("benchmark"))
        assertTrue(rota.source.contains("v3Turbo-npu-ort"))
        // Com o número medido, o Rápido volta a caber.
        assertTrue(LiveStreamingGovernor.supported(LiveCadenceProfile.FAST, rota))
    }

    @Test
    fun entradaDaTabelaDeclaraJanelaEOrigem() {
        assertEquals(12L, LiveRouteReferenceCost.R1.windowSeconds)
        assertEquals(12L, LiveRouteReferenceCost.SMALL_NPU.windowSeconds)
        assertEquals(12L, LiveRouteReferenceCost.R2_HYBRID.windowSeconds)
        assertEquals(1_131L, LiveRouteReferenceCost.R1.decodeMsPerWindow)
        assertEquals(2_693L, LiveRouteReferenceCost.SMALL_NPU.decodeMsPerWindow)
        assertEquals(1_598L, LiveRouteReferenceCost.R2_HYBRID.decodeMsPerWindow)
        assertTrue(LiveRouteReferenceCost.R1.origin.contains("ASW3B"))
        assertTrue(LiveRouteReferenceCost.R1.origin.contains("NPU"))
        assertTrue(LiveRouteReferenceCost.SMALL_NPU.origin.contains("ASW3C"))
        assertTrue(LiveRouteReferenceCost.R2_HYBRID.origin.contains("PARCIAL"))
        assertEquals("asw3b-asw3c/2", LiveRouteReferenceCost.VERSION)
        assertNotNull(LiveRouteReferenceCost.entryFor("v3Turbo", "NPU"))
    }
}
