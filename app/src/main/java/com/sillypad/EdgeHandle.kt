package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * The only always-visible piece of menu UI: a slim pill on the screen edge.
 *  - tap or swipe inward          -> open the menu drawer
 *  - drag up/down                 -> slide it along the edge
 *  - long-press, then drag        -> move it anywhere; it snaps to the nearest side
 * The pill lights up in the accent color while a PC is connected.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class EdgeHandle(
    ctx: Context,
    private val scheme: Scheme,
    var side: Int,          // 0 = left, 1 = right
    var yFrac: Float,
    private val onOpen: () -> Unit,
    private val onMoved: (side: Int, yFrac: Float) -> Unit,
) : View(ctx) {

    var connected = false
        set(v) { field = v; invalidate() }

    private val density = resources.displayMetrics.density
    private val slop = 8 * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pill = RectF()

    private var downRawX = 0f; private var downRawY = 0f
    private var startX = 0f; private var startY = 0f
    private var freeMove = false; private var sliding = false; private var opened = false

    private val longPress = Runnable {
        freeMove = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
    }

    /** Put the handle where it was saved. Call after the parent has been laid out. */
    fun place() {
        val p = parent as? View ?: return
        if (p.width == 0) return
        x = if (side == 0) p.paddingLeft.toFloat() else (p.width - p.paddingRight - width).toFloat()
        y = p.paddingTop + yFrac.coerceIn(0f, 1f) * (p.height - p.paddingTop - p.paddingBottom - height)
    }

    override fun onDraw(canvas: Canvas) {
        val w = 6 * density
        val inset = 10 * density
        val left = if (side == 0) 3 * density else width - 3 * density - w
        pill.set(left, inset, left + w, height - inset)
        paint.color = when {
            freeMove -> scheme.keyDown
            connected -> scheme.accent
            else -> (scheme.text and 0x00FFFFFF) or 0x66000000
        }
        canvas.drawRoundRect(pill, w / 2, w / 2, paint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val p = parent as? View ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = e.rawX; downRawY = e.rawY; startX = x; startY = y
                freeMove = false; sliding = false; opened = false
                postDelayed(longPress, 400)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - downRawX; val dy = e.rawY - downRawY
                if (abs(dx) > slop || abs(dy) > slop) removeCallbacks(longPress)
                when {
                    freeMove -> {
                        x = (startX + dx).coerceIn(0f, (p.width - width).toFloat())
                        y = (startY + dy).coerceIn(0f, (p.height - height).toFloat())
                    }
                    opened -> {}
                    sliding || (abs(dy) > slop && abs(dy) > abs(dx)) -> {
                        sliding = true
                        y = (startY + dy).coerceIn(0f, (p.height - height).toFloat())
                    }
                    (if (side == 0) dx else -dx) > 24 * density -> { opened = true; onOpen() }  // swipe inward
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                val moved = abs(e.rawX - downRawX) > slop || abs(e.rawY - downRawY) > slop
                if (freeMove || sliding) {
                    if (freeMove) side = if (x + width / 2f < p.width / 2f) 0 else 1
                    yFrac = if (p.height > height) y / (p.height - height) else 0.5f
                    freeMove = false
                    place(); invalidate()
                    onMoved(side, yFrac)
                } else if (!opened && !moved && e.actionMasked == MotionEvent.ACTION_UP) {
                    onOpen()
                }
            }
        }
        return true
    }
}
