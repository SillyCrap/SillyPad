package com.sillypad

import org.junit.Assert.*
import org.junit.Test

class StickClickGestureTest {
    @Test fun secondTouchImmediatelyHoldsAndDragDoesNotUnclick() {
        val g = StickClickGesture()
        assertFalse(g.down(1000, 0f, 0f))
        assertFalse(g.up(1060, .1f, 0f))
        assertTrue(g.down(1180, 0f, .1f))
        assertTrue(g.clicked)
        g.move(-1f, .8f)
        assertTrue(g.clicked)
        assertTrue(g.up(5000, -1f, .8f))
        assertFalse(g.clicked)
        assertFalse(g.down(5100, 0f, 0f))
    }
    @Test fun dragEvenIfReturnedToCentreDoesNotPrimeClick() {
        val g = StickClickGesture()
        assertFalse(g.down(1000, 0f, 0f))
        g.move(.9f, .1f)
        g.move(0f, 0f)
        assertFalse(g.up(1060, 0f, 0f))
        assertFalse(g.down(1100, 0f, 0f))
    }
    @Test fun expiredAndLongTapsAndOffCentreDoNotPrime() {
        val g = StickClickGesture()
        g.down(1000, 0f, 0f); g.up(1080, 0f, 0f)
        assertFalse(g.down(1450, 0f, 0f))
        g.up(2000, 0f, 0f)
        assertFalse(g.down(2050, 0f, 0f))
        g.up(2080, .9f, 0f)
        assertFalse(g.down(2100, 0f, 0f))
        g.up(2140, 0f, 0f)
        assertFalse(g.down(2180, .7f, 0f))
    }
    @Test fun independentSticksAndCancellation() {
        val l = StickClickGesture(); val r = StickClickGesture()
        l.down(1000, 0f, 0f); l.up(1060, 0f, 0f)
        assertFalse(r.down(1100, 0f, 0f)); r.up(1120, 0f, 0f)
        assertTrue(l.down(1150, 0f, 0f))
        assertTrue(r.down(1160, 0f, 0f))
        assertTrue(l.reset()); assertFalse(l.clicked); assertTrue(r.clicked)
        assertTrue(r.up(1260, 0f, 0f, cancelled = true))
        assertFalse(r.down(1300, 0f, 0f))
        assertFalse(l.down(1300, 0f, 0f))
    }
    @Test fun resetDisarmsPrimedTapAndNeverFabricatesClick() {
        val g = StickClickGesture()
        g.down(1000, 0f, 0f); g.up(1050, 0f, 0f)
        assertFalse(g.reset()); assertFalse(g.down(1080, 0f, 0f))
        g.reset(); assertFalse(g.up(1100, 0f, 0f, cancelled = true))
        assertFalse(g.down(1150, 0f, 0f))
    }
}
