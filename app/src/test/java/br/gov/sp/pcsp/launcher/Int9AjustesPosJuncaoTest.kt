package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-9 §2 — qualquer uma das três falhas ao abrir o modelo local no ao vivo
 * (rota do Whisper ausente, abertura do Whisper recusada, falha do motor local
 * que não é Whisper) encerra o indicador em erro por uma regra só — o
 * "Transcrevendo" não fica ao lado do erro — e destrava as caixas de texto;
 * tentar de novo volta ao fluxo normal.
 */
class Int9AjustesPosJuncaoTest {

    private val mainSrc: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun fonte(nome: String): String =
        File(mainSrc, "java/br/gov/sp/pcsp/launcher/$nome").readText(Charsets.UTF_8)

    private fun trecho(texto: String, ini: String, fim: String, aPartirDe: Int = 0): String {
        val i = texto.indexOf(ini, aPartirDe)
        assertTrue("trecho inicial não encontrado: $ini", i >= 0)
        val j = texto.indexOf(fim, i + ini.length)
        assertTrue("trecho final não encontrado: $fim", j > i)
        return texto.substring(i, j)
    }

    @Test
    fun caminhoRotaAusenteUsaARegraUnicaDeFalha() {
        val src = fonte("RemoteSttActivity.kt")
        val bloco = trecho(src, "if (route == null) {", "val opened = try {")
        assertTrue(
            "rota do Whisper ausente tem de chamar o helper único:\n$bloco",
            bloco.contains(
                "applyLocalLiveOpenFailure(LocalLiveOpenFailure.Path.ROTA_AUSENTE)",
            ),
        )
        assertFalse(
            "o caminho não pode ficar sem encerrar a tarefa",
            bloco.contains("transcriptionTaskState = AssistantTaskState.RUNNING"),
        )
        assertFalse(
            "o caminho não pode copiar a regra de estado",
            bloco.contains("transcriptionTaskState = AssistantTaskState.ERROR"),
        )
    }

    @Test
    fun caminhoAberturaRecusadaUsaARegraUnicaDeFalha() {
        val src = fonte("RemoteSttActivity.kt")
        val bloco = trecho(
            src,
            "is WhisperLiveSessions.Open.Refused -> {",
            "is WhisperLiveSessions.Open.Ready -> {",
        )
        assertTrue(
            "abertura recusada do Whisper tem de chamar o helper único:\n$bloco",
            bloco.contains(
                "applyLocalLiveOpenFailure(LocalLiveOpenFailure.Path.ABERTURA_RECUSADA)",
            ),
        )
        assertFalse(
            "o caminho não pode copiar a regra de estado",
            bloco.contains("transcriptionTaskState = AssistantTaskState.ERROR"),
        )
    }

    @Test
    fun caminhoMotorLocalNaoWhisperUsaARegraUnicaEDestravaCaixas() {
        val src = fonte("RemoteSttActivity.kt")
        val bloco = trecho(src, "val readySession = session", "localLiveSession = readySession")
        assertTrue(
            "falha do motor local tem de chamar o helper único:\n$bloco",
            bloco.contains(
                "applyLocalLiveOpenFailure(LocalLiveOpenFailure.Path.MOTOR_LOCAL_NAO_WHISPER)",
            ),
        )
        assertFalse(
            "o caminho (C) não pode manter o estado RUNNING",
            bloco.contains("transcriptionTaskState = AssistantTaskState.RUNNING"),
        )
        assertFalse(
            "o caminho não pode copiar a regra de estado",
            bloco.contains("transcriptionTaskState = AssistantTaskState.ERROR"),
        )
    }

    @Test
    fun aRegraMoraUmLugarSoEEncerraIndicadorEDestrava() {
        val src = fonte("RemoteSttActivity.kt")
        val helper = trecho(
            src,
            "private fun applyLocalLiveOpenFailure(",
            "private fun openWhisperLiveSession(",
        )
        assertTrue(helper.contains("LocalLiveOpenFailure.afterFailure(path)"))
        assertTrue("aplica o estado terminal", helper.contains("transcriptionTaskState = outcome.taskState"))
        assertTrue("marca sem transcrição", helper.contains("liveTranscribing = outcome.transcribing"))
        assertTrue("marca sem carga", helper.contains("localLiveLoading = outcome.loading"))
        assertTrue("redesenha o indicador", helper.contains("renderLiveProgress()"))
        assertTrue("destrava as caixas", helper.contains("updateTextEditorsLock()"))
        assertTrue("restaura os botões", helper.contains("resetLiveMicButtons()"))
        assertEquals(
            "os três caminhos chamam o mesmo helper (e só ele)",
            3,
            Regex("applyLocalLiveOpenFailure\\(LocalLiveOpenFailure\\.Path\\.").findAll(src).count(),
        )
        assertFalse(
            "o enum AssistantTaskState saiu da Activity para o seam puro",
            src.contains("private enum class AssistantTaskState"),
        )
        assertTrue(
            "o seam puro mora em LocalAsrLive.kt",
            fonte("LocalAsrLive.kt").contains("enum class AssistantTaskState"),
        )
        assertTrue(
            "a linha do indicador de erro vem da regra pura",
            src.contains("AssistantTaskProgress.line("),
        )
        assertTrue(
            "o seam puro das três falhas está em LocalAsrLive.kt",
            fonte("LocalAsrLive.kt").contains("object LocalLiveOpenFailure"),
        )
    }

    @Test
    fun tentativaDepoisDaFalhaVoltaAoFluxoNormal() {
        val src = fonte("RemoteSttActivity.kt")
        val inicio = trecho(
            src,
            "private fun startLocalLiveMicTranscription(",
            "LocalAsrHost.operations().submitOnce(LocalAsrOperations.sessionKey(\"local-live-load\"))",
        )
        assertTrue(
            "novo início coloca a tarefa em andamento e redesenha o rótulo",
            inicio.contains("transcriptionTaskState = AssistantTaskState.RUNNING") &&
                inicio.contains("renderLiveProgress()"),
        )
        assertTrue(
            "o início zera a trava de carga antes de abrir",
            inicio.contains("localLiveLoading = true"),
        )
    }

    @Test
    fun desfechoPuroDaFalhaEOMesmoNosTresCaminhos() {
        for (caminho in LocalLiveOpenFailure.Path.values()) {
            val desfecho = LocalLiveOpenFailure.afterFailure(caminho)
            assertEquals("caminho $caminho deve terminar em erro", AssistantTaskState.ERROR, desfecho.taskState)
            assertFalse("caminho $caminho sem transcrição", desfecho.transcribing)
            assertFalse("caminho $caminho sem carga", desfecho.loading)
        }
    }

    @Test
    fun linhaDoIndicadorEmErroNaoEInformacaoDeAndamento() {
        assertEquals("Transcrevendo", AssistantTaskProgress.line("Transcrevendo", AssistantTaskState.RUNNING))
        assertEquals("ERRO Transcrevendo", AssistantTaskProgress.line("Transcrevendo", AssistantTaskState.ERROR))
        assertEquals("Concluído", AssistantTaskProgress.line("Concluído", AssistantTaskState.DONE))
        assertEquals(
            "Concluído (1.5s)",
            AssistantTaskProgress.line("Concluído", AssistantTaskState.DONE, " (1.5s)"),
        )
        assertEquals("Refinando", AssistantTaskProgress.line("Refinando", AssistantTaskState.IDLE))
    }
}
