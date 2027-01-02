package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-40 — contrato de fonte da marca de trecho sem fala detectada no ao vivo
 * pelo servidor.
 *
 * Escrito ANTES da correção contra `d6dfed41d`: falha por ausência dos campos
 * e das ligações que a Activity precisa fazer (agendamento também para o
 * definitivo com texto, recibo com veredito/tempo/intervalo e status final).
 */
class Int40LiveServerContractTest {

    private fun source(relative: String): String {
        val f = listOf(File(relative), File("app/$relative")).first { it.isFile }
        return f.readText()
    }

    private fun activitySource(): String =
        source("src/main/java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt")

    private fun sessionSource(): String =
        source("src/main/java/br/gov/sp/pcsp/launcher/livestream/LiveServerLiveSession.kt")

    private fun reviewSource(): String =
        source("src/main/java/br/gov/sp/pcsp/launcher/TranscriptReviewWarnings.kt")

    private fun bodyOf(src: String, startMarker: String, endMarker: String): String {
        val i = src.indexOf(startMarker)
        assertTrue("marcador inicial ausente: $startMarker", i >= 0)
        val rest = src.substring(i + startMarker.length)
        val j = rest.indexOf(endMarker)
        assertTrue("marcador final ausente: $endMarker", j >= 0)
        return rest.substring(0, j)
    }

    @Test
    fun `prazo de quatro segundos tem a indentacao do objeto`() {
        val line = activitySource().lines().first {
            it.contains("private const val LIVE_SERVER_SPEECH_CHECK_TIMEOUT_MS")
        }
        assertEquals(
            "        private const val LIVE_SERVER_SPEECH_CHECK_TIMEOUT_MS = 4_000L",
            line,
        )
    }

    @Test
    fun `definitivo com texto tambem agenda a checagem sem esperar o detector`() {
        val src = activitySource()
        val body = bodyOf(src, "private fun runLiveServerUpload(", "private fun deliverLiveServerUploadResult(")
        assertTrue(
            "resposta vazia continua com a checagem que decide o desfecho",
            body.contains("scheduleLiveServerSpeechCheck(session, upload, textFinal = false)"),
        )
        assertTrue(
            "registra a espera do veredito antes de entregar o texto",
            body.contains("expectSpeechCheckForTextFinal(upload.id)"),
        )
        val deliverText =
            "deliverLiveServerUploadResult(session, upload, LiveServerUploadResult.Success(text))"
        assertTrue("texto entregue assim que chega", body.contains(deliverText))
        assertTrue(
            "definitivo com texto agenda a checagem paralela",
            body.contains("scheduleLiveServerSpeechCheck(session, upload, textFinal = true)"),
        )
        assertTrue(
            "o texto é entregue antes de agendar (não espera o veredito)",
            body.indexOf(deliverText) < body.indexOf("scheduleLiveServerSpeechCheck(session, upload, textFinal = true)"),
        )
        val schedule = bodyOf(
            src,
            "private fun scheduleLiveServerSpeechCheck(",
            "private fun isLiveServerConnectionFailure(",
        )
        assertTrue("usa o probe assincrono já existente", schedule.contains("LiveServerSpeechProbe.submit("))
        assertTrue("mesmo prazo de 4 s", schedule.contains("timeoutMs = LIVE_SERVER_SPEECH_CHECK_TIMEOUT_MS"))
        assertFalse("não bloqueia esperando o detector", schedule.contains(".get("))
        assertTrue(
            "o veredito do texto chega à sessão pelo método próprio",
            src.contains("session.onTextSpeechCheckResult(upload.id, verdict, elapsedMs)"),
        )
    }

    @Test
    fun `a marca fica na linha seguinte e so NO_SPEECH marca`() {
        val src = sessionSource()
        assertTrue(
            "texto exato pedido na norma",
            src.contains("(confira: o app não detectou fala entre"),
        )
        assertTrue(
            "apenas o veredito NO_SPEECH marca",
            src.contains("if (verdict == LiveServerSpeechVerdict.NO_SPEECH) block.speechMarked = true"),
        )
        assertTrue("renderiza a marca ao lado do texto do trecho", src.contains("liveServerSpeechMark("))
        // INT-41: o formato do relógio passou ao seam compartilhado com o detector.
        assertTrue("relógio de uma hora para cima usa H:MM:SS", reviewSource().contains("\"%d:%02d:%02d\""))
        assertTrue("o relógio da sessão vem do seam", src.contains("TranscriptReviewWarnings.markClock("))
        assertTrue("tempo da sessão espera a checagem de texto", src.contains("pendingTextSpeechChecks"))
    }

    @Test
    fun `status final avisa para conferir sem esconder falha nem falta de texto`() {
        val src = activitySource()
        val body = bodyOf(src, "private fun onLiveServerConcluded(", "private fun buildMultipartBody(")
        assertTrue("mantém o aviso de microfone", body.contains("LIVE_SERVER_MIC_FAILED_STATUS"))
        assertTrue("mantém o aviso de trecho sem confirmação", body.contains("session.gaps.isNotEmpty()"))
        assertTrue(
            "acrescenta o aviso de trechos para conferir",
            body.contains("session.speechMarkedCount > 0"),
        )
        assertTrue(body.contains("LIVE_SERVER_SPEECH_MARKED_STATUS"))
        assertTrue(
            "a linha fala em trechos para conferir",
            src.contains("Há trecho(s) para conferir"),
        )
    }

    @Test
    fun `recibo guarda veredito tempo e intervalo e o log comum nao guarda texto`() {
        val src = activitySource()
        val check = bodyOf(src, "private fun speechCheckJson(", "private fun scheduleLiveServerSpeechCheck(")
        for (field in listOf("\"result\"", "\"elapsedMs\"", "\"startMs\"", "\"endMs\"")) {
            assertTrue("recibo da checagem guarda $field", check.contains(field))
        }
        assertFalse("json do log não pode carregar o texto transcrito", check.contains("finalText"))
        assertFalse("json do log não pode carregar o texto transcrito", check.contains("displayText"))
        val receipt = bodyOf(src, "internal fun liveServerReceiptJson()", "internal fun liveServerPhaseName()")
        assertTrue("bloco guarda o veredito", receipt.contains("\"speechVerdict\""))
        assertTrue("bloco guarda o tempo", receipt.contains("\"speechElapsedMs\""))
        assertTrue("bloco guarda se marcou", receipt.contains("\"speechMarked\""))
        assertTrue("bloco guarda o intervalo", receipt.contains("\"startMs\"") && receipt.contains("\"endMs\""))
        val schedule = bodyOf(
            src,
            "private fun scheduleLiveServerSpeechCheck(",
            "private fun isLiveServerConnectionFailure(",
        )
        assertFalse("log comum não imprime o texto", schedule.contains("finalText") || schedule.contains("displayText"))
        assertFalse("log comum não imprime o texto", schedule.contains("Log.i(TAG, text"))
    }
}
