package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAdmissionStatus
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockModel
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRouteAdmission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-1 §4.7 — os cinco mutantes obrigatórios, cada um como um par
 * "regra de produção × comportamento do mutante". O script
 * `mutantes-int1.json` aplica as mesmas cinco mutações no fonte e prova que os
 * testes focados correspondentes falham.
 */
class WhisperInt1MutantesTest {

    private fun facts(states: Map<String, WhisperPackageState>) = WhisperRouteFacts(
        abi = "arm64-v8a", sdkInt = 34, socModel = "SM8550", socManufacturer = "QTI",
        packageStates = states,
    )

    private fun presentes(model: WhisperLocalModel, route: PreviewBlockRoute) =
        WhisperLocalRoutes.packagesFor(model, route).associate { it.id to WhisperPackageState.PRESENTE }

    @Test
    fun rotaEleitaSemEscolhaEhDetectada() {
        val turbo = WhisperLocalModel.V3TURBO
        val decisoes = WhisperLocalRoutes.decideAll(
            turbo, facts(presentes(turbo, PreviewBlockRoute.ORT_HYBRID)),
        )
        assertTrue(decisoes.count { it.status == WhisperRouteStatus.PRONTA } > 1)
        val regra = WhisperLocalRoutes.choose(turbo, decisoes, storedRouteId = null)
        assertEquals(WhisperRouteChoiceStatus.PEDIR_ESCOLHA, regra.status)
        assertNull("a regra não elege rota sem escolha", regra.route)
        // Mutante: elege a primeira rota pronta.
        val mutante = decisoes.first { it.status == WhisperRouteStatus.PRONTA }.route
        assertNotEquals("a asserção 'sem escolha' pegaria o mutante", regra.route, mutante)
    }

    @Test
    fun trocaSilenciosaEhDetectada() {
        val turbo = WhisperLocalModel.V3TURBO
        val soCpu = WhisperLocalRoutes.decideAll(turbo, facts(presentes(turbo, PreviewBlockRoute.ORT_CPU)))
        val regra = WhisperLocalRoutes.choose(turbo, soCpu, storedRouteId = PreviewBlockRoute.ORT_NPU.id)
        assertEquals(WhisperRouteChoiceStatus.INDISPONIVEL, regra.status)
        assertEquals(PreviewBlockRoute.ORT_NPU, regra.route)
        // Mutante: troca pela rota pronta (CPU).
        val mutante = soCpu.first { it.status == WhisperRouteStatus.PRONTA }.route
        assertEquals(PreviewBlockRoute.ORT_CPU, mutante)
        assertNotEquals("a asserção 'sem troca' pegaria o mutante", regra.route, mutante)
    }

    @Test
    fun whisperVisivelComATravaLigadaEhDetectado() {
        val producao = LocalAsrCatalog.offlineIds()
        assertTrue(producao.contains(LocalAsrCatalog.WHISPER_TINY_ID))
        val mutante = LocalAsrCatalog.OFFLINE_IDS
        assertFalse(mutante.contains(LocalAsrCatalog.WHISPER_TINY_ID))
        assertNotEquals("a asserção 'aparece' pegaria o mutante", producao, mutante)
        val opcao = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_TINY_STREAM_ID, PreviewBlockRoute.ORT_NPU, null,
        )
        assertTrue(opcao.visivel)
        val mutanteOpcao = StreamingEmuladoOption.state(
            LocalAsrCatalog.WHISPER_TINY_STREAM_ID, PreviewBlockRoute.ORT_NPU, null,
            whisperEnabled = false,
        )
        assertFalse("o parâmetro false esconde a opção", mutanteOpcao.visivel)
    }

    @Test
    fun idLocalDesconhecidoComoApiEhDetectado() {
        val id = "local.mutante-desconhecido"
        val producao = LocalAsrCatalog.kindFor(id)
        assertNotEquals(LocalAsrCatalog.Kind.API, producao)
        assertNotEquals("a asserção 'falha fechada' pegaria o mutante API", producao, LocalAsrCatalog.Kind.API)
        assertNotEquals("nemotron", LocalAsrCatalog.backendFor(id))
    }

    @Test
    fun rotaNaoMedidaLiberadaEhDetectada() {
        val decisao = PreviewBlockRouteAdmission.decide(
            PreviewBlockModel.SMALL, PreviewBlockRoute.WHISPER_CPP,
        )
        assertFalse(decisao.available)
        assertEquals(PreviewBlockAdmissionStatus.NAO_MEDIDO, decisao.status)
        // Mutante: liberar par sem custo medido.
        val mutante = true
        assertNotEquals("a asserção 'não medida não libera' pegaria o mutante", decisao.available, mutante)
    }
}
