package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-29 §2 — regressão da conferência na thread principal. Os caminhos de tela
 * do RemoteSttActivity têm de usar a coleta segura (resultado já verificado no
 * processo ou conferência rápida); a coleta completa com SHA continua no
 * caminho de abertura da NPU e no SM8550.
 */
class WhisperNpuInt29Test {

    private fun fonte(relativo: String): String {
        val raiz = listOf(File("src/main"), File("app/src/main"))
            .firstOrNull { it.isDirectory }
            ?: error("fontes do app não encontradas a partir de ${File(".").absolutePath}")
        return File(raiz, relativo).readText()
    }

    /** Do início da assinatura até a próxima declaração de membro com 4 espaços. */
    private fun bloco(texto: String, assinatura: String): String {
        val inicio = texto.indexOf(assinatura)
        assertTrue("assinatura ausente: $assinatura", inicio >= 0)
        val proximo = Regex("\\n    (?:private|internal|public|override)\\s+(?:fun|var|val)\\s")
            .find(texto, inicio + assinatura.length)
        return texto.substring(inicio, proximo?.range?.first ?: texto.length)
    }

    @Test
    fun `caminhos da tela do RemoteSttActivity nao chamam a coleta com hash`() {
        val activity = fonte("java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt")
        for (assinatura in listOf(
            "private fun startLocalLiveMicTranscription(",
            "private fun snapshotLocalOptions(",
            "private fun quickInstalledModelIds(",
        )) {
            val trecho = bloco(activity, assinatura)
            assertFalse(
                "$assinatura ainda usa collect() completo na thread principal",
                trecho.contains("WhisperLocalRouteFacts.collect("),
            )
            assertTrue(
                "$assinatura deve usar WhisperLocalRouteFacts.collectTela(",
                trecho.contains("WhisperLocalRouteFacts.collectTela("),
            )
        }
        assertFalse(
            "nenhum caminho restante do RemoteSttActivity deve chamar a coleta completa",
            activity.contains("WhisperLocalRouteFacts.collect("),
        )
    }

    @Test
    fun `coleta de tela usa resultado verificado ou conferencia rapida sem hash`() {
        val fatos = fonte("java/br/gov/sp/pcsp/launcher/WhisperLocalRouteFacts.kt")
        assertTrue(
            "deve existir uma coleta própria da tela",
            fatos.contains("fun collectTela(context: Context, model: WhisperLocalModel? = null)"),
        )
        val tela = bloco(fatos, "private fun npuStateTelaSm8850(")
        assertFalse(
            "o ramo da tela no SM8850 não pode chamar o estado completo/estado()",
            tela.contains("WhisperNpuFloatPacotes.estado("),
        )
        assertTrue(
            "a tela reaproveita o resultado já verificado no processo",
            tela.contains("WhisperNpuFloatPacotes.estadoJaVerificado("),
        )
        assertTrue(
            "sem resultado completo a tela usa a conferência rápida",
            tela.contains("WhisperNpuFloatPacotes.prontoRapido("),
        )
        assertTrue(
            "a conferência completa é agendada em segundo plano",
            tela.contains("WhisperNpuFloatPacotes.verificarEmSegundoPlano("),
        )
    }

    @Test
    fun `abertura da NPU e SM8550 continuam no caminho completo e rapido de sempre`() {
        val fatos = fonte("java/br/gov/sp/pcsp/launcher/WhisperLocalRouteFacts.kt")
        val completo = bloco(fatos, "private fun npuStateCompletoSm8850(")
        assertTrue(
            "a abertura/coleta completa do SM8850 continua exigindo SHA via estado()",
            completo.contains("WhisperNpuFloatPacotes.estado("),
        )
        val sm8550 = bloco(fatos, "private fun npuStateRapido(")
        assertTrue(
            "o SM8550 continua usando somente a conferência rápida",
            sm8550.contains("WhisperNpuFloatPacotes.prontoRapido("),
        )
        assertFalse(
            "o SM8550 não pode entrar no estado completo",
            sm8550.contains("WhisperNpuFloatPacotes.estado("),
        )
    }

    @Test
    fun `estado da tela usa resultado verificado e mantem invalido como corrompido`() {
        val pronto = WhisperNpuFloatPacotes.Estado.Pronto(File("."), "1")
        val invalido = WhisperNpuFloatPacotes.Estado.Invalido("sha:encoder_qairt_context.bin")
        assertEquals(
            WhisperNpuFloatPacotes.EstadoTela.PRESENTE,
            WhisperNpuFloatPacotes.estadoTela(pronto, diretorioExiste = false, rapido = false),
        )
        assertEquals(
            "reprovado no resultado completo continua corrompido mesmo se a conferência rápida passaria",
            WhisperNpuFloatPacotes.EstadoTela.CORROMPIDO,
            WhisperNpuFloatPacotes.estadoTela(invalido, diretorioExiste = true, rapido = true),
        )
        assertEquals(
            WhisperNpuFloatPacotes.EstadoTela.AUSENTE,
            WhisperNpuFloatPacotes.estadoTela(WhisperNpuFloatPacotes.Estado.Ausente("sem diretorio"), true, true),
        )
        assertEquals(
            WhisperNpuFloatPacotes.EstadoTela.AUSENTE,
            WhisperNpuFloatPacotes.estadoTela(null, diretorioExiste = false, rapido = false),
        )
        assertEquals(
            WhisperNpuFloatPacotes.EstadoTela.PRESENTE,
            WhisperNpuFloatPacotes.estadoTela(null, diretorioExiste = true, rapido = true),
        )
        assertEquals(
            WhisperNpuFloatPacotes.EstadoTela.CORROMPIDO,
            WhisperNpuFloatPacotes.estadoTela(null, diretorioExiste = true, rapido = false),
        )
    }
}
