package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * ASW7E2 §3.4 — guardas de bancada:
 * - autorização de microfone é de USO ÚNICO (arquivo consumido e apagado no
 *   início; sem ela ou com outro `run`, o cenário termina em
 *   `mic_sem_autorizacao`);
 * - o mesmo `run` não começa duas vezes (`lab_cenario_repetido`);
 * - sem autorização o seam nega o microfone real; produção sempre permite.
 */
class Asw7e2LabGuardTest {

    private fun tmp(): File = Files.createTempDirectory("asw7e2-lab-").toFile()

    @Test
    fun autorizacaoDeMicrofoneEUsoUnico() {
        val root = tmp()
        try {
            assertFalse("sem arquivo não autoriza", WhisperLabMicAuth.consume(root, "run-a"))
            val auth = WhisperLabMicAuth.file(root)
            auth.writeText("run-a\n", Charsets.UTF_8)
            assertTrue("arquivo do run autoriza", WhisperLabMicAuth.consume(root, "run-a"))
            assertFalse("arquivo consumido some", auth.exists())
            assertFalse("segunda sessão com o mesmo arquivo não autoriza", WhisperLabMicAuth.consume(root, "run-a"))

            auth.writeText("run-b", Charsets.UTF_8)
            assertFalse("run diferente não autoriza", WhisperLabMicAuth.consume(root, "run-a"))
            assertFalse("arquivo inválido também é consumido/removido", auth.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mesmoRunNaoComecaDuasVezes() {
        val root = tmp()
        try {
            assertTrue("primeiro run começa", WhisperLabRunClaim.claim(root, "r-1"))
            assertFalse("mesmo run não repete", WhisperLabRunClaim.claim(root, "r-1"))
            assertTrue("outro run começa", WhisperLabRunClaim.claim(root, "r-2"))
            assertFalse("outro run também não repete", WhisperLabRunClaim.claim(root, "r-2"))
            assertTrue("marcador persistente existe", File(root, "started-runs").listFiles()?.size == 2)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun seamNegaMicrofoneRealSemAutorizacaoEConsenteComEla() {
        WhisperLabDrive.reset()
        WhisperLabDrive.active = true
        assertFalse("lab ativo sem autorização nega", WhisperLabSeams.realMicrophoneAllowed())
        WhisperLabDrive.micAuthorized = true
        assertTrue("lab autorizado permite", WhisperLabSeams.realMicrophoneAllowed())
        WhisperLabDrive.reset()
        assertFalse("reset limpa a autorização", WhisperLabDrive.micAuthorized)
        WhisperLabDrive.active = true
        assertFalse("nova sessão sem autorização nega de novo", WhisperLabSeams.realMicrophoneAllowed())
        WhisperLabDrive.active = false
        assertTrue("fora de cenário lab o caminho manual não é bloqueado", WhisperLabSeams.realMicrophoneAllowed())
        WhisperLabDrive.reset()
    }

    @Test
    fun fontesWiringDasGuardasDeLab() {
        val root = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val activity = File(root, "java/br/gov/sp/pcsp/launcher/WhisperLabActivity.kt").readText()
        val seams = File(root, "java/br/gov/sp/pcsp/launcher/WhisperLabSeams.kt").readText()
        val main = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val whisper = File(main, "br/gov/sp/pcsp/launcher/WhisperActivity.kt").readText()
        assertTrue(activity.contains("WhisperLabRunClaim.claim(rootDir, runId)"))
        assertTrue(activity.contains("lab_cenario_repetido"))
        assertTrue(activity.contains("WhisperLabMicAuth.consume(rootDir, runId)"))
        assertTrue(activity.contains("mic_sem_autorizacao"))
        assertTrue(activity.contains("getBooleanExtra(\"micSession\", false)"))
        assertTrue(activity.contains("WhisperLabDrive.micAuthorized = micSession && micAuthorized"))
        assertTrue(seams.contains("WhisperLabDrive.micAuthorized"))
        assertTrue(seams.contains("fun realMicrophoneAllowed()"))
        assertTrue(seams.contains("fun onRealMicrophoneRefused("))
        assertTrue(whisper.contains("WhisperLabSeams.realMicrophoneAllowed()"))
        assertTrue(whisper.contains("WhisperLabSeams.onRealMicrophoneRefused(\"live\")"))
        assertTrue(whisper.contains("WhisperLabSeams.onRealMicrophoneRefused(\"record\")"))
    }
}
