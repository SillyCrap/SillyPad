package com.sillypad

import android.os.Handler
import android.os.Looper
import kotlin.math.sign

/**
 * The "middle man": takes the physical controller + on-screen buttons, applies the
 * active profile's mapping, and produces what the PC sees (gamepad, keys, mouse).
 */
class InputRouter(private val hid: HidController) {

    var profile: Profile = Profile("Default")
        set(v) { releaseAll(); field = v; update() }

    /** Speed of a controller stick used as a mouse. */
    var sensitivity = 1.4f

    private var phys = PhysState()
    private val heldFromController = HashMap<Int, Action>()       // controller input -> key/mouse action held
    private val screenPad = IntArray(Pad.COUNT)                   // on-screen buttons holding pad outputs
    private val stickKeys = arrayOf(HashSet<Int>(), HashSet<Int>()) // keys held by WASD/arrow sticks (L, R)

    // ---------------- actions (shared by controller remaps and on-screen buttons) ----------------

    private fun modUsages(mods: Int) = (0..3).filter { mods and (1 shl it) != 0 }.map { 0xE0 + it }

    fun press(a: Action) {
        when (a.kind) {
            ActionKind.KEY -> { modUsages(a.mods).forEach(hid::keyDown); hid.keyDown(a.code) }
            ActionKind.MOUSE -> hid.mouseButton(a.code, true)
            ActionKind.PAD -> {
                screenPad[a.code]++
                if (a.mods > 0) screenPad[a.mods - 1]++      // second button of a combo
                update()
            }
            ActionKind.NONE -> {}
        }
    }

    fun release(a: Action) {
        when (a.kind) {
            ActionKind.KEY -> { hid.keyUp(a.code); modUsages(a.mods).reversed().forEach(hid::keyUp) }
            ActionKind.MOUSE -> hid.mouseButton(a.code, false)
            ActionKind.PAD -> {
                if (screenPad[a.code] > 0) screenPad[a.code]--
                if (a.mods > 0 && screenPad[a.mods - 1] > 0) screenPad[a.mods - 1]--
                update()
            }
            ActionKind.NONE -> {}
        }
    }

    // ---------------- controller ----------------

    fun onController(p: PhysState) { phys = p; update() }

    private fun analogOf(input: Int) = when (input) { Pad.LT -> phys.lt; Pad.RT -> phys.rt; else -> 1f }

    private fun applyPad(out: GamepadState, target: Int, v: Float) {
        when (target) {
            Pad.UP -> out.dpadUp = true
            Pad.DOWN -> out.dpadDown = true
            Pad.LEFT -> out.dpadLeft = true
            Pad.RIGHT -> out.dpadRight = true
            Pad.LT -> { out.lt = maxOf(out.lt, v); if (v > 0.5f) out.buttons = out.buttons or (1 shl Pad.BIT[Pad.LT]) }
            Pad.RT -> { out.rt = maxOf(out.rt, v); if (v > 0.5f) out.buttons = out.buttons or (1 shl Pad.BIT[Pad.RT]) }
            else -> out.buttons = out.buttons or (1 shl Pad.BIT[target])
        }
    }

    private fun update() {
        val prof = profile
        val out = GamepadState()
        for (i in 0 until Pad.COUNT) {
            val act = prof.mapping[i]
            if (act.kind == ActionKind.PAD) {
                // Analog triggers pass through smoothly (no on/off threshold).
                val down = if (i == Pad.LT || i == Pad.RT) analogOf(i) > 0.02f else phys.pressed[i]
                if (down) {
                    applyPad(out, act.code, analogOf(i))
                    if (act.mods > 0) applyPad(out, act.mods - 1, analogOf(i))   // combo, same report
                }
            } else {
                val down = phys.pressed[i]
                val held = heldFromController[i]
                if (down && held == null && act.kind != ActionKind.NONE) { press(act); heldFromController[i] = act }
                else if (!down && held != null) { release(held); heldFromController.remove(i) }
            }
        }
        for (i in 0 until Pad.COUNT) if (screenPad[i] > 0) applyPad(out, i, 1f)
        stick(prof.leftStick, phys.lx, phys.ly, 0, out)
        stick(prof.rightStick, phys.rx, phys.ry, 1, out)
        // On-screen controller sticks (Gaming layout) take over while they're being used.
        if (sLx != 0f || sLy != 0f) { out.lx = sLx; out.ly = sLy }
        if (sRx != 0f || sRy != 0f) { out.rx = sRx; out.ry = sRy }
        hid.gamepad(out)
        if (needsTicker()) startTicker()
    }

