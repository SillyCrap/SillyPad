package com.sillypad

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.roundToInt

/** What the PC's virtual gamepad is doing (the output side). */
data class GamepadState(
    var buttons: Int = 0,
    var dpadUp: Boolean = false, var dpadDown: Boolean = false,
    var dpadLeft: Boolean = false, var dpadRight: Boolean = false,
    var lx: Float = 0f, var ly: Float = 0f, var rx: Float = 0f, var ry: Float = 0f,
    var lt: Float = 0f, var rt: Float = 0f,
) {
    private fun hat(): Int {
        val u = dpadUp && !dpadDown; val d = dpadDown && !dpadUp
        val l = dpadLeft && !dpadRight; val r = dpadRight && !dpadLeft
        return when {
            u && r -> 1; d && r -> 3; d && l -> 5; u && l -> 7
            u -> 0; r -> 2; d -> 4; l -> 6
            else -> 8 // centered
        }
    }

    fun toReport(): ByteArray {
        val r = ByteArray(13)
        r[0] = (buttons and 0xFF).toByte()
        r[1] = ((buttons shr 8) and 0xFF).toByte()
        r[2] = hat().toByte()
        fun axis(off: Int, v: Float) {
            val i = (v.coerceIn(-1f, 1f) * 32767).roundToInt()
            r[off] = (i and 0xFF).toByte(); r[off + 1] = ((i shr 8) and 0xFF).toByte()
        }
        axis(3, lx); axis(5, ly); axis(7, rx); axis(9, ry)
        r[11] = (lt.coerceIn(0f, 1f) * 255).roundToInt().toByte()
        r[12] = (rt.coerceIn(0f, 1f) * 255).roundToInt().toByte()
        return r
    }
}

/** What the physical controller in your hands is doing (the input side). */
class PhysState(
    val pressed: BooleanArray = BooleanArray(Pad.COUNT),
    val lt: Float = 0f, val rt: Float = 0f,
    val lx: Float = 0f, val ly: Float = 0f, val rx: Float = 0f, val ry: Float = 0f,
)

/** Reads Android controller events (GameSir, Xbox, DualSense, etc.) into a PhysState. */
class ControllerReader(private val onChange: (PhysState) -> Unit) {

    /** Return false to ignore a device (used for "only this controller"). */
    var accept: (InputDevice?) -> Boolean = { true }

    private val buttons = BooleanArray(Pad.COUNT)
    private var ltDigital = false; private var rtDigital = false
    private var ltAnalog = 0f; private var rtAnalog = 0f
    private var hatX = 0f; private var hatY = 0f
    private var lx = 0f; private var ly = 0f; private var rx = 0f; private var ry = 0f

