package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Transparent layer over the touchpad that holds the profile's custom buttons.
 * Normal mode: buttons press/hold their action. Edit mode: drag to move, tap to edit.
 * Touches that miss every button fall through to the touchpad underneath.
 */
@SuppressLint("ViewConstructor")
class ButtonLayer(
    ctx: Context,
    private val router: InputRouter,
    private val scheme: Scheme,
    private val profile: Profile,
    private val onMoved: () -> Unit,
    private val onEditRequest: (CustomButton) -> Unit,
) : FrameLayout(ctx) {

    var editing = false
        set(v) { field = v; views.forEach { it.refresh() } }

    private val density = resources.displayMetrics.density
    private val views = mutableListOf<BtnView>()

    init {
        profile.buttons.forEach { addButtonView(it) }
        addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) post { views.forEach { position(it) } }
        }
    }

    fun addButtonView(b: CustomButton) {
        val v = BtnView(b)
        views += v
        val px = (b.sizeDp * density).toInt()
        addView(v, LayoutParams(px, px))
        position(v)
    }

    private fun position(v: BtnView) {
        if (width == 0 || height == 0) return
        val px = (v.data.sizeDp * density).toInt()
        val lp = v.layoutParams as LayoutParams
        lp.width = px; lp.height = px
        lp.leftMargin = (v.data.cx * width - px / 2f).toInt().coerceIn(0, maxOf(0, width - px))
        lp.topMargin = (v.data.cy * height - px / 2f).toInt().coerceIn(0, maxOf(0, height - px))
        v.layoutParams = lp
    }

    @SuppressLint("ClickableViewAccessibility")
    inner class BtnView(val data: CustomButton) : TextView(context) {
        private val bg = GradientDrawable()
        private var toggledOn = false
        private var downRawX = 0f; private var downRawY = 0f
        private var startLeft = 0; private var startTop = 0
        private var moved = false

        init {
            gravity = Gravity.CENTER; setTextColor(scheme.text); textSize = 13f
            setPadding(4, 4, 4, 4); maxLines = 2
            background = bg
            refresh()
            setOnTouchListener { _, e -> if (editing) editTouch(e) else useTouch(e); true }
        }

        fun refresh() {
            text = data.label
            bg.cornerRadius = 16 * density
            bg.setColor(if (toggledOn) scheme.keyDown else (scheme.key and 0x00FFFFFF) or 0xD0000000.toInt())
            if (editing) bg.setStroke((2 * density).toInt(), scheme.accent, 8 * density, 5 * density)
            else bg.setStroke((1 * density).toInt(), (scheme.accent and 0x00FFFFFF) or 0x60000000)
        }

        private fun useTouch(e: MotionEvent) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (data.toggle) {
                        toggledOn = !toggledOn
                        if (toggledOn) router.press(data.action) else router.release(data.action)
                        refresh()
                    } else {
                        router.press(data.action); bg.setColor(scheme.keyDown)
                    }
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (!data.toggle) {
                    router.release(data.action); refresh()
                }
            }
        }

        private fun editTouch(e: MotionEvent) {
            val lp = layoutParams as LayoutParams
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX; downRawY = e.rawY; startLeft = lp.leftMargin; startTop = lp.topMargin; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX; val dy = e.rawY - downRawY
                    if (abs(dx) + abs(dy) > 8 * density) moved = true
                    if (moved) {
                        lp.leftMargin = (startLeft + dx).toInt().coerceIn(0, maxOf(0, this@ButtonLayer.width - width))
                        lp.topMargin = (startTop + dy).toInt().coerceIn(0, maxOf(0, this@ButtonLayer.height - height))
                        layoutParams = lp
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        data.cx = (lp.leftMargin + width / 2f) / this@ButtonLayer.width
                        data.cy = (lp.topMargin + height / 2f) / this@ButtonLayer.height
                        onMoved()
                    } else onEditRequest(data)
                }
            }
        }
    }
}
