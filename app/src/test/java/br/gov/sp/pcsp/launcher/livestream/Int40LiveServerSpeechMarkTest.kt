package br.gov.sp.pcsp.launcher.livestream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import java.util.Random

/**
 * INT-40 — o definitivo que veio com texto é mostrado inteiro na hora e o
 * detector de fala, rodando em paralelo, só pode acrescentar a linha de
 * conferência quando o veredito é `NO_SPEECH`.
 *
 * Escrito ANTES da correção contra `d6dfed41d`: os métodos e campos novos são
 * consultados por reflexão para o RED ser falha de execução, não de compilação.
 */
class Int40LiveServerSpeechMarkTest {

    private val sr = 16_000

    private class Fake : LiveServerLiveSession.Listener {
        val uploads = ArrayList<LiveServerUpload>()
        var concluded = 0
        var changed = 0
        override fun onChanged(session: LiveServerLiveSession) { changed++ }
        override fun onUpload(session: LiveServerLiveSession, upload: LiveServerUpload) { uploads += upload }
        override fun onConcluded(session: LiveServerLiveSession) { concluded++ }
        fun finals(): List<LiveServerUpload> = uploads.filter { it.kind == LiveServerUploadKind.FINAL }
    }

    private fun roomNoise(ms: Int, seed: Long = 7L, amplitude: Int = 700): ShortArray {
        val rnd = Random(seed)
        return ShortArray((sr.toLong() * ms / 1000).toInt()) {
            (rnd.nextInt(2 * amplitude + 1) - amplitude).toShort()
        }
    }

    /** Mesma fala sintética do LiveServerLiveSessionTest: ciclos de 200 ms, sem pausa. */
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

    // ---- métodos/campos que só existem depois da correção (reflexão = RED de execução)

    private fun expectCheck(session: LiveServerLiveSession, uploadId: Long): Boolean {
        val m = session.javaClass.getMethod("expectSpeechCheckForTextFinal", java.lang.Long.TYPE)
        return m.invoke(session, uploadId) as Boolean
    }

    private fun textCheckResult(
        session: LiveServerLiveSession,
        uploadId: Long,
        verdict: LiveServerSpeechVerdict,
        elapsedMs: Long,
    ): Boolean {
        val m = session.javaClass.getMethod(
            "onTextSpeechCheckResult",
            java.lang.Long.TYPE,
            LiveServerSpeechVerdict::class.java,
            java.lang.Long.TYPE,
        )
        return m.invoke(session, uploadId, verdict, elapsedMs) as Boolean
    }

    private fun marked(info: LiveServerBlockInfo): Boolean =
        info.javaClass.getMethod("getSpeechMarked").invoke(info) as Boolean

    private fun mark(ms: Long, endMs: Long): String {
        val kt = Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerLiveSessionKt")
        val m = kt.getMethod("liveServerSpeechMark", java.lang.Long.TYPE, java.lang.Long.TYPE)
        return m.invoke(null, ms, endMs) as String
    }

    private fun clock(ms: Long): String {
        val kt = Class.forName("br.gov.sp.pcsp.launcher.livestream.LiveServerLiveSessionKt")
        val m = kt.getMethod("liveServerMarkClock", java.lang.Long.TYPE)
        return m.invoke(null, ms) as String
    }

    private fun success(text: String) = LiveServerUploadResult.Success(text)

    // ---------------------------------------------------------------- casos

    @Test
    fun `texto chega antes do veredito e NO_SPEECH acrescenta a marca na linha seguinte`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        feedAll(session, roomNoise(8_000, seed = 51L))
        session.stop()
        val u = fake.finals().single()

        assertTrue("registra a checagem antes de o texto ser confirmado", expectCheck(session, u.id))
        session.onUploadResult(u.id, success("TEXTO DO SERVIDOR"))

        assertEquals("o texto aparece inteiro assim que chega", "TEXTO DO SERVIDOR", session.displayText)
        assertEquals("Parar ainda espera o veredito", LiveServerPhase.STOPPING, session.phase)
        assertEquals("ainda nao concluiu", 0, fake.concluded)

        assertTrue(textCheckResult(session, u.id, LiveServerSpeechVerdict.NO_SPEECH, 137L))

        assertEquals(
            "TEXTO DO SERVIDOR\n(confira: o app não detectou fala entre 00:00 e 00:08)",
            session.displayText,
        )
        val b = session.blocksInfo.single()
        assertEquals("o texto do servidor fica inteiro e igual", "TEXTO DO SERVIDOR", b.finalText)
        assertTrue("bloco marcado", marked(b))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `SPEECH nao marca e o texto fica igual ao que veio do servidor`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        feedAll(session, roomNoise(8_000, seed = 53L))
        session.stop()
        val u = fake.finals().single()
        assertTrue(expectCheck(session, u.id))
        session.onUploadResult(u.id, success("TEXTO COM FALA"))
        assertTrue(textCheckResult(session, u.id, LiveServerSpeechVerdict.SPEECH, 90L))

