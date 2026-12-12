package br.gov.sp.pcsp.launcher

import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercita os dois botões de Ocorrência com PCM verificado, sem abrir AudioRecord. */
@RunWith(AndroidJUnit4::class)
class LocalAsrMicReplayTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext

    private fun await(message: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 180000
        while (!predicate() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        assertTrue(message, predicate())
    }

    @Test fun redReplay() = replay(true)
    @Test fun whiteReplay() = replay(false)

    private fun replay(red: Boolean) {
        check(app.packageName.endsWith(".asracceptance"))
        val catalog = LocalAsrHost.manifest(app)
        val fixture = LocalAsrSmokeFixture.requireFixture(app, catalog)
        val samples = LocalAsrPcm.readWav(fixture).samples.let { it.copyOf(it.size - 17) }
        val installer = LocalAsrHost.installer(app)
        check(installer.packageInstalled(if (red) "nemotron-560ms" else "tagarela", catalog))
        val previous = LocalAsrSettings.readStateRaw()
        try {
            LocalAsrSettings.setRestId(if (red) TranscriptionModelStore.SERVER_NAME else LocalAsrCatalog.TAGARELA_ID)
            LocalAsrSettings.setStreamId(if (red) LocalAsrCatalog.N560_ID else TranscriptionModelStore.SERVER_NAME)
            val activity = inst.startActivitySync(Intent(app, RemoteSttActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(RemoteSttActivity.EXTRA_MODE, RemoteSttActivity.MODE_OCCURRENCE)) as RemoteSttActivity
            try {
                val mic = if (red) R.id.button_live_mic_stop else R.id.button_recording_action
                fun click(id: Int) {
                    val name = activity.resources.getResourceEntryName(id)
                    await("Controle indisponível: $name") {
                        var ready = false
                        inst.runOnMainSync {
                            val view = activity.findViewById<View>(id)
                            ready = view.isShown && view.isEnabled
                        }
                        ready
                    }
                    inst.runOnMainSync { assertTrue(name, activity.findViewById<View>(id).performClick()) }
                }
                fun text(id: Int): String {
                    var value = ""
                    inst.runOnMainSync { value = activity.findViewById<TextView>(id).text.toString() }
                    return value
                }
                inst.runOnMainSync { activity.injectLocalReplay(samples) }
                val confirmReplacement = red && text(R.id.live_transcript_text).isNotBlank()
                click(mic)
                if (confirmReplacement) {
                    val device = androidx.test.uiautomator.UiDevice.getInstance(inst)
                    val by = androidx.test.uiautomator.By.text("Deseja sobrescrever?")
                    check(device.wait(androidx.test.uiautomator.Until.hasObject(by), 5000))
                    checkNotNull(device.findObject(androidx.test.uiautomator.By.res("android", "button1"))).click()
                }
                await("PCM não chegou ao produtor") { activity.replaySamples >= 22400 }
                click(R.id.button_live_mic_test)
                SystemClock.sleep(200)
                val paused = activity.replaySamples
                val timer = text(R.id.recording_timer)
                SystemClock.sleep(350)
                assertEquals(paused, activity.replaySamples)
                assertEquals(timer, text(R.id.recording_timer))
                click(R.id.button_live_mic_test)
                await("Cauda curta descartada") { activity.replaySamples == samples.size }
                assertNotEquals(timer, text(R.id.recording_timer))
                click(mic)
                await("Sem resultado definitivo") { activity.replayFinals == 1 }
                inst.waitForIdleSync()
                assertTrue(text(R.id.live_transcript_text).isNotBlank())
                assertEquals(1, activity.replayFinals)
                if (red) {
                    check(installer.packageInstalled("tagarela", catalog))
                    LocalAsrSettings.setRestId(LocalAsrCatalog.TAGARELA_ID)
                    val original = "Texto editado antes da estrela"
                    inst.runOnMainSync { activity.findViewById<TextView>(R.id.live_transcript_text).text = original }
                    await("Estrela não apareceu") {
                        var visible = false
                        inst.runOnMainSync { visible = activity.findViewById<View>(R.id.button_refine_recording).isShown }
                        visible
                    }
                    click(R.id.button_refine_recording)
                    await("Refinamento não substituiu o texto") {
                        text(R.id.live_transcript_text).let { it.isNotBlank() && it != original }
                    }
                    inst.runOnMainSync { activity.findViewById<TextView>(R.id.live_transcript_text).text = "" }
                    click(R.id.button_recover_transcript)
                    assertEquals(original, text(R.id.live_transcript_text))
                } else inst.runOnMainSync {
                    assertTrue(!activity.findViewById<View>(R.id.button_refine_recording).isShown)
                }
            } finally { inst.runOnMainSync { activity.finish() } }
        } finally {
            LocalAsrSettings.setRestId(previous.restId)
            LocalAsrSettings.setStreamId(previous.streamId)
        }
    }
}
