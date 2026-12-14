package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The anime power-up cut-scene: a white flash, concentration lines rushing in, a diagonal slash band, the
 * pet's face slamming in with a glint in its eye, and the power's name crashing onto the screen. About two
 * and a half seconds; tap to skip. Calls [onDone] once, then the power starts.
 */
@SuppressLint("ViewConstructor")
class PowerCutsceneView(ctx: Context, private val power: PowerUp, private val petName: String, portraitRes: Int,
                        private val faceRight: Boolean, private val onDone: () -> Unit) : View(ctx) {

    companion object { const val LENGTH = 2500L }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private val start = SystemClock.uptimeMillis()
    private var finished = false
    private val face: Bitmap? = runCatching { BitmapFactory.decodeResource(resources, portraitRes) }.getOrNull()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD_ITALIC); textAlign = Paint.Align.CENTER }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = text.typeface; textAlign = Paint.Align.CENTER; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; color = Color.BLACK
    }
    private val rnd = java.util.Random(power.ordinal * 31L + petName.length)
    private val rays = FloatArray(90) { rnd.nextFloat() }                     // the concentration lines' angles and widths

    init { isClickable = true; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP && SystemClock.uptimeMillis() - start > 500) finish()   // tap to skip
        return true
    }

    private fun finish() {
        if (finished) return
        finished = true
        (parent as? android.view.ViewGroup)?.removeView(this)
        onDone()
    }

    private fun ease(t: Float) = 1 - (1 - t) * (1 - t) * (1 - t)
    /** A springy overshoot: 0 -> past 1 -> 1. */
    private fun pop(t: Float) = if (t >= 1f) 1f else 1f + 2.4f * (t - 1) * (t - 1) * (t - 1) + 1.4f * (t - 1) * (t - 1)

    override fun onDraw(c: Canvas) {
        val ms = SystemClock.uptimeMillis() - start
        if (ms > LENGTH) { post { finish() }; return }
        val t = ms / 1000f
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w * 0.5f; val cy = h * 0.5f
        val shake = if (ms in 650..900) dp(6f) * sin(t * 90f) else 0f          // the title lands: the screen shakes
        c.save(); c.translate(shake, -shake * 0.6f)

        // 1. background: the power's colours, sweeping
        fill.shader = LinearGradient(0f, 0f, w, h, power.color, power.color2, Shader.TileMode.CLAMP)
        c.drawRect(-dp(20f), -dp(20f), w + dp(20f), h + dp(20f), fill); fill.shader = null

        // 2. concentration lines rushing in towards the middle, flickering
        val reach = max(w, h)
        for (i in rays.indices) {
            val a = (i / rays.size.toFloat()) * 2 * PI.toFloat() + rays[i] * 0.05f
            val flick = ((ms / 50 + i * 7) % 5 == 0L)
            if (flick) continue
            val inner = reach * (0.28f + 0.12f * rays[(i + 3) % rays.size]) * (1.2f - 0.2f * ease(min(1f, t / 0.5f)))
            val wd = 0.008f + 0.02f * rays[(i + 1) % rays.size]
            val p = Path().apply {
                moveTo(cx + cos(a) * inner, cy + sin(a) * inner)
                lineTo(cx + cos(a - wd) * reach, cy + sin(a - wd) * reach)
                lineTo(cx + cos(a + wd) * reach, cy + sin(a + wd) * reach); close()
            }
            fill.color = Color.WHITE; fill.alpha = 150 + (rays[(i + 2) % rays.size] * 100).toInt()
            c.drawPath(p, fill)
        }

        // 3. a dark diagonal slash band, sliding in
        val band = ease(min(1f, max(0f, (t - 0.1f) / 0.35f)))
        if (band > 0.02f) {
        c.save(); c.rotate(-12f, cx, cy)
        fill.color = Color.argb(225, 20, 16, 30)
        val bh = h * 0.42f
        c.drawRect(cx - w * band, cy - bh / 2, cx + w * band, cy + bh / 2, fill)
        line.color = power.color2; line.strokeWidth = dp(5f)
        c.drawLine(cx - w * band, cy - bh / 2, cx + w * band, cy - bh / 2, line)
        c.drawLine(cx - w * band, cy + bh / 2, cx + w * band, cy + bh / 2, line)
        c.restore()
        }

        // 4. the face: slams in from the side, with a slow push-in and a glint in the eye
        face?.let { f ->
            val k = pop(min(1f, max(0f, (t - 0.25f) / 0.35f)))
            val fh = h * 0.62f * (1f + 0.06f * t)
            val fw = fh * f.width / f.height
            val fromLeft = faceRight
            val x0 = if (fromLeft) -fw else w
            val x1 = if (fromLeft) w * 0.05f else w * 0.95f - fw
            val fx = x0 + (x1 - x0) * k
            c.save()
            if (!faceRight) { c.scale(-1f, 1f, fx + fw / 2, 0f) }
            c.drawBitmap(f, null, android.graphics.RectF(fx, cy - fh * 0.55f, fx + fw, cy + fh * 0.45f), bmp)
            c.restore()
            if (t in 0.75f..1.4f) {                                           // ✦ the glint
                val g = sin(PI.toFloat() * (t - 0.75f) / 0.65f)
                val gx = fx + fw * (if (faceRight) 0.62f else 0.38f); val gy = cy - fh * 0.22f
                fill.color = Color.WHITE; fill.alpha = (255 * g).toInt()
                val r = dp(26f) * g
                c.drawPath(Path().apply {
                    moveTo(gx, gy - r); lineTo(gx + r * 0.18f, gy - r * 0.18f); lineTo(gx + r, gy); lineTo(gx + r * 0.18f, gy + r * 0.18f)
                    lineTo(gx, gy + r); lineTo(gx - r * 0.18f, gy + r * 0.18f); lineTo(gx - r, gy); lineTo(gx - r * 0.18f, gy - r * 0.18f); close()
                }, fill)
            }
        }

        // 5. the words: the Japanese first, then the power's name crashes in (big, then settles)
        val tx = if (faceRight) w * 0.66f else w * 0.34f
        if (t > 0.45f) {
            val a = min(1f, (t - 0.45f) / 0.15f)
            text.textSize = dp(22f); outline.textSize = dp(22f); outline.strokeWidth = dp(5f)
            text.color = power.color2; text.alpha = (255 * a).toInt(); outline.alpha = (255 * a).toInt()
            c.drawText(power.jp, tx, cy - h * 0.13f, outline); c.drawText(power.jp, tx, cy - h * 0.13f, text)
        }
        if (t > 0.6f) {
            val k = min(1f, (t - 0.6f) / 0.18f)
            val size = dp(40f) * (2.2f - 1.2f * ease(k)) * min(1f, w / dp(560f) * 1.1f)
            text.textSize = size; outline.textSize = size; outline.strokeWidth = size * 0.16f
            text.color = Color.WHITE; text.alpha = 255; outline.alpha = 255
            c.save(); c.rotate(-6f, tx, cy)
            c.drawText(power.title, tx, cy + size * 0.35f, outline)
            text.shader = LinearGradient(0f, cy - size * 0.6f, 0f, cy + size * 0.4f, Color.WHITE, power.color2, Shader.TileMode.CLAMP)
            c.drawText(power.title, tx, cy + size * 0.35f, text); text.shader = null
            c.restore()
            text.textSize = dp(16f); outline.textSize = dp(16f); outline.strokeWidth = dp(4f)
            c.drawText(petName.uppercase(), tx, cy + h * 0.17f, outline); c.drawText(petName.uppercase(), tx, cy + h * 0.17f, text)
        }
        c.restore()

        // 6. white flashes: on the way in, as the title lands, and the wipe out
        val flash = when {
            ms < 160 -> 1f - ms / 160f
            ms in 600..760 -> 0.55f * (1f - (ms - 600) / 160f)
            ms > LENGTH - 260 -> (ms - (LENGTH - 260)) / 260f
            else -> 0f
        }
        if (flash > 0f) { fill.color = Color.WHITE; fill.alpha = (255 * flash).toInt(); c.drawRect(0f, 0f, w, h, fill) }
        postInvalidateOnAnimation()
    }
}
