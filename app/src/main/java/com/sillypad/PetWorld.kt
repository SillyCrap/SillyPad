package com.sillypad

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/** A toy in the pet playground: a ball to chase, a treat to eat, or a power-up. Screen pixels. */
class Toy(val kind: Int, var x: Float, var y: Float, val r: Float, val look: String, val power: PowerUp? = null) {
    var vx = 0f; var vy = 0f; var spin = 0f
    var alive = true
    var held = false
    val born = SystemClock.uptimeMillis()
    companion object { const val BALL = 0; const val TREAT = 1; const val POWER = 2; const val POOP = 3
        const val POWER_LIFE = 25_000L; const val POOP_LIFE = 45_000L }
}

/** The power-ups: what they look like, what the anime cut-scene shouts, its colours, and how long they last. */
enum class PowerUp(val icon: String, val title: String, val jp: String, val color: Int, val color2: Int, val seconds: Int) {
    SPEED("⚡", "SUPER SPEED!!", "超スピード", 0xFFFF9A1F.toInt(), 0xFFFFE14A.toInt(), 10),
    GIANT("💪", "GIANT MODE!!", "巨大化", 0xFFE8323C.toInt(), 0xFFFF8A3D.toInt(), 10),
    TINY("🤏", "ITTY BITTY!!", "ちっちゃい", 0xFF19B6B0.toInt(), 0xFF8CF5E4.toInt(), 10),
    MOON("🌙", "MOON JUMP!!", "ムーンジャンプ", 0xFF4B2C9E.toInt(), 0xFFB98CFF.toInt(), 11),
    RAINBOW("🌈", "RAINBOW POWER!!", "無敵", 0xFFFF3FA4.toInt(), 0xFF3FD0FF.toInt(), 9),
    BOXING("🥊", "STRENGTH!!", "怪力", 0xFFC62828.toInt(), 0xFFFFC107.toInt(), 14),
}

/**
 * Everything the pets share: which way is down (from the phone's tilt), shakes, the toys,
 * and each other. One per screen.
 */
class PetWorld(private val ctx: Context) : SensorEventListener {

    companion object {
        const val FLOATY = 0.12f

        /**
         * The phone's accelerometer reading (device axes) -> the pull of gravity on screen
         * (x right, y down, m/s²) for the screen's [rotation]. The reading points *up*
         * (away from the ground), so gravity is the opposite.
         * ROTATION_90 is landscape with the phone's top on the left: its +x axis points up the screen.
         */
        fun screenGravity(ax: Float, ay: Float, rotation: Int): Pair<Float, Float> = when (rotation) {
            Surface.ROTATION_90 -> ay to ax
            Surface.ROTATION_180 -> ax to -ay
            Surface.ROTATION_270 -> -ay to -ax
            else -> -ax to ay
        }

        /**
         * Lying flat, the tilt barely pulls: lean it towards the bottom of the screen and keep it at least
         * 5 m/s², so they still settle on the "floor" (whichever way the phone is slightly tipped).
         */
        fun withFloor(gx: Float, gy: Float): Pair<Float, Float> {
            if (hypot(gx, gy) >= 5f) return gx to gy
            val x = gx; val y = gy + 5f
            val m = hypot(x, y).coerceAtLeast(0.001f)
            return x / m * 5f to y / m * 5f
        }
    }

    /** Gravity on screen (m/s²), smoothed. Starts as "down" so they fall before the sensor speaks. */
    private var rawGx = 0f
    private var rawGy = 9.8f
    /** Floaty gravity: they drift about like they're on the moon. */
    var floaty = false
    val gx get() = rawGx * (if (floaty) FLOATY else 1f)
    val gy get() = rawGy * (if (floaty) FLOATY else 1f)
    /** Which way is down at full strength, floaty or not (for standing, tilting and hopping). */
    val downX get() = rawGx
    val downY get() = rawGy
    /** The floor sits this far up from the bottom edge (Pet World's grass). */
    var floorInset = 0f

