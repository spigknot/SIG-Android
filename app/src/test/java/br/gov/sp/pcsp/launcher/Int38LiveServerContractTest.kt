package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-38 — contrato de fonte da checagem assincrona do silencio.
 *
 * Escrito antes da correcao contra `3fa962694`: o teste falha porque a base
 * ainda usa o probe bloqueante antigo (`saysNoSpeech`), prazo de 1,5 s e nao
 * registra o veredito/tempo de cada resposta vazia.
 */
class Int38LiveServerContractTest {

    private fun source(relative: String): String {
        val f = listOf(File(relative), File("app/$relative")).first { it.isFile }
        return f.readText()
    }

    private fun activitySource(): String =
        source("src/main/java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt")

    private fun sessionSource(): String =
        source("src/main/java/br/gov/sp/pcsp/launcher/livestream/LiveServerLiveSession.kt")

    private fun probeSource(): String =
        source("src/main/java/br/gov/sp/pcsp/launcher/livestream/LiveServerSpeechProbe.kt")

    private fun bodyOf(src: String, startMarker: String, endMarker: String): String {
        val i = src.indexOf(startMarker)
        assertTrue("marcador inicial ausente: $startMarker", i >= 0)
        val rest = src.substring(i + startMarker.length)
        val j = rest.indexOf(endMarker)
        assertTrue("marcador final ausente: $endMarker", j >= 0)
        return rest.substring(0, j)
    }

    @Test
    fun `prazo e quatro segundos e a checagem e assincrona no executor proprio`() {
        val src = activitySource()
        assertTrue(
            "prazo da checagem e 4 s",
            src.contains("private const val LIVE_SERVER_SPEECH_CHECK_TIMEOUT_MS = 4_000L"),
        )
        assertFalse("nao existe mais o probe bloqueante antigo", src.contains("saysNoSpeech"))
        val schedule = bodyOf(
            src,
            "private fun scheduleLiveServerSpeechCheck(",
            "private fun isLiveServerConnectionFailure(",
        )
        assertTrue("agenda o probe assincrono", schedule.contains("LiveServerSpeechProbe.submit("))
        assertTrue("passa o prazo de 4 s", schedule.contains("timeoutMs = LIVE_SERVER_SPEECH_CHECK_TIMEOUT_MS"))
        assertFalse("nao espera dentro do executor de upload", schedule.contains(".get("))
        assertTrue("os tres vereditos viram resultados explicitos", schedule.contains("EmptySpeech"))
        assertTrue(schedule.contains("EmptyNoSpeech"))
        assertTrue(schedule.contains("EmptyDoubt"))
        assertTrue("registra resultado do detector", schedule.contains("live_server_speech_check"))
        assertTrue("registra tempo gasto em ms", schedule.contains("elapsed_ms="))
        val probe = probeSource()
        assertFalse(
            "nao cria uma thread por checagem",
            probe.contains("newSingleThreadExecutor"),
        )
        assertTrue("usa um executor limitado e reutilizado", probe.contains("ThreadPoolExecutor"))
    }

    @Test
    fun `so fala marca o trecho e os tres vereditos chegam a sessao`() {
        val session = sessionSource()
        assertTrue("veredito de fala explicito", session.contains("data object EmptySpeech"))
        assertTrue("veredito sem fala continua explicito", session.contains("data object EmptyNoSpeech"))
        assertTrue("veredito de duvida explicito", session.contains("data object EmptyDoubt"))
        assertTrue(
            "apenas SPEECH liga speechSuspected",
            session.contains("if (verdict == LiveServerSpeechVerdict.SPEECH) block.speechSuspected = true"),
        )
    }

    @Test
    fun `silencio confirmado sem texto nao vira missing audio falso`() {
        val body = bodyOf(
            activitySource(),
            "private fun onLiveServerConcluded(",
            "private fun buildMultipartBody(",
        )
        assertTrue(
            "texto vazio so e falha quando falta bloco/audio ou o microfone falhou",
            body.contains("if (text.isBlank() && (micFailed || session.blocksInfo.isEmpty())) {"),
        )
        assertFalse(
            "silencio confirmado nao pode entrar no ramo que grava missing_audio",
            Regex("if \\(text\\.isBlank\\(\\)\\) \\{").containsMatchIn(body),
        )
    }
}
