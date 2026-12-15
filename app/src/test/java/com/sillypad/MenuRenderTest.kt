package com.sillypad

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The menu, drawn to build/buddy-frames/menu_*.png, to look at the layout colours. Opt-in: -PbuddyFrames */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h800dp-port-xhdpi")
class MenuRenderTest {
    @Test fun menu() {
        assumeTrue(System.getProperty("buddyFrames") != null)
        val dir = File("build/buddy-frames").apply { mkdirs() }
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val st = act.javaClass.getDeclaredField("state").apply { isAccessible = true }.get(act) as AppState
        for (pick in listOf(1, 2)) {
            st.current = pick
            val v = act.javaClass.getDeclaredMethod("drawerContent").apply { isAccessible = true }.invoke(act) as View
            v.setBackgroundColor(st.scheme.bg)
            v.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            v.layout(0, 0, 720, v.measuredHeight)
            val bmp = Bitmap.createBitmap(720, minOf(v.measuredHeight, 2600), Bitmap.Config.ARGB_8888)
            v.draw(Canvas(bmp))
            File(dir, "menu_$pick.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
    }
}
