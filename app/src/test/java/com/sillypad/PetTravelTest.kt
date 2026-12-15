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

/** Getting places: Larry sometimes scoots there on his bum, Stiffles sometimes bounds there. Not every time. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PetTravelTest {
    private val canvas = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))

    private fun trips(who: Int): Map<String, Int> {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act).apply { playground = true }
        val box = FrameLayout(act)
        val pet = BuddyView(act, who, null, 0.5f, world).apply { render3d = true }
        box.addView(pet, FrameLayout.LayoutParams(-1, -1))
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
        fun frame() { ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle(); pet.draw(canvas) }
        repeat(150) { frame() }
        val seen = HashMap<String, Int>()
        var scootAnim = false
        repeat(90) {                                      // enough trips that chance can't fail it
            pet.perform(BuddyAct.WANDER)
            var style = ""
            repeat(90) { frame(); if (pet.travelling.isNotEmpty()) style = pet.travelling; if (pet.anim3d == "scoot" && style == "SCOOT") scootAnim = true }
            if (style.isNotEmpty()) seen[style] = (seen[style] ?: 0) + 1
        }
        if (who == BUDDY_LARRY) assertTrue("Larry's scoot shows the scoot animation", scootAnim)
        return seen
    }

    private fun odds(who: Int): Map<String, Int> {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val pet = BuddyView(act, who, null, 0.5f, PetWorld(act))
        val far = pet.heightPx.coerceAtLeast(100f) * 10f
        return (0 until 1000).map { pet.travelChoiceForTest(far) }.groupingBy { it }.eachCount()
    }

    @Test fun howOftenTheyScootOrBound() {
        val larry = odds(BUDDY_LARRY); val goat = odds(BUDDY_STIFFLES)
        assertTrue("Larry scoots about a third of his long trips: $larry", (larry["SCOOT"] ?: 0) in 250..450 && "BOUND" !in larry)
        assertTrue("Stiffles bounds about a third of his: $goat", (goat["BOUND"] ?: 0) in 230..430 && "SCOOT" !in goat)
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val pet = BuddyView(act, BUDDY_LARRY, null, 0.5f, PetWorld(act))
        assertTrue("never when hurrying (a ball to catch)", (0 until 200).none { pet.travelChoiceForTest(5000f, hurry = true) == "SCOOT" })
    }

    @Test fun larryScootsSometimes() {
        val t = trips(BUDDY_LARRY)
        println("Larry: $t")
        assertTrue("scoots on some trips: $t", (t["SCOOT"] ?: 0) >= 1)
        assertTrue("walks on others: $t", (t["WALK"] ?: 0) >= 3)
        assertTrue("never bounds: $t", (t["BOUND"] ?: 0) == 0)
    }

    @Test fun stifflesBoundsSometimes() {
        val t = trips(BUDDY_STIFFLES)
        println("Stiffles: $t")
        assertTrue("bounds on some trips: $t", (t["BOUND"] ?: 0) >= 1)
        assertTrue("walks on others: $t", (t["WALK"] ?: 0) >= 3)
        assertTrue("never scoots: $t", (t["SCOOT"] ?: 0) == 0)
    }
}
