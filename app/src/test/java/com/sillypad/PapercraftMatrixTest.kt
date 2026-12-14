package com.sillypad

import android.graphics.Matrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The papercraft 3D projection: facing, turning round, edge-on, depth. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PapercraftMatrixTest {
    private fun map(yaw: Float, pitch: Float, z: Float, x: Float, y: Float): FloatArray {
        val m = Matrix(); papercraftMatrix(m, yaw, pitch, z, 1000f)
        return floatArrayOf(x, y).also { m.mapPoints(it) }
    }

    @Test fun facingForwardChangesNothing() {
        val p = map(0f, 0f, 0f, 120f, -40f)
        assertEquals(120f, p[0], 0.01f); assertEquals(-40f, p[1], 0.01f)
    }

    @Test fun turnedRoundIsMirrored() {
        val p = map(180f, 0f, 0f, 120f, -40f)
        assertEquals(-120f, p[0], 0.01f); assertEquals(-40f, p[1], 0.01f)
    }

    @Test fun edgeOnIsThin() {
        val p = map(89f, 0f, 0f, 120f, 0f)
        assertTrue("x=${p[0]}", kotlin.math.abs(p[0]) < 5f)
    }

    @Test fun fartherIsSmallerAndTurningShowsDepth() {
        val near = map(0f, 0f, 0f, 100f, 100f); val far = map(0f, 0f, 200f, 100f, 100f)
        assertTrue(far[0] < near[0] && far[1] < near[1])
        // turned a little, a piece set further back shifts sideways against one in front: parallax
        val front = map(30f, 0f, -20f, 0f, 0f); val back = map(30f, 0f, 20f, 0f, 0f)
        assertTrue(back[0] > front[0] + 10f)
    }
}
