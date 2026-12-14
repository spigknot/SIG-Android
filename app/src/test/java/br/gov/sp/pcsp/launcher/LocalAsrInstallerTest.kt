package br.gov.sp.pcsp.launcher

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
class LocalAsrInstallerTest {

    private fun sha(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private class World(val root: File) {
        val downloads: File = File(root, "downloads").apply { mkdirs() }
        fun put(key: String, content: String) {
            val target = File(downloads, key)
            target.parentFile.mkdirs()
            target.writeText(content)
        }
    }

    private fun manifestFor(vararg entries: Pair<String, String>): LocalAsrManifest.Manifest {
        val files = entries.map { (key, content) ->
            LocalAsrManifest.FileEntry(key, key, "encoder", content.length.toLong(), sha(content), null, null)
        }
        val byKey = files.associateBy { it.key }
        fun pkg(id: String, vararg keys: String) = LocalAsrManifest.PackageEntry(
            id, "fake", keys.toList(), emptyList()
        )
        val packages = mutableListOf<LocalAsrManifest.PackageEntry>()
        if (entries.any { it.first.startsWith("qualcomm/common") }) {
            val common = entries.filter { it.first.startsWith("qualcomm/common") }.map { it.first }
            if (entries.any { it.first.startsWith("qualcomm/cpu") }) {
                packages += pkg("qualcomm-cpu", *(common + entries.filter { it.first.startsWith("qualcomm/cpu") }.map { it.first }).toTypedArray())
            }
            if (entries.any { it.first.startsWith("qualcomm/npu") }) {
                packages += pkg("qualcomm-npu", *(common + entries.filter { it.first.startsWith("qualcomm/npu") }.map { it.first }).toTypedArray())
            }
        }
        return LocalAsrManifest.Manifest(
            "sig-android-asr-local/v1", 1, "sig-android", "models/asr-local/v1/",
            "https://pub.example.invalid/models/asr-local/v1/",
            files, packages, null, emptyList()
        )
    }

    private fun sherpaManifest(): LocalAsrManifest.Manifest {
        fun entry(key: String, content: String, abi: String? = null) =
            LocalAsrManifest.FileEntry(key, key, "encoder", content.length.toLong(), sha(content), abi, null)
        val files = listOf(
            entry("tagarela/int8/encoder.int8.onnx", "tag-enc"),
            entry("tagarela/int8/decoder.int8.onnx", "tag-dec"),
            entry("tagarela/int8/joiner.int8.onnx", "tag-join"),
            entry("tagarela/int8/tokens.txt", "tag-tok"),
            entry("runtime/sherpa-onnx/2.0.4/arm64-v8a/libsherpa-onnx-jni.so", "rt-arm", "arm64-v8a"),
            entry("runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so", "rt-x86", "x86_64")
        )
        val packages = listOf(
            LocalAsrManifest.PackageEntry(
                "tagarela", "sherpa-offline",
                listOf(
                    "tagarela/int8/encoder.int8.onnx", "tagarela/int8/decoder.int8.onnx",
                    "tagarela/int8/joiner.int8.onnx", "tagarela/int8/tokens.txt"
                ),
                listOf("sherpa-runtime-arm64-v8a", "sherpa-runtime-x86_64")
            ),
            LocalAsrManifest.PackageEntry(
                "sherpa-runtime-arm64-v8a", "sherpa-jni",
                listOf("runtime/sherpa-onnx/2.0.4/arm64-v8a/libsherpa-onnx-jni.so"), emptyList()
            ),
            LocalAsrManifest.PackageEntry(
                "sherpa-runtime-x86_64", "sherpa-jni",
                listOf("runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so"), emptyList()
            )
        )
        return LocalAsrManifest.Manifest(
            "sig-android-asr-local/v1", 1, "sig-android", "models/asr-local/v1/",
            "https://pub.example.invalid/models/asr-local/v1/",
            files, packages, null, emptyList()
        )
    }

    private fun newRoot(): File = Files.createTempDirectory("asr-install-test").toFile()

    @Test
    fun detectAbi_mapsArchStrings() {
        assertEquals("arm64-v8a", LocalAsrInstaller.detectAbi("aarch64"))
        assertEquals("arm64-v8a", LocalAsrInstaller.detectAbi("arm64"))
        assertEquals("x86_64", LocalAsrInstaller.detectAbi("x86_64"))
        assertEquals("x86_64", LocalAsrInstaller.detectAbi("amd64"))
        assertEquals("arm64-v8a", LocalAsrInstaller.detectAbi(null))
    }

    @Test
    fun blockIdForKey_mapsManifestPrefixesForStagingPrecheck() {
        val installer = LocalAsrInstaller(newRoot(), LocalAsrRuntime(newRoot()))
        assertEquals("qualcomm-common", installer.blockIdForKey("qualcomm/common/decoder.onnx"))
        assertEquals("qualcomm-cpu", installer.blockIdForKey("qualcomm/cpu/encoder.onnx"))
        assertEquals(
            "qualcomm-npu",
            installer.blockIdForKey("qualcomm/npu/sm8850-htp-v81/encoder_ctx.onnx")
        )
        assertEquals("tagarela", installer.blockIdForKey("tagarela/int8/encoder.int8.onnx"))
        assertEquals(
            "parakeet-ptbr-30s",
            installer.blockIdForKey("parakeet-ptbr-30s/int8/nemo128.onnx")
        )
        assertEquals("nemotron-common", installer.blockIdForKey("nemotron/common/tokens.txt"))
        assertEquals("nemotron-560ms", installer.blockIdForKey("nemotron/560ms/encoder.int8.onnx"))
        assertEquals(
            "sherpa-runtime-arm64-v8a",
            installer.blockIdForKey("runtime/sherpa-onnx/2.0.4/arm64-v8a/libsherpa-onnx-jni.so")
        )
        assertNull(installer.blockIdForKey("desconhecido/arquivo.bin"))
    }

    @Test
    fun sherpaPackage_installsOnlyMatchingAbiRuntime() {
        val root = newRoot()
        val world = World(root)
        world.put("tagarela/int8/encoder.int8.onnx", "tag-enc")
        world.put("tagarela/int8/decoder.int8.onnx", "tag-dec")
        world.put("tagarela/int8/joiner.int8.onnx", "tag-join")
        world.put("tagarela/int8/tokens.txt", "tag-tok")
        world.put("runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so", "rt-x86")
        val manifest = sherpaManifest()
        val validatedOrder = mutableListOf<String>()
        val installer = LocalAsrInstaller(
            root, LocalAsrRuntime(root),
            validator = { blockId, _ ->
                synchronized(validatedOrder) { validatedOrder += blockId }
                true
            },
            abiOverride = "x86_64"
        )
        val result = installer.install(listOf("tagarela"), manifest)
        assertTrue(result.message, result.success)
        assertTrue(installer.packageInstalled("tagarela", manifest))
        assertTrue(File(root, "installed/sherpa-runtime-x86_64/libsherpa-onnx-jni.so").exists())
        assertFalse(File(root, "installed/sherpa-runtime-arm64-v8a").exists())
        // Runtime validado antes do modelo (pre-carregador disponivel na validacao Sherpa).
        assertEquals("sherpa-runtime-x86_64", validatedOrder.first())
        assertTrue(validatedOrder.indexOf("tagarela") > 0)
        // Na ABI errada o mesmo pacote NAO consta instalado.
        val armInstaller = LocalAsrInstaller(root, LocalAsrRuntime(root), abiOverride = "arm64-v8a")
        assertFalse(armInstaller.packageInstalled("tagarela", manifest))
    }

    private fun nemotronManifest(): LocalAsrManifest.Manifest {
        fun entry(key: String, content: String, abi: String? = null) =
            LocalAsrManifest.FileEntry(key, key, "encoder", content.length.toLong(), sha(content), abi, null)
        val files = listOf(
            entry("nemotron/common/decoder.int8.onnx", "nem-dec"),
            entry("nemotron/common/joiner.int8.onnx", "nem-join"),
            entry("nemotron/common/tokens.txt", "nem-tok"),
            entry("nemotron/560ms/encoder.int8.onnx", "nem-enc560"),
            entry("runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so", "rt-x86", "x86_64")
        )
        val packages = listOf(
            LocalAsrManifest.PackageEntry(
                "nemotron-560ms", "sherpa-streaming",
                listOf(
                    "nemotron/common/decoder.int8.onnx", "nemotron/common/joiner.int8.onnx",
                    "nemotron/common/tokens.txt", "nemotron/560ms/encoder.int8.onnx"
                ),
                listOf("sherpa-runtime-x86_64")
            ),
            LocalAsrManifest.PackageEntry(
                "sherpa-runtime-x86_64", "sherpa-jni",
                listOf("runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so"), emptyList()
            )
        )
        return LocalAsrManifest.Manifest(
            "sig-android-asr-local/v1", 1, "sig-android", "models/asr-local/v1/",
            "https://pub.example.invalid/models/asr-local/v1/",
            files, packages, null, emptyList()
        )
    }

    @Test
    fun preparedGraph_commonValidatedOnlyAfterEncoderStaging() {
        val root = newRoot()
        val world = World(root)
        world.put("nemotron/common/decoder.int8.onnx", "nem-dec")
        world.put("nemotron/common/joiner.int8.onnx", "nem-join")
        world.put("nemotron/common/tokens.txt", "nem-tok")
        world.put("nemotron/560ms/encoder.int8.onnx", "nem-enc560")
        world.put("runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so", "rt-x86")
        val manifest = nemotronManifest()
        // Smoke integral: cada bloco so e validado com o grafo completo em staging.
        val installer = LocalAsrInstaller(
            root, LocalAsrRuntime(root),
            validator = { blockId, stagingDir ->
                val stagingRoot = stagingDir.parentFile
                when (blockId) {
                    "nemotron-common" ->
                        File(stagingRoot, "nemotron-560ms/encoder.int8.onnx").isFile
                    "nemotron-560ms" ->
                        File(stagingRoot, "nemotron-common/decoder.int8.onnx").isFile
                    else -> true
                }
            },
            abiOverride = "x86_64"
        )
        val result = installer.install(listOf("nemotron-560ms"), manifest)
        assertTrue(result.message, result.success)
        assertTrue(installer.packageInstalled("nemotron-560ms", manifest))
    }

    @Test
    fun jniRuntimeMapped_refusesSwapWhileInUse() {
        val root = newRoot()
        val world = World(root)
        world.put("tagarela/int8/encoder.int8.onnx", "tag-enc")
        world.put("tagarela/int8/decoder.int8.onnx", "tag-dec")
        world.put("tagarela/int8/joiner.int8.onnx", "tag-join")
        world.put("tagarela/int8/tokens.txt", "tag-tok")
        world.put("runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so", "rt-x86")
        val manifest = sherpaManifest()
        val runtime = LocalAsrRuntime(root)
        runtime.markMapped("sherpa-runtime-x86_64")
        val installer = LocalAsrInstaller(root, runtime, abiOverride = "x86_64")
        val result = installer.install(listOf("tagarela"), manifest)
        assertFalse(result.success)
        assertTrue(result.message.contains("reinicie", ignoreCase = true))
        assertFalse(File(root, "installed/sherpa-runtime-x86_64").exists())
        assertFalse(File(root, "installed/tagarela").exists())
        assertEquals(
            LocalAsrPackageState.INVALID_REPAIR,
            installer.store.stateOf("tagarela")
        )
    }

    @Test
    fun packageValidator_replacesBlockValidatorOncePerPackage() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val blockCalls = AtomicInteger(0)
        val packageCalls = mutableListOf<Pair<String, Map<String, File>>>()
        val installer = LocalAsrInstaller(
            root, LocalAsrRuntime(root),
            validator = { _, _ -> blockCalls.incrementAndGet(); true },
            packageValidator = { packageId, files ->
                synchronized(packageCalls) { packageCalls += packageId to files }
                val blocks = LocalAsrEngines.validationBlocks(files)
                File(blocks.getValue("qualcomm-common"), "decoder.onnx").readText() == "decoder-v1" &&
                    File(blocks.getValue("qualcomm-cpu"), "encoder.onnx").readText() == "encoder-v1"
            }
        )
        val result = installer.install(listOf("qualcomm-cpu"), manifest)
        assertTrue(result.message, result.success)
        assertEquals(0, blockCalls.get())
        assertEquals(1, packageCalls.size)
        assertEquals("qualcomm-cpu", packageCalls[0].first)
        assertEquals(
            setOf("qualcomm/common/decoder.onnx", "qualcomm/cpu/encoder.onnx"),
            packageCalls[0].second.keys
        )
        assertTrue(
            packageCalls[0].second.values.all { it.absolutePath.contains("staging") }
        )
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifest))
    }

    @Test
    fun packageValidatorRejects_abortsWithoutPromotion() {
        val root = newRoot()
        val world = World(root)
        val v1 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        v1.forEach { world.put(it.first, it.second) }
        val manifestV1 = manifestFor(*v1)
        assertTrue(
            LocalAsrInstaller(root, LocalAsrRuntime(root))
                .install(listOf("qualcomm-cpu"), manifestV1).success
        )
        val v2 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v2",
            "qualcomm/cpu/encoder.onnx" to "encoder-v2"
        )
        v2.forEach { world.put(it.first, it.second) }
        val manifestV2 = manifestFor(*v2)
        val installer = LocalAsrInstaller(
            root, LocalAsrRuntime(root),
            packageValidator = { _, _ -> false }
        )
        val result = installer.install(listOf("qualcomm-cpu"), manifestV2)
        assertFalse(result.success)
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifestV1))
        assertEquals(
            "encoder-v1",
            File(File(root, "installed/qualcomm-cpu"), "encoder.onnx").readText()
        )
        assertEquals(
            LocalAsrPackageState.INVALID_REPAIR,
            installer.store.stateOf("qualcomm-cpu")
        )
    }

    @Test
    fun moverFailureOnPromotion_rollsBackToPreviousVersion() {
        val root = newRoot()
        val world = World(root)
        val v1 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        v1.forEach { world.put(it.first, it.second) }
        val manifestV1 = manifestFor(*v1)
        LocalAsrInstaller(root, LocalAsrRuntime(root)).install(listOf("qualcomm-cpu"), manifestV1)

        val v2 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v2",
            "qualcomm/cpu/encoder.onnx" to "encoder-v2"
        )
        v2.forEach { world.put(it.first, it.second) }
        val manifestV2 = manifestFor(*v2)
        val failOnce = AtomicBoolean(true)
        val mover: (File, File) -> Boolean = { src, dst ->
            if (dst.name == "qualcomm-cpu" && dst.parentFile?.name == "installed" &&
                failOnce.compareAndSet(true, false)
            ) {
                false
            } else {
                src.renameTo(dst)
            }
        }
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root), mover = mover)
        val result = installer.install(listOf("qualcomm-cpu"), manifestV2)
        assertFalse(result.success)
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifestV1))
        assertEquals(
            "encoder-v1",
            File(File(root, "installed/qualcomm-cpu"), "encoder.onnx").readText()
        )
        assertEquals(
            "decoder-v1",
            File(File(root, "installed/qualcomm-common"), "decoder.onnx").readText()
        )
    }

    @Test
    fun concurrentInstall_samePackage_validatesOncePerBlockBothSucceed() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val counts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val installer = LocalAsrInstaller(
            root, LocalAsrRuntime(root),
            validator = { blockId, _ ->
                counts.computeIfAbsent(blockId) { AtomicInteger(0) }.incrementAndGet()
                if (blockId == "qualcomm-common") {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                true
            }
        )
        val results = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val t1 = Thread { results += installer.install(listOf("qualcomm-cpu"), manifest).success }
        val t2 = Thread { results += installer.install(listOf("qualcomm-cpu"), manifest).success }
        t1.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        t2.start()
        Thread.sleep(250)
        release.countDown()
        t1.join(15_000)
        t2.join(15_000)
        assertEquals(2, results.size)
        assertTrue(results.all { it })
        assertEquals(1, counts["qualcomm-common"]?.get())
        assertEquals(1, counts["qualcomm-cpu"]?.get())
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifest))
    }

    @Test
    fun installFromDownloads_promotesAndMarksStore() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1",
            "qualcomm/cpu/encoder.data" to "encdata-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val runtime = LocalAsrRuntime(root)
        val installer = LocalAsrInstaller(root, runtime)
        val result = installer.install(listOf("qualcomm-cpu"), manifest)
        assertTrue(result.message, result.success)
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifest))
        assertEquals(
            LocalAsrPackageState.INSTALLED,
            installer.store.stateOf("qualcomm-cpu")
        )
        assertEquals(
            "decoder-v1",
            File(File(root, "installed/qualcomm-common"), "decoder.onnx").readText()
        )
    }

    @Test
    fun validatorFailure_keepsPreviousInstallation() {
        val root = newRoot()
        val world = World(root)
        val v1 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        v1.forEach { world.put(it.first, it.second) }
        val manifestV1 = manifestFor(*v1)
        LocalAsrInstaller(root, LocalAsrRuntime(root)).install(listOf("qualcomm-cpu"), manifestV1)

        val v2 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v2",
            "qualcomm/cpu/encoder.onnx" to "encoder-v2"
        )
        v2.forEach { world.put(it.first, it.second) }
        val manifestV2 = manifestFor(*v2)
        val failing = LocalAsrInstaller(root, LocalAsrRuntime(root), validator = { _, _ -> false })
        val result = failing.install(listOf("qualcomm-cpu"), manifestV2)
        assertFalse(result.success)
        // A instalacao anterior continua valida e intacta.
        assertTrue(failing.packageInstalled("qualcomm-cpu", manifestV1))
        assertEquals(
            "decoder-v1",
            File(File(root, "installed/qualcomm-common"), "decoder.onnx").readText()
        )
    }

    private fun downloadArtifact(root: File, key: String, suffix: String): File =
        File(root, "downloads/$key$suffix")

    private fun seedDownloadArtifacts(root: File, key: String) {
        downloadArtifact(root, key, ".meta.json").apply {
            parentFile.mkdirs()
            writeText("{}")
        }
        downloadArtifact(root, key, ".part").apply {
            parentFile.mkdirs()
            writeText("partial:$key")
        }
        downloadArtifact(root, key, ".part.meta.json").apply {
            parentFile.mkdirs()
            writeText("{}")
        }
    }

    private fun downloadArtifactBytes(root: File, key: String): Long =
        listOf("", ".meta.json", ".part", ".part.meta.json").sumOf { suffix ->
            downloadArtifact(root, key, suffix).let { file -> if (file.isFile) file.length() else 0L }
        }

    private fun assertDownloadArtifactsPresent(root: File, key: String) {
        listOf("", ".meta.json", ".part", ".part.meta.json").forEach { suffix ->
            assertTrue(
                "download esperado: ${downloadArtifact(root, key, suffix)}",
                downloadArtifact(root, key, suffix).isFile
            )
        }
    }

    private fun assertDownloadArtifactsAbsent(root: File, key: String) {
        listOf("", ".meta.json", ".part", ".part.meta.json").forEach { suffix ->
            assertFalse(
                "download nao deveria existir: ${downloadArtifact(root, key, suffix)}",
                downloadArtifact(root, key, suffix).exists()
            )
        }
    }

    private fun installedBytes(root: File, blockId: String): Long =
        File(root, "installed/$blockId").walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }

    @Test
    fun deletePackage_sharedBlockKeptUntilLastReference() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "common-content",
            "qualcomm/cpu/encoder.onnx" to "cpu-content",
            "qualcomm/npu/sm8850-htp-v81/encoder_ctx.onnx" to "npu-content"
        )
        entries.forEach { world.put(it.first, it.second) }
        entries.forEach { seedDownloadArtifacts(root, it.first) }
        val manifest = manifestFor(*entries)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        assertTrue(installer.install(listOf("qualcomm-cpu", "qualcomm-npu"), manifest).success)

        val cpuKey = "qualcomm/cpu/encoder.onnx"
        val cpuInstalledBytes = installedBytes(root, "qualcomm-cpu")
        val cpuDownloadBytes = downloadArtifactBytes(root, cpuKey)
        val first = installer.deletePackage("qualcomm-cpu", manifest, livePackageIds = setOf("qualcomm-npu"))
        assertTrue(first.bytesRemoved >= cpuInstalledBytes + cpuDownloadBytes)
        assertTrue(File(root, "installed/qualcomm-common/decoder.onnx").exists())
        assertFalse(File(root, "installed/qualcomm-cpu").exists())
        assertDownloadArtifactsPresent(root, "qualcomm/common/decoder.onnx")
        assertDownloadArtifactsAbsent(root, cpuKey)
        assertTrue(installer.packageInstalled("qualcomm-npu", manifest))

        val commonKey = "qualcomm/common/decoder.onnx"
        val npuKey = "qualcomm/npu/sm8850-htp-v81/encoder_ctx.onnx"
        val lastInstalledBytes =
            installedBytes(root, "qualcomm-common") + installedBytes(root, "qualcomm-npu")
        val lastDownloadBytes =
            downloadArtifactBytes(root, commonKey) + downloadArtifactBytes(root, npuKey)
        val second = installer.deletePackage("qualcomm-npu", manifest, livePackageIds = emptySet())
        assertTrue(second.bytesRemoved >= lastInstalledBytes + lastDownloadBytes)
        assertFalse(File(root, "installed/qualcomm-common").exists())
        assertDownloadArtifactsAbsent(root, commonKey)
        assertDownloadArtifactsAbsent(root, npuKey)
    }

    @Test
    fun mappedRuntime_defersGc() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "common",
            "qualcomm/cpu/encoder.onnx" to "cpu"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val runtime = LocalAsrRuntime(root)
        val installer = LocalAsrInstaller(root, runtime)
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        runtime.markMapped("qualcomm-cpu")
        val deletion = installer.deletePackage("qualcomm-cpu", manifest, livePackageIds = emptySet())
        assertTrue(deletion.deferredBlocks.contains("qualcomm-cpu"))
        assertTrue(File(root, "installed/qualcomm-cpu").exists())
        assertTrue(runtime.deferredBlocks().contains("qualcomm-cpu"))
    }

    @Test
    fun deletePackage_mappedBlockDefersInstalledButRemovesExclusiveDownloads() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "common",
            "qualcomm/cpu/encoder.onnx" to "cpu"
        )
        entries.forEach { world.put(it.first, it.second) }
        entries.forEach { seedDownloadArtifacts(root, it.first) }
        val manifest = manifestFor(*entries)
        val runtime = LocalAsrRuntime(root)
        val installer = LocalAsrInstaller(root, runtime)
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        runtime.markMapped("qualcomm-cpu")

        val downloadBytes = entries.sumOf { downloadArtifactBytes(root, it.first) }
        val deletion = installer.deletePackage("qualcomm-cpu", manifest, livePackageIds = emptySet())

        assertTrue(deletion.deferredBlocks.contains("qualcomm-cpu"))
        assertTrue(File(root, "installed/qualcomm-cpu").exists())
        assertTrue(deletion.bytesRemoved >= downloadBytes)
        entries.forEach { assertDownloadArtifactsAbsent(root, it.first) }
    }

    @Test
    fun deletePackage_downloadRemovalFailure_throwsAndDoesNotClearState() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "common",
            "qualcomm/cpu/encoder.onnx" to "cpu"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        // Um diretorio nao vazio no lugar do download final nao pode ser
        // removido com delete() de arquivo: a exclusao deve falhar, nao
        // alegar sucesso limpando o registro do pacote.
        val cpuDownload = File(root, "downloads/qualcomm/cpu/encoder.onnx")
        assertTrue(cpuDownload.delete())
        cpuDownload.mkdirs()
        File(cpuDownload, "child").writeText("x")

        assertThrows(IOException::class.java) {
            installer.deletePackage("qualcomm-cpu", manifest, livePackageIds = emptySet())
        }

        assertTrue(cpuDownload.exists())
        assertEquals(
            LocalAsrPackageState.DELETING,
            installer.store.stateOf("qualcomm-cpu")
        )
    }

    @Test
    fun store_roundtrip_states() {
        val root = newRoot()
        val store = LocalAsrInstallStore(File(root, "state"))
        assertEquals(LocalAsrPackageState.ABSENT, store.stateOf("tagarela"))
        store.save("tagarela", LocalAsrPackageState.DOWNLOADING, "50%")
        store.save("qualcomm-cpu", LocalAsrPackageState.INSTALLED)
        val reopened = LocalAsrInstallStore(File(root, "state"))
        assertEquals(LocalAsrPackageState.DOWNLOADING, reopened.stateOf("tagarela"))
        assertEquals(LocalAsrPackageState.INSTALLED, reopened.stateOf("qualcomm-cpu"))
        reopened.clear("tagarela")
        assertEquals(LocalAsrPackageState.ABSENT, reopened.stateOf("tagarela"))
    }

    @Test
    fun recovery_restoresBackupWhenInstalledMissing() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        // Simula queda entre renames: installed/<block> some e o backup fica.
        val backupCommon = File(root, "backup/qualcomm-common.tx-test")
        backupCommon.mkdirs()
        File(backupCommon, "decoder.onnx").writeText("decoder-v1")
        File(root, "installed/qualcomm-common").deleteRecursively()
        LocalAsrInstaller(root, LocalAsrRuntime(root)).recover()
        assertTrue(File(root, "installed/qualcomm-common/decoder.onnx").exists())
    }

    @Test
    fun rollbackRestoreFailure_leavesBackupForNextProcessRecover() {
        val root = newRoot()
        val world = World(root)
        val v1 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        v1.forEach { world.put(it.first, it.second) }
        val manifestV1 = manifestFor(*v1)
        LocalAsrInstaller(root, LocalAsrRuntime(root)).install(listOf("qualcomm-cpu"), manifestV1)

        val v2 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v2",
            "qualcomm/cpu/encoder.onnx" to "encoder-v2"
        )
        v2.forEach { world.put(it.first, it.second) }
        val manifestV2 = manifestFor(*v2)
        val failuresLeft = AtomicInteger(2)
        val mover: (File, File) -> Boolean = { src, dst ->
            if (dst.name == "qualcomm-cpu" && dst.parentFile?.name == "installed" &&
                failuresLeft.getAndDecrement() > 0
            ) {
                false
            } else {
                src.renameTo(dst)
            }
        }
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root), mover = mover)
        val result = installer.install(listOf("qualcomm-cpu"), manifestV2)
        assertFalse(result.success)
        assertTrue(result.message.contains("rollback"))
        assertFalse(File(root, "staging/qualcomm-cpu").exists())
        // Promocao e restauracao falharam: o backup da v1 continua em disco.
        val backups = File(root, "backup").listFiles()
            ?.filter { it.name.startsWith("qualcomm-cpu.") }
            .orEmpty()
        assertEquals(1, backups.size)
        // Novo processo (mover padrao): recover() restaura a v1 do backup.
        val recovered = LocalAsrInstaller(root, LocalAsrRuntime(root))
        recovered.recover(manifestV1)
        assertTrue(recovered.packageInstalled("qualcomm-cpu", manifestV1))
        assertEquals(
            "encoder-v1",
            File(File(root, "installed/qualcomm-cpu"), "encoder.onnx").readText()
        )
    }

    @Test
    fun recoverWithManifest_verifiesIntegrallyAndMarksInstalling() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        assertTrue(
            LocalAsrInstaller(root, LocalAsrRuntime(root))
                .install(listOf("qualcomm-cpu"), manifest).success
        )
        // Queda simulada: bloco instalado some, backup integro (com marcador) fica.
        val installedCommon = File(root, "installed/qualcomm-common")
        val backupCommon = File(root, "backup/qualcomm-common.tx-crash")
        installedCommon.copyRecursively(backupCommon, overwrite = true)
        installedCommon.deleteRecursively()

        val statesDuringMove = mutableListOf<LocalAsrPackageState>()
        val recoveringRef = java.util.concurrent.atomic.AtomicReference<LocalAsrInstaller?>()
        val mover: (File, File) -> Boolean = { src, dst ->
            recoveringRef.get()?.let { statesDuringMove += it.store.stateOf("qualcomm-cpu") }
            src.renameTo(dst)
        }
        val recovering = LocalAsrInstaller(root, LocalAsrRuntime(root), mover = mover)
        recoveringRef.set(recovering)
        recovering.recover(manifest)
        assertTrue(recovering.packageInstalled("qualcomm-cpu", manifest))
        assertEquals(
            LocalAsrPackageState.INSTALLED,
            recovering.store.stateOf("qualcomm-cpu")
        )
        assertTrue(
            "estado durante o restore deve ser INSTALLING: $statesDuringMove",
            statesDuringMove.contains(LocalAsrPackageState.INSTALLING)
        )
    }

    @Test
    fun recoverWithManifest_corruptBackupDiscardedNotRestored() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        assertTrue(
            LocalAsrInstaller(root, LocalAsrRuntime(root))
                .install(listOf("qualcomm-cpu"), manifest).success
        )
        // Backup presente mas CORROMPIDO e instalado ausente: recover nao
        // pode publicar bytes invalidos como se fossem a instalacao anterior.
        val backupCommon = File(root, "backup/qualcomm-common.tx-crash")
        backupCommon.mkdirs()
        File(backupCommon, "decoder.onnx").writeText("corrompido!")
        File(root, "installed/qualcomm-common").deleteRecursively()

        val recovering = LocalAsrInstaller(root, LocalAsrRuntime(root))
        recovering.recover(manifest)
        assertFalse(File(root, "installed/qualcomm-common/decoder.onnx").exists())
        assertFalse(recovering.packageInstalled("qualcomm-cpu", manifest))
        assertEquals(
            LocalAsrPackageState.INVALID_REPAIR,
            recovering.store.stateOf("qualcomm-cpu")
        )
    }

    @Test
    fun recoverWithoutBackup_installingWithPartialStaging_cleansStagingAndMarksInvalidRepair() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        installer.store.save(
            "qualcomm-cpu", LocalAsrPackageState.INSTALLING, "crash simulado"
        )
        File(root, "staging/qualcomm-common").apply {
            mkdirs()
            File(this, "decoder.onnx").writeText("decoder-v1")
        }
        File(root, "staging/qualcomm-cpu").apply {
            mkdirs()
            File(this, "encoder.onnx").writeText("encoder-v1")
        }
        assertTrue(File(root, "backup").listFiles().orEmpty().isEmpty())

        val recovered = LocalAsrInstaller(root, LocalAsrRuntime(root))
        recovered.recover(manifest)

        assertEquals(
            LocalAsrPackageState.INVALID_REPAIR,
            recovered.store.stateOf("qualcomm-cpu")
        )
        assertFalse(recovered.packageInstalled("qualcomm-cpu", manifest))
        assertFalse(File(root, "staging/qualcomm-common").exists())
        assertFalse(File(root, "staging/qualcomm-cpu").exists())
        entries.forEach { entry ->
            assertTrue(
                "download deve ser preservado para reparo: ${entry.first}",
                File(root, "downloads/${entry.first}").isFile
            )
        }
    }

    @Test
    fun recoverWithoutBackup_installingButValidlyInstalled_marksInstalledAndCleansStaging() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        // Queda apos a promocao e antes do estado terminal.
        installer.store.save(
            "qualcomm-cpu", LocalAsrPackageState.INSTALLING, "crash simulado"
        )
        File(root, "staging/qualcomm-common").apply {
            mkdirs()
            File(this, "stale.tmp").writeText("stale")
        }
        File(root, "staging/qualcomm-cpu").apply {
            mkdirs()
            File(this, "stale.tmp").writeText("stale")
        }

        val recovered = LocalAsrInstaller(root, LocalAsrRuntime(root))
        recovered.recover(manifest)

        assertEquals(
            LocalAsrPackageState.INSTALLED,
            recovered.store.stateOf("qualcomm-cpu")
        )
        assertTrue(recovered.packageInstalled("qualcomm-cpu", manifest))
        assertFalse(File(root, "staging/qualcomm-common").exists())
        assertFalse(File(root, "staging/qualcomm-cpu").exists())
    }

    @Test
    fun recoverWithoutBackup_installingWithMissingBlock_marksInvalidRepairAndKeepsValidBlock() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        File(root, "installed/qualcomm-cpu").deleteRecursively()
        installer.store.save(
            "qualcomm-cpu", LocalAsrPackageState.INSTALLING, "crash simulado"
        )
        File(root, "staging/qualcomm-cpu").apply {
            mkdirs()
            File(this, "encoder.onnx").writeText("encoder-v1")
        }

        val recovered = LocalAsrInstaller(root, LocalAsrRuntime(root))
        recovered.recover(manifest)

        assertEquals(
            LocalAsrPackageState.INVALID_REPAIR,
            recovered.store.stateOf("qualcomm-cpu")
        )
        assertFalse(recovered.packageInstalled("qualcomm-cpu", manifest))
        assertFalse(File(root, "staging/qualcomm-cpu").exists())
        assertTrue(File(root, "installed/qualcomm-common/decoder.onnx").isFile)
    }

    private fun markerBlockingMover(blocked: AtomicBoolean): (File, File) -> Boolean =
        { src, dst ->
            val moved = src.renameTo(dst)
            if (moved && blocked.get() &&
                src.parentFile?.name == "staging" &&
                dst.parentFile?.name == "installed" &&
                dst.name == "qualcomm-cpu"
            ) {
                // Apos a promocao, um diretorio no lugar do marcador forca a
                // escrita do marcador a falhar DEPOIS que o bloco entrou em
                // newlyInstalled: o caminho que A03 exige sob rollback.
                File(dst, ".asr-valid").mkdirs()
            }
            moved
        }

    @Test
    fun markerWriteFailureAfterPromotion_rollsBackToPreviousInstallation() {
        val root = newRoot()
        val world = World(root)
        val v1 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        v1.forEach { world.put(it.first, it.second) }
        val manifestV1 = manifestFor(*v1)
        assertTrue(
            LocalAsrInstaller(root, LocalAsrRuntime(root))
                .install(listOf("qualcomm-cpu"), manifestV1).success
        )

        val v2 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v2",
            "qualcomm/cpu/encoder.onnx" to "encoder-v2"
        )
        v2.forEach { world.put(it.first, it.second) }
        val manifestV2 = manifestFor(*v2)
        val blocked = AtomicBoolean(true)
        val installer = LocalAsrInstaller(
            root, LocalAsrRuntime(root), mover = markerBlockingMover(blocked)
        )

        val result = installer.install(listOf("qualcomm-cpu"), manifestV2)

        assertFalse(result.success)
        assertTrue(result.message.isNotBlank())
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifestV1))
        assertEquals(
            "decoder-v1",
            File(File(root, "installed/qualcomm-common"), "decoder.onnx").readText()
        )
        assertEquals(
            "encoder-v1",
            File(File(root, "installed/qualcomm-cpu"), "encoder.onnx").readText()
        )
        assertEquals(
            LocalAsrPackageState.INVALID_REPAIR,
            installer.store.stateOf("qualcomm-cpu")
        )
        listOf("qualcomm-common", "qualcomm-cpu").forEach { blockId ->
            val leftovers = File(root, "installed/$blockId").walkTopDown()
                .filter { it.isFile && it.name.contains(".tmp") }
                .toList()
            assertEquals("sobras de tmp em $blockId: $leftovers", 0, leftovers.size)
        }
    }

    @Test
    fun markerWriteFailureOnCleanInstall_leavesNoPartialInstallation() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val blocked = AtomicBoolean(true)
        val installer = LocalAsrInstaller(
            root, LocalAsrRuntime(root), mover = markerBlockingMover(blocked)
        )

        val result = installer.install(listOf("qualcomm-cpu"), manifest)

        assertFalse(result.success)
        assertTrue(result.message.isNotBlank())
        assertFalse(installer.packageInstalled("qualcomm-cpu", manifest))
        assertFalse(File(root, "installed/qualcomm-common").exists())
        assertFalse(File(root, "installed/qualcomm-cpu").exists())
        assertEquals(
            LocalAsrPackageState.INVALID_REPAIR,
            installer.store.stateOf("qualcomm-cpu")
        )
    }

    @Test
    fun markerAtomic_noTmpLeftoversAndValidJson() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        for (blockId in listOf("qualcomm-common", "qualcomm-cpu")) {
            val dir = File(root, "installed/$blockId")
            val leftovers = dir.walkTopDown()
                .filter { it.isFile && it.name.contains(".tmp") }
                .toList()
            assertEquals("sobras de tmp em $blockId: $leftovers", 0, leftovers.size)
            val marker = org.json.JSONObject(File(dir, ".asr-valid").readText())
            assertEquals(blockId, marker.optString("blockId"))
            assertTrue(marker.optJSONArray("files").length() > 0)
        }
    }

    @Test
    fun deleteThenReinstall_sameManifest_requiresRedownloadAndValidatesAgain() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        entries.forEach { seedDownloadArtifacts(root, it.first) }
        val manifest = manifestFor(*entries)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifest))

        installer.deletePackage("qualcomm-cpu", manifest, livePackageIds = emptySet())

        assertFalse(installer.packageInstalled("qualcomm-cpu", manifest))
        entries.forEach { assertDownloadArtifactsAbsent(root, it.first) }
        val withoutDownloads = installer.install(listOf("qualcomm-cpu"), manifest)
        assertFalse(withoutDownloads.success)
        assertEquals(
            LocalAsrPackageState.PARTIAL,
            installer.store.stateOf("qualcomm-cpu")
        )

        entries.forEach { world.put(it.first, it.second) }
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifest))
    }

    @Test
    fun corruptedInstalledBlock_detectedThenReinstallRepairs() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifest))
        // Corrompe um arquivo instalado (mesmo tamanho): a validade cai.
        File(File(root, "installed/qualcomm-cpu"), "encoder.onnx").writeText("encoder-X1")
        assertFalse(installer.packageInstalled("qualcomm-cpu", manifest))
        // Reinstalar a partir do download repara.
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifest).success)
        assertTrue(installer.packageInstalled("qualcomm-cpu", manifest))
    }

    @Test
    fun packageInstalledQuick_acceptsValidMarkerAndRejectsDrift() {
        val root = newRoot()
        val world = World(root)
        val entriesV1 = arrayOf(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v1"
        )
        entriesV1.forEach { world.put(it.first, it.second) }
        val manifestV1 = manifestFor(*entriesV1)
        val installer = LocalAsrInstaller(root, LocalAsrRuntime(root))
        assertTrue(installer.install(listOf("qualcomm-cpu"), manifestV1).success)
        assertTrue(installer.packageInstalledQuick("qualcomm-cpu", manifestV1))

        // Manifesto diferente (outro sha256) e rejeitado imediatamente.
        val manifestV2 = manifestFor(
            "qualcomm/common/decoder.onnx" to "decoder-v1",
            "qualcomm/cpu/encoder.onnx" to "encoder-v2"
        )
        assertFalse(installer.packageInstalledQuick("qualcomm-cpu", manifestV2))

        // Arquivo truncado/alterado em tamanho e rejeitado.
        File(File(root, "installed/qualcomm-cpu"), "encoder.onnx").writeText("curto")
        assertFalse(installer.packageInstalledQuick("qualcomm-cpu", manifestV1))
    }

    @Test
    fun deferredGc_rechecksMappedUnderLock() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "common-content",
            "qualcomm/cpu/encoder.onnx" to "cpu-content"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        assertTrue(
            LocalAsrInstaller(root, LocalAsrRuntime(root))
                .install(listOf("qualcomm-cpu"), manifest).success
        )
        // Conjunto espião: um load concorrente termina DURANTE a exclusão
        // (enquanto o bloco anterior é decidido, o cpu vira mapeado). A
        // decisão do cpu, refeita sob as travas, enxerga o mapeamento e adia.
        val backing = mutableSetOf<String>()
        val sneaky = object : MutableSet<String> by backing {
            override fun contains(element: String): Boolean {
                val was = backing.contains(element)
                if (!was) backing.add("qualcomm-cpu")
                return was
            }
        }
        val runtime = LocalAsrRuntime(root, sneaky)
        val installer = LocalAsrInstaller(root, runtime)
        val deletion = installer.deletePackage(
            "qualcomm-cpu", manifest, livePackageIds = emptySet()
        )
        assertTrue(
            "cpu mapeado na rechecagem deve adiar: ${deletion.deferredBlocks}",
            deletion.deferredBlocks.contains("qualcomm-cpu")
        )
        assertTrue(File(root, "installed/qualcomm-cpu").exists())
        assertFalse(File(root, "installed/qualcomm-common").exists())
        assertTrue(runtime.deferredBlocks().contains("qualcomm-cpu"))
    }

    @Test
    fun processDeferredGc_newProcessDeletesUnreferenced_keepsLiveAndMapped() {
        val root = newRoot()
        val world = World(root)
        val entries = arrayOf(
            "qualcomm/common/decoder.onnx" to "common-content",
            "qualcomm/cpu/encoder.onnx" to "cpu-content",
            "qualcomm/npu/sm8850-htp-v81/encoder_ctx.onnx" to "npu-content"
        )
        entries.forEach { world.put(it.first, it.second) }
        val manifest = manifestFor(*entries)
        val runtime1 = LocalAsrRuntime(root)
        val installer1 = LocalAsrInstaller(root, runtime1)
        assertTrue(installer1.install(listOf("qualcomm-cpu", "qualcomm-npu"), manifest).success)
        runtime1.markMapped("qualcomm-cpu")
        val deletion = installer1.deletePackage(
            "qualcomm-cpu", manifest, livePackageIds = setOf("qualcomm-npu")
        )
        assertTrue(deletion.deferredBlocks.contains("qualcomm-cpu"))
        assertTrue(File(root, "installed/qualcomm-cpu").exists())

        // Novo processo: nada mapeado. Coleta executa para o bloco sem referencia viva.
        val runtime2 = LocalAsrRuntime(root)
        val installer2 = LocalAsrInstaller(root, runtime2)
        val processed = installer2.processDeferredGc(
            manifest, livePackageIds = setOf("qualcomm-npu")
        )
        assertTrue(processed.deletedBlocks.contains("qualcomm-cpu"))
        assertFalse(File(root, "installed/qualcomm-cpu").exists())
        assertFalse(runtime2.deferredBlocks().contains("qualcomm-cpu"))
        assertTrue(File(root, "installed/qualcomm-common").exists())

        // Mapeado neste processo: mantem o bloco e o marcador.
        runtime2.markMapped("qualcomm-common")
        runtime2.deferGc("qualcomm-common")
        val kept = installer2.processDeferredGc(manifest, livePackageIds = emptySet())
        assertTrue(kept.stillDeferredBlocks.contains("qualcomm-common"))
        assertTrue(File(root, "installed/qualcomm-common").exists())
        assertTrue(runtime2.deferredBlocks().contains("qualcomm-common"))
    }
}

