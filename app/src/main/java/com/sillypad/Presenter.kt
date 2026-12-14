package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.sqrt

/**
 * Where the laser pointer is, from the phone's gyro: aim the back of the phone at the screen and turn it.
 * Turning left/right is rotation about "up" (gravity); tilting up/down is rotation about the phone's
 * "right" (aim x up, with aim = out of the back of the phone), so it works held upright, in landscape or tilted.
 * Plain math, no Android: tested on its own.
 */
class LaserAim(private val widthPerRadian: Float = 1.4f, private val aspect: Float = 16f / 9f) {
    var x = 0.5f; private set
    var y = 0.5f; private set

    fun reset() { x = 0.5f; y = 0.5f }

    /** [w] gyro (rad/s, device axes), [g] gravity "up" (device axes, as Android's gravity sensor reports it). */
    fun step(w: FloatArray, g: FloatArray, dt: Float) {
        val gl = sqrt(g[0] * g[0] + g[1] * g[1] + g[2] * g[2]).coerceAtLeast(0.1f)
        val ux = g[0] / gl; val uy = g[1] / gl; val uz = g[2] / gl
        // right = aim x up, aim = -Z (out of the back)
        var rx = uy; var ry = -ux; var rz = 0f
        val rl = sqrt(rx * rx + ry * ry)
        if (rl < 0.25f) { rx = 1f; ry = 0f } else { rx /= rl; ry /= rl }       // lying flat: the phone's right edge
        val yaw = w[0] * ux + w[1] * uy + w[2] * uz                          // turning left is +
        val pitch = w[0] * rx + w[1] * ry + w[2] * rz                        // tilting up is +
        x = (x - yaw * dt * widthPerRadian).coerceIn(0f, 1f)
        y = (y - pitch * dt * widthPerRadian * aspect).coerceIn(0f, 1f)
    }
}

/**
 * The presenter bar: Back, a big hold-to-point Laser button, and Next. Next/Back press the arrow keys
 * (PowerPoint, Google Slides, Keynote, PDF viewers). While Laser is held, the phone's gyro moves a laser dot
 * on the PC (drawn by the bridge, over everything); with no bridge (Bluetooth), it moves the mouse instead.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class PresenterBar(ctx: Context, private val router: InputRouter, private val hid: HidController, accent: Int) :
    LinearLayout(ctx), SensorEventListener {

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private val sensors = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val aim = LaserAim()
    private val grav = floatArrayOf(0f, 9.8f, 0f)
    private var lastT = 0L
    private var pointing = false
    private var lastSent = 0L
    private var mx = 0f; private var my = 0f                                   // mouse fallback: leftover fractions

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER
        addView(button("◀ Back", accent, 0.8f) { down -> key(KeyMap.LEFT, down) })
        addView(button("● Laser", Color.rgb(230, 40, 50), 1.3f) { down -> if (down) startPointing() else stopPointing() })
        addView(button("Next ▶", accent, 0.8f) { down -> key(KeyMap.RIGHT, down) })
    }

    private fun button(label: String, color: Int, size: Float, onTouch: (Boolean) -> Unit) = TextView(context).apply {
        text = label; textSize = 16f * size; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setPadding(dp(18f * size).toInt(), dp(10f * size).toInt(), dp(18f * size).toInt(), dp(10f * size).toInt())
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(28f) }
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6f).toInt(); marginEnd = dp(6f).toInt() }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.alpha = 0.7f; v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP); onTouch(true) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.alpha = 1f; onTouch(false) }
            }
            true
        }
    }

    private fun key(code: Int, down: Boolean) = if (down) router.press(Action.key(code)) else router.release(Action.key(code))

    private fun startPointing() {
        pointing = true; aim.reset(); lastT = 0L
        sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        (sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))
            ?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        send(true)
    }

    private fun stopPointing() {
        if (!pointing) return
        pointing = false
        sensors.unregisterListener(this)
        send(false)
    }

    override fun onDetachedFromWindow() { stopPointing(); super.onDetachedFromWindow() }

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GRAVITY -> System.arraycopy(e.values, 0, grav, 0, 3)
            Sensor.TYPE_ACCELEROMETER -> for (i in 0..2) grav[i] += (e.values[i] - grav[i]) * 0.1f
            Sensor.TYPE_GYROSCOPE -> {
                if (lastT != 0L) {
                    val dt = ((e.timestamp - lastT) / 1e9f).coerceIn(0f, 0.05f)
                    val ox = aim.x; val oy = aim.y
                    aim.step(e.values, grav, dt)
                    if (!sendsDot()) {                                          // Bluetooth: move the mouse instead
                        mx += (aim.x - ox) * 1600f; my += (aim.y - oy) * 900f
                        val ix = mx.toInt(); val iy = my.toInt()
                        if (ix != 0 || iy != 0) { hid.mouseMove(ix, iy); mx -= ix; my -= iy }
                    }
                    send(true)
                }
                lastT = e.timestamp
            }
        }
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun sendsDot() = hid.net?.connected == true

    private fun send(on: Boolean) {
        val net = hid.net ?: return
        if (!net.connected) return
        val now = android.os.SystemClock.uptimeMillis()
        if (on && now - lastSent < 12) return                                  // ~80 updates a second is plenty
        lastSent = now
        val xi = (aim.x * 65535).toInt(); val yi = (aim.y * 65535).toInt()
        net.send(NetLink.ID_POINTER, byteArrayOf((xi and 0xFF).toByte(), (xi shr 8).toByte(), (yi and 0xFF).toByte(), (yi shr 8).toByte(), if (on) 1 else 0))
    }
}
