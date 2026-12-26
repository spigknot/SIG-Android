package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ASW7D §5 — prova de CÓDIGO de que, com a checkbox do "Streaming emulado"
 * desmarcada, nenhuma mudança da ASW7A/ASW7A2 roda no caminho ao vivo:
 * segmentador, agenda, publicação e WAV só existem atrás de
 * `previewBlocks != null`/`previewBlocksMode`; a publicação antiga continua no
 * `else`.
 */
class Asw7dLivePathProofTest {

    private fun root() = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    /** INT-5 §5 — a página antiga do Whisper (e o layout dela) vive no lab. */
    private fun labRoot() = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
    private fun activity() = File(labRoot(), "java/br/gov/sp/pcsp/launcher/WhisperActivity.kt").readText()
    /** INT-2: a orquestração da sessão ao vivo saiu da Activity para o controlador. */
    private fun controller() =
        File(root(), "java/br/gov/sp/pcsp/launcher/WhisperLiveController.kt").readText()
    private fun session() = File(root(), "java/br/gov/sp/pcsp/launcher/PreviewBlockSession.kt").readText()
    private fun orchestrator() =
        File(root(), "java/br/gov/sp/pcsp/launcher/livestream/PreviewBlockOrchestrator.kt").readText()

    @Test
    fun trilhaDeBlocosSoNasceComOModoLigado() {
        val src = activity()
        val ctl = controller()
        assertTrue(ctl.contains("val previewBlocks: PreviewBlockSession? = if (previewBlocksMode) {"))
        // Segmentador e WAV não são criados na Activity; só a sessão de blocos os cria.
        assertFalse(src.contains("PreviewBlockSegmenter("))
        assertFalse(src.contains("WhisperSessionAudio.open("))
        assertTrue(session().contains("PreviewBlockSegmenter("))
        assertTrue(session().contains("WhisperSessionAudio.open("))
        // A publicação antiga está no else do controlador; a de blocos só roda
        // com previewBlocks != null e é chamada pelo hook do seam de orquestração.
        assertTrue(ctl.contains("} else {"))
        assertTrue(ctl.contains("terminal = terminalPrevioContrato"))
        assertTrue(ctl.contains("publishDirect(sessao)"))
        assertTrue(ctl.contains("override fun onPublishBlocksText()"))
        assertTrue(orchestrator().contains("hooks.onPublishBlocksText()"))
    }

    @Test
    fun agendaEPublicacaoNovasSaoGuardadasPorPreviewBlocks() {
        val src = activity()
        val ctl = controller()
        val orch = orchestrator()
        // A agenda só é consultada no caminho de blocos; o seam puro a controla
        // e o controlador injeta a sessão/motores no orquestrador.
        assertTrue(ctl.contains("PreviewBlockOrchestrator("))
        assertTrue(ctl.contains("if (previewBlocks != null) {"))
        assertTrue(orch.contains("session.agenda.beginDecode"))
        assertTrue(orch.contains("session.agenda.endDecode()"))
        // O patch de estilo só é ativado pela publicação do modo; os demais
        // chamadores usam o default false (nenhuma mudança no ao vivo antigo).
        assertTrue(src.contains("styleOnlyChange = LiveTranscriptRenderer.styleChangeOnly(liveLastPreviewStyle, next)"))
        val apply = src.substringAfter("private fun applyLivePatch(")
        assertTrue(apply.contains("styleOnlyChange: Boolean = false"))
        // Parada: a Activity delega ao controlador; o modo decide o Parar dos blocos.
        assertTrue(src.contains("liveController?.requestStop("))
        assertTrue(ctl.contains("if (previewBlocksMode) {"))
        // Recibo: campos aditivos do modo; o caminho sem prévia continua publicando
        // pelo contrato ASW-LA2 e com o texto final de sempre.
        assertTrue(ctl.contains("streaming_emulado_pedido"))
        assertTrue(ctl.contains("publishDirect(sessao)"))
    }

    @Test
    fun modoDesmarcadoNaoCriaPortaNemLeSileroNoCaminhoAntigo() {
        val src = activity()
        val orch = orchestrator()
        // A decisão pura só LÊ a admissão; a rota vem da seleção já existente.
        assertTrue(src.contains("val decisaoStreaming = StreamingEmuladoDecision.decidir("))
        assertTrue(src.contains("val previewBlocksMode = decisaoStreaming.liberado"))
        // ASW7E §2.1 — a porta Silero por bloco só é criada com o modo ligado;
        // sem o modo, nada de `filterVad`/Silero no caminho antigo.
        assertTrue(src.contains("if (previewBlocksMode && PreviewSpeechRuleSettings.usesBlockGate(previewSpeechRule))"))
        assertTrue(src.contains("PreviewBlockFilterVadGate("))
        assertTrue(src.contains("speechGate = previewGate"))
        assertFalse(src.contains("openPreviewSileroVadIfMode"))
        assertFalse(src.contains("vadStream"))
        assertFalse(src.contains("WhisperSileroVadStream"))
        assertFalse(src.contains("route trocada"))
        // A captura só enfileira; a porta roda na thread própria da sessão.
        val capture = session().substringAfter("fun onCapturePcm(").substringBefore("fun samplesConsumed")
        assertFalse("captura não executa a porta", capture.contains("gate!!.evaluate"))
        assertTrue(session().contains("Thread({ gateLoop() }"))
        // O worker só decodifica bloco cuja porta já decidiu; enquanto a porta
        // não termina, ele segue para a prévia. A regra fica no seam puro.
        assertTrue(orch.contains("session.readyPendingCount() > 0"))
    }
}

