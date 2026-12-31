package com.sillypad

import android.content.Context
import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w800dp-h400dp-land-mdpi")
class VirtualControllerStickClickTest {
    private data class Touch(val id: Int, val x: Float, val y: Float)
    private class Fixture {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val hid = HidController(ctx)
        val router = InputRouter(hid).apply { profile = Profile.defaults().first { it.controller } }
        val view = VirtualControllerView(ctx, router, SCHEMES.first()).apply { layout(0, 0, 1000, 500) }
        val left = Touch(0, 150f, 310f)
        val right = Touch(1, 630f, 380f)
        fun event(action: Int, time: Long, vararg touches: Touch) {
            val props = touches.map { t -> MotionEvent.PointerProperties().apply { id = t.id; toolType = MotionEvent.TOOL_TYPE_FINGER } }.toTypedArray()
            val coordinates = touches.map { t -> MotionEvent.PointerCoords().apply { x = t.x; y = t.y; pressure = 1f; size = .1f } }.toTypedArray()
            val e = MotionEvent.obtain(1000L, time, action, touches.size, props, coordinates, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { assertTrue(view.onTouchEvent(e)) } finally { e.recycle() }
        }
        fun tap(t: Touch, time: Long) { event(MotionEvent.ACTION_DOWN, time, t); event(MotionEvent.ACTION_UP, time + 60, t) }
        @Suppress("UNCHECKED_CAST")
        fun report(): ByteArray = HidController::class.java.getDeclaredField("lastPad").apply { isAccessible = true }.get(hid) as ByteArray
        fun pressed(which: Int): Boolean {
            val r = report()
            val buttons = (r[0].toInt() and 255) or ((r[1].toInt() and 255) shl 8)
            return buttons and (1 shl Pad.BIT[which]) != 0
        }
        fun axis(off: Int): Int {
            val r = report()
            return ((r[off].toInt() and 255) or ((r[off + 1].toInt() and 255) shl 8)).toShort().toInt()
        }
    }

    @Test fun realReportDoubleTapThenSprintAndRelease() {
        val f = Fixture()
        try {
            f.tap(f.left, 1000); assertFalse(f.pressed(Pad.L3))
            f.event(MotionEvent.ACTION_DOWN, 1180, f.left); assertTrue(f.pressed(Pad.L3))
            f.event(MotionEvent.ACTION_MOVE, 1300, f.left.copy(y = 220f))
            assertTrue(f.pressed(Pad.L3)); assertTrue(f.axis(5) < -20000)
            f.event(MotionEvent.ACTION_UP, 1500, f.left.copy(y = 220f))
            assertFalse(f.pressed(Pad.L3)); assertEquals(0, f.axis(5))
            f.tap(f.right, 2000); assertFalse(f.pressed(Pad.R3))
            f.event(MotionEvent.ACTION_DOWN, 2180, f.right)
            f.event(MotionEvent.ACTION_MOVE, 2200, f.right.copy(x = 710f))
            assertTrue(f.pressed(Pad.R3)); assertTrue(f.axis(7) > 20000)
            f.event(MotionEvent.ACTION_CANCEL, 2300, f.right)
            assertFalse(f.pressed(Pad.R3)); assertEquals(0, f.axis(7))
        } finally { f.hid.stop() }
    }
    @Test fun independentMultitouchNoStealingOrOldSideHitTargets() {
        val f = Fixture()
        try {
            // Both taps can finish in one multi-pointer gesture.
            f.event(MotionEvent.ACTION_DOWN, 1000, f.left)
            f.event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 1010, f.left, f.right)
            f.event(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 1050, f.left, f.right)
            f.event(MotionEvent.ACTION_UP, 1060, f.left)
            f.event(MotionEvent.ACTION_DOWN, 1130, f.left)
            f.event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 1140, f.left, f.right)
            assertTrue(f.pressed(Pad.L3)); assertTrue(f.pressed(Pad.R3))
            val extra = f.left.copy(id = 2)
            f.event(MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 1150, f.left, f.right, extra)
            f.event(MotionEvent.ACTION_POINTER_UP or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 1160, f.left, f.right, extra)
            assertTrue(f.pressed(Pad.L3)); assertTrue(f.pressed(Pad.R3))
            f.resetAndCheck()
            f.tap(Touch(0, 45f, 450f), 2000); f.tap(Touch(0, 765f, 460f), 2400)
            assertFalse(f.pressed(Pad.L3)); assertFalse(f.pressed(Pad.R3))
        } finally { f.hid.stop() }
    }

    private fun Fixture.resetAndCheck() {
        view.reset()
        assertFalse(pressed(Pad.L3)); assertFalse(pressed(Pad.R3))
        assertEquals(0, axis(3)); assertEquals(0, axis(7))
    }

    @Test fun dragCancelAndEditingDoNotPrimeGestureAndExplicitCustomButtonSurvives() {
        val f = Fixture()
        try {
            f.event(MotionEvent.ACTION_DOWN, 1000, f.left)
            f.event(MotionEvent.ACTION_MOVE, 1030, f.left.copy(x = 230f))
            f.event(MotionEvent.ACTION_UP, 1060, f.left)
            f.event(MotionEvent.ACTION_DOWN, 1120, f.left)
            assertFalse(f.pressed(Pad.L3))
            f.event(MotionEvent.ACTION_CANCEL, 1140, f.left)
            f.tap(f.left, 2000)
            f.view.editing = true
            f.event(MotionEvent.ACTION_DOWN, 2100, f.left)
            assertFalse(f.pressed(Pad.L3))
            f.view.editing = false
            f.event(MotionEvent.ACTION_DOWN, 2110, f.left)
            assertFalse(f.pressed(Pad.L3))
            f.event(MotionEvent.ACTION_CANCEL, 2140, f.left)

            // Existing custom explicit assignments still share the normal
            // router reference count; letting go of the stick cannot clear them.
            val custom = Profile.defaults().first { it.controller }.duplicate("My Gaming").apply {
                buttons += CustomButton("Sprint", Action.pad(Pad.L3), .08f, .95f)
                mapping[Pad.R3] = Action.pad(Pad.B)
            }
            val saved = Profile.fromJson(custom.toJson())
            assertTrue(saved.controller)
            assertEquals(Action.pad(Pad.L3), saved.buttons.single().action)
            assertEquals(Action.pad(Pad.B), saved.mapping[Pad.R3])
            f.router.profile = saved
            f.router.press(saved.buttons.single().action)
            f.tap(f.left, 3000)
            f.event(MotionEvent.ACTION_DOWN, 3120, f.left)
            f.event(MotionEvent.ACTION_UP, 3400, f.left)
            assertTrue(f.pressed(Pad.L3))
            f.router.release(Action.pad(Pad.L3))
            assertFalse(f.pressed(Pad.L3))
        } finally { f.hid.stop() }
    }
}
