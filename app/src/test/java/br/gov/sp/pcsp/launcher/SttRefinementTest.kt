package br.gov.sp.pcsp.launcher

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SttRefinementTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun replacementKeepsExactOriginalIncludingManualEditsAcrossRetries() {
        val original = "  relato\neditado "
        val edit = RefinementEdit(original)
        assertNull(edit.accept(" ", original, false))
        assertNull(edit.accept("resposta", original, true))
        assertNull(edit.accept("atrasada", "alterado", false))
        assertEquals("novo", edit.accept(" novo ", original, false))
        assertEquals(original, edit.recover)
        assertEquals(original, RefinementEdit("novo", edit.recover).recover)
    }

    @Test fun localSelectionNeverInvokesRemoteEvenWhenUnavailable() {
        assertThrows(IllegalStateException::class.java) {
            refinementRoute(LocalAsrCatalog.TAGARELA_ID, { error("não instalado") }, { fail("rede") })
        }
        assertEquals("rest", refinementRoute("rest", { "local" }, { it }, confirmedId = "rest"))
        assertThrows(IllegalStateException::class.java) {
            refinementRoute("outro", { "local" }, { it }, confirmedId = "rest")
        }
    }

    @Test fun remoteRefinementCannotUploadWithoutConfirmation() {
        var sent = false
        assertThrows(IllegalStateException::class.java) {
            refinementRoute("servidor", { fail("local") }, { sent = true })
        }
        assertFalse(sent)
    }

    @Test fun closingScreenKeepsAudioUntilLastReadEnds() {
        val audio = RedMicAudio(temp.root)
        audio.append(shortArrayOf(1, 2))
        val file = requireNotNull(audio.finish())
        audio.readRecording { path ->
            audio.close()
            assertTrue(file.exists())
            assertEquals(48, path.readBytes().size)
        }
        assertFalse(file.exists())
    }

    @Test fun onProcessStartOnlyOrphanedOccurrenceRecordingsAreSwept() {
        val orphan = temp.newFile("ocorrencia-123456.wav")
        val unrelated = temp.newFile("ocorrencia-relato.wav")
        RedMicAudio.cleanOrphans(temp.root)
        assertFalse(orphan.exists())
        assertTrue(unrelated.exists())
    }

    @Test fun occurrenceStarStartsHiddenBelowRedMic() {
        val layout = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(java.io.File("src/main/res/layout/activity_remote_stt_occurrence.xml"))
        val buttons = layout.getElementsByTagName("ImageButton")
        fun button(id: String) = (0 until buttons.length).map { buttons.item(it) as org.w3c.dom.Element }
            .single { it.getAttribute("android:id") == "@+id/$id" }
        val mic = button("button_live_mic_stop")
        val star = button("button_refine_recording")
        assertEquals("gone", star.getAttribute("android:visibility"))
        assertTrue(mic.compareDocumentPosition(star).toInt() and 4 != 0)
    }

    @Test fun redCaptureProducesOneSealedWavIgnoringPauseAndUnusedBytes() {
        val audio = RedMicAudio(temp.root)
        audio.append(shortArrayOf(0x1234, -1))
        audio.append(byteArrayOf(9, 9), 2, paused = true)
        audio.append(byteArrayOf(1, 2, 3, 4), 2, paused = false)
        val wav = requireNotNull(audio.finish())
        audio.append(shortArrayOf(99))
        val data = ByteBuffer.wrap(wav.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16000, data.getInt(24))
        assertEquals(6, data.getInt(40))
        assertArrayEquals(byteArrayOf(52,18,-1,-1,1,2), data.array().drop(44).toByteArray())
        audio.close()
        assertFalse(wav.exists())
        assertNull(audio.finish())
    }
}
