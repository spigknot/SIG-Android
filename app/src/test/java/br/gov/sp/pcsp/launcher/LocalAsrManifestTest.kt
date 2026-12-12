package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vacina §9 B01: manifesto integro/adulterado, chaves hostis e aritmetica Long. */
class LocalAsrManifestTest {

    private fun sha(ch: Char): String = ch.toString().repeat(64)

    private fun manifestJson(
        key1: String = "qualcomm/common/decoder.onnx",
        abi: String? = null,
        duplicate: Boolean = false
    ): String {
        val abiField = abi?.let { ",\"abi\":\"$it\"" } ?: ""
        val second = if (duplicate) {
            ",{\"id\":\"$key1\",\"key\":\"$key1\",\"role\":\"encoder\",\"bytes\":10,\"sha256\":\"${sha('b')}\"}"
        } else {
            ",{\"id\":\"qualcomm/cpu/encoder.onnx\",\"key\":\"qualcomm/cpu/encoder.onnx\",\"role\":\"encoder\"," +
                "\"bytes\":2369732120,\"sha256\":\"${sha('a')}\"$abiField}"
        }
        return """
        {"schema":"sig-android-asr-local/v1","version":1,"bucket":"sig-android",
         "prefix":"models/asr-local/v1/","publicBase":"https://pub.example.invalid/models/asr-local/v1/",
         "files":[{"id":"$key1","key":"$key1","role":"decoder","bytes":36145,"sha256":"${sha('c')}"}$second],
         "packages":[{"id":"qualcomm-cpu","backend":"qualcomm-ort-cpu",
            "fileIds":["$key1","qualcomm/cpu/encoder.onnx"],"requires":[]}],
         "benchmark":{"id":"$key1","key":"$key1","bytes":36145,"sha256":"${sha('c')}"},
         "attributions":[]}
        """.trimIndent()
    }

    @Test
    fun validManifest_parsesWithLongBytes() {
        val parsed = LocalAsrManifest.parse(manifestJson(), expectedSha256 = null)
        assertEquals(2, parsed.files.size)
        assertEquals(2369732120L, parsed.files.first { it.key.contains("encoder.onnx") }.bytes)
        assertEquals("qualcomm-cpu", parsed.packages.single().id)
    }

    @Test
    fun abiAndSoc_preserved() {
        val withAbi = LocalAsrManifest.parse(
            manifestJson(abi = "arm64-v8a"), expectedSha256 = null
        )
        assertEquals(
            "arm64-v8a",
            withAbi.files.first { it.key.contains("encoder.onnx") }.abi
        )
    }

    @Test
    fun tamperedManifest_expectedShaMismatch_throws() {
        assertThrows(LocalAsrManifestException::class.java) {
            LocalAsrManifest.parse(manifestJson(), expectedSha256 = sha('f'))
        }
    }

    @Test
    fun hostileKeys_rejected() {
        for (bad in listOf("../x.onnx", "/abs.onnx", "a\\\\b.onnx", "a?b=1.onnx", "C:/x.onnx")) {
            assertThrows("key=$bad", IllegalArgumentException::class.java) {
                LocalAsrManifest.parse(manifestJson(key1 = bad), expectedSha256 = null)
            }
        }
    }

    @Test
    fun duplicateKey_rejected() {
        assertThrows(IllegalArgumentException::class.java) {
            LocalAsrManifest.parse(manifestJson(duplicate = true), expectedSha256 = null)
        }
    }
}
