package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * INT-2B §3/§2.8 — o motor de arquivo ORT fecha a sessão (modelo sai da
 * memória) antes de liberar o registro de uso do pacote; dois modelos em
 * sequência não ficam juntos no cache.
 */
class WhisperOfflineOrtBackendTest {
    @get:Rule val temp = TemporaryFolder()

    private val nomes = listOf(
        "encoder_model_int8.onnx" to WhisperOrtModelPackage.Role.ENCODER,
        "decoder_model_int8.onnx" to WhisperOrtModelPackage.Role.DECODER,
        "decoder_with_past_model_int8.onnx" to WhisperOrtModelPackage.Role.DECODER_WITH_PAST,
        "vocab.json" to WhisperOrtModelPackage.Role.TOKENIZER,
        "generation_config.json" to WhisperOrtModelPackage.Role.CONFIG,
    )

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun instalar(
        root: File,
        nome: String,
        id: WhisperOrtModelPackage.Identity,
    ): List<WhisperOrtModelCatalog.Entry> {
        val entries = nomes.map { (fileName, role) ->
            val bytes = "$nome:$fileName".toByteArray(Charsets.UTF_8)
            WhisperOrtModelCatalog.Entry(fileName, bytes.size.toLong(), sha(bytes), role)
        }
        val staging = temp.newFolder("stg-$nome")
        for ((fileName, _) in nomes) {
            File(staging, fileName).writeBytes("$nome:$fileName".toByteArray(Charsets.UTF_8))
        }
        val r = WhisperOrtPackageInstaller.install(staging, root, id, entries)
        assertTrue("instala $nome: $r", r is WhisperOrtPackageInstaller.Outcome.Ready)
        return entries
    }

    private class FakeBackend : WhisperOrtBackend {
        @Volatile var closed = false
        override fun encode(logMel: FloatArray) = FloatArray(1_500 * 1_280)
        override fun start(hidden: FloatArray, prompt: IntArray) = FloatArray(51_866) { -1f }
        override fun step(token: Int) = FloatArray(51_866) { -1f }
        override fun close() { closed = true }
        override val rota: String get() = WhisperOrtHtpAdmissao.ROTA_CPU
    }

    private class Opened(
        val backend: OrtOfflineBackend,
        val pkg: WhisperOrtPackageInstaller.Validated,
        val root: File,
        val cache: WhisperOrtSessionCache,
        val fakes: List<FakeBackend>,
    )

    private fun abrir(
        root: File,
        nome: String,
        id: WhisperOrtModelPackage.Identity,
    ): Opened {
        val entries = instalar(root, nome, id)
        val pkg = (WhisperOrtPackageInstaller.openVersion(root, id, entries)
            as WhisperOrtPackageInstaller.Outcome.Ready).validated
        val fakes = ArrayList<FakeBackend>()
        val cache = WhisperOrtSessionCache(
            open = { },
            abrirPorRota = { _, _, _, _, _ -> FakeBackend().also { fakes += it } },
        )
        val producer = WhisperOrtTranscriptionProducer(
            cache = cache,
            tokenizer = WhisperOrtTokenizer.fromSubset(mapOf("a" to 65, "z" to 51_865)),
        )
        val backend = OrtOfflineBackend(
            producer = producer,
            pkg = pkg,
            policy = WhisperOrtGenerationPolicy(),
            threads = 2,
            rota = WhisperOrtHtpAdmissao.ROTA_CPU,
            identity = "",
            snapshot = null,
            params = mapOf("rota" to WhisperOrtHtpAdmissao.ROTA_CPU),
            closeCache = { cache.closeAll() },
        )
        return Opened(backend, pkg, root, cache, fakes)
    }

    @Test(timeout = 30_000)
    fun `close tira o modelo da memoria e devolve o registro de uso`() {
        val root = temp.newFolder("ort-model")
        val id = WhisperOrtModelPackage.Identity("m", "r", "int8", "CPU", 14)
        val opened = abrir(root, "modelo", id)
        try {
            opened.backend.transcribeChunk(FloatArray(16_000) { 0.1f }, { false }, {})
            assertTrue("algum backend fake foi aberto", opened.fakes.isNotEmpty())
            assertEquals("sessão aberta no cache", 1, opened.cache.stats().live)
            assertEquals(
                "registro de uso vivo", 1,
                WhisperOrtPackageInstaller.inUseCount(root, opened.pkg.versionKey),
            )
            opened.backend.close()
            assertEquals("cache vazio depois do close", 0, opened.cache.stats().live)
            assertTrue("modelo da sessão fechado", opened.fakes.all { it.closed })
            assertEquals(
                "registro de uso devolvido", 0,
                WhisperOrtPackageInstaller.inUseCount(root, opened.pkg.versionKey),
            )
        } finally {
            runCatching { opened.backend.close() }
        }
    }

