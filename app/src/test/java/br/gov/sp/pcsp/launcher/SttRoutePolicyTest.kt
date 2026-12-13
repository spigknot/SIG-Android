package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 A01: roteamento branco/vermelho/arquivos nunca confunde local com servidor. */
class SttRoutePolicyTest {

    private fun remoteCatalog(): List<LocalAsrCatalog.Descriptor> = listOf(
        LocalAsrCatalog.Descriptor(
            id = "servidor",
            title = "servidor",
            purpose = LocalAsrCatalog.Purpose.FILES,
            kind = LocalAsrCatalog.Kind.SERVER,
            backend = "servidor",
            ready = true
        ),
        LocalAsrCatalog.Descriptor(
            id = "grok",
            title = "Grok STT",
            purpose = LocalAsrCatalog.Purpose.FILES,
            kind = LocalAsrCatalog.Kind.API,
            backend = "grok",
            ready = true
        ),
        LocalAsrCatalog.Descriptor(
            id = "deepgram",
            title = "Deepgram Nova 3",
            purpose = LocalAsrCatalog.Purpose.FILES,
            kind = LocalAsrCatalog.Kind.API,
            backend = "deepgram",
            ready = true
        ),
        LocalAsrCatalog.Descriptor(
            id = "assemblyai",
            title = "AssemblyAI",
            purpose = LocalAsrCatalog.Purpose.FILES,
            kind = LocalAsrCatalog.Kind.API,
            backend = "assemblyai",
            ready = true
        ),
        LocalAsrCatalog.Descriptor(
            id = "elevenlabs",
            title = "ElevenLabs Scribe v2",
            purpose = LocalAsrCatalog.Purpose.FILES,
            kind = LocalAsrCatalog.Kind.API,
            backend = "elevenlabs",
            ready = true
        ),
        LocalAsrCatalog.Descriptor(
            id = "muse",
            title = "Muse Voice",
            purpose = LocalAsrCatalog.Purpose.FILES,
            kind = LocalAsrCatalog.Kind.API,
            backend = "muse",
            ready = true
        ),
        LocalAsrCatalog.Descriptor(
            id = "alibaba",
            title = "Alibaba",
            purpose = LocalAsrCatalog.Purpose.FILES,
            kind = LocalAsrCatalog.Kind.API,
            backend = "alibaba",
            ready = true
        ),
        LocalAsrCatalog.Descriptor(
            id = "gemini",
            title = "Gemini",
            purpose = LocalAsrCatalog.Purpose.FILES,
            kind = LocalAsrCatalog.Kind.API,
            backend = "gemini",
            ready = true
        )
    )

    @Test
    fun eightRemotesWithKeys_eligibleInBothMenus() {
        val white = SttRoutePolicy.eligibleForWhite(remoteCatalog(), emptySet())
        val red = SttRoutePolicy.eligibleForRed(remoteCatalog(), emptySet())
        assertEquals(8, white.size)
        assertEquals(8, red.size)
    }

    @Test
    fun withoutKey_serverRemains() {
        val white = SttRoutePolicy.eligibleForWhite(remoteCatalog(), emptySet())
        assertTrue(white.any { it.id == "servidor" })
    }

    @Test
    fun localN560_neverEqualsServerNemotron() {
        assertFalse(SttRoutePolicy.isServerNemotron("local.n560"))
        assertTrue(SttRoutePolicy.isLocalId("local.n560"))
        assertFalse(SttRoutePolicy.isLocalId("servidor"))
    }

    @Test
    fun afterInstallAll_onlyTwoOfflineAndThreeOnline() {
        val installed = setOf(
            "local.qualcomm-cpu", "local.qualcomm-npu", "local.tagarela",
            "local.n320", "local.n560", "local.n1120"
        )
        val offline = SttRoutePolicy.eligibleOffline(installed)
        val online = SttRoutePolicy.eligibleOnline(installed)
        assertEquals(3, offline.size)
        assertEquals(3, online.size)
        // Ordem da matriz pós-separação: Parakeet CPU, Parakeet NPU, TAGARELA.
        assertEquals(
            listOf("local.qualcomm-cpu", "local.qualcomm-npu", "local.tagarela"),
            offline.map { it.id }
        )
    }