        assertEquals("TEXTO COM FALA", session.displayText)
        assertFalse(marked(session.blocksInfo.single()))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `DOUBT por erro prazo ou nativos ausentes nao marca`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        feedAll(session, roomNoise(8_000, seed = 55L))
        session.stop()
        val u = fake.finals().single()
        assertTrue(expectCheck(session, u.id))
        session.onUploadResult(u.id, success("TEXTO SEM CERTEZA"))
        assertTrue(textCheckResult(session, u.id, LiveServerSpeechVerdict.DOUBT, 4_000L))

        assertEquals("TEXTO SEM CERTEZA", session.displayText)
        assertFalse(marked(session.blocksInfo.single()))
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `parar espera cada veredito e cada trecho marcado ganha a sua marca na ordem do audio`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        // Primeiro trecho fecha no teto com o mínimo de energia dos últimos 2 s
        // (28.160 ms, como no LiveServerLiveSessionTest); o resto fica aberto.
        feedAll(session, speech(30_000))
        feedAll(session, speech(8_000))
        session.stop()
        val finals = fake.finals()
        assertEquals("dois trechos", 2, finals.size)
        val first = finals[0]
        val second = finals[1]
        assertEquals(0L, first.startMs)
        assertEquals(28_160L, first.endMs)
        assertEquals(28_160L, second.startMs)
        assertEquals(38_000L, second.endMs)

        assertTrue(expectCheck(session, first.id))
        session.onUploadResult(first.id, success("PRIMEIRO TEXTO"))
        assertTrue(expectCheck(session, second.id))
        session.onUploadResult(second.id, success("SEGUNDO TEXTO"))
        assertEquals("PRIMEIRO TEXTO\nSEGUNDO TEXTO", session.displayText)
        assertEquals("os dois definitivos já vieram; só os vereditos faltam", LiveServerPhase.STOPPING, session.phase)
        assertEquals(0, fake.concluded)

        // O segundo veredito chega antes do primeiro: a ordem do texto não muda.
        assertTrue(textCheckResult(session, second.id, LiveServerSpeechVerdict.NO_SPEECH, 82L))
        assertEquals(
            "PRIMEIRO TEXTO\nSEGUNDO TEXTO\n(confira: o app não detectou fala entre 00:28 e 00:38)",
            session.displayText,
        )
        assertEquals("ainda falta o primeiro veredito", LiveServerPhase.STOPPING, session.phase)
        assertEquals(0, fake.concluded)

        assertTrue(textCheckResult(session, first.id, LiveServerSpeechVerdict.NO_SPEECH, 71L))
        assertEquals(
            "PRIMEIRO TEXTO\n(confira: o app não detectou fala entre 00:00 e 00:28)\n" +
                "SEGUNDO TEXTO\n(confira: o app não detectou fala entre 00:28 e 00:38)",
            session.displayText,
        )
        assertEquals(LiveServerPhase.CONCLUDED, session.phase)
        assertEquals(1, fake.concluded)
    }

    @Test
    fun `cancelar com veredito pendente nao espera e ignora o resultado atrasado`() {
        val fake = Fake()
        val session = LiveServerLiveSession(30_000L, fake)
        feedAll(session, roomNoise(8_000, seed = 59L))
        session.stop()
        val u = fake.finals().single()
        assertTrue(expectCheck(session, u.id))
        session.onUploadResult(u.id, success("TEXTO PRESERVADO"))
        assertEquals(LiveServerPhase.STOPPING, session.phase)

        val t0 = System.nanoTime()
        session.cancel()
        val cancelMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Cancelar não espera o veredito (${cancelMs} ms)", cancelMs < 200L)
        assertEquals(LiveServerPhase.CANCELLED, session.phase)

        assertFalse(
            "resultado atrasado depois do cancelamento é ignorado",
            textCheckResult(session, u.id, LiveServerSpeechVerdict.NO_SPEECH, 60L),
        )
        assertEquals("TEXTO PRESERVADO", session.displayText)
        assertFalse(marked(session.blocksInfo.single()))
        assertEquals(0, fake.concluded)
    }

    @Test
    fun `tempo do aviso usa MM SS e vira H MM SS a partir de uma hora do audio gravado`() {
        assertEquals("00:00", clock(0L))
        assertEquals("00:08", clock(8_000L))
        assertEquals("00:59", clock(59_999L))
        assertEquals("59:59", clock(3_599_000L))
        assertEquals("1:00:00", clock(3_600_000L))
        assertEquals("1:01:01", clock(3_661_000L))
        assertEquals("10:00:00", clock(36_000_000L))
        assertEquals(
            "(confira: o app não detectou fala entre 1:01:01 e 1:01:02)",
            mark(3_661_000L, 3_662_000L),
        )
        assertEquals(
            "(confira: o app não detectou fala entre 59:59 e 1:00:00)",
            mark(3_599_000L, 3_600_000L),
        )
        assertEquals("(confira: o app não detectou fala entre 00:00 e 00:08)", mark(0L, 8_000L))
    }
}
