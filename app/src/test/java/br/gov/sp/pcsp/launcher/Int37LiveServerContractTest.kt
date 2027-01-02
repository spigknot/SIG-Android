package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-37 — contrato de fonte do PC: a Activity usa a porta Silero por bloco já
 * existente (a mesma do ao vivo local), fora da thread principal, somente
 * depois de resposta vazia de um definitivo; `NoSpeech` vira `EmptyNoSpeech`
 * (sem aviso), e o resto fica na regra da INT-36. Também confere que a frase
 * antiga não é dependência de outra tela.
 *
 * Escrito antes da correção: na base `731d3830e` os marcadores novos ainda não
 * existem, então estes testes falham (AssertionError), sem erro de compilação.
 */
class Int37LiveServerContractTest {

    private fun source(relative: String): String {
        val f = listOf(File(relative), File("app/$relative")).first { it.isFile }
        return f.readText()
    }

    private fun activitySource(): String = source("src/main/java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt")

    private fun sessionSource(): String = source("src/main/java/br/gov/sp/pcsp/launcher/livestream/LiveServerLiveSession.kt")

    private fun reviewSource(): String = source("src/main/java/br/gov/sp/pcsp/launcher/TranscriptReviewWarnings.kt")

    private fun bodyOf(src: String, startMarker: String, endMarker: String): String {
        val i = src.indexOf(startMarker)
        assertTrue("marcador inicial ausente: $startMarker", i >= 0)
        val rest = src.substring(i + startMarker.length)
        val j = rest.indexOf(endMarker)
        assertTrue("marcador final ausente: $endMarker (depois de $startMarker)", j >= 0)
        return rest.substring(0, j)
    }

    @Test
    fun portaSileroPorBlocoReusaAFilterVadDoAoVivoLocalESemModeloLocal() {
        val src = activitySource()
        val gate = bodyOf(src, "private fun liveServerSpeechGate(", "private fun runLiveServerUpload(")
        assertTrue("usa a mesma porta por bloco do ao vivo local", gate.contains("PreviewBlockFilterVadGate("))
        assertTrue(
            "Silero vem do pacote de componentes nativos, não de um modelo local do Whisper",
            gate.contains("NativeDependencyManager.sileroModelFile(applicationContext)"),
        )
        assertTrue(
            "chama o filterVad nativo com os mesmos modo/nível do ao vivo local",
            gate.contains("WhisperNative.filterVad(input, output, modelPath, mode, level)"),
        )
        assertTrue("tem pasta temporária própria", gate.contains("File(cacheDir, \"live-server-vad\")"))
        assertFalse("não depende de Whisper local", gate.contains("WhisperLocal"))
        assertTrue(
            "prazo da checagem explícito e curto",
            src.contains("private const val LIVE_SERVER_SPEECH_CHECK_TIMEOUT_MS = 4_000L"),
        )
    }

    @Test
    fun probeSoDepoisDeRespostaVaziaDeDefinitivoENuncaNaThreadPrincipal() {
        val src = activitySource()
        val upload = bodyOf(src, "private fun runLiveServerUpload(", "private fun isLiveServerConnectionFailure(")
        val sendAt = upload.indexOf("sendLiveServerUpload(session, upload)")
        val probeAt = upload.indexOf("LiveServerSpeechProbe.submit(")
        assertTrue("o áudio é enviado antes da checagem", sendAt >= 0 && probeAt > sendAt)
        assertTrue("só definitivo", upload.contains("upload.kind == LiveServerUploadKind.FINAL"))
        assertTrue("só depois de resposta vazia", upload.contains("text.isBlank()"))
        assertTrue("NoSpeech vira o resultado sem fala", upload.contains("LiveServerUploadResult.EmptyNoSpeech"))
        assertTrue("prazo passado ao probe", upload.contains("timeoutMs = LIVE_SERVER_SPEECH_CHECK_TIMEOUT_MS"))
        assertTrue("a checagem ocorre no caminho do executor de upload", upload.contains("liveServerSpeechGate()"))

        val dispatch = bodyOf(src, "private fun dispatchLiveServerUpload(", "private fun shutdownLiveServerExecutors(")
        assertTrue(
            "runLiveServerUpload roda no executor, fora da thread principal",
            dispatch.contains("executor.execute { runLiveServerUpload(session, upload) }"),
        )
        assertEquals(
            "o probe só aparece no caminho de upload",
            1,
            Regex("LiveServerSpeechProbe\\.submit\\(").findAll(src).count(),
        )
        // O casamento com o read() do documento: o caminho de upload jamais é chamado direto da UI.
        assertFalse(upload.contains("runOnUiThread"))
    }

    @Test
    fun sessaoDistingueRespostaVaziaDeErroRealEMantemFalhaNoServidorSoParaErro() {
        val session = sessionSource()
        val review = reviewSource()
        assertTrue("novo resultado sem fala", session.contains("EmptyNoSpeech"))
        assertTrue("motivo próprio da resposta vazia", session.contains("EMPTY_RESPONSE_REASON"))
        // INT-41: o texto dos motivos passou a nascer no seam puro compartilhado
        // com o detector; a sessão usa a mesma constante (não duplica a frase).
        assertTrue(
            "frase nova",
            review.contains("const val LIVE_SERVER_EMPTY_REASON: String = \"o servidor não devolveu texto\""),
        )
        assertTrue(
            "sessão usa o motivo compartilhado",
            session.contains("const val EMPTY_RESPONSE_REASON: String = TranscriptReviewWarnings.LIVE_SERVER_EMPTY_REASON"),
        )
        assertTrue(
            "erro real continua falha no servidor",
            review.contains("const val LIVE_SERVER_FAILURE_REASON: String = \"falha no servidor\""),
        )
        assertTrue(
            "sessão usa o motivo de falha compartilhado",
            session.contains("const val FAILURE_REASON: String = TranscriptReviewWarnings.LIVE_SERVER_FAILURE_REASON"),
        )
        assertTrue("o UNCONFIRMED usa o motivo guardado no bloco", session.contains("b.gapReason ?: FAILURE_REASON"))
        assertTrue("o render usa o motivo guardado no bloco", session.contains("renderGap(b, b.gapReason ?: FAILURE_REASON)"))
    }

    @Test
    fun nenhumaOutraTelaDependeDaFraseAntiga() {
        val whisper = source("src/main/java/br/gov/sp/pcsp/launcher/WhisperPartialText.kt")
        assertFalse("WhisperPartialText não conhece a frase do live do servidor", whisper.contains("falha no servidor"))
        assertFalse("WhisperPartialText não conhece 'sem transcrição'", whisper.contains("sem transcrição"))
        val mainDir = listOf(
            File("src/main/java/br/gov/sp/pcsp/launcher"),
            File("app/src/main/java/br/gov/sp/pcsp/launcher"),
        ).first { it.isDirectory }
        val ocorrencias = mainDir.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("falha no servidor") }
            .map { it.name }.sorted().toList()
        assertEquals(
            "somente a sessão do servidor e o seam compartilhado (INT-41) definem 'falha no servidor'",
            listOf("LiveServerLiveSession.kt", "TranscriptReviewWarnings.kt"),
            ocorrencias,
        )
    }
}