    private fun stick(mode: StickMode, x: Float, y: Float, side: Int, out: GamepadState) {
        when (mode) {
            StickMode.GAMEPAD -> if (side == 0) { out.lx = x; out.ly = y } else { out.rx = x; out.ry = y }
            StickMode.WASD -> dirKeys(side, x, y, KeyMap.letter('w'), KeyMap.letter('a'), KeyMap.letter('s'), KeyMap.letter('d'))
            StickMode.ARROWS -> dirKeys(side, x, y, KeyMap.UP, KeyMap.LEFT, KeyMap.DOWN, KeyMap.RIGHT)
            else -> dirKeys(side, 0f, 0f, 0, 0, 0, 0) // release any keys from a previous mode
        }
    }

    private fun dirKeys(side: Int, x: Float, y: Float, up: Int, left: Int, down: Int, right: Int) {
        val want = HashSet<Int>()
        if (y < -0.5f) want += up; if (y > 0.5f) want += down
        if (x < -0.5f) want += left; if (x > 0.5f) want += right
        val held = stickKeys[side]
        (held - want).forEach { hid.keyUp(it) }
        (want - held).forEach { hid.keyDown(it) }
        held.clear(); held.addAll(want)
    }

    // ---------------- stick-as-mouse / stick-as-scroll ----------------

    private val main = Handler(Looper.getMainLooper())
    private var ticking = false
    private var remX = 0f; private var remY = 0f; private var remScroll = 0f; private var remPan = 0f

    private fun stickFor(mode: StickMode): Pair<Float, Float>? = when (mode) {
        profile.leftStick -> phys.lx to phys.ly
        profile.rightStick -> phys.rx to phys.ry
        else -> null
    }

    private fun needsTicker(): Boolean {
        val p = profile
        fun active(m: StickMode, x: Float, y: Float) = (m == StickMode.MOUSE || m == StickMode.SCROLL) && (x != 0f || y != 0f)
        return active(p.leftStick, phys.lx, phys.ly) || active(p.rightStick, phys.rx, phys.ry)
    }

    private fun startTicker() {
        if (ticking) return
        ticking = true
        main.post(tick)
    }

    private fun curve(v: Float) = sign(v) * v * v   // fine control near center, fast at the edge

    private val tick = object : Runnable {
        override fun run() {
            if (!needsTicker()) { ticking = false; return }
            stickFor(StickMode.MOUSE)?.let { (x, y) ->
                remX += curve(x) * 14f * sensitivity; remY += curve(y) * 14f * sensitivity
                val ix = remX.toInt(); val iy = remY.toInt()
                if (ix != 0 || iy != 0) { hid.mouseMove(ix, iy); remX -= ix; remY -= iy }
            }
            stickFor(StickMode.SCROLL)?.let { (x, y) ->
                remScroll += -curve(y) * 0.35f; remPan += curve(x) * 0.35f
                val v = remScroll.toInt(); val h = remPan.toInt()
                if (v != 0 || h != 0) { hid.scroll(v, h); remScroll -= v; remPan -= h }
            }
            main.postDelayed(this, 8)
        }
    }

    // ---------------- reset ----------------

    // ---------------- on-screen controller sticks ----------------

    private var sLx = 0f; private var sLy = 0f; private var sRx = 0f; private var sRy = 0f

    /** An on-screen stick moved (-1..1 each; y down = positive, like a real controller). */
    fun screenStick(left: Boolean, x: Float, y: Float) {
        if (left) { sLx = x; sLy = y } else { sRx = x; sRy = y }
        update()
    }

    fun releaseAll() {
        sLx = 0f; sLy = 0f; sRx = 0f; sRy = 0f
        heldFromController.values.forEach { release(it) }
        heldFromController.clear()
        screenPad.fill(0)
        stickKeys.forEach { s -> s.forEach { hid.keyUp(it) }; s.clear() }
        phys = PhysState()
        hid.releaseAll()
    }

}
