package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * INT-3 §3.1–§3.5 — regras puras dos seletores, inventário rápido, relatório
 * parcial, idioma e refinamento. Nenhum teste toca Android/ui.
 */
class Int3ProductPolicyTest {
    @get:Rule val temp = TemporaryFolder()

    private fun facts(vararg ready: Pair<WhisperLocalModel, PreviewBlockRoute>): WhisperRouteFacts {
        val states = mutableMapOf<String, WhisperPackageState>()
        for ((model, route) in ready) {
            for (p in WhisperLocalRoutes.packagesFor(model, route)) {
                states[p.id] = WhisperPackageState.PRESENTE
            }
        }
        return WhisperRouteFacts(
            abi = "arm64-v8a", sdkInt = 34, socModel = "SM8550", socManufacturer = "QTI",
            packageStates = states,
        )
    }

    @Test
    fun travaDeProducaoLigadaEEAceiteTambemLiga() {
        assertTrue(LocalAsrCatalog.WHISPER_PRODUCT_ENABLED)
        assertTrue(LocalAsrCatalog.runtimeEnabled("br.gov.sp.pcsp.launcher"))
        assertTrue(LocalAsrCatalog.runtimeEnabled("br.gov.sp.pcsp.launcher.asracceptance"))
        assertTrue(LocalAsrCatalog.runtimeEnabled("br.gov.sp.pcsp.launcher", override = true))
        // O parâmetro false continua escondendo o Whisper nos seletores/listas
        // (é o que telas usam quando não querem oferecer uma rota ainda pronta).
        val f = facts(WhisperLocalModel.TINY to PreviewBlockRoute.ORT_CPU)
        assertTrue(WhisperSelectorPolicy.selectorIds(WhisperSelectorPolicy.SelectorKind.OFFLINE, f, false).isEmpty())
        assertTrue(WhisperSelectorPolicy.selectorIds(WhisperSelectorPolicy.SelectorKind.STREAM, f, false).isEmpty())
        assertTrue(WhisperSelectorPolicy.quickInstalledIds(f, false).isEmpty())
    }

    @Test
    fun umaRotaProntaApareceNosDoisSeletoresEDizQual() {
        val f = facts(WhisperLocalModel.TINY to PreviewBlockRoute.ORT_CPU)
        val enabled = true
        assertEquals(
            listOf(LocalAsrCatalog.WHISPER_TINY_ID),
            WhisperSelectorPolicy.selectorIds(WhisperSelectorPolicy.SelectorKind.OFFLINE, f, enabled),
        )
        assertEquals(
            listOf(LocalAsrCatalog.WHISPER_TINY_STREAM_ID),
            WhisperSelectorPolicy.selectorIds(WhisperSelectorPolicy.SelectorKind.STREAM, f, enabled),
        )
        val choice = WhisperSelectorPolicy.choice(WhisperLocalModel.TINY, f, storedRouteId = null)
        assertTrue("uma rota pronta deve ser usada: $choice", choice is WhisperSelectorPolicy.RouteChoice.Ready)
        val ready = choice as WhisperSelectorPolicy.RouteChoice.Ready
        assertEquals(PreviewBlockRoute.ORT_CPU, ready.route)
        assertTrue("a tela precisa dizer qual rota: ${ready.label}", ready.label.contains("CPU"))
        // A rota do modelo vale para os dois IDs (branco e vermelho).
        assertEquals(ready.route, WhisperSelectorPolicy.effectiveRoute(WhisperLocalModel.TINY, f, null))
        assertFalse(WhisperSelectorPolicy.isWhisperSelection(LocalAsrCatalog.WHISPER_TINY_STREAM_ID, false))
        assertTrue(WhisperSelectorPolicy.isWhisperSelection(LocalAsrCatalog.WHISPER_TINY_STREAM_ID, true))
    }

