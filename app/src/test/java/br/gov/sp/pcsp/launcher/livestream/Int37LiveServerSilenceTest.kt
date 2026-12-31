package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * INT-37 — silêncio sem aviso falso no ao vivo pelo servidor.
 *
 * Escritos ANTES da correção, contra a base `731d3830e` (INT-36 publicada):
 * - os casos de detector `NoSpeech` consultam `EmptyNoSpeech` por reflexão para
 *   o RED ser execução vermelha de verdade (o resultado ainda não existe na
 *   base), como os testes da INT-36 fizeram com `ConnectionFailure`;
 * - os casos de fala/dúvida com resposta vazia usam `Success("")`, que já
 *   existe na base, e falham nas asserções da frase nova.
 *
 * Cobertura do prompt §2: 30 s e 3 min de ruído de sala (microfone real nunca
 * entrega zero digital), silêncio no fim da gravação, tosse/batida sem fala,
 * fala baixa com resposta vazia, prévia com texto e definitivo vazio, detector
 * ausente (dúvida), `NoSpeech` depois de fala detectada e Cancelar durante a
 * checagem. Também confere que todo o áudio continua sendo enviado, em
 * partição contígua, e que o PCM é liberado.
 */
class Int37LiveServerSilenceTest {

    private val sr = 16_000
    private val emptyReason = "o servidor não devolveu texto"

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

    /** Alimenta e responde aos definitivos, como o executor de upload faria. */
    private inner class Runner(
        private val session: LiveServerLiveSession,
        private val fake: Fake,
        private val answer: (LiveServerUpload) -> LiveServerUploadResult,
    ) {
        private val answered = HashSet<Long>()

        fun pump() {
            var progress = true
            while (progress) {
                progress = false
                for (u in fake.finals()) {
                    if (answered.add(u.id)) {
                        session.onUploadResult(u.id, answer(u))
                        progress = true
                    }
                }
            }
        }

        fun feed(audio: ShortArray, chunkSamples: Int = 1_600) {
            val bytes = pcm16(audio)
            var off = 0
            while (off < bytes.size) {
                val n = minOf(chunkSamples * 2, bytes.size - off)
                session.feed(bytes, off, n)
                off += n
                pump()
            }
        }

        fun stop() {
            session.stop()
            pump()
        }
    }

    /**
     * `LiveServerUploadResult.EmptyNoSpeech` (novo na INT-37): não existe em
     * `731d3830e`, por isso é buscado por nome — o RED é falha de execução, não
     * de compilação.
     */
    private fun emptyNoSpeech(): LiveServerUploadResult =
        Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerUploadResult\$EmptyNoSpeech")
            .getField("INSTANCE").get(null) as LiveServerUploadResult

    /** INT-38 — vereditos explicitos de fala e duvida do detector. */
    private fun emptySpeech(): LiveServerUploadResult =
        Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerUploadResult\$EmptySpeech")
            .getField("INSTANCE").get(null) as LiveServerUploadResult

    private fun emptyDoubt(): LiveServerUploadResult =
        Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerUploadResult\$EmptyDoubt")
            .getField("INSTANCE").get(null) as LiveServerUploadResult

    // ------------------------------------------------------------- sinais

    /** Ruído de sala não digital: uniforme ±700 ≈ RMS −38 dBFS (o microfone real nunca dá zero). */
    private fun roomNoise(ms: Int, seed: Long = 7L, amplitude: Int = 700): ShortArray {
        val rnd = Random(seed)
        return ShortArray((sr.toLong() * ms / 1000).toInt()) {
            (rnd.nextInt(2 * amplitude + 1) - amplitude).toShort()
        }
    }

    private fun zeros(ms: Int): ShortArray = ShortArray((sr.toLong() * ms / 1000).toInt())

