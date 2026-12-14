package com.sillypad

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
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

/** Both pets in the playground: treats, the ball, a pick-up-and-throw. Frames go to build/buddy-frames. Opt-in: -PbuddyFrames */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
class PlaygroundRenderTest {
    @Test fun playground() {
        assumeTrue(System.getProperty("buddyFrames") != null)
        val dir = File("build/buddy-frames").apply { mkdirs() }
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act).apply { playground = true }
        val box = FrameLayout(act)
        val toys = PetToysView(act, world)
        val goat = BuddyView(act, BUDDY_STIFFLES, null, 0.8f, world).apply { sizeScale = 1.3f }
        val llama = BuddyView(act, BUDDY_LARRY, null, 0.8f, world).apply { sizeScale = 1.3f }
        for (v in listOf(toys, goat, llama)) box.addView(v, FrameLayout.LayoutParams(-1, -1))
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
        val bmp = Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888); val c = Canvas(bmp)
        var frame = 0
        fun run(seconds: Float, name: String, every: Int = 6, each: (Int) -> Unit = {}) {
            repeat((seconds * 60).toInt()) { i ->
                each(i)
                ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
                c.drawColor(Color.rgb(36, 52, 40)); box.draw(c)
                if (i % every == 0) File(dir, "play_%03d_$name.png".format(frame++)).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
            }
        }
        run(1.5f, "land")
        toys.dropTreat(); toys.dropTreat(); toys.dropTreat()
        run(4f, "treats")
        toys.throwBall()
        run(4f, "ball")
        // hold Stiffles, swing him up, and throw him at Larry
        val t0 = SystemClock.uptimeMillis()
        fun ev(a: Int, x: Float, y: Float) = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), a, x, y, 0)
        val sx = goat.px; val sy = goat.py
        goat.dispatchTouchEvent(ev(MotionEvent.ACTION_DOWN, sx, sy))
        run(0.5f, "hold")
        run(0.6f, "swing", 3) { i -> goat.dispatchTouchEvent(ev(MotionEvent.ACTION_MOVE, sx + i * 2f, sy - i * 9f)) }
        run(0.15f, "fling", 2) { i -> goat.dispatchTouchEvent(ev(MotionEvent.ACTION_MOVE, sx + 72 + (llama.px - sx) * i / 9f, sy - 324f + i * 25f)) }
        goat.dispatchTouchEvent(ev(MotionEvent.ACTION_UP, llama.px, sy - 100f))
        run(3f, "thrown")
        llama.perform(BuddyAct.ZOOMIES); run(2f, "zoomies")
        goat.perform(BuddyAct.SCRATCH); llama.perform(BuddyAct.YAWN); run(1.6f, "scratch_yawn")
        goat.perform(BuddyAct.ROLL); llama.perform(BuddyAct.STRETCH); run(1.5f, "roll_stretch")
    }
}
