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

/** The 3D face: blinks now and then, lids and brows that follow the mood. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class FaceTest {
    private lateinit var pet: BuddyView
    private val canvas = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))

    private fun setUp(who: Int = BUDDY_STIFFLES) {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act).apply { playground = true }
        val box = FrameLayout(act)
        pet = BuddyView(act, who, null, 0.5f, world).apply { render3d = true; thinking = false }
        box.addView(pet, FrameLayout.LayoutParams(-1, -1)); act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
    }

    private fun run(seconds: Float, each: () -> Unit = {}) = repeat((seconds * 60).toInt()) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle(); pet.draw(canvas); each()
    }

    @Test fun theyBlinkEveryFewSecondsQuickly() {
        setUp(); run(2f)
        var blinks = 0; var wasShut = false; var shutFrames = 0
        run(30f) {
            val shut = pet.eyeOpen < 0.2f
            if (shut && !wasShut) blinks++
            if (shut) shutFrames++
            wasShut = shut
        }
        assertTrue("about one blink every 2 to 6 seconds: $blinks in 30 s", blinks in 5..20)
        assertTrue("a blink is quick: eyes shut ${shutFrames * 16} ms in 30 s", shutFrames * 16 < 30_000 * 0.06)
    }

    @Test fun moodsShowOnTheFace() {
        setUp(); run(2f)
        pet.sleepForTest(); run(2f)
        assertTrue("asleep: eyes shut (${pet.eyeOpen})", pet.eyeOpen < 0.05f)
        var opened = false
        run(5f) { if (pet.eyeOpen > 0.3f) opened = true }
        assertTrue("and no blinking open while asleep", !opened)

        setUp(); run(2f)
        pet.smelled(); run(0.4f)
        assertTrue("startled: eyes wide (${pet.eyeOpen}) and brows up (${pet.browRaiseL})", pet.eyeOpen > 1.05f || pet.blinking)
        assertTrue(pet.browRaiseL > 0.5f)

        setUp(); run(2f)
        pet.chargeForTest(); run(0.5f)
        assertTrue("charging: cross brows (${pet.browTilt})", pet.browTilt > 0.5f)
    }
}