    companion object {
        fun isGamepad(source: Int): Boolean =
            (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

        fun isControllerEvent(source: Int): Boolean =
            isGamepad(source) || (source and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD
    }

    private fun emit() {
        val p = buttons.copyOf()
        val lt = maxOf(ltAnalog, if (ltDigital) 1f else 0f)
        val rt = maxOf(rtAnalog, if (rtDigital) 1f else 0f)
        p[Pad.LT] = lt > 0.4f; p[Pad.RT] = rt > 0.4f
        p[Pad.UP] = buttons[Pad.UP] || hatY < -0.5f
        p[Pad.DOWN] = buttons[Pad.DOWN] || hatY > 0.5f
        p[Pad.LEFT] = buttons[Pad.LEFT] || hatX < -0.5f
        p[Pad.RIGHT] = buttons[Pad.RIGHT] || hatX > 0.5f
        onChange(PhysState(p, lt, rt, lx, ly, rx, ry))
    }

    /** Returns true if this was a controller event (handled, even if ignored). */
    fun onKey(e: KeyEvent): Boolean {
        if (!isControllerEvent(e.source)) return false
        val dev = e.device
        // A phone keyboard with a d-pad isn't a controller - only take its d-pad if it's really a gamepad.
        if (dev != null && !isGamepad(dev.sources)) return false
        if (!accept(dev)) return true
        if (e.action != KeyEvent.ACTION_DOWN && e.action != KeyEvent.ACTION_UP) return true
        val down = e.action == KeyEvent.ACTION_DOWN
        if (e.repeatCount > 0) return true
        when (e.keyCode) {
            KeyEvent.KEYCODE_BUTTON_L2 -> ltDigital = down
            KeyEvent.KEYCODE_BUTTON_R2 -> rtDigital = down
            else -> {
                val idx = when (e.keyCode) {
                    KeyEvent.KEYCODE_BUTTON_A -> Pad.A
                    KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> Pad.B   // some pads report B as Back
                    KeyEvent.KEYCODE_BUTTON_X -> Pad.X
                    KeyEvent.KEYCODE_BUTTON_Y -> Pad.Y
                    KeyEvent.KEYCODE_BUTTON_L1 -> Pad.LB
                    KeyEvent.KEYCODE_BUTTON_R1 -> Pad.RB
                    KeyEvent.KEYCODE_BUTTON_SELECT -> Pad.BACK
                    KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> Pad.START
                    KeyEvent.KEYCODE_BUTTON_THUMBL -> Pad.L3
                    KeyEvent.KEYCODE_BUTTON_THUMBR -> Pad.R3
                    KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_HOME -> Pad.GUIDE
                    KeyEvent.KEYCODE_DPAD_UP -> Pad.UP
                    KeyEvent.KEYCODE_DPAD_DOWN -> Pad.DOWN
                    KeyEvent.KEYCODE_DPAD_LEFT -> Pad.LEFT
                    KeyEvent.KEYCODE_DPAD_RIGHT -> Pad.RIGHT
                    else -> return false
                }
                buttons[idx] = down
            }
        }
        emit()
        return true
    }

    /** Per-controller axis info, looked up once instead of on every stick event. */
    private class AxisInfo(val flat: FloatArray, val hasLT: Boolean, val hasRT: Boolean, val hasHat: Boolean)
    private val axisCache = HashMap<Int, AxisInfo>()
    private val STICKS = intArrayOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ)

    private fun info(dev: InputDevice, source: Int): AxisInfo = axisCache.getOrPut(dev.id) {
        fun has(a: Int) = dev.getMotionRange(a) != null
        AxisInfo(
            FloatArray(STICKS.size) { i ->
                val r = dev.getMotionRange(STICKS[i], source) ?: dev.getMotionRange(STICKS[i])
                maxOf(r?.flat ?: 0f, 0.08f)   // deadzone: at least 8% to stop stick drift
            },
            has(MotionEvent.AXIS_LTRIGGER) || has(MotionEvent.AXIS_BRAKE),
            has(MotionEvent.AXIS_RTRIGGER) || has(MotionEvent.AXIS_GAS),
            has(MotionEvent.AXIS_HAT_X))
    }

    fun onMotion(e: MotionEvent): Boolean {
        if (!isGamepad(e.source) || e.action != MotionEvent.ACTION_MOVE) return false
        val dev = e.device ?: return false
        if (!accept(dev)) return true
        val inf = info(dev, e.source)
        // Deadzone, then rescale so output starts smoothly from 0 instead of jumping.
        fun ax(i: Int): Float {
            val v = e.getAxisValue(STICKS[i]); val f = inf.flat[i]
            return if (abs(v) <= f) 0f else (sign(v) * (abs(v) - f) / (1f - f)).coerceIn(-1f, 1f)
        }
        lx = ax(0); ly = ax(1); rx = ax(2); ry = ax(3)
        if (inf.hasLT) ltAnalog = maxOf(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE))
        if (inf.hasRT) rtAnalog = maxOf(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS))
        if (inf.hasHat) { hatX = e.getAxisValue(MotionEvent.AXIS_HAT_X); hatY = e.getAxisValue(MotionEvent.AXIS_HAT_Y) }
        emit()
        return true
    }

    /** Forget cached axis info (call when controllers connect/disconnect). */
    fun forgetDevices() = axisCache.clear()

    fun reset() {
        buttons.fill(false); ltDigital = false; rtDigital = false; ltAnalog = 0f; rtAnalog = 0f
        hatX = 0f; hatY = 0f; lx = 0f; ly = 0f; rx = 0f; ry = 0f
    }
}

/** An extra controller's state sent as-is (no remapping): for split-screen players on this phone. */
fun passthroughReport(p: PhysState): ByteArray {
    val out = GamepadState()
    for (i in 0 until Pad.COUNT) {
        if (!p.pressed[i]) continue
        when (i) {
            Pad.UP -> out.dpadUp = true
            Pad.DOWN -> out.dpadDown = true
            Pad.LEFT -> out.dpadLeft = true
            Pad.RIGHT -> out.dpadRight = true
            else -> out.buttons = out.buttons or (1 shl Pad.BIT[i])
        }
    }
    out.lt = p.lt; out.rt = p.rt
    out.lx = p.lx; out.ly = p.ly; out.rx = p.rx; out.ry = p.ry
    return out.toReport()
}
