package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * Full landscape keyboard drawn by the app (not the phone's IME), so keys are real
 * press-and-hold keys: hold W to walk, hold Shift+click, etc. Multi-touch aware.
 *
 * Modifiers (Shift/Ctrl/Alt/Win/Fn):
 *  - hold it while pressing another key -> normal combo
 *  - tap it on its own -> it "sticks" for the next key (tap again to cancel)
 */
@SuppressLint("ViewConstructor")
class KeyboardView(ctx: Context, private val hid: HidController, var scheme: Scheme) : View(ctx) {

    private class Key(val label: String, val usage: Int, val w: Float = 1f,
                      val fnLabel: String? = null, val fnUsage: Int = 0) {
        val rect = RectF()
        val isLetter = label.length == 1 && label[0].isLetter()
    }

    private companion object {
        const val FN = -1      // Fn is handled on the phone, never sent
        const val NOOP = -2
        const val HELD = 0; const val USED = 1; const val LATCHED = 2
    }

    private val rows: List<List<Key>> = listOf(
        buildList {
            add(Key("Esc", KeyMap.ESC, 1f, "`", 0x35))
            for (d in listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 0)) {
                val n = if (d == 0) 10 else d
                add(Key(d.toString(), KeyMap.digit(d), 1f, "F$n", KeyMap.f(n)))
            }
            add(Key("-", 0x2D, 1f, "F11", KeyMap.f(11)))
            add(Key("=", 0x2E, 1f, "F12", KeyMap.f(12)))
            add(Key("⌫", KeyMap.BACKSPACE, 1.5f, "Del", KeyMap.DELETE))
        },
        buildList {
            add(Key("Tab", KeyMap.TAB, 1.5f))
            for (ch in "qwertyuiop") add(when (ch) {
                'i' -> Key("i", KeyMap.letter(ch), 1f, "Ins", KeyMap.INSERT)
                'p' -> Key("p", KeyMap.letter(ch), 1f, "PrtSc", KeyMap.PRINT_SCREEN)
                else -> Key(ch.toString(), KeyMap.letter(ch))
            })
            add(Key("[", 0x2F)); add(Key("]", 0x30)); add(Key("\\", 0x31))
        },
        buildList {
            add(Key("Caps", KeyMap.CAPS, 1.75f))
            for (ch in "asdfghjkl") add(Key(ch.toString(), KeyMap.letter(ch)))
            add(Key(";", 0x33)); add(Key("'", 0x34))
            add(Key("Enter", KeyMap.ENTER, 1.75f))
        },
        buildList {
            add(Key("Shift", KeyMap.LSHIFT, 2.25f))
            for (ch in "zxcvbnm") add(Key(ch.toString(), KeyMap.letter(ch)))
            add(Key(",", 0x36)); add(Key(".", 0x37)); add(Key("/", 0x38))
            add(Key("Shift", KeyMap.LSHIFT, 1.25f))
            add(Key("↑", KeyMap.UP, 1f, "PgUp", KeyMap.PAGE_UP))
        },
        buildList {
            add(Key("Ctrl", KeyMap.LCTRL, 1.25f)); add(Key("Win", KeyMap.LGUI, 1.25f)); add(Key("Alt", KeyMap.LALT, 1.25f))
            add(Key("Space", KeyMap.SPACE, 6.25f))
            add(Key("Fn", FN, 1.5f))
            add(Key("←", KeyMap.LEFT, 1f, "Home", KeyMap.HOME))
            add(Key("↓", KeyMap.DOWN, 1f, "PgDn", KeyMap.PAGE_DOWN))
            add(Key("→", KeyMap.RIGHT, 1f, "End", KeyMap.END))
        },
    )

    private val density = resources.displayMetrics.density
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.RIGHT }

    private val active = HashMap<Int, Pair<Key, Int>>()  // pointer id -> (key, usage actually sent)
    private val modState = HashMap<Int, Int>()           // modifier usage (or FN) -> HELD/USED/LATCHED

    private fun isMod(u: Int) = u == FN || KeyMap.isModifier(u)
    private val fnOn get() = modState.containsKey(FN)
    private val shiftOn get() = modState.containsKey(KeyMap.LSHIFT)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val gap = 3 * density
        val rowH = h / rows.size.toFloat()
        rows.forEachIndexed { r, row ->
            val unit = w / row.sumOf { it.w.toDouble() }.toFloat()
            var x = 0f
            for (k in row) {
                k.rect.set(x + gap / 2, r * rowH + gap / 2, x + k.w * unit - gap / 2, (r + 1) * rowH - gap / 2)
                x += k.w * unit
            }
        }
        textPaint.textSize = rowH * 0.36f
        smallPaint.textSize = rowH * 0.22f
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(scheme.bg)
        val radius = 6 * density
        val pressedKeys = active.values.map { it.first }.toSet()
        animating = false
        for (row in rows) for (k in row) {
            val modActive = isMod(k.usage) && modState.containsKey(k.usage)
            keyPaint.color = when {
                k in pressedKeys -> scheme.keyDown
                modActive -> scheme.accent
                k.isLetter || k.label.length == 1 -> scheme.key
                else -> scheme.surface
            }
            // Animation: a pressed key pops up a little; a released key glows briefly as it settles.
            val now = android.os.SystemClock.uptimeMillis()
            if (Fx.full && k in pressedKeys) {
                val t = ((now - (pressAt[k] ?: now)) / 90f).coerceIn(0f, 1f)
                val grow = 0.07f * (1f - (1f - t) * (1f - t))
                val dw = k.rect.width() * grow / 2; val dh = k.rect.height() * grow / 2
                fxRect.set(k.rect.left - dw, k.rect.top - dh, k.rect.right + dw, k.rect.bottom + dh)
                canvas.drawRoundRect(fxRect, radius, radius, keyPaint)
                animating = true
            } else canvas.drawRoundRect(k.rect, radius, radius, keyPaint)
            releasedAt[k]?.let { r ->
                val t = (now - r) / 220f
                if (Fx.on && t < 1f) {
                    glowPaint.color = (scheme.accent and 0x00FFFFFF) or (((1f - t) * 110).toInt() shl 24)
                    canvas.drawRoundRect(k.rect, radius, radius, glowPaint); animating = true
                } else releasedAt.remove(k)
            }

            val showFn = fnOn && k.fnLabel != null
            var label = if (showFn) k.fnLabel!! else k.label
            if (!showFn && k.isLetter && shiftOn) label = label.uppercase()
            textPaint.color = if (modActive && modState[k.usage] == LATCHED) scheme.bg else scheme.text
            val ty = k.rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2
            canvas.drawText(label, k.rect.centerX(), ty, textPaint)
            if (!showFn && k.fnLabel != null) {
                smallPaint.color = scheme.accent
                canvas.drawText(k.fnLabel, k.rect.right - 4 * density, k.rect.top + smallPaint.textSize + 2 * density, smallPaint)
            }
        }
        if (animating) postInvalidateOnAnimation()
    }

    private fun keyAt(x: Float, y: Float): Key? {
        for (row in rows) for (k in row) if (k.rect.contains(x, y)) return k
        // Fall back to nearest key so gaps between keys never swallow a press.
        return rows.flatten().minByOrNull { val dx = it.rect.centerX() - x; val dy = it.rect.centerY() - y; dx * dx + dy * dy }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) requestUnbufferedDispatch(e)
                val i = e.actionIndex
                keyAt(e.getX(i), e.getY(i))?.let { press(e.getPointerId(i), it) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                active.remove(e.getPointerId(e.actionIndex))?.let {
                    release(it.second); releasedAt[it.first] = android.os.SystemClock.uptimeMillis()
                }
            MotionEvent.ACTION_CANCEL -> { active.values.forEach { release(it.second) }; active.clear() }
        }
        invalidate()
        return true
    }

    private val pressAt = HashMap<Key, Long>()
    private val releasedAt = HashMap<Key, Long>()
    private val fxRect = RectF()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var animating = false

    private fun press(pointer: Int, k: Key) {
        pressAt[k] = android.os.SystemClock.uptimeMillis()
        if (isMod(k.usage)) {
            when (modState[k.usage]) {
                LATCHED -> { unlatch(k.usage); active[pointer] = k to NOOP }    // tap again = cancel
                null -> { modState[k.usage] = HELD; if (k.usage != FN) hid.keyDown(k.usage); active[pointer] = k to k.usage }
                else -> active[pointer] = k to NOOP                            // other Shift already held
            }
        } else {
            val u = if (fnOn && k.fnUsage != 0) k.fnUsage else k.usage
            hid.keyDown(u)
            modState.keys.toList().forEach { if (modState[it] == HELD) modState[it] = USED }
            active[pointer] = k to u
        }
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)   // after the key is already on its way
    }

    private fun release(u: Int) {
        if (u == NOOP) return
        if (isMod(u)) {
            when (modState[u]) {
                HELD -> modState[u] = LATCHED              // tapped alone -> sticky for next key
                USED -> { modState.remove(u); if (u != FN) hid.keyUp(u) }
            }
        } else {
            hid.keyUp(u)
            modState.filterValues { it == LATCHED }.keys.toList().forEach { unlatch(it) }
        }
    }

    private fun unlatch(u: Int) { modState.remove(u); if (u != FN) hid.keyUp(u) }

    /** Drop everything (e.g. app lost focus). HidController sends the "all released" report. */
    fun reset() { active.clear(); modState.clear(); invalidate() }
}
