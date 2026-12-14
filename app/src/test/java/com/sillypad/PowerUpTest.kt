package com.sillypad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

/** Power-ups: they race for one, eat it, get the power, and it wears off. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PowerUpTest {
    private lateinit var goat: BuddyView
    private lateinit var llama: BuddyView
    private lateinit var world: PetWorld
    private val canvas = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))

    private fun setUp() {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        world = PetWorld(act).apply { playground = true }
        val box = FrameLayout(act)
        goat = BuddyView(act, BUDDY_STIFFLES, null, 0.5f, world)
        llama = BuddyView(act, BUDDY_LARRY, null, 0.5f, world)
        box.addView(goat, FrameLayout.LayoutParams(-1, -1)); box.addView(llama, FrameLayout.LayoutParams(-1, -1))
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
    }

    private fun run(seconds: Float, each: (Int) -> Unit = {}) = repeat((seconds * 60).toInt()) { i ->
        ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
        world.stepToys(0.016f, goat.width.toFloat(), goat.height.toFloat(), 600f)
        goat.draw(canvas); llama.draw(canvas)
        each(i)
    }

    @Test fun aPowerUpBeatsEverythingElse() {
        val b = BuddyBrain(BUDDY_STIFFLES)
        val c = (0 until 2000).map { b.choose(BuddyContext(powerUp = true, treat = true, ball = true)) }.groupingBy { it }.eachCount()
        assertTrue("$c", (c[BuddyAct.GET_POWER] ?: 0) > 1000)
        assertEquals(0, (0 until 500).count { b.choose(BuddyContext()) == BuddyAct.GET_POWER })
    }

    @Test fun theyRaceForItGetThePowerAndItWearsOff() {
        setUp(); run(2f)
        val h0 = goat.heightPx
        world.toys.add(Toy(Toy.POWER, goat.width * 0.5f, goat.height - 70f, 20f, PowerUp.GIANT.icon, PowerUp.GIANT))
        var who: BuddyView? = null; var got: PowerUp? = null; var biggest = 0f
        run(6f) {
            if (who == null) who = listOf(goat, llama).firstOrNull { it.power != null }?.also { got = it.power }
            who?.let { biggest = maxOf(biggest, it.heightPx) }
        }
        val p = who ?: error("nobody got the power-up (goat ${goat.px},${goat.py} llama ${llama.px},${llama.py})")
        assertEquals(PowerUp.GIANT, got)
        assertTrue("the power-up is used up", world.powerUps().isEmpty())
        assertTrue("giant: $biggest vs $h0", biggest > h0 * 1.8f)
        run(12f)
        assertNull("it wears off", p.power)
        run(2f)
        assertTrue("back to normal size: ${p.heightPx} vs $h0", kotlin.math.abs(p.heightPx - h0) < h0 * 0.05f)
    }

    @Test fun rainbowPowerSendsTheOtherOneFlying() {
        setUp(); run(2f)
        llama.startPower(PowerUp.RAINBOW)
        var knocked = false
        run(8f) { if (goat.flung) knocked = true }
        assertTrue("Larry, rainbow-powered, should charge Stiffles and knock him flying", knocked)
    }

    @Test fun aBoxingMatchEndsInAKnockout() {
        setUp(); run(2f)
        goat.startPower(PowerUp.BOXING)
        var bothGloved = false; var ko = false; val goatAnims = HashSet<String>(); val llamaAnims = HashSet<String>()
        var mostHits = 0
        run(16f) {
            if (goat.gloves && llama.gloves) bothGloved = true
            goatAnims.add(goat.anim3d); llamaAnims.add(llama.anim3d)
            mostHits = maxOf(mostHits, goat.punchesTaken, llama.punchesTaken)
            if (goat.punchesTaken >= 3 || llama.punchesTaken >= 3) ko = true
        }
        assertTrue("the other one gloves up too", bothGloved)
        assertTrue("they box: $goatAnims / $llamaAnims", "box" in goatAnims && "box" in llamaAnims)
        assertTrue("and throw punches", (goatAnims + llamaAnims).any { it == "jab" || it == "hook" })
        assertTrue("three clean hits and it's a K.O. (most hits taken: $mostHits)", ko)
        run(3f)
        assertTrue("gloves off after the match", !goat.gloves && !llama.gloves)
    }
}
