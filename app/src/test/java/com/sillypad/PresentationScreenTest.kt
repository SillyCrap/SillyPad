package com.sillypad

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import org.junit.Assert.assertEquals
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

/** The Presentation layout turns the phone upright; other layouts stay landscape. Saves a screenshot. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-port-xhdpi")
class PresentationScreenTest {
    @Test fun presentationIsUpright() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        AppState().apply {
            profiles.add(Profile.presentation()); current = all.lastIndex
            menuDiscovered = true; setupOffered = true; petsEverywhere = false
        }.save(ctx)
        val ctl = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act = ctl.get()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, act.requestedOrientation)
        val root = act.window.decorView
        val bmp = Bitmap.createBitmap(root.width.coerceAtLeast(1), root.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        repeat(30) { ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle() }
        root.draw(Canvas(bmp))
        File("build/buddy-frames").apply { mkdirs() }.let { d -> File(d, "presentation.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        ctl.pause().stop().destroy()

        AppState().apply { current = 0; menuDiscovered = true; setupOffered = true }.save(ctx)    // Keyboard & Mouse
        val ctl2 = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, ctl2.get().requestedOrientation)
        ctl2.pause().stop().destroy()
    }
}
