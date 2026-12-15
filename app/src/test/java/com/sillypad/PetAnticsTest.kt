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

/** Pet World antics: poop (and the other one sniffing it), Stiffles landing on Larry, Larry's sprint and his fart flight. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PetAnticsTest {
    private lateinit var world: PetWorld
    private lateinit var goat: BuddyView
    private lateinit var llama: BuddyView
    private lateinit var box: FrameLayout
    private val canvas = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))

    private fun setUp() {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        world = PetWorld(act).apply { playground = true }
        box = FrameLayout(act)
        goat = BuddyView(act, BUDDY_STIFFLES, null, 0.6f, world).apply { render3d = true; thinking = false }
        llama = BuddyView(act, BUDDY_LARRY, null, 0.6f, world).apply { render3d = true; thinking = false }
        box.addView(llama, FrameLayout.LayoutParams(-1, -1)); box.addView(goat, FrameLayout.LayoutParams(-1, -1))
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
        run(2.5f)
    }

    private fun run(seconds: Float, each: () -> Unit = {}) = repeat((seconds * 60).toInt()) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
        world.stepToys(0.016f, box.width.toFloat(), box.height.toFloat(), 230f * box.resources.displayMetrics.density)
        box.draw(canvas); each()
    }

    @Test fun afterAMealTheyGoAndTheOtherComesToSniff() {
        setUp()
        goat.noticeChance = 1.0; llama.admireChance = 0.0
        llama.poopForTest()
        run(1.6f)
        assertEquals("one pile left behind", 1, world.poops().size)
        val seen = mutableSetOf<String>()
        run(12f) { seen += goat.goalName; seen += goat.moodName }
        assertTrue("Stiffles comes over to sniff it: $seen", "SNIFF_POOP" in seen && "SNIFF" in seen)
    }

    @Test fun stifflesLandsOnLarryAndSquishesHim() {
        setUp()
        assertTrue("an aimed leap", goat.pounceForTest(llama))
        var flattest = 0f
        run(2f) { flattest = maxOf(flattest, llama.squashAmount) }
        assertEquals("landed on him once", 1, llama.squishes)
        assertTrue("Larry squished flat ($flattest)", flattest > 0.4f)
    }

    @Test fun larryFliesOnAFartAndComesBackDown() {
        setUp()
        val floorY = llama.py; val startX = llama.px
        llama.flyForTest()
        var highest = 0f; var farthest = 0f
        run(1.5f) { highest = maxOf(highest, floorY - llama.py); farthest = maxOf(farthest, kotlin.math.abs(llama.px - startX)) }
        assertTrue("up off the ground (${highest}px, body ${llama.radius}px)", highest > llama.radius * 1.2f)
        assertTrue("across the meadow (${farthest}px)", farthest > llama.radius * 2f)
        run(2.5f)
        assertTrue("back on his feet", llama.standing)
        assertEquals(1, llama.flights)
    }

    @Test fun larryNeverScootsToDinner() {
        setUp()
        val far = llama.radius * 6f
        val ways = (0 until 300).map { llama.travelChoiceForTest(far, food = true) }.toSet()
        assertTrue("food: $ways", "SCOOT" !in ways)
    }
}
