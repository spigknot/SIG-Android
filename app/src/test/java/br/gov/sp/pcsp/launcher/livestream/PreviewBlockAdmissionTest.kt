package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7A2 §2.2 — admissão por rota: os 16 pares modelo × rota, critério de
 * custo, motivo/fonte e os dois medidos (ORT NPU Turbo disponível; whisper.cpp
 * Turbo 68,31 s indisponível). Mutante obrigatório: admissão que ignora o
 * custo é detectada.
 */
class PreviewBlockAdmissionTest {

    @Test
    fun matrizCompletaDos16Pares() {
        val all = PreviewBlockRouteAdmission.allDecisions()
        assertEquals(16, all.size)
        val disponiveis = all.filter { it.available }
        assertEquals("só 1 par disponível", 1, disponiveis.size)
        val npuTurbo = disponiveis[0]
        assertEquals(PreviewBlockModel.LARGE_V3_TURBO, npuTurbo.model)
        assertEquals(PreviewBlockRoute.ORT_NPU, npuTurbo.route)
        assertEquals(PreviewBlockAdmissionStatus.DISPONIVEL, npuTurbo.status)
        assertEquals("bloco de 20 s custa 1,553 s nesta rota", npuTurbo.reason)
        assertTrue(npuTurbo.source!!.contains("ASW6B5 §5"))
        assertEquals(1.553, npuTurbo.cost20sMaxS!!, 0.0)

        val cppTurbo = all.first {
            it.model == PreviewBlockModel.LARGE_V3_TURBO && it.route == PreviewBlockRoute.WHISPER_CPP
        }
        assertEquals(PreviewBlockAdmissionStatus.INDISPONIVEL, cppTurbo.status)
        assertFalse(cppTurbo.available)
        assertEquals("indisponível: bloco de 20 s custa 68,31 s nesta rota", cppTurbo.reason)
        assertTrue(cppTurbo.source!!.contains("ASW6B5 §2.5"))
        assertEquals(68.31, cppTurbo.cost20sMaxS!!, 0.0)

        val naoMedidos = all.filter { it.status == PreviewBlockAdmissionStatus.NAO_MEDIDO }
        assertEquals("14 pares NAO_MEDIDO", 14, naoMedidos.size)
        for (d in naoMedidos) {
            assertFalse(d.available)
            assertEquals("indisponível: custo não medido nesta rota", d.reason)
            assertEquals(null, d.cost20sMaxS)
            assertEquals(null, d.source)
        }
        // Os 14 nomeados: Tiny/Base/Small × 4 rotas + Turbo × ORT CPU/HYBRID.
        val esperados = buildList {
            for (m in listOf(PreviewBlockModel.TINY, PreviewBlockModel.BASE, PreviewBlockModel.SMALL)) {
                for (r in PreviewBlockRoute.entries) add(m to r)
            }
            add(PreviewBlockModel.LARGE_V3_TURBO to PreviewBlockRoute.ORT_CPU)
            add(PreviewBlockModel.LARGE_V3_TURBO to PreviewBlockRoute.ORT_HYBRID)
        }.toSet()
        assertEquals(esperados, naoMedidos.map { it.model!! to it.route!! }.toSet())
    }

    @Test
    fun criterioDeCustoComLimites() {
        fun d(cost: Double) = PreviewBlockRouteAdmission.decideWithCost(
            PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.ORT_NPU, cost, "teste",
        )
        assertTrue("2,5 s cabe (limite fechado)", d(2.5).available)
        assertTrue("2,4 s cabe", d(2.4).available)
        assertFalse("2,501 s não cabe", d(2.501).available)
        assertEquals(
            "indisponível: bloco de 20 s custa 2,501 s nesta rota",
            d(2.501).reason,
        )
        assertFalse("10 s não cabe", d(10.0).available)
        assertFalse("10,01 s não cabe", d(10.01).available)
        assertFalse("custo nulo é NAO_MEDIDO", PreviewBlockRouteAdmission.decideWithCost(
            PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.ORT_NPU, null, null,
        ).available)
    }

    @Test
    fun selecaoDaTelaViraRotaSemTrocaSilenciosa() {
        assertEquals(PreviewBlockRoute.WHISPER_CPP, PreviewBlockRoute.fromSelection(false, "NPU"))
        assertEquals(PreviewBlockRoute.ORT_CPU, PreviewBlockRoute.fromSelection(true, "CPU"))
        assertEquals(PreviewBlockRoute.ORT_NPU, PreviewBlockRoute.fromSelection(true, "NPU"))
        assertEquals(PreviewBlockRoute.ORT_HYBRID, PreviewBlockRoute.fromSelection(true, "NPU→CPU"))

        val turboNpu = PreviewBlockRouteAdmission.decideForSelection("v3Turbo", true, "NPU")
        assertTrue(turboNpu.available)
        val turboCpp = PreviewBlockRouteAdmission.decideForSelection("v3Turbo", false, null)
        assertFalse(turboCpp.available)
        assertEquals(PreviewBlockRoute.WHISPER_CPP, turboCpp.route)
        val tinyNpu = PreviewBlockRouteAdmission.decideForSelection("tiny", true, "NPU")
        assertFalse(tinyNpu.available)
        assertEquals(PreviewBlockAdmissionStatus.NAO_MEDIDO, tinyNpu.status)
        // Rótulo de exibição do modelo também resolve.
        assertEquals(PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockModel.fromLabel("Large V3 Turbo"))
        assertEquals(PreviewBlockModel.SMALL, PreviewBlockModel.fromLabel("small"))
        assertEquals(null, PreviewBlockModel.fromLabel("nemotron"))
    }

    @Test
    fun mutanteAdmissaoIgnorandoCustoEDetectado() {
        // Mutante obrigatório: admitir só por haver (modelo, rota) conhecidos,
        // ignorando o custo medido. A regra tem de recusar o whisper.cpp 68,31 s;
        // o mutante aceita — a asserção do teste detecta o mutante.
        val regra = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.WHISPER_CPP,
        )
        fun mutanteIgnoraCusto(model: PreviewBlockModel, route: PreviewBlockRoute): Boolean =
            PreviewBlockRouteAdmission.measurementFor(model, route) != null
        val mutante = mutanteIgnoraCusto(PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.WHISPER_CPP)
        assertTrue("mutante aceita a rota lenta (deve ser detectado)", mutante)
        assertFalse("regra recusa a rota lenta", regra.available)
        assertTrue(
            "a asserção de disponibilidade falharia com o mutante",
            runCatching { assertEquals(false, mutante) }.isFailure,
        )
    }
}
