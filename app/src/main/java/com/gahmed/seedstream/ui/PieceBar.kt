package com.gahmed.seedstream.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** A thin bar under the seek bar showing which parts of the video are already downloaded. */
class PieceBar(context: Context) : View(context) {

    var parts: BooleanArray = BooleanArray(0)
        set(value) {
            field = value
            invalidate()
        }

    private val background = Paint().apply { color = 0x33FFFFFF }
    private val downloaded = Paint().apply { color = 0xCC7FB0FF.toInt() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, background)
        val n = parts.size
        if (n == 0) return
        val step = w / n
        var i = 0
        while (i < n) {
            if (!parts[i]) {
                i++
                continue
            }
            var j = i
            while (j < n && parts[j]) j++
            canvas.drawRect(i * step, 0f, j * step, h, downloaded)
            i = j
        }
    }
}
