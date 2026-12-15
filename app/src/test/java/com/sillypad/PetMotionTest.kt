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

/** 3D pets: no jitter when nudged back and forth; jumps go crouch -> take-off -> top -> landing -> crouch. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PetMotionTest {
    private lateinit var pet: BuddyView
    private val canvas = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))

    private lateinit var world: PetWorld

    private fun setUp(who: Int) {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        world = PetWorld(act).apply { playground = true }
        val box = FrameLayout(act)
        pet = BuddyView(act, who, null, 0.5f, world).apply { render3d = true; thinking = false }   // still while measured
        box.addView(pet, FrameLayout.LayoutParams(-1, -1)); act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
    }

    private fun run(seconds: Float, each: (Int) -> Unit = {}) = repeat((seconds * 60).toInt()) { i ->
        each(i)
        ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
        pet.draw(canvas)
    }

    private fun standStill() { var n = 0; while (!(pet.standing && pet.anim3d == "idle") && n++ < 600) run(1f / 60f) }

    @Test fun nudgedBackAndForthTheyDontFlipFlop() {
        setUp(BUDDY_STIFFLES); run(2f); standStill()
        val start = pet.turnDeg
        var most = 0f
        run(2f) { i ->
            if (i % 5 == 0) pet.nudgeForTest(if ((i / 5) % 2 == 0) 200f else -200f)    // little bumps, left, right, left...
            var d = kotlin.math.abs(pet.turnDeg - start) % 360f; if (d > 180f) d = 360f - d
            most = maxOf(most, d)
        }
        assertTrue("turned $most degrees from bumps alone", most < 40f)
    }

    @Test fun aJumpWindsUpTakesOffTopsOutAndLands() {
        for (who in listOf(BUDDY_STIFFLES, BUDDY_LARRY)) {
            setUp(who); run(2f); standStill()
            pet.perform(BuddyAct.FROLIC)
            val seen = mutableListOf<String>(); val phases = mutableListOf<Float>()
            run(1.6f) {
                val a = pet.anim3d
                if (seen.lastOrNull() != a) seen.add(a)
                if (a == "leap" || a == "air") phases.add(pet.airPhase)
            }
            val firstJump = seen.indexOfFirst { it == "leap" || it == "air" }
            assertTrue("$who: winds up first: $seen", firstJump > 0 && seen.subList(0, firstJump).contains("crouch"))
            assertTrue("$who: lands in a crouch: $seen", seen.drop(firstJump).contains("crouch"))
            assertTrue("$who: the jump plays from take-off to landing: ${phases.take(3)}..${phases.takeLast(3)}",
                phases.first() < 0.25f && phases.maxOrNull()!! > 0.8f)
        }
    }

    @Test fun slidingDownATiltTheyBraceAndDragTheirHooves() {
        for (who in listOf(BUDDY_STIFFLES, BUDDY_LARRY)) {
            setUp(who); run(2f); standStill()
            world.setDownForTest(4.5f, 8.7f)                                    // the phone tipped about 27 degrees
            val seen = HashSet<String>(); val x0 = pet.px
            run(1.5f) { seen.add(pet.anim3d) }
            assertTrue("$who slid: ${pet.px - x0}", pet.px - x0 > 30f)
            assertTrue("$who braces while sliding: $seen", "brace" in seen)
            world.setDownForTest(0f, 9.8f); run(1.5f)                          // level again
            assertTrue("$who stops bracing on the level: ${pet.anim3d}", pet.anim3d != "brace")
        }
    }
}
