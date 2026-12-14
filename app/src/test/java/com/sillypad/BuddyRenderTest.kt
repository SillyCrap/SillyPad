package com.sillypad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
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

/** Renders the buddies through their moods into build/buddy-frames, to look at. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
class BuddyRenderTest {
    private val dir = File("build/buddy-frames").apply { mkdirs() }

    private fun frames(b: BuddyView, name: String, seconds: Float, every: Int = 6) {
        val bmp = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val n = (seconds * 60).toInt()
        for (i in 0 until n) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
            c.drawColor(Color.rgb(30, 34, 44))
            b.draw(c)
            if (i % every == every - 1 || i == n - 1) {
                File(dir, "${name}_%03d.png".format(i)).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
    }

    private fun buddy(who: Int): BuddyView {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val b = BuddyView(act, who, null, 0.6f, PetWorld(act))
        act.setContentView(b)
        b.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        b.layout(0, 0, 1600, 720)
        return b
    }

    @Test fun render() {
        org.junit.Assume.assumeTrue(System.getProperty("buddyFrames") != null)
        for ((who, nm) in listOf(BUDDY_STIFFLES to "stiffles", BUDDY_LARRY to "larry")) {
            val b = buddy(who)
            frames(b, "${nm}_1fall", 1.5f, 15)
            b.perform(BuddyAct.LICK); frames(b, "${nm}_2lick", 1.6f, 12)
            b.mashed(-1); frames(b, "${nm}_3charge", 2.2f, 10)
            b.perform(BuddyAct.SHOW_OFF); frames(b, "${nm}_4flip", 1.2f, 8)
            b.rumble(1f, 1f); frames(b, "${nm}_5startle", 0.5f, 10); b.rumble(0f, 0f)
            // pet the head: find it by stroking across the top of the buddy
            b.finger(MotionEvent.ACTION_DOWN, 0, 0f, 0f); b.finger(MotionEvent.ACTION_UP, 0, 0f, 0f)
            frames(b, "${nm}_6rest", 1.5f, 30)
        }
    }
}