    val pets = ArrayList<BuddyView>()
    val toys = ArrayList<Toy>()

    /** Pet playground: pets can be picked up and thrown, and there are toys. */
    var playground = false

    var onShake: (() -> Unit)? = null

    private val sensors = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var gravitySensor = false
    private var listening = 0
    private var lastShake = 0L
    private var shakes = 0

    private var paused = false
    private var registered = false

    /** A view that needs the sensors appeared / went away. */
    fun attach() { listening++; update() }
    fun detach() { listening = (listening - 1).coerceAtLeast(0); update() }

    /** The app went to the background / came back: no sensors (or shake noises) in the background. */
    fun pause() { paused = true; update() }
    fun resume() { paused = false; update() }

    private fun update() {
        val want = listening > 0 && !paused
        if (want == registered) return
        registered = want
        if (want) {
            val grav = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)
            gravitySensor = grav != null
            grav?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
            sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        } else sensors.unregisterListener(this)
    }

    /** Tests: set which way is down directly (screen m/s²). */
    internal fun setDownForTest(x: Float, y: Float) { rawGx = x; rawGy = y }

    /** Tests: pretend the screen is turned this way. */
    internal var rotationOverride: Int? = null

    private fun rotation(): Int = rotationOverride ?: runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ctx.display?.rotation ?: Surface.ROTATION_0
        else @Suppress("DEPRECATION") (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
    }.getOrDefault(Surface.ROTATION_0)

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        val ax = e.values[0]; val ay = e.values[1]; val az = e.values[2]
        val isGravity = e.sensor.type == Sensor.TYPE_GRAVITY
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            // Shake: the reading jumps far from steady gravity, a few times in quick succession.
            val jolt = abs(sqrt(ax * ax + ay * ay + az * az) - 9.81f)
            val now = SystemClock.uptimeMillis()
            if (jolt > 11f && now - lastShake > 120) {
                shakes = if (now - lastShake < 600) shakes + 1 else 1
                lastShake = now
                if (shakes >= 3) { shakes = 0; onShake?.invoke(); pets.forEach { it.shaken() } }
            }
            if (gravitySensor) return                       // the gravity sensor gives a cleaner "down"
        }
        if (!isGravity && e.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val (sx, sy) = withFloor(screenGravity(ax, ay, rotation()).first, screenGravity(ax, ay, rotation()).second)
        val k = if (isGravity) 0.5f else 0.2f
        rawGx += (sx - rawGx) * k; rawGy += (sy - rawGy) * k
    }

    // ---- toys

    fun ball(): Toy? = toys.firstOrNull { it.alive && it.kind == Toy.BALL }
    fun treats() = toys.filter { it.alive && it.kind == Toy.TREAT }
    fun powerUps() = toys.filter { it.alive && it.kind == Toy.POWER }
    /** What the pets left behind (Pet World only). Tap one to clean it up; it goes on its own after a while. */
    fun poops() = toys.filter { it.alive && it.kind == Toy.POOP }

    /** Sound effects (the app plays them through [PetSfx]; tests listen in). [loud] scales the sound's own level. */
    var sfx: ((what: PetSound, loud: Float) -> Unit)? = null
    fun sound(what: PetSound, loud: Float = 1f) { sfx?.invoke(what, loud) }
    /** When the dance tune last played (so two pets dancing together don't start it twice). */
    var tuneAt = 0L

    /** A pet ate a power-up: the app plays the anime cut-scene, then calls [done] so the power starts. */
    var onPowerUp: ((pet: BuddyView, power: PowerUp, done: () -> Unit) -> Unit)? = null

    /** Toys fall and bounce like the pets do. */
    fun stepToys(dt: Float, w: Float, h: Float, pxPerMs2: Float) {
        val now = SystemClock.uptimeMillis()
        for (t in toys) {
            if (!t.alive || t.held) continue
            if (t.kind == Toy.POWER) {                                 // power-ups hover where they are, bobbing, then fade
                if (now - t.born > Toy.POWER_LIFE) { t.alive = false; continue }
                t.vx *= kotlin.math.exp(-3f * dt); t.vy *= kotlin.math.exp(-3f * dt)
                t.x = (t.x + t.vx * dt).coerceIn(t.r, w - t.r); t.y = (t.y + t.vy * dt).coerceIn(t.r, h - floorInset - t.r)
                continue
            }
            if (t.kind == Toy.POOP && now - t.born > Toy.POOP_LIFE) { t.alive = false; continue }
            t.vx += gx * pxPerMs2 * dt; t.vy += gy * pxPerMs2 * dt
            val drag = kotlin.math.exp((if (floaty) -0.15f else -0.4f) * dt); t.vx *= drag; t.vy *= drag
            t.x += t.vx * dt; t.y += t.vy * dt
            val bounce = if (t.kind == Toy.BALL) 0.7f else 0.25f
            var hit = 0f                                               // how hard it met a wall or the floor (px/s)
            if (t.x < t.r) { t.x = t.r; if (t.vx < 0) { hit = -t.vx; t.vx = -t.vx * bounce } }
            if (t.x > w - t.r) { t.x = w - t.r; if (t.vx > 0) { hit = t.vx; t.vx = -t.vx * bounce } }
            if (t.y < t.r) { t.y = t.r; if (t.vy < 0) { hit = -t.vy; t.vy = -t.vy * bounce } }
            val floor = h - floorInset
            if (t.y > floor - t.r) { t.y = floor - t.r; if (t.vy > 0) { hit = maxOf(hit, t.vy); t.vy = -t.vy * bounce }; t.vx *= kotlin.math.exp(-2f * dt) }
            // a bop for the ball, a tok for a treat; a toy just resting on the floor (gravity's nudge) is silent
            if (hit > t.r * 8f) sound(if (t.kind == Toy.BALL) PetSound.BOUNCE else PetSound.PLOP, (hit / (t.r * 40f)).coerceIn(0.3f, 1f))
            t.spin += t.vx / t.r * dt
        }
        toys.removeAll { !it.alive }
    }
}

