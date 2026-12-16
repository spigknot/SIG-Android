package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.LiveCadenceProfile
import br.gov.sp.pcsp.launcher.livestream.LiveRouteCost
import br.gov.sp.pcsp.launcher.livestream.LiveStreamAgenda
import br.gov.sp.pcsp.launcher.livestream.LiveStreamOwnership
import br.gov.sp.pcsp.launcher.livestream.LiveStreamSession
import br.gov.sp.pcsp.launcher.livestream.LiveStreamingLab
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5 — prova de PC da injeção de PCM do laboratório no caminho novo.
 *
 * O caminho de produção (chave `live_stream_committer_enabled` ligada) usa
 * `WhisperLabSeams.injectedLiveSource` → `FilePcmSource`; a Activity lê o
 * arquivo com `source.read(buf)` e entrega os bytes a
 * `LiveStreamSession.writePcm16`. Este teste executa o MESMO fonte, o MESMO
 * laço de leitura e a MESMA sessão que a Activity usa, com a chave ligada,
 * sem Android (por isso não chama o seam completo, que grava no Drive/Log).
 *
 * Prova o que a rodada exige antes da janela:
 * - o PCM sai do arquivo em tempo real (speed=1.0, razão wall/áudio ≈1);
 * - o laço `source.read` entrega todas as amostras ao dono novo;
 * - a chave ligada seleciona `CONTRACT_SESSION` (e não o pipeline antigo);
 * - a sessão dona agenda a primeira passada sobre o áudio injetado.
 */
class Asw5InjecaoPcmTest {

    @Test
    fun pcmInjetadoPelaFonteDoLabChegaAoSessaoDonaComAChaveLigada() {
        val samples = 20_800 // 1,3 s a 16 kHz
        val pcm = ByteArray(samples * 2) { i ->
            if (i % 2 == 0) {
                val v = if ((i / 2) % 2 == 0) 1_000 else -1_000
                (v and 0xFF).toByte()
            } else {
                val v = if ((i / 2) % 2 == 0) 1_000 else -1_000
                ((v shr 8) and 0xFF).toByte()
            }
        }
        val file = File.createTempFile("asw5-injecao-", ".pcm")
        file.deleteOnExit()
        file.writeBytes(pcm)

        // Chave ligada = dono único da captura/decode (ASW4B).
        assertTrue(LiveStreamingLab.enabled(true))
        val owner = LiveStreamOwnership.owner(true)
        assertTrue(LiveStreamOwnership.contractSessionAllowed(owner))

        var stats: PcmSourceStats? = null
        val source = FilePcmSource(
            pcmFile = file,
            speed = 1.0,
            readBytes = 3_200,
            onStats = { stats = it },
        )
        val session = LiveStreamSession(
            generation = 1,
            profile = LiveCadenceProfile.BALANCED,
            route = LiveRouteCost(900L, "R1"),
            agenda = LiveStreamAgenda.PROFILE,
            level = "SEGMENT",
            phaseMs = 0L,
            tailPadMs = 300L,
            initialTdecHatS = 0.9,
        )
        var nowMs = 0L
        session.attach({ nowMs }) { br.gov.sp.pcsp.launcher.livestream.LiveThermalReading.unavailable() }

        // Mesmo laço da captura do dono novo (WhisperActivity, chave ligada).
        val buf = ByteArray(8_192)
        while (true) {
            val n = source.read(buf)
            if (n < 0) break
            if (n == 0) continue
            session.writePcm16(buf.copyOf(n))
        }
        source.close()

        assertEquals("todas as amostras do arquivo chegam à sessão nova", samples.toLong(), session.capturedSamples())
        val s = stats
        assertNotNull("a fonte fechou e reportou o resumo de entrega", s)
        assertTrue("entrega em tempo real 1x (razão ${s!!.ratio})", s.ratio in 0.8..1.2)
        assertEquals("nenhuma amostra perdida na leitura", samples.toLong(), s.samples)

        nowMs = 1_300L
        val plan = session.onTick()
        assertNotNull("o dono novo agenda a passada sobre o PCM injetado", plan)
        assertEquals(0L, plan!!.wsSample)
        assertEquals(samples.toLong(), plan.weSample)
    }
}
