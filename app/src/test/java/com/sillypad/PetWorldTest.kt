package com.sillypad

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which way is down. Readings are what Android's accelerometer reports (it points up, away from the ground). */
class PetWorldTest {
    private fun down(ax: Float, ay: Float, rot: Int) = PetWorld.screenGravity(ax, ay, rot)
    private fun assertEquals(want: Pair<Float, Float>, got: Pair<Float, Float>) {
        assertEquals("x of $got", want.first, got.first, 0.001f); assertEquals("y of $got", want.second, got.second, 0.001f)
    }

    @Test fun heldUprightTheyFallToTheBottomOfTheScreen() {
        // portrait, upright: the phone's +y axis points up
        assertEquals(0f to 9.8f, down(0f, 9.8f, Surface.ROTATION_0))
        // landscape, top of the phone on the LEFT (rotation 90): the phone's +x axis points up
        assertEquals(0f to 9.8f, down(9.8f, 0f, Surface.ROTATION_90))
        // landscape, top of the phone on the RIGHT (rotation 270): the phone's -x axis points up
        assertEquals(0f to 9.8f, down(-9.8f, 0f, Surface.ROTATION_270))
        // upside-down portrait
        assertEquals(0f to 9.8f, down(0f, -9.8f, Surface.ROTATION_180))
    }

    @Test fun tiltingTheRightSideDownSendsThemRight() {
        // rotation 90: the screen's right edge is the phone's -y end; lowering it makes +y point up (ay > 0)
        val (gx90, gy90) = down(6.9f, 6.9f, Surface.ROTATION_90)
        assertTrue(gx90 > 6f && gy90 > 6f)
        // rotation 270: the screen's right edge is the phone's +y end; lowering it makes ay < 0
        val (gx270, gy270) = down(-6.9f, -6.9f, Surface.ROTATION_270)
        assertTrue(gx270 > 6f && gy270 > 6f)
        // portrait: right edge is +x; lowering it makes ax < 0
        val (gx0, _) = down(-6.9f, 6.9f, Surface.ROTATION_0)
        assertTrue(gx0 > 6f)
    }

    @Test fun lyingFlatTheyStillSettleAtTheBottom() {
        val (gx, gy) = PetWorld.withFloor(0f, 0.3f)
        assertEquals(0f, gx, 0.01f)
        assertTrue(gy >= 5f)
        assertEquals(0f to 9.8f, PetWorld.withFloor(0f, 9.8f))       // held up: real gravity untouched
        // flat but tipped slightly towards the top edge: still a firm pull to the bottom, never weightless
        val (tx, ty) = PetWorld.withFloor(0f, -2.5f)
        assertEquals(0f, tx, 0.01f); assertEquals(5f, ty, 0.01f)
        val (sx, sy) = PetWorld.withFloor(2f, 0f)                    // tipped sideways: leans that way, still 5
        assertTrue(sx > 1f && sy > 4f); assertEquals(5f, kotlin.math.hypot(sx, sy), 0.01f)
    }
}
