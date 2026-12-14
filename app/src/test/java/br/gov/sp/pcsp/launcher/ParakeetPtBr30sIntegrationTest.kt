package br.gov.sp.pcsp.launcher

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Integracao do Parakeet PT-BR 30s: catalogo, settings, instalador e recomendacao. */
class ParakeetPtBr30sIntegrationTest {

    private fun sha(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun catalog_idTitlePurposeKindBackendAndOfflineOrder() {
        val id = LocalAsrCatalog.PARAKEET_PTBR_30S_ID
        assertEquals("local.parakeet-ptbr-30s", id)
        assertEquals("Local (Parakeet PT-BR 30s)", LocalAsrCatalog.PARAKEET_PTBR_30S_TITLE)
        assertEquals(LocalAsrCatalog.PARAKEET_PTBR_30S_TITLE, LocalAsrCatalog.titleFor(id))
        assertEquals(LocalAsrCatalog.Purpose.FILES, LocalAsrCatalog.purposeFor(id))
        assertEquals(LocalAsrCatalog.Kind.DEVICE_OFFLINE, LocalAsrCatalog.kindFor(id))
        assertEquals("parakeet-ptbr-30s", LocalAsrCatalog.backendFor(id))
        assertEquals(
            listOf(
                LocalAsrCatalog.QUALCOMM_CPU_ID,
                LocalAsrCatalog.QUALCOMM_NPU_ID,
                LocalAsrCatalog.TAGARELA_ID,
                id
            ),
            LocalAsrCatalog.OFFLINE_IDS
        )
        val descriptors = LocalAsrCatalog.offlineDescriptors(setOf(id))
        assertEquals(listOf(id), descriptors.map { it.id })
        assertEquals("parakeet-ptbr-30s", descriptors.single().backend)
        assertTrue(descriptors.single().ready)
    }

    @Test
    fun settings_threadsDefaultAndOverride() {
        val id = LocalAsrCatalog.PARAKEET_PTBR_30S_ID
        assertEquals(7, LocalAsrSettings.effectiveThreads(id, "", 0, 8))
        assertEquals(3, LocalAsrSettings.effectiveThreads(id, "", 0, 4))
        assertEquals(5, LocalAsrSettings.effectiveThreads(id, "", 5, 8))
        assertEquals(7, LocalAsrSettings.effectiveThreads(id, "", 99, 8))
        assertEquals(
            "stt.parakeet-ptbr-30s.threads",
            LocalAsrSettings.KEY_PARAKEET_PTBR_30S_THREADS
        )
    }

    @Test
    fun host_packageForRoute() {
        assertEquals(
            "parakeet-ptbr-30s",
            LocalAsrHost.packageForRoute(LocalAsrCatalog.PARAKEET_PTBR_30S_ID)
        )
        assertEquals(
            listOf("parakeet-ptbr-30s"),
            LocalAsrHost.packagesForModel(LocalAsrCatalog.PARAKEET_PTBR_30S_ID)
        )
    }

    @Test
    fun installer_mapsBlockAndInstallsPackage() {
        val root = Files.createTempDirectory("asr-ptbr-install").toFile()
        val runtime = LocalAsrRuntime(root)
        val installer = LocalAsrInstaller(root, runtime)
        assertEquals(
            "parakeet-ptbr-30s",
            installer.blockIdForKey("parakeet-ptbr-30s/int8/encoder-model.int8.onnx")
        )
        assertEquals(
            "parakeet-ptbr-30s",
            installer.blockIdForKey("parakeet-ptbr-30s/int8/vocab.txt")
        )
        val keys = listOf(
            "parakeet-ptbr-30s/int8/encoder-model.int8.onnx",
            "parakeet-ptbr-30s/int8/decoder_joint-model.int8.onnx",
            "parakeet-ptbr-30s/int8/nemo128.onnx",
            "parakeet-ptbr-30s/int8/vocab.txt",
            "parakeet-ptbr-30s/int8/config.json"
        )
        val files = keys.map { key ->
            val content = "conteudo-$key"
            LocalAsrManifest.FileEntry(
                key, key, "encoder", content.length.toLong(), sha(content), null, null
            )
        }
        val manifest = LocalAsrManifest.Manifest(
            "sig-android-asr-local/v1", 1, "sig-android", "models/asr-local/v1/",
            "https://pub.example.invalid/models/asr-local/v1/",
            files,
            listOf(
                LocalAsrManifest.PackageEntry(
                    "parakeet-ptbr-30s", "ort-tdt-cpu", keys, emptyList()
                )
            ),
            null,
            emptyList()
        )
        keys.forEach { key ->
            val target = File(root, "downloads/$key")
            target.parentFile.mkdirs()
            target.writeText("conteudo-$key")
        }
        val result = installer.install(listOf("parakeet-ptbr-30s"), manifest)
        assertTrue(result.message, result.success)
        assertTrue(installer.packageInstalled("parakeet-ptbr-30s", manifest))
        assertTrue(
            File(root, "installed/parakeet-ptbr-30s/encoder-model.int8.onnx").isFile
        )
        assertTrue(File(root, "installed/parakeet-ptbr-30s/nemo128.onnx").isFile)
    }

    @Test
    fun recommendation_estimateAndCompareIncludeModel() {
        val id = LocalAsrCatalog.PARAKEET_PTBR_30S_ID
        val only = LocalAsrRecommendation.Candidate(id, id, "parakeet-ptbr-30s", 100)
        val estimate = LocalAsrRecommendation.estimateOffline(
            listOf(only), freeBytes = 10_000, marginBytes = 100
        )
        assertEquals(id, estimate.candidate?.routeId)

        val points = listOf(
            LocalAsrRecommendation.OfflinePoint(
                id, id, "parakeet-ptbr-30s", threads = 4,
                computeSeconds = 1.0, audioSeconds = 10.0
            ),
            LocalAsrRecommendation.OfflinePoint(
                LocalAsrCatalog.TAGARELA_ID, LocalAsrCatalog.TAGARELA_ID, "cpu",
                threads = 4, computeSeconds = 2.0, audioSeconds = 10.0
            )
        )
        assertEquals(id, LocalAsrRecommendation.compareOffline(points)?.routeId)
    }

    @Test
    fun benchmark_routeRunsAndStoreRoundTrips() {
        val id = LocalAsrCatalog.PARAKEET_PTBR_30S_ID
        val clock = AtomicLong(0)
        val factory = object : LocalAsrBenchmark.Factory {
            override fun offline(
                routeId: String,
                modelId: String,
                backend: String,
                threads: Int
            ): OfflineEngine = object : OfflineEngine {
                override fun transcribe(
                    source: File,
                    cancel: () -> Boolean,
                    progress: (Int) -> Unit
                ): TranscriptionOutcome {
                    clock.addAndGet(1_000_000_000L)
                    return TranscriptionOutcome.success("texto")
                }

                override fun close() = Unit
            }

            override fun streaming(
                routeId: String,
                modelId: String,
                threads: Int
            ): LocalAsrBenchmark.StreamingHandle =
                throw UnsupportedOperationException("offline apenas")
        }
        val wav = File(Files.createTempDirectory("asr-ptbr-bench").toFile(), "bench.wav")
        LocalAsrPcm.writeWav16Mono(wav, ShortArray(32000) { 100 })
        val benchmark = LocalAsrBenchmark(factory, { clock.get() }, wav, cores = 2)
        val run = benchmark.runOffline(
            listOf(LocalAsrBenchmark.Route(id, id, "parakeet-ptbr-30s")),
            cancel = { false }
        )
        assertEquals(false, run.cancelled)
        assertTrue(run.points.isNotEmpty())
        assertTrue(run.points.all { it.modelId == id && it.valid })
        assertEquals(id, run.winner?.routeId)
        assertTrue(run.loadSecondsByRoute.containsKey(id))

        val store = LocalAsrBenchmarkStore(
            Files.createTempDirectory("asr-ptbr-store").toFile()
        )
        store.saveOffline(run, nowMs = 42L)
        val loaded = requireNotNull(store.loadOffline())
        assertEquals(42L, loaded.savedAtMs)
        assertEquals(id, loaded.winner?.modelId)
        assertEquals(setOf(id), loaded.pointsByModel().keys)
        assertEquals(run.points.size, loaded.points.size)
    }
}