    /** Fala baixa: 180 Hz modulados, pico ~900 (~−31 dBFS). */
    private fun lowSpeech(ms: Int): ShortArray {
        val out = ShortArray((sr.toLong() * ms / 1000).toInt())
        for (i in out.indices) {
            val t = i.toDouble() / sr
            val envelope = 0.55 + 0.45 * sin(2.0 * PI * 3.0 * t)
            out[i] = (900.0 * envelope * sin(2.0 * PI * 180.0 * t)).toInt().toShort()
        }
        return out
    }

    /** Tosse: rajada de 900 Hz com decaimento de 50 ms. */
    private fun cough(ms: Int): ShortArray {
        val out = ShortArray((sr.toLong() * ms / 1000).toInt())
        val tau = sr * 0.05
        for (i in out.indices) {
            out[i] = (12_000.0 * exp(-i / tau) * sin(2.0 * PI * 900.0 * i / sr)).toInt().toShort()
        }
        return out
    }

    /** Batida: grave de 80 Hz com decaimento de 30 ms. */
    private fun thump(ms: Int): ShortArray {
        val out = ShortArray((sr.toLong() * ms / 1000).toInt())
        val tau = sr * 0.03
        for (i in out.indices) {
            out[i] = (13_000.0 * exp(-i / tau) * sin(2.0 * PI * 80.0 * i / sr)).toInt().toShort()
        }
        return out
    }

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

