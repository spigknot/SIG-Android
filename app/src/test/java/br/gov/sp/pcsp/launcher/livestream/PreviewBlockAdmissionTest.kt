package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-1 §3.4 — admissão por rota com a matriz da ASW7E4/ASW7E3: 16 pares,
 * 10 medidos, 7 disponíveis, 3 indisponíveis e 6 `NAO_MEDIDO`; critério de
 * custo inalterado (custo(20 s) ≤ 2,5 s). Só Turbo × ORT NPU declara sessão
 * inteira medida; os demais disponíveis dizem "medido só por bloco".
 * Mutante obrigatório: admissão que ignora o custo é detectada.
 */
class PreviewBlockAdmissionTest {

    @Test
    fun matrizCompletaDos16Pares() {
        val all = PreviewBlockRouteAdmission.allDecisions()
        assertEquals(16, all.size)

        val disponiveis = all.filter { it.available }
        assertEquals(7, disponiveis.size)
        assertEquals(
            setOf(
                PreviewBlockModel.TINY to PreviewBlockRoute.ORT_CPU,
                PreviewBlockModel.TINY to PreviewBlockRoute.ORT_NPU,
                PreviewBlockModel.BASE to PreviewBlockRoute.ORT_CPU,
                PreviewBlockModel.BASE to PreviewBlockRoute.ORT_NPU,
                PreviewBlockModel.SMALL to PreviewBlockRoute.ORT_NPU,
                PreviewBlockModel.LARGE_V3_TURBO to PreviewBlockRoute.ORT_NPU,
                PreviewBlockModel.LARGE_V3_TURBO to PreviewBlockRoute.ORT_HYBRID,
            ),
            disponiveis.map { it.model!! to it.route!! }.toSet(),
        )

        val npuTurbo = all.first {
            it.model == PreviewBlockModel.LARGE_V3_TURBO && it.route == PreviewBlockRoute.ORT_NPU
        }
        assertEquals(PreviewBlockAdmissionStatus.DISPONIVEL, npuTurbo.status)
        assertEquals("bloco de 20 s custa 1,553 s nesta rota", npuTurbo.reason)
        assertTrue(npuTurbo.sessionMeasured)
        assertTrue(npuTurbo.source!!.contains("ASW6B5 §5"))
        assertEquals(1.553, npuTurbo.cost20sMaxS!!, 0.0)

        val hybridTurbo = all.first {
            it.model == PreviewBlockModel.LARGE_V3_TURBO && it.route == PreviewBlockRoute.ORT_HYBRID
        }
        assertEquals(PreviewBlockAdmissionStatus.DISPONIVEL, hybridTurbo.status)
        assertEquals(1.509, hybridTurbo.cost20sMaxS!!, 0.0)
        assertFalse(hybridTurbo.sessionMeasured)
        assertTrue(hybridTurbo.reason.contains("medido só por bloco"))
        assertTrue(hybridTurbo.reason.contains("aquecimento de 7,5 s"))
        assertTrue(hybridTurbo.source!!.contains("ASW7E4 §4.3"))

        val cppTurbo = all.first {
            it.model == PreviewBlockModel.LARGE_V3_TURBO && it.route == PreviewBlockRoute.WHISPER_CPP
        }
        assertEquals(PreviewBlockAdmissionStatus.INDISPONIVEL, cppTurbo.status)
        assertFalse(cppTurbo.available)
        assertEquals("indisponível: bloco de 20 s custa 68,31 s nesta rota", cppTurbo.reason)
        assertTrue(cppTurbo.source!!.contains("ASW6B5 §2.5"))
        assertEquals(68.31, cppTurbo.cost20sMaxS!!, 0.0)

        val cpuTurbo = all.first {
            it.model == PreviewBlockModel.LARGE_V3_TURBO && it.route == PreviewBlockRoute.ORT_CPU
        }
        assertEquals(PreviewBlockAdmissionStatus.INDISPONIVEL, cpuTurbo.status)
        assertEquals(9.299, cpuTurbo.cost20sMaxS!!, 0.0)
        assertFalse(cpuTurbo.available)
        assertTrue(cpuTurbo.source!!.contains("ASW7E3 §3.6"))

        val smallCpu = all.first {
            it.model == PreviewBlockModel.SMALL && it.route == PreviewBlockRoute.ORT_CPU
        }
        assertEquals(PreviewBlockAdmissionStatus.INDISPONIVEL, smallCpu.status)
        assertEquals(3.442, smallCpu.cost20sMaxS!!, 0.0)

        val naoMedidos = all.filter { it.status == PreviewBlockAdmissionStatus.NAO_MEDIDO }
        assertEquals("6 pares NAO_MEDIDO", 6, naoMedidos.size)
        for (d in naoMedidos) {
            assertFalse(d.available)
            assertEquals("indisponível: custo não medido nesta rota", d.reason)
            assertEquals(null, d.cost20sMaxS)
            assertEquals(null, d.source)
        }
        val esperados = setOf(
            PreviewBlockModel.TINY to PreviewBlockRoute.WHISPER_CPP,
            PreviewBlockModel.BASE to PreviewBlockRoute.WHISPER_CPP,
            PreviewBlockModel.SMALL to PreviewBlockRoute.WHISPER_CPP,
            PreviewBlockModel.TINY to PreviewBlockRoute.ORT_HYBRID,
            PreviewBlockModel.BASE to PreviewBlockRoute.ORT_HYBRID,
            PreviewBlockModel.SMALL to PreviewBlockRoute.ORT_HYBRID,
        )
        assertEquals(esperados, naoMedidos.map { it.model!! to it.route!! }.toSet())
    }

