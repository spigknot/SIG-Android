package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 B01: plano de download sem dupla contagem e decisoes de retomada. */
class LocalAsrDownloadPolicyTest {

    private fun file(key: String, bytes: Long, sha: String = "a".repeat(64)) =
        LocalAsrManifest.FileEntry(key, key, "encoder", bytes, sha, null, null)

    private fun manifest(): LocalAsrManifest.Manifest {
        val common = file("qualcomm/common/decoder.onnx", 48_870_400L)
        val cpu = file("qualcomm/cpu/encoder.data", 2_369_732_120L)
        val npu = file("qualcomm/npu/sm8850-htp-v81/encoder_ctx_qnn.bin", 1_207_386_112L)
        val rtArm = LocalAsrManifest.FileEntry(
            "runtime/sherpa-onnx/2.0.4/arm64-v8a/libsherpa-onnx-jni.so",
            "runtime/sherpa-onnx/2.0.4/arm64-v8a/libsherpa-onnx-jni.so",
            "runtime-jni", 26_528_000L, "b".repeat(64), "arm64-v8a", null
        )
        val rtX86 = rtArm.copy(
            id = "runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so",
            key = "runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so",
            bytes = 29_830_352L, abi = "x86_64"
        )
        val tag = file("tagarela/int8/encoder.int8.onnx", 652_282_302L)
        return LocalAsrManifest.Manifest(
            schema = "sig-android-asr-local/v1",
            version = 1,
            bucket = "sig-android",
            prefix = "models/asr-local/v1/",
            publicBase = "https://pub.example.invalid/models/asr-local/v1/",
            files = listOf(common, cpu, npu, rtArm, rtX86, tag),
            packages = listOf(
                LocalAsrManifest.PackageEntry(
                    "qualcomm-cpu", "qualcomm-ort-cpu",
                    listOf(common.key, cpu.key), emptyList()
                ),
                LocalAsrManifest.PackageEntry(
                    "qualcomm-npu", "qualcomm-ort-npu",
                    listOf(common.key, npu.key), listOf("qairt-htp-v81")
                ),
                LocalAsrManifest.PackageEntry(
                    "tagarela", "sherpa-offline", listOf(tag.key),
                    listOf("sherpa-runtime-arm64-v8a", "sherpa-runtime-x86_64")
                ),
                LocalAsrManifest.PackageEntry(
                    "sherpa-runtime-arm64-v8a", "sherpa-jni", listOf(rtArm.key), emptyList()
                ),
                LocalAsrManifest.PackageEntry(
                    "sherpa-runtime-x86_64", "sherpa-jni", listOf(rtX86.key), emptyList()
                )
            ),
            benchmark = null,
            attributions = emptyList()
        )
    }

    @Test
    fun sharedCommon_countedOnce_acrossCpuAndNpu() {
        val plan = LocalAsrDownloadPolicy.plan(
            manifest(), listOf("qualcomm-cpu", "qualcomm-npu"), abi = "arm64-v8a",
            existing = emptyMap()
        )
        // common(48.870.400) + cpu(2.369.732.120) + npu(1.207.386.112)
        assertEquals(48_870_400L + 2_369_732_120L + 1_207_386_112L, plan.totalBytes)
        assertEquals(plan.totalBytes, plan.remainingBytes)
        assertEquals(3, plan.filesToDownload.size)
    }

    @Test
    fun validExisting_skipped_partialCountsRemainingBytes() {
        val plan = LocalAsrDownloadPolicy.plan(
            manifest(), listOf("qualcomm-cpu"), abi = "arm64-v8a",
            existing = mapOf(
                "qualcomm/common/decoder.onnx" to
                    LocalAsrDownloadPolicy.Existing(48_870_400L, valid = true),
                "qualcomm/cpu/encoder.data" to
                    LocalAsrDownloadPolicy.Existing(1_000_000L, valid = false)
            )
        )
        assertEquals(listOf("qualcomm/cpu/encoder.data"), plan.filesToDownload.map { it.key })
        assertEquals(2_369_732_120L - 1_000_000L, plan.remainingBytes)
    }

    @Test fun cleanNpuCanDownloadButCannotRun() {
        val clean = LocalAsrHardwarePolicy.Input("arm64-v8a", 31, "SM8850", false, false, false, false)
        assertTrue(LocalAsrHardwarePolicy.npuDownload(clean).eligible)
        assertFalse(LocalAsrHardwarePolicy.npuDownload(clean.copy(abi = "x86_64")).eligible)
        assertFalse(LocalAsrHardwarePolicy.npuInstall(clean).eligible)
        assertTrue(LocalAsrHardwarePolicy.npuInstall(clean.copy(qairtRuntimePresent = true, htpStubPresent = true)).eligible)
        assertFalse(LocalAsrHardwarePolicy.npuEligibility(clean).eligible)
    }

