package br.gov.sp.pcsp.launcher

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * INT-35 — servidor falso (MockWebServer) para o transporte HTTP do ao vivo
 * pelo servidor local: 200 com o WAV inteiro no multipart, Granite x
 * Nemotron (campo e parser), 500, outro erro HTTP, servidor lento (timeout)
 * e queda da rede. O estado puro que decide retry/ordem está em
 * LiveServerLiveSessionTest.
 */
class LocalServerLiveUploadTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun nemotronSpec(
        diarize: Boolean = false,
        timestamps: Boolean = false,
    ): SttRequestSpec = SttRequestBuilders.localServerOccurrence(
        LocalServerEngine.NEMOTRON,
        language = "pt",
        diarize = diarize,
        timestamps = timestamps,
    ).copy(url = server.url("/v1/audio/transcriptions").toString())

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    @Test
    fun `nemotron 200 devolve o texto e envia o wav inteiro no campo file`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"olá mundo"}"""))
        val pcm = ByteArray(3_200) { (it % 251).toByte() }
        val text = LocalServerLiveUpload.perform(
            OkHttpClient(), nemotronSpec(), pcm, "trecho-0.wav",
            nemotron = true, diarize = false, timestamps = false,
        )
        assertEquals("olá mundo", text)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/audio/transcriptions", req.path)
        assertTrue(req.getHeader("content-type")!!.startsWith("multipart/form-data"))
        val raw = req.body.readByteArray()
        val body = String(raw, Charsets.ISO_8859_1)
        assertTrue(body.contains("name=\"file\"; filename=\"trecho-0.wav\""))
        assertTrue(body.contains("name=\"language\""))
        assertTrue(body.contains("pt"))
        assertFalse("sem diarização marcada não manda diarization", body.contains("name=\"diarization\""))
        assertTrue(body.contains("audio/wav"))
        val wav = LocalServerLiveUpload.wav(pcm)
        assertTrue("o corpo leva o WAV inteiro do trecho, sem divisão", indexOfBytes(raw, wav) >= 0)
    }

    @Test
    fun `wav tem cabecalho PCM16 mono 16 kHz e o tamanho exato do trecho`() {
        val pcm = ByteArray(6_400) { 7 }
        val wav = LocalServerLiveUpload.wav(pcm)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        fun le32(off: Int) = (wav[off].toInt() and 0xFF) or ((wav[off + 1].toInt() and 0xFF) shl 8) or
            ((wav[off + 2].toInt() and 0xFF) shl 16) or ((wav[off + 3].toInt() and 0xFF) shl 24)
        assertEquals(pcm.size, le32(40))
        assertEquals(16_000, le32(24))
        assertEquals(1, (wav[22].toInt() and 0xFF) or ((wav[23].toInt() and 0xFF) shl 8))
        assertEquals(16, (wav[34].toInt() and 0xFF) or ((wav[35].toInt() and 0xFF) shl 8))
    }

    @Test
    fun `granite usa transcribe com campo files e o parser de itens`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"texto granite"}"""))
        val spec = SttRequestBuilders.localServerOccurrence(
            LocalServerEngine.GRANITE, language = null, diarize = false, timestamps = false,
        ).copy(url = server.url("/transcribe").toString())
        val text = LocalServerLiveUpload.perform(
            OkHttpClient(), spec, ByteArray(2_000) { 3 }, "g.wav",
            nemotron = false, diarize = false, timestamps = false,
        )
        assertEquals("texto granite", text)
        val req = server.takeRequest()
        assertEquals("/transcribe", req.path)
        val body = String(req.body.readByteArray(), Charsets.ISO_8859_1)
        assertTrue(body.contains("name=\"files\"; filename=\"g.wav\""))
    }

    @Test
    fun `nemotron com diarizacao e tempos manda os campos e formata o texto`() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"text":"bom dia","words":[{"word":"bom","start":0.0,"end":0.3,"speaker":1},{"word":"dia","start":0.35,"end":0.6,"speaker":1}]}"""
            )
        )
        val text = LocalServerLiveUpload.perform(
            OkHttpClient(), nemotronSpec(diarize = true, timestamps = true),
            ByteArray(2_000) { 3 }, "d.wav", nemotron = true, diarize = true, timestamps = true,
        )
        assertTrue("falante: $text", text.contains("Interlocutor 1"))
        assertTrue("tempos por palavra: $text", text.contains("bom dia"))
        assertTrue("marca de tempo: $text", text.contains("["))
        val body = String(server.takeRequest().body.readByteArray(), Charsets.ISO_8859_1)
        assertTrue(body.contains("name=\"response_format\""))
        assertTrue(body.contains("verbose_json"))
        assertTrue(body.contains("name=\"diarization\""))
        assertTrue(body.contains("name=\"timestamp_granularities[]\""))
    }

    @Test
    fun `erro 500 vira LocalServerUnavailableException`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("falhou"))
        try {
            LocalServerLiveUpload.perform(
                OkHttpClient(), nemotronSpec(), ByteArray(2_000), "e.wav",
                nemotron = true, diarize = false, timestamps = false,
            )
            fail("500 deveria falhar")
        } catch (e: LocalServerUnavailableException) {
            assertEquals("O servidor está indisponível", e.message)
        }
    }

    @Test
    fun `outro erro HTTP vira IllegalStateException com o codigo`() {
        server.enqueue(MockResponse().setResponseCode(503).setBody("ocupado"))
        try {
            LocalServerLiveUpload.perform(
                OkHttpClient(), nemotronSpec(), ByteArray(2_000), "e.wav",
                nemotron = true, diarize = false, timestamps = false,
            )
            fail("503 deveria falhar")
        } catch (e: IllegalStateException) {
            assertEquals("servidor respondeu 503", e.message)
        }
    }

    @Test
    fun `servidor lento demais estoura o readTimeout e vira IOException`() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"text":"tarde"}""")
                .setBodyDelay(800, TimeUnit.MILLISECONDS)
        )
        val client = OkHttpClient.Builder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(250, TimeUnit.MILLISECONDS)
            .writeTimeout(500, TimeUnit.MILLISECONDS)
            .callTimeout(2, TimeUnit.SECONDS)
            .build()
        try {
            LocalServerLiveUpload.perform(
                client, nemotronSpec(), ByteArray(2_000), "lento.wav",
                nemotron = true, diarize = false, timestamps = false,
            )
            fail("o timeout deveria falhar")
        } catch (e: IOException) {
            assertTrue("timeout de leitura: ${e.javaClass.name}", e is java.net.SocketTimeoutException)
        }
    }

    @Test
    fun `queda da rede vira IOException`() {
        val spec = nemotronSpec()
        server.shutdown()
        val client = OkHttpClient.Builder().connectTimeout(500, TimeUnit.MILLISECONDS).build()
        try {
            LocalServerLiveUpload.perform(
                client, spec, ByteArray(2_000), "queda.wav",
                nemotron = true, diarize = false, timestamps = false,
            )
            fail("servidor fora do ar deveria falhar")
        } catch (e: IOException) {
            assertTrue(e is IOException)
        }
    }
}
