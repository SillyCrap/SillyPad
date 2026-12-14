package com.sillypad

import org.junit.Assert.assertTrue
import org.junit.Test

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
}
