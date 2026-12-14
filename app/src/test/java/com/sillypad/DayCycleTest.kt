package com.sillypad

import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DayCycleTest {
    @Test fun everyTimeOfDayWorksAndNightIsDark() {
        var h = 0f
        while (h < 24f) { DayCycle.look(h); h += 0.1f }
        val noon = DayCycle.look(12f); val night = DayCycle.look(1f); val sunset = DayCycle.look(18.5f)
        assertTrue(noon.light > sunset.light && sunset.light > night.light)
        assertTrue("stars only at night", night.stars > 0.5f && noon.stars == 0f)
        assertTrue("the moon at night, the sun by day", night.moon && !noon.moon)
        assertTrue("sunset is warm: more red than blue", (sunset.tint shr 16 and 0xFF) > (sunset.tint and 0xFF))
    }

    private fun ch(c: Int, s: Int) = (c shr s) and 0xFF

    /** A fade, not a cut: a minute of the day never changes anything by more than a sliver, sun and moon included. */
    @Test fun nothingJumps() {
        var prev = DayCycle.look(0f)
        var h = 1f / 60
        while (h <= 24f) {
            val l = DayCycle.look(h)
            for (s in intArrayOf(0, 8, 16)) {
                for ((a, b) in listOf(prev.skyTop to l.skyTop, prev.skyBottom to l.skyBottom, prev.tint to l.tint))
                    assertTrue("colour jumped at $h", abs(ch(a, s) - ch(b, s)) <= 5)      // under 2% a minute
            }
            assertTrue("light jumped at $h", abs(prev.light - l.light) < 0.02f)
            assertTrue("stars popped at $h", abs(prev.stars - l.stars) < 0.05f)
            assertTrue("the sun popped at $h", abs(prev.sunA - l.sunA) < 0.05f)
            assertTrue("the moon popped at $h", abs(prev.moonA - l.moonA) < 0.05f)
            prev = l; h += 1f / 60
        }
    }

    @Test fun theSunAndMoonFadeAtTheHorizonAndPassAtDusk() {
        assertEquals(1f, DayCycle.look(12f).sunA, 0.001f); assertEquals(0f, DayCycle.look(12f).moonA, 0.001f)
        assertEquals(1f, DayCycle.look(0f).moonA, 0.001f); assertEquals(0f, DayCycle.look(0f).sunA, 0.001f)
        val dusk = DayCycle.look(19f)
        assertTrue("both in the sky, both part faded", dusk.sunA in 0.05f..0.95f && dusk.moonA in 0.05f..0.95f)
        assertTrue("the setting sun is low", dusk.sunUp < 0.25f)
    }

    /** They travel: up from the horizon, across, and back down, a little each minute, never popping into place. */
    @Test fun theSunAndMoonMoveIntoPlace() {
        assertEquals(0f, DayCycle.look(5.6f).sunUp, 0.01f)                        // sunrise: at the horizon
        assertTrue(DayCycle.look(8f).sunUp > 0.4f && DayCycle.look(12.5f).sunUp > 0.95f)   // climbing, then high at noon
        assertTrue(DayCycle.look(8f).sunX < DayCycle.look(12.5f).sunX)            // left to right
        assertEquals(0f, DayCycle.look(19.4f).sunUp, 0.01f)                       // sunset: back down
        var prev = DayCycle.look(0f); var h = 1f / 60
        while (h <= 24f) {
            val l = DayCycle.look(h)
            if (l.sunA > 0f && prev.sunA > 0f) assertTrue("the sun jumped at $h", abs(l.sunUp - prev.sunUp) < 0.01f && abs(l.sunX - prev.sunX) < 0.01f)
            if (l.moonA > 0f && prev.moonA > 0f) assertTrue("the moon jumped at $h", abs(l.moonUp - prev.moonUp) < 0.01f && abs(l.moonX - prev.moonX) < 0.01f)
            prev = l; h += 1f / 60
        }
    }

    @Test fun skippingAheadGlidesThroughTheHours() {
        val start = DayCycle.hour()
        DayCycle.skip(3f)
        assertEquals("nothing jumps the moment you tap", start, DayCycle.hour(), 0.02f)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1250))
        val mid = (DayCycle.hour() - start + 24f) % 24f
        assertTrue("halfway through, about halfway there: $mid", mid in 1f..2f)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2000))
        assertEquals(3f, (DayCycle.hour() - start + 24f) % 24f, 0.02f)
        DayCycle.offsetHours = 0f
        ShadowSystemClock.advanceBy(Duration.ofMillis(3000))
        SystemClock.uptimeMillis()
    }
}
