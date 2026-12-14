package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

/** Exercita o mapeamento usado pelo assistente, sem rede. */
class LocalAsrPackageMappingTest {
    @Test fun mapsRoutesToManifestPackages() {
        val expected = mapOf(
            LocalAsrCatalog.N320_ID to "nemotron-320ms",
            LocalAsrCatalog.N560_ID to "nemotron-560ms",
            LocalAsrCatalog.N1120_ID to "nemotron-1120ms",
            LocalAsrCatalog.TAGARELA_ID to "tagarela",
            LocalAsrCatalog.PARAKEET_PTBR_30S_ID to "parakeet-ptbr-30s",
            "local.qualcomm+cpu" to "qualcomm-cpu",
            "local.qualcomm+npu" to "qualcomm-npu"
        )
        expected.forEach { (route, pkg) -> assertEquals(route, pkg, LocalAsrHost.packageForRoute(route)) }
    }
}
