package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-41 — contrato de fonte: a Activity só mostra o diálogo; a detecção e a
 * mensagem vêm do seam puro `TranscriptReviewWarnings`. Os três caminhos que
 * usam a transcrição para IA (Histórico, Oitiva e Partes) passam pelo mesmo
 * portão ANTES de qualquer efeito (progresso, cancelamento de chamadas ou
 * requisição). O texto enviado, os prompts e a transcrição não mudam.
 *
 * Escrito ANTES da correção contra `cc7ff940e`: falha por ausência dos
 * marcadores e das ligações; é RED de asserção, não de compilação.
 */
class Int41TranscriptReviewContractTest {

    private fun source(relative: String): String {
        val f = listOf(File(relative), File("app/$relative")).first { it.isFile }
        return f.readText()
    }

    private fun activitySource(): String =
        source("src/main/java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt")

    private fun sessionSource(): String =
        source("src/main/java/br/gov/sp/pcsp/launcher/livestream/LiveServerLiveSession.kt")

    private fun whisperSource(): String =
        source("src/main/java/br/gov/sp/pcsp/launcher/WhisperOfflineEngine.kt")

    private fun bodyOf(src: String, startMarker: String, endMarker: String): String {
        val i = src.indexOf(startMarker)
        assertTrue("marcador inicial ausente: $startMarker", i >= 0)
        val rest = src.substring(i + startMarker.length)
        val j = rest.indexOf(endMarker)
        assertTrue("marcador final ausente: $endMarker", j >= 0)
        return rest.substring(0, j)
    }

    @Test
    fun `os tres caminhos passam pela deteccao antes de enviar`() {
        val src = activitySource()
        val history = bodyOf(src, "private fun requestHistory()", "private fun requestHistoryAfterReview()")
        assertTrue(
            "Histórico pergunta antes de tudo",
            history.contains("ensureTranscriptReviewed(AssistantReviewRequest.HISTORY) { requestHistoryAfterReview() }"),
        )
        assertFalse("o caminho antigo não chama a IA antes do portão", history.contains("TranscriptAssistantClient."))
        val historyBody = bodyOf(src, "private fun requestHistoryAfterReview()", "private fun requestStatement()")
        assertTrue("Histórico continua lendo a caixa como hoje", historyBody.contains("val transcript = plainTranscriptForRequests()"))
        assertTrue("Histórico continua enviando pelo mesmo cliente", historyBody.contains("TranscriptAssistantClient.requestHistory("))
        assertTrue("Histórico continua lendo o prompt do mesmo lugar", historyBody.contains("PromptTemplateStore.historySystemPrompt()"))

        val statement = bodyOf(src, "private fun requestStatement()", "private fun requestStatementAfterReview()")
        assertTrue(
            "Oitiva pergunta antes de tudo",
            statement.contains("ensureTranscriptReviewed(AssistantReviewRequest.STATEMENT) { requestStatementAfterReview() }"),
        )
        assertFalse("Oitiva não chama a IA antes do portão", statement.contains("TranscriptAssistantClient."))
        val statementBody = bodyOf(src, "private fun requestStatementAfterReview()", "private fun replaceLiveTranscript(")
        assertTrue("Oitiva continua preferindo o histórico", statementBody.contains("historyTextView?.text?.toString()?.trim()"))
        assertTrue("Oitiva continua caindo na caixa", statementBody.contains("?: plainTranscriptForRequests()"))
        assertTrue("Oitiva continua enviando pelo mesmo cliente", statementBody.contains("TranscriptAssistantClient.requestStatement("))

        val parts = bodyOf(src, "private fun detectPartsFromCurrentHistory()", "private fun detectPartsFromCurrentHistoryAfterReview()")
        assertTrue(
            "Partes pergunta antes de tudo quando há histórico",
            parts.contains("ensureTranscriptReviewed(AssistantReviewRequest.PARTS) { detectPartsFromCurrentHistoryAfterReview() }"),
        )
        assertTrue("Partes sem histórico continua mostrando o mesmo aviso", parts.contains("historyTextView?.text?.toString()?.trim()"))
        assertFalse("Partes não chama a IA antes do portão", parts.contains("TranscriptAssistantClient."))
        val partsBody = bodyOf(src, "private fun detectPartsFromCurrentHistoryAfterReview()", "private fun clearOutputResult()")
        assertTrue("Partes continua enviando o histórico atual", partsBody.contains("val history = historyTextView?.text?.toString()?.trim().orEmpty()"))
        assertTrue("Partes continua usando o mesmo cliente", partsBody.contains("TranscriptAssistantClient.requestNames("))

        // Só os três caminhos que mandam transcrição/histórico à IA passam pelo portão.
        assertEquals(
            3,
            Regex("ensureTranscriptReviewed\\(AssistantReviewRequest\\.[A-Z]+\\) \\{").findAll(src).count(),
        )
    }

