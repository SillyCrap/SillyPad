package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Trackpad. Clicking is kept simple:
 *  - tap                  -> left click
 *  - press and hold still -> right click (phone buzzes)
 *  - Left / Right bars on either side of the pad (under your thumbs) -> hold to drag
 *  - 2-finger drag        -> scroll        - 2-finger tap -> right click
 *  - pinch                -> zoom (Ctrl + scroll, like a laptop trackpad)
 */
@SuppressLint("ViewConstructor")
class TouchpadView(ctx: Context, private val hid: HidController, private val scheme: Scheme) : View(ctx) {

    var sensitivity = DEFAULT_SPEED
    /** Pointer acceleration: 0 off, 1 low, 2 medium, 3 high. */
    var accel = 2
    var scrollSpeed = 1f
    var naturalScroll = true

    private val density = resources.displayMetrics.density
    private val tapSlop = 10 * density
    private val scrollStep get() = 18 * density / scrollSpeed.coerceAtLeast(0.1f)
    private val tapMs = 300L          // a relaxed tap still counts as a click
    private val holdMs = 450L

    private var downTime = 0L
    private var maxPointers = 0
    private var travel = 0f
    private var lastX = 0f; private var lastY = 0f
    private var remX = 0f; private var remY = 0f
    private var scrollAccY = 0f; private var scrollAccX = 0f
    private var longPressFired = false

    // Two fingers: decide between scrolling and pinching from how they move.
    private var twoMode = 0                       // 0 = not decided yet, 1 = scroll, 2 = pinch (zoom)
    private var startDist = 0f; private var lastDist = 0f
    private var twoTravel = 0f; private var pinchAcc = 0f
    private var pinched = false                   // a pinch is never a two-finger tap
    private val pinchStep = 40 * density          // finger spread per zoom step

