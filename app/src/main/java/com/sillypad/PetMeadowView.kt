package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import kotlin.math.abs
import kotlin.math.sin

/**
 * Pet World's backdrop: a soft sky and a strip of grass along the bottom that the pets walk on.
 * The blades sway, and lean away from a pet passing through them.
 */
@SuppressLint("ViewConstructor")
class PetMeadowView(ctx: Context, private val world: PetWorld, private val scheme: Scheme) : View(ctx) {

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    /** Height of the grass strip; the pets stand a little way into it. */
    val grassHeight get() = dp(64f)

    private val sky = Paint()
    private val ground = Paint()
    private val blade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flower = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private companion object { val PETALS = intArrayOf(0xFFFFE066.toInt(), 0xFFFF8FB1.toInt(), 0xFFFFFFFF.toInt()) }
    private var blades = FloatArray(0)            // x, height, lean, shade for each blade
    private var flowers = FloatArray(0)

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        ground.shader = LinearGradient(0f, h - grassHeight, 0f, h.toFloat(), intArrayOf(0xFF4F8F3A.toInt(), 0xFF2F5E24.toInt()), null, Shader.TileMode.CLAMP)
        val rnd = java.util.Random(7)
        val count = (w / dp(5f)).toInt().coerceAtLeast(10)
        blades = FloatArray(count * 4) { 0f }
        for (i in 0 until count) {
            blades[i * 4] = i * dp(5f) + rnd.nextFloat() * dp(4f)
            blades[i * 4 + 1] = dp(14f) + rnd.nextFloat() * dp(26f)
            blades[i * 4 + 2] = (rnd.nextFloat() - 0.5f) * 0.4f
            blades[i * 4 + 3] = rnd.nextFloat()
        }
        flowers = FloatArray(12 * 3) { 0f }
        for (i in 0 until 12) {
            flowers[i * 3] = rnd.nextFloat() * w; flowers[i * 3 + 1] = rnd.nextFloat(); flowers[i * 3 + 2] = rnd.nextInt(3).toFloat()
        }
    }

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = (((a shr s) and 0xFF) * (1 - t) + ((b shr s) and 0xFF) * t).toInt() shl s
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }

    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orb = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lastTint = 0

    /** Every few seconds, a sound of the time of day: birds while the sun is up (most around sunrise), crickets
     *  once the stars are out, now and then an owl. They thin out and fade with the light, like the sky does. */
    private var nextAmbient = 0L
    private fun ambience(day: DayCycle.Look) {
        val now = SystemClock.uptimeMillis()
        if (!isShown || now < nextAmbient) return
        val first = nextAmbient == 0L                                       // not the moment it opens
        nextAmbient = now + 2500 + (Math.random() * 4500).toLong()
        if (first) return
        val birds = day.sunA * (0.35f + 0.65f * (1f - day.sunUp))          // the dawn chorus is the loudest
        val crickets = day.stars
        val r = Math.random().toFloat()
        when {
            r < birds * 0.8f -> world.sound(PetSound.CHIRP, 0.5f + 0.5f * birds)
            r < crickets * 0.75f -> world.sound(PetSound.CRICKET, 0.5f + 0.5f * crickets)
            crickets > 0.8f && r > 0.94f -> world.sound(PetSound.OWL)
        }
    }

    private val moonPath = android.graphics.Path()
    private val biteP = android.graphics.Path()

    private fun drawOrb(c: Canvas, ox: Float, oy: Float, r: Float, glow: Int, body: Int, alpha: Float, crescent: Boolean) {
        for (k in 3 downTo 1) {
            orb.color = glow; orb.alpha = (30 / k * alpha).toInt()
            c.drawCircle(ox, oy, r * (1 + k * 0.5f), orb)
        }
        orb.color = body; orb.alpha = (255 * alpha).toInt()
        if (!crescent) { c.drawCircle(ox, oy, r, orb); return }
        // a crescent cut out of the disc (not painted over in sky colour), so it fades cleanly
        moonPath.reset(); moonPath.addCircle(ox, oy, r, android.graphics.Path.Direction.CW)
        biteP.reset(); biteP.addCircle(ox + r * 0.44f, oy - r * 0.25f, r * 0.81f, android.graphics.Path.Direction.CW)
        moonPath.op(biteP, android.graphics.Path.Op.DIFFERENCE)
        c.drawPath(moonPath, orb)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        // day and night: the sky's colours, stars, the sun or moon, and the grass in the same light
        val day = DayCycle.look()
        ambience(day)
        sky.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(day.skyTop, day.skyBottom), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, sky)
        if (day.stars > 0f) {
            val rnd = java.util.Random(11)
            val tw = SystemClock.uptimeMillis() / 400f
            for (i in 0 until 70) {
                val sx = rnd.nextFloat() * w; val sy = rnd.nextFloat() * h * 0.7f
                starPaint.color = android.graphics.Color.WHITE
                starPaint.alpha = (day.stars * (150 + 100 * sin(tw + i)) ).toInt().coerceIn(0, 255)
                c.drawCircle(sx, sy, dp(0.8f + rnd.nextFloat() * 1.2f), starPaint)
            }
        }
        // the sun and the moon rise up from behind the hills, cross the sky, and sink back down (fading while low);
        // the grass, drawn after, hides them below the horizon. At dusk the moon is coming up as the sun goes down.
        val horizon = h - grassHeight * 0.55f
        fun orbY(up: Float, r: Float) = horizon + r * 1.4f - up * (horizon + r * 1.4f - h * 0.14f)
        if (day.sunA > 0f) drawOrb(c, day.sunX * w, orbY(day.sunUp, dp(22f)), dp(22f), 0xFFFFE9A0.toInt(), 0xFFFFF1B8.toInt(), day.sunA, false)
        if (day.moonA > 0f) drawOrb(c, day.moonX * w, orbY(day.moonUp, dp(16f)), dp(16f), 0xFFDDE6FF.toInt(), 0xFFEEF2FF.toInt(), day.moonA, true)
        if (day.tint != lastTint) {
            lastTint = day.tint
            val f = android.graphics.LightingColorFilter(day.tint, 0)
            ground.colorFilter = f; blade.colorFilter = f; flower.colorFilter = f
        }
        val base = horizon
        c.drawRect(0f, base, w, h, ground)
        val t = SystemClock.uptimeMillis() / 1000f
        for (i in 0 until blades.size / 4) {
            val x = blades[i * 4]; val len = blades[i * 4 + 1]; val lean0 = blades[i * 4 + 2]; val shade = blades[i * 4 + 3]
            var lean = lean0 + sin(t * 1.6f + x * 0.02f) * 0.12f
            for (p in world.pets) {                                   // a pet walking through pushes the grass aside
                val dx = x - p.px
                if (p.py > h - grassHeight * 2.2f && abs(dx) < p.radius) lean += (if (dx > 0) 1 else -1) * 0.6f * (1 - abs(dx) / p.radius)
            }
            val g = (90 + shade * 70).toInt()
            blade.color = (0xFF shl 24) or ((40 + shade * 30).toInt() shl 16) or (g + 40 shl 8) or 30
            path.reset()
            path.moveTo(x - dp(2f), base + dp(4f))
            path.quadTo(x + lean * len * 0.4f, base - len * 0.6f, x + lean * len, base - len)
            path.quadTo(x + lean * len * 0.4f + dp(1f), base - len * 0.5f, x + dp(2f), base + dp(4f))
            c.drawPath(path, blade)
        }
        for (i in 0 until flowers.size / 3) {
            val x = flowers[i * 3]; val y = base - dp(6f) - flowers[i * 3 + 1] * dp(14f)
            flower.color = PETALS[flowers[i * 3 + 2].toInt()]
            for (k in 0 until 5) {
                val a = k * 1.2566f + t * 0.2f
                c.drawCircle(x + kotlin.math.cos(a) * dp(3f), y + sin(a) * dp(3f), dp(2.2f), flower)
            }
            flower.color = 0xFFE8A33D.toInt(); c.drawCircle(x, y, dp(1.8f), flower)
        }
        postInvalidateDelayed(33)
    }
}
