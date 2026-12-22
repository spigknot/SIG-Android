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
    private fun activity() = File(root(), "java/br/gov/sp/pcsp/launcher/WhisperActivity.kt").readText()
    private fun session() = File(root(), "java/br/gov/sp/pcsp/launcher/PreviewBlockSession.kt").readText()

    @Test
    fun trilhaDeBlocosSoNasceComOModoLigado() {
        val src = activity()
        assertTrue(src.contains("val previewBlocks: br.gov.sp.pcsp.launcher.PreviewBlockSession? = if (previewBlocksMode) {"))
        // Segmentador e WAV não são criados na Activity; só a sessão de blocos os cria.
        assertFalse(src.contains("PreviewBlockSegmenter("))
        assertFalse(src.contains("WhisperSessionAudio.open("))
        assertTrue(session().contains("PreviewBlockSegmenter("))
        assertTrue(session().contains("WhisperSessionAudio.open("))
        // A publicação antiga está no else; a de blocos só roda com previewBlocks != null.
        assertTrue(src.contains("} else {\n            terminal = terminalPrevioContrato"))
        assertTrue(src.contains("publishLiveStreamText(sessionGeneration, sessao)\n        }"))
        assertTrue(src.contains("if (previewBlocks != null) {\n                        publishPreviewBlocksText"))
    }

    @Test
    fun agendaEPublicacaoNovasSaoGuardadasPorPreviewBlocks() {
        val src = activity()
        // A agenda só é consultada nos trechos com `previewBlocks != null`.
        assertTrue(src.contains("if (previewBlocks != null) {"))
        assertTrue(src.contains("pb.agenda.beginDecode"))
        // O patch de estilo só é ativado pela publicação do modo; os demais
        // chamadores usam o default false (nenhuma mudança no ao vivo antigo).
        assertTrue(src.contains("styleOnlyChange = LiveTranscriptRenderer.styleChangeOnly(liveLastPreviewStyle, next)"))
        val apply = src.substringAfter("private fun applyLivePatch(")
        assertTrue(apply.contains("styleOnlyChange: Boolean = false"))
        // Parada: a condição nova é `liveStreamLabEnabled || livePreviewBlocksMode` —
        // com o modo desmarcado, equivale à antiga `liveStreamLabEnabled`.
        assertTrue(src.contains("if (liveStreamLabEnabled || livePreviewBlocksMode)"))
        // Recibo: campos aditivos do modo; o caminho sem prévia continua publicando
        // pelo contrato ASW-LA2 e com o texto final de sempre.
        assertTrue(src.contains("streaming_emulado_pedido"))
        assertTrue(src.contains("publishLiveStreamText(sessionGeneration, sessao)"))
    }

    @Test
    fun modoDesmarcadoNaoCriaPortaNemLeSileroNoCaminhoAntigo() {
        val src = activity()
        // A decisão pura só LÊ a admissão; a rota vem da seleção já existente.
        assertTrue(src.contains("val decisaoStreaming = StreamingEmuladoDecision.decidir("))
        assertTrue(src.contains("val previewBlocksMode = decisaoStreaming.liberado"))
        // ASW7E §2.1 — a porta Silero por bloco só é criada com o modo ligado;
        // sem o modo, nada de `filterVad`/Silero no caminho antigo.
        assertTrue(src.contains("if (previewBlocksMode && PreviewSpeechRuleSettings.usesBlockGate(previewSpeechRule))"))
        assertTrue(src.contains("PreviewBlockFilterVadGate("))
        assertTrue(src.contains("gate = previewGate"))
        assertFalse(src.contains("openPreviewSileroVadIfMode"))
        assertFalse(src.contains("vadStream"))
        assertFalse(src.contains("WhisperSileroVadStream"))
        assertFalse(src.contains("route trocada"))
        // A captura só enfileira; a porta roda na thread própria da sessão.
        val capture = session().substringAfter("fun onCapturePcm(").substringBefore("fun samplesConsumed")
        assertFalse("captura não executa a porta", capture.contains("gate!!.evaluate"))
        assertTrue(session().contains("Thread({ gateLoop() }"))
        // O worker só decodifica bloco cuja porta já decidiu; enquanto a porta
        // não termina, ele segue para a prévia.
        assertTrue(src.contains("previewBlocks.readyPendingCount() > 0"))
    }
}