    @Test fun stagingReservesOnlyMissingBlocksPlusMargin() {
        val plan = LocalAsrDownloadPolicy.plan(manifest(), listOf("qualcomm-cpu"), "arm64-v8a", emptyMap())
        assertEquals(plan.totalBytes * 2 + plan.totalBytes / 10, plan.requiredBytes())
        assertEquals(plan.totalBytes + 2_369_732_120L + plan.totalBytes / 10,
            plan.requiredBytes { it.key.contains("/common/") })
    }

    @Test fun invalidCompleteFileNeverDiscountsReplacement() {
        val m = manifest()
        val plan = LocalAsrDownloadPolicy.plan(m, listOf("qualcomm-cpu"), "arm64-v8a",
            m.files.associate { it.id to LocalAsrDownloadPolicy.Existing(it.bytes, false) })
        assertEquals(plan.totalBytes, plan.remainingBytes)
    }

    @Test fun spaceOverflowNeverAllowsInstall() {
        assertFalse(LocalAsrDownloadPolicy.spaceOk(100L, Long.MAX_VALUE, 1L))
    }

    @Test
    fun runtimeSelection_followsAbi() {
        val arm = LocalAsrDownloadPolicy.plan(
            manifest(), listOf("tagarela"), abi = "arm64-v8a", existing = emptyMap()
        )
        assertTrue(arm.filesToDownload.any { it.key.contains("arm64-v8a") })
        assertFalse(arm.filesToDownload.any { it.key.contains("x86_64") })
        val x86 = LocalAsrDownloadPolicy.plan(
            manifest(), listOf("tagarela"), abi = "x86_64", existing = emptyMap()
        )
        assertTrue(x86.filesToDownload.any { it.key.contains("x86_64") })
    }

    @Test
    fun resumeDecisions_matrix() {
        val total = 1_000L
        // 200 em retomada: trunca e recomeca.
        assertEquals(
            LocalAsrDownloadPolicy.ResumeDecision.RESTART_TRUNCATE,
            LocalAsrDownloadPolicy.decideResume(200, null, null, null, 400L, total)
        )
        // 206 coerente: anexa.
        assertEquals(
            LocalAsrDownloadPolicy.ResumeDecision.APPEND,
            LocalAsrDownloadPolicy.decideResume(206, 400L, 999L, 1000L, 400L, total)
        )
        // 206 de outro intervalo: rejeita.
        assertEquals(
            LocalAsrDownloadPolicy.ResumeDecision.REJECT,
            LocalAsrDownloadPolicy.decideResume(206, 0L, 999L, 1000L, 400L, total)
        )
        // 416 com arquivo integro em tamanho: promove (SHA confere no chamador).
        assertEquals(
            LocalAsrDownloadPolicy.ResumeDecision.COMPLETE,
            LocalAsrDownloadPolicy.decideResume(416, null, null, null, 1000L, total)
        )
        // 416 sem integridade: reinicia uma vez.
        assertEquals(
            LocalAsrDownloadPolicy.ResumeDecision.RESTART_TRUNCATE,
            LocalAsrDownloadPolicy.decideResume(416, null, null, null, 400L, total)
        )
    }

    @Test
    fun redirectAllowed_onlyHttpsHostAndPrefix() {
        val host = "pub.example.invalid"
        val prefix = "/models/asr-local/v1/"
        assertTrue(
            LocalAsrDownloadPolicy.redirectAllowed(
                "https://pub.example.invalid/models/asr-local/v1/a.bin", host, prefix
            )
        )
        assertFalse(
            LocalAsrDownloadPolicy.redirectAllowed(
                "http://pub.example.invalid/models/asr-local/v1/a.bin", host, prefix
            )
        )
        assertFalse(
            LocalAsrDownloadPolicy.redirectAllowed(
                "https://outro.example.invalid/models/asr-local/v1/a.bin", host, prefix
            )
        )
        assertFalse(
            LocalAsrDownloadPolicy.redirectAllowed(
                "https://pub.example.invalid/models/outro/a.bin", host, prefix
            )
        )
    }

    @Test
    fun spaceCheck_usesLongAndMargin() {
        assertTrue(LocalAsrDownloadPolicy.spaceOk(10_000L, 6_000L, 3_000L))
        assertFalse(LocalAsrDownloadPolicy.spaceOk(10_000L, 6_000L, 5_000L))
    }
}
