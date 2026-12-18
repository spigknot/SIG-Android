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
    fun anelDescartadoEhLidoNoSpoolEJanelaAntigaFicaCompleta() {
        // ASW5F §1: o que sai do anel de 1 s vai para o spool em arquivo; a
        // janela antiga continua legível inteira (sem falso "PCM incompleto").
        val buffer = LiveRollingAudioBuffer(ringCapacityBytes = 32_000) // 1 s
        buffer.writePcm16(ByteArray(64_000)) // 2 s: 1 s saiu do anel para o spool
        val velha = buffer.readWindow(0, 8_000)
        assertTrue("janela antiga inteira via spool", velha.audioCompleto)
        assertEquals(8_000, velha.deliveredSamples)
        assertEquals("spool", velha.origin)
        assertTrue(LivePcmWindowGate.usable(velha))
        val cruzada = buffer.readWindow(12_000, 20_000)
        assertTrue("janela que cruza anel+spool inteira", cruzada.audioCompleto)
        assertEquals(8_000, cruzada.deliveredSamples)
        assertEquals("anel+spool", cruzada.origin)
    }

    @Test
    fun falhaDeIoNoSpoolReportaNaoCompletoEPerdaHonesta() {
        // A perda honesta continua existindo para falha REAL de I/O: o gate
        // recusa a janela parcial, conta amostras perdidas e nunca mascara.
        val buffer = LiveRollingAudioBuffer(ringCapacityBytes = 32_000) // 1 s
        buffer.historico.ioOk = false
        buffer.writePcm16(ByteArray(64_000)) // 2 s: 1 s expulsa do anel, I/O falha
        assertTrue(buffer.historico.lostSamples > 0L)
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
    fun cadencia25sJanelaDe32sDoLongoEntregueInteira() {
        // ASW5F §1 — cenário Longo (cadência 2,5 s): janela de 32 s (maior que
        // o anel de 30 s) lida inteira combinando anel+spool; 0 amostras
        // faltantes. Mutante "só anel" = ioOk=false faz este teste falhar.
        val buffer = LiveRollingAudioBuffer()
        val bloco = 40_000 // 2,5 s
        var janelas32 = 0
        for (i in 0 until 40) {
            buffer.writePcm16(ByteArray(bloco * 2))
            val capturado = (i + 1).toLong() * bloco
            if (capturado >= 32L * 16_000L) {
                val janela = buffer.readWindow(capturado - 32L * 16_000L, capturado)
                assertTrue("janela de 32 s inteira na passada ${i + 1}: ${janela.origin}", janela.audioCompleto)
                assertEquals(32L * 16_000L, janela.deliveredSamples)
                assertEquals(0L, janela.missingSamples)
                assertTrue(LivePcmWindowGate.usable(janela))
                janelas32 += 1
            }
        }
        assertTrue("houve janelas de 32 s", janelas32 > 0)
        // Memória medida (100 s escritos): o anel em RAM fica com 30 s
        // (960.000 B) e o spool em ARQUIVO guarda os 70 s expulsos
        // (1.120.000 amostras = 2.240.000 B), sem crescer o heap com o total.
        assertEquals(480_000L, buffer.ring.occupancySamples())
        assertEquals(960_000L, buffer.ring.occupancySamples() * Pcm.BYTES_PER_SAMPLE)
        assertEquals(70L * 16_000L, buffer.historico.storedSamples)
        assertEquals(2_240_000L, buffer.historico.storedSamples * Pcm.BYTES_PER_SAMPLE)
        // Mutante: leitura só do anel (spool desligado) → a de 32 s fica parcial.
        val soAnel = LiveRollingAudioBuffer()
        soAnel.historico.ioOk = false
        for (i in 0 until 40) soAnel.writePcm16(ByteArray(bloco * 2))
        val total = 40L * bloco
        val mutante = soAnel.readWindow(total - 32L * 16_000L, total)
        assertFalse("mutante só-anel tem de falhar a janela de 32 s", mutante.audioCompleto)
        assertTrue(mutante.missingSamples > 0L)
        assertFalse(LivePcmWindowGate.usable(mutante))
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
