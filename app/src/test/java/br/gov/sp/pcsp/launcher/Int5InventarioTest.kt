package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-5 §3 — inventário da página antiga por função do usuário: provas de
 * código das decisões que não têm tela própria no produto (decodificação fixa,
 * VAD na Transcrição, pasta de arquivos, ações das caixas, terminal da
 * Ocorrência) e da pendência da INT-6 (os fluxos novos não usam o
 * `WhisperJobService`).
 */
class Int5InventarioTest {

    private val project: File = File(".").let { cwd ->
        if (File(cwd, "src/main").isDirectory) cwd else File(cwd, "app")
    }
    private val main = File(project, "src/main")
    private val mainKt = File(main, "java/br/gov/sp/pcsp/launcher")
    private val transcriptionLayout = File(main, "res/layout/activity_remote_stt_transcription.xml")
    private val occurrenceLayout = File(main, "res/layout/activity_remote_stt_occurrence.xml")

    @Test
    fun decodificacaoDoProdutoEFixaBeam5SemFlashSemTimestamps() {
        val live = File(mainKt, "WhisperLiveSession.kt").readText()
        assertTrue(live.contains("PRODUTO_BEAM_SIZE = 5"))
        assertTrue(live.contains("PRODUTO_BEST_OF = 5"))
        assertTrue(live.contains("wordTimestamps = false"))
        assertTrue(live.contains("beamSize = PRODUTO_BEAM_SIZE"))
        assertTrue(live.contains("bestOf = PRODUTO_BEST_OF"))
        val offline = File(mainKt, "WhisperOfflineEngine.kt").readText()
        assertTrue(offline.contains("\"beam_size\" to 5"))
        assertTrue(offline.contains("\"best_of\" to 5"))
        assertTrue(offline.contains("\"flash_attention\" to false"))
        assertTrue(offline.contains("\"word_timestamps\" to false"))
        // Os botões antigos não existem mais no produto (foram para o lab).
        val labLayout = File(project, "src/whisperlab/res/layout/activity_whisper.xml").readText()
        assertTrue(labLayout.contains("@+id/input_beam_size"))
        assertTrue(labLayout.contains("@+id/checkbox_flash_attention"))
        assertTrue(labLayout.contains("@+id/checkbox_word_timestamps"))
        val mainLayout = File(main, "res/layout/activity_whisper.xml")
        assertFalse("o produto não tem o layout antigo", mainLayout.exists())
    }

    @Test
    fun vadIdiomaEPastaVivemNaTranscricao() {
        val tl = transcriptionLayout.readText()
        assertTrue("VAD da Transcrição", tl.contains("@+id/vad_mode_row") && tl.contains("@+id/button_vad_mode"))
        assertTrue("idioma em transcrição", tl.contains("@+id/button_live_language"))
        assertTrue("pasta de saída na Transcrição", tl.contains("@+id/button_select_output_folder"))
        assertTrue("ações de saída na Transcrição", tl.contains("@+id/button_save_to_folder"))
        assertTrue("exportar na Transcrição", tl.contains("@+id/button_output_export"))
        assertTrue("abrir pasta na Transcrição", tl.contains("@+id/button_output_folder"))
        assertTrue("copiar na Transcrição", tl.contains("@+id/button_copy_transcript"))
        val remote = File(mainKt, "RemoteSttActivity.kt").readText()
        assertTrue("menu da origem com pasta", remote.contains("\"Selecionar pasta\""))
        assertTrue("pasta de arquivos", remote.contains("private fun openFolderPicker()"))
        assertTrue("pasta de saída", remote.contains("openOutputFolderPicker"))
        assertTrue("relatório compartilhado", remote.contains("TranscriptionReport"))
        assertTrue("VAD da Transcrição tem preferência própria", remote.contains("VAD_PREFERENCES"))
        assertTrue("VAD lido via LocalVad.Mode", remote.contains("LocalVad.Mode.fromPreference("))
        val migration = File(mainKt, "WhisperPrefsMigration.kt").readText()
        assertFalse(
            "a migração não toca no VAD (a preferência da Transcrição fica intacta)",
            migration.contains("vad_mode") || migration.contains("vad_level") ||
                migration.contains("VAD_PREFERENCES"),
        )
    }

    @Test
    fun ocorrenciaTemMicrofonesCaixasETerminal() {
        val oc = occurrenceLayout.readText()
        assertTrue("gravar (branco)", oc.contains("@+id/button_recording_action"))
        assertTrue("ao vivo (vermelho)", oc.contains("@+id/button_live_mic_stop"))
        assertTrue("caixa ao vivo", oc.contains("@+id/live_transcript_text"))
        for (id in listOf(
            "button_clear_transcript", "button_share_live_transcript",
            "button_copy_live_transcript", "button_paste_transcript",
        )) {
            assertTrue("ação da caixa: $id", oc.contains("@+id/$id"))
        }
        assertTrue("terminal da Ocorrência", oc.contains("@+id/terminal_text"))
        assertTrue("histórico/Oitiva", oc.contains("@+id/history_output_container") && oc.contains("@+id/statement_output_container"))
        val remote = File(mainKt, "RemoteSttActivity.kt").readText()
        assertTrue("gravação branca no fluxo", remote.contains("private fun startMicrophoneRecording("))
        assertTrue("gravação branca transcreve", remote.contains("private fun runWhiteLocalTranscription("))
        assertTrue("ao vivo no fluxo", remote.contains("private fun startLiveMicTranscription("))
        // A Transcrição não mostra microfones (por desenho).
        assertTrue(remote.contains("buttonRecordingAction?.visibility = View.GONE"))
    }

    @Test
    fun fluxosNovosUsamOWhisperJobServiceEmParInt6A() {
        val chamadores = mainKt.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.name != "WhisperJobService.kt" }
            .filter { it.readText().contains("WhisperJobService.") }
            .map { it.name }
            .toSet()
        assertEquals(
            "a rota antiga (WhisperOrtRoute) e os fluxos novos (RemoteSttActivity, INT-6A §3) usam o serviço",
            setOf("RemoteSttActivity.kt", "WhisperOrtRoute.kt"),
            chamadores,
        )
        val service = File(mainKt, "WhisperJobService.kt").readText()
        assertTrue("a notificação do serviço aponta a Ocorrência", service.contains("RemoteSttActivity.MODE_OCCURRENCE"))
        assertFalse("o serviço não tem classe de página no produto", service.contains("WhisperActivity"))
    }
}
