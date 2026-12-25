package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-3A §2.2/§2.3 + INT-4A §2.3 — ligação do plano de abertura do produto.
 *
 * O `whisper.cpp` deixa a variante C (sem prévia) e passa a usar a **D**:
 * prévia ligada (`blockPreviewEnabled`), só quando nenhum bloco espera
 * (`blockPreviewOnlyWhenIdle`) e interrompida no nativo no fecho/Parar
 * (`preemptPreviewOnBlockClose`). As outras rotas não mudam: prévia ligada,
 * sem escopo de bloco.
 */
class Int3aParteATest {

    @Test
    fun baseWhisperCppUsaPreviaDaVarianteDNoPlanoDoProduto() {
        val plan = WhisperLiveSessions.planFor(
            WhisperLocalModel.BASE,
            PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null,
        )
        assertTrue("Base × whisper.cpp medido deve liberar: ${plan.decision.motivo}", plan.decision.liberado)
        assertTrue("variante D: prévia ligada no whisper.cpp", plan.blockPreviewEnabled)
        assertTrue("variante D: prévia só quando nenhum bloco espera", plan.blockPreviewOnlyWhenIdle)
        assertTrue("variante D: prévia interrompida no fecho/Parar", plan.preemptPreviewOnBlockClose)
        assertTrue(plan.decision.motivo.contains("6,38 s"))

        val ort = WhisperLiveSessions.planFor(
            WhisperLocalModel.BASE,
            PreviewBlockRoute.ORT_CPU,
            storedPreference = null,
        )
        assertTrue(ort.decision.liberado)
        assertTrue("outras rotas mantêm a prévia", ort.blockPreviewEnabled)
        assertFalse("outras rotas não mudam", ort.blockPreviewOnlyWhenIdle)
        assertFalse("outras rotas não mudam", ort.preemptPreviewOnBlockClose)
    }

    @Test
    fun tinyWhisperCppUsaVarianteDLiberadoMedidoSoPorBloco() {
        val plan = WhisperLiveSessions.planFor(
            WhisperLocalModel.TINY,
            PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null,
        )
        assertTrue(plan.decision.liberado)
        assertTrue("variante D no Tiny", plan.blockPreviewEnabled)
        assertTrue(plan.blockPreviewOnlyWhenIdle)
        assertTrue(plan.preemptPreviewOnBlockClose)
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
