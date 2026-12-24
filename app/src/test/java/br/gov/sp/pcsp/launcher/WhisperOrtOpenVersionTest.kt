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
 * INT-2 §2.1/§4.4 — `openVersion` abre a versão pela IDENTIDADE do modelo sem
 * ler, recuperar, publicar ou escrever o ponteiro `active`; recusa ausente ou
 * corrompida sem fallback; o registro de uso impede [WhisperOrtPackageInstaller.retire]
 * de apagar versão aberta até o handle ser fechado.
 */
class WhisperOrtOpenVersionTest {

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

    private fun pacote(nome: String): Pair<List<WhisperOrtModelCatalog.Entry>, Map<String, ByteArray>> {
        val contents = nomes.associate { (fileName, _) ->
            fileName to ("$nome:$fileName:" + "x".repeat(128)).toByteArray(Charsets.UTF_8)
        }
        val entries = nomes.map { (fileName, role) ->
            val bytes = contents.getValue(fileName)
            WhisperOrtModelCatalog.Entry(fileName, bytes.size.toLong(), sha(bytes), role)
        }
        return entries to contents
    }

    private fun instalar(
        root: File,
        nome: String,
        identity: WhisperOrtModelPackage.Identity,
    ): List<WhisperOrtModelCatalog.Entry> {
        val (entries, contents) = pacote(nome)
        val staging = temp.newFolder("staging-$nome")
        for ((fileName, bytes) in contents) File(staging, fileName).writeBytes(bytes)
        val outcome = WhisperOrtPackageInstaller.install(staging, root, identity, entries)
        assertTrue("instalação de $nome: $outcome", outcome is WhisperOrtPackageInstaller.Outcome.Ready)
        return entries
    }

    @Test
    fun openVersionAbreModeloNaoAtivoSemTocarActiveByteAByte() {
        val root = temp.newFolder("ort-model")
        val idA = WhisperOrtModelPackage.Identity("whisper-tiny", "rev-a", "int8", "CPU", 14)
        val idB = WhisperOrtModelPackage.Identity("whisper-base", "rev-b", "int8", "CPU", 14)
        val entriesA = instalar(root, "tiny", idA)
        val entriesB = instalar(root, "base", idB)
        val active = File(root, WhisperOrtPackageInstaller.ACTIVE)
        val antes = active.readBytes()
        val ativo = active.readText().trim()
        val chaveA = WhisperOrtPackageInstaller.versionKey(
            idA, entriesA.map { WhisperOrtPackageInstaller.FileFact(it.name, it.sizeBytes, it.sha256, "") }
        )
        assertTrue("A não é o ativo", chaveA != ativo)

        val aberto = WhisperOrtPackageInstaller.openVersion(root, idA, entriesA)
        assertTrue("openVersion(A) = $aberto", aberto is WhisperOrtPackageInstaller.Outcome.Ready)
        val pkg = (aberto as WhisperOrtPackageInstaller.Outcome.Ready).validated
        try {
            assertEquals(chaveA, pkg.versionKey)
            assertEquals(idA.key, pkg.identity.key)
            assertTrue("arquivos legíveis", pkg.encoder.isFile && pkg.vocab.isFile)
            assertTrue("A em uso", WhisperOrtPackageInstaller.inUseCount(root, chaveA) == 1)
            assertTrue("A em uso no conjunto", chaveA in WhisperOrtPackageInstaller.inUseVersions(root))
            assertTrue("active byte a byte igual", antes.contentEquals(active.readBytes()))
            assertEquals("active textual igual", ativo, active.readText().trim())

            // Repetição é idempotente quanto ao ponteiro.
            val outra = WhisperOrtPackageInstaller.openVersion(root, idA, entriesA)
            assertTrue(outra is WhisperOrtPackageInstaller.Outcome.Ready)
            val outroPkg = (outra as WhisperOrtPackageInstaller.Outcome.Ready).validated
            assertEquals("dois handles vivos", 2, WhisperOrtPackageInstaller.inUseCount(root, chaveA))
            outroPkg.close()
            outroPkg.close() // fechar é idempotente
            assertEquals("um handle vivo", 1, WhisperOrtPackageInstaller.inUseCount(root, chaveA))

            // Limpeza recusa enquanto há handle vivo (inUse do chamador vazio).
            assertFalse(
                "retire recusa versão em uso aberta",
                WhisperOrtPackageInstaller.retire(root, chaveA, emptySet())
            )
            assertTrue("diretório preservado", File(root, "${WhisperOrtPackageInstaller.VERSIONS}/$chaveA").isDirectory)
        } finally {
            pkg.close()
        }
        assertEquals("sem handles vivos", 0, WhisperOrtPackageInstaller.inUseCount(root, chaveA))
        assertTrue("active intocado depois do close", antes.contentEquals(active.readBytes()))
        // Sem uso vivo, retire aceita a versão não ativa.
        assertTrue(
            "retire aceita versão não ativa sem uso",
            WhisperOrtPackageInstaller.retire(root, chaveA, emptySet())
        )
        assertFalse(File(root, "${WhisperOrtPackageInstaller.VERSIONS}/$chaveA").exists())
        assertTrue("active segue byte a byte igual", antes.contentEquals(active.readBytes()))
    }

