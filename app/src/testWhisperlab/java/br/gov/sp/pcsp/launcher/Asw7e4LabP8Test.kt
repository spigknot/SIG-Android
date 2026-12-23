package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ASW7E4 §2.2 — P8 com pacote já instalado: o ponteiro `active` é guardado
 * antes de ativar, restaurado byte a byte (inclusive se não existia) e a
 * recusa do `ativar` é explícita, sem download.
 */
class Asw7e4LabP8Test {

    private fun tmp(): File = Files.createTempDirectory("asw7e4-p8-").toFile()

    @Test
    fun activeEManterByteAByteERestaurado() {
        val root = tmp()
        try {
            val active = File(root, WhisperOrtPackageInstaller.ACTIVE)
            val original = "abcdef0123456789\n".toByteArray(Charsets.UTF_8)
            active.writeBytes(original)
            val snapshot = Asw6bLabColeta.snapshotActivePointer(root)
            assertArrayEquals(original, snapshot)
            val beforeSha = Asw6bLabColeta.sha256Hex(original)

            active.writeText("outra-chave\n", Charsets.UTF_8)
            assertNull("restauração confere", Asw6bLabColeta.restoreActivePointer(root, snapshot))
            assertArrayEquals("active volta byte a byte", original, active.readBytes())
            assertEquals("sha do active restaurado", beforeSha, Asw6bLabColeta.sha256Hex(active.readBytes()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun activeAusenteContinuaAusenteDepoisDaRestauracao() {
        val root = tmp()
        try {
            val active = File(root, WhisperOrtPackageInstaller.ACTIVE)
            val snapshot = Asw6bLabColeta.snapshotActivePointer(root)
            assertNull(snapshot)
            active.writeText("criado-pelo-p8", Charsets.UTF_8)
            assertNull(Asw6bLabColeta.restoreActivePointer(root, snapshot))
            assertTrue("o active criado foi removido", !active.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun ativarRecusaModeloSemVersaoSemCriarActive() {
        val root = tmp()
        try {
            val outcome = Asw6bLabColeta.ativarPacoteInstalado(root, WhisperOrtModelCatalog.MODEL_SMALL)
            assertTrue("ativar recusou: $outcome", outcome is WhisperOrtPackageInstaller.Outcome.Refused)
            val refused = outcome as WhisperOrtPackageInstaller.Outcome.Refused
            assertNotNull("motivo tipado", refused.reason)
            assertEquals("VERSAO_INVALIDA", refused.reason)
            assertTrue("motivo explica a ausência", refused.detail.contains("sem marcador") || refused.detail.contains("versão"))
            assertTrue("nenhum active criado", !File(root, WhisperOrtPackageInstaller.ACTIVE).exists())
            assertTrue("nenhum download de pacote", !File(root, WhisperOrtPackageInstaller.VERSIONS).exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
