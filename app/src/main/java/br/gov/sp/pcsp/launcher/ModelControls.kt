package br.gov.sp.pcsp.launcher

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.widget.Button
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.TextView
import kotlin.math.roundToInt

/** Controles compactos dos modelos, com realce de seleção e área de toque independente da fonte. */
internal fun Button.styleModelButton() {
    val density = resources.displayMetrics.density
    fun dp(value: Int) = (value * density).roundToInt()
    val states = arrayOf(
        intArrayOf(-android.R.attr.state_enabled),
        intArrayOf(android.R.attr.state_checked),
        intArrayOf(android.R.attr.state_focused),
        intArrayOf()
    )
    fun colors(disabled: Int, active: Int, normal: Int) =
        ColorStateList(states, intArrayOf(disabled, active, active, normal))
    val check = this is CompoundButton
    val shape = GradientDrawable().apply {
        cornerRadius = dp(8).toFloat()
        color = colors(0xff121a20.toInt(), 0xff123944.toInt(), 0xff10232e.toInt())
        setStroke(dp(1), colors(0xff28343b.toInt(), 0xff5edaf2.toInt(), 0xff305362.toInt()))
    }
    backgroundTintList = null
    stateListAnimator = null
    elevation = 0f
    background = RippleDrawable(ColorStateList.valueOf(0x335edaf2), shape, null)
    setTextColor(colors(0xff919fa7.toInt(), 0xffbcf6ff.toInt(), 0xffedfaff.toInt()))
    if (this is CompoundButton) buttonTintList = ColorStateList.valueOf(0xff5edaf2.toInt())
    isAllCaps = false
    includeFontPadding = false
    textSize = if (check) 11f else 12f
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    letterSpacing = 0f
    minWidth = 0
    minimumWidth = 0
    minHeight = dp(32)
    minimumHeight = dp(32)
    setPaddingRelative(dp(if (check) 4 else 10), dp(4), dp(10), dp(4))
}

/** O Spinner conserva foco, seleção e seta nativos; o texto pode quebrar antes de CPU/NPU. */
internal fun modelSpinnerAdapter(activity: android.app.Activity, labels: List<String>): ArrayAdapter<String> =
    object : ArrayAdapter<String>(activity, android.R.layout.simple_spinner_item, labels) {
        private val unit = activity.resources.displayMetrics.density

        private fun row(position: Int, recycled: View?, popup: Boolean): TextView {
            val view = recycled as? TextView ?: TextView(activity).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = (34 * unit).roundToInt()
                includeFontPadding = false
                val hInset = (10 * unit).roundToInt()
                val vInset = (5 * unit).roundToInt()
                setPaddingRelative(hInset, vInset, hInset, vInset)
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            view.text = getItem(position)
            view.setTextColor(if (popup) 0xffedfaff.toInt() else 0xffbcf6ff.toInt())
            view.background = GradientDrawable().apply {
                cornerRadius = (if (popup) 0f else 8f) * unit
                setColor(if (popup) 0xff10232e.toInt() else 0xff123944.toInt())
                setStroke(unit.roundToInt(), 0xff305362.toInt())
            }
            return view
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup) =
            row(position, convertView, false)

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup) =
            row(position, convertView, true)
    }
