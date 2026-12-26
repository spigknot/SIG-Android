package br.gov.sp.pcsp.launcher

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

/** Lista de ferramentas do aplicativo. */

class ToolsActivity : AppCompatActivity() {
    private lateinit var buttonClearCache: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keepContentInsideSystemBars()
        setContentView(R.layout.activity_tools)

        buttonClearCache = findViewById(R.id.button_clear_cache)
        buttonClearCache.setOnClickListener { clearTemporaryCache() }
        updateCacheButton()

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.button_calculator).setOnClickListener {
            startActivity(Intent(this, CalculatorToolsActivity::class.java))
        }
        findViewById<View>(R.id.button_ffmpeg).setOnClickListener {
            startActivity(Intent(this, FfmpegActivity::class.java))
        }
        // INT-5 §5 — a página antiga do Whisper (WhisperActivity) saiu de
        // Ferramentas; o Whisper do produto vive nos seletores das Configurações,
        // nas telas de modelos/rotas e nas ferramentas Transcrição/Ocorrência.
        findViewById<View>(R.id.button_remote_stt).setOnClickListener {
            startActivity(Intent(this, RemoteSttActivity::class.java).putExtra(RemoteSttActivity.EXTRA_MODE, "occurrence"))
        }
        findViewById<View>(R.id.button_granite).setOnClickListener {
            startActivity(Intent(this, GraniteActivity::class.java))
        }
        findViewById<View>(R.id.button_transcription).setOnClickListener {
            startActivity(Intent(this, RemoteSttActivity::class.java).putExtra(RemoteSttActivity.EXTRA_MODE, "transcription"))
        }
        findViewById<View>(R.id.button_texto).setOnClickListener {
            startActivity(Intent(this, TextoActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        if (::buttonClearCache.isInitialized) updateCacheButton()
    }

    private fun clearTemporaryCache() {
        buttonClearCache.isEnabled = false
        buttonClearCache.text = "Limpando..."
        Thread {
            val removed = AppCacheManager.clearAll(this)
            runOnUiThread {
                buttonClearCache.isEnabled = true
                updateCacheButton()
                Toast.makeText(this, "Cache limpo: ${formatBytes(removed)} removidos", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun updateCacheButton() {
        Thread {
            val size = AppCacheManager.cacheSize(this)
            runOnUiThread {
                buttonClearCache.text = "Cache: ${formatBytes(size)}"
            }
        }.start()
    }

    private fun formatBytes(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return if (unit == 0) {
            "${bytes}B"
        } else {
            String.format(Locale.US, "%.1f%s", value, units[unit])
        }
    }
}