/**
 * Pet World's day and night, following the phone's clock: sky colours, how bright it is, a tint for the
 * pets (warm at sunrise and sunset, blue at night), and where the sun or moon is. [offsetHours] lets you
 * skip ahead (the 🌗 button).
 */
object DayCycle {
    /** Hours added to the phone's clock (🌗 skips ahead). Changes glide over [GLIDE_MS] instead of jumping. */
    var offsetHours: Float
        get() = glideTo
        set(v) { glideFrom = shownOffset(); glideTo = v; glideStart = android.os.SystemClock.uptimeMillis() }
    private var glideFrom = 0f
    private var glideTo = 0f
    private var glideStart = 0L
    private const val GLIDE_MS = 2500f

    /** Skip ahead: dusk fades into night as the hours roll by, rather than a cut. */
    fun skip(hours: Float) { offsetHours = glideTo + hours }

    private fun shownOffset(): Float {
        if (glideStart == 0L) return glideTo
        val t = ((android.os.SystemClock.uptimeMillis() - glideStart) / GLIDE_MS).coerceIn(0f, 1f)
        return glideFrom + (glideTo - glideFrom) * ease(t)
    }

    /** sunX / moonX: across the sky (0 left .. 1 right). sunUp / moonUp: how high (0 just under the horizon, so it
     *  rises up from behind the hills, 1 the top of its arc). sunA / moonA: how bright (a soft fade at the horizon). */
    class Look(val skyTop: Int, val skyBottom: Int, val tint: Int, val light: Float, val stars: Float,
               val sunX: Float, val sunUp: Float, val sunA: Float, val moonX: Float, val moonUp: Float, val moonA: Float) {
        val moon get() = moonA > sunA
    }