    @Test
    fun variasRotasSemEscolhaPedemEscolhaSemSugerirECancelarVoltaAoAnterior() {
        val f = facts(
            WhisperLocalModel.TINY to PreviewBlockRoute.ORT_CPU,
            WhisperLocalModel.TINY to PreviewBlockRoute.WHISPER_CPP,
        )
        val choice = WhisperSelectorPolicy.choice(WhisperLocalModel.TINY, f, storedRouteId = null)
        assertTrue("duas rotas sem escolha não podem eleger uma: $choice", choice is WhisperSelectorPolicy.RouteChoice.Choose)
        val ask = choice as WhisperSelectorPolicy.RouteChoice.Choose
        assertEquals(2, ask.options.size)
        assertNull(WhisperSelectorPolicy.effectiveRoute(WhisperLocalModel.TINY, f, null))

        val previous = WhisperSelectorPolicy.SelectionState(
            selectedId = LocalAsrCatalog.WHISPER_TINY_ID,
            route = PreviewBlockRoute.ORT_CPU,
            routeLabel = "Rota A",
        )
        val action = WhisperSelectorPolicy.select(
            LocalAsrCatalog.WHISPER_TINY_ID, f, storedRouteId = null, enabled = true,
        )
        assertTrue(action is WhisperSelectorPolicy.SelectionAction.AskRoute)
        val pending = action as WhisperSelectorPolicy.SelectionAction.AskRoute
        assertEquals(previous, WhisperSelectorPolicy.cancelRoute(previous))
        assertEquals(LocalAsrCatalog.WHISPER_TINY_ID, pending.pending.selectedId)
        assertNull("o pedido de escolha não sugere rota", pending.pending.route)

        val chosen = WhisperSelectorPolicy.confirmRoute(pending.pending, pending.options.first(), f, null)
        assertEquals(pending.options.first().route, chosen.route)
        assertTrue(chosen.unavailable.isEmpty())
    }

    @Test
    fun rotaGravadaQueSumiuFicaIndisponivelComMotivoENuncaTroca() {
        val f = facts(WhisperLocalModel.TINY to PreviewBlockRoute.ORT_CPU)
        val choice = WhisperSelectorPolicy.choice(
            WhisperLocalModel.TINY, f, storedRouteId = PreviewBlockRoute.ORT_NPU.id,
        )
        assertTrue(choice is WhisperSelectorPolicy.RouteChoice.Unavailable)
        val unavailable = choice as WhisperSelectorPolicy.RouteChoice.Unavailable
        assertTrue("motivo ausente: ${unavailable.reason}", unavailable.reason.isNotBlank())
        assertTrue(unavailable.reason.contains("indisponível"))
        assertNull(
            "rota gravada indisponível não troca sozinha",
            WhisperSelectorPolicy.effectiveRoute(WhisperLocalModel.TINY, f, PreviewBlockRoute.ORT_NPU.id),
        )
        val problem = WhisperSelectorPolicy.storedProblem(
            LocalAsrCatalog.WHISPER_TINY_ID, f, PreviewBlockRoute.ORT_NPU.id, true,
        )
        assertNotNull(problem)
        assertTrue(problem!!.contains("indisponível"))
        // Modelo que deixou de existir no catálogo: motivo, não substituição.
        val unknown = WhisperSelectorPolicy.storedProblem(
            "local.whisper-sumiu", f, null, true,
        )
        assertNotNull(unknown)
        assertTrue(unknown!!.contains("desconhecido"))
    }

    @Test
    fun retryDeNpuNaCpuSoComConfirmacaoUmaOuDuasRotas() {
        val none = WhisperSelectorPolicy.cpuRetry(
            WhisperLocalModel.TINY, facts(),
        )
        assertTrue("sem pacotes não há rota de CPU pronta: $none", none is WhisperSelectorPolicy.CpuRetry.None)
        val one = WhisperSelectorPolicy.cpuRetry(
            WhisperLocalModel.TINY, facts(WhisperLocalModel.TINY to PreviewBlockRoute.ORT_CPU),
        )
        assertTrue(one is WhisperSelectorPolicy.CpuRetry.Confirm)
        assertEquals(PreviewBlockRoute.ORT_CPU, (one as WhisperSelectorPolicy.CpuRetry.Confirm).option.route)
        val two = WhisperSelectorPolicy.cpuRetry(
            WhisperLocalModel.TINY,
            facts(
                WhisperLocalModel.TINY to PreviewBlockRoute.ORT_CPU,
                WhisperLocalModel.TINY to PreviewBlockRoute.WHISPER_CPP,
            ),
        )
        assertTrue(two is WhisperSelectorPolicy.CpuRetry.Choose)
        assertEquals(2, (two as WhisperSelectorPolicy.CpuRetry.Choose).options.size)
        assertFalse(two.options.any { it.route == PreviewBlockRoute.ORT_NPU })
    }

