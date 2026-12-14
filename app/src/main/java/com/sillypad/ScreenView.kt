package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View

/**
 * Second screen: shows the PC window's picture as large as fits, and turns touches on it into
 * mouse clicks and drags on the PC (stylus taps in a DS emulator).
 */
@SuppressLint("ViewConstructor")
class ScreenView(ctx: Context, private val scheme: Scheme) : View(ctx) {

    var link: ScreenLink? = null
    private var frame: Bitmap? = null
    var status: String = "Connecting to your PC…"
        set(v) { field = v; invalidate() }

    /** Smooth scaling for photos and UI; off = crisp pixels (retro games). */
    var smooth = false
        set(v) { field = v; paint.isFilterBitmap = v; invalidate() }

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { isFilterBitmap = false }
    private val dst = RectF()
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = scheme.text; textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
    }
    private val frameBg = Paint().apply { color = 0xFF000000.toInt() }
    private var down = false

    fun show(bmp: Bitmap) { frame = bmp; invalidate() }

    fun clear() { frame = null; invalidate() }

    override fun onDraw(c: Canvas) {
        val f = frame
        if (f == null || f.isRecycled) {
            val w = (width * 0.8f).toInt().coerceAtLeast(100)
            val layout = StaticLayout.Builder.obtain(status, 0, status.length, text, w)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).build()
            c.save(); c.translate((width - w) / 2f, (height - layout.height) / 2f); layout.draw(c); c.restore()
            return
        }
        // Fit the picture, centred, keeping its shape.
        val s = minOf(width / f.width.toFloat(), height / f.height.toFloat())
        val w = f.width * s; val h = f.height * s
        dst.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        c.drawRect(dst, frameBg)
        c.drawBitmap(f, null, dst, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val l = link ?: return false
        if (frame == null || dst.width() <= 0) return true
        val nx = (e.x - dst.left) / dst.width(); val ny = (e.y - dst.top) / dst.height()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (nx !in 0f..1f || ny !in 0f..1f) return true          // outside the picture
                down = true; l.touch(ScreenLink.TOUCH_DOWN, nx, ny)
                performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            }
            MotionEvent.ACTION_MOVE -> if (down) l.touch(ScreenLink.TOUCH_MOVE, nx, ny)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (down) { down = false; l.touch(ScreenLink.TOUCH_UP, nx, ny) }
        }
        return true
    }
}