    // hour, sky top, sky bottom, tint on the pets, brightness
    private val keys = arrayOf(
        floatArrayOf(0f, c(0x0B1030), c(0x2A2F5C), c(0x7078B8), 0.35f),
        floatArrayOf(4.3f, c(0x0E1436), c(0x33305E), c(0x7078B8), 0.35f),
        floatArrayOf(5.2f, c(0x222A62), c(0x7A4A7A), c(0x9C8CC8), 0.45f),          // first light: purple before the pink
        floatArrayOf(6f, c(0x3B4A8C), c(0xF29A7A), c(0xE8B4A8), 0.6f),
        floatArrayOf(7.5f, c(0x6AA3E0), c(0xFFD9A8), c(0xFFE6CC), 0.85f),
        floatArrayOf(10f, c(0x5FA8E8), c(0xC4E6FF), c(0xFFFFFF), 1f),
        floatArrayOf(16.5f, c(0x5FA8E8), c(0xC4E6FF), c(0xFFFFFF), 1f),
        floatArrayOf(18.5f, c(0x4A5FA8), c(0xFF9A5C), c(0xFFC090), 0.8f),
        floatArrayOf(20f, c(0x262C60), c(0x8A5C8C), c(0x9C8CC8), 0.5f),
        floatArrayOf(21.5f, c(0x0B1030), c(0x2A2F5C), c(0x7078B8), 0.35f),
        floatArrayOf(24f, c(0x0B1030), c(0x2A2F5C), c(0x7078B8), 0.35f),
    )
    private fun c(rgb: Int) = java.lang.Float.intBitsToFloat(rgb)       // colours ride along in the float table
    private fun rgb(f: Float) = java.lang.Float.floatToRawIntBits(f)
    private fun ease(t: Float) = t * t * (3 - 2 * t)

    fun hour(): Float {
        val cal = java.util.Calendar.getInstance()
        val h = cal.get(java.util.Calendar.HOUR_OF_DAY) + cal.get(java.util.Calendar.MINUTE) / 60f +
            cal.get(java.util.Calendar.SECOND) / 3600f
        return ((h + shownOffset()) % 24f + 24f) % 24f
    }

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = ((((a shr s) and 0xFF) * (1 - t) + ((b shr s) and 0xFF) * t).toInt() and 0xFF) shl s
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }

    /** A body that rises at [rise] and sets at [set] (hours, may wrap past midnight): across, up, and how bright.
     *  It climbs out from behind the horizon and sinks back behind it, a little faded while it's low. */
    private fun arc(h: Float, rise: Float, set: Float): FloatArray {
        val len = (set - rise + 24f) % 24f
        val p = ((h - rise + 24f) % 24f) / len                 // 0 at rising, 1 at setting, more when it's down
        if (p > 1f) return floatArrayOf(0f, 0f, 0f)            // below the horizon: not drawn
        val a = ease((minOf(p, 1f - p) / (0.5f / len)).coerceIn(0f, 1f))   // the half hour nearest the horizon
        return floatArrayOf(0.08f + 0.84f * p, kotlin.math.sin(Math.PI.toFloat() * p), a)
    }

    fun look(h: Float = hour()): Look {
        val i = (0 until keys.size - 1).first { h >= keys[it][0] && h <= keys[it + 1][0] }
        val a = keys[i]; val b = keys[i + 1]
        val t = ease(((h - a[0]) / (b[0] - a[0])).coerceIn(0f, 1f))     // each change of light eases in and out
        val light = a[4] + (b[4] - a[4]) * t
        val sun = arc(h, 5.6f, 19.4f)
        val moon = arc(h, 18.6f, 6.4f)                         // the moon is up a little before the sun has gone
        return Look(mix(rgb(a[1]), rgb(b[1]), t), mix(rgb(a[2]), rgb(b[2]), t), mix(rgb(a[3]), rgb(b[3]), t), light,
            ease(((0.75f - light) / 0.4f).coerceIn(0f, 1f)), sun[0], sun[1], sun[2], moon[0], moon[1], moon[2])
    }
}
