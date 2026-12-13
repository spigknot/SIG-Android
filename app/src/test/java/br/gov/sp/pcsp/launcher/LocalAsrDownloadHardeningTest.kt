package br.gov.sp.pcsp.launcher

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** R02-05: serializacao por destino, cancelamento real, meta/hash e rename. */
class LocalAsrDownloadHardeningTest {

    private val content: ByteArray = "0123456789".repeat(100).toByteArray()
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
        dir = Files.createTempDirectory("asr-dl-hardening").toFile()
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

    @Test
    fun concurrentSameDestination_serializedSingleNetworkDownload() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(okio.Buffer().write(content))
                .throttleBody(100, 100, TimeUnit.MILLISECONDS)
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(content)))
        val dest = File(dir, "file.bin.part")
        var first: LocalAsrDownloader.Outcome? = null
        var second: LocalAsrDownloader.Outcome? = null
        val t1 = Thread { first = downloader().download(entry(), dest, { false }) { _, _ -> } }
        t1.start()
        Thread.sleep(150)
        val t2 = Thread { second = downloader().download(entry(), dest, { false }) { _, _ -> } }
        t2.start()
        t1.join(15_000)
        t2.join(15_000)
        assertEquals(LocalAsrDownloader.Status.COMPLETE, first?.status)
        assertTrue(
            second?.status == LocalAsrDownloader.Status.ALREADY_COMPLETE ||
                second?.status == LocalAsrDownloader.Status.COMPLETE
        )
        assertEquals(sha, sha256File(dest))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun concurrentDifferentDestinations_downloadInParallel() {
        // Dois destinos distintos (dois pacotes) baixam ao mesmo tempo: o
        // primeiro onProgress de cada um só libera quando o outro começou.
        // Serializados, o latch estouraria o timeout e o teste falharia.
        repeat(2) {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(okio.Buffer().write(content))
                    .throttleBody(100, 100, TimeUnit.MILLISECONDS)
            )
        }
        val bothStarted = java.util.concurrent.CountDownLatch(2)
        val overlapped = java.util.concurrent.atomic.AtomicBoolean(true)
        fun progress(): (Long, Long) -> Unit {
            val first = java.util.concurrent.atomic.AtomicBoolean(true)
            return { _, _ ->
                if (first.compareAndSet(true, false)) {
                    bothStarted.countDown()
                    if (!bothStarted.await(10, TimeUnit.SECONDS)) overlapped.set(false)
                }
            }
        }
        fun entryFor(name: String) = LocalAsrManifest.FileEntry(
            id = "test/$name", key = "test/$name", role = "encoder",
            bytes = content.size.toLong(), sha256 = sha, abi = null, soc = null
        )
        var outA: LocalAsrDownloader.Outcome? = null
        var outB: LocalAsrDownloader.Outcome? = null
        val destA = File(dir, "a.bin.part")
        val destB = File(dir, "b.bin.part")
        val tA = Thread { outA = downloader().download(entryFor("a.bin"), destA, { false }, progress()) }
        val tB = Thread { outB = downloader().download(entryFor("b.bin"), destB, { false }, progress()) }
        tA.start(); tB.start()
        tA.join(30_000); tB.join(30_000)
        assertEquals(LocalAsrDownloader.Status.COMPLETE, outA?.status)
        assertEquals(LocalAsrDownloader.Status.COMPLETE, outB?.status)
        assertTrue("destinos distintos nao baixaram em paralelo", overlapped.get())
        assertEquals(sha, sha256File(destA))
        assertEquals(sha, sha256File(destB))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun blockedRead_cancelReturnsPromptly() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(okio.Buffer().write(content))
                .throttleBody(100, 2_000, TimeUnit.MILLISECONDS)
        )
        val cancelled = AtomicBoolean(false)
        val dest = File(dir, "file.bin.part")
        val canceller = Thread {
            Thread.sleep(300)
            cancelled.set(true)
        }
        val startedAt = System.nanoTime()
        canceller.start()
        val outcome = downloader().download(entry(), dest, { cancelled.get() }) { _, _ -> }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertEquals(LocalAsrDownloader.Status.CANCELLED, outcome.status)
        assertTrue("cancelamento demorou ${elapsedMs}ms", elapsedMs < 1_500)
        assertTrue(dest.length() <= content.size)
    }

    @Test
    fun metaOnComplete_validJsonNoTmpLeftovers() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(content)))
        val dest = File(dir, "file.bin.part")
        val outcome = downloader().download(entry(), dest, { false }) { _, _ -> }
        assertEquals(LocalAsrDownloader.Status.COMPLETE, outcome.status)
        val meta = File(dest.path + ".meta.json")
        assertTrue(meta.isFile)
        val json = JSONObject(meta.readText())
        assertEquals(sha, json.optString("sha256"))
        val leftovers = dir.listFiles()?.filter { it.name.contains(".tmp") } ?: emptyList()
        assertTrue("temporarios residuais: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun promote_replacesExistingTarget() {
        val part = File(dir, "f.bin.part").apply { writeBytes(content) }
        val target = File(dir, "f.bin").apply { writeText("antigo").also { writeBytes("antigo".toByteArray()) } }
        assertTrue(LocalAsrPromote.promote(part, target))
        assertEquals(sha, sha256File(target))
        assertFalse(part.exists())
        // Sem backup esquecido no diretorio apos a promocao.
        val leftovers = dir.listFiles()?.filter { it.name.contains(".bak-") } ?: emptyList()
        assertTrue("backups residuais: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun promote_renameFailure_rollsBackVerifiedBackup() {
        // Falha INJETADA e deterministica (qualquer SO): o rename do .part
        // para o destino sempre falha; o backup do destino deve voltar intacto.
        val part = File(dir, "f.bin.part").apply { writeBytes(content) }
        val target = File(dir, "f.bin").apply { writeText("antigo") }
        val promoted = LocalAsrPromote.promote(part, target) { src, dst ->
            if (src.absolutePath == part.absolutePath) false else src.renameTo(dst)
        }
        assertFalse(promoted)
        assertEquals("antigo", target.readText())
        assertTrue(part.isFile)
        val leftovers = dir.listFiles()?.filter { it.name.contains(".bak-") } ?: emptyList()
        assertTrue("backups residuais apos rollback: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun finalFileValid_sameSizeCorruptionWithOriginalMeta_rejected() {
        // Arquivo corrompido com o MESMO tamanho e a meta ORIGINAL integra:
        // a meta nao e confiavel — o hash integral decide.
        val corrupted = File(dir, "f.bin").apply {
            writeBytes(ByteArray(content.size) { 0x5A })
        }
        val meta = File(corrupted.path + ".meta.json")
        meta.writeText(JSONObject().put("sha256", sha).put("bytes", content.size).toString())
        assertFalse(
            LocalAsrPromote.finalFileValid(corrupted, meta, content.size.toLong(), sha) { f ->
                sha256File(f)
            }
        )
    }

    @Test
    fun promote_missingSource_keepsTargetUntouched() {
        val target = File(dir, "f.bin").apply { writeText("antigo") }
        val missing = File(dir, "inexistente.part")
        assertFalse(LocalAsrPromote.promote(missing, target))
        assertEquals("antigo", target.readText())
    }

    @Test
    fun finalFileValid_hashFallbackWhenMetaMissingOrCorrupt() {
        val target = File(dir, "f.bin").apply { writeBytes(content) }
        val meta = File(target.path + ".meta.json")
        // Sem meta: o hash integral salva o arquivo completo (nunca redownload cego).
        assertTrue(
            LocalAsrPromote.finalFileValid(target, meta, content.size.toLong(), sha) { f ->
                sha256File(f)
            }
        )
        meta.writeText("{json truncado")
        assertTrue(
            LocalAsrPromote.finalFileValid(target, meta, content.size.toLong(), sha) { f ->
                sha256File(f)
            }
        )
        val wrong = File(dir, "wrong.bin").apply { writeBytes(ByteArray(1000) { 0x5A }) }
        assertFalse(
            LocalAsrPromote.finalFileValid(wrong, File(wrong.path + ".meta.json"), 1000L, sha) { f ->
                sha256File(f)
            }
        )
    }
}
