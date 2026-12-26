package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-1 §4.1/§4.2/§4.3 — trava desligada (listas idênticas à base), trava
 * ligada por parâmetro (4 itens por lista, ordem Tiny/Base/Small/Turbo, sem
 * duplicado por rota) e falha fechada de `local.*` desconhecido.
 */
class WhisperLocalCatalogTest {

    private val allIds: Set<String> = (LocalAsrCatalog.OFFLINE_IDS + LocalAsrCatalog.ONLINE_IDS +
        LocalAsrCatalog.WHISPER_ALL_IDS).toSet()

    @Test
    fun travaLigadaNoProdutoEBaseContinuaSemWhisper() {
        assertTrue("a trava do produto está ligada desde a INT-4B §4", LocalAsrCatalog.WHISPER_PRODUCT_ENABLED)

        // Lista padrão (trava ligada): base + os 4 IDs do Whisper; a lista base
        // OFFLINE_IDS/ONLINE_IDS continua sem Whisper.
        assertEquals(
            LocalAsrCatalog.OFFLINE_IDS + LocalAsrCatalog.WHISPER_OFFLINE_IDS,
            LocalAsrCatalog.offlineIds(),
        )
        assertEquals(
            LocalAsrCatalog.ONLINE_IDS + LocalAsrCatalog.WHISPER_ONLINE_IDS,
            LocalAsrCatalog.onlineIds(),
        )
        assertTrue(LocalAsrCatalog.offlineIds(false).none { it in LocalAsrCatalog.WHISPER_ALL_IDS })
        assertTrue(LocalAsrCatalog.onlineIds(false).none { it in LocalAsrCatalog.WHISPER_ALL_IDS })

        // Descrições completas (IDs, títulos, ordem) da matriz base, pedindo
        // explicitamente a lista sem Whisper.
        val offline = LocalAsrCatalog.offlineDescriptors(allIds, includeWhisper = false)
        assertEquals(
            listOf(
                "local.qualcomm-cpu", "local.qualcomm-npu", "local.tagarela",
                "local.parakeet-ptbr-30s",
            ),
            offline.map { it.id },
        )
        assertEquals(
            listOf(
                LocalAsrCatalog.QUALCOMM_CPU_TITLE, LocalAsrCatalog.QUALCOMM_NPU_TITLE,
                LocalAsrCatalog.TAGARELA_TITLE, LocalAsrCatalog.PARAKEET_PTBR_30S_TITLE,
            ),
            offline.map { it.title },
        )
        assertEquals(listOf("cpu", "npu", "tagarela", "parakeet-ptbr-30s"), offline.map { it.backend })
        assertTrue(offline.all { it.purpose == LocalAsrCatalog.Purpose.FILES })
        assertTrue(offline.all { it.kind == LocalAsrCatalog.Kind.DEVICE_OFFLINE })

        val online = LocalAsrCatalog.onlineDescriptors(allIds, includeWhisper = false)
        assertEquals(
            listOf("local.n320", "local.n560", "local.n1120"),
            online.map { it.id },
        )
        assertEquals(
            listOf(
                LocalAsrCatalog.N320_TITLE, LocalAsrCatalog.N560_TITLE, LocalAsrCatalog.N1120_TITLE,
            ),
            online.map { it.title },
        )
        assertTrue(online.all { it.purpose == LocalAsrCatalog.Purpose.RED_STREAM })
        assertTrue(online.all { it.kind == LocalAsrCatalog.Kind.DEVICE_STREAM })

        // Só a trava por parâmetro liga os 4 modelos nas duas listas.
        assertEquals(4, LocalAsrCatalog.WHISPER_OFFLINE_IDS.size)
        assertEquals(4, LocalAsrCatalog.WHISPER_ONLINE_IDS.size)
        assertEquals(8, LocalAsrCatalog.WHISPER_ALL_IDS.size)
        assertEquals(8, LocalAsrCatalog.WHISPER_ALL_IDS.distinct().size)
    }

