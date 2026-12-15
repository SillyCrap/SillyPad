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

/** Poop, a pounce and a fart flight, drawn to build/buddy-frames/antics_*.png (the cardboard pets). Opt-in: -PbuddyFrames */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
class AnticsRenderTest {
    @Test fun antics() {
        assumeTrue(System.getProperty("buddyFrames") != null)
        val dir = File("build/buddy-frames").apply { mkdirs() }
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act).apply { playground = true }
        val box = FrameLayout(act)
        val meadow = PetMeadowView(act, world, SCHEMES[0])
        val toys = PetToysView(act, world)
        val goat = BuddyView(act, BUDDY_STIFFLES, null, 0.8f, world).apply { sizeScale = 1.3f; thinking = false; noticeChance = 1.0 }
        val llama = BuddyView(act, BUDDY_LARRY, null, 0.8f, world).apply { sizeScale = 1.3f; thinking = false }
        for (v in listOf(meadow, toys, llama, goat)) box.addView(v, FrameLayout.LayoutParams(-1, -1))
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
        val bmp = Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888); val c = Canvas(bmp)
        fun run(ms: Long, name: String? = null) {
            repeat((ms / 16).toInt()) { ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle(); box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)); box.layout(0, 0, 1600, 720); box.draw(c) }
            if (name != null) File(dir, "antics_$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
        run(2500, "0_start")
        llama.poopForTest(); run(700, "1_squat"); run(900, "2_plop"); run(2500, "3_sniff"); run(1300, "4_verdict")
        run(1500)
        goat.pounceForTest(llama); run(300, "5_leap"); run(250, "6_land"); run(200, "7_squish"); run(1200)
        llama.flyForTest(); run(350, "8_takeoff"); run(400, "9_fly"); run(400, "10_fly")
    }
}
