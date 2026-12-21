package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW7D §4.2 — a falha de I/O do bloco (seam do lab injeta `IO_FAILED` antes
 * de ler o spool) entra na trilha final como UMA retentativa; a 2ª falha vira
 * `FAILED`/`PARTIAL` marcado e o bloco seguinte recupera e é decodificado.
 */
class Asw7dBlockIoRetryTest {

    private fun ioFail() = PreviewBlockDecode(
        PreviewBlockDecodeKind.IO_FAILED, error = "falha de I/O injetada no bloco 0 (lab)",
    )

    @Test
    fun umaRetentativaDepoisFailedPartialEDepoisRecuperacao() {
        val track = PreviewBlockFinalTrack()
        track.addClosed(PreviewBlockWindow(0, 0L, 16_000L, PreviewBlockClose.PAUSE, hasSpeech = true))
        track.addClosed(PreviewBlockWindow(1, 16_000L, 32_000L, PreviewBlockClose.PAUSE, hasSpeech = true))

        // Bloco 0, tentativa 1: IO_FAILED → PENDING (retentativa ainda disponível).
        track.beginDecode(0)
        val after1 = track.completeDecode(0, ioFail())
        assertEquals(PreviewBlockState.PENDING, after1.state)
        assertTrue(after1.ioRetried)
        assertEquals(1, after1.attempts)

        // Bloco 0, tentativa 2 (a única retentativa): IO_FAILED → FAILED e PARTIAL marcado.
        track.beginDecode(0)
        val after2 = track.completeDecode(0, ioFail())
        assertEquals(PreviewBlockState.FAILED, after2.state)
        assertTrue(after2.done)
        assertEquals(2, after2.attempts)
        val parcial = track.exportText(32_000L)
        assertTrue("marca de parcial no trecho falho", parcial.contains("[PARCIAL 00:00-00:01]"))
        // Bloco 1 ainda está PENDING: sem Parar pedido, o terminal honesto é ERROR.
        assertEquals(JobTerminalState.ERROR, track.terminal(32_000L))

        // Bloco seguinte recupera: decodifica e entra no texto final.
        track.beginDecode(1)
        val after3 = track.completeDecode(
            1, PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "texto recuperado"),
        )
        assertEquals(PreviewBlockState.SUCCESS, after3.state)
        assertEquals("texto recuperado", after3.text)
        val texto = track.exportText(32_000L)
        assertTrue(texto.contains("[PARCIAL 00:00-00:01]"))
        assertTrue(texto.contains("texto recuperado"))
        assertEquals(JobTerminalState.PARTIAL, track.terminal(32_000L))
        assertFalse(track.conclusionPending())
    }
}
