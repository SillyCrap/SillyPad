package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Full-screen, touch-transparent effects layer drawn over everything:
 *  - emoji bubbles that pop in where you tap, drift upward, wobble, then pop
 *  - a glowing, sparking border while the controller is rumbling
 *    (left edge = big/left motor, right edge = small/right motor)
 * Only animates while something is on screen, so it costs nothing when idle.
 */
@SuppressLint("ViewConstructor")
class EffectsView(ctx: Context, private val scheme: Scheme) : View(ctx) {

    /** Emojis to spawn on tap; empty = bubbles off. Bitmaps are pre-rendered here, off the tap path. */
    var emojis: List<String> = emptyList()
        set(v) { field = v; v.forEach { emojiBitmap(it) } }

    /** Rumble/bass glow strength (0.2x – 2x), from the Glow strength slider. */
    var glowStrength = 1f
    /** The rumble glow's colour (null: the colour scheme's accent). */
    var glowColor: Int? = null

    /** Bubble size multiplier (0.4x – 3x), from the Bubble size slider. */
    var bubbleScale = 1f

    private val d = resources.displayMetrics.density
    private val rnd = Random(SystemClock.uptimeMillis())

    // ---------------------------------------------------------------- particles

    private class Bubble(val bmp: Bitmap, val x0: Float, val y0: Float, val born: Long, val lifeMs: Long,
                         val drift: Float, val phase: Float, val size: Float) {
        var burst = false
    }

    private class Spark(var x: Float, var y: Float, val vx: Float, val vy: Float,
                        val born: Long, val lifeMs: Long, val r: Float)

    private val bubbles = ArrayList<Bubble>()
    private val sparks = ArrayList<Spark>()
    private val emojiCache = HashMap<String, Bitmap>()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glow = Paint()
    private val dst = android.graphics.RectF()

    // ---------------------------------------------------------------- rumble state

    private var targetL = 0f; private var targetR = 0f
    private var curL = 0f; private var curR = 0f
    private var rumbleUntil = 0L
    private var lastFrame = 0L
    private var running = false

    // Touches always pass straight through to the touchpad/keyboard underneath.
    @SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(event: MotionEvent?) = false

    private fun kick() {
        if (running) return
        running = true; lastFrame = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    private fun emojiBitmap(e: String): Bitmap = emojiCache.getOrPut(e) {
        val px = (96 * d).toInt()          // drawn large once, so big bubbles stay sharp
        val b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = px * 0.78f; textAlign = Paint.Align.CENTER }
        Canvas(b).drawText(e, px / 2f, px / 2f - (p.descent() + p.ascent()) / 2, p)
        b
    }

    /** A finger touched down at (x, y). */
    fun tap(x: Float, y: Float) {
        if (emojis.isEmpty()) return
        spawn(x, y, emojis)
    }

    /** A sample bubble (for the size slider), even when tap bubbles are off. */
    fun sample(x: Float, y: Float, from: List<String>) = spawn(x, y, emojis.ifEmpty { from })

    private fun spawn(x: Float, y: Float, from: List<String>) {
        if (bubbles.size >= 30) bubbles.removeAt(0)
        val size = (30 + rnd.nextFloat() * 18) * d * bubbleScale
        bubbles += Bubble(emojiBitmap(from.random(rnd)), x, y, SystemClock.uptimeMillis(),
            (1500 + rnd.nextInt(900)).toLong(), (45 + rnd.nextFloat() * 45) * d, rnd.nextFloat() * 6.28f, size)
        kick()
    }

    /** Rumble strength 0..1 for the big (left) and small (right) motors. 0,0 = stop. */
    // ---- bass rumble: follows the music quickly (no long hold like game rumble)
    private var bassTarget = 0f
    private var bassAt = 0L

    /** Bass level 0..1 from the PC. */
    fun bass(level: Float) {
        bassTarget = level.coerceIn(0f, 1f); bassAt = SystemClock.uptimeMillis()
        if (bassTarget > 0f) kick()
    }

    // ---- connection shimmer: a band of light sweeping across the screen
    private var shimmerAt = 0L
    private val shimmerMs = 900L

    fun shimmer() {
        if (!Fx.full) return
        shimmerAt = SystemClock.uptimeMillis(); kick()
    }

    fun rumble(left: Float, right: Float) {
        targetL = left.coerceIn(0f, 1f); targetR = right.coerceIn(0f, 1f)
        rumbleUntil = SystemClock.uptimeMillis() + 5000   // safety: never glow forever
        kick()
    }

