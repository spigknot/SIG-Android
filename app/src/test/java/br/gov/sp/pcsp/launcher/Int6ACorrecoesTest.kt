package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockCostMeasurement
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockModel
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-6A §2 — correções do PC/emulador.
 *
 * R1: `StreamingEmuladoHelp.text` na rota `whisper.cpp` deve usar a fonte do
 * aparelho quando ela está em uso (data + valor); sem ela, mantém o texto do PC.
 */
class Int6ACorrecoesTest {

    private val mainSrc: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun launcherFile(name: String) =
        File(mainSrc, "java/br/gov/sp/pcsp/launcher/$name")

    private fun rota(model: WhisperLocalModel, route: PreviewBlockRoute): String =
        WhisperBenchmarkIds.routeKey(model, route)

    private fun offlinePoint(
        routeId: String,
        modelId: String,
        threads: Int,
        speed: Double,
        valid: Boolean = true,
    ) = LocalAsrRecommendation.OfflinePoint(
        routeId = routeId,
        modelId = modelId,
        backend = "",
        threads = threads,
        computeSeconds = 10.0 / speed,
        audioSeconds = 10.0,
        valid = valid,
        error = if (valid) "" else "falha",
    )

    private fun streamPoint(
        routeId: String,
        modelId: String,
        threads: Int,
        burstsMs: List<Double>,
        valid: Boolean = true,
    ) = LocalAsrRecommendation.StreamPoint(
        routeId = routeId,
        modelId = modelId,
        chunkMs = 20_000,
        burstsMs = burstsMs,
        firstPreviewMs = null,
        finishMs = 100.0,
        valid = valid,
        error = if (valid) "" else "falha",
        threads = threads,
        firstTextMs = 100.0,
        audioSeconds = 20.0,
        finishComputeMs = 100.0,
    )

    private fun admissaoAparelho(
        model: PreviewBlockModel = PreviewBlockModel.TINY,
        route: PreviewBlockRoute = PreviewBlockRoute.WHISPER_CPP,
        cost: Double = 3.619,
        source: String = "teste no aparelho em 26 de dez. de 2026 09:34",
    ) = PreviewBlockRouteAdmission.decideWithCost(model, route, cost, source)

    @Test
    fun r1_ajudaCitaAparelhoDeTesteComValorSemFonteInterna() {
        val admissao = admissaoAparelho()
        assertTrue("custo do aparelho cabe no limite: ${admissao.reason}", admissao.available)
        val texto = StreamingEmuladoHelp.text(admissao)
        assertTrue("a ajuda deve citar o aparelho de teste: $texto",
            texto.contains("aparelho de teste"))
        assertTrue("a ajuda deve citar o valor do custo: $texto",
            texto.contains("3,619 s"))
        assertFalse("a ajuda não pode levar a fonte interna da rodada: $texto",
            texto.contains("teste no aparelho em") || texto.contains("26 de dez"))
        assertFalse("com custo do aparelho não pode dizer 'medido no PC': $texto",
            texto.contains("medido no PC"))
        assertFalse("com custo do aparelho não pode dizer que a confirmação está pendente: $texto",
            texto.contains("ainda será feita"))
    }

    @Test
    fun r1_semCustoDoAparelhoMantemTextoDoPc() {
        val tiny = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.TINY, PreviewBlockRoute.WHISPER_CPP,
        )
        assertTrue(tiny.available)
        assertEquals(StreamingEmuladoHelp.CPP_BLOCK_ONLY_TEXT, StreamingEmuladoHelp.text(tiny))

