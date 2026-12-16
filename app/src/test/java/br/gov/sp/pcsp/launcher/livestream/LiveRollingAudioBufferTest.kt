package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW4 — buffer rolante (anel 30 s / spool / cobertura) e chave de laboratório.
 *
 * O buffer é o mesmo do núcleo (ASW1ZB): 30 s = 960.000 B, 2 B/amostra a
 * 16 kHz, spool de 256 MiB e perda sempre contada.
 */
class LiveRollingAudioBufferTest {

    @Test
    fun anelTem30SegundosEmBytes() {
        assertEquals(960_000L, Pcm.RING_BYTES)
        assertEquals(30L, Pcm.RING_SECONDS)
        assertEquals(32_000L, Pcm.bytesForSeconds(1))
        assertEquals(500L, Pcm.samplesForBytes(1_000L))
    }

    @Test
    fun escritaRetemAmostrasEOMaisAntigoSaiPelaFrente() {
        val buffer = LiveRollingAudioBuffer()
        buffer.writePcm16(ByteArray(32_000)) // 1 s
        assertEquals(16_000L, buffer.retainedSamples())
        val lido = buffer.readRange(0, 16_000)
        assertEquals(32_000, lido.size)
    }

    @Test
    fun leituraForaDoRetidoEhVaziaNuncaInvertida() {
        val buffer = LiveRollingAudioBuffer()
        buffer.writePcm16(ByteArray(32_000))
        assertTrue(buffer.readRange(0, 8_000).isNotEmpty())
        assertTrue(buffer.readRange(32_000, 48_000).isEmpty())
    }

    @Test
    fun coberturaMedeGapsRuidoRepetido() {
        val buffer = LiveRollingAudioBuffer()
        buffer.addAnalysed(0, 4_000)
        buffer.addAnalysed(6_000, 10_000)
        assertEquals(listOf(4_000L until 6_000L), buffer.coverageGaps(0, 10_000))
        buffer.addAnalysed(2_000, 8_000) // sobreposição = repetição; fecha a lacuna
        assertTrue(buffer.coverageGaps(0, 10_000).isEmpty())
        assertTrue(buffer.repeatedSamples() > 0)
    }

    @Test
    fun passadaFinalVaiAteFimDoAudioMais300ms() {
        val buffer = LiveRollingAudioBuffer()
        assertEquals(16_000L * 10 + 300L * 16, buffer.finalDecodeEndSample(16_000L * 10))
    }

    @Test
    fun spoolSaturadoContaPerdaEmAmostras() {
        val buffer = LiveRollingAudioBuffer(spoolCapacityBytes = 1_000L)
        assertEquals(1_000L, buffer.spoolExcess(1_000L))
        assertEquals(0L, buffer.spoolExcess(1_500L)) // sem espaço: 1.500 B = 750 amostras perdidas
        assertEquals(750L, buffer.lostSamples())
    }

    @Test
    fun chaveDeLaboratorioNasceDesligada() {
        assertFalse(LiveStreamingLab.DEFAULT_ENABLED)
        assertFalse(LiveStreamingLab.enabled(null))
        assertTrue(LiveStreamingLab.enabled(true))
        assertEquals("desligada", LiveStreamingLab.stateLabel(false))
        assertEquals("ligada", LiveStreamingLab.stateLabel(true))
        assertEquals("live_stream_committer_enabled", LiveStreamingLab.PREF_KEY)
    }
}