    @Test(timeout = 30_000)
    fun `mesmo texto do produtor da pagina com os mesmos decodificadores`() {
        val root = temp.newFolder("ort-same")
        val id = WhisperOrtModelPackage.Identity("mesmo", "r", "int8", "CPU", 14)
        val entries = instalar(root, "mesmo", id)
        val pkgDirect = (WhisperOrtPackageInstaller.openVersion(root, id, entries)
            as WhisperOrtPackageInstaller.Outcome.Ready).validated
        val pkgEngine = (WhisperOrtPackageInstaller.openVersion(root, id, entries)
            as WhisperOrtPackageInstaller.Outcome.Ready).validated
        val script = listOf(listOf(65, 220, 66, WhisperOrtPrompt.END_OF_TEXT))
        val tokenizer = WhisperOrtTokenizer.fromSubset(
            mapOf("a" to 65, "b" to 66, "\u0120" to 220, "z" to 51_865),
        )
        val policy = WhisperOrtGenerationPolicy()
        val cacheDirect = WhisperOrtSessionCache(
            open = { }, abrirPorRota = { _, _, _, _, _ -> WhisperOrtFakeBackend(script) },
        )
        val direct = WhisperOrtTranscriptionProducer(cacheDirect, tokenizer).transcribe(
            pkgDirect,
            WhisperOrtTranscriptionProducer.Request(
                jobId = "mesmo-direto", attempt = 1L,
                pcm = FloatArray(16_000) { 0.1f }, policy = policy,
                threads = 2, rota = WhisperOrtHtpAdmissao.ROTA_CPU,
            ),
        ) as WhisperOrtTranscriptionProducer.Outcome.Done
        val cacheEngine = WhisperOrtSessionCache(
            open = { }, abrirPorRota = { _, _, _, _, _ -> WhisperOrtFakeBackend(script) },
        )
        val backend = OrtOfflineBackend(
            producer = WhisperOrtTranscriptionProducer(cacheEngine, tokenizer),
            pkg = pkgEngine,
            policy = policy,
            threads = 2,
            rota = WhisperOrtHtpAdmissao.ROTA_CPU,
            identity = "",
            snapshot = null,
            params = mapOf("rota" to WhisperOrtHtpAdmissao.ROTA_CPU),
            closeCache = { cacheEngine.closeAll() },
        )
        val chunk = backend.transcribeChunk(FloatArray(16_000) { 0.1f }, { false }, {})
        backend.close()
        assertTrue("direto devolveu texto", direct.transcript.text.isNotBlank())
        assertEquals(direct.transcript.text, (chunk as WhisperOfflineChunk.Text).text)
    }

    @Test(timeout = 30_000)
    fun `dois modelos em sequencia nao ficam juntos na memoria`() {
        val idA = WhisperOrtModelPackage.Identity("modelo-a", "r", "int8", "CPU", 14)
        val idB = WhisperOrtModelPackage.Identity("modelo-b", "r", "int8", "CPU", 14)
        val rootA = temp.newFolder("ort-a")
        val rootB = temp.newFolder("ort-b")
        val a = abrir(rootA, "A", idA)
        a.backend.transcribeChunk(FloatArray(16_000) { 0.1f }, { false }, {})
        a.backend.close()
        assertTrue("A fechado", a.fakes.isNotEmpty() && a.fakes.all { it.closed })
        assertEquals(0, WhisperOrtPackageInstaller.inUseCount(rootA, a.pkg.versionKey))
        val b = abrir(rootB, "B", idB)
        try {
            assertFalse("B não herda sessão do A", b.fakes.any { it.closed })
            b.backend.transcribeChunk(FloatArray(16_000) { 0.1f }, { false }, {})
            b.backend.close()
            assertTrue("B fechado", b.fakes.isNotEmpty() && b.fakes.all { it.closed })
            assertEquals(0, WhisperOrtPackageInstaller.inUseCount(rootB, b.pkg.versionKey))
        } finally {
            runCatching { b.backend.close() }
        }
    }
}