    @Test
    fun custosDaAsW7e4EntramNosNoveParesMedidos() {
        fun cost(m: PreviewBlockModel, r: PreviewBlockRoute): Double =
            PreviewBlockRouteAdmission.measurementFor(m, r)!!.cost20sMaxS!!
        assertEquals(0.920, cost(PreviewBlockModel.TINY, PreviewBlockRoute.ORT_CPU), 0.0)
        assertEquals(0.514, cost(PreviewBlockModel.TINY, PreviewBlockRoute.ORT_NPU), 0.0)
        assertEquals(1.476, cost(PreviewBlockModel.BASE, PreviewBlockRoute.ORT_CPU), 0.0)
        assertEquals(0.732, cost(PreviewBlockModel.BASE, PreviewBlockRoute.ORT_NPU), 0.0)
        assertEquals(3.442, cost(PreviewBlockModel.SMALL, PreviewBlockRoute.ORT_CPU), 0.0)
        assertEquals(2.001, cost(PreviewBlockModel.SMALL, PreviewBlockRoute.ORT_NPU), 0.0)
        assertEquals(1.509, cost(PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.ORT_HYBRID), 0.0)
    }

    @Test
    fun criterioDeCustoComLimites() {
        fun d(cost: Double, sessionMeasured: Boolean = false) =
            PreviewBlockRouteAdmission.decideWithCost(
                PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.ORT_NPU, cost, "teste",
                sessionMeasured = sessionMeasured,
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
        // Disponível sem sessão inteira medida: o motivo avisa "medido só por bloco";
        // com sessão medida o motivo não ganha o sufixo.
        assertTrue(d(2.5).reason.contains("medido só por bloco"))
        assertEquals("bloco de 20 s custa 2,5 s nesta rota", d(2.5, true).reason)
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
        // Tiny × cpp continua NAO_MEDIDO; Tiny × NPU passou a ser medido na ASW7E4.
        val tinyCpp = PreviewBlockRouteAdmission.decideForSelection("tiny", false, null)
        assertFalse(tinyCpp.available)
        assertEquals(PreviewBlockAdmissionStatus.NAO_MEDIDO, tinyCpp.status)
        val tinyNpu = PreviewBlockRouteAdmission.decideForSelection("tiny", true, "NPU")
        assertTrue(tinyNpu.available)
        assertEquals(PreviewBlockAdmissionStatus.DISPONIVEL, tinyNpu.status)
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
