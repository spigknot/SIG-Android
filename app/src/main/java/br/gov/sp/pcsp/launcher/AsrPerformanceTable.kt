package br.gov.sp.pcsp.launcher

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/** Um único quadro rolável por rodada. Agrupar por rota deixa espaço para números mesmo em retrato. */
internal class AsrPerformanceTable(context: Context, summary: String) : ScrollView(context) {
    private val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val pt = Locale.forLanguageTag("pt-BR")
    private val millis = NumberFormat.getIntegerInstance(pt)
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()

    init {
        setBackgroundColor(0xff09151e.toInt())
        setPadding(dp(12), dp(10), dp(12), dp(10))
        addView(rows)
        rows.addView(label(summary, false))
        rows.addView(
            label(
                "1º token: tempo até o primeiro texto disponível. No Whisper em streaming, a coluna " +
                    "diz Bloco de 20 s (custo do bloco). A linha verde indica as threads sugeridas para cada modelo.",
                false,
            )
        )
    }

    private fun label(value: String, strong: Boolean) = TextView(context).apply {
        text = value
        textSize = if (strong) 13f else 12f
        setTextColor(if (strong) 0xffa6f3ff.toInt() else 0xffcbdbe4.toInt())
        if (strong) setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(4), dp(if (strong) 14 else 4), dp(4), dp(5))
    }

    fun section(modelId: String) {
        sectionTitle(LocalAsrCatalog.titleFor(modelId))
    }

    /**
     * INT-4B §5.3 — seção com título próprio (modelo + rota + data do teste).
     *
     * INT-5 §2.3 — [thirdColumn] troca o rótulo da 3ª coluna: no streaming do
     * Whisper o valor é o custo do bloco de 20 s ("Bloco de 20 s"); nos demais
     * modelos continua "1º token".
     */
    fun sectionTitle(title: String, thirdColumn: String = BenchmarkTableText.FIRST_TOKEN_COLUMN) {
        rows.addView(label(title, true))
        line("Threads", "Velocidade", thirdColumn, header = true)
    }

    /** Aviso da seção (ex.: resultado incompleto por limite de tempo/térmica). */
    fun note(text: String) {
        rows.addView(label(text, false))
    }

    fun point(threads: Int, speed: Double, firstMs: Double?, recommended: Boolean, error: String?) {
        line(
            threads.toString(),
            when {
                error != null -> "Falha"
                speed > 0 && speed.isFinite() -> String.format(pt, "%.2fx", speed)
                else -> "—"
            },
            firstMs?.takeIf { it.isFinite() && it >= 0 }?.let { "${millis.format(it)} ms" } ?: "—",
            highlighted = recommended
        )
        if (!error.isNullOrBlank()) rows.addView(label(error, false))
    }

    private fun line(vararg cells: String, header: Boolean = false, highlighted: Boolean = false) {
        val stripe = when {
            header -> 0xff1a3443
            highlighted -> 0xff103d35
            rows.childCount % 2 == 0 -> 0xff10232e
            else -> 0xff0c1d27
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(stripe.toInt())
        }
        cells.forEachIndexed { index, value ->
            row.addView(TextView(context).apply {
                text = value
                gravity = if (index == 0) Gravity.CENTER else Gravity.END or Gravity.CENTER_VERTICAL
                textSize = if (header) 11f else 12f
                setTextColor(if (highlighted) 0xff85f5c7.toInt() else 0xffedfaff.toInt())
                if (highlighted || header) setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(4), dp(7), dp(6), dp(7))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, if (index == 0) 0.8f else 1.1f))
        }
        rows.addView(row)
    }
}
