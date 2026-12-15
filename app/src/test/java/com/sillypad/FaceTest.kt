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

    @Test fun theyLookAtTheBallAndYourFingerAndBlinkWhenSomethingNewCatchesTheirEye() {
        setUp(); run(2f)
        val act = pet.context as android.app.Activity
        val toys = PetToysView(act, pet.worldForTest)
        (pet.parent as FrameLayout).addView(toys, FrameLayout.LayoutParams(-1, -1))
        toys.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        toys.layout(0, 0, 1600, 720)
        toys.throwBall()
        var sawBall = false; var blinked = false
        run(1f) { toys.draw(canvas); if (pet.lookingAt == "ball") sawBall = true; if (pet.blinking) blinked = true }
        assertTrue("a thrown ball catches their eye", sawBall)
        assertTrue("with a blink", blinked)
        assertTrue("and they look toward it (${pet.lookWeight})", pet.lookWeight > 0.5f)
        pet.finger(android.view.MotionEvent.ACTION_DOWN, 0, 100f, 100f); pet.finger(android.view.MotionEvent.ACTION_UP, 0, 100f, 100f)
        run(0.3f) { toys.draw(canvas) }
        assertTrue("a tap: they look at your finger (${pet.lookingAt})", pet.lookingAt == "finger")
        assertTrue(kotlin.math.abs(pet.gazeX - 100f) < 1f && kotlin.math.abs(pet.gazeY - 100f) < 1f)
    }

    @Test fun tappingThemGetsAReaction() {
        for (who in listOf(BUDDY_STIFFLES, BUDDY_LARRY)) {
            setUp(who); run(2.5f)
            val hits = mutableListOf<String>()
            // around where the 3D pet is drawn: its middle, its head end, its back end, a bit up
            val ahead = if (pet.turnDeg < 90f) 1f else -1f
            val spots = listOf(0f to -0.4f, 0.35f to -0.6f, -0.35f to -0.4f, 0f to -0.8f, 0.2f to -0.2f)
            for ((ax, ay) in spots) {
                val x = pet.px + ahead * ax * pet.heightPx; val y = pet.py + ay * pet.heightPx
                val zone = pet.zoneAt(x, y)
                pet.finger(android.view.MotionEvent.ACTION_DOWN, 0, x, y); run(0.1f)
                pet.finger(android.view.MotionEvent.ACTION_UP, 0, x, y)
                var reacted = false
                run(0.8f) { if (pet.anim3d != "idle" || pet.mouthOpen > 0f) reacted = true }
                hits.add("($ax,$ay) zone=$zone reacted=$reacted")
                run(1.5f)
            }
            println("TAPS $who ${pet.px},${pet.py} h=${pet.heightPx} $hits")
            assertTrue("$who: taps on them get a reaction: $hits", hits.count { it.endsWith("reacted=true") } >= 3)
        }
    }
}