    @Test
    fun openVersionRecusaAusenteECorrompidaSemFallbackEAactiveFicaIgual() {
        val root = temp.newFolder("ort-model")
        val idA = WhisperOrtModelPackage.Identity("whisper-tiny", "rev-a", "int8", "CPU", 14)
        val idB = WhisperOrtModelPackage.Identity("whisper-base", "rev-b", "int8", "CPU", 14)
        val entriesA = instalar(root, "tiny", idA)
        instalar(root, "base", idB)
        val active = File(root, WhisperOrtPackageInstaller.ACTIVE)
        val antes = active.readBytes()
        val idAusente = WhisperOrtModelPackage.Identity("whisper-small", "rev-x", "int8", "CPU", 14)
        val entriesAusente = nomes.map { (fileName, role) ->
            WhisperOrtModelCatalog.Entry(fileName, 10L, sha(ByteArray(10) { 7 }), role)
        }
        val ausente = WhisperOrtPackageInstaller.openVersion(root, idAusente, entriesAusente)
        assertTrue("ausente recusa tipada: $ausente", ausente is WhisperOrtPackageInstaller.Outcome.Refused)
        assertEquals("SEM_VERSAO", (ausente as WhisperOrtPackageInstaller.Outcome.Refused).reason)
        assertTrue("active intocado (ausente)", antes.contentEquals(active.readBytes()))

        // Corrompe a versão do A depois de instalada (fingerprint de um arquivo).
        val chaveA = WhisperOrtPackageInstaller.versionKey(
            idA, entriesA.map { WhisperOrtPackageInstaller.FileFact(it.name, it.sizeBytes, it.sha256, "") }
        )
        val dirA = File(root, "${WhisperOrtPackageInstaller.VERSIONS}/$chaveA")
        val alvo = File(dirA, "vocab.json")
        val original = alvo.readBytes()
        alvo.writeBytes(original.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() })
        val corrompida = WhisperOrtPackageInstaller.openVersion(root, idA, entriesA)
        assertTrue("corrompida recusa tipada: $corrompida", corrompida is WhisperOrtPackageInstaller.Outcome.Refused)
        assertEquals("VERSAO_INVALIDA", (corrompida as WhisperOrtPackageInstaller.Outcome.Refused).reason)
        assertFalse("não registra uso na recusa", WhisperOrtPackageInstaller.inUseCount(root, chaveA) > 0)
        assertTrue("sem fallback: active segue o B", antes.contentEquals(active.readBytes()))
        alvo.writeBytes(original)
    }

    @Test
    fun openVersionNaoLeActiveNemPrecisaDele() {
        val root = temp.newFolder("ort-model")
        val idA = WhisperOrtModelPackage.Identity("whisper-tiny", "rev-a", "int8", "CPU", 14)
        val entriesA = instalar(root, "tiny", idA)
        val active = File(root, WhisperOrtPackageInstaller.ACTIVE)
        assertTrue(active.delete())
        val aberto = WhisperOrtPackageInstaller.openVersion(root, idA, entriesA)
        assertTrue("abre sem active: $aberto", aberto is WhisperOrtPackageInstaller.Outcome.Ready)
        (aberto as WhisperOrtPackageInstaller.Outcome.Ready).validated.close()
        assertFalse("openVersion não recriou active", active.exists())
    }

    @Test
    fun retireTambemRecusaVersaoAtivaSemUso() {
        val root = temp.newFolder("ort-model")
        val idA = WhisperOrtModelPackage.Identity("whisper-tiny", "rev-a", "int8", "CPU", 14)
        val entriesA = instalar(root, "tiny", idA)
        val chaveA = WhisperOrtPackageInstaller.versionKey(
            idA, entriesA.map { WhisperOrtPackageInstaller.FileFact(it.name, it.sizeBytes, it.sha256, "") }
        )
        assertFalse(WhisperOrtPackageInstaller.retire(root, chaveA, emptySet()))
        assertTrue(File(root, "${WhisperOrtPackageInstaller.VERSIONS}/$chaveA").isDirectory)
    }
}
