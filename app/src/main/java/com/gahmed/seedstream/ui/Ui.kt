package com.gahmed.seedstream.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.gahmed.seedstream.R

/** Small helpers for building the screens in code. */

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun Context.toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

fun Context.color(id: Int): Int = getColor(id)

/** Android 15+ draws every app behind the status and navigation bars: pad the content. */
fun View.padForSystemBars() {
    if (Build.VERSION.SDK_INT < 35) return
    val left = paddingLeft
    val top = paddingTop
    val right = paddingRight
    val bottom = paddingBottom
    setOnApplyWindowInsetsListener { view, insets ->
        val bars = insets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
        )
        view.setPadding(left + bars.left, top + bars.top, right + bars.right, bottom + bars.bottom)
        insets
    }
    requestApplyInsets()
}

fun Context.vertical(paddingDp: Int = 0): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    val p = dp(paddingDp)
    setPadding(p, p, p, p)
}

fun Context.horizontal(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
}

fun Context.label(
    text: CharSequence = "",
    sizeSp: Float = 15f,
    bold: Boolean = false,
    dim: Boolean = false,
): TextView = TextView(this).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(color(if (dim) R.color.text_dim else R.color.text))
    if (bold) setTypeface(typeface, Typeface.BOLD)
}

fun Context.heading(text: String): TextView = label(text, 26f, bold = true)

fun Context.section(text: String): TextView = label(text, 18f, bold = true).apply {
    setPadding(0, dp(22), 0, dp(8))
}

/** A filled button in the app's blue. */
fun Context.primaryButton(text: String, onClick: () -> Unit): Button =
    Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(0xFFFFFFFF.toInt())
        background = rounded(color(R.color.accent), 10)
        setPadding(dp(16), 0, dp(16), 0)
        setOnClickListener { onClick() }
    }

/** A flat text button, for secondary actions. */
fun Context.flatButton(text: String, onClick: () -> Unit): Button =
    Button(this, null, 0, android.R.style.Widget_Material_Button_Borderless_Colored).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

fun Context.rounded(fill: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(radiusDp).toFloat()
}

/** A rounded dark card to put rows in. */
fun Context.card(): LinearLayout = vertical(14).apply {
    background = rounded(color(R.color.card), 12)
}

fun matchWrap(topMarginPx: Int = 0) = LinearLayout.LayoutParams(
    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
).apply { topMargin = topMarginPx }

fun weighted(weight: Float = 1f) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
