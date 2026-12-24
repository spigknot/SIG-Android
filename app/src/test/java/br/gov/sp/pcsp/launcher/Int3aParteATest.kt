package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-3A §2.2/§2.3 — ligação da escolha medida (variante C, emulado sem
 * prévia) no plano de abertura do produto, sem tocar a admissão das outras
 * rotas.
 */
class Int3aParteATest {

    @Test
    fun baseWhisperCppLiberadoSemPreviaNoPlanoDoProduto() {
        val plan = WhisperLiveSessions.planFor(
            WhisperLocalModel.BASE,
            PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null,
        )
        assertTrue("Base × whisper.cpp medido deve liberar: ${plan.decision.motivo}", plan.decision.liberado)
        assertFalse("escolhida C: sem prévia no whisper.cpp", plan.blockPreviewEnabled)
        assertTrue(plan.decision.motivo.contains("6,38 s"))

        val ort = WhisperLiveSessions.planFor(
            WhisperLocalModel.BASE,
            PreviewBlockRoute.ORT_CPU,
            storedPreference = null,
        )
        assertTrue(ort.decision.liberado)
        assertTrue("outras rotas mantêm a prévia", ort.blockPreviewEnabled)
    }

    @Test
    fun tinyWhisperCppLiberadoMedidoSoPorBloco() {
        val plan = WhisperLiveSessions.planFor(
            WhisperLocalModel.TINY,
            PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null,
        )
        assertTrue(plan.decision.liberado)
        assertFalse(plan.blockPreviewEnabled)
        assertTrue(plan.decision.motivo.contains("5,77 s"))
        assertTrue(plan.decision.motivo.contains("medido só por bloco"))
    }

    @Test
    fun smallETurboEmWhisperCppContinuamBloqueados() {
        val small = WhisperLiveSessions.planFor(
            WhisperLocalModel.SMALL,
            PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null,
        )
        assertFalse(small.decision.liberado)
        assertTrue(small.decision.bloqueadoPelaRota)
        assertTrue(small.decision.motivo.contains("custo não medido nesta rota"))

        val turbo = WhisperLiveSessions.planFor(
            WhisperLocalModel.V3TURBO,
            PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null,
        )
        assertFalse(turbo.decision.liberado)
        assertTrue(turbo.decision.bloqueadoPelaRota)
        assertTrue(turbo.decision.motivo.contains("68,31 s"))
    }
}
