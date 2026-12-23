package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * INT-1 §4.5 — a conferência rápida usada pelas rotas (`estadoRapido`) nunca
 * altera o ponteiro `active` do pacote ORT, nem quando consulta um modelo que
 * não é o ativo. O teste instala dois modelos sintéticos no mesmo root (o
 * segundo vira o `active`, como no produto) e prova byte a byte que as
 * consultas ao primeiro não mexem no ponteiro.
 */
class WhisperOrtActivePointerTest {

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

    private fun pacoteSintetico(nome: String): Pair<List<WhisperOrtModelCatalog.Entry>, Map<String, ByteArray>> {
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
        val (entries, contents) = pacoteSintetico(nome)
        val staging = temp.newFolder("staging-$nome")
        for ((fileName, bytes) in contents) File(staging, fileName).writeBytes(bytes)
        val outcome = WhisperOrtPackageInstaller.install(staging, root, identity, entries)
        assertTrue("instalação de $nome: $outcome", outcome is WhisperOrtPackageInstaller.Outcome.Ready)
        return entries
    }

    @Test
    fun consultasNaoAlteramOActiveByteAByte() {
        val root = temp.newFolder("ort-model")
        val idA = WhisperOrtModelPackage.Identity("whisper-tiny", "rev-a", "int8", "CPU", 14)
        val idB = WhisperOrtModelPackage.Identity("whisper-base", "rev-b", "int8", "CPU", 14)
        val entriesA = instalar(root, "tiny", idA)
        val entriesB = instalar(root, "base", idB)

        val active = File(root, WhisperOrtPackageInstaller.ACTIVE)
        assertTrue(active.isFile)
        val antes = active.readBytes()
        val ativoEsperado = File(root, WhisperOrtPackageInstaller.ACTIVE).readText().trim()
        // O segundo modelo virou o "active" (só um pacote fica ativo por vez).
        assertEquals(WhisperOrtPackageInstaller.versionKey(idB, entriesB.map {
            WhisperOrtPackageInstaller.FileFact(it.name, it.sizeBytes, it.sha256, "")
        }), ativoEsperado)
        val caixaA = WhisperOrtPackageInstaller.versionKey(idA, entriesA.map {
            WhisperOrtPackageInstaller.FileFact(it.name, it.sizeBytes, it.sha256, "")
        })
        assertTrue("A não é o ativo: $caixaA != $ativoEsperado", caixaA != ativoEsperado)

        // Todas as consultas da regra de rotas (sem editar o ponteiro).
        repeat(3) {
            assertEquals(
                WhisperOrtPackageInstaller.EstadoRapido.PRESENTE,
                WhisperOrtPackageInstaller.estadoRapido(root, idA, entriesA),
            )
            assertTrue(WhisperOrtPackageInstaller.instalado(root, idA, entriesA))
            // Modelo sem pacote: AUSENTE, sem tocar no ativo.
            val idC = WhisperOrtModelPackage.Identity("whisper-small", "rev-c", "int8", "CPU", 14)
            assertEquals(
                WhisperOrtPackageInstaller.EstadoRapido.AUSENTE,
                WhisperOrtPackageInstaller.estadoRapido(root, idC, entriesA),
            )
            // `open` do ativo (B) também não reescreve o ponteiro quando válido.
            val aberto = WhisperOrtPackageInstaller.open(root, idB, entriesB)
            assertTrue(aberto is WhisperOrtPackageInstaller.Outcome.Ready)
            assertArrayEquals(antes, active.readBytes())
        }
        assertEquals(ativoEsperado, active.readText().trim())

        // Corromper um arquivo de A (mesmo tamanho, bytes diferentes) muda o estado
        // de A para CORROMPIDO, mas o ativo (B) continua byte a byte igual.
        val dirA = File(File(root, WhisperOrtPackageInstaller.VERSIONS), caixaA)
        val arquivo = File(dirA, "vocab.json")
        val bytes = arquivo.readBytes()
        bytes[0] = (bytes[0].toInt() xor 0x7F).toByte()
        arquivo.writeBytes(bytes)
        assertEquals(
            WhisperOrtPackageInstaller.EstadoRapido.CORROMPIDO,
            WhisperOrtPackageInstaller.estadoRapido(root, idA, entriesA),
        )
        assertArrayEquals(antes, active.readBytes())
        assertEquals(ativoEsperado, active.readText().trim())
    }

    @Test
    fun fonteDoCaminhoDeRotasNaoChamaOpenNemAtivar() {
        val src = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val facts = File(src, "java/br/gov/sp/pcsp/launcher/WhisperLocalRouteFacts.kt").readText()
        assertTrue("usa a conferência rápida", facts.contains("WhisperOrtPackageInstaller.estadoRapido"))
        assertEquals("nenhum open do ORT no caminho das rotas", false, facts.contains("WhisperOrtPackageInstaller.open"))
        assertEquals("nenhum active/ativar", false, facts.contains("WhisperOrtPackageInstaller.ativar"))
        assertEquals("nenhum publishActive", false, facts.contains("publishActive"))
    }
}
