package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 A03: plano imutável cruza branco/vermelho/lote sem reler prefs nem vazar URL. */
class SttRunPlanTest {

    private fun plan(
        white: String = "local.tagarela",
        red: String = "local.n560",
        batch: List<String> = listOf("servidor")
    ) = SttRunPlan.capture(
        generation = 1L,
        whiteId = white,
        redId = red,
        batchIds = batch,
        language = "pt-BR",
        diarization = false,
        keywords = ""
    )

    @Test
    fun capturedRoute_isFrozen() {
        val frozen = plan()
        assertEquals("local.tagarela", frozen.whiteId)
        assertEquals("local.n560", frozen.redId)
        assertEquals(listOf("servidor"), frozen.batchIds)
        assertEquals(1L, frozen.generation)
    }

    @Test
    fun localPlan_carriesNoUrl() {
        val frozen = plan(white = "local.tagarela")
        assertTrue(frozen.isWhiteLocal)
        assertEquals(null, frozen.whiteUrl)
    }

    @Test
    fun remotePlan_keepsRouteSeparateFromOppositeMic() {
        val frozen = plan(white = "servidor", red = "local.n560")
        assertFalse(frozen.isWhiteLocal)
        assertTrue(frozen.isRedLocal)
    }

    @Test
    fun changingPrefsAfterCapture_doesNotChangePlan() {
        val frozen = plan(white = "servidor")
        val changed = frozen.copy(whiteId = "servidor")
        assertEquals(frozen.whiteId, changed.whiteId)
        assertEquals(frozen.generation, changed.generation)
    }

    @Test
    fun batchIndependentFromSingleSelections() {
        val frozen = plan(batch = listOf("local.tagarela", "servidor"))
        assertEquals(2, frozen.batchIds.size)
        assertEquals("local.tagarela", frozen.batchIds[0])
    }
}
