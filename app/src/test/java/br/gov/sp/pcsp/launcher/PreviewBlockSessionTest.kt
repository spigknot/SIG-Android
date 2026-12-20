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
        assertEquals(
            "estados=${s.track.blocks.joinToString { "${it.index}:${it.state}:${it.attempts}" }} " +
                "pend=${s.track.pendingCount()}",
            s.track.blocks.size, decodes,
        )
        assertEquals(JobTerminalState.SUCCESS, s.terminal(totalSamples.toLong()))
        assertEquals("b0 b1", s.exportText(totalSamples.toLong()))
        for (b in s.track.blocks) assertEquals(0L, b.padSamples)
        s.close()
        val all = s.audio.file.readBytes()
        assertEquals(44 + bytes.size, all.size)
        assertTrue(s.audio.file.path.contains("whisper_sessoes"))
    }

    @Test
    fun pararComCustoAcimaDoOrcamentoMarcaCaudaET2Conclui() {
        val s = PreviewBlockSession(tmp(), "parar")
        val total = 19 * 16_000
        // 19 s (abaixo do teto): bloco aberto; quadro 100 com zero é o menor.
        val bytes = toneSamples(total, lowFrame = 100)
        assertTrue(s.onCapturePcm(bytes))
        assertEquals(0, s.pendingCount())
        val plan = s.onStop(total.toLong(), inFlightRemainingMs = 1_550.0)
        assertNotNull(plan)
        assertTrue(
            "split=${plan!!.split} whole=${plan.wholeEstimateMs} voo=${plan.inFlightRemainingMs} parts=${plan.parts.size}",
            plan.split,
        )
        assertTrue(plan.skippedParts.isNotEmpty())
        assertEquals(PreviewBlockClose.STOP, s.track.blocks.last().close)
        // T1: terminal PARTIAL com a cauda marcada e conclusão (T2) devida.
        assertEquals(JobTerminalState.PARTIAL, s.terminal(total.toLong()))
        assertTrue("conclusão pendente no T1", s.conclusionPending())
        assertTrue("marca no texto do T1", s.exportText(total.toLong()).contains("[PARCIAL"))
        assertTrue("fatia CONCLUDING presente", s.track.deferredCount() > 0)
        // T2: decodifica a cauda toda — as marcas somem e o terminal real resolve.
        var guard = 0
        while (guard++ < 100) {
            val rec = s.nextPending() ?: break
            s.completeDecode(rec.index, PreviewBlockDecode(PreviewBlockDecodeKind.SUCCESS, "pacote-${rec.index}"))
        }
        assertTrue("conclusão fechou", !s.conclusionPending())
        assertEquals(JobTerminalState.SUCCESS, s.terminal(total.toLong()))
        assertTrue("marcas substituídas", !s.exportText(total.toLong()).contains("[PARCIAL"))
        s.close()
        assertTrue(s.audio.file.isFile)
    }

    @Test
    fun pararComBlocoAbertoSemFalaFechaNoSpeechSemDecode() {
        val s = PreviewBlockSession(tmp(), "parar-silencio")
        val total = 4 * 16_000
        val bytes = ByteArray(total * 2) // silêncio digital (RMS zero = -90 dBFS)
        assertTrue(s.onCapturePcm(bytes))
        val plan = s.onStop(total.toLong(), inFlightRemainingMs = 0.0)
        assertNotNull(plan)
        assertTrue("sem fala não há plano de decode", plan!!.parts.isEmpty())
        assertEquals(0, s.track.unresolvedCount())
        assertEquals(JobTerminalState.NO_SPEECH, s.terminal(total.toLong()))
        assertEquals("", s.exportText(total.toLong()))
        assertTrue("0 decodes", s.nextPending() == null)
        s.close()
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
