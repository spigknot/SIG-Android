package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.WhisperLiveSessions
import br.gov.sp.pcsp.launcher.WhisperLocalModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-6C §3 — política candidata E (barreira de admissão da prévia).
 * O oráculo é o orçamento: com histórico, a prévia só começa se couber no
 * tempo restante estimado até o próximo corte; sem histórico, permite (D).
 */
class Int6CPreviewAdmissionTest {

    @Test
    fun candidatoENaoPromovidoDefaultDEmTodasAsRotas() {
        // INT-6C §3: PC e PJA110 não mostraram ganho consistente de E
        // (T2 pc sem ganho; PJA110 11,2/12,0 s em 2 dos 3 pares). O default
        // do produto segue D; a guarda fica disponível ao replay/teste.
        val base = WhisperLocalModel.BASE
        assertFalse(WhisperLiveSessions.planFor(base, PreviewBlockRoute.WHISPER_CPP, null).blockPreviewAdmissionGuard)
        assertFalse(WhisperLiveSessions.planFor(base, PreviewBlockRoute.ORT_CPU, null).blockPreviewAdmissionGuard)
        assertFalse(WhisperLiveSessions.planFor(base, PreviewBlockRoute.ORT_NPU, null).blockPreviewAdmissionGuard)
        assertValidPlans(base)
    }

    private fun assertValidPlans(base: WhisperLocalModel) {
        for (route in PreviewBlockRoute.entries) {
            val plan = WhisperLiveSessions.planFor(base, route, null)
            assertTrue(plan.blockPreviewEnabled)
            assertEquals(route == PreviewBlockRoute.WHISPER_CPP, plan.blockPreviewOnlyWhenIdle)
            assertEquals(route == PreviewBlockRoute.WHISPER_CPP, plan.preemptPreviewOnBlockClose)
        }
    }

    @Test
    fun semHistoricoPermiteComoD() {
        val d = PreviewBlockPreviewAdmission.decide(ageMs = 5_000, recentClosedBlockDurationsMs = emptyList(), 9_000.0)
        assertTrue(d.allow)
        assertEquals("sem_historico", d.reason)
        assertNull(d.expectedBlockMs)
        assertNull(d.remainingMs)
    }

    @Test
    fun semCustoEstimadoPermite() {
        val d = PreviewBlockPreviewAdmission.decide(6_000, listOf(10_000L), null)
        assertTrue(d.allow)
        assertEquals("sem_historico", d.reason)
    }

    @Test
    fun previaQueCabeNoTempoRestanteEhPermitida() {
        // mediana 10 s; idade 1 s ⇒ restam 9 s; prévia de 5 s + 500 ms cabe.
        val d = PreviewBlockPreviewAdmission.decide(1_000, listOf(10_000L), 5_000.0)
        assertTrue(d.allow)
        assertEquals("folga", d.reason)
        assertEquals(10_000L, d.expectedBlockMs)
        assertEquals(9_000L, d.remainingMs)
        assertEquals(5_000L, d.estimatedPassMs)
    }

    @Test
    fun previaCaraQueAtrasaBlocoEhBarrada() {
        // mediana 10 s; idade 6 s ⇒ restam 4 s; prévia de 5 s + 500 ms NÃO cabe.
        val d = PreviewBlockPreviewAdmission.decide(6_000, listOf(10_000L), 5_000.0)
        assertFalse(d.allow)
        assertEquals("atrasaria_bloco", d.reason)
        assertEquals(4_000L, d.remainingMs)
    }

    @Test
    fun usaMedianaDosUltimosTresBlocos() {
        val d = PreviewBlockPreviewAdmission.decide(2_000, listOf(8_000L, 12_000L, 10_000L, 30_000L), 5_000.0)
        // takeLast(3) = [12_000, 10_000, 30_000] → ordenado [10_000, 12_000, 30_000] → mediana 12_000
        assertEquals(12_000L, d.expectedBlockMs)
        assertEquals(10_000L, d.remainingMs)
        assertTrue(d.allow)
    }

    @Test
    fun blocoJaAtrasadoDoPrevistoTambemBarra() {
        val d = PreviewBlockPreviewAdmission.decide(12_000, listOf(10_000L), 1_000.0)
        assertFalse(d.allow)
        assertEquals(-2_000L, d.remainingMs)
    }

    @Test
    fun margemDeSegurancaEhAplicadaNoLimite() {
        // restam 5.5 s; custo 5.0 s + margem 0.5 s ⇒ não é ">" ⇒ barra.
        val d = PreviewBlockPreviewAdmission.decide(4_500, listOf(10_000L), 5_000.0, safetyMs = 500L)
        assertFalse(d.allow)
        // 1 ms a mais de folga já permite.
        val d2 = PreviewBlockPreviewAdmission.decide(4_499, listOf(10_000L), 5_000.0, safetyMs = 500L)
        assertTrue(d2.allow)
    }
}