    private fun feedAll(session: LiveServerLiveSession, audio: ShortArray, chunkSamples: Int = 1_600) {
        val bytes = pcm16(audio)
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunkSamples * 2, bytes.size - off)
            session.feed(bytes, off, n)
            off += n
        }
    }

    private fun assertPartition(finals: List<LiveServerUpload>) {
        assertTrue("há definitivos", finals.isNotEmpty())
        assertEquals("primeiro começa em 0", 0L, finals.first().startMs)
        for (i in 1 until finals.size) {
            assertEquals("partição contígua no definitivo $i", finals[i - 1].endMs, finals[i].startMs)
        }
    }

    // ------------------------------------------------- ruído de sala (30 s)

    @Test
    fun `ruido de sala de 30 s com resposta vazia e sem fala fecha sem texto nem aviso`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake) // t=30: sem prévias
        val runner = Runner(session, fake) { emptyNoSpeech() }
        val audio = roomNoise(30_000)

        runner.feed(audio)
        runner.stop()

        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertTrue("sem texto: '${session.displayText}'", session.displayText.isEmpty())
        assertTrue("sem aviso: ${session.gaps}", session.gaps.isEmpty())
        val finals = fake.finals()
        assertTrue("teto + resto: ao menos dois definitivos (foram ${finals.size})", finals.size >= 2)
        val blocks = session.blocksInfo
        assertEquals("um bloco por definitivo", finals.size, blocks.size)
        assertTrue("todos confirmados: ${blocks.map { it.state }}", blocks.all { it.state == LiveServerBlockState.CONFIRMED })
        assertTrue("todos vazios", blocks.all { it.finalText.isNullOrEmpty() })
        assertTrue("uma tentativa por trecho", finals.all { it.attempt == 1 })
        assertEquals("nenhuma amostra descartada", audio.size.toLong(), finals.sumOf { it.samples.toLong() })
        assertPartition(finals)
        assertEquals("o trecho inteiro passou pela sessão", audio.size.toLong(), session.totalSamples)
        assertEquals(0L, session.retainedPcmBytes)
        assertEquals(1, fake.concluded)
    }

    // ------------------------------------------------ ruído de sala (3 min)

    @Test
    fun `ruido de sala de 3 min com resposta vazia e sem fala nao gera aviso nem perda`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { emptyNoSpeech() }
        val audio = roomNoise(180_000, seed = 11L)

        runner.feed(audio)
        runner.stop()

        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        val finals = fake.finals()
        val blocks = session.blocksInfo
        assertTrue("3 min produzem vários blocos (foram ${blocks.size})", blocks.size >= 6)
        assertTrue("todos confirmados: ${blocks.map { it.state }}", blocks.all { it.state == LiveServerBlockState.CONFIRMED })
        assertTrue("todos vazios", blocks.all { it.finalText.isNullOrEmpty() })
        assertTrue("sem aviso", session.gaps.isEmpty())
        assertEquals("", session.displayText)
        assertEquals("uma tentativa por trecho", finals.size, blocks.size)
        assertTrue("uma tentativa por trecho", finals.all { it.attempt == 1 })
        assertEquals("nenhuma amostra descartada", audio.size.toLong(), finals.sumOf { it.samples.toLong() })
        assertPartition(finals)
        assertEquals("o áudio inteiro passou pela sessão", audio.size.toLong(), session.totalSamples)
        assertEquals(0L, session.retainedPcmBytes)
        assertEquals(1, fake.concluded)
    }

    // ----------------------------------------- silêncio no fim da gravação

    @Test
    fun `silencio digital no fim da gravacao vira trecho silencioso sem aviso`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { emptyNoSpeech() }
        val audio = concat(roomNoise(25_000, seed = 3L), zeros(10_000))

        runner.feed(audio)
        runner.stop()

        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        val blocks = session.blocksInfo
        assertTrue("o último bloco é silêncio digital provado", blocks.last().silent)
        assertEquals("silêncio digital provado não vai ao servidor", blocks.count { !it.silent }, fake.finals().size)
        assertTrue("todos confirmados: ${blocks.map { it.state }}", blocks.all { it.state == LiveServerBlockState.CONFIRMED })
        assertTrue("sem aviso", session.gaps.isEmpty())
        assertEquals("", session.displayText)
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `ruido seguido de zeros dentro do ultimo trecho fecha vazio sem aviso`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { emptyNoSpeech() }
        val audio = concat(roomNoise(12_000, seed = 5L), zeros(4_000))

        runner.feed(audio)
        runner.stop()

        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        val finals = fake.finals()
        assertEquals("um definitivo com o trecho inteiro", 1, finals.size)
        assertEquals(16_000L, finals.single().endMs)
        assertEquals(audio.size.toLong(), finals.single().samples.toLong())
        assertEquals("CONFIRMED", session.blocksInfo.single().state.name)
        assertTrue("sem aviso", session.gaps.isEmpty())
        assertEquals("", session.displayText)
    }

    // -------------------------------------------- tosse / batida sem fala

    @Test
    fun `tosse ou batida sem fala com resposta vazia nao geram aviso`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { emptyNoSpeech() }
        val audio = concat(roomNoise(1_000, seed = 13L), cough(250), roomNoise(300, seed = 17L), thump(80), roomNoise(700, seed = 19L))

        runner.feed(audio)
        runner.stop()

        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(2_330L, fake.finals().single().endMs)
        assertEquals("CONFIRMED", session.blocksInfo.single().state.name)
        assertTrue("sem aviso", session.gaps.isEmpty())
        assertEquals("", session.displayText)
    }

    // ------------------------------------------ fala baixa com resposta vazia

    @Test
    fun `fala baixa com resposta vazia tenta de novo e avisa que o servidor nao devolveu texto`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { emptySpeech() }
        val audio = lowSpeech(8_000)

        runner.feed(audio)
        runner.stop()

        assertEquals(2, fake.finals().size)
        assertEquals("nova tentativa", 2, fake.finals()[1].attempt)
        assertEquals(LiveServerBlockState.UNCONFIRMED, session.blocksInfo.single().state)
        assertEquals(listOf(LiveServerGap(0L, 8_000L, emptyReason)), session.gaps)
        assertEquals("($emptyReason; sem transcrição 0-8000 ms)", session.displayText)
        assertFalse("não pode dizer que o servidor falhou: '${session.displayText}'", session.displayText.contains("falha no servidor"))
        assertEquals(0L, session.retainedPcmBytes)
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `sem detector a resposta vazia fica na duvida e avisa com a frase nova`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        // Sem veredito NoSpeech do detector (ausente/falhou/lento), a Activity
        // entrega EmptyDoubt — a dúvida mantém o aviso.
        val runner = Runner(session, fake) { emptyDoubt() }
        val audio = roomNoise(8_000, seed = 23L)

        runner.feed(audio)
        runner.stop()

        assertEquals(2, fake.finals().size)
        assertEquals("UNCONFIRMED", session.blocksInfo.single().state.name)
        assertEquals(emptyReason, session.gaps.single().reason)
        assertEquals("($emptyReason; sem transcrição 0-8000 ms)", session.displayText)
        assertFalse(session.displayText.contains("falha no servidor"))
    }

    @Test
    fun `NoSpeech na segunda vazia nao apaga a fala que a primeira ja indicou`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        val runner = Runner(session, fake) { u ->
            if (u.attempt == 1) emptySpeech() else emptyNoSpeech()
        }

        runner.feed(lowSpeech(8_000))
        runner.stop()

        assertEquals(2, fake.finals().size)
        assertEquals("UNCONFIRMED", session.blocksInfo.single().state.name)
        assertEquals(emptyReason, session.gaps.single().reason)
        assertEquals("($emptyReason; sem transcrição 0-8000 ms)", session.displayText)
    }

    // --------------------------------------- prévia com texto + final vazio

    @Test
    fun `previa com texto e definitivo vazio mantem retry, previa e o aviso novo`() {
        val fake = Fake()
        val session = LiveServerLiveSession(1_000L, fake)
        feedAll(session, lowSpeech(10_000))
        val preview = fake.previews().last { it.blockIndex == 0 }
        session.onUploadResult(preview.id, LiveServerUploadResult.Success("PRÉVIA DO TRECHO"))
        assertEquals("PRÉVIA DO TRECHO", session.displayText)
        session.stop()
        val first = fake.finals().single()
        session.onUploadResult(first.id, emptyNoSpeech())
        val finals = fake.finals()
        assertEquals("prévia com texto mantém a regra da INT-36 (mais uma tentativa)", 2, finals.size)
        assertEquals(2, finals[1].attempt)
        assertEquals("a prévia continua na tela", "PRÉVIA DO TRECHO", session.displayText)

        session.onUploadResult(finals[1].id, emptyNoSpeech())
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals("UNCONFIRMED", session.blocksInfo.single().state.name)
        assertEquals(emptyReason, session.gaps.single().reason)
        assertEquals("PRÉVIA DO TRECHO\n($emptyReason; sem transcrição 0-10000 ms)", session.displayText)
        assertEquals(0L, session.retainedPcmBytes)
    }

    // ------------------------------------------------ Cancelar na checagem

    @Test
    fun `cancelar durante a checagem cancela o trecho e ignora o resultado atrasado`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        feedAll(session, roomNoise(8_000, seed = 29L))
        session.stop()
        val pending = fake.finals().single()
        // Enquanto a Activity roda o detector, o definitivo segue pendente.
        assertEquals(LiveServerBlockState.FINAL_PENDING, session.blocksInfo.single().state)
        assertEquals(1, session.pendingFinalCount)
        assertTrue(session.isUploadWanted(pending.id))

        session.cancel()

        assertEquals(LiveServerPhase.CANCELLED, session.phase)
        assertEquals(LiveServerBlockState.CANCELLED, session.blocksInfo.single().state)
        assertEquals(listOf(LiveServerGap(0L, 8_000L, "cancelado")), session.gaps)
        assertTrue(session.displayText.contains("(cancelado; sem transcrição 0-8000 ms)"))
        assertFalse(session.isUploadWanted(pending.id))
        assertEquals(0L, session.retainedPcmBytes)

        // Resultado atrasado do detector/servidor não muda nada e não reenvia.
        session.onUploadResult(pending.id, emptyNoSpeech())
        session.onUploadResult(pending.id, emptyDoubt())
        assertEquals(LiveServerPhase.CANCELLED, session.phase)
        assertEquals(1, fake.finals().size)
        assertEquals(0, fake.concluded)
        assertTrue(session.displayText.contains("(cancelado; sem transcrição 0-8000 ms)"))
    }
}
