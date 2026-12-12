package br.gov.sp.pcsp.launcher

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Vacina §9 B02: retomada HTTP com servidor loopback de teste. */
class LocalAsrDownloaderTest {

    private val content: ByteArray = "0123456789".repeat(100).toByteArray() // 1000 bytes
    private val sha: String = sha256Hex(content)
    private lateinit var server: MockWebServer
    private lateinit var dir: File

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dir = Files.createTempDirectory("asr-dl-test").toFile()
    }

    @After
    fun tearDown() {
        server.shutdown()
        dir.deleteRecursively()
    }

    private fun entry() = LocalAsrManifest.FileEntry(
        id = "test/file.bin", key = "test/file.bin", role = "encoder",
        bytes = content.size.toLong(), sha256 = sha, abi = null, soc = null
    )

    private fun downloader() = LocalAsrDownloader(
        client = OkHttpClient(),
        publicBase = server.url("/models/asr-local/v1/").toString(),
        sleeper = { },
        maxRetries = 2
    )

    private fun dest() = File(dir, "file.bin.part")

    private fun writeMeta(file: File, etag: String?) {
        val meta = JSONObject()
            .put("url", server.url("/models/asr-local/v1/test/file.bin").toString())
            .put("sha256", sha)
            .put("bytes", content.size.toLong())
        if (etag != null) meta.put("etag", etag)
        File(file.path + ".meta.json").writeText(meta.toString())
    }

    @Test
    fun freshDownload_completes() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(content)))
        val dest = dest()
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.COMPLETE, outcome.status)
        assertEquals(sha, sha256File(dest))
        assertEquals(1, server.requestCount)
        assertEquals(null, server.takeRequest().getHeader("Range"))
    }

    @Test
    fun cutThenResume_rangeOffsetExact() {
        val partial = content.copyOf(400)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Length", "1000")
                .setBody(partial.decodeToString())
        )
        server.enqueue(
            MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 400-999/1000")
                .setBody(content.copyOfRange(400, 1000).decodeToString())
        )
        val dest = dest()
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.COMPLETE, outcome.status)
        assertEquals(sha, sha256File(dest))
        server.takeRequest()
        val second = server.takeRequest()
        assertEquals("bytes=400-", second.getHeader("Range"))
    }

    @Test
    fun wrong206Range_rejectedFileUntouched() {
        val dest = dest()
        dest.writeBytes(content.copyOf(400))
        server.enqueue(
            MockResponse().setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-999/1000")
                .setBody(content.decodeToString())
        )
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.FAILED, outcome.status)
        assertEquals(400L, dest.length())
    }

    @Test
    fun resume200_restartsTruncated() {
        val dest = dest()
        dest.writeBytes(ByteArray(400) { 'X'.code.toByte() })
        server.enqueue(MockResponse().setResponseCode(200).setBody(content.decodeToString()))
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.COMPLETE, outcome.status)
        assertEquals(sha, sha256File(dest))
    }

    @Test
    fun range416_intactPromotesWithoutBody() {
        val dest = dest()
        dest.writeBytes(content)
        server.enqueue(MockResponse().setResponseCode(416))
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.COMPLETE, outcome.status)
        assertEquals(1, server.requestCount)
        assertEquals("bytes=1000-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun range416_invalid_restartsOnce() {
        val dest = dest()
        dest.writeBytes(ByteArray(1000) { 'Y'.code.toByte() })
        server.enqueue(MockResponse().setResponseCode(416))
        server.enqueue(MockResponse().setResponseCode(200).setBody(content.decodeToString()))
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.COMPLETE, outcome.status)
        assertEquals(sha, sha256File(dest))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun etagChanged_server200Restarts() {
        val dest = dest()
        dest.writeBytes(content.copyOf(400))
        writeMeta(dest, etag = "\"v1\"")
        server.enqueue(MockResponse().setResponseCode(200).setBody(content.decodeToString()))
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.COMPLETE, outcome.status)
        assertEquals(sha, sha256File(dest))
        assertEquals("\"v1\"", server.takeRequest().getHeader("If-Range"))
    }

    @Test
    fun badSha_failsNeverCompletes() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(ByteArray(1000) { 'Z'.code.toByte() }.decodeToString())
        )
        val dest = dest()
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.FAILED, outcome.status)
        assertTrue(outcome.message.contains("SHA", ignoreCase = true))
    }

    @Test
    fun excess_failsAndTruncatesBack() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(Buffer().write(content + byteArrayOf(1, 2, 3)))
        )
        val dest = dest()
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.FAILED, outcome.status)
        assertTrue(dest.length() <= content.size)
    }

    @Test
    fun cancel_preservesPartialProgress() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(content.decodeToString())
                .throttleBody(100, 300, TimeUnit.MILLISECONDS)
        )
        val cancelled = AtomicBoolean(false)
        val dest = dest()
        val outcome = downloader().download(
            entry(), dest,
            cancel = { cancelled.get() },
            onProgress = { _, _ -> cancelled.set(true) }
        )
        assertEquals(LocalAsrDownloader.Status.CANCELLED, outcome.status)
        assertTrue(dest.length() in 1 until content.size.toLong())
    }

    @Test
    fun verifiedMeta_skipsNetworkEntirely() {
        val dest = dest()
        dest.writeBytes(content)
        writeMeta(dest, etag = "\"v1\"")
        val outcome = downloader().download(entry(), dest, cancel = { false }, onProgress = { _, _ -> })
        assertEquals(LocalAsrDownloader.Status.ALREADY_COMPLETE, outcome.status)
        assertEquals(0, server.requestCount)
    }
}
