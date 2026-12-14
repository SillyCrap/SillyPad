package com.sillypad

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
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

/** Starts the real main screen in each starter layout with a buddy, and saves screenshots. Opt-in: -PbuddyFrames */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
class MainScreenSmokeTest {
    @Test fun startsInEveryLayout() {
        assumeTrue(System.getProperty("buddyFrames") != null)
        val dir = File("build/buddy-frames").apply { mkdirs() }
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        for ((i, who) in listOf(0 to BUDDY_STIFFLES, 4 to BUDDY_LARRY, 5 to PETS_BOTH, 1 to BUDDY_NONE)) {
            AppState().apply { current = i; playPets = if (who == BUDDY_NONE) PETS_BOTH else who; petsEverywhere = who != BUDDY_NONE; menuDiscovered = true; setupOffered = true }.save(ctx)
            val ctl = Robolectric.buildActivity(MainActivity::class.java).setup()
            val act = ctl.get()
            val root = act.window.decorView
            val bmp = Bitmap.createBitmap(root.width.coerceAtLeast(1), root.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            repeat(150) { ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle(); root.draw(canvas) }
            File(dir, "main_layout$i.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            ctl.pause().stop().destroy()
        }
    }
}
