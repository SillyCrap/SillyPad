package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * The pet playground's toys: a ball and treats, falling with the phone's tilt like the pets do.
 * Grab one to drag it about or flick it; the pets chase the ball and race for the treats.
 * Touches anywhere else go through.
 */
@SuppressLint("ViewConstructor")
class PetToysView(ctx: Context, private val world: PetWorld) : View(ctx) {

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private var lastFrame = 0L
    private var held: Toy? = null
    private var lastX = 0f; private var lastY = 0f; private var lastT = 0L

    private val treatLooks = listOf("🍎", "🥕", "🌽", "🍪", "🍓", "🥬")

    /** Drop a treat from the top of the screen. */
    fun dropTreat() {
        if (width == 0) return
        val r = dp(15f)
        world.toys.add(Toy(Toy.TREAT, r + Math.random().toFloat() * (width - 2 * r), r, r, treatLooks.random()).apply {
            vx = (Math.random().toFloat() - 0.5f) * dp(200f)
        })
        if (world.treats().size > 6) world.treats().first().alive = false
        invalidate()
    }

    /** Throw in the ball (or, if it's already here, give it a kick). */
    fun throwBall() {
        if (width == 0) return
        val b = world.ball() ?: Toy(Toy.BALL, width / 2f, dp(30f), dp(20f), "⚽").also { world.toys.add(it) }
        b.vx = (if (Math.random() < 0.5) -1 else 1) * dp(700f); b.vy = -dp(500f)
        invalidate()
    }

    fun clear() { world.toys.clear(); invalidate() }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); world.attach(); lastFrame = 0L; postInvalidateOnAnimation() }
    override fun onDetachedFromWindow() { world.detach(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        world.stepToys(dt, width.toFloat(), height.toFloat(), dp(230f))
        for (t in world.toys) {
            paint.textSize = t.r * 2f
            c.save()
            c.translate(t.x, t.y)
            if (t.kind == Toy.BALL) c.rotate(Math.toDegrees(t.spin.toDouble()).toFloat())
            val pop = if (now - t.born < 250) (now - t.born) / 250f else 1f       // pops into existence
            c.scale(pop, pop)
            c.drawText(t.look, 0f, t.r * 0.7f, paint)
            c.restore()
        }
        if (world.toys.isNotEmpty() || held != null) postInvalidateOnAnimation()
        else postDelayed({ invalidate() }, 250)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val t = world.toys.filter { it.alive }.minByOrNull { hypot(it.x - e.x, it.y - e.y) }
                    ?.takeIf { hypot(it.x - e.x, it.y - e.y) < it.r * 1.8f } ?: return false
                held = t; t.held = true; t.vx = 0f; t.vy = 0f
                lastX = e.x; lastY = e.y; lastT = e.eventTime
            }
            MotionEvent.ACTION_MOVE -> held?.let { t ->
                val dt = ((e.eventTime - lastT) / 1000f).coerceAtLeast(0.008f)
                t.vx = t.vx * 0.5f + (e.x - lastX) / dt * 0.5f; t.vy = t.vy * 0.5f + (e.y - lastY) / dt * 0.5f
                t.x = e.x; t.y = e.y; lastX = e.x; lastY = e.y; lastT = e.eventTime
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> held?.let { t ->
                t.held = false; held = null
                val cap = dp(3500f); val s = hypot(t.vx, t.vy); if (s > cap) { t.vx *= cap / s; t.vy *= cap / s }   // flick!
            }
        }
        invalidate()
        return true
    }
}
