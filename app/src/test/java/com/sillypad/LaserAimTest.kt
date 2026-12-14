package com.sillypad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The laser dot follows where the back of the phone points, however it's held. */
class LaserAimTest {
    private fun turn(g: FloatArray, w: FloatArray): LaserAim = LaserAim().apply { repeat(10) { step(w, g, 0.01f) } }

    @Test fun uprightPortrait() {
        val up = floatArrayOf(0f, 9.8f, 0f)                       // screen facing you, top up
        assertTrue("turn left: dot goes left", turn(up, floatArrayOf(0f, 1f, 0f)).x < 0.5f)
        assertTrue("turn right: dot goes right", turn(up, floatArrayOf(0f, -1f, 0f)).x > 0.5f)
        assertTrue("tilt up: dot goes up", turn(up, floatArrayOf(1f, 0f, 0f)).y < 0.5f)
        assertEquals("turning doesn't move it up or down", 0.5f, turn(up, floatArrayOf(0f, 1f, 0f)).y, 0.001f)
    }

    @Test fun landscapeLikeAController() {
        val up = floatArrayOf(9.8f, 0f, 0f)                       // rotated: the phone's top to the left
        assertTrue("turn left: dot goes left", turn(up, floatArrayOf(1f, 0f, 0f)).x < 0.5f)
        assertTrue("tilt up: dot goes up", turn(up, floatArrayOf(0f, -1f, 0f)).y < 0.5f)
    }

    @Test fun tiltedBackAndFlatStillWork() {
        val tilted = floatArrayOf(0f, 6.9f, 6.9f)                 // leaning back 45 degrees
        assertTrue(turn(tilted, floatArrayOf(0f, 0.7f, 0.7f)).x < 0.5f)
        val flat = floatArrayOf(0f, 0f, 9.8f)                     // lying flat, pointing the top at the screen
        assertTrue(turn(flat, floatArrayOf(0f, 0f, 1f)).x < 0.5f)
        assertTrue(turn(flat, floatArrayOf(1f, 0f, 0f)).y < 0.5f)
        assertTrue("stays on the screen", turn(flat, floatArrayOf(0f, 0f, 100f)).x == 0f)
    }
}
