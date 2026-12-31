package com.vishnu.hdcamera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Grid lines, horizon level and focus ring drawn over the preview. */
class OverlayView(context: Context) : View(context) {
    var grid = 1
        set(v) { field = v; invalidate() }
    var showLevel = true
        set(v) { field = v; invalidate() }
    /** height / width of the picture; 0 = full screen */
    var ratio = 4f / 3f
        set(v) { field = v; invalidate() }
    var roll = 0f
        set(v) { field = v; if (showLevel) invalidate() }

    private var focusX = -1f
    private var focusY = -1f
    private val dp = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp; color = 0x80FFFFFF.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = Color.YELLOW
    }
    private val clearFocus = Runnable { focusX = -1f; invalidate() }

    fun showFocus(x: Float, y: Float) {
        focusX = x; focusY = y
        removeCallbacks(clearFocus)
        postDelayed(clearFocus, 1200)
        invalidate()
    }

    private fun pictureRect(): RectF {
        val w = width.toFloat()
        val h = height.toFloat()
        if (ratio <= 0f) return RectF(0f, 0f, w, h)
        var pw = w
        var ph = w * ratio
        if (ph > h) { ph = h; pw = h / ratio }
        return RectF((w - pw) / 2, (h - ph) / 2, (w + pw) / 2, (h + ph) / 2)
    }

    override fun onDraw(canvas: Canvas) {
        val r = pictureRect()
        val cuts = when (grid) {
            1 -> floatArrayOf(1f / 3, 2f / 3)
            2 -> floatArrayOf(0.25f, 0.5f, 0.75f)
            3 -> floatArrayOf(0.382f, 0.618f)
            else -> floatArrayOf()
        }
        for (c in cuts) {
            canvas.drawLine(r.left + r.width() * c, r.top, r.left + r.width() * c, r.bottom, line)
            canvas.drawLine(r.left, r.top + r.height() * c, r.right, r.top + r.height() * c, line)
        }
        if (showLevel) {
            val level = Paint(line).apply {
                strokeWidth = 2 * dp
                color = if (kotlin.math.abs(roll) < 1f) Color.GREEN else Color.WHITE
            }
            canvas.save()
            canvas.rotate(roll, r.centerX(), r.centerY())
            canvas.drawLine(r.centerX() - 50 * dp, r.centerY(), r.centerX() + 50 * dp, r.centerY(), level)
            canvas.restore()
        }
        if (focusX >= 0) canvas.drawCircle(focusX, focusY, 34 * dp, ring)
    }
}
