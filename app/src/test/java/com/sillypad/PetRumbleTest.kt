package com.sillypad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** A game rumbles: both pets shiver; Stiffles leaps and then laughs, Larry hmphs and then rides it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PetRumbleTest {
    @Test fun theyFeelItInCharacter() {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act).apply { playground = true }
        val box = FrameLayout(act)
        val goat = BuddyView(act, BUDDY_STIFFLES, null, 0.5f, world).apply { render3d = true }
        val llama = BuddyView(act, BUDDY_LARRY, null, 0.5f, world).apply { render3d = true }
        box.addView(goat, FrameLayout.LayoutParams(-1, -1)); box.addView(llama, FrameLayout.LayoutParams(-1, -1)); act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
        val c = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))
        val seenGoat = HashSet<String>(); val seenLlama = HashSet<String>(); var shook = 0f
        repeat((5.5f * 60).toInt()) { i ->
            if (i > 120 && i % 6 == 0) { val lv = if (i % 24 == 0) 0.9f else 0.5f; goat.rumble(lv, lv); llama.rumble(lv, lv) }   // 3.5 s of a game rumbling
            ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
            goat.draw(c); llama.draw(c)
            if (i > 120) { seenGoat.add(goat.anim3d); seenLlama.add(llama.anim3d); shook = maxOf(shook, kotlin.math.abs(goat.shakeX), kotlin.math.abs(llama.shakeX)) }
        }
        assertTrue("they shiver with it", shook > 0.5f)
        assertTrue("Stiffles leaps and laughs: $seenGoat", "startled" in seenGoat && "laugh" in seenGoat)
        assertTrue("Larry isn't startled, he rides it: $seenLlama", "startled" !in seenLlama && "dance" in seenLlama)
    }
}