    @Test
    fun onlyDownloaded_notEligible() {
        val offline = SttRoutePolicy.eligibleOffline(emptySet())
        assertTrue(offline.isEmpty())
    }

    @Test
    fun quickInstalledIds_onlyCurrentAbiAndOnlyCompleteLocalBlocks() {
        // Apenas x86_64 presente num aparelho arm64 nao pode virar disponibilidade.
        val wrongAbi = SttRoutePolicy.quickInstalledModelIds(
            abi = "arm64-v8a",
            sherpaRuntimeReady = false,
            installedBlocks = setOf("sherpa-runtime-x86_64", "tagarela")
        )
        assertTrue(wrongAbi.isEmpty())

        // Um encoder do Nemotron sem o runtime da ABI atual tambem nao conta.
        val missingRuntime = SttRoutePolicy.quickInstalledModelIds(
            abi = "arm64-v8a",
            sherpaRuntimeReady = false,
            installedBlocks = setOf("nemotron-560ms")
        )
        assertTrue(missingRuntime.isEmpty())

        // TAGARELA precisa do encoder e do runtime Sherpa da ABI atual.
        val tagarela = SttRoutePolicy.quickInstalledModelIds(
            abi = "arm64-v8a",
            sherpaRuntimeReady = true,
            installedBlocks = setOf("sherpa-runtime-arm64-v8a", "tagarela")
        )
        assertEquals(setOf("local.tagarela"), tagarela)

        // Pos-separacao: cada variante instalada certifica o seu proprio ID,
        // independente de qualquer backend escolhido (nao ha mais essa nocao).
        val cpuOnly = SttRoutePolicy.quickInstalledModelIds(
            abi = "arm64-v8a",
            sherpaRuntimeReady = false,
            installedBlocks = setOf("qualcomm-common", "qualcomm-cpu")
        )
        assertEquals(setOf("local.qualcomm-cpu"), cpuOnly)

        val npuOnly = SttRoutePolicy.quickInstalledModelIds(
            abi = "arm64-v8a",
            sherpaRuntimeReady = false,
            installedBlocks = setOf("qualcomm-common", "qualcomm-npu")
        )
        assertEquals(setOf("local.qualcomm-npu"), npuOnly)

        val both = SttRoutePolicy.quickInstalledModelIds(
            abi = "arm64-v8a",
            sherpaRuntimeReady = false,
            installedBlocks = setOf("qualcomm-common", "qualcomm-cpu", "qualcomm-npu")
        )
        assertEquals(setOf("local.qualcomm-cpu", "local.qualcomm-npu"), both)

        val commonOnly = SttRoutePolicy.quickInstalledModelIds(
            abi = "arm64-v8a",
            sherpaRuntimeReady = false,
            installedBlocks = setOf("qualcomm-common")
        )
        assertTrue(commonOnly.isEmpty())

        // Sem o common, nenhuma variante conta.
        val noCommon = SttRoutePolicy.quickInstalledModelIds(
            abi = "arm64-v8a",
            sherpaRuntimeReady = false,
            installedBlocks = setOf("qualcomm-cpu", "qualcomm-npu")
        )
        assertTrue(noCommon.isEmpty())
    }

    @Test
    fun batchExecutableIds_preservesSelectionOutsideExecutableSet() {
        val selected = listOf("local.tagarela", "servidor", "grok")
        val available = setOf("local.tagarela", "servidor")
        assertEquals(
            listOf("local.tagarela", "servidor"),
            SttRoutePolicy.batchExecutableIds(selected, available)
        )
        assertEquals(
            "a seleção persistida nao pode ser removida pela derivacao executavel",
            listOf("local.tagarela", "servidor", "grok"),
            selected
        )
    }

    @Test
    fun noLocalDependsOnHealth() {
        assertFalse(SttRoutePolicy.localRequiresHealth("local.qualcomm"))
        assertFalse(SttRoutePolicy.localRequiresHealth("local.qualcomm-cpu"))
        assertFalse(SttRoutePolicy.localRequiresHealth("local.qualcomm-npu"))
        assertFalse(SttRoutePolicy.localRequiresHealth("local.n560"))
    }
}