    @Test
    fun inventarioRapidoIncluiWhisperProntoSoComATravaLigada() {
        val f = facts(WhisperLocalModel.TINY to PreviewBlockRoute.ORT_CPU)
        assertEquals(
            setOf(LocalAsrCatalog.WHISPER_TINY_ID, LocalAsrCatalog.WHISPER_TINY_STREAM_ID),
            WhisperSelectorPolicy.quickInstalledIds(f, true),
        )
        val blocks = setOf("qualcomm-common", "qualcomm-cpu", "sherpa-runtime-x86_64")
        val base = SttRoutePolicy.quickInstalledModelIds(
            abi = "x86_64", sherpaRuntimeReady = true, installedBlocks = blocks,
        )
        assertFalse(base.contains(LocalAsrCatalog.WHISPER_TINY_ID))
        val comWhisper = SttRoutePolicy.quickInstalledModelIds(
            abi = "x86_64", sherpaRuntimeReady = true, installedBlocks = blocks,
            whisperReadyModels = setOf(WhisperLocalModel.TINY), includeWhisper = true,
        )
        assertTrue(comWhisper.contains(LocalAsrCatalog.WHISPER_TINY_ID))
        assertTrue(comWhisper.contains(LocalAsrCatalog.WHISPER_TINY_STREAM_ID))
    }

    @Test
    fun refusalForRespeitaATrava() {
        // Trava ligada na INT-4B §4: o produto aceita o Whisper; o parâmetro
        // false continua recusando (é a política que a tela usa para esconder).
        assertNull(LocalAsrEngines.refusalFor(LocalAsrCatalog.WHISPER_TINY_ID))
        assertNotNull(LocalAsrEngines.refusalFor(LocalAsrCatalog.WHISPER_TINY_ID, whisperEnabled = false))
        assertNull(LocalAsrEngines.refusalFor(LocalAsrCatalog.WHISPER_TINY_ID, whisperEnabled = true))
        assertNull(LocalAsrEngines.refusalFor(LocalAsrCatalog.TAGARELA_ID, whisperEnabled = true))
    }

    @Test
    fun idiomasAceitosSaoPtEnEs() {
        assertEquals(listOf("pt", "en", "es"), WhisperLanguages.CODES)
        assertTrue(WhisperLanguages.supported("pt"))
        assertTrue(WhisperLanguages.supported("EN"))
        assertFalse(WhisperLanguages.supported("fr"))
        assertEquals("espanhol", WhisperLanguages.label("es"))
        assertNull(WhisperLanguages.normalize("de"))
    }

    @Test
    fun streamingEmuladoDefaultMarcadoEIndisponivelComMotivoDaRota() {
        val ok = StreamingEmuladoOption.state(
            selectedModelId = LocalAsrCatalog.WHISPER_TINY_STREAM_ID,
            route = PreviewBlockRoute.ORT_CPU,
            storedPreference = null,
            whisperEnabled = true,
        )
        assertTrue(ok.visivel)
        assertTrue("default precisa ser marcado", ok.marcada)
        assertTrue("rota admitida fica habilitada: ${ok.motivo}", ok.habilitada)
        val off = StreamingEmuladoOption.state(
            selectedModelId = LocalAsrCatalog.WHISPER_TINY_STREAM_ID,
            route = PreviewBlockRoute.ORT_CPU,
            storedPreference = false,
            whisperEnabled = true,
        )
        assertFalse(off.marcada)
        val blocked = StreamingEmuladoOption.state(
            selectedModelId = LocalAsrCatalog.WHISPER_SMALL_STREAM_ID,
            route = PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null,
            whisperEnabled = true,
        )
        assertTrue(blocked.visivel)
        assertFalse(blocked.habilitada)
        assertTrue("motivo da rota ausente: '${blocked.motivo}'", blocked.motivo.isNotBlank())
        assertTrue("ajuda do ? ausente: '${blocked.ajuda}'", blocked.ajuda.isNotBlank())
    }

