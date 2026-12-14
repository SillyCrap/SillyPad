package com.sillypad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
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

/** Pet World from late afternoon through dusk into night, by the 🌗 skip. Frames go to build/buddy-frames. Opt-in: -PbuddyFrames */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
class DayFadeRenderTest {
    @Test fun dusk() {
        assumeTrue(System.getProperty("buddyFrames") != null)
        val dir = File("build/buddy-frames").apply { mkdirs() }
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act).apply { playground = true }
        val box = FrameLayout(act)
        val meadow = PetMeadowView(act, world, SCHEMES[0])
        val goat = BuddyView(act, BUDDY_STIFFLES, null, 0.8f, world).apply { sizeScale = 1.3f }
        val llama = BuddyView(act, BUDDY_LARRY, null, 0.8f, world).apply { sizeScale = 1.3f }
        for (v in listOf(meadow, goat, llama)) box.addView(v, FrameLayout.LayoutParams(-1, -1))
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
        val bmp = Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888); val c = Canvas(bmp)
        DayCycle.offsetHours = 17.5f - (DayCycle.hour() - DayCycle.offsetHours)        // half past five
        fun run(ms: Long, name: String? = null) {
            repeat((ms / 16).toInt()) { ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle(); box.draw(c) }   // the pets move as they draw
            if (name != null) { File(dir, "dusk_$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) } }
        }
        run(3000, "0")
        var n = 1
        repeat(2) { DayCycle.skip(1.5f); repeat(6) { run(420, "${n++}") } }       // 17:30 → 19:00 → 20:30
        DayCycle.offsetHours = 0f
    }
}
