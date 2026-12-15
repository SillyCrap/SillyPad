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

    /** A power-up appears, hovering at a height the pets can reach. */
    fun spawnPowerUp(which: PowerUp = PowerUp.entries.random()) {
        if (width == 0 || world.powerUps().isNotEmpty()) return
        val r = dp(22f)
        val floor = height - world.floorInset
        world.toys.add(Toy(Toy.POWER, r * 2 + Math.random().toFloat() * (width - 4 * r), floor - dp(40f) - Math.random().toFloat() * dp(70f), r, which.icon, which))
        world.sound(PetSound.SPARKLE)
        invalidate()
    }

    // Every so often in Pet World, one turns up on its own.
    private val spawner = object : Runnable {
        override fun run() {
            if (world.playground && world.powerUps().isEmpty() && world.pets.any { it.shown }) spawnPowerUp()
            postDelayed(this, 20_000L + (Math.random() * 25_000).toLong())
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow(); world.attach(); lastFrame = 0L; postInvalidateOnAnimation()
        postDelayed(spawner, 12_000L + (Math.random() * 15_000).toLong())
    }
    override fun onDetachedFromWindow() { removeCallbacks(spawner); world.detach(); super.onDetachedFromWindow() }

    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private fun drawPowerUp(c: Canvas, t: Toy, now: Long) {
        val p = t.power ?: return
        val age = (now - t.born) / 1000f
        val left = (Toy.POWER_LIFE - (now - t.born)) / 1000f
        val fade = if (left < 3f) (0.4f + 0.6f * kotlin.math.abs(kotlin.math.sin(left * 9f))) else 1f      // blinks before it goes
        val bob = kotlin.math.sin(age * 3f) * dp(5f)
        val pulse = 1f + 0.12f * kotlin.math.sin(age * 7f)
        val cx = t.x; val cy = t.y + bob
        for (k in 3 downTo 1) {                                          // a soft glow
            glow.color = p.color; glow.alpha = (40 * fade / k).toInt()
            c.drawCircle(cx, cy, t.r * (1.2f + k * 0.35f) * pulse, glow)
        }
        glow.color = p.color2; glow.alpha = (220 * fade).toInt(); c.drawCircle(cx, cy, t.r * pulse, glow)
        ring.color = android.graphics.Color.WHITE; ring.alpha = (230 * fade).toInt(); ring.strokeWidth = dp(2.5f)
        c.drawCircle(cx, cy, t.r * pulse, ring)
        for (k in 0 until 4) {                                           // sparkles orbiting it
            val a = age * 2.5f + k * 1.571f
            val sx = cx + kotlin.math.cos(a) * t.r * 1.7f; val sy = cy + kotlin.math.sin(a) * t.r * 1.1f
            glow.color = android.graphics.Color.WHITE; glow.alpha = (200 * fade).toInt()
            c.drawCircle(sx, sy, dp(2.2f), glow)
        }
        paint.textSize = t.r * 1.15f; paint.alpha = (255 * fade).toInt()
        c.drawText(p.icon, cx, cy + t.r * 0.42f, paint)
        paint.alpha = 255
    }

    private val stink = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val stinkPath = android.graphics.Path()

    /** A little pile, steaming with wavy green stink lines; fades out before it goes. */
    private fun drawPoop(c: Canvas, t: Toy, now: Long) {
        val age = (now - t.born) / 1000f
        val left = (Toy.POOP_LIFE - (now - t.born)) / 1000f
        val fade = (left / 4f).coerceIn(0f, 1f)
        val pop = if (age < 0.25f) age / 0.25f else 1f
        stink.strokeWidth = dp(2.2f)
        for (k in 0 until 3) {                                           // three wisps, rising and wobbling
            val ph = (age * 0.6f + k / 3f) % 1f
            val x0 = t.x + (k - 1) * t.r * 0.55f
            val y0 = t.y - t.r * 0.9f - ph * t.r * 2.2f
            stinkPath.reset(); stinkPath.moveTo(x0, y0)
            for (j in 1..6) {
                val yy = y0 - j * t.r * 0.16f
                stinkPath.lineTo(x0 + kotlin.math.sin(age * 5f + j * 1.1f + k * 2f) * t.r * 0.18f, yy)
            }
            stink.color = 0xFF8BC34A.toInt(); stink.alpha = (170 * (1f - ph) * fade * pop).toInt()
            c.drawPath(stinkPath, stink)
        }
        paint.textSize = t.r * 2f; paint.alpha = (255 * fade).toInt()
        c.save(); c.translate(t.x, t.y); c.scale(pop, pop)
        c.drawText(t.look, 0f, t.r * 0.7f, paint)
        c.restore(); paint.alpha = 255
    }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        world.stepToys(dt, width.toFloat(), height.toFloat(), dp(230f))
        for (t in world.toys) {
            if (t.kind == Toy.POWER) { drawPowerUp(c, t, now); continue }
            if (t.kind == Toy.POOP) { drawPoop(c, t, now); continue }
            paint.textSize = t.r * 2f
            c.save()
            c.translate(t.x, t.y)
            if (t.kind == Toy.BALL) c.rotate(Math.toDegrees(t.spin.toDouble()).toFloat())
            val pop = if (now - t.born < 250) (now - t.born) / 250f else 1f       // pops into existence
            c.scale(pop, pop)
            c.drawText(t.look, 0f, t.r * 0.7f, paint)
            c.restore()
        }
        if (world.toys.isNotEmpty() || held != null) postInvalidateOnAnimation()   // idle when there are no toys
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val t = world.toys.filter { it.alive }.minByOrNull { hypot(it.x - e.x, it.y - e.y) }
                    ?.takeIf { hypot(it.x - e.x, it.y - e.y) < it.r * 1.8f } ?: return false
                if (t.kind == Toy.POOP) {                                   // scooped up: gone, with a sparkle
                    t.alive = false; world.sound(PetSound.SPARKLE); invalidate(); return true
                }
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
