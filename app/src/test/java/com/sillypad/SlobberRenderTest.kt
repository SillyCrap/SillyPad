package com.sillypad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.Assume.assumeTrue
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

/** What a lick leaves on the glass, as it dries. Frames go to build/buddy-frames. Opt-in: -PbuddyFrames */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class SlobberRenderTest {
    @Test fun slobber() {
        assumeTrue(System.getProperty("buddyFrames") != null)
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act)
        val box = FrameLayout(act)
        val pet = BuddyView(act, BUDDY_LARRY, null, 0.9f, world).apply { sizeScale = 1.4f }
        box.addView(pet, FrameLayout.LayoutParams(-1, -1)); act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 900, 500)
        val bmp = Bitmap.createBitmap(900, 500, Bitmap.Config.ARGB_8888); val c = Canvas(bmp)
        fun run(ms: Int) = repeat(ms / 16) { ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle(); c.drawColor(Color.rgb(18, 20, 24)); box.draw(c) }
        run(2500)
        repeat(3) { pet.perform(BuddyAct.LICK); run(1800) }
        File("build/buddy-frames").apply { mkdirs() }.let { d -> File(d, "slobber.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }
}
