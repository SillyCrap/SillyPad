package com.sillypad

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h400dp-land-xhdpi")
class LayoutMenuTest {
    @Suppress("UNCHECKED_CAST")
    private fun <T> field(act: MainActivity, name: String): T =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(act) as T

    private fun setField(act: MainActivity, name: String, value: Any) =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(act, value)

    private fun call(act: MainActivity, name: String): Any? =
        MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(act)

    private fun views(v: View): List<View> = listOf(v) + if (v is ViewGroup)
        (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun labels(v: View) = views(v).filterIsInstance<TextView>().map { it.text.toString() }

    private fun clickLabel(v: View, title: String) {
        var target: View = views(v).filterIsInstance<TextView>().first { it.text.toString() == title }
        while (!target.isClickable) target = target.parent as View
        assertTrue("clicked $title", target.performClick())
    }

    private fun layout(act: MainActivity) {
        val root = field<View>(act, "root")
        val dm = act.resources.displayMetrics
        root.measure(View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, dm.widthPixels, dm.heightPixels)
    }

    private fun drawer(act: MainActivity, left: Boolean): ScrollView {
        setField(act, "stripLeft", left)
        layout(act); call(act, "openDrawer"); layout(act)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        layout(act)
        return field(act, "drawer")
    }

    private fun start(configure: AppState.() -> Unit = {}): org.robolectric.android.controller.ActivityController<MainActivity> {
        AppState().apply {
            menuDiscovered = true; setupOffered = true; animations = 0; pets3d = false
            configure()
        }.save(RuntimeEnvironment.getApplication())
        return Robolectric.buildActivity(MainActivity::class.java).setup()
    }

    @Test fun onePetWorldAndOnePresentationEvenWithOldDuplicates() {
        val ctl = start {
            profiles.add(Profile.petPlayground()); profiles.add(Profile.presentation())
            profiles.add(Profile.petPlayground().duplicate("My Pet World"))
        }
        val act = ctl.get()
        val menu = drawer(act, true)
        assertEquals(1, labels(menu).count { it == "Pet World" })
        assertEquals(1, labels(menu).count { it == "Presentation" })
        assertEquals(1, labels(menu).count { it == "My Pet World" })
        assertEquals("saved profiles are not deleted", 3, field<AppState>(act, "state").profiles.count { it.pets })
        assertFalse(labels(menu).any { it.startsWith("THIS LAYOUT:") })
        assertFalse(labels(menu).contains("Controller button mapping"))
        ctl.pause().stop().destroy()
    }

    @Test fun deletedSpecialLayoutsHaveExactlyOneRestoreEntry() {
        val ctl = start { profiles.removeAll { it.pets || it.slides } }
        val act = ctl.get(); val menu = drawer(act, true)
        assertEquals(1, labels(menu).count { it == "Pet World" })
        assertEquals(1, labels(menu).count { it == "Presentation" })
        assertFalse(field<AppState>(act, "state").profiles.any { it.pets || it.slides })
        ctl.pause().stop().destroy()
    }

    @Test fun oldStarterMigrationDoesntMintAnExistingPetLayout() {
        val ctx = RuntimeEnvironment.getApplication()
        AppState().apply { starters = 4 }.save(ctx)
        val loaded = AppState.load(ctx)
        assertEquals(1, loaded.profiles.count { it.pets })
        assertEquals(5, loaded.starters)
        loaded.save(ctx)
        assertEquals(1, AppState.load(ctx).profiles.count { it.pets })
    }

    @Test fun flyoutOpensOnEitherSideWithoutChangingLayoutAndBackOnlyClosesFlyout() {
        for (left in listOf(true, false)) {
            val ctl = start(); val act = ctl.get(); val menu = drawer(act, left)
            clickLabel(menu, "Gaming"); layout(act)
            val fly = field<ScrollView>(act, "layoutFlyout")
            val root = field<View>(act, "root")
            assertEquals("opening just shows options", 0, field<AppState>(act, "state").current)
            assertSame(root, fly.parent)
            assertTrue(labels(fly).containsAll(listOf("Gaming", "Use this layout", "Keyboard", "Layout colour", "Controller button mapping")))
            assertTrue(fly.left >= root.paddingLeft && fly.right <= root.width - root.paddingRight)
            assertTrue(fly.top >= root.paddingTop && fly.bottom <= root.height - root.paddingBottom)
            if (left) assertTrue("submenu is at the drawer's right", fly.left >= menu.right)
            else assertTrue("submenu is at the drawer's left", fly.right <= menu.left)
            assertEquals(true, call(act, "handleBack"))
            assertNull(field<View?>(act, "layoutFlyout"))
            assertSame(menu, field<View>(act, "drawer"))
            assertEquals(true, call(act, "handleBack"))
            assertNull(field<View?>(act, "drawer"))
            ctl.pause().stop().destroy()
        }
    }

    @Test fun useLayoutIsAnExplicitProminentButtonAndActuallySwitches() {
        val ctl = start(); val act = ctl.get(); val menu = drawer(act, true)
        val st = field<AppState>(act, "state")
        val before = st.profile
        clickLabel(menu, "Gaming"); layout(act)
        val fly = field<View>(act, "layoutFlyout")
        val selected = st.all.first { it.name == "Gaming" }
        val button = views(fly).filterIsInstance<Button>().single { it.text.toString() == "Use this layout" }
        val colour = st.colorOf(selected)
        assertSame("preview must not activate the layout", before, st.profile)
        assertTrue("actual full-width button touch target", button.isClickable && button.isFocusable &&
            button.height >= (56 * act.resources.displayMetrics.density).toInt() && button.width > fly.width / 2)
        assertTrue("pressed-state feedback", button.background is RippleDrawable)
        assertEquals("contrast against selected layout color",
            if (Color.luminance(colour) > 0.179f) Color.BLACK else Color.WHITE, button.currentTextColor)
        assertTrue(button.performClick())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700)); layout(act)
        assertSame("only clicking the button switches", selected, st.profile)
        assertNull(field<View?>(act, "layoutFlyout"))
        val activeMenu = drawer(act, true)
        clickLabel(activeMenu, "Gaming"); layout(act)
        val active = views(field<View>(act, "layoutFlyout")).filterIsInstance<Button>()
            .single { it.text.toString() == "Return to layout" }
        assertTrue(active.performClick())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700)); layout(act)
        assertSame(selected, st.profile)
        assertNull(field<View?>(act, "layoutFlyout"))
        ctl.pause().stop().destroy()
    }

    @Test fun settingBelongsToSelectedNotPreviouslyActiveLayout() {
        val ctl = start(); val act = ctl.get(); val menu = drawer(act, true)
        val st = field<AppState>(act, "state")
        clickLabel(menu, "Browsing"); layout(act)
        val fly = field<View>(act, "layoutFlyout")
        val keyboardSwitch = views(fly).filterIsInstance<Switch>().first { it.contentDescription == "Keyboard" }
        val browsing = st.profiles.first { it.name == "Browsing" }
        assertFalse(browsing.keyboard)
        keyboardSwitch.performClick()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700)); layout(act)
        assertSame(browsing, st.profile)
        assertTrue(browsing.keyboard)
        assertTrue("fixed keyboard/mouse default unchanged", st.all.first().keyboard && st.all.first().locked)
        assertNull(field<View?>(act, "layoutFlyout"))
        ctl.pause().stop().destroy()
    }

    @Test fun scrollWheelOnlyExistsWithTheActualTouchpadLayout() {
        val ctl = start {
            profiles.add(Profile("Custom pointer", keyboard = false))
            profiles.add(Profile.presentation())
        }
        val act = ctl.get()
        val st = field<AppState>(act, "state")
        // This is the same switchProfile entry used by the menu's Use layout action.
        val select = MainActivity::class.java.getDeclaredMethod("switchProfile", Int::class.javaPrimitiveType!!)
            .apply { isAccessible = true }
        val modes = listOf("Keyboard & Mouse" to true, "Gaming" to false, "Browsing" to true,
            "Second screen" to false, "Steam Deck" to true, "Pet World" to false,
            "Custom pointer" to true, "Presentation" to false, "Keyboard & Mouse" to true)
        for ((name, expected) in modes) {
            val i = st.all.indexOfFirst { it.name == name }
            assertTrue("known layout $name", i >= 0)
            select.invoke(act, i)
            layout(act)
            val root = field<View>(act, "root")
            val wheel = field<ScrollWheelView?>(act, "wheel")
            val actual = views(root).filterIsInstance<ScrollWheelView>()
            assertEquals("wheel visibility for $name", expected, wheel != null)
            assertEquals("only attached wheels for $name", if (expected) 1 else 0, actual.size)
            assertEquals("actual touchpad for $name", expected, field<TouchpadView?>(act, "touchpad") != null)
            if (expected) assertSame(wheel, actual.single())
            // The side-strip menu still exists in all landscape modes; presentation has its own.
            assertEquals("menu strip for $name", if (name == "Presentation") 0 else 1,
                views(root).filterIsInstance<MenuButton>().size)
        }
        ctl.pause().stop().destroy()
    }

    @Test @Config(sdk = [34], qualifiers = "w400dp-h800dp-port-xhdpi")
    fun narrowPortraitKeepsSidePanelBoundedAndScrollable() {
        val ctl = start { profiles.add(Profile.presentation()); current = all.lastIndex }
        val act = ctl.get(); val menu = drawer(act, true); clickLabel(menu, "Second screen"); layout(act)
        val fly = field<ScrollView>(act, "layoutFlyout"); val root = field<View>(act, "root")
        assertTrue(fly.left >= root.paddingLeft && fly.right <= root.width - root.paddingRight)
        assertTrue(fly.top >= root.paddingTop && fly.bottom <= root.height - root.paddingBottom)
        assertTrue(fly.width > 0 && fly.height > 0)
        assertTrue(labels(fly).containsAll(listOf("Use this layout", "Choose what to show", "Smooth picture", "Controller button mapping")))
        ctl.pause().stop().destroy()
    }
}
