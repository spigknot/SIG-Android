package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Contract for removing the old persistent UI log while keeping the per-job terminal. */
class WhisperGlobalLogRetirementTest {
    @Test
    fun screenHasNoGlobalLogPanelButRetainsTheTerminal() {
        // INT-5 §5 — a página antiga do Whisper (e o layout dela) vive no lab.
        val root = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val layout = File(root, "res/layout/activity_whisper.xml").readText()
        assertFalse("the retired global log panel is still inflated", layout.contains("@+id/log_text"))
        assertFalse("the retired global log toggle is still inflated", layout.contains("@+id/log_toggle"))
        assertTrue(layout.contains("@+id/terminal_text"))
    }

    @Test
    fun screenDoesNotReadOrAppendGlobalLog() {
        val root = listOf(File("src/whisperlab"), File("app/src/whisperlab")).first { it.isDirectory }
        val source = File(root, "java/br/gov/sp/pcsp/launcher/WhisperActivity.kt").readText()
        assertFalse("the activity still reads the retired file", source.contains("readGlobalLog("))
        assertFalse("the activity still writes the retired file", source.contains("appendGlobalLog("))
    }
}