    @Test
    fun parcialNoLoteGanhaMarcaNoRelatorioENuncaViraCompleto() {
        val results = SttBatchPlan.BatchResults(
            runId = "r", inputs = listOf("audio.wav"),
            models = listOf(SttBatchPlan.BatchModel("local.whisper-tiny", "local.whisper-tiny", "Whisper Tiny", true)),
        )
        results.record(0, "local.whisper-tiny", SttBatchPlan.CellResult.Success(
            text = "um trecho", bytesSent = 0L, partial = true, note = "lacuna 1000-4000 ms",
        ))
        assertEquals(1, results.partialCount())
        assertTrue(results.partialNotes().single().contains("lacuna"))
        assertEquals(SttBatchPlan.RowStatus.PARTIAL, results.rowStatus(0))
        assertTrue(results.rowLabel(0).startsWith("Parcial"))
        val txt = results.exportText(temp.newFolder("out"))
        assertTrue("TXT sem marca de parcial: $txt", txt.contains("[PARCIAL: lacuna 1000-4000 ms]"))
        val html = SttBatchHtml.buildDocuments(results.toHtmlJobs(), listOf("Whisper Tiny")).first
        assertTrue("HTML sem marca de parcial", html.contains("PARCIAL"))
        assertTrue("HTML sem motivo", html.contains("lacuna 1000-4000 ms"))
        assertTrue("o texto parcial tem de continuar no relatório", html.contains("um trecho"))
        val file = temp.root.walkTopDown().first { it.isFile && it.name.endsWith(".txt") && it.name.contains("__") }
        assertTrue("TXT individual sem marca", file.readText().contains("[PARCIAL:"))
        assertNotNull("parcial precisa continuar exportável", results.validCell(0, "local.whisper-tiny"))
    }

    @Test
    fun parcialComTextoVazioAindaApareceComoParcial() {
        val results = SttBatchPlan.BatchResults(
            runId = "r2", inputs = listOf("vazio.wav"),
            models = listOf(SttBatchPlan.BatchModel("local.whisper-tiny", "local.whisper-tiny", "Whisper Tiny", true)),
        )
        results.record(0, "local.whisper-tiny", SttBatchPlan.CellResult.Success(
            text = "", partial = true, note = "fala não reconhecida",
        ))
        assertEquals(SttBatchPlan.RowStatus.PARTIAL, results.rowStatus(0))
        assertTrue(results.exportText(temp.newFolder("vazio")).contains("[PARCIAL: fala não reconhecida]"))
    }

    @Test
    fun refinamentoParcialNaoSubstituiTextoExistente() {
        val edit = RefinementEdit(before = "texto atual")
        assertNull(edit.accept("texto refeito", "texto atual", cancelled = false, partial = true))
        assertEquals("texto refeito", edit.accept("texto refeito", "texto atual", cancelled = false, partial = false))
    }

    @Test
    fun vermelhoSoGravaNoT2ENuncaNoRetornoDoParar() {
        val t1 = TranscriptionOutcome.partial("[PARCIAL: trecho 10-20 s]")
        val pending = WhisperRedLivePolicy.fromStop(t1)
        assertEquals("O retorno do Parar só sinaliza conclusão", "Em conclusão…", pending.statusText)
        assertFalse("texto do Parar não pode virar status de gravação",
            pending.statusText.contains("[PARCIAL"))

        val t2 = TranscriptionOutcome.success("texto final completo")
        val saved = WhisperRedLivePolicy.fromFinal(t2, "texto final completo")
        assertNotNull(saved)
        assertEquals("texto final completo", saved!!.text)
        assertFalse(saved.partial)

        val parcial = TranscriptionOutcome.partial("texto ate aqui")
            .copy(message = "lacuna 10000-40000 ms")
        val savedParcial = WhisperRedLivePolicy.fromFinal(parcial, "texto ate aqui")
        assertNotNull(savedParcial)
        assertTrue(savedParcial!!.partial)
        assertEquals(
            "aviso em linguagem simples (INT-12 §3)",
            "Transcrição incompleta: faltam trechos do que foi falado.",
            savedParcial.warning,
        )
        assertNull(
            "cancelamento não grava texto",
            WhisperRedLivePolicy.fromFinal(TranscriptionOutcome.cancelled(), "nao salvar"),
        )
        assertNull(
            "falha não grava texto",
            WhisperRedLivePolicy.fromFinal(TranscriptionOutcome.failure("x", "falhou"), "nao salvar"),
        )
    }
}
