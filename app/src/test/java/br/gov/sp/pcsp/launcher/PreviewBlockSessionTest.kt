package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockClose
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ASW7A — sessão pura do modo prévia: captura→segmentador→trilha final→WAV,
 * fechamento por EOF (sem pad) e por Parar (regra do orçamento, cauda parcial).
 */
class PreviewBlockSessionTest {

    private fun tmp(): File = Files.createTempDirectory("asw7a-session-").toFile()

    private fun toneSamples(total: Int, lowFrame: Long = -1): ByteArray {
        val out = ByteArray(total * 2)
        for (i in 0 until total) {
            val v = if (i / 320 == lowFrame.toInt()) 0 else when ((i / 40) % 2) {
                0 -> 9_000; else -> -9_000
            }
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun eofFechaBlocoSemPadEDecodificaCadaUmUmaVez() {
        val s = PreviewBlockSession(tmp(), "eof")
        val totalSamples = 5_800 * 16
        val bytes = ByteArray(totalSamples * 2)
        val silenceStart = 3_000 * 16
        val silenceEnd = silenceStart + 12_800
        for (i in 0 until totalSamples) {
            val quiet = i in silenceStart until silenceEnd
            val v = if (quiet) 0 else if ((i / 40) % 2 == 0) 9_000 else -9_000
            bytes[2 * i] = (v and 0xFF).toByte()
            bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        var off = 0
        while (off < bytes.size) {
            val n = minOf(4096, bytes.size - off)
            assertTrue(s.onCapturePcm(bytes.copyOfRange(off, off + n)))
            off += n
        }
        val closed = s.onEof(totalSamples.toLong())
        assertEquals(PreviewBlockClose.EOF, closed.last().close)
        assertEquals("a pausa já fechou o 1º bloco durante o feed", 1, closed.size)
        assertEquals(2, s.track.blocks.size)
        s.onEof(totalSamples.toLong())
        assertEquals("segundo onEof é idempotente", 2, s.track.blocks.size)
        assertTrue(s.pendingCount() > 0)
        var decodes = 0
        var guard = 0
        while (guard++ < 100) {
            val rec = s.nextPending() ?: break
            s.completeDecode(rec.index, PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "b${rec.index}"))
            decodes++
        }
        assertEquals(s.track.blocks.size, decodes)
        assertEquals(JobTerminalState.SUCCESS, s.terminal(totalSamples.toLong()))
        assertEquals("b0 b1", s.exportText(totalSamples.toLong()))
        for (b in s.track.blocks) assertEquals(0L, b.padSamples)
        s.close()
        val all = s.audio.file.readBytes()
        assertEquals(44 + bytes.size, all.size)
        assertTrue(s.audio.file.path.contains("whisper_sessoes"))
    }

    @Test
    fun pararComCustoAcimaDoOrcamentoDivideEMarcaACaudaParcial() {
        val s = PreviewBlockSession(tmp(), "parar")
        val total = 19 * 16_000
        // 19 s (abaixo do teto): bloco aberto; quadro 100 com zero é o menor.
        val bytes = toneSamples(total, lowFrame = 100)
        assertTrue(s.onCapturePcm(bytes))
        assertEquals(0, s.pendingCount())
        val plan = s.onStop(total.toLong(), inFlightRemainingMs = 1_550.0)
        assertNotNull(plan)
        assertTrue(plan!!.split)
        assertTrue(plan.skippedParts.isNotEmpty())
        assertEquals(PreviewBlockClose.STOP, s.track.blocks.last().close)
        var guard = 0
        while (guard++ < 100) {
            val rec = s.nextPending() ?: break
            val r = s.completeDecode(rec.index, PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "pacote-${rec.index}"))
            assertEquals(1, r.attempts)
        }
        assertEquals(JobTerminalState.PARTIAL, s.terminal(total.toLong()))
        val exportado = s.exportText(total.toLong())
        assertTrue(exportado.contains("[PARCIAL"))
        assertTrue("a cauda não decodificada não virou texto", exportado.contains("PARCIAL"))
        s.close()
        assertTrue(s.audio.file.isFile)
    }

    @Test
    fun sessaoCanceladaNaoViraSucesso() {
        val s = PreviewBlockSession(tmp(), "cancel")
        s.onCapturePcm(toneSamples(3 * 16_000))
        s.markCancelled()
        s.close()
        assertEquals(JobTerminalState.CANCELLED, s.terminal(3 * 16_000L))
    }
}