        val base = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.BASE, PreviewBlockRoute.WHISPER_CPP,
        )
        assertTrue(base.available)
        assertEquals(StreamingEmuladoHelp.CPP_BASE_TEXT, StreamingEmuladoHelp.text(base))
        assertTrue(base.available)
        assertTrue("o texto usa a medição do aparelho de teste",
            StreamingEmuladoHelp.text(base).contains("aparelho de teste"))
    }

    @Test
    fun r1_outraRotaComCustoDoAparelhoNaoUsaTextoDoWhisperCpp() {
        val admissao = admissaoAparelho(
            model = PreviewBlockModel.TINY,
            route = PreviewBlockRoute.ORT_CPU,
            cost = 0.920,
            source = "teste no aparelho em 26 de dez. de 2026 09:34",
        )
        assertTrue(admissao.available)
        assertEquals(StreamingEmuladoHelp.BASE_TEXT, StreamingEmuladoHelp.text(admissao))
    }

    @Test
    fun r1_opcaoDoStreamingEmuladoUsaCustoDoAparelhoNaAjuda() {
        val cost = PreviewBlockCostMeasurement(
            model = PreviewBlockModel.TINY,
            route = PreviewBlockRoute.WHISPER_CPP,
            cost20sMaxS = 5.77,
            source = "teste no aparelho em 26 de dez. de 2026 09:34",
        )
        val estado = StreamingEmuladoOption.state(
            selectedModelId = LocalAsrCatalog.WHISPER_TINY_STREAM_ID,
            route = PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null,
            whisperEnabled = true,
            deviceCost = cost,
        )
        assertTrue(estado.visivel)
        assertTrue("a opção usa o custo do aparelho", estado.habilitada)
        assertTrue("o motivo cita a fonte do aparelho: ${estado.motivo}",
            estado.motivo.contains("teste no aparelho em 26 de dez. de 2026 09:34"))
        assertTrue("a ajuda cita o aparelho de teste: ${estado.ajuda}",
            estado.ajuda.contains("aparelho de teste"))
        assertFalse("a ajuda não leva a fonte interna: ${estado.ajuda}",
            estado.ajuda.contains("teste no aparelho em") || estado.ajuda.contains("26 de dez"))
        assertTrue("a ajuda cita o valor: ${estado.ajuda}", estado.ajuda.contains("5,77 s"))
    }

    // ------------------------------------------------------------------ R2

    @Test
    fun r2_threadsQueFalharamEmQualquerRotaNaoSaoSugeridosOffline() {
        val pontos = listOf(
            offlinePoint(rota(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP), "tiny", 8, 5.0),
            offlinePoint(rota(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP), "tiny", 6, 2.0),
            offlinePoint(rota(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP), "base", 8, 0.0, valid = false),
            offlinePoint(rota(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP), "base", 6, 3.0),
            offlinePoint(rota(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP), "base", 4, 2.0),
        )
        assertEquals(
            "8 falhou em rota medida do Whisper; a sugestão segura é 6",
            6,
            WhisperThreadSuggestion.offline(pontos),
        )
    }

    @Test
    fun r2_threadsQueFalharamEmQualquerRotaNaoSaoSugeridosStreaming() {
        val pontos = listOf(
            streamPoint(rota(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP), "tiny", 8, listOf(100.0, 100.0)),
            streamPoint(rota(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP), "base", 8, emptyList(), valid = false),
            streamPoint(rota(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP), "base", 6, listOf(300.0, 300.0)),
            streamPoint(rota(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP), "tiny", 6, listOf(400.0, 400.0)),
        )
        assertEquals(
            "8 falhou em rota medida do Whisper; a sugestão segura é 6",
            6,
            WhisperThreadSuggestion.streaming(pontos),
        )
    }

    @Test
    fun r2_semValorSeguroNaoHaSugestao() {
        val offline = listOf(
            offlinePoint(rota(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP), "tiny", 4, 3.0),
            offlinePoint(rota(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP), "tiny", 6, 2.0),
            offlinePoint(rota(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP), "base", 4, 0.0, valid = false),
            offlinePoint(rota(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP), "base", 6, 0.0, valid = false),
        )
        assertNull("todos os valores válidos falharam em alguma rota: sem sugestão",
            WhisperThreadSuggestion.offline(offline))

        val streaming = listOf(
            streamPoint(rota(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP), "tiny", 4, listOf(100.0)),
            streamPoint(rota(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP), "base", 4, emptyList(), valid = false),
        )
        assertNull("todos os valores válidos falharam em alguma rota: sem sugestão",
            WhisperThreadSuggestion.streaming(streaming))

        assertNull(WhisperThreadSuggestion.offline(emptyList()))
        assertNull(WhisperThreadSuggestion.streaming(emptyList()))
    }

    @Test
    fun r2_tabelaSemSugestaoSeguraNaoMostraThreadsDoVencedor() {
        val winner = LocalAsrRecommendation.Winner(
            routeId = WhisperBenchmarkIds.routeKey(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP),
            modelId = WhisperLocalModel.TINY.offlineId,
            backend = PreviewBlockRoute.WHISPER_CPP.id,
            threads = 4,
            label = WhisperLocalModel.TINY.offlineId,
        )
        val linhas = BenchmarkTableText.suggestionLines(winner, whisperThreads = null) { it }
        assertTrue(
            "sem valor seguro a tabela não pode cair nas threads do vencedor: $linhas",
            linhas.isEmpty(),
        )
    }

    @Test
    fun r2_pontosInvalidosNaoInfluenciamOSugerido() {
        val pontos = listOf(
            offlinePoint(rota(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP), "tiny", 8, 9.0, valid = false),
            offlinePoint(rota(WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP), "tiny", 4, 2.0),
        )
        assertEquals("ponto inválido não vira candidato", 4, WhisperThreadSuggestion.offline(pontos))
    }

    @Test
    fun r2_tabelaAoViveSalvaUsamOMesmoUniversoDePontos() {
        val activity = launcherFile("LocalAsrModelsActivity.kt").readText()
        assertTrue("a atividade usa o seam puro offline",
            activity.contains("WhisperThreadSuggestion.offline("))
        assertTrue("a atividade usa o seam puro streaming",
            activity.contains("WhisperThreadSuggestion.streaming("))
        assertTrue("a sugestão lê as entradas salvas por rota (offline)",
            activity.contains("loadOfflineEntries().flatMap { it.points }"))
        assertTrue("a sugestão lê as entradas salvas por rota (streaming)",
            activity.contains("loadStreamingEntries().flatMap { it.points }"))
        assertTrue("a tabela offline usa a sugestão do universo salvo",
            activity.contains("whisperThreads = sugerirThreadsOffline(points)"))
        assertTrue("a tabela streaming usa a sugestão do universo salvo",
            activity.contains("whisperThreads = sugerirThreadsStreaming(points)"))
        assertTrue("o Aplicar recebe o mesmo valor exibido",
            activity.contains("WhisperOrtRoute.setThreads(this, whisperThreads)"))
    }

    @Test
    fun r2_legendaDaLinhaVerdeDizQueEOMelhorPontoDeCadaRota() {
        val table = launcherFile("AsrPerformanceTable.kt").readText()
        assertTrue("a legenda tem de dizer que a linha verde é o melhor ponto de cada rota",
            table.contains("melhor ponto de cada rota"))
        assertFalse("a legenda não pode dizer que a linha verde são as threads sugeridas",
            table.contains("threads sugeridas"))
    }

    // ------------------------------------------------------------------ R3

    private fun policyTextual(): WhisperOrtGenerationPolicy =
        WhisperOrtGenerationPolicy(
            prompt = WhisperOrtPrompt.portuguese(),
            config = WhisperOrtGenerationConfig(
                suppressTokens = emptySet(),
                beginSuppressTokens = emptySet(),
                maxLength = 448,
                eosTokenId = WhisperOrtPrompt.END_OF_TEXT,
                decoderStartTokenId = WhisperOrtPrompt.START_OF_TRANSCRIPT,
            ),
        )

    @Test
    fun r3_caminhoArquivoTambemAbortaARepeticaoDoDecoder() {
        val tok = WhisperOrtTokenizer.fromSubset(
            mapOf("a" to 1, "bem" to 65),
            specialIds = (50257 until 51866).toSet(),
            eosId = WhisperOrtPrompt.END_OF_TEXT,
        )
        // "a" seguido de "bem" repetido: o mesmo tipo de laço degenerado que
        // apareceu em 30 s no Tiny × Onnx RT CPU.
        val script = listOf(1) + List(16) { 65 }
        val backend = WhisperOrtFakeBackend(listOf(script))
        val arquivo = WhisperOrtTranscriber(tok, policyTextual(), aoVivo = false)
            .transcribe(backend, FloatArray(16_000) { 0.1f })
        assertTrue("o caminho arquivo precisa abortar a repetição como o ao vivo",
            arquivo.loopAbortado)
        assertTrue("resultado truncado/parcial", arquivo.truncated)
        assertFalse("o texto não pode sair com a repetição inteira: ${arquivo.text}",
            arquivo.text.contains("bem bem bem"))

        val aoVivo = WhisperOrtTranscriber(tok, policyTextual(), aoVivo = true)
            .transcribe(WhisperOrtFakeBackend(listOf(script)), FloatArray(16_000) { 0.1f })
        assertTrue("controle: o ao vivo já abortava antes", aoVivo.loopAbortado)
    }
}
