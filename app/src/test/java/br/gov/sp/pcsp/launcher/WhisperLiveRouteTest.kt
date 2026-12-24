package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-2 §2.3/§3.3 — rota explícita do Whisper no produto: a escolha vem de
 * `LocalAsrSettings.whisperRoute(model)` + `WhisperLocalRoutes`; sem escolha,
 * fora ou não pronta, RECUSA com motivo e nunca troca para outra rota.
 */
class WhisperLiveRouteTest {

    private fun facts(
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        present: Boolean = true,
        abi: String = "arm64-v8a",
        sdk: Int = 34,
        soc: String = "SM8550",
        mfr: String = "QTI",
    ): WhisperRouteFacts {
        val states = if (present) {
            WhisperLocalRoutes.packagesFor(model, route)
                .associate { it.id to WhisperPackageState.PRESENTE }
        } else emptyMap()
        return WhisperRouteFacts(abi = abi, sdkInt = sdk, socModel = soc, socManufacturer = mfr, packageStates = states)
    }

    @Test
    fun rotaGravadaProntaUsaExatamenteARotaGravada() {
        val route = WhisperLiveSessions.resolveRoute(
            WhisperLocalModel.TINY,
            facts(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU),
            PreviewBlockRoute.ORT_CPU.id,
        )
        assertTrue("pronta deveria usar: $route", route is WhisperLiveRouteResolution.Ready)
        assertEquals(PreviewBlockRoute.ORT_CPU, (route as WhisperLiveRouteResolution.Ready).route)
    }

    @Test
    fun rotaGravadaIndisponivelRecusaSemTrocarPorOutraPronta() {
        val f = facts(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU)
        val out = WhisperLiveSessions.resolveRoute(
            WhisperLocalModel.TINY,
            f,
            PreviewBlockRoute.ORT_NPU.id,
        )
        assertTrue("deveria recusar: $out", out is WhisperLiveRouteResolution.Refused)
        val motivo = (out as WhisperLiveRouteResolution.Refused).reason
        assertTrue("motivo preserva a rota gravada: $motivo", motivo.contains("indisponível"))
        assertTrue("não sugere troca: $motivo", motivo.contains("NPU"))
    }

    @Test
    fun rotaGravadaDesconhecidaRecusaSemTrocar() {
        val out = WhisperLiveSessions.resolveRoute(
            WhisperLocalModel.TINY,
            facts(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_CPU),
            "rota-que-nao-existe",
        )
        assertTrue(out is WhisperLiveRouteResolution.Refused)
        assertTrue((out as WhisperLiveRouteResolution.Refused).reason.contains("não reconhecida"))
    }

    @Test
    fun semEscolhaGravadaComMaisDeUmaProntaPedeEscolha() {
        val f = WhisperRouteFacts(
            abi = "arm64-v8a", sdkInt = 34, socModel = "SM8550", socManufacturer = "QTI",
            packageStates = (
                WhisperLocalRoutes.packagesFor(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_CPU) +
                    WhisperLocalRoutes.packagesFor(WhisperLocalModel.V3TURBO, PreviewBlockRoute.ORT_NPU)
                ).associate { it.id to WhisperPackageState.PRESENTE },
        )
        val out = WhisperLiveSessions.resolveRoute(WhisperLocalModel.V3TURBO, f, null)
        assertTrue("deveria pedir escolha: $out", out is WhisperLiveRouteResolution.Refused)
        assertTrue((out as WhisperLiveRouteResolution.Refused).reason.contains("escolha"))
    }

    @Test
    fun semNenhumaRotaProntaRecusaComMotivo() {
        val out = WhisperLiveSessions.resolveRoute(
            WhisperLocalModel.TINY,
            WhisperRouteFacts("arm64-v8a", 34, "SM8550", "QTI", emptyMap()),
            PreviewBlockRoute.ORT_CPU.id,
        )
        assertTrue(out is WhisperLiveRouteResolution.Refused)
        assertTrue((out as WhisperLiveRouteResolution.Refused).reason.contains("indisponível"))
    }

    @Test
    fun rotaHybridEmModeloMenorRecusaComoIncompativel() {
        val out = WhisperLiveSessions.resolveRoute(
            WhisperLocalModel.TINY,
            facts(WhisperLocalModel.TINY, PreviewBlockRoute.ORT_HYBRID),
            PreviewBlockRoute.ORT_HYBRID.id,
        )
        assertTrue(out is WhisperLiveRouteResolution.Refused)
        assertTrue((out as WhisperLiveRouteResolution.Refused).reason.contains("indisponível"))
    }
}