    // ---------------------------------------------------------------- drawing

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrame) / 1000f).coerceIn(0f, 0.05f)
        lastFrame = now

        if (now > rumbleUntil) { targetL = 0f; targetR = 0f }
        if (now - bassAt > 160) bassTarget = 0f                        // bass stopped arriving: fade out
        val wantL = maxOf(targetL, bassTarget); val wantR = maxOf(targetR, bassTarget)
        val ease = (dt * 14f).coerceAtMost(1f)
        // fast attack, a little slower release, so bass hits punch and then breathe
        curL += (wantL - curL) * (if (wantL > curL) ease else ease * 0.6f)
        curR += (wantR - curR) * (if (wantR > curR) ease else ease * 0.6f)
        if (curL < 0.005f) curL = 0f; if (curR < 0.005f) curR = 0f

        drawGlow(canvas, now, dt)
        drawShimmer(canvas, now)
        drawSparks(canvas, now, dt)
        drawBubbles(canvas, now)

        if (bubbles.isNotEmpty() || sparks.isNotEmpty() || curL > 0f || curR > 0f || targetL > 0f || targetR > 0f ||
            bassTarget > 0f || now - shimmerAt < shimmerMs)
            postInvalidateOnAnimation()
        else running = false
    }

    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun drawShimmer(c: Canvas, now: Long) {
        val t = (now - shimmerAt).toFloat() / shimmerMs
        if (t < 0f || t >= 1f) return
        val w = width.toFloat(); val h = height.toFloat()
        val e = 1f - (1f - t) * (1f - t)                                 // ease out
        val x = -w * 0.4f + e * w * 1.8f                                   // band travels left to right
        val band = w * 0.22f
        val a = (1f - t) * 0.55f
        shimmerPaint.shader = LinearGradient(x - band, 0f, x + band, h * 0.35f,
            intArrayOf(accentA(0f), whiteA(a), accentA(0f)), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, shimmerPaint)
        shimmerPaint.shader = null
    }

    private fun accentA(a: Float) = ((glowColor ?: scheme.accent) and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)
    private fun whiteA(a: Float) = 0x00FFFFFF or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)

    private fun drawGlow(c: Canvas, now: Long, dt: Float) {
        if (curL <= 0f && curR <= 0f) return
        val w = width.toFloat(); val h = height.toFloat()
        val buzz = 0.82f + 0.18f * sin(now * 0.045f)   // fast shimmer, feels like vibration
        val l = (curL * buzz * glowStrength).coerceAtMost(1f); val r = (curR * buzz * glowStrength).coerceAtMost(1f)
        val depthL = (16 + 22 * curL) * d; val depthR = (16 + 22 * curR) * d

        fun strip(x0: Float, y0: Float, x1: Float, y1: Float, gx0: Float, gy0: Float, gx1: Float, gy1: Float, a: Float) {
            if (a <= 0f) return
            glow.shader = LinearGradient(gx0, gy0, gx1, gy1, accentA(a * 0.85f), accentA(0f), Shader.TileMode.CLAMP)
            c.drawRect(x0, y0, x1, y1, glow)
        }
        strip(0f, 0f, depthL, h, 0f, 0f, depthL, 0f, l)                 // left edge
        strip(w - depthR, 0f, w, h, w, 0f, w - depthR, 0f, r)           // right edge
        strip(0f, 0f, w / 2, depthL, 0f, 0f, 0f, depthL, l)             // top, left half
        strip(w / 2, 0f, w, depthR, 0f, 0f, 0f, depthR, r)              // top, right half
        strip(0f, h - depthL, w / 2, h, 0f, h, 0f, h - depthL, l)       // bottom, left half
        strip(w / 2, h - depthR, w, h, 0f, h, 0f, h - depthR, r)        // bottom, right half
        glow.shader = null

        // Thin bright rim
        ring.strokeWidth = 2 * d
        ring.color = whiteA(maxOf(l, r) * 0.55f)
        c.drawRect(d, d, w - d, h - d, ring)

        // Spawn sparks along each half of the border, more when rumbling harder
        spawnBorderSparks(curL, true, dt, now)
        spawnBorderSparks(curR, false, dt, now)
    }

    private fun spawnBorderSparks(level: Float, left: Boolean, dt: Float, now: Long) {
        if (level <= 0f || sparks.size > 220) return
        var n = level * dt * 90f
        while (n > 0f) {
            if (n < 1f && rnd.nextFloat() > n) break
            n -= 1f
            val w = width.toFloat(); val h = height.toFloat()
            val speed = (40 + rnd.nextFloat() * 110) * d
            val tang = (rnd.nextFloat() - 0.5f) * 80 * d
            when (rnd.nextInt(3)) {
                0 -> { // side edge
                    val x = if (left) 0f else w; val dir = if (left) 1f else -1f
                    sparks += Spark(x, rnd.nextFloat() * h, dir * speed, tang, now, life(), radius())
                }
                1 -> { // top half
                    val x = if (left) rnd.nextFloat() * w / 2 else w / 2 + rnd.nextFloat() * w / 2
                    sparks += Spark(x, 0f, tang, speed, now, life(), radius())
                }
                else -> { // bottom half
                    val x = if (left) rnd.nextFloat() * w / 2 else w / 2 + rnd.nextFloat() * w / 2
                    sparks += Spark(x, h, tang, -speed, now, life(), radius())
                }
            }
        }
    }

    private fun life() = (250 + rnd.nextInt(350)).toLong()
    private fun radius() = (1.2f + rnd.nextFloat() * 1.8f) * d

    private fun drawSparks(c: Canvas, now: Long, dt: Float) {
        val it = sparks.iterator()
        while (it.hasNext()) {
            val s = it.next()
            val t = (now - s.born).toFloat() / s.lifeMs
            if (t >= 1f) { it.remove(); continue }
            s.x += s.vx * dt; s.y += s.vy * dt
            val a = 1f - t
            paint.color = accentA(a * 0.5f); c.drawCircle(s.x, s.y, s.r * 2.4f, paint)  // soft halo
            paint.color = whiteA(a); c.drawCircle(s.x, s.y, s.r, paint)                 // bright core
        }
    }

    private fun easeOutBack(x: Float): Float {
        val c1 = 1.9f; val c3 = c1 + 1
        val k = x - 1
        return 1 + c3 * k * k * k + c1 * k * k
    }

    private fun drawBubbles(c: Canvas, now: Long) {
        val it = bubbles.iterator()
        while (it.hasNext()) {
            val b = it.next()
            val age = (now - b.born) / 1000f
            val t = (now - b.born).toFloat() / b.lifeMs
            if (t >= 1f) { it.remove(); continue }

            var scale = 1f; var alpha = 1f
            when {
                t < 0.14f -> scale = easeOutBack(t / 0.14f)          // pop in with a little overshoot
                t > 0.86f -> {                                        // pop out: swell + fade + burst
                    val k = (t - 0.86f) / 0.14f
                    scale = 1f + 0.55f * k; alpha = 1f - k
                    if (!b.burst) { b.burst = true; popBurst(b, age, now) }
                }
            }
            val x = b.x0 + sin(age * 2.6f + b.phase) * 10 * d
            val y = b.y0 - b.drift * age
            val rot = sin(age * 2.1f + b.phase) * 12f
            val r = b.size * 0.62f * scale

            // The bubble: faint fill, rim, and a highlight
            paint.color = whiteA(0.10f * alpha); c.drawCircle(x, y, r, paint)
            ring.strokeWidth = 1.4f * d; ring.color = whiteA(0.40f * alpha); c.drawCircle(x, y, r, ring)
            paint.color = whiteA(0.55f * alpha); c.drawCircle(x - r * 0.38f, y - r * 0.42f, r * 0.13f, paint)

            // The emoji inside
            c.save()
            c.translate(x, y); c.rotate(rot); c.scale(scale, scale)
            bmpPaint.alpha = (alpha * 255).toInt()
            val half = b.size / 2
            dst.set(-half, -half, half, half)
            c.drawBitmap(b.bmp, null, dst, bmpPaint)
            c.restore()
        }
    }

    private fun popBurst(b: Bubble, age: Float, now: Long) {
        val x = b.x0 + sin(age * 2.6f + b.phase) * 10 * d
        val y = b.y0 - b.drift * age
        repeat(8) { i ->
            val ang = (i / 8f) * 2 * PI.toFloat() + rnd.nextFloat() * 0.4f
            val sp = (60 + rnd.nextFloat() * 60) * d
            sparks += Spark(x + cos(ang) * b.size * 0.4f, y + sin(ang) * b.size * 0.4f,
                cos(ang) * sp, sin(ang) * sp, now, (220 + rnd.nextInt(160)).toLong(), 1.3f * d)
        }
    }
}
