package com.sillypad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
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

/** Both pets in Pet World, doing things to each other. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PetTogetherTest {
    private lateinit var goat: BuddyView
    private lateinit var llama: BuddyView
    private val canvas = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))

    private fun setUp() {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act).apply { playground = true }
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
        goat.draw(canvas); llama.draw(canvas)
        each(i)
    }

    @Test fun larrySpitsAndStifflesMinds() {
        setUp(); run(2f)
        var flew = false; var hit = false
        for (attempt in 0 until 3) {                                      // a moving target can be missed: Larry tries again
            llama.perform(BuddyAct.SPIT_AT)
            run(2.5f) { if (llama.spitFlying > 0) flew = true; if (goat.anim3d == "startled") hit = true }
            if (hit) break
        }
        if (!flew) println("point-blank: no need to fly")              // squashed together, it lands straight away
        assertTrue("and land on Stiffles (goat at ${goat.px}, llama at ${llama.px})", hit)
    }

    @Test fun tagGoesBackAndForth() {
        setUp(); run(2f)
        llama.perform(BuddyAct.PLAY_TAG)
        var most = 0; var goatRan = false
        run(12f) { most = maxOf(most, llama.tagCount, goat.tagCount); if (goat.anim3d in setOf("walk", "run", "hop", "air", "crouch")) goatRan = true }
        assertTrue("Larry should catch Stiffles at least once", most >= 1)
        assertTrue("Stiffles should run for it", goatRan)
    }

    @Test fun chasingTheirTailSpinsThemRound() {
        setUp(); run(2f)
        goat.thinking = false; llama.thinking = false                  // nobody wanders in (or pounces) mid-spin
        var tries = 0
        while (!(goat.standing && goat.anim3d == "idle") && tries++ < 600) run(1f / 60f)   // between hops
        goat.perform(BuddyAct.TAIL_CHASE)
        var turned = 0f; var last = goat.turnDeg
        run(1.5f) { var d = goat.turnDeg - last; if (d > 180) d -= 360; if (d < -180) d += 360; turned += kotlin.math.abs(d); last = goat.turnDeg }
        assertTrue("should go right round at least once, turned $turned°", turned > 360f)
    }

    @Test fun feetKeepUpWithTheBody() {
        setUp(); goat.render3d = true; llama.render3d = true
        run(2f)
        var worst = 0f; var moving = 0; var scooted = 0; var worstWhat = ""
        for (round in 0 until 4) {
            var tries = 0
            while (!llama.standing && tries++ < 300) run(1f / 60f)            // between hops
            goat.perform(BuddyAct.WANDER); llama.perform(if (round % 2 == 0) BuddyAct.WANDER else BuddyAct.SCOOT)
            run(4f) {
                for (p in listOf(goat, llama)) if (p.standing && p.legRate > 0f) {
                    moving++; if (p.legRate > worst) { worst = p.legRate; worstWhat = "${p.who} ${p.anim3d}" }
                }
                if (llama.anim3d == "scoot") scooted++
            }
        }
        assertTrue("they should get about", moving > 100)
        assertTrue("hooves skate: the legs would have to play ${worst}x ($worstWhat)", worst <= 3.05f)
        assertTrue("Larry should scoot", scooted > 30)
    }

    @Test fun theGoatJumpsHighTheLlamaJumpsFar() {
        setUp(); goat.render3d = true; llama.render3d = true
        run(2f)
        var tries = 0
        while (!(goat.standing && llama.standing) && tries++ < 600) run(1f / 60f)
        goat.perform(BuddyAct.FROLIC); llama.perform(BuddyAct.FROLIC)
        val g0 = goat.py; val l0 = llama.py
        var goatUp = 0f; var llamaUp = 0f; var goatGo = 0f; var llamaGo = 0f
        var gx = goat.px; var lx = llama.px; var leapt = false; var ragdoll = false; var spun = false
        run(3f) {
            goatUp = maxOf(goatUp, g0 - goat.py); llamaUp = maxOf(llamaUp, l0 - llama.py)
            goatGo += kotlin.math.abs(goat.px - gx); llamaGo += kotlin.math.abs(llama.px - lx); gx = goat.px; lx = llama.px
            if (goat.anim3d == "leap" || llama.anim3d == "leap") leapt = true
            if (goat.flung || llama.flung) ragdoll = true
            if (kotlin.math.abs(goat.rollDeg3d) > 30f || kotlin.math.abs(llama.rollDeg3d) > 30f) spun = true
        }
        assertTrue("they should leap", leapt)
        assertTrue("Stiffles is the high jumper: $goatUp vs $llamaUp", goatUp > llamaUp * 1.5f)
        assertTrue("Larry is quick and covers the ground: $llamaGo vs $goatGo", llamaGo > goatGo)
        assertTrue("a happy leap isn't a fling (no floppy ragdoll legs)", !ragdoll)
        assertTrue("no cartwheels in 3D", !spun)
    }
}
