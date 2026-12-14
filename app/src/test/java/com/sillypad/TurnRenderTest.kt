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

/** Close-ups of the papercraft look: turning round, and a twirling throw. Opt-in: -PbuddyFrames */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
class TurnRenderTest {
    @Test fun turnAndTwirl() {
        assumeTrue(System.getProperty("buddyFrames") != null)
        val dir = File("build/buddy-frames").apply { mkdirs() }
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val world = PetWorld(act).apply { playground = true }
        val box = FrameLayout(act)
        val pet = BuddyView(act, BUDDY_LARRY, null, 0.5f, world).apply { sizeScale = 1.8f }
        box.addView(pet, FrameLayout.LayoutParams(-1, -1))
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
        val bmp = Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888); val c = Canvas(bmp)
        var n = 0
        fun run(frames: Int, name: String, every: Int, each: (Int) -> Unit = {}) = repeat(frames) { i ->
            each(i)
            ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
            c.drawColor(Color.rgb(36, 52, 40)); box.draw(c)
            if (i % every == 0) {
                val x = pet.px.toInt().coerceIn(260, 1340); val y = pet.py.toInt().coerceIn(260, 460)
                File(dir, "turn_%03d_$name.png".format(n++)).outputStream().use {
                    Bitmap.createBitmap(bmp, x - 260, y - 260, 520, 520).compress(Bitmap.CompressFormat.PNG, 90, it)
                }
            }
        }
        run(90, "settle", 45)
        val left = BooleanArray(Pad.COUNT).also { it[Pad.LEFT] = true }
        pet.controller(PhysState(left)); pet.controller(PhysState())        // d-pad left: turn round
        run(30, "turning", 3)
        val t0 = SystemClock.uptimeMillis()
        fun ev(a: Int, x: Float, y: Float) = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), a, x, y, 0)
        val sx = pet.px; val sy = pet.py
        pet.dispatchTouchEvent(ev(MotionEvent.ACTION_DOWN, sx, sy))
        run(24, "held", 6)
        run(12, "swing", 12) { i -> pet.dispatchTouchEvent(ev(MotionEvent.ACTION_MOVE, sx - i * 30f, sy - i * 14f)) }
        pet.dispatchTouchEvent(ev(MotionEvent.ACTION_UP, sx - 360f, sy - 170f))
        run(60, "twirl", 4)
    }
}
