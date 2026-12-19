package br.gov.sp.pcsp.launcher

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5J §3.4 — driver EOF e recibo único por sessão.
 *
 * - a fonte injetada emite **um** evento de fim do PCM, depois de entregar
 *   todas as amostras (o Parar "depois do EOF" parte desse evento + X ms);
 * - o `LabStopGate` só deixa clicar o botão ao vivo com a sessão em curso:
 *   depois do terminal o mesmo botão inicia outra sessão, e um clique atrasado
 *   criava no recibo um segundo `live_stream_session_start` sem terminal
 *   (foi o que a célula EOF da ASW5I registrou).
 */
class Asw5jEofDriverTest {

    @Test
    fun fonteEmiteUmEventoDeFimDoPcmDepoisDeTodasAsAmostras() {
        val samples = 32_000 // 2,0 s a 16 kHz, speed=0 (rajada)
        val pcm = ByteArray(samples * 2) { i ->
            val v = if ((i / 2) % 2 == 0) 1_000 else -1_000
            if (i % 2 == 0) (v and 0xFF).toByte() else ((v shr 8) and 0xFF).toByte()
        }
        val file = File.createTempFile("asw5j-eof-", ".pcm")
        file.deleteOnExit()
        file.writeBytes(pcm)
        var eofs = 0
        var deliveredAtEof = -1L
        var delivered = 0L
        val source = FilePcmSource(
            pcmFile = file,
            speed = 0.0,
            readBytes = 3_200,
            onEof = {
                eofs += 1
                deliveredAtEof = delivered
            },
        )
        val buf = ByteArray(8_192)
        while (true) {
            val n = source.read(buf)
            if (n < 0) break
            if (n == 0) continue
            delivered += n / 2L
        }
        // lê de novo depois do fim: o evento não pode ser reemitido
        assertEquals(-1, source.read(buf))
        source.close()
        assertEquals("um único evento de EOF", 1, eofs)
        assertEquals("EOF só depois de todas as amostras", samples.toLong(), deliveredAtEof)
        assertEquals(samples.toLong(), delivered)
    }

    @Test
    fun pararDoLabSoClicaComSessaoAoVivoEmCurso() {
        assertTrue(LabStopGate.shouldClickLiveStop("Ouvindo e transcrevendo ao vivo...", false))
        assertTrue(LabStopGate.shouldClickLiveStop("Encerrando transcrição ao vivo...", false))
        assertFalse(
            "terminal: o clique atrasado iniciaria outra sessão",
            LabStopGate.shouldClickLiveStop("Ao vivo — terminal PARTIAL (contrato ASW4B)", false),
        )
        assertFalse(
            "sem sessão ao vivo",
            LabStopGate.shouldClickLiveStop("Pronto.", false),
        )
        assertFalse(
            "já encerrando",
            LabStopGate.shouldClickLiveStop("Ouvindo e transcrevendo ao vivo...", true),
        )
    }
}
