package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/**
 * A full on-screen Xbox-style controller (used by the Gaming layout). Fully multi-touch:
 *  - two analog sticks (drag from the center; double-tap and hold for L3/R3)
 *  - D-pad you can slide your thumb across (diagonals included)
 *  - A / B / X / Y, LB / RB, LT / RT, View / Guide / Menu
 * It feeds the same virtual gamepad as a real controller (through the InputRouter).
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class VirtualControllerView(ctx: Context, private val router: InputRouter, private val scheme: Scheme) : View(ctx) {

    private val d = resources.displayMetrics.density

    // ---------------------------------------------------------------- controls

    private sealed class Control
    private class Btn(val pad: Int, val label: String, val color: Int?, val round: Boolean) : Control() {
        val r = RectF()
    }
    private class Stick(val left: Boolean) : Control() {
        var cx = 0f; var cy = 0f; var radius = 0f
        var kx = 0f; var ky = 0f            // knob offset, -1..1
        val click = StickClickGesture()
    }
    private class DPad : Control() {
        var cx = 0f; var cy = 0f; var size = 0f
        val held = mutableSetOf<Int>()
    }

    private val a = Btn(Pad.A, "A", Color.rgb(61, 190, 74), true)
    private val b = Btn(Pad.B, "B", Color.rgb(224, 72, 72), true)
    private val x = Btn(Pad.X, "X", Color.rgb(58, 134, 240), true)
    private val y = Btn(Pad.Y, "Y", Color.rgb(240, 192, 48), true)
    private val lb = Btn(Pad.LB, "LB", null, false)
    private val rb = Btn(Pad.RB, "RB", null, false)
    private val lt = Btn(Pad.LT, "LT", null, false)
    private val rt = Btn(Pad.RT, "RT", null, false)
    private val view = Btn(Pad.BACK, "View", null, true)
    private val menu = Btn(Pad.START, "Menu", null, true)
    private val guide = Btn(Pad.GUIDE, "Guide", null, true)
    private val buttons = listOf(a, b, x, y, lb, rb, lt, rt, view, menu, guide)
    private val leftStick = Stick(true)
    private val rightStick = Stick(false)
    private val dpad = DPad()

    // pointer id -> what it's holding
    private val held = HashMap<Int, Control>()
    private val pressed = HashMap<Btn, Int>()                  // button -> number of fingers on it
    var editing = false
        set(value) {
            if (value && !field) reset()
            field = value
        }

    // ---------------------------------------------------------------- layout (Xbox arrangement)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (ow > 0 && oh > 0 && (w != ow || h != oh)) reset()
        val m = min(w, h).toFloat()
        fun rect(btn: Btn, l: Float, t: Float, r: Float, bt: Float) = btn.r.set(l * w, t * h, r * w, bt * h)
        fun circle(btn: Btn, fx: Float, fy: Float, rad: Float) = btn.r.set(fx * w - rad, fy * h - rad, fx * w + rad, fy * h + rad)
        rect(lt, 0.02f, 0.03f, 0.21f, 0.17f); rect(lb, 0.02f, 0.20f, 0.21f, 0.32f)
        rect(rt, 0.79f, 0.03f, 0.98f, 0.17f); rect(rb, 0.79f, 0.20f, 0.98f, 0.32f)
        leftStick.apply { cx = 0.15f * w; cy = 0.62f * h; radius = m * 0.19f }
        rightStick.apply { cx = 0.63f * w; cy = 0.76f * h; radius = m * 0.17f }
        dpad.apply { cx = 0.37f * w; cy = 0.76f * h; size = m * 0.30f }
        val fx = 0.85f; val fy = 0.58f; val sp = m * 0.15f; val br = m * 0.085f
        circle(a, fx, fy + sp / h, br); circle(b, fx + sp / w, fy, br)
        circle(x, fx - sp / w, fy, br); circle(y, fx, fy - sp / h, br)
        val cr = m * 0.06f
        circle(view, 0.42f, 0.24f, cr); circle(menu, 0.58f, 0.24f, cr); circle(guide, 0.50f, 0.12f, cr * 1.1f)
    }

    // ---------------------------------------------------------------- drawing

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }

    private fun alpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    // ---- animations: a ring flashes out of a pressed button; sticks leave a short glow trail
    private val flashAt = HashMap<Btn, Long>()
    private val trails = HashMap<Stick, java.util.ArrayDeque<FloatArray>>()   // x, y, time
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private fun drawFx(c: Canvas): Boolean {
        val now = SystemClock.uptimeMillis()
        var busy = false
        val it = flashAt.entries.iterator()
        while (it.hasNext()) {
            val (btn, t0) = it.next()
            val t = (now - t0) / 300f
            if (t >= 1f || !Fx.on) { it.remove(); continue }
            val r = btn.r
            ring.strokeWidth = 3 * d * (1f - t)
            ring.color = alpha(btn.color ?: scheme.accent, ((1f - t) * 200).toInt())
            c.drawCircle(r.centerX(), r.centerY(), maxOf(r.width(), r.height()) / 2 * (1f + 0.45f * t), ring)
            busy = true
        }
        for ((s, pts) in trails) {
            while (pts.isNotEmpty() && now - pts.first()[2] > 220) pts.removeFirst()
            for (p in pts) {
                val a = 1f - (now - p[2]) / 220f
                fill.color = alpha(scheme.accent, (a * 70).toInt().coerceIn(0, 255))
                c.drawCircle(p[0], p[1], s.radius * 0.42f * (0.6f + 0.4f * a), fill)
            }
            if (pts.isNotEmpty()) busy = true
        }
        return busy
    }

    override fun onDraw(c: Canvas) {
        // Sticks: base, then a knob that follows the thumb
        for (s in listOf(leftStick, rightStick)) {
            fill.color = scheme.surface; c.drawCircle(s.cx, s.cy, s.radius, fill)
            fill.color = alpha(scheme.text, 30); c.drawCircle(s.cx, s.cy, s.radius * 0.62f, fill)
            fill.color = if (s in held.values) scheme.keyDown else scheme.key
            c.drawCircle(s.cx + s.kx * s.radius * 0.55f, s.cy + s.ky * s.radius * 0.55f, s.radius * 0.42f, fill)
            text.color = alpha(scheme.text, 140); text.textSize = s.radius * 0.18f
            if (s.click.clicked) {
                ring.color = scheme.accent; ring.strokeWidth = 3 * d
                c.drawCircle(s.cx + s.kx * s.radius * 0.55f, s.cy + s.ky * s.radius * 0.55f, s.radius * 0.43f, ring)
            }
            c.drawText(if (s.left) "L3" else "R3", s.cx + s.kx * s.radius * 0.55f,
                s.cy + s.ky * s.radius * 0.55f - (text.descent() + text.ascent()) / 2, text)
        }
        // D-pad: a cross; held directions light up
        val dp = dpad; val arm = dp.size / 2; val th = dp.size * 0.34f
        fill.color = scheme.surface
        c.drawRoundRect(dp.cx - arm, dp.cy - th / 2, dp.cx + arm, dp.cy + th / 2, th * 0.2f, th * 0.2f, fill)
        c.drawRoundRect(dp.cx - th / 2, dp.cy - arm, dp.cx + th / 2, dp.cy + arm, th * 0.2f, th * 0.2f, fill)
        fill.color = scheme.keyDown
        if (Pad.UP in dp.held) c.drawRect(dp.cx - th / 2, dp.cy - arm, dp.cx + th / 2, dp.cy - th / 2, fill)
        if (Pad.DOWN in dp.held) c.drawRect(dp.cx - th / 2, dp.cy + th / 2, dp.cx + th / 2, dp.cy + arm, fill)
        if (Pad.LEFT in dp.held) c.drawRect(dp.cx - arm, dp.cy - th / 2, dp.cx - th / 2, dp.cy + th / 2, fill)
        if (Pad.RIGHT in dp.held) c.drawRect(dp.cx + th / 2, dp.cy - th / 2, dp.cx + arm, dp.cy + th / 2, fill)
        // Buttons
        for (btn in buttons) {
            val down = (pressed[btn] ?: 0) > 0
            val base = btn.color ?: scheme.key
            fill.color = if (down) (if (btn.color != null) alpha(base, 255) else scheme.keyDown) else
                (if (btn.color != null) alpha(base, 150) else base)
            val r = btn.r
            if (btn.round) c.drawOval(r, fill) else c.drawRoundRect(r, r.height() * 0.35f, r.height() * 0.35f, fill)
            text.color = if (btn.color != null) Color.WHITE else scheme.text
            text.textSize = r.height() * (if (btn.round && btn.label.length > 1) 0.28f else 0.42f)
            c.drawText(btn.label, r.centerX(), r.centerY() - (text.descent() + text.ascent()) / 2, text)
        }
        if (drawFx(c)) postInvalidateOnAnimation()           // effects on top, after everything
    }

    // ---------------------------------------------------------------- touch

    private fun hit(px: Float, py: Float): Control? {
        // generous hit areas: a finger is bigger than the drawing
        val pad = 10 * d
        for (btn in buttons) {
            val r = btn.r
            if (px >= r.left - pad && px <= r.right + pad && py >= r.top - pad && py <= r.bottom + pad) return btn
        }
        for (s in listOf(leftStick, rightStick)) if (hypot(px - s.cx, py - s.cy) <= s.radius * 1.25f) return s
        if (abs(px - dpad.cx) <= dpad.size * 0.65f && abs(py - dpad.cy) <= dpad.size * 0.65f) return dpad
        return null
    }

    private fun press(btn: Btn) {
        val n = pressed[btn] ?: 0
        pressed[btn] = n + 1
        if (n == 0) {
            router.press(Action.pad(btn.pad)); performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (Fx.on) flashAt[btn] = SystemClock.uptimeMillis()          // after the press was sent
        }
    }

    private fun release(btn: Btn) {
        val n = (pressed[btn] ?: 0) - 1
        if (n <= 0) { pressed.remove(btn); router.release(Action.pad(btn.pad)) } else pressed[btn] = n
    }

    private fun updateStick(s: Stick, px: Float, py: Float) {
        var nx = (px - s.cx) / s.radius; var ny = (py - s.cy) / s.radius
        val len = hypot(nx, ny)
        if (len > 1f) { nx /= len; ny /= len }
        s.kx = nx; s.ky = ny
        router.screenStick(s.left, nx, ny)
        if (Fx.full) trails.getOrPut(s) { java.util.ArrayDeque() }.apply {     // after the stick was sent
            addLast(floatArrayOf(s.cx + nx * s.radius * 0.55f, s.cy + ny * s.radius * 0.55f, SystemClock.uptimeMillis().toFloat()))
            while (size > 14) removeFirst()
        }
    }

    private fun updateDpad(px: Float, py: Float) {
        val dx = px - dpad.cx; val dy = py - dpad.cy
        val want = mutableSetOf<Int>()
        if (hypot(dx, dy) > dpad.size * 0.12f) {                  // small dead zone in the middle
            val ang = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))   // 0 = right, 90 = down
            if (ang in -67.5..67.5) want += Pad.RIGHT
            if (ang > 22.5 && ang < 157.5) want += Pad.DOWN
            if (ang > 112.5 || ang < -112.5) want += Pad.LEFT
            if (ang < -22.5 && ang > -157.5) want += Pad.UP
        }
        (dpad.held - want).forEach { router.release(Action.pad(it)) }
        val added = want - dpad.held
        added.forEach { router.press(Action.pad(it)) }
        if (added.isNotEmpty()) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        dpad.held.clear(); dpad.held.addAll(want)
    }

    private fun clickAction(s: Stick) = Action.pad(if (s.left) Pad.L3 else Pad.R3)

    private fun down(id: Int, px: Float, py: Float, time: Long) {
        val ctl = hit(px, py) ?: return
        // A second finger cannot steal a stick or its click from its owner.
        if ((ctl is Stick || ctl is DPad) && ctl in held.values) return
        held[id] = ctl
        when (ctl) {
            is Btn -> press(ctl)
            is Stick -> {
                val clicked = ctl.click.down(time, (px - ctl.cx) / ctl.radius, (py - ctl.cy) / ctl.radius)
                updateStick(ctl, px, py)
                if (clicked) {
                    router.press(clickAction(ctl))
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
            }
            is DPad -> updateDpad(px, py)
        }
    }

    private fun move(id: Int, px: Float, py: Float) {
        when (val ctl = held[id]) {
            is Stick -> {
                ctl.click.move((px - ctl.cx) / ctl.radius, (py - ctl.cy) / ctl.radius)
                updateStick(ctl, px, py)
            }
            is DPad -> updateDpad(px, py)
            else -> {}
        }
    }

    private fun up(id: Int, px: Float, py: Float, time: Long, cancelled: Boolean = false) {
        when (val ctl = held.remove(id)) {
            is Btn -> release(ctl)
            is Stick -> {
                val release = if (cancelled) ctl.click.reset() else
                    ctl.click.up(time, (px - ctl.cx) / ctl.radius, (py - ctl.cy) / ctl.radius)
                if (release) router.release(clickAction(ctl))
                ctl.kx = 0f; ctl.ky = 0f
                router.screenStick(ctl.left, 0f, 0f)
            }
            is DPad -> { dpad.held.forEach { router.release(Action.pad(it)) }; dpad.held.clear() }
            null -> {}
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (editing) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) requestUnbufferedDispatch(e)
                val i = e.actionIndex
                down(e.getPointerId(i), e.getX(i), e.getY(i), e.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                // A batched drag which returns to centre is still a drag.
                for (h in 0 until e.historySize) for (i in 0 until e.pointerCount) {
                    val ctl = held[e.getPointerId(i)] as? Stick ?: continue
                    ctl.click.move((e.getHistoricalX(i, h) - ctl.cx) / ctl.radius,
                        (e.getHistoricalY(i, h) - ctl.cy) / ctl.radius)
                }
                for (i in 0 until e.pointerCount) move(e.getPointerId(i), e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                // FLAG_CANCELED (0x20) is issued on Android 13+ for palm rejection.
                up(e.getPointerId(i), e.getX(i), e.getY(i), e.eventTime, e.flags and 0x20 != 0)
            }
            MotionEvent.ACTION_CANCEL -> reset()
        }
        invalidate()
        return true
    }

    /** Let go of everything, including primed (but not yet clicked) gestures. */
    fun reset() {
        held.keys.toList().forEach { up(it, 0f, 0f, 0L, cancelled = true) }
        listOf(leftStick, rightStick).forEach { it.click.reset() }
        trails.clear(); flashAt.clear()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        reset()
        super.onDetachedFromWindow()
    }
}