    @Test
    fun `deteccao usa o seam puro sobre o texto atual da caixa`() {
        val src = activitySource()
        val gate = bodyOf(src, "private fun ensureTranscriptReviewed(", "private fun showAssistantReviewDialog(")
        assertTrue("lê a caixa atual, não um snapshot antigo", gate.contains("liveTranscriptTextView.text?.toString().orEmpty()"))
        assertTrue("pergunta pela regra pura", gate.contains("TranscriptReviewWarnings.review("))
        assertTrue("texto sem aviso segue sem diálogo", gate.contains("if (!review.needsReview) return true"))
        assertTrue("não abre duas vezes", gate.contains("if (assistantReviewDialog?.isShowing == true) return false"))
        assertTrue("tela saindo/destruída não abre nem envia", gate.contains("if (isFinishing || isDestroyed) return false"))
        assertFalse("o portão não grava preferência", gate.contains("SharedPreferences") || gate.contains(".edit()"))
        assertFalse("o portão não guarda estado do trecho", gate.contains("putBoolean") || gate.contains("putString"))
        assertFalse("o portão não altera o texto", gate.contains(".setText("))
        assertFalse("o portão não mexe em prompts", gate.contains("PromptTemplateStore"))
    }

    @Test
    fun `dialogo tem os dois botoes e a mensagem vem do seam puro`() {
        val src = activitySource()
        val dialog = bodyOf(src, "private fun showAssistantReviewDialog(", "private fun consumeAssistantReview(")
        assertTrue("mensagem única do seam puro", dialog.contains("setMessage(TranscriptReviewWarnings.message(review))"))
        assertTrue("botão positivo exato", dialog.contains(".setPositiveButton(\"Gerar assim mesmo\")"))
        assertTrue("botão negativo exato", dialog.contains(".setNegativeButton(\"Conferir\")"))
        assertTrue("o positivo só segue depois de consumir o token", dialog.contains("if (!consumeAssistantReview(token)) return@setPositiveButton"))
        val positive = bodyOf(dialog, ".setPositiveButton(\"Gerar assim mesmo\")", ".setNegativeButton(\"Conferir\")")
        assertTrue("Gerar assim mesmo segue o caminho de hoje", positive.contains("proceed()"))
        val negative = bodyOf(dialog, ".setNegativeButton(\"Conferir\")", ".setOnCancelListener")
        assertTrue("Conferir leva o cursor ao primeiro trecho", negative.contains("focusFirstTranscriptReview()"))
        assertFalse("Conferir não envia nada", negative.contains("proceed()"))
        assertFalse("Conferir não chama o cliente", negative.contains("TranscriptAssistantClient"))

        val focus = bodyOf(src, "private fun focusFirstTranscriptReview()", "private fun restorePendingAssistantReview(")
        assertTrue("cursor no offset do primeiro aviso", focus.contains("review.firstOffset"))
        assertTrue("foco no editor da transcrição", focus.contains("liveTranscriptTextView.requestFocus()"))
        assertTrue("seleção no primeiro trecho", focus.contains("liveTranscriptTextView.setSelection(offset)"))
    }

    @Test
    fun `toque duplo usa um unico token e um unico envio`() {
        val src = activitySource()
        val consume = bodyOf(src, "private fun consumeAssistantReview(", "private fun focusFirstTranscriptReview(")
        assertTrue("token confere", consume.contains("if (token != assistantReviewToken) return false"))
        assertTrue("tela saindo não consome", consume.contains("if (isFinishing || isDestroyed) return false"))
        assertTrue("consumir invalida o token", consume.contains("assistantReviewToken += 1"))
        val dialog = bodyOf(src, "private fun showAssistantReviewDialog(", "private fun consumeAssistantReview(")
        assertTrue("o diálogo nasce com token novo", dialog.contains("val token = ++assistantReviewToken"))
        assertTrue("dismissão só limpa o diálogo certo", dialog.contains("if (assistantReviewDialog === dialog) assistantReviewDialog = null"))
        assertTrue("cancelar também invalida", dialog.contains(".setOnCancelListener { consumeAssistantReview(token) }"))
    }

