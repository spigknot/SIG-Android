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
    fun leituraDetalhadaTrazPedidoEntregueOrigemEAlinhamento() {
        val buffer = LiveRollingAudioBuffer()
        buffer.writePcm16(ByteArray(32_000))
        val r = buffer.readWindow(0, 16_000, padSamples = 4_800)
        assertTrue(r.audioCompleto)
        assertEquals(16_000 + 4_800, r.deliveredSamples)
        assertEquals(16_000 + 4_800, r.requestedSamples)
        assertEquals((16_000 + 4_800) * 2L, r.requestedBytes)
        assertEquals(r.bytes.size.toLong(), r.deliveredBytes)
        assertEquals("anel", r.origin)
        assertEquals("par", r.alignment)
        assertTrue(LivePcmWindowGate.usable(r))
    }

    @Test
    fun anelDescartadoReportaNaoCompletoENaoMascaraPerda() {
        val buffer = LiveRollingAudioBuffer(ringCapacityBytes = 32_000) // 1 s
        buffer.writePcm16(ByteArray(64_000)) // 2 s: primeiros 32.000 B saíram
        val velha = buffer.readWindow(0, 8_000)
        assertFalse(velha.audioCompleto)
        assertTrue(velha.bytes.isEmpty())
        assertEquals(8_000, velha.missingSamples)
        assertFalse(LivePcmWindowGate.usable(velha))
        val parcial = buffer.readWindow(12_000, 20_000)
        assertFalse(parcial.audioCompleto)
        assertEquals(4_000, parcial.deliveredSamples)
        assertEquals(4_000, parcial.missingSamples)
        val msg = LivePcmWindowGate.failureMessage(parcial)
        assertTrue(msg.contains("pedido=") && msg.contains("entregue=") && msg.contains("origem=anel") && msg.contains("alinhamento=par"))
    }

    @Test
    fun cadencia25sComAnelDe30sDetectaJanelaAntigaEParcial() {
        val buffer = LiveRollingAudioBuffer()
        val bloco = 40_000 // 2,5 s
        for (i in 0 until 40) {
            buffer.writePcm16(ByteArray(bloco * 2))
            val capturado = (i + 1).toLong() * bloco
            if (capturado >= 12L * 16_000L) {
                val janela = buffer.readWindow(capturado - 12L * 16_000L, capturado)
                assertTrue("janela recente tem de estar inteira no anel", janela.audioCompleto)
            }
        }
        val total = 40L * bloco // 100 s
        val antiga = buffer.readWindow(0, 12L * 16_000L)
        assertFalse(antiga.audioCompleto)
        assertTrue(antiga.bytes.isEmpty())
        val parcial = buffer.readWindow(total - 35L * 16_000L, total - 23L * 16_000L)
        assertFalse(parcial.audioCompleto)
        assertTrue(parcial.deliveredSamples in 1 until 12L * 16_000L)
        assertTrue(parcial.missingSamples > 0L)
    }

    @Test
    fun byteImparNaoViraAmostraEAOrigemContinuaAnel() {
        val buffer = LiveRollingAudioBuffer()
        assertEquals(2L, buffer.writePcm16(byteArrayOf(1, 2, 3)))
        val r = buffer.readWindow(0, 1)
        assertTrue(r.audioCompleto)
        assertEquals("par", r.alignment)
        assertEquals("anel", r.origin)
        val spool = LiveRollingAudioBuffer(spoolCapacityBytes = 1_000)
        spool.writePcm16(ByteArray(64_000))
        spool.spoolExcess(1_000)
        assertEquals(0L, spool.spoolExcess(1_500)) // 750 amostras perdidas
        assertEquals(750L, spool.lostSamples())
        assertEquals("anel", spool.readWindow(0, 16_000).origin)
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
