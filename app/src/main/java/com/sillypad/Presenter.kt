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
import android.view.View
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
 * The laser pointer: while it's on, the phone's gyro moves a laser dot on the PC (drawn by the bridge, over
 * everything); with no bridge (Bluetooth), it moves the mouse instead.
 */
class LaserPointer(ctx: Context, private val hid: HidController) : SensorEventListener {
    private val sensors = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val aim = LaserAim()
    private val grav = floatArrayOf(0f, 9.8f, 0f)
    private var lastT = 0L
    var pointing = false; private set
    private var lastSent = 0L
    private var mx = 0f; private var my = 0f                                   // mouse fallback: leftover fractions

    fun start() {
        pointing = true; aim.reset(); lastT = 0L
        sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        (sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))
            ?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        send(true)
    }

    fun stop() {
        if (!pointing) return
        pointing = false
        sensors.unregisterListener(this)
        send(false)
    }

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

/**
 * The Presentation layout, held upright like a clicker: a timer, Start show / Blank / End, Back, a big
 * hold-to-point laser, and a huge Next where the thumb rests. Next/Back press the arrow keys (PowerPoint,
 * Google Slides, Keynote, PDF viewers); the phone's volume keys do the same (see MainActivity).
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class PresenterView(ctx: Context, private val router: InputRouter, hid: HidController, private val scheme: Scheme,
                    onMenu: () -> Unit) : LinearLayout(ctx) {

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private val laser = LaserPointer(ctx, hid)
    private val timer = TextView(ctx)
    private var started = 0L; private var banked = 0L                     // the talk's clock: running since / so far
    private val tick = object : Runnable {
        override fun run() { showTime(); postDelayed(this, 500) }
    }

    init {
        orientation = VERTICAL
        val pad = dp(14f).toInt()
        setPadding(pad, pad + dp(30f).toInt(), pad, pad)              // room above for the "Not connected" note
        // top: Menu, the timer
        val top = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(pill("☰ Menu", scheme.surface, scheme.text) { if (it) onMenu() })
        top.addView(View(ctx), LayoutParams(0, 1, 1f))
        timer.apply {
            textSize = 30f; setTextColor(scheme.text); typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(14f).toInt(), dp(4f).toInt(), dp(14f).toInt(), dp(4f).toInt())
            background = GradientDrawable().apply { setColor(scheme.surface); cornerRadius = dp(16f) }
            setOnClickListener { toggleClock() }
            setOnLongClickListener { started = 0L; banked = 0L; showTime(); performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); true }
        }
        top.addView(timer)
        addView(top, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(TextView(ctx).apply {
            text = "Tap the clock to start or pause it, hold to reset"; textSize = 11f; setTextColor(scheme.text); alpha = 0.5f
            gravity = Gravity.END; setPadding(0, dp(4f).toInt(), dp(4f).toInt(), 0)
        })
        // show controls
        val row = LinearLayout(ctx).apply { gravity = Gravity.CENTER }
        row.addView(pill("▶ Start show", scheme.surface, scheme.text) { key(KeyMap.f(5), it); if (it && started == 0L) toggleClock() }, weighted())
        row.addView(pill("◼ Blank", scheme.surface, scheme.text) { key(KeyMap.letter('b'), it) }, weighted())
        row.addView(pill("✕ End", scheme.surface, scheme.text) { key(KeyMap.ESC, it) }, weighted())
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12f).toInt() })
        // Back, the laser, Next
        addView(big("◀  Back", blend(scheme.accent, scheme.bg, 0.45f), 22f) { key(KeyMap.LEFT, it) },
            LayoutParams(LayoutParams.MATCH_PARENT, 0, 1.1f).apply { topMargin = dp(14f).toInt() })
        val laserBtn = big("●  Hold for laser", Color.rgb(214, 38, 48), 20f) { down -> if (down) laser.start() else laser.stop() }
        addView(laserBtn, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1.2f).apply { topMargin = dp(12f).toInt() })
        addView(big("Next  ▶", scheme.accent, 34f) { key(KeyMap.RIGHT, it) },
            LayoutParams(LayoutParams.MATCH_PARENT, 0, 2.2f).apply { topMargin = dp(12f).toInt() })
        addView(TextView(ctx).apply {
            text = "Volume down: Next · Volume up: Back"; textSize = 12f; setTextColor(scheme.text); alpha = 0.55f
            gravity = Gravity.CENTER; setPadding(0, dp(8f).toInt(), 0, 0)
        })
        showTime()
    }

    private fun weighted() = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4f).toInt(); marginEnd = dp(4f).toInt() }

    private fun blend(a: Int, b: Int, t: Float) = Color.rgb(
        (Color.red(a) * (1 - t) + Color.red(b) * t).toInt(), (Color.green(a) * (1 - t) + Color.green(b) * t).toInt(),
        (Color.blue(a) * (1 - t) + Color.blue(b) * t).toInt())

    private fun toggleClock() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (started != 0L) { banked += now - started; started = 0L } else started = now
        showTime()
    }

    private fun showTime() {
        val ms = banked + if (started != 0L) android.os.SystemClock.elapsedRealtime() - started else 0L
        val s = ms / 1000
        timer.text = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
        timer.alpha = if (started != 0L) 1f else 0.6f
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(tick) }
    override fun onDetachedFromWindow() { removeCallbacks(tick); laser.stop(); super.onDetachedFromWindow() }

    private fun key(code: Int, down: Boolean) = if (down) router.press(Action.key(code)) else router.release(Action.key(code))

    private fun touchy(v: View, onTouch: (Boolean) -> Unit) = v.setOnTouchListener { view, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { view.alpha = 0.7f; view.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP); onTouch(true) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { view.alpha = 1f; onTouch(false) }
        }
        true
    }

    private fun pill(label: String, color: Int, fg: Int, onTouch: (Boolean) -> Unit) = TextView(context).apply {
        text = label; textSize = 14f; setTextColor(fg); gravity = Gravity.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD
        setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(14f).toInt(), dp(10f).toInt())
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(20f) }
        touchy(this, onTouch)
    }

    private fun big(label: String, color: Int, size: Float, onTouch: (Boolean) -> Unit) = TextView(context).apply {
        text = label; textSize = size; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(28f) }
        touchy(this, onTouch)
    }
}