/** R02-02: resolucao Sherpa entre staging/installed e pre-carregador por caminho absoluto. */
class LocalAsrEnginesValidationTest {

    private fun newRoot(): File = Files.createTempDirectory("asr-engines-test").toFile()

    @Test
    fun preloadMissingOrFakeLib_returnsFalse() {
        val root = newRoot()
        assertFalse(LocalAsrEngines.preloadSherpaJni(File(root, "nao-existe.so")))
        val fake = File(root, "libsherpa-onnx-jni.so").apply { writeText("texto puro") }
        assertFalse(LocalAsrEngines.preloadSherpaJni(fake))
    }

    @Test
    fun ensureSherpaRuntime_withoutInstalledLib_returnsFalse() {
        val root = newRoot()
        val runtime = LocalAsrRuntime(root)
        assertFalse(LocalAsrEngines.ensureSherpaRuntime(runtime))
        assertFalse(runtime.isMapped("sherpa-runtime-arm64-v8a"))
        assertFalse(runtime.isMapped("sherpa-runtime-x86_64"))
    }

    @Test
    fun resolver_findsEncoderInSiblingStagingAndCommonInInstalled() {
        val root = newRoot()
        val runtime = LocalAsrRuntime(root)
        // Common apenas em staging; encoder apenas instalado no bloco irmao.
        val stagingCommon = File(root, "staging/nemotron-common").apply { mkdirs() }
        File(stagingCommon, "decoder.int8.onnx").writeText("dec")
        File(stagingCommon, "joiner.int8.onnx").writeText("join")
        File(stagingCommon, "tokens.txt").writeText("tok")
        val installedEncoderDir = File(root, "installed/nemotron-560ms").apply { mkdirs() }
        val installedEncoder = File(installedEncoderDir, "encoder.int8.onnx")
            .apply { writeText("enc560") }

        val resolvedCommon = LocalAsrEngines.resolveSherpaFilesForValidation(
            runtime, stagingCommon, "nemotron-common"
        )
        assertNotNull(resolvedCommon)
        assertEquals(installedEncoder.absolutePath, resolvedCommon!![0].absolutePath)
        assertTrue(resolvedCommon.all { it.isFile })

        // Encoder apenas em staging; common apenas instalado.
        val stagingEncoder = File(root, "staging/nemotron-320ms").apply { mkdirs() }
        File(stagingEncoder, "encoder.int8.onnx").writeText("enc320")
        val installedCommon = File(root, "installed/nemotron-common").apply { mkdirs() }
        File(installedCommon, "decoder.int8.onnx").writeText("dec")
        File(installedCommon, "joiner.int8.onnx").writeText("join")
        File(installedCommon, "tokens.txt").writeText("tok")
        val resolvedEncoder = LocalAsrEngines.resolveSherpaFilesForValidation(
            runtime, stagingEncoder, "nemotron-320ms"
        )
        assertNotNull(resolvedEncoder)
        assertEquals(
            File(stagingEncoder, "encoder.int8.onnx").absolutePath,
            resolvedEncoder!![0].absolutePath
        )
        assertTrue(resolvedEncoder.all { it.isFile })
    }

    @Test
    fun resolver_missingEverywhere_returnsNull() {
        val root = newRoot()
        val runtime = LocalAsrRuntime(root)
        val staging = File(root, "staging/nemotron-common").apply { mkdirs() }
        File(staging, "tokens.txt").writeText("tok")
        assertNull(
            LocalAsrEngines.resolveSherpaFilesForValidation(runtime, staging, "nemotron-common")
        )
    }
}
