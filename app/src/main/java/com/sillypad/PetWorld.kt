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
    companion object { const val BALL = 0; const val TREAT = 1; const val POWER = 2; const val POWER_LIFE = 25_000L }
}

/** The power-ups: what they look like, what the anime cut-scene shouts, its colours, and how long they last. */
enum class PowerUp(val icon: String, val title: String, val jp: String, val color: Int, val color2: Int, val seconds: Int) {
    SPEED("⚡", "SUPER SPEED!!", "超スピード", 0xFFFF9A1F.toInt(), 0xFFFFE14A.toInt(), 10),
    GIANT("💪", "GIANT MODE!!", "巨大化", 0xFFE8323C.toInt(), 0xFFFF8A3D.toInt(), 10),
    TINY("🤏", "ITTY BITTY!!", "ちっちゃい", 0xFF19B6B0.toInt(), 0xFF8CF5E4.toInt(), 10),
    MOON("🌙", "MOON JUMP!!", "ムーンジャンプ", 0xFF4B2C9E.toInt(), 0xFFB98CFF.toInt(), 11),
    RAINBOW("🌈", "RAINBOW POWER!!", "無敵", 0xFFFF3FA4.toInt(), 0xFF3FD0FF.toInt(), 9),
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
            t.vx += gx * pxPerMs2 * dt; t.vy += gy * pxPerMs2 * dt
            val drag = kotlin.math.exp((if (floaty) -0.15f else -0.4f) * dt); t.vx *= drag; t.vy *= drag
            t.x += t.vx * dt; t.y += t.vy * dt
            val bounce = if (t.kind == Toy.BALL) 0.7f else 0.25f
            if (t.x < t.r) { t.x = t.r; if (t.vx < 0) t.vx = -t.vx * bounce }
            if (t.x > w - t.r) { t.x = w - t.r; if (t.vx > 0) t.vx = -t.vx * bounce }
            if (t.y < t.r) { t.y = t.r; if (t.vy < 0) t.vy = -t.vy * bounce }
            val floor = h - floorInset
            if (t.y > floor - t.r) { t.y = floor - t.r; if (t.vy > 0) t.vy = -t.vy * bounce; t.vx *= kotlin.math.exp(-2f * dt) }
            t.spin += t.vx / t.r * dt
        }
        toys.removeAll { !it.alive }
    }
}
