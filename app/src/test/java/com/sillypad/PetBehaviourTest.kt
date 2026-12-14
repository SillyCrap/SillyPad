package com.sillypad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Pet behaviour on a simulated phone: things that once went wrong. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PetBehaviourTest {
    private lateinit var pet: BuddyView
    private lateinit var world: PetWorld
    private val canvas = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))

    private fun setUp(who: Int = BUDDY_STIFFLES, setup: PetWorld.() -> Unit = {}) {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        world = PetWorld(act).apply(setup)
        val box = FrameLayout(act)
        pet = BuddyView(act, who, null, 0.5f, world)
        box.addView(pet, FrameLayout.LayoutParams(-1, -1))
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
    }

    private fun run(seconds: Float, each: (Int) -> Unit = {}) = repeat((seconds * 60).toInt()) { i ->
        each(i)
        ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
        pet.draw(canvas)
    }

    @Test fun driftingOffTheLeftEdgeReallyLeaves() {
        setUp { floaty = true; playground = false; setDownForTest(-9.8f, 0f) }        // floaty, "down" is to the left
        run(1f)
        pet.driftNow()
        var sawMiddle = false
        run(15f) { if (pet.away.not() && pet.px > 700f && it > 60) sawMiddle = true }
        assertTrue("should drift off the left and peek, at ${pet.px}", pet.away)
        assertFalse("jumped back to the middle instead of leaving", sawMiddle)
    }

    @Test fun strokingInPetWorldIsPettingNotAPickUp() {
        setUp { playground = true }
        run(2f)                                                     // landed
        val t0 = SystemClock.uptimeMillis()
        val x = pet.px; val y = pet.py
        pet.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x, y, 0))
        run(0.6f) { i -> pet.dispatchTouchEvent(MotionEvent.obtain(t0, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x + (i % 10) * 6f, y, 0)) }
        assertFalse("a slow stroke must not pick the pet up", pet.isHeld)
        pet.dispatchTouchEvent(MotionEvent.obtain(t0, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0))
        // holding still does pick it up
        val t1 = SystemClock.uptimeMillis()
        pet.dispatchTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, pet.px, pet.py, 0))
        run(0.5f)
        assertTrue("holding still picks the pet up", pet.isHeld)
    }

    @Test fun floatyPetsStillLandAndStand() {
        setUp { floaty = true; playground = true }                  // Pet World: no drifting away
        // They may hop or backflip now and then (and floaty hops last a while), so: do they land and stand at all?
        var run = 0; var best = 0
        run(20f) { if (pet.standing) { run++; best = maxOf(best, run) } else run = 0 }
        assertTrue("should land and stand on the floor even with floaty gravity (longest stand $best frames)", best >= 15)
    }

    @Test fun anOffScreenPetIgnoresWhatHappens() {
        setUp { floaty = true; playground = false }
        run(1f); pet.driftNow(); run(15f)
        assertTrue(pet.away)
        pet.mashed(1); pet.rumble(1f, 1f); pet.shaken()
        assertTrue("still away, not charging about off screen", pet.away)
    }

    @Test fun upgradingFrom2_0KeepsYourPet() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("sillypad", 0).edit()
            .putString("state", JSONObject().put("buddy", BUDDY_LARRY).toString()).commit()
        val st = AppState.load(ctx)
        assertTrue(st.petsEverywhere)
        assertEquals(BUDDY_LARRY, st.playPets)
        ctx.getSharedPreferences("sillypad", 0).edit().putString("state", JSONObject().toString()).commit()
        assertFalse("new installs start with pets off", AppState.load(ctx).petsEverywhere)
    }
}
