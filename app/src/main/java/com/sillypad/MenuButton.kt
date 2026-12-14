package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.sin

/**
 * The menu button, in the strip under the scroll wheel: "☰ Menu" with a status dot
 * (green = PC connected). Until the menu has been opened once it softly glows.
 */
@SuppressLint("ViewConstructor")
class MenuButton(ctx: Context, private val scheme: Scheme) : View(ctx) {

    var connected = false
        set(v) { field = v; invalidate() }
    var hint = false
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val rect = RectF()

    init {
        isClickable = true; isFocusable = false
        contentDescription = "Menu"
    }

    override fun onDraw(c: Canvas) {
        val inset = 3 * d
        rect.set(inset, inset, width - inset, height - inset)
        val r = 14 * d
        paint.color = if (isPressed) scheme.keyDown else scheme.surface
        c.drawRoundRect(rect, r, r, paint)
        if (hint) {                                                     // soft accent glow until found
            val pulse = 0.5f + 0.5f * sin(SystemClock.uptimeMillis() / 260.0).toFloat()
            paint.color = (scheme.accent and 0x00FFFFFF) or ((70 + 110 * pulse).toInt() shl 24)
            c.drawRoundRect(rect, r, r, paint)
            postInvalidateOnAnimation()
        }
        // ☰ lines
        paint.color = if (hint) scheme.text else scheme.accent
        val cx = width / 2f; val top = rect.centerY() - 12 * d
        val lw = minOf(18 * d, rect.width() * 0.5f); val lh = 2.4f * d
        for (i in 0..2) {
            val y = top + i * 6 * d
            c.drawRoundRect(cx - lw / 2, y - lh / 2, cx + lw / 2, y + lh / 2, lh / 2, lh / 2, paint)
        }
        // "MENU" label and status dot
        label.color = scheme.text; label.textSize = 9.5f * d; label.letterSpacing = 0.08f
        c.drawText("MENU", cx, rect.centerY() + 15 * d, label)
        paint.color = if (connected) Color.rgb(70, 200, 110) else (scheme.text and 0x00FFFFFF) or 0x55000000
        c.drawCircle(rect.right - 8 * d, rect.top + 8 * d, 3.2f * d, paint)
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed); invalidate()
    }
}
