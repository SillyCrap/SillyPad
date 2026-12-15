package com.sillypad

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorManager
import android.view.Surface
import android.view.View
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * The whole chain on a "phone": accelerometer readings -> which way is down -> where the pet ends up.
 * (2.0 had landscape upside down: the pets fell to the top and looked like they were floating.)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PetGravityTest {
    @Test fun petsFallWhereverDownIs() {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val sm = act.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val accel = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        shadowOf(sm).addSensor(accel)
        val world = PetWorld(act).apply { rotationOverride = Surface.ROTATION_90 }    // landscape, top of the phone on the left
        val pet = BuddyView(act, BUDDY_STIFFLES, null, 0.5f, world).apply { thinking = false }   // only gravity moves it here
        act.setContentView(pet)
        pet.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        pet.layout(0, 0, 1600, 720)
        val canvas = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))

        fun hold(ax: Float, ay: Float, seconds: Float) {
            repeat((seconds * 60).toInt()) {
                shadowOf(sm).sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(accel)
                    .setValues(floatArrayOf(ax, ay, 0.5f)).setTimestamp(System.nanoTime()).build())
                ShadowSystemClock.advanceBy(Duration.ofMillis(16))
                pet.draw(canvas)
            }
        }

        hold(9.8f, 0f, 2.5f)                                    // held upright in landscape
        assertTrue("should rest on the bottom edge, y=${pet.py}", pet.py > 720 * 0.7f)
        val before = pet.px
        hold(6.9f, 6.9f, 4f)                                    // tilt the right side down
        assertTrue("should slide right, x=$before -> ${pet.px}", pet.px > 1600 * 0.7f && pet.px > before + 300)
        hold(-9.8f, 0f, 2.5f)                                   // turned upside down: falls to the other end
        assertTrue("should fall to the top edge now, y=${pet.py}", pet.py < 720 * 0.3f)
    }
}
