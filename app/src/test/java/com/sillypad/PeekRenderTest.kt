package com.sillypad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/**
 * Floaty gravity on a normal layout: a pet drifts off screen, its head pops up asking for help,
 * and tapping the head brings it floating back. Saves frames when run with -PbuddyFrames.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
class PeekRenderTest {
    @Test fun driftsOffPeeksAndComesBack() {
        val save = System.getProperty("buddyFrames") != null
        val dir = File("build/buddy-frames").apply { mkdirs() }
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act).apply { floaty = true; playground = false }
        val box = FrameLayout(act)
        val goat = BuddyView(act, BUDDY_STIFFLES, null, 0.5f, world)
        box.addView(goat, FrameLayout.LayoutParams(-1, -1))
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
        val bmp = Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888); val c = Canvas(bmp)
        var n = 0
        fun run(seconds: Float, name: String) = repeat((seconds * 60).toInt()) { i ->
            ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
            c.drawColor(Color.rgb(30, 34, 44)); box.draw(c)
            if (save && i % 15 == 0) File(dir, "peek_%03d_$name.png".format(n++)).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
        run(2f, "floating")
        assertFalse(goat.away)
        goat.driftNow()
        run(12f, "drifting")                                     // floaty gravity carries it out the bottom
        assertTrue("should have drifted off, at ${goat.px},${goat.py}", goat.away)
        run(1.5f, "peek")                                        // head pops up with a speech bubble
        val (x, y) = goat.peekTapPoint()
        val t = SystemClock.uptimeMillis()
        assertTrue(goat.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)))
        goat.dispatchTouchEvent(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, x, y, 0))
        assertFalse(goat.away)
        run(3f, "back")
        assertTrue("floated back on screen: ${goat.px},${goat.py}", goat.px in 0f..1600f && goat.py in 0f..720f)
    }
}
