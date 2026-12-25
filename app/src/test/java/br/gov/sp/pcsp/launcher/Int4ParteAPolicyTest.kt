package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * INT-4 §2 — seams puros das correções da Parte A: indicador de conclusão do
 * Whisper e criação do banco padrão de nomes quando a gravação é possível.
 */
class Int4ParteAPolicyTest {

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun indicadorDoWhisperMudaNaConclusaoENoDesfecho() {
        assertEquals("Transcrevendo", WhisperLiveIndicator.text(WhisperLiveIndicatorState.RUNNING))
        assertEquals("Em conclusão…", WhisperLiveIndicator.text(WhisperLiveIndicatorState.CONCLUSION))
        assertEquals("Refazendo na CPU…", WhisperLiveIndicator.text(WhisperLiveIndicatorState.RETRYING))
        assertEquals("Concluído", WhisperLiveIndicator.text(WhisperLiveIndicatorState.DONE))
        assertEquals("Cancelado", WhisperLiveIndicator.text(WhisperLiveIndicatorState.CANCELLED))
        assertEquals("Falhou", WhisperLiveIndicator.text(WhisperLiveIndicatorState.FAILED))

        assertEquals(
            WhisperLiveIndicatorState.DONE,
            WhisperLiveIndicator.fromOutcome(TranscriptionOutcome.success("texto final")),
        )
        assertEquals(
            WhisperLiveIndicatorState.DONE,
            WhisperLiveIndicator.fromOutcome(TranscriptionOutcome.noSpeech()),
        )
        assertEquals(
            WhisperLiveIndicatorState.CANCELLED,
            WhisperLiveIndicator.fromOutcome(TranscriptionOutcome.cancelled()),
        )
        assertEquals(
            WhisperLiveIndicatorState.FAILED,
            WhisperLiveIndicator.fromOutcome(TranscriptionOutcome.failure("npu", "caiu")),
        )
    }

    @Test
    fun bancoDeNomesCriaOArquivoQuandoAGravacaoFicaPossivel() {
        val blocker = File(temp.root, "SIG")
        blocker.writeText("não é diretório")
        val file = File(File(blocker, "Nomes"), "nomes.txt")
        assertFalse(
            "sem diretório gravável, ensureDefault não pode lançar nem mentir",
            NameDatabaseStore.ensureDefaultAt(file) { "ANA\n".byteInputStream() },
        )
        assertFalse(file.exists())

        assertTrue(blocker.delete())
        assertTrue(
            "quando a gravação fica possível, o arquivo é criado",
            NameDatabaseStore.ensureDefaultAt(file) { "ANA\n".byteInputStream() },
        )
        assertEquals("ANA", file.readText().trim())
        assertTrue(
            "arquivo já existente não é reescrito",
            NameDatabaseStore.ensureDefaultAt(file) { "OUTRO\n".byteInputStream() },
        )
        assertEquals("ANA", file.readText().trim())
    }
}
