package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-5 §5 — aposentadoria da página antiga do Whisper no produto: Ferramentas
 * sem o botão, produto sem classe/manifesto/layout, notificação do job abrindo
 * a Ocorrência, página real só no source set do laboratório (`src/whisperlab`)
 * e a bancada abrindo a página real.
 */
class Int5AposentadoriaTest {

    private val project: File = File(".").let { cwd ->
        if (File(cwd, "src/main").isDirectory) cwd else File(cwd, "app")
    }
    private val repoRoot: File = generateSequence(project.absoluteFile) { it.parentFile }
        .first { File(it, "MODULE-MAP.md").isFile }
    private val main = File(project, "src/main")
    private val lab = File(project, "src/whisperlab")
    private val mainKt = File(main, "java/br/gov/sp/pcsp/launcher")
    private val labKt = File(lab, "java/br/gov/sp/pcsp/launcher")

    /** Só código: fora comentários de linha, KDoc e blocos /* ... */. */
    private fun codeOnly(text: String): String =
        text.replace(Regex("(?s)/\\*.*?\\*/"), "")
            .lines()
            .map { it.replace(Regex("//.*$"), "") }
            .filterNot { it.trimStart().startsWith("*") }
            .joinToString("\n")

    @Test
    fun ferramentasNaoTemMaisOBotaoDoWhisper() {
        val tools = File(main, "res/layout/activity_tools.xml").readText()
        assertFalse("botão do Whisper saiu de Ferramentas", tools.contains("button_whisper"))
        assertFalse("cartão do Whisper saiu de Ferramentas", tools.contains("view_tool_whisper"))
        assertFalse("layout do cartão removido", File(main, "res/layout/view_tool_whisper.xml").exists())
        assertFalse("ícone do cartão removido", File(main, "res/drawable/ic_tool_whisper.xml").exists())
        val code = codeOnly(File(mainKt, "ToolsActivity.kt").readText())
        assertFalse("ToolsActivity não abre a página antiga", code.contains("WhisperActivity"))
        assertFalse("ToolsActivity não liga o botão", code.contains("button_whisper"))
    }

    @Test
    fun produtoNaoTemAPaginaNemNoManifestoNemNoLayout() {
        val manifest = codeOnly(File(main, "AndroidManifest.xml").readText())
        assertFalse(
            "manifesto de produto sem WhisperActivity",
            manifest.contains("android:name=\".WhisperActivity\""),
        )
        assertFalse("classe fora do main", File(mainKt, "WhisperActivity.kt").exists())
        assertFalse("layout fora do main", File(main, "res/layout/activity_whisper.xml").exists())
        val definicoes = main.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { codeOnly(it.readText()).contains("class WhisperActivity") }.toList()
        assertTrue("nenhuma classe WhisperActivity no produto: $definicoes", definicoes.isEmpty())
    }

    @Test
    fun notificacaoDoJobAbreAOcorrencia() {
        val service = codeOnly(File(mainKt, "WhisperJobService.kt").readText())
        assertFalse("notificação não aponta a página aposentada", service.contains("WhisperActivity"))
        assertTrue(service.contains("Intent(this, RemoteSttActivity::class.java)"))
        assertTrue(service.contains("RemoteSttActivity.EXTRA_MODE"))
        assertTrue(service.contains("RemoteSttActivity.MODE_OCCURRENCE"))
    }

    @Test
    fun laboratorioGuardaAPaginaRealEOFlavorAbre() {
        assertTrue("classe da página vive no laboratório", File(labKt, "WhisperActivity.kt").isFile)
        assertTrue("layout da página vive no laboratório", File(lab, "res/layout/activity_whisper.xml").isFile)
        val labManifest = File(lab, "AndroidManifest.xml").readText()
        assertTrue("manifesto do lab declara a página", labManifest.contains(".WhisperActivity"))
        val labActivity = File(labKt, "WhisperLabActivity.kt").readText()
        assertTrue(
            "a bancada abre a página real pelo nome da classe",
            labActivity.contains("br.gov.sp.pcsp.launcher.WhisperActivity"),
        )
    }

    @Test
    fun oQueSoAPaginaUsavaFoiParaOLaboratorio() {
        val nomes = listOf(
            "FlashAttentionNotice.kt", "GravacaoResultadoFinal.kt", "JobCancelBridge.kt",
            "LiveEventIdentity.kt", "LiveRotasAcumulador.kt", "LiveStopRequest.kt",
            "LiveStrategyProfiles.kt", "LiveTelemetry.kt", "LiveTerminalPolicy.kt",
            "LiveTextPublication.kt", "LiveTranscriptionCoordinator.kt", "LiveTranscriptRenderer.kt",
            "MainTextCoalescer.kt", "ModelImportSupport.kt", "ModelLoadCache.kt",
            "OpenClProfileNotice.kt", "PreviewDetectorAvailability.kt", "StreamingEmuladoPreference.kt",
            "WhisperApresentacaoObservador.kt", "WhisperApresentacaoRegistro.kt",
            "WhisperBackendDisponibilidade.kt", "WhisperHybridDecision.kt",
            "WhisperJobTerminalSink.kt", "WhisperLiveRecusaPolicy.kt",
            "WhisperNpuDialogoPromocao.kt", "WhisperNpuOferta.kt", "WhisperOrtDownloadOwner.kt",
            "WhisperOrtPackageDecision.kt", "WhisperOrtStatusText.kt", "WhisperSaidaSessao.kt",
        )
        for (nome in nomes) {
            assertFalse("$nome saiu do main", File(mainKt, nome).exists())
            assertTrue("$nome está no laboratório", File(labKt, nome).isFile)
        }
        val recursos = listOf(
            "res/drawable/ic_arrow_left.xml",
            "res/drawable/ic_whisper_export.xml",
        )
        for (recurso in recursos) {
            assertFalse("$recurso saiu do main", File(main, recurso).exists())
            assertTrue("$recurso está no laboratório", File(lab, recurso).isFile)
        }
    }

    @Test
    fun mapaApontaAsTelasNovasENaoAPagina() {
        val map = File(repoRoot, "MODULE-MAP.md").readText()
        assertFalse("o mapa não tem mais a linha da página", map.contains("| `WhisperActivity.kt` |"))
        assertTrue(
            "a rota do Whisper aponta a tela de produto",
            map.contains("| whisper | Whisper, áudio ao vivo, ORT, NPU | [RemoteSttActivity]"),
        )
        assertFalse(
            "a rota não aponta mais a página antiga",
            map.contains("| whisper | Whisper, áudio ao vivo, ORT, NPU | [WhisperActivity]"),
        )
    }
}