    @Test
    fun travaLigadaEmTesteDaQuatroItensPorListaNessaOrdem() {
        val offline = LocalAsrCatalog.offlineDescriptors(allIds, includeWhisper = true)
            .filter { it.id in LocalAsrCatalog.WHISPER_OFFLINE_IDS }
        val online = LocalAsrCatalog.onlineDescriptors(allIds, includeWhisper = true)
            .filter { it.id in LocalAsrCatalog.WHISPER_ONLINE_IDS }

        val esperados = listOf(
            LocalAsrCatalog.WHISPER_TINY_ID,
            LocalAsrCatalog.WHISPER_BASE_ID,
            LocalAsrCatalog.WHISPER_SMALL_ID,
            LocalAsrCatalog.WHISPER_V3TURBO_ID,
        )
        assertEquals("4 itens no branco", 4, offline.size)
        assertEquals(esperados, offline.map { it.id })
        assertEquals("4 itens no vermelho", 4, online.size)
        assertEquals(esperados.map { it + "-stream" }, online.map { it.id })
        assertTrue(offline.all { it.purpose == LocalAsrCatalog.Purpose.FILES })
        assertTrue(online.all { it.purpose == LocalAsrCatalog.Purpose.RED_STREAM })
        assertTrue(offline.all { it.kind == LocalAsrCatalog.Kind.DEVICE_OFFLINE })
        assertTrue(online.all { it.kind == LocalAsrCatalog.Kind.DEVICE_STREAM })
        assertTrue((offline + online).all { it.backend == "whisper" })

        // Títulos iguais nas duas listas (decisão do §2) e um item por modelo:
        // nenhum duplicado por rota no ID nem no título.
        assertEquals(offline.map { it.title }, online.map { it.title })
        assertEquals(
            listOf(
                "Local (Whisper Tiny)", "Local (Whisper Base)",
                "Local (Whisper Small)", "Local (Whisper Large V3 Turbo)",
            ),
            offline.map { it.title },
        )

        // No modelo correto: os 8 IDs mapeiam para 4 modelos (par branco/vermelho).
        val modelos = LocalAsrCatalog.WHISPER_ALL_IDS.map { LocalAsrCatalog.whisperModelFor(it) }
        assertEquals(WhisperLocalModel.entries.toList(), modelos.filterNotNull().distinct())
        assertEquals(WhisperLocalCatalog.models, modelos.filterNotNull().distinct())
    }

    @Test
    fun catalogoDosOitoIdsComFinalidadeTipoTituloEModelo() {
        val expected = listOf(
            Triple("local.whisper-tiny", WhisperLocalModel.TINY, "Local (Whisper Tiny)"),
            Triple("local.whisper-base", WhisperLocalModel.BASE, "Local (Whisper Base)"),
            Triple("local.whisper-small", WhisperLocalModel.SMALL, "Local (Whisper Small)"),
            Triple("local.whisper-v3turbo", WhisperLocalModel.V3TURBO, "Local (Whisper Large V3 Turbo)"),
        )
        for ((id, model, title) in expected) {
            assertEquals(model, LocalAsrCatalog.whisperModelFor(id))
            assertEquals(model, LocalAsrCatalog.whisperModelFor(id + "-stream"))
            assertEquals(title, LocalAsrCatalog.titleFor(id))
            assertEquals(title, LocalAsrCatalog.titleFor(id + "-stream"))
            assertEquals(LocalAsrCatalog.Purpose.FILES, LocalAsrCatalog.purposeFor(id))
            assertEquals(LocalAsrCatalog.Purpose.RED_STREAM, LocalAsrCatalog.purposeFor(id + "-stream"))
            assertEquals(LocalAsrCatalog.Kind.DEVICE_OFFLINE, LocalAsrCatalog.kindFor(id))
            assertEquals(LocalAsrCatalog.Kind.DEVICE_STREAM, LocalAsrCatalog.kindFor(id + "-stream"))
            assertEquals("whisper", LocalAsrCatalog.backendFor(id))
            assertEquals("whisper", LocalAsrCatalog.backendFor(id + "-stream"))
            assertEquals(
                WhisperOrtModelCatalog.identity(model.ortModel).model, model.ortModel,
            )
        }
        assertEquals(WhisperOrtModelCatalog.MODEL_TINY, WhisperLocalModel.TINY.ortModel)
        assertEquals(WhisperOrtModelCatalog.MODEL_BASE, WhisperLocalModel.BASE.ortModel)
        assertEquals(WhisperOrtModelCatalog.MODEL_SMALL, WhisperLocalModel.SMALL.ortModel)
        assertEquals(WhisperOrtModelCatalog.MODEL, WhisperLocalModel.V3TURBO.ortModel)
    }

