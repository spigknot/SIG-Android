package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina da separação Parakeet CPU/NPU: IDs, títulos, migração e threads por variante. */
class LocalAsrParakeetSplitTest {

    @Test
    fun idsAndTitles_exactAfterSplit() {
        assertEquals("local.qualcomm-cpu", LocalAsrCatalog.QUALCOMM_CPU_ID)
        assertEquals("local.qualcomm-npu", LocalAsrCatalog.QUALCOMM_NPU_ID)
        assertEquals(
            "Local (Qualcomm Parakeet) - CPU",
            LocalAsrCatalog.titleFor(LocalAsrCatalog.QUALCOMM_CPU_ID)
        )
        assertEquals(
            "Local (Qualcomm Parakeet) - NPU",
            LocalAsrCatalog.titleFor(LocalAsrCatalog.QUALCOMM_NPU_ID)
        )
        assertEquals(
            listOf(
                "local.qualcomm-cpu", "local.qualcomm-npu", "local.tagarela",
                "local.parakeet-ptbr-30s"
            ),
            LocalAsrCatalog.OFFLINE_IDS
        )
        assertTrue(LocalAsrCatalog.isQualcomm("local.qualcomm-cpu"))
        assertTrue(LocalAsrCatalog.isQualcomm("local.qualcomm-npu"))
        assertTrue(LocalAsrCatalog.isQualcomm("local.qualcomm"))
        assertFalse(LocalAsrCatalog.isQualcomm("local.tagarela"))
    }

    @Test
    fun backendFor_separatedIdsCarryTheirBackend() {
        assertEquals("cpu", LocalAsrCatalog.backendFor("local.qualcomm-cpu", "npu"))
        assertEquals("npu", LocalAsrCatalog.backendFor("local.qualcomm-npu", "cpu"))
        // Legado: decide o backend salvo (compat de migração).
        assertEquals("npu", LocalAsrCatalog.backendFor("local.qualcomm", "npu"))
        assertEquals("cpu", LocalAsrCatalog.backendFor("local.qualcomm", "cpu"))
        // Descritores offline carregam o backend da própria variante.
        val descriptors = LocalAsrCatalog.offlineDescriptors(
            setOf("local.qualcomm-cpu", "local.qualcomm-npu", "local.tagarela")
        )
        assertEquals(listOf("cpu", "npu", "tagarela"), descriptors.map { it.backend })
    }

    @Test
    fun migratedQualcommId_onlyLegacyChanges() {
        assertEquals(
            "local.qualcomm-cpu",
            LocalAsrCatalog.migratedQualcommId("local.qualcomm", "cpu")
        )
        assertEquals(
            "local.qualcomm-npu",
            LocalAsrCatalog.migratedQualcommId("local.qualcomm", "npu")
        )
        assertEquals(
            "local.qualcomm-npu",
            LocalAsrCatalog.migratedQualcommId("local.qualcomm-npu", "cpu")
        )
        assertEquals(
            "local.tagarela",
            LocalAsrCatalog.migratedQualcommId("local.tagarela", "npu")
        )
        assertEquals(
            "servidor",
            LocalAsrCatalog.migratedQualcommId("servidor", "npu")
        )
    }

    @Test
    fun migrateLegacy_mapsLegacyQualcommSeedPreservedAndBatch() {
        val valid = setOf("servidor", "local.qualcomm-cpu", "local.qualcomm-npu", "local.tagarela")

        val seeded = LocalAsrSettings.migrateLegacy(
            rawLegacy = "local.qualcomm",
            hasRest = false,
            hasStream = false,
            hasBatch = false,
            validNames = valid,
            legacyQualcommBackend = "npu"
        )
        assertEquals("local.qualcomm-npu", seeded.restId)
        assertEquals("local.qualcomm-npu", seeded.streamId)
        assertEquals(listOf("local.qualcomm-npu"), seeded.batchIds)

        val preserved = LocalAsrSettings.migrateLegacy(
            rawLegacy = null,
            hasRest = true,
            hasStream = true,
            hasBatch = true,
            validNames = valid,
            existingRest = "local.qualcomm",
            existingStream = "local.tagarela",
            existingBatch = listOf("local.qualcomm", "servidor"),
            legacyQualcommBackend = "cpu"
        )
        assertEquals("local.qualcomm-cpu", preserved.restId)
        assertEquals("local.tagarela", preserved.streamId)
        assertEquals(listOf("local.qualcomm-cpu", "servidor"), preserved.batchIds)
    }

    @Test
    fun effectiveThreads_separatedIdsUseStoredOrDefault() {
        assertEquals(5, LocalAsrSettings.effectiveThreads("local.qualcomm-cpu", "cpu", 5, 8))
        assertEquals(3, LocalAsrSettings.effectiveThreads("local.qualcomm-npu", "npu", 3, 8))
        // Stored inválido vira o padrão do aparelho (n - 1 = 7 em 8 cores), nunca o clamp do else (1).
        assertEquals(7, LocalAsrSettings.effectiveThreads("local.qualcomm-cpu", "cpu", 0, 8))
        assertEquals(7, LocalAsrSettings.effectiveThreads("local.qualcomm-npu", "npu", 99, 8))
    }

    @Test
    fun resolveQualcommThreads_variantWinsLegacyIsFallback() {
        // Variante salva vence (independência CPU/NPU).
        assertEquals(6, LocalAsrSettings.resolveQualcommThreads(6, 2, cores = 8))
        assertEquals(4, LocalAsrSettings.resolveQualcommThreads(4, 6, cores = 8))
        // Sem variante salva, cai na preferência legada compartilhada.
        assertEquals(5, LocalAsrSettings.resolveQualcommThreads(null, 5, cores = 8))
        // Variante inválida também cai no legado.
        assertEquals(5, LocalAsrSettings.resolveQualcommThreads(0, 5, cores = 8))
        // Ambos inválidos ou ausentes: padrão n - 1.
        assertEquals(7, LocalAsrSettings.resolveQualcommThreads(null, 0, cores = 8))
        assertEquals(3, LocalAsrSettings.resolveQualcommThreads(null, null, cores = 4))
    }
}