    @Test
    fun `rotacao mantem a pergunta pendente sem enviar sozinha`() {
        val src = activitySource()
        val onSave = bodyOf(src, "override fun onSaveInstanceState(", "private fun hasRunningTaskForExit()")
        assertTrue("salva a pergunta pendente", onSave.contains("outState.putString(ASSISTANT_REVIEW_PENDING_KEY"))
        assertTrue("só com diálogo visível", onSave.contains("if (assistantReviewDialog?.isShowing == true)"))
        assertTrue("onCreate restaura a pergunta", src.contains("restorePendingAssistantReview(savedInstanceState)"))
        val restore = bodyOf(src, "private fun restorePendingAssistantReview(", "private fun performAssistantReviewRequest(")
        assertTrue("só restaura se o aviso ainda existe", restore.contains("if (!review.needsReview) return@post"))
        assertTrue("restaura o mesmo caminho", restore.contains("showAssistantReviewDialog(request, review) { performAssistantReviewRequest(request) }"))
        assertTrue("não envia ao restaurar", restore.contains("handler.post"))
        assertFalse("restaurar não chama o cliente", restore.contains("TranscriptAssistantClient"))
        val perform = bodyOf(src, "private fun performAssistantReviewRequest(", "private fun requestHistory()")
        assertTrue("cada caminho retomado volta para o fluxo de hoje", perform.contains("AssistantReviewRequest.HISTORY -> requestHistoryAfterReview()"))
        assertTrue(perform.contains("AssistantReviewRequest.STATEMENT -> requestStatementAfterReview()"))
        assertTrue(perform.contains("AssistantReviewRequest.PARTS -> detectPartsFromCurrentHistoryAfterReview()"))
    }

    @Test
    fun `saida da tela descarta o pendente sem enviar`() {
        val src = activitySource()
        val destroy = bodyOf(src, "override fun onDestroy()", "private fun hasRunningTaskForExit()")
        assertTrue("invalida o token ao destruir", destroy.contains("assistantReviewToken += 1"))
        assertTrue("descarta a pergunta pendente", destroy.contains("assistantReviewRequest = null"))
        assertTrue("fecha o diálogo para não vazar janela", destroy.contains("assistantReviewDialog?.dismiss()"))
        assertTrue("limpa a referência do diálogo", destroy.contains("assistantReviewDialog = null"))
        assertFalse("destruir não envia", destroy.contains("requestHistoryAfterReview()") || destroy.contains("TranscriptAssistantClient"))
        assertFalse("destruir não confirma nada", destroy.contains("proceed()"))
    }

    @Test
    fun `nao existe opcao de nao perguntar de novo`() {
        val src = activitySource()
        assertFalse(src.contains("não perguntar"))
        assertFalse(src.contains("nao perguntar"))
        assertFalse(src.contains("do not ask"))
        assertFalse(src.contains("não mostrar novamente"))
        // A marcação de conferido é só a ausência da linha no texto atual.
        val gate = bodyOf(src, "private fun ensureTranscriptReviewed(", "private fun showAssistantReviewDialog(")
        assertFalse(gate.contains("prefs"))
    }

    @Test
    fun `os criadores compartilham o formato com o detector`() {
        val session = sessionSource()
        assertTrue("marca da INT-40 nasce no seam", session.contains("TranscriptReviewWarnings.speechMark("))
        assertTrue("relógio da marca nasce no seam", session.contains("TranscriptReviewWarnings.markClock("))
        assertTrue("intervalo do ao vivo nasce no seam", session.contains("TranscriptReviewWarnings.liveServerMissingRange("))
        assertFalse("não sobrou a concatenação antiga do intervalo", session.contains("\"; sem transcrição \""))
        assertTrue(
            "os motivos continuam com os mesmos nomes usados pelo resto do código",
            session.contains("FAILURE_REASON") && session.contains("EMPTY_RESPONSE_REASON") && session.contains("CANCELLED_REASON"),
        )

        val whisper = whisperSource()
        assertTrue("aviso de intervalo do Whisper nasce no seam", whisper.contains("TranscriptReviewWarnings.whisperMissingRangeNote("))
        assertFalse("não sobrou a concatenação antiga do Whisper", whisper.contains("\"; sem transcrição \""))
    }
}
