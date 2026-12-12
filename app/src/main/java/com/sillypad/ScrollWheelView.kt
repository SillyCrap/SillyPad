package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * A mouse scroll wheel along the screen edge (it sits in the strip beside the camera cutout,
 * which is otherwise empty).
 *  - drag up/down   -> scroll, with a light tick per notch
 *  - tap            -> wheel click (middle click)
 *  - press and hold -> hold the wheel button (pan in browsers, CAD, Blender…)
 * Its grip lines roll as you scroll, and skip the camera hole.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class ScrollWheelView(ctx: Context, private val hid: HidController, private val scheme: Scheme) : View(ctx) {

    var scrollSpeed = 1f
    /** The camera hole in this view's coordinates (no grip lines drawn there), or null. */
    var hole: RectF? = null
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val slop = 8 * d
    private val spacing = 11 * d
    private val step get() = 16 * d / scrollSpeed.coerceAtLeast(0.1f)

    private var lastY = 0f
    private var travel = 0f
    private var downAt = 0L
    private var accum = 0f
    private var roll = 0f                 // grip-line offset, so the wheel visibly turns
    private var held = false
    private var touching = false

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grip = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val rect = RectF()

    private val hold = Runnable {
        if (travel < slop) {
            held = true
            hid.mouseButton(2, true)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            invalidate()
        }
    }

    override fun onDraw(c: Canvas) {
        val inset = 3 * d
        rect.set(inset, inset, width - inset, height - inset)
        bg.color = when {
            held -> scheme.keyDown
            touching -> scheme.key
            else -> scheme.surface
        }
        c.drawRoundRect(rect, width / 2f, width / 2f, bg)

        // Grip lines, rolling with the scroll; they fade toward the ends like a curved wheel.
        grip.strokeWidth = 2.2f * d
        val cx = width / 2f
        val half = width * 0.28f
        val h = hole
        var y = rect.top + 10 * d + ((roll % spacing) + spacing) % spacing
        while (y < rect.bottom - 10 * d) {
            val edge = minOf(y - rect.top, rect.bottom - y) / (height / 2f)          // 0 at the ends, 1 mid
            val inHole = h != null && y > h.top - 6 * d && y < h.bottom + 6 * d
            if (!inHole) {
                grip.color = (scheme.text and 0x00FFFFFF) or ((40 + 150 * edge.coerceIn(0f, 1f)).toInt() shl 24)
                c.drawLine(cx - half, y, cx + half, y, grip)
            }
            y += spacing
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestUnbufferedDispatch(e)
                lastY = e.y; travel = 0f; accum = 0f; held = false; touching = true
                downAt = SystemClock.uptimeMillis()
                postDelayed(hold, 450)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = e.y - lastY
                lastY = e.y
                travel += abs(dy)
                if (travel >= slop) removeCallbacks(hold)
                accum += dy; roll += dy
                val ticks = (accum / step).toInt()
                if (ticks != 0) {
                    hid.scroll(-ticks, 0)                // finger down = wheel rolled toward you = scroll down
                    accum -= ticks * step
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                if (held) hid.mouseButton(2, false)
                else if (e.actionMasked == MotionEvent.ACTION_UP && travel < slop &&
                    SystemClock.uptimeMillis() - downAt < 350) {
                    hid.click(2)                         // wheel click
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                held = false; touching = false
                invalidate()
            }
        }
        return true
    }
}
