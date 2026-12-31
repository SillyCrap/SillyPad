package com.sillypad

import kotlin.math.hypot

/**
 * One independent stick's tap/tap-and-hold gesture. The first touch must
 * finish near the centre with no drag; the next centred touch presses the
 * click immediately and keeps it down while the thumb moves the stick.
 * No delayed callbacks, global gesture state, or synthetic single-tap click.
 */
internal class StickClickGesture {
    private var firstUp: Long? = null
    private var downAt: Long? = null
    private var tapCandidate = false
    private var startX = 0f
    private var startY = 0f

    var clicked = false
        private set

    fun down(time: Long, x: Float, y: Float): Boolean {
        val centred = hypot(x, y) <= CENTRE
        clicked = centred && firstUp?.let { time - it in 0L..DOUBLE_TAP_MS } == true
        firstUp = null
        downAt = time
        startX = x
        startY = y
        tapCandidate = centred && !clicked
        return clicked
    }

    fun move(x: Float, y: Float) {
        if (hypot(x, y) > CENTRE || hypot(x - startX, y - startY) > SLOP) tapCandidate = false
    }

    /** Returns true only if a held click must be released. */
    fun up(time: Long, x: Float, y: Float, cancelled: Boolean = false): Boolean {
        move(x, y)
        val release = clicked
        firstUp = if (!cancelled && tapCandidate && downAt?.let { time - it in 0L..TAP_MS } == true) time else null
        downAt = null
        tapCandidate = false
        clicked = false
        return release
    }

    /** A cancelled sequence can never prime another tap. */
    fun reset(): Boolean {
        val release = clicked
        firstUp = null
        downAt = null
        tapCandidate = false
        clicked = false
        return release
    }

    private companion object {
        const val TAP_MS = 220L
        const val DOUBLE_TAP_MS = 320L
        const val CENTRE = .38f
        const val SLOP = .26f
    }
}
