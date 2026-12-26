package br.gov.sp.pcsp.launcher

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/** Exercita a rota real do microfone vermelho com áudio PCM de fixture e sem captação ambiental. */
class WhisperOrtLiveMicTest {
    @Test fun entregaTextoAntesDeParar() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("whisper", Context.MODE_PRIVATE)
        val before = prefs.all
        val wav = instrumentation.context.assets.open("probe.wav").use { it.readBytes() }
        val pcm = (WhisperOrtWav.ler(wav) as WhisperOrtWav.Leitura.Pcm).amostras
        val closed = AtomicBoolean(false)
        val source = object : LivePcmSource {
            private var cursor = 0
            override fun read(buffer: ByteArray): Int {
                if (closed.get()) return -1
                val count = minOf(buffer.size / 2, 320)
                repeat(count) { i ->
                    val sample = if (cursor < pcm.size) (pcm[cursor] * 32768).toInt() else 0
                    cursor++
                    buffer[2 * i] = sample.toByte()
                    buffer[2 * i + 1] = (sample shr 8).toByte()
                }
                SystemClock.sleep(20)
                return count * 2
            }
            override fun close() { closed.set(true) }
        }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            instrumentation.uiAutomation.grantRuntimePermission(ctx.packageName, Manifest.permission.RECORD_AUDIO)
        }
        try {
            prefs.edit().putBoolean("whisper_engine_cpp", false).putString("ort_hardware", "CPU")
                .remove("vad_mode").commit()
            val intent = Intent(ctx, WhisperActivity::class.java).putExtra("labModelLabel", "tiny")
            ActivityScenario.launch<WhisperActivity>(intent).use { scenario ->
                var original = ""
                fun call(activity: WhisperActivity, name: String, source: LivePcmSource? = null) {
                    val method = if (source == null) WhisperActivity::class.java.getDeclaredMethod(name)
                    else WhisperActivity::class.java.getDeclaredMethod(name, LivePcmSource::class.java)
                    method.isAccessible = true
                    if (source == null) method.invoke(activity) else method.invoke(activity, source)
                }
                scenario.onActivity {
                    original = it.findViewById<TextView>(R.id.live_transcript_text).text.toString()
                    call(it, "startLiveMicTranscription", source)
                }
                val deadline = SystemClock.elapsedRealtime() + 90_000
                var text = ""
                var status = ""
                try {
                    while (SystemClock.elapsedRealtime() < deadline) {
                        scenario.onActivity {
                            text = it.findViewById<TextView>(R.id.live_transcript_text).text.toString()
                            status = it.findViewById<TextView>(R.id.status).text.toString()
                        }
                        if (text.isNotBlank() && text != original) break
                        SystemClock.sleep(250)
                    }
                    assertTrue("Esperava texto durante a captura; status=$status", text.isNotBlank() && text != original && !closed.get())
                } finally {
                    scenario.onActivity { call(it, "stopLiveMicTranscription") }
                    val stopDeadline = SystemClock.elapsedRealtime() + 30_000
                    while (!closed.get() && SystemClock.elapsedRealtime() < stopDeadline) SystemClock.sleep(100)
                }
                assertTrue("stop deve fechar a fonte", closed.get())
            }
        } finally {
            source.close()
            prefs.edit().apply {
                for (key in listOf("whisper_engine_cpp", "ort_hardware", "vad_mode")) when (val value = before[key]) {
                    is Boolean -> putBoolean(key, value)
                    is String -> putString(key, value)
                    else -> remove(key)
                }
            }.commit()
        }
    }
}