    private fun dist(e: MotionEvent) = if (e.pointerCount < 2) 0f else hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))

    private fun endPinch() {
        if (twoMode == 2) hid.keyUp(KeyMap.LCTRL)
        twoMode = 0
    }

    private val longPress = Runnable {
        if (maxPointers == 1 && travel < tapSlop) {
            longPressFired = true
            hid.click(1)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = (scheme.text and 0x00FFFFFF) or 0x55000000; textAlign = Paint.Align.CENTER; textSize = 13 * density
    }

    init {
        background = GradientDrawable().apply { setColor(scheme.pad); cornerRadius = 14 * density }
    }

    // ---- animations: a ripple where the finger lands, a fading trail while it moves
    private class Ripple(val x: Float, val y: Float, val t: Long)
    private val ripples = ArrayList<Ripple>()
    private val trail = java.util.ArrayDeque<FloatArray>()           // x, y, time
    private val fxPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun addRipple(x: Float, y: Float) {
        if (!Fx.on) return
        if (ripples.size > 6) ripples.removeAt(0)
        ripples += Ripple(x, y, SystemClock.uptimeMillis()); postInvalidateOnAnimation()
    }

    private fun addTrail(x: Float, y: Float) {
        if (!Fx.full) return
        trail.addLast(floatArrayOf(x, y, SystemClock.uptimeMillis().toFloat()))
        while (trail.size > 24) trail.removeFirst()
        postInvalidateOnAnimation()
    }

    private fun drawFx(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val rippleMs = if (Fx.full) 420f else 260f
        val it = ripples.iterator()
        while (it.hasNext()) {
            val r = it.next(); val t = (now - r.t) / rippleMs
            if (t >= 1f) { it.remove(); continue }
            fxPaint.style = Paint.Style.STROKE; fxPaint.strokeWidth = 2.5f * density * (1f - t)
            fxPaint.color = (scheme.accent and 0x00FFFFFF) or (((1f - t) * 180).toInt() shl 24)
            c.drawCircle(r.x, r.y, (10 + 46 * t) * density, fxPaint)
        }
        while (trail.isNotEmpty() && now - trail.first()[2] > 260) trail.removeFirst()
        fxPaint.style = Paint.Style.FILL
        for (p in trail) {
            val a = 1f - (now - p[2]) / 260f
            fxPaint.color = (scheme.accent and 0x00FFFFFF) or ((a * 90).toInt().coerceIn(0, 255) shl 24)
            c.drawCircle(p[0], p[1], 7 * density * a, fxPaint)
        }
        if (ripples.isNotEmpty() || trail.isNotEmpty()) postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawFx(canvas)
        val cx = width / 2f; var y = height / 2f - 10 * density
        for (line in listOf("tap = left click  ·  hold = right click", "2 fingers = scroll  ·  pinch = zoom")) {
            canvas.drawText(line, cx, y, hintPaint); y += 20 * density
        }
    }

    private fun centroid(e: MotionEvent, skip: Int = -1): Pair<Float, Float>? {
        var x = 0f; var y = 0f; var n = 0
        for (i in 0 until e.pointerCount) if (i != skip) { x += e.getX(i); y += e.getY(i); n++ }
        return if (n == 0) null else Pair(x / n, y / n)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestUnbufferedDispatch(e)   // deliver moves immediately, not once per frame
                downTime = SystemClock.uptimeMillis(); maxPointers = 1; travel = 0f; pinched = false; twoMode = 0
                addRipple(e.x, e.y)
                lastX = e.x; lastY = e.y; remX = 0f; remY = 0f; longPressFired = false
                postDelayed(longPress, holdMs)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                    maxPointers = maxOf(maxPointers, e.pointerCount); removeCallbacks(longPress)
                    if (e.pointerCount == 2) {
                        endPinch(); startDist = dist(e); lastDist = startDist; twoTravel = 0f; pinchAcc = 0f
                    }
                } else if (e.pointerCount - 1 < 2) endPinch()      // back to one finger
                // Re-anchor so the centroid jump isn't treated as movement.
                val skip = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
                centroid(e, skip)?.let { lastX = it.first; lastY = it.second }
                scrollAccX = 0f; scrollAccY = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                val (x, y) = centroid(e) ?: return true
                val dx = x - lastX; val dy = y - lastY
                lastX = x; lastY = y
                travel += hypot(dx, dy)
                if (travel >= tapSlop) removeCallbacks(longPress)
                if (e.pointerCount >= 2 && twoMode != 1) {
                    val dNow = dist(e)
                    twoTravel += hypot(dx, dy)
                    if (twoMode == 0) {
                        val spread = abs(dNow - startDist)
                        if (spread > 28 * density && spread > twoTravel * 1.2f) {
                            twoMode = 2; pinched = true; hid.keyDown(KeyMap.LCTRL)
                        } else if (twoTravel > 16 * density) twoMode = 1
                    }
                    if (twoMode == 2) {
                        pinchAcc += dNow - lastDist
                        val steps = (pinchAcc / pinchStep).toInt()
                        if (steps != 0) { hid.scroll(steps, 0); pinchAcc -= steps * pinchStep }   // apart = zoom in
                    }
                    lastDist = dNow
                }
                if (e.pointerCount >= 2 && twoMode == 1) {
                    scrollAccY += dy; scrollAccX += dx
                    val step = scrollStep
                    val ty = (scrollAccY / step).toInt(); val tx = (scrollAccX / step).toInt()
                    if (ty != 0 || tx != 0) {
                        scrollAccY -= ty * step; scrollAccX -= tx * step
                        // Natural: content follows the fingers (like a phone). Classic: the opposite (like a mouse wheel).
                        val dir = if (naturalScroll) 1 else -1
                        hid.scroll(ty * dir, -tx * dir)
                    }
                } else if (e.pointerCount == 1 && !longPressFired) {
                    // Pointer acceleration: faster swipes travel further.
                    val speed = hypot(dx, dy) / density
                    val k = floatArrayOf(0f, 0.03f, 0.06f, 0.11f)[accel.coerceIn(0, 3)]
                    val gain = sensitivity * (1f + k * speed).pow(1.15f).coerceAtMost(4f)
                    remX += dx / density * gain; remY += dy / density * gain
                    val ix = remX.toInt(); val iy = remY.toInt()
                    if (ix != 0 || iy != 0) { hid.mouseMove(ix, iy); remX -= ix; remY -= iy }
                    addTrail(e.x, e.y)                                 // drawn after the move was sent
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                endPinch()
                val isTap = e.actionMasked == MotionEvent.ACTION_UP && !longPressFired && !pinched &&
                    SystemClock.uptimeMillis() - downTime < tapMs && travel < tapSlop
                if (isTap) when (maxPointers) {
                    1 -> hid.click(0)
                    2 -> hid.click(1)
                    else -> hid.click(2)
                }
            }
        }
        return true
    }
}

/** Tall Left/Right mouse button beside the pad. Press = down, release = up, so you can drag. */
@SuppressLint("ClickableViewAccessibility", "ViewConstructor")
class ClickBar(ctx: Context, label: String, private val button: Int, private val hid: HidController, scheme: Scheme)
    : TextView(ctx) {
    private val bg = GradientDrawable().apply { setColor(scheme.surface); cornerRadius = 14 * resources.displayMetrics.density }
    init {
        text = label; gravity = Gravity.CENTER; setTextColor(scheme.text); textSize = 13f
        background = bg
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    hid.mouseButton(button, true)   // input first, cosmetics after
                    bg.setColor(scheme.keyDown)
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { hid.mouseButton(button, false); bg.setColor(scheme.surface) }
            }
            true
        }
    }
}
