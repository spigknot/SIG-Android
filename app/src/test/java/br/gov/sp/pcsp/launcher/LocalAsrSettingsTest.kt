package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 A02: migração, threads e validação dos campos offline. */
class LocalAsrSettingsTest {

    @Test
    fun upgradeWithEachValidLegacy_seedsBothSelectorsAndBatch() {
        val migrated = LocalAsrSettings.migrateLegacy(
            rawLegacy = "Grok STT",
            hasRest = false,
            hasStream = false,
            hasBatch = false,
            validNames = setOf("servidor", "Grok STT")
        )
        assertEquals("Grok STT", migrated.restId)
        assertEquals("Grok STT", migrated.streamId)
        assertTrue(migrated.batchIds.contains("Grok STT"))
    }

    @Test
    fun upgradeMissingOrInvalid_fallsBackToServer() {
        val missing = LocalAsrSettings.migrateLegacy(
            rawLegacy = null,
            hasRest = false,
            hasStream = false,
            hasBatch = false,
            validNames = setOf("servidor")
        )
        assertEquals("servidor", missing.restId)
        val invalid = LocalAsrSettings.migrateLegacy(
            rawLegacy = "invalido",
            hasRest = false,
            hasStream = false,
            hasBatch = false,
            validNames = setOf("servidor")
        )
        assertEquals("servidor", invalid.restId)
    }

    @Test
    fun partiallyMigrated_preservesNewKeys() {
        val migrated = LocalAsrSettings.migrateLegacy(
            rawLegacy = "Grok STT",
            hasRest = true,
            hasStream = false,
            hasBatch = true,
            validNames = setOf("servidor", "Grok STT"),
            existingRest = "servidor",
            existingBatch = listOf("servidor")
        )
        assertEquals("servidor", migrated.restId)
        assertEquals(listOf("servidor"), migrated.batchIds)
    }

    @Test
    fun changingOneSelection_doesNotTouchOthers() {
        val state = LocalAsrSettings.State(
            restId = "servidor",
            streamId = "servidor",
            batchIds = listOf("servidor")
        )
        val updated = LocalAsrSettings.withRestId(state, "Grok STT")
        assertEquals("servidor", updated.streamId)
        assertEquals(listOf("servidor"), updated.batchIds)
    }

    @Test
    fun removal_neverRedirectsToCloud() {
        assertEquals(emptyList<String>(), LocalAsrSettings.pruneBatch(listOf("local.tagarela"), "local.tagarela"))
        assertEquals(listOf("servidor"), LocalAsrSettings.pruneBatch(listOf("local.tagarela", "servidor"), "local.tagarela"))
    }

    @Test
    fun nemotronThreads_followMatrix() {
        assertEquals(1, LocalAsrSettings.nemotronThreads(1))
        assertEquals(1, LocalAsrSettings.nemotronThreads(2))
        assertEquals(3, LocalAsrSettings.nemotronThreads(4))
        assertEquals(7, LocalAsrSettings.nemotronThreads(8))
        assertEquals(11, LocalAsrSettings.nemotronThreads(12))
    }

    @Test
    fun allLocalModelsDefault_followCoresMinusOne() {
        assertEquals(1, LocalAsrSettings.defaultThreads(1))
        assertEquals(1, LocalAsrSettings.defaultThreads(2))
        assertEquals(3, LocalAsrSettings.defaultThreads(4))
        assertEquals(7, LocalAsrSettings.defaultThreads(8))
        assertEquals(11, LocalAsrSettings.defaultThreads(12))
        // Todos os modelos locais (offline e streaming) caem em n - 1 quando sem override válido.
        for (id in LocalAsrCatalog.OFFLINE_IDS + LocalAsrCatalog.ONLINE_IDS) {
            assertEquals(7, LocalAsrSettings.effectiveThreads(id, "", 0, 8))
            assertEquals(3, LocalAsrSettings.effectiveThreads(id, "", 0, 4))
        }
    }

    @Test
    fun eightCores_eightNeedsNoWarning_nineWarnsAndReachesEngine() {
        assertFalse(LocalAsrSettings.needsThreadWarning(8, 8))
        assertTrue(LocalAsrSettings.needsThreadWarning(9, 8))
        assertTrue(LocalAsrSettings.validateThreads("9"))
    }

    @Test
    fun invalidThreadInputs_doNotPersist() {
        assertFalse(LocalAsrSettings.validateThreads("0"))
        assertFalse(LocalAsrSettings.validateThreads("-1"))
        assertFalse(LocalAsrSettings.validateThreads(""))
        assertFalse(LocalAsrSettings.validateThreads("65"))
        assertFalse(LocalAsrSettings.validateThreads("99999999999999999999"))
        assertFalse(LocalAsrSettings.validateThreads("2.5"))
    }

    @Test
    fun nemotronPerVariant_storedWinsAbsentOrInvalidFallsToAutoCminus1() {
        // Por variante: manual salvo vale so para aquela; ausente/invalido = C-1.
        assertEquals(7, LocalAsrSettings.effectiveNemotronThreads("local.n560", 8, null))
        assertEquals(3, LocalAsrSettings.effectiveNemotronThreads("local.n560", 8, 3))
        assertEquals(7, LocalAsrSettings.effectiveNemotronThreads("local.n320", 8, 0))
        assertEquals(7, LocalAsrSettings.effectiveNemotronThreads("local.n1120", 8, 65))
        assertEquals(1, LocalAsrSettings.effectiveNemotronThreads("local.n560", 1, null))
    }

    @Test
    fun effectiveThreads_nemotronUsesVariantStored() {
        assertEquals(4, LocalAsrSettings.effectiveThreads("local.n320", "", 4, 8))
        assertEquals(7, LocalAsrSettings.effectiveThreads("local.n1120", "", 0, 8))
        assertEquals(7, LocalAsrSettings.effectiveThreads("local.n560", "", 99, 8))
    }

    @Test
    fun nemotronRoutesPerVariant() {
        assertTrue(LocalAsrSettings.isNemotronRoute("local.n320"))
        assertTrue(LocalAsrSettings.isNemotronRoute("local.n560"))
        assertTrue(LocalAsrSettings.isNemotronRoute("local.n1120"))
        assertEquals(false, LocalAsrSettings.isNemotronRoute("local.tagarela"))
        assertEquals(false, LocalAsrSettings.isNemotronRoute("local.qualcomm-npu"))
    }

    @Test
    fun npuUsesThreadsOnAuxCpu() {
        assertEquals(2, LocalAsrSettings.effectiveThreads("local.qualcomm", "npu", 2, 8))
    }
}
