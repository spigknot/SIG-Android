package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockModel
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-1 §3.6 — estado puro da opção "Streaming emulado" para o modelo/rota do
 * microfone vermelho: aparece, habilita, marca, motivo e texto do "?", sem
 * apagar a escolha gravada e sem trocar rota.
 */
class StreamingEmuladoOptionTest {

    @Test
    fun travaDesligadaEscondeAOpcaoMesmoComWhisperNoVermelho() {
        val state = StreamingEmuladoOption.state(
            selectedModelId = LocalAsrCatalog.WHISPER_TINY_STREAM_ID,
            route = PreviewBlockRoute.ORT_NPU,
            storedPreference = null,
            whisperEnabled = false,
        )
        assertFalse(state.visivel)
        assertFalse(state.habilitada)
        assertFalse(state.decisao.pedido)
        assertTrue("preferência efetiva continua default true", state.marcada)
        assertEquals("", state.motivo)
        assertEquals(StreamingEmuladoHelp.BASE_TEXT, state.ajuda)
        assertEquals(WhisperPreviewModeSettings.HELP, state.ajudaCurta)
    }

    @Test
    fun travaLigadaEmTesteMostraSoNoIdStreamDoWhisper() {
        for (model in WhisperLocalModel.entries) {
            val state = StreamingEmuladoOption.state(
                selectedModelId = model.streamId,
                route = PreviewBlockRoute.ORT_NPU,
                storedPreference = null,
                whisperEnabled = true,
            )
            assertTrue(model.name, state.visivel)
        }
        val naoWhisper = StreamingEmuladoOption.state(
            "local.n560", PreviewBlockRoute.ORT_NPU, null, whisperEnabled = true,
        )
        assertFalse(naoWhisper.visivel)
        val offlineWhisper = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_TINY_ID, PreviewBlockRoute.ORT_NPU, null, whisperEnabled = true,
        )
        assertFalse("o microfone vermelho usa o ID -stream", offlineWhisper.visivel)
        val desconhecido = StreamingEmuladoOption.state(
            "local.whisper-desconhecido-stream", PreviewBlockRoute.ORT_NPU, null, whisperEnabled = true,
        )
        assertFalse(desconhecido.visivel)
    }

    @Test
    fun rotaAdmitidaHabilitaEMarcaPelaPreferencia() {
        val admissao = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.TINY, PreviewBlockRoute.ORT_NPU,
        )
        assertTrue(admissao.available)
        val state = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_TINY_STREAM_ID, PreviewBlockRoute.ORT_NPU, null, whisperEnabled = true,
        )
        assertTrue(state.visivel)
        assertTrue("rota Tiny×NPU 0,514 s é admitida", state.habilitada)
        assertTrue("default marcado", state.marcada)
        assertEquals(admissao.displayText(), state.motivo)
        assertEquals(StreamingEmuladoHelp.text(admissao), state.ajuda)
        assertTrue(state.decisao.pedido)
        assertTrue(state.decisao.liberado)
        assertFalse(state.decisao.bloqueadoPelaRota)
        assertTrue(state.motivo.contains("0,514 s"))
        assertTrue(state.motivo.contains("medido só por bloco"))
        assertEquals(
            StreamingEmuladoDecision.decidir(null, "Tiny", admissao).receiptFields(),
            state.decisao.receiptFields(),
        )

        // Preferência false gravada vence o default, sem apagar.
        val desmarcada = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_TINY_STREAM_ID, PreviewBlockRoute.ORT_NPU, false, whisperEnabled = true,
        )
        assertTrue(desmarcada.visivel)
        assertTrue(desmarcada.habilitada)
        assertFalse(desmarcada.marcada)
        assertFalse(desmarcada.decisao.pedido)
        assertFalse(desmarcada.decisao.liberado)
    }

    @Test
    fun rotaIndisponivelDesabilitaComMotivoENaoApagaAEscolha() {
        val admissao = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.SMALL, PreviewBlockRoute.ORT_CPU,
        )
        assertFalse(admissao.available)
        val state = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_SMALL_STREAM_ID, PreviewBlockRoute.ORT_CPU,
            storedPreference = null, whisperEnabled = true,
        )
        assertTrue(state.visivel)
        assertFalse("3,442 s > 2,5 s", state.habilitada)
        assertTrue("preferência marcada não é apagada", state.marcada)
        assertTrue(state.motivo.contains("3,442 s"))
        assertTrue(state.ajuda.contains("Indisponível neste modelo ou rota"))
        assertTrue(state.decisao.pedido)
        assertFalse(state.decisao.liberado)
        assertTrue(state.decisao.bloqueadoPelaRota)
        assertTrue(state.ajuda.contains("bloco de 20 s custa 3,442 s"))

        // Escolha false gravada sobrevive à rota indisponível.
        val desmarcada = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_SMALL_STREAM_ID, PreviewBlockRoute.ORT_CPU,
            storedPreference = false, whisperEnabled = true,
        )
        assertFalse(desmarcada.habilitada)
        assertFalse(desmarcada.marcada)
        assertFalse(desmarcada.decisao.pedido)
        assertFalse("sem pedido não há bloqueio pela rota", desmarcada.decisao.bloqueadoPelaRota)
    }

    @Test
    fun rotaNaoMedidaOuAusenteFicaIndisponivelComMotivoDeNaoMedida() {
        val semMedida = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_SMALL_STREAM_ID, PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null, whisperEnabled = true,
        )
        assertTrue(semMedida.visivel)
        assertFalse(semMedida.habilitada)
        assertTrue(semMedida.motivo.contains("custo não medido nesta rota"))
        assertTrue(semMedida.ajuda.contains("custo não medido nesta rota"))
        assertTrue(semMedida.decisao.bloqueadoPelaRota)

        val semRota = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_TINY_STREAM_ID, null, null, whisperEnabled = true,
        )
        assertTrue(semRota.visivel)
        assertFalse(semRota.habilitada)
        assertTrue(semRota.motivo.contains("custo não medido nesta rota"))
        assertFalse(semRota.decisao.liberado)

        val turboHybrid = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_V3TURBO_STREAM_ID, PreviewBlockRoute.ORT_HYBRID,
            null, whisperEnabled = true,
        )
        assertTrue(turboHybrid.habilitada)
        assertTrue(turboHybrid.motivo.contains("aquecimento de 7,5 s"))
    }

    @Test
    fun whisperCppHabilitadoAposMedicaoIntegraEAjudaEdaRota() {
        val base = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_BASE_STREAM_ID, PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null, whisperEnabled = true,
        )
        assertTrue(base.visivel)
        assertTrue("Base × whisper.cpp medido passa a habilitar", base.habilitada)
        assertTrue(base.marcada)
        assertTrue(base.decisao.liberado)
        assertTrue(base.motivo.contains("6,38 s"))
        assertEquals(StreamingEmuladoHelp.CPP_BASE_TEXT, base.ajuda)
        assertTrue(base.ajuda.contains("16,0 e 16,9 s"))
        assertTrue(base.ajuda.contains("6,2 e 6,9 s"))
        assertTrue(base.ajuda.contains("aparelho de teste"))

        val tiny = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_TINY_STREAM_ID, PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null, whisperEnabled = true,
        )
        assertTrue("Tiny × whisper.cpp medido só por bloco", tiny.habilitada)
        assertTrue(tiny.motivo.contains("medido só por bloco"))
        assertEquals(StreamingEmuladoHelp.CPP_BLOCK_ONLY_TEXT, tiny.ajuda)

        val small = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_SMALL_STREAM_ID, PreviewBlockRoute.WHISPER_CPP,
            storedPreference = null, whisperEnabled = true,
        )
        assertFalse("Small × whisper.cpp sem medida continua indisponível", small.habilitada)
        assertTrue(small.ajuda.contains("custo não medido nesta rota"))
    }
}
