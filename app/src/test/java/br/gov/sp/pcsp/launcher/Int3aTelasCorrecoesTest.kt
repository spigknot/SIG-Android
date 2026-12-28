package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * INT-3A §3 — provas vermelhas no commit base `1b78e56c3` para os itens 2–8
 * (correções nas telas) e item 1 (diálogo de rota). Testes de fonte + um
 * comportamento real do motor de arquivos; os seams puros novos são provados
 * em `Int3aTelasPolicyTest` depois da correção.
 */
class Int3aTelasCorrecoesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun root() = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private fun launcherFile(name: String) =
        File(root(), "java/br/gov/sp/pcsp/launcher/$name").readText()

    private fun bodyOf(src: String, startMarker: String, endMarker: String): String {
        val i = src.indexOf(startMarker)
        assertTrue("marcador inicial ausente: $startMarker", i >= 0)
        val rest = src.substring(i + startMarker.length)
        val j = rest.indexOf(endMarker)
        return if (j >= 0) rest.substring(0, j) else rest
    }

    /** Falha se um AlertDialog.Builder tiver `setMessage` e `setItems` juntos. */
    private fun messageAndItemsTogether(src: String): List<String> {
        val out = ArrayList<String>()
        var idx = 0
        while (true) {
            val i = src.indexOf(".setItems(", idx)
            if (i < 0) break
            val builderStart = src.lastIndexOf("AlertDialog.Builder(", i)
            if (builderStart >= 0) {
                val block = src.substring(builderStart, i)
                if (block.contains(".setMessage(")) out += block.lines().first { it.contains("setTitle") }.trim()
            }
            idx = i + 1
        }
        return out
    }

    @Test
    fun item1_showRouteChooserNaoUsaSetMessageComSetItems() {
        val src = launcherFile("ModelSettingsActivity.kt")
        val chooser = bodyOf(src, "private fun showRouteChooser(", "private fun refreshWhisperControls(")
        assertTrue("o seletor precisa mostrar a lista", chooser.contains(".setItems(") || chooser.contains(".setAdapter("))
        assertTrue(
            "setMessage + setItems esconde a lista no Android (item 1)",
            !(chooser.contains(".setMessage(") && chooser.contains(".setItems(")),
        )
        val todos = messageAndItemsTogether(launcherFile("ModelSettingsActivity.kt")) +
            messageAndItemsTogether(launcherFile("RemoteSttActivity.kt"))
        assertTrue("diálogos com setMessage+setItems: $todos", todos.isEmpty())
    }

    @Test
    fun item2_refazerNaCpuPreservaAGravacaoENaoRecomecaGravacao() {
        val src = launcherFile("RemoteSttActivity.kt")
        val retry = bodyOf(src, "private fun requestWhisperCpuRetry(", "private fun offerWhiteWhisperCpuRetry(")
        assertFalse("não pode descartar o áudio gravado: $retry", retry.contains("resetRedAudio("))
        assertFalse("não pode começar outra gravação: $retry", retry.contains("startLiveMicTranscription("))
        assertTrue(
            "deve encerrar a captura e transcrever o áudio gravado na CPU como arquivo",
            retry.contains("stopLocalLiveMicTranscription(generateDefinitive = false)") ||
                retry.contains("startWhisperRedFileRetry("),
        )
        val finalize = bodyOf(src, "private fun finalizeLocalLiveWhisper(", "private fun handleWhisperRouteFailure(")
        assertTrue("deve chamar o refazer por arquivo na CPU", finalize.contains("startWhisperRedFileRetry("))
        assertFalse(
            "finalizar não pode recomeçar gravação nova",
            finalize.contains("startLiveMicTranscription()"),
        )
    }

    @Test
    fun item3_loteRefazSoAsCelulasWhisperQueFalharamSemRede() {
        val src = launcherFile("RemoteSttActivity.kt")
        val offer = bodyOf(src, "private fun offerBatchWhisperCpuRetry(", "private fun runBatchTranscription(")
        assertFalse("lote inteiro/remotos não podem ser refeitos: $offer", offer.contains("remoteConfigs"))
        assertFalse("lote inteiro/remotos não podem ser refeitos: $offer", offer.contains("remoteOptions"))
        assertTrue("seleção das células NPU do Whisper", offer.contains("SttBatchRetry"))
        val retryBlock = bodyOf(offer, "fun retryWith(", "when (retry)")
        assertFalse(
            "retry não pode rodar o lote inteiro",
            retryBlock.contains("runBatchTranscription(items, models, remoteConfigs, remoteOptions"),
        )
    }

    @Test
    fun item4_ofertaDeCpuSoComFalhaDaNpuNaoPorRotaOuAbertura() {
        val src = launcherFile("RemoteSttActivity.kt")
        val white = bodyOf(src, "private fun runWhiteLocalTranscription(", "private fun chunkMsForModel(")
        assertFalse(
            "rota NPU não pode transformar todo erro em falha de NPU",
            white.contains("route == PreviewBlockRoute.ORT_NPU ||") ||
                white.contains("route == PreviewBlockRoute.ORT_HYBRID"),
        )
        assertTrue(
            "só a falha originada na NPU (phase == npu) oferece CPU",
            white.contains("outcome.phase == \"npu\""),
        )
        val failureBranch = bodyOf(white, "TranscriptionOutcome.Status.FAILURE ->", "updateProviderOptionVisibility()")
        assertTrue(
            "no ramo FAILURE a oferta só pode vir de outcome.phase == \"npu\"",
            failureBranch.contains("if (outcome.phase == \"npu\" && model != null)"),
        )
    }

    @Test
    fun item5_npuNoMeioDoArquivoDevolveParcialComOrigemNpu() {
        val source = File(temp.root, "long.wav")
        WhisperPcm16Wav.write(
            source,
            WhisperPcm16Wav.floatsToPcm16(FloatArray(4 * 16_000) { i ->
                if ((i / 160) % 4 == 3) 100f / 32768f else 6000f / 32768f * (if (i % 2 == 0) 1f else -1f)
            }),
        )
        class Backend : WhisperOfflineBackend {
            var idx = 0
            override val routeLabel = "fake"
            override val params: Map<String, Any?> = emptyMap()
            override fun transcribeChunk(
                pcm: FloatArray,
                cancel: () -> Boolean,
                onPartialText: (String) -> Unit,
            ): WhisperOfflineChunk = if (idx++ == 0) {
                WhisperOfflineChunk.Text("texto pronto", "htp")
            } else {
                WhisperOfflineChunk.Failure("npu caiu no meio", "npu", origemHtp = true)
            }
            override fun close() {}
        }
        val engine = WhisperOfflineEngine(
            modelId = "m", route = PreviewBlockRoute.ORT_NPU, language = "pt",
            backend = Backend(), maxChunkSamples = 2 * 16_000,
        )
        val outcome = engine.transcribe(source, { false }, {})
        engine.close()
        assertEquals(TranscriptionOutcome.Status.SUCCESS, outcome.status)
        assertTrue("resultado parcial com o texto pronto", outcome.partial)
        assertEquals("texto pronto", outcome.text)
        assertEquals("a origem NPU precisa chegar ao chamador", "npu", outcome.phase)

        val src = launcherFile("RemoteSttActivity.kt")
        val white = bodyOf(src, "private fun runWhiteLocalTranscription(", "private fun chunkMsForModel(")
        assertTrue(
            "o parcial da NPU no arquivo também oferece refazer na CPU",
            white.contains("outcome.partial && outcome.phase == \"npu\"") ||
                white.contains("outcome.phase == \"npu\" && outcome.partial"),
        )
    }

    @Test
    fun item6_runtimeEnabledRespeitaAConstanteDaTrava() {
        val src = launcherFile("LocalAsrCatalog.kt")
        val fn = bodyOf(src, "fun runtimeEnabled(", "fun whisperModelFor(")
        assertTrue("runtimeEnabled precisa consultar WHISPER_PRODUCT_ENABLED: $fn", fn.contains("WHISPER_PRODUCT_ENABLED"))
        assertTrue(LocalAsrCatalog.WHISPER_PRODUCT_ENABLED)
        assertTrue(LocalAsrCatalog.runtimeEnabled("br.gov.sp.pcsp.launcher"))
        assertTrue(LocalAsrCatalog.runtimeEnabled("br.gov.sp.pcsp.launcher.asracceptance"))
    }

    @Test
    fun item7_conclusaoNaoTemPausarETemCancelarVisivelQueFunciona() {
        val src = launcherFile("RemoteSttActivity.kt")
        val pause = bodyOf(src, "private fun toggleLiveMicPause()", "private fun stopLiveMicTranscription(")
        assertFalse(
            "conclusão não pode dizer pausada: $pause",
            pause.contains("Transcrição pausada (em conclusão"),
        )
        assertTrue(
            "na conclusão o toque cancela",
            pause.contains("stopLiveMicTranscription(generateDefinitive = false)") ||
                pause.contains("stopLocalLiveMicTranscription(false)"),
        )
        val stopLocal = bodyOf(src, "private fun stopLocalLiveMicTranscription(", "private fun whisperLiveSink(")
        assertTrue(
            "precisa mostrar um Cancelar visível na conclusão",
            src.contains("showConclusionCancelButton(") ||
                stopLocal.contains("Cancelar transcrição"),
        )
        assertTrue(
            "o contentDescription do Cancelar precisa ser explícito",
            src.contains("Cancelar transcrição"),
        )
    }

    @Test
    fun item8_falhaNaFalaTituloCorretoEParcialNaTela() {
        val src = launcherFile("RemoteSttActivity.kt")
        val finalize = bodyOf(src, "private fun finalizeLocalLiveWhisper(", "private fun handleWhisperRouteFailure(")
        val failureStart = finalize.indexOf("TranscriptionOutcome.Status.FAILURE ->")
        assertTrue("ramo FAILURE presente", failureStart >= 0)
        val failure = finalize.substring(failureStart)
        assertTrue(
            "o título precisa vir do tipo de falha",
            failure.contains("WhisperFailurePolicy.title(") || failure.contains("title = "),
        )
        assertTrue(
            "o texto já transcrito fica na tela marcado como parcial",
            failure.contains("WhisperFailurePolicy.partialStatus(") &&
                (failure.contains("liveTranscriptTextView") || failure.contains("partialText")),
        )
        assertFalse(
            "não pode chamar o diálogo de abertura para falha na fala",
            failure.contains("\"Whisper local indisponível\""),
        )
    }
}
