package com.sillypad

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LayoutColorTest {
    private fun stateWith(vararg names: String) = AppState().also { st -> st.profiles.clear(); names.forEach { st.profiles.add(Profile(it)) } }

    @Test fun everyLayoutGetsItsOwnColour() {
        val st = stateWith("A", "B", "C", "D")
        val colours = st.all.map { st.colorOf(it) }
        assertEquals(LayoutColors.BASE, colours[0])
        assertEquals("the first of your layouts is green", LayoutColors.COLORS[0], colours[1])
        assertEquals("no two layouts share a colour", colours.size, colours.toSet().size)
    }

    @Test fun aColourStaysPutWhenOtherLayoutsGo() {
        val st = stateWith("A", "B", "C")
        val c = st.colorOf(st.profiles[2])
        st.colorOf(st.profiles[0]); st.colorOf(st.profiles[1])
        st.profiles.removeAt(0)
        assertEquals(c, st.colorOf(st.profiles[1]))
    }

    @Test fun theColourIsSavedAndACopyGetsANewOne() {
        val st = stateWith("A")
        val p = st.profiles[0]
        p.color = LayoutColors.COLORS[3]
        assertEquals(LayoutColors.COLORS[3], Profile.fromJson(JSONObject(p.toJson().toString())).color)
        st.profiles.add(p.duplicate("A copy"))
        assertNotEquals(st.colorOf(p), st.colorOf(st.profiles[1]))
    }
}