    @Test
    fun localDesconhecidoFalhaFechadoNuncaViraApiServidorNemotron() {
        val desconhecidos = listOf(
            "local.desconhecido", "local.whisper-desconhecido", "local.",
            "local.whisper-tiny-ort", "local.whisper-tiny-stream-ort", "local.nemotron-x",
        )
        for (id in desconhecidos) {
            assertTrue(id, LocalAsrCatalog.kindFor(id) != LocalAsrCatalog.Kind.API)
            assertTrue(id, LocalAsrCatalog.kindFor(id) != LocalAsrCatalog.Kind.SERVER)
            assertEquals(id, LocalAsrCatalog.Kind.UNKNOWN_LOCAL, LocalAsrCatalog.kindFor(id))
            assertTrue(id, LocalAsrCatalog.backendFor(id) != "nemotron")
            assertTrue(id, LocalAsrCatalog.backendFor(id) != "api")
            assertEquals(id, LocalAsrCatalog.UNKNOWN_LOCAL_BACKEND, LocalAsrCatalog.backendFor(id))
            assertEquals(id, LocalAsrCatalog.Purpose.UNKNOWN, LocalAsrCatalog.purposeFor(id))
            assertTrue(id, LocalAsrCatalog.titleFor(id) != "servidor")
            assertNotNull(id, LocalAsrCatalog.titleFor(id))
        }
        // Remotos conhecidos preservam a classificação original.
        assertEquals(LocalAsrCatalog.Kind.SERVER, LocalAsrCatalog.kindFor("servidor"))
        assertEquals(LocalAsrCatalog.Kind.API, LocalAsrCatalog.kindFor("grok"))
        assertEquals("nemotron", LocalAsrCatalog.backendFor("grok"))
        assertFalse(SttRoutePolicy.isServerNemotron("local.unknown"))
    }

    @Test
    fun modelosLocaisDaTravaTemQuatroCartoesPorCategoriaSemRotaNoItem() {
        val baseOffline = LocalAsrModelCards.forCategory(
            LocalAsrModelCards.CATEGORY_OFFLINE, includeWhisper = false,
        )
        val baseStreaming = LocalAsrModelCards.forCategory(
            LocalAsrModelCards.CATEGORY_STREAMING, includeWhisper = false,
        )
        assertEquals(4, baseOffline.size)
        assertEquals(3, baseStreaming.size)
        assertTrue((baseOffline + baseStreaming).none { it.backend == "whisper" })

        val offline = LocalAsrModelCards.forCategory(
            LocalAsrModelCards.CATEGORY_OFFLINE, includeWhisper = true,
        )
        val streaming = LocalAsrModelCards.forCategory(
            LocalAsrModelCards.CATEGORY_STREAMING, includeWhisper = true,
        )
        val whisperOffline = offline.filter { it.backend == "whisper" }
        val whisperStreaming = streaming.filter { it.backend == "whisper" }
        assertEquals(4, whisperOffline.size)
        assertEquals(4, whisperStreaming.size)
        val titles = listOf(
            "Local (Whisper Tiny)", "Local (Whisper Base)",
            "Local (Whisper Small)", "Local (Whisper Large V3 Turbo)",
        )
        assertEquals(titles, whisperOffline.map { it.title })
        assertEquals(titles, whisperStreaming.map { it.title })
        assertEquals(titles.toSet().size, whisperOffline.map { it.title }.toSet().size)
        assertEquals(4, whisperOffline.map { it.modelId }.distinct().size)
        assertEquals(4, whisperStreaming.map { it.modelId }.distinct().size)
        // O item é por modelo: o título/ID não carrega rota.
        assertTrue((offline + streaming).none {
            it.backend == "whisper" && Regex("whisper\\.cpp|ort|onnx", RegexOption.IGNORE_CASE)
                .containsMatchIn(it.title)
        })
    }
}
