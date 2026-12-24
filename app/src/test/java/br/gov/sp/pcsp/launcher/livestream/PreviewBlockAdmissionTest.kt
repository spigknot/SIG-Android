package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Admissão por rota: 16 pares. INT-1/ASW7E4: 10 medidos (7 disponíveis, 3
 * indisponíveis, 6 `NAO_MEDIDO`), critério de custo ≤ 2,5 s nas rotas ORT.
 * INT-3A §2: Base × whisper.cpp (6,38 s, sessão inteira) e Tiny × whisper.cpp
 * (5,77 s, só por bloco) passam a medidos; a rota whisper.cpp usa o orçamento
 * do T2 (≤ 10 s, Parar "em conclusão") sem alterar as outras rotas. Ficam
 * 12 medidos (9 disponíveis, 3 indisponíveis) e 4 `NAO_MEDIDO`.
 * Mutante obrigatório: admissão que ignora o custo é detectada.
 */
class PreviewBlockAdmissionTest {

    @Test
    fun matrizCompletaDos16Pares() {
        val all = PreviewBlockRouteAdmission.allDecisions()
        assertEquals(16, all.size)

        val disponiveis = all.filter { it.available }
        assertEquals(9, disponiveis.size)
        assertEquals(
            setOf(
                PreviewBlockModel.TINY to PreviewBlockRoute.ORT_CPU,
                PreviewBlockModel.TINY to PreviewBlockRoute.ORT_NPU,
                PreviewBlockModel.TINY to PreviewBlockRoute.WHISPER_CPP,
                PreviewBlockModel.BASE to PreviewBlockRoute.ORT_CPU,
                PreviewBlockModel.BASE to PreviewBlockRoute.ORT_NPU,
                PreviewBlockModel.BASE to PreviewBlockRoute.WHISPER_CPP,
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
        assertEquals("4 pares NAO_MEDIDO", 4, naoMedidos.size)
        for (d in naoMedidos) {
            assertFalse(d.available)
            assertEquals("indisponível: custo não medido nesta rota", d.reason)
            assertEquals(null, d.cost20sMaxS)
            assertEquals(null, d.source)
        }
        val esperados = setOf(
            PreviewBlockModel.SMALL to PreviewBlockRoute.WHISPER_CPP,
            PreviewBlockModel.TINY to PreviewBlockRoute.ORT_HYBRID,
            PreviewBlockModel.BASE to PreviewBlockRoute.ORT_HYBRID,
            PreviewBlockModel.SMALL to PreviewBlockRoute.ORT_HYBRID,
        )
        assertEquals(esperados, naoMedidos.map { it.model!! to it.route!! }.toSet())

        // INT-3A §2 — Base × whisper.cpp: medido na sessão inteira, disponível.
        val baseCpp = all.first {
            it.model == PreviewBlockModel.BASE && it.route == PreviewBlockRoute.WHISPER_CPP
        }
        assertEquals(PreviewBlockAdmissionStatus.DISPONIVEL, baseCpp.status)
        assertTrue(baseCpp.sessionMeasured)
        assertEquals(6.38, baseCpp.cost20sMaxS!!, 0.0)
        assertEquals("bloco de 20 s custa 6,38 s nesta rota", baseCpp.reason)
        assertTrue(baseCpp.source!!.contains("INT-3A §2"))
        assertTrue(baseCpp.source!!.contains("7,37"))

        // Tiny × whisper.cpp: medido só por bloco, disponível (5,77 s).
        val tinyCppPair = all.first {
            it.model == PreviewBlockModel.TINY && it.route == PreviewBlockRoute.WHISPER_CPP
        }
        assertEquals(PreviewBlockAdmissionStatus.DISPONIVEL, tinyCppPair.status)
        assertFalse(tinyCppPair.sessionMeasured)
        assertEquals(5.77, tinyCppPair.cost20sMaxS!!, 0.0)
        assertTrue(tinyCppPair.reason.contains("medido só por bloco"))
        assertTrue(tinyCppPair.source!!.contains("INT-3A §2.3"))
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
        assertEquals(6.38, cost(PreviewBlockModel.BASE, PreviewBlockRoute.WHISPER_CPP), 0.0)
        assertEquals(5.77, cost(PreviewBlockModel.TINY, PreviewBlockRoute.WHISPER_CPP), 0.0)
    }

    @Test
    fun rotaWhisperCppUsaOrcamentoDoT2ESemAlterarAsOutras() {
        fun d(m: PreviewBlockModel, r: PreviewBlockRoute, cost: Double) =
            PreviewBlockRouteAdmission.decideWithCost(m, r, cost, "teste")
        // whisper.cpp: até 10 s (T2 depois do Parar), inclui custo > 2,5 s.
        assertTrue(d(PreviewBlockModel.BASE, PreviewBlockRoute.WHISPER_CPP, 6.38).available)
        assertTrue(d(PreviewBlockModel.BASE, PreviewBlockRoute.WHISPER_CPP, 10.0).available)
        assertFalse(d(PreviewBlockModel.BASE, PreviewBlockRoute.WHISPER_CPP, 10.01).available)
        assertTrue(d(PreviewBlockModel.SMALL, PreviewBlockRoute.WHISPER_CPP, 6.0).available)
        // As demais rotas continuam com o limite de 2,5 s.
        assertFalse(d(PreviewBlockModel.BASE, PreviewBlockRoute.ORT_NPU, 2.501).available)
        assertFalse(d(PreviewBlockModel.BASE, PreviewBlockRoute.ORT_NPU, 6.38).available)
        assertFalse(d(PreviewBlockModel.BASE, PreviewBlockRoute.ORT_CPU, 6.38).available)
        assertFalse(d(PreviewBlockModel.BASE, PreviewBlockRoute.ORT_HYBRID, 6.38).available)
        // Turbo × whisper.cpp continua indisponível com o custo medido (68,31 s).
        assertFalse(
            PreviewBlockRouteAdmission.decide(
                PreviewBlockModel.LARGE_V3_TURBO, PreviewBlockRoute.WHISPER_CPP,
            ).available,
        )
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
        // Tiny × cpp passou a ser medido na INT-3A (5,77 s, só por bloco);
        // Tiny × NPU passou a ser medido na ASW7E4.
        val tinyCpp = PreviewBlockRouteAdmission.decideForSelection("tiny", false, null)
        assertTrue(tinyCpp.available)
        assertEquals(PreviewBlockAdmissionStatus.DISPONIVEL, tinyCpp.status)
        val smallCpp = PreviewBlockRouteAdmission.decideForSelection("small", false, null)
        assertFalse(smallCpp.available)
        assertEquals(PreviewBlockAdmissionStatus.NAO_MEDIDO, smallCpp.status)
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
