package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.sin

/**
 * INT-35 — testes do ao vivo do microfone vermelho pelo servidor local
 * (Granite/Nemotron), escritos ANTES da correção. O primeiro commit só cria o
 * componente puro com o algoritmo de base extraído da Activity; estes testes
 * falham contra ele (RED) e passam com a correção (GREEN).
 *
 * "Servidor falso" aqui é o resultado de cada upload, entregue na mão ao
 * estado puro: Success(texto) / Failure / atraso (segurar o resultado). Os
 * testes de HTTP real (200, 500, queda, timeout) ficam em
 * LocalServerLiveUploadTest.
 */
class LiveServerLiveSessionTest {

    private val sr = 16_000

    private class Fake : LiveServerLiveSession.Listener {
        val uploads = ArrayList<LiveServerUpload>()
        var concluded = 0
        var changed = 0
        override fun onChanged(session: LiveServerLiveSession) { changed++ }
        override fun onUpload(session: LiveServerLiveSession, upload: LiveServerUpload) { uploads += upload }
        override fun onConcluded(session: LiveServerLiveSession) { concluded++ }
        fun finals(): List<LiveServerUpload> = uploads.filter { it.kind == LiveServerUploadKind.FINAL }
        fun previews(): List<LiveServerUpload> = uploads.filter { it.kind == LiveServerUploadKind.PREVIEW }
    }

    // ------------------------------------------------------------ sinais

    /**
     * "Fala" sintética: ciclos de 200 ms = 150 ms de tom a 440 Hz (amplitude
     * 6000) + 50 ms de tom baixo (amplitude 800, ~-35 dBFS). O p10 dos últimos
     * 600 quadros é o nível baixo (25% dos quadros), então os quadros do tom
     * são fala e os do tom baixo são quietos (~40 ms: nunca uma pausa).
     */
    private fun speech(ms: Int): ShortArray {
        require(ms % 200 == 0) { "fala sintética em ciclos de 200 ms: $ms" }
        val out = ShortArray(sr * ms / 1000)
        val cycle = sr * 200 / 1000
        val tone = sr * 150 / 1000
        for (i in out.indices) {
            val pos = i % cycle
            val amp = if (pos < tone) 6000.0 else 800.0
            out[i] = (amp * sin(2.0 * PI * 440.0 * i / sr)).toInt().toShort()
        }
        return out
    }

    private fun zeros(ms: Int): ShortArray = ShortArray(sr * ms / 1000)

