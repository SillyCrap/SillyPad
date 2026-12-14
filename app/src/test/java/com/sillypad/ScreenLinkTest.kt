package com.sillypad

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The phone's second screen against the real Python bridge (bridge/screen_e2e_server.py):
 * pick a window's bottom half, get its picture, tap it, and check where the PC clicked.
 * Opt-in: ./gradlew testDebugUnitTest -PscreenE2E   (needs python3 with Pillow)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class ScreenLinkTest {
    @Test fun endToEnd() {
        assumeTrue(System.getProperty("screenE2E") != null)
        val script = File("../bridge/screen_e2e_server.py").absoluteFile
        val proc = ProcessBuilder("python3", script.path, "20").redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader()
        try {
            val port = out.readLine().removePrefix("PORT ").trim().toInt()
            val frames = mutableListOf<Bitmap>(); val statuses = mutableListOf<String>()
            var list: List<Pair<String, String>> = emptyList()
            val link = ScreenLink("phoneE2E", object : ScreenLink.Listener {
                override fun onScreenFrame(bmp: Bitmap, done: () -> Unit) { frames.add(bmp.copy(Bitmap.Config.ARGB_8888, false)); done() }
                override fun onScreenStatus(text: String) { statuses.add(text) }
                override fun onScreenList(windows: List<Pair<String, String>>) { list = windows }
            })
            link.start(NetLink.Bridge("127.0.0.1", port, "x", "E2E"))
            fun pump(ms: Long, until: () -> Boolean) {
                val end = System.currentTimeMillis() + ms
                while (System.currentTimeMillis() < end && !until()) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
            }
            pump(5000) { statuses.any { it.startsWith("Pick a window") } }
            assertTrue(statuses.toString(), statuses.any { it.startsWith("Pick a window") })
            link.requestList()
            pump(5000) { list.isNotEmpty() }
            assertEquals("melonDS 1.0", list.first().second)
            link.select(list.first().first, "bottom", "balanced", list.first().second)
            pump(5000) { frames.isNotEmpty() }
            val f = frames.first()
            assertEquals(256, f.width); assertEquals(192, f.height)
            val c = f.getPixel(128, 96)
            assertTrue("bottom half is blue: ${Integer.toHexString(c)}", Color.blue(c) > 200 && Color.red(c) < 60)
            pump(3000) { frames.size >= 2 || true }
            // tap the centre of the picture: the PC should click the centre of the bottom screen
            link.touch(ScreenLink.TOUCH_DOWN, 0.5f, 0.5f)
            link.touch(ScreenLink.TOUCH_UP, 0.5f, 0.5f)
            val touches = mutableListOf<String>()
            val end = System.currentTimeMillis() + 5000
            while (touches.size < 2 && System.currentTimeMillis() < end) {
                val line = out.readLine() ?: break
                if (line.startsWith("TOUCH")) touches.add(line)
            }
            assertEquals(listOf("TOUCH 0 228 338", "TOUCH 2 228 338"), touches)
            link.stop()
        } finally {
            proc.destroy()
        }
    }
}
