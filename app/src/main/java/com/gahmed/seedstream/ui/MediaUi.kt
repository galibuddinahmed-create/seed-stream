package com.gahmed.seedstream.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.gahmed.seedstream.R
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The building blocks of the poster screens. */

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun View.tappable(borderless: Boolean = false, onClick: () -> Unit) {
    val attr = if (borderless) android.R.attr.selectableItemBackgroundBorderless else android.R.attr.selectableItemBackground
    val value = TypedValue()
    if (context.theme.resolveAttribute(attr, value, true) && value.resourceId != 0) {
        foreground = context.getDrawable(value.resourceId)
    }
    isClickable = true
    setOnClickListener { onClick() }
}

fun Context.icon(res: Int, tint: Int = color(R.color.text)): ImageView = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(tint)
    scaleType = ImageView.ScaleType.FIT_CENTER
}

fun Context.iconButton(res: Int, description: String, tint: Int = color(R.color.text), onClick: () -> Unit): ImageView =
    icon(res, tint).apply {
        val pad = dp(12)
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        contentDescription = description
        tappable(borderless = true, onClick = onClick)
    }

fun Context.oneLine(text: CharSequence, sizeSp: Float = 14f, bold: Boolean = false, dim: Boolean = false): TextView =
    label(text, sizeSp, bold, dim).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

/** An icon with words: the big Play button and the buttons beside it. */
fun Context.pillButton(res: Int, text: String, fill: Int, ink: Int, onClick: () -> Unit): LinearLayout =
    horizontal().apply {
        gravity = Gravity.CENTER
        background = rounded(fill, 6)
        minimumHeight = dp(46)
        setPadding(dp(16), 0, dp(18), 0)
        addView(icon(res, ink), LinearLayout.LayoutParams(dp(22), dp(22)))
        addView(
            oneLine(text, 15f, bold = true).apply {
                setTextColor(ink)
                setPadding(dp(8), 0, 0, 0)
            },
            LinearLayout.LayoutParams(WRAP, WRAP),
        )
        contentDescription = text
        tappable(onClick = onClick)
    }

fun Context.chip(text: String, selected: Boolean, onClick: () -> Unit): TextView =
    label(text, 14f, bold = selected).apply {
        gravity = Gravity.CENTER
        minHeight = dp(38)
        setPadding(dp(16), 0, dp(16), 0)
        background = rounded(color(if (selected) R.color.accent else R.color.raised), 19)
        if (selected) setTextColor(0xFFFFFFFF.toInt())
        tappable(onClick = onClick)
    }

/**
 * A picture in a rounded frame. Until it loads, or when there isn't one, the frame shows
 * [caption] on a colour of its own, so no poster is ever blank.
 */
fun Context.artFrame(source: String?, seed: String, caption: String, widthPx: Int, radiusDp: Int = 6): FrameLayout =
    FrameLayout(this).apply {
        background = Artwork.placeholder(seed, dp(radiusDp).toFloat())
        clipToOutline = true
        if (caption.isNotEmpty()) {
            addView(
                label(caption, 14f, bold = true).apply {
                    gravity = Gravity.CENTER
                    maxLines = 4
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                },
                FrameLayout.LayoutParams(MATCH, MATCH),
            )
        }
        val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
        Artwork.load(image, source, widthPx)
    }

/** The thin "how much you've watched" line along the bottom of a picture. */
fun Context.watchedLine(fraction: Float): LinearLayout = horizontal().apply {
    setBackgroundColor(0x80FFFFFF.toInt())
    val done = fraction.coerceIn(0f, 1f)
    addView(View(context).apply { setBackgroundColor(color(R.color.accent)) }, LinearLayout.LayoutParams(0, MATCH, done))
    addView(View(context), LinearLayout.LayoutParams(0, MATCH, 1f - done))
}

/** Fades a wide picture into the page under it. */
fun Context.scrim(): View = View(this).apply {
    val page = color(R.color.background)
    val clear = page and 0x00FFFFFF
    background = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(clear or 0x99000000.toInt(), clear, clear or 0x66000000, clear or 0xE6000000.toInt(), page),
    )
}

private val shortDate = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

/** "2026-12-03T…" -> a date, or null. */
fun dateOf(iso: String?): LocalDate? = try {
    iso?.takeIf { it.length >= 10 }?.let { LocalDate.parse(it.substring(0, 10)) }
} catch (e: Exception) {
    null
}

fun LocalDate.shortText(): String = format(shortDate)