    private fun concat(vararg parts: ShortArray): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) {
            p.copyInto(out, at)
            at += p.size
        }
        return out
    }

    private fun pcm16(shorts: ShortArray): ByteArray {
        val out = ByteArray(shorts.size * 2)
        for (i in shorts.indices) {
            val v = shorts[i].toInt()
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Feed como o microfone entrega: pedaços de 100 ms (1600 amostras). */
    private fun feedAll(
        session: LiveServerLiveSession,
        audio: ShortArray,
        chunkSamples: Int = 1_600,
    ) {
        val bytes = pcm16(audio)
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunkSamples * 2, bytes.size - off)
            session.feed(bytes, off, n)
            off += n
        }
    }

    private fun assertPartition(
        finals: List<LiveServerUpload>,
        totalSamples: Long,
        original: ByteArray,
    ) {
        var next = 0L
        var lastIndex = -1
        val joined = ByteArrayOutputStream()
        for (u in finals) {
            assertTrue("índice de trecho cresce", u.blockIndex > lastIndex)
            lastIndex = u.blockIndex
            assertEquals("início sem lacuna", next, u.startMs * 16L)
            assertEquals("fim declarado = início + amostras", u.startMs * 16L + u.samples, u.endMs * 16L)
            assertEquals("PCM do trecho tem as amostras declaradas", u.samples * 2, u.pcm.size)
            next += u.samples
            joined.write(u.pcm)
        }
        assertEquals("fim no total", totalSamples, next)
        assertArrayEquals("nenhuma amostra perdida ou duplicada", original, joined.toByteArray())
    }

    // --------------------------------------------------- corte em pausa

    @Test
    fun `fala continua de 90 s corta no teto de 30 s sem perder nem duplicar amostras`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = speech(90_000)
        feedAll(session, audio)
        val finals = fake.finals()
        assertEquals("três cortes de teto durante os 90 s", 3, finals.size)
        assertTrue("cada trecho cabe no teto de 30 s", finals.all { it.endMs - it.startMs <= 30_000L })
        assertTrue("sem corte antes de 20 s", finals.all { it.endMs >= 20_000L })
        assertEquals("sem pausa de 800 ms: teto cai no menor energia dos últimos 2 s", 28_160L, finals[0].endMs)
        assertEquals(PreviewBlockClose.CEILING, finals[0].close)
        assertEquals(0, fake.concluded)
        session.stop()
        val all = fake.finals()
        assertEquals(4, all.size)
        assertPartition(all, 90_000L * 16L, pcm16(audio))
        assertEquals(LiveServerPhase.STOPPING, session.phase)
        all.forEach { session.onUploadResult(it.id, LiveServerUploadResult.Success("ok")) }
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `pausa de 800 ms depois de 20 s fecha no inicio da pausa`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = concat(speech(23_000), zeros(1_200), speech(10_000))
        feedAll(session, audio)
        val finals = fake.finals()
        assertEquals("fecha na pausa, sem esperar o teto", 1, finals.size)
        assertEquals(0L, finals[0].startMs)
        assertEquals(22_960L, finals[0].endMs)
        assertEquals(PreviewBlockClose.PAUSE, finals[0].close)
        session.stop()
        val all = fake.finals()
        assertEquals(2, all.size)
        assertEquals(22_960L, all[1].startMs)
        assertEquals(34_200L, all[1].endMs)
        assertPartition(all, 34_200L * 16L, pcm16(audio))
    }

    @Test
    fun `pausa antes dos 20 s nao fecha o trecho`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = concat(speech(10_000), zeros(1_200), speech(20_000))
        feedAll(session, audio)
        val finals = fake.finals()
        assertEquals("só o teto fechou durante a fala", 1, finals.size)
        assertEquals("o corte de pausa em 10 s não conta", 28_160L, finals[0].endMs)
        assertEquals(PreviewBlockClose.CEILING, finals[0].close)
        session.stop()
        assertPartition(fake.finals(), 31_200L * 16L, pcm16(audio))
    }

    @Test
    fun `pausa que comeca antes dos 20 s nao conta como corte de pausa`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = concat(speech(19_400), zeros(2_000), speech(10_000))
        feedAll(session, audio)
        val finals = fake.finals()
        assertEquals(1, finals.size)
        assertTrue("não cortou em 19,4 s", finals[0].endMs >= 20_000L)
        assertEquals(28_160L, finals[0].endMs)
        session.stop()
        assertPartition(fake.finals(), 31_400L * 16L, pcm16(audio))
    }

    @Test
    fun `teto de 30 s volta ao silencio de 300 ms mais recente dos ultimos 10 s`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        // 22,0 s de fala; 0,4 s quieto (curto demais para pausa); 2,6 s fala;
        // 0,3 s quieto (15 quadros — corrida mínima); 5,8 s fala.
        val audio = concat(speech(22_000), zeros(400), speech(2_600), zeros(300), speech(5_800))
        feedAll(session, audio)
        val finals = fake.finals()
        assertEquals(1, finals.size)
        assertEquals("corta no início da corrida quieta que inclui o tom baixo final (24,96 s)", 24_960L, finals[0].endMs)
        assertEquals(PreviewBlockClose.CEILING, finals[0].close)
        session.stop()
        val all = fake.finals()
        assertEquals(2, all.size)
        assertEquals(24_960L, all[1].startMs)
        assertPartition(all, 31_100L * 16L, pcm16(audio))
    }

    @Test
    fun `sem silencio de 300 ms o teto usa o ponto de menor energia dos ultimos 2 s`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = speech(31_000)
        // Um único quadro a 28,6 s com energia bem abaixo do tom baixo (~-58 dBFS).
        val frame = 1_430
        for (i in 0 until 320) {
            audio[frame * 320 + i] = (60.0 * sin(2.0 * PI * 440.0 * i / sr)).toInt().toShort()
        }
        feedAll(session, audio)
        val finals = fake.finals()
        assertEquals(1, finals.size)
        assertEquals("28,6 s = quadro 1430", 28_600L, finals[0].endMs)
        assertEquals(PreviewBlockClose.CEILING, finals[0].close)
        session.stop()
        assertPartition(fake.finals(), 31_000L * 16L, pcm16(audio))
    }

    // ----------------------------------------------------------- Parar

    @Test
    fun `parar aos 5 s envia o resto como definitivo e so conclui depois`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(5_000))
        assertEquals("nada definitivo antes de Parar", 0, fake.finals().size)
        assertTrue("houve prévia durante a fala", fake.previews().isNotEmpty())
        session.stop()
        assertEquals(LiveServerPhase.STOPPING, session.phase)
        val finals = fake.finals()
        assertEquals(1, finals.size)
        assertEquals(0L, finals[0].startMs)
        assertEquals(5_000L, finals[0].endMs)
        assertEquals(80_000, finals[0].samples)
        assertEquals(PreviewBlockClose.STOP, finals[0].close)
        assertEquals("não conclui antes da resposta", 0, fake.concluded)
        session.onUploadResult(finals[0].id, LiveServerUploadResult.Success("cinco segundos"))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(1, fake.concluded)
        assertEquals("cinco segundos", session.displayText)
    }

    @Test
    fun `parar aos 29 s envia o trecho inteiro como definitivo`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(29_000))
        assertEquals(0, fake.finals().size)
        session.stop()
        val finals = fake.finals()
        assertEquals(1, finals.size)
        assertEquals(0L, finals[0].startMs)
        assertEquals(29_000L, finals[0].endMs)
        assertEquals(PreviewBlockClose.STOP, finals[0].close)
        session.onUploadResult(finals[0].id, LiveServerUploadResult.Success("vinte e nove"))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("vinte e nove", session.displayText)
    }

    @Test
    fun `parar aos 30 s espera os definitivos dos cortes e fecha o resto`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = speech(30_000)
        feedAll(session, audio)
        assertEquals("o teto já emitiu o primeiro definitivo", 1, fake.finals().size)
        session.stop()
        val finals = fake.finals()
        assertEquals(2, finals.size)
        assertPartition(finals, 30_000L * 16L, pcm16(audio))
        assertEquals(28_160L, finals[0].endMs)
        assertEquals(28_160L, finals[1].startMs)
        assertEquals(30_000L, finals[1].endMs)
        assertEquals(PreviewBlockClose.STOP, finals[1].close)
        assertEquals(0, fake.concluded)
        session.onUploadResult(finals[1].id, LiveServerUploadResult.Success("B"))
        assertEquals("ainda falta o primeiro", LiveServerPhase.STOPPING, session.phase)
        session.onUploadResult(finals[0].id, LiveServerUploadResult.Success("A"))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("A\nB", session.displayText)
    }

    @Test
    fun `parar aos 31 s fecha o trecho aberto depois do corte de teto`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = speech(31_000)
        feedAll(session, audio)
        session.stop()
        val finals = fake.finals()
        assertEquals(2, finals.size)
        assertEquals(28_160L, finals[0].endMs)
        assertEquals(28_160L, finals[1].startMs)
        assertEquals(31_000L, finals[1].endMs)
        assertPartition(finals, 31_000L * 16L, pcm16(audio))
    }

    @Test
    fun `parar com definitivo pendente espera todos na ordem do audio`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = concat(speech(23_000), zeros(1_200), speech(3_800))
        feedAll(session, audio)
        val first = fake.finals()
        assertEquals(1, first.size)
        assertEquals(22_960L, first[0].endMs)
        session.stop()
        val finals = fake.finals()
        assertEquals(2, finals.size)
        assertEquals(22_960L, finals[1].startMs)
        assertEquals(28_000L, finals[1].endMs)
        assertPartition(finals, 28_000L * 16L, pcm16(audio))
        // o segundo chega primeiro
        session.onUploadResult(finals[1].id, LiveServerUploadResult.Success("SEGUNDO"))
        assertEquals(LiveServerPhase.STOPPING, session.phase)
        assertEquals("SEGUNDO", session.displayText)
        session.onUploadResult(finals[0].id, LiveServerUploadResult.Success("PRIMEIRO"))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("PRIMEIRO\nSEGUNDO", session.displayText)
        assertEquals(1, fake.concluded)
        // toque duplo em Parar não reenvia nada
        session.stop()
        assertEquals(2, fake.finals().size)
        assertEquals(1, fake.concluded)
    }

    // ----------------------------------------------------- nova tentativa

    @Test
    fun `falha do definitivo tenta mais uma vez e usa o texto da segunda`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(21_000))
        session.stop()
        val first = fake.finals().single()
        session.onUploadResult(first.id, LiveServerUploadResult.Failure)
        val finals = fake.finals()
        assertEquals("uma nova tentativa", 2, finals.size)
        val retry = finals[1]
        assertEquals(2, retry.attempt)
        assertEquals(first.blockIndex, retry.blockIndex)
        assertEquals(first.startMs, retry.startMs)
        assertEquals(first.endMs, retry.endMs)
        assertArrayEquals("repetiu o mesmo PCM", first.pcm, retry.pcm)
        assertEquals(LiveServerPhase.STOPPING, session.phase)
        session.onUploadResult(retry.id, LiveServerUploadResult.Success("recuperado"))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("recuperado", session.displayText)
        assertTrue(session.gaps.isEmpty())
    }

    @Test
    fun `duas falhas deixam o trecho nao confirmado com o intervalo e nao tentam de novo`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(21_000))
        session.stop()
        val first = fake.finals().single()
        session.onUploadResult(first.id, LiveServerUploadResult.Failure)
        val retry = fake.finals()[1]
        session.onUploadResult(retry.id, LiveServerUploadResult.Failure)
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("só duas tentativas", 2, fake.finals().size)
        assertEquals(1, session.gaps.size)
        assertEquals(LiveServerGap(0L, 21_000L, "falha no servidor"), session.gaps.single())
        assertTrue(
            "aviso com o intervalo real: ${session.displayText}",
            session.displayText.contains("(falha no servidor; sem transcrição 0-21000 ms)"),
        )
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `duas falhas mantem a previa do trecho no lugar e seguem com o proximo`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(21_000))
        val previewZero = fake.previews().last { it.blockIndex == 0 }
        session.onUploadResult(previewZero.id, LiveServerUploadResult.Success("PRÉVIA ZERO"))
        assertEquals("PRÉVIA ZERO", session.displayText)
        feedAll(session, zeros(1_200))
        val finalZero = fake.finals().single()
        assertEquals(20_960L, finalZero.endMs)
        feedAll(session, speech(4_000))
        session.stop()
        val finals = fake.finals()
        assertEquals(2, finals.size)
        val finalOne = finals[1]
        assertEquals(20_960L, finalOne.startMs)
        assertEquals(26_200L, finalOne.endMs)
        session.onUploadResult(finalZero.id, LiveServerUploadResult.Failure)
        val retry = fake.finals().first { it.attempt == 2 }
        session.onUploadResult(retry.id, LiveServerUploadResult.Failure)
        session.onUploadResult(finalOne.id, LiveServerUploadResult.Success("TEXTO UM"))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(
            "PRÉVIA ZERO\n(falha no servidor; sem transcrição 0-20960 ms)\nTEXTO UM",
            session.displayText,
        )
        assertEquals(LiveServerGap(0L, 20_960L, "falha no servidor"), session.gaps.single())
    }

    @Test
    fun `cancelar na conclusao nao repete o definitivo e ignora resultados atrasados`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(10_000))
        session.stop()
        val final = fake.finals().single()
        session.cancel()
        assertEquals(LiveServerPhase.CANCELLED, session.phase)
        assertFalse(session.isUploadWanted(final.id))
        session.onUploadResult(final.id, LiveServerUploadResult.Failure)
        assertEquals("cancelado não faz nova tentativa", 1, fake.finals().size)
        session.onUploadResult(final.id, LiveServerUploadResult.Success("NÃO PODE"))
        // INT-36 §2.3 — o trecho pendente fica marcado com o intervalo; sem
        // prévia recebida, o aviso é a única saída. Cancelar antes de parar
        // continua sem marcar nada (teste seguinte).
        assertEquals("(cancelado; sem transcrição 0-10000 ms)", session.displayText)
        assertEquals(listOf(LiveServerGap(0L, 10_000L, "cancelado")), session.gaps)
        assertEquals(0, fake.concluded)
        session.stop()
        assertEquals(LiveServerPhase.CANCELLED, session.phase)
    }

    @Test
    fun `cancelar antes de parar para de aceitar audio`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(3_000))
        val before = session.totalSamples
        session.cancel()
        feedAll(session, speech(3_000))
        assertEquals(before, session.totalSamples)
        assertEquals(LiveServerPhase.CANCELLED, session.phase)
    }

    // ---------------------------------------------------------- ordem

    @Test
    fun `previa atrasada nunca substitui texto definitivo`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(21_000))
        val lastPreview = fake.previews().last { it.blockIndex == 0 }
        feedAll(session, zeros(1_200))
        val finalZero = fake.finals().single()
        session.onUploadResult(finalZero.id, LiveServerUploadResult.Success("DEFINITIVO ZERO"))
        assertEquals("DEFINITIVO ZERO", session.displayText)
        session.onUploadResult(lastPreview.id, LiveServerUploadResult.Success("PRÉVIA ATRASADA"))
        assertEquals("DEFINITIVO ZERO", session.displayText)
    }

    @Test
    fun `previa antiga por id nao substitui a previa atual`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, speech(3_000))
        val previews = fake.previews()
        assertEquals(3, previews.size) // 1 s, 2 s, 3 s
        session.onUploadResult(previews[1].id, LiveServerUploadResult.Success("antiga"))
        assertEquals("prévia antiga não vale depois de pedida a mais nova", "", session.displayText)
        session.onUploadResult(previews[2].id, LiveServerUploadResult.Success("atual"))
        assertEquals("atual", session.displayText)
        session.onUploadResult(previews[1].id, LiveServerUploadResult.Success("antiga de novo"))
        assertEquals("atual", session.displayText)
    }

    @Test
    fun `resultados fora de ordem nao mudam a ordem do audio no texto`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = concat(speech(23_000), zeros(1_200), speech(3_800))
        feedAll(session, audio)
        session.stop()
        val finals = fake.finals()
        assertEquals(2, finals.size)
        session.onUploadResult(finals[1].id, LiveServerUploadResult.Success("SEGUNDO"))
        assertEquals(LiveServerPhase.STOPPING, session.phase)
        session.onUploadResult(finals[0].id, LiveServerUploadResult.Success("PRIMEIRO"))
        assertEquals("PRIMEIRO\nSEGUNDO", session.displayText)
    }

    // -------------------------------------------------------- previa t=

    @Test
    fun `t de 1 s manda previa do trecho aberto a cada segundo ate 29 s`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val audio = speech(5_000)
        feedAll(session, audio)
        val previews = fake.previews()
        assertEquals(5, previews.size)
        previews.forEachIndexed { i, p ->
            val sec = i + 1
            assertEquals("início do trecho", 0L, p.startMs)
            assertEquals(sec * 1000L, p.endMs)
            assertEquals("prévia = PCM do trecho aberto", sec * 16_000, p.samples)
            assertEquals(0, p.blockIndex)
            assertArrayEquals(
                "prévia é prefixo exato do áudio",
                pcm16(audio).copyOfRange(0, sec * 16_000 * 2),
                p.pcm,
            )
        }
    }

    @Test
    fun `t de 10 s manda previa em 10 s e 20 s do trecho aberto`() {
        val fake = Fake()
        val session = LiveServerLiveSession(10_000L, fake)
        feedAll(session, speech(25_000))
        val previews = fake.previews()
        assertEquals(2, previews.size)
        assertEquals(listOf(10_000L, 20_000L), previews.map { it.endMs })
        assertEquals(listOf(160_000, 320_000), previews.map { it.samples })
    }

    @Test
    fun `t de 30 s nao manda previa`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        feedAll(session, speech(25_000))
        assertTrue(fake.previews().isEmpty())
    }

    @Test
    fun `previa depois do corte usa so o audio do trecho novo`() {
        val fake = Fake()
        val session = LiveServerLiveSession(10_000L, fake)
        val audio = concat(speech(21_000), zeros(1_200), speech(10_000))
        feedAll(session, audio)
        val previews = fake.previews()
        assertEquals("duas do trecho 0 e uma do trecho 1", 3, previews.size)
        assertEquals(listOf(0, 0, 1), previews.map { it.blockIndex })
        val doNovo = previews.last()
        assertEquals(20_960L, doNovo.startMs)
        assertEquals("prévia sai no pedaço seguinte ao marco de 10 s do trecho", 31_000L, doNovo.endMs)
        val whole = pcm16(audio)
        assertArrayEquals(
            "a prévia do trecho novo começa no corte (20,96 s)",
            whole.copyOfRange(20_960 * 16 * 2, 31_000 * 16 * 2),
            doNovo.pcm,
        )
    }

    // ---------------------------------------------------------- pausa

    @Test
    fun `pausar e retomar nao consome amostras nem reinicia o trecho`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        val a = speech(3_000)
        val b = speech(3_000)
        feedAll(session, a)
        // pausa: a Activity não alimenta o componente (o laço descarta o áudio lido)
        val pausedAt = session.totalSamples
        assertEquals(3_000L * 16L, pausedAt)
        feedAll(session, b)
        assertEquals(6_000L * 16L, session.totalSamples)
        session.stop()
        val finals = fake.finals()
        assertEquals(1, finals.size)
        assertEquals(0L, finals[0].startMs)
        assertEquals(6_000L, finals[0].endMs)
        assertArrayEquals("áudio ativo contíguo, sem buraco da pausa", pcm16(concat(a, b)), finals[0].pcm)
        val previews = fake.previews()
        assertEquals("prévias seguem o relógio do trecho (4 s ao retomar)", listOf(1000L, 2000L, 3000L, 4000L, 5000L, 6000L), previews.map { it.endMs })
    }

    // ------------------------------------------------------- silencio

    @Test
    fun `audio so de silencio nao gera texto nem pedido ao servidor`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, zeros(10_000))
        assertTrue("nenhuma prévia de silêncio", fake.uploads.isEmpty())
        session.stop()
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertTrue("nenhum definitivo de silêncio", fake.uploads.isEmpty())
        assertEquals("", session.displayText)
        assertTrue(session.gaps.isEmpty())
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `trinta segundos de silencio puro nao geram texto nem pedido`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, zeros(30_000))
        session.stop()
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertTrue("silêncio digital comprovado não vira upload: ${fake.uploads.map { it.kind to it.endMs }}", fake.uploads.isEmpty())
        assertEquals("", session.displayText)
    }

    // ---------------------------------------------- segmentador e ring

    @Test
    fun `ring de 24 s nao cobre bloco de 30 s e o lookback de 36 s cobre`() {
        val zerosBytes = ByteArray(30_000 * 16 * 2)
        fun segmenter(lookbackMs: Long) = PreviewBlockSegmenter(
            ceilingSamples = 30_000L * 16L,
            floorSamples = 20_000L * 16L,
            rule = PreviewBlockSpeechRule.CORTE_NO_SILENCIO,
            minPauseSamples = 800L * 16L,
            lookbackMs = lookbackMs,
        )
        val antigo = segmenter(PreviewBlockSegmenter.LOOKBACK_MS)
        antigo.feed(zerosBytes)
        assertFalse(
            "com 24 s o bloco de 30 s não é provável silêncio (fica fora do ring)",
            antigo.isProvablySilent(0L, 30_000L * 16L),
        )
        val novo = segmenter(36_000L)
        novo.feed(zerosBytes)
        assertTrue(novo.isProvablySilent(0L, 30_000L * 16L))
    }

    @Test
    fun `segmentador configurado para 30 s confere os cortes do ao vivo do servidor`() {
        val seg = LiveServerCut.newSegmenter()
        assertEquals(30_000L * 16L, seg.ceilingSamples)
        assertEquals(20_000L * 16L, seg.floorSamples)
        assertEquals(800L * 16L, seg.minPauseSamples)
        assertEquals(36_000L, seg.lookbackMs)
        assertEquals(PreviewBlockSpeechRule.CORTE_NO_SILENCIO, seg.rule)
        // Whisper continua com o default de 2 s de piso, 20 s de teto, 24 s de ring
        val whisper = PreviewBlockSegmenter()
        assertEquals(PreviewBlockSegmenter.FLOOR_MS * 16L, whisper.floorSamples)
        assertEquals(PreviewBlockSegmenter.CEILING_MS * 16L, whisper.ceilingSamples)
        assertEquals(PreviewBlockSegmenter.LOOKBACK_MS, whisper.lookbackMs)
    }
}
