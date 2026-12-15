package com.sillypad

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Settings must survive updates: saved and loaded back, and never reset to defaults by a bad read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsKeepTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("sillypad", Context.MODE_PRIVATE)

    private fun custom() = AppState.load(ctx).apply {
        sensitivity = 3.3f; buddyVolume = 0.25f; petsOnPads = true; profiles.add(Profile("My Layout", keyboard = false))
        save(ctx)
    }

    @Test fun settingsComeBack() {
        val id = custom().phoneId
        val st = AppState.load(ctx)
        assertEquals(3.3f, st.sensitivity, 0.001f); assertEquals(0.25f, st.buddyVolume, 0.001f)
        assertTrue(st.petsOnPads); assertTrue(st.profiles.any { it.name == "My Layout" })
        assertEquals("the phone keeps its id (so the PC doesn't ask again)", id, st.phoneId)
    }

    @Test fun whoeverUsedThePresenterBarGetsThePresentationLayoutOnce() {
        AppState.load(ctx).apply { basePresenter = true; save(ctx) }              // 2.3.0: the bar was switched on
        var st = AppState.load(ctx)
        assertEquals(1, st.profiles.count { it.slides })
        st.profiles.removeAll { it.slides }; st.save(ctx)                          // they delete it: it stays deleted
        st = AppState.load(ctx)
        assertEquals(0, st.profiles.count { it.slides })
        AppState.load(ctx).apply { profiles.add(Profile("Mine").also { it.presenter = true }); save(ctx) }
        assertEquals("one layout, not one per switch", 1, AppState.load(ctx).profiles.count { it.slides })
    }

    @Test fun unreadableSettingsFallBackToTheLastGoodOnesNotDefaults() {
        custom(); AppState.load(ctx)                                              // a good load keeps a copy
        prefs.edit().putString("state", "{ this isn't json").commit()             // something went wrong
        val st = AppState.load(ctx)
        assertEquals(3.3f, st.sensitivity, 0.001f)
        assertTrue(st.profiles.any { it.name == "My Layout" })
        assertEquals("the unreadable copy is kept, not lost", "{ this isn't json", prefs.getString("state_unreadable", null))
    }

    @Test fun oneBrokenLayoutDoesntCostTheRest() {
        custom()
        val o = org.json.JSONObject(prefs.getString("state", null)!!)
        o.getJSONArray("profiles").put("not a layout")
        prefs.edit().putString("state", o.toString()).commit()
        val st = AppState.load(ctx)
        assertEquals(3.3f, st.sensitivity, 0.001f); assertTrue(st.profiles.any { it.name == "My Layout" })
    }
}
