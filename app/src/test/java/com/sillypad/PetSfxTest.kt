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
import java.io.File
import java.io.RandomAccessFile
import java.time.Duration

/** Pet World's sound effects render, and play when they should; the 3D backflip and roll go all the way round. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PetSfxTest {
    @Test fun everyEffectRenders() {
        val dir = File("build/buddy-sounds").apply { mkdirs() }
        val seen = HashSet<Int>()
        for (s in PetSound.values()) for (v in 0 until 3) {
            val pcm = SfxSynth.make(s, v)
            assertTrue("$s too short", pcm.size > SfxSynth.let { BuddySynth.RATE / 50 })
            assertTrue("$s too long", pcm.size < BuddySynth.RATE * 2.2)
            val rms = Math.sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size)
            assertTrue("$s silent ($rms)", rms > 600)
            assertTrue("$s clipped", pcm.count { it == Short.MAX_VALUE || it == Short.MIN_VALUE } < 3)
            if (v == 0) { seen.add(pcm.contentHashCode()); wav(File(dir, "sfx_${s.name.lowercase()}.wav"), pcm) }
            assertTrue(SfxSynth.level(s) in 0.05f..1f)
        }
        assertEquals("every effect is its own sound", PetSound.values().size, seen.size)
    }

    private lateinit var world: PetWorld
    private lateinit var toys: PetToysView
    private val heard = ArrayList<PetSound>()
    private val canvas = Canvas(Bitmap.createBitmap(1600, 720, Bitmap.Config.ARGB_8888))
    private val pets = ArrayList<BuddyView>()

    private fun setUp(vararg who: Int, threeD: Boolean = false) {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        world = PetWorld(act).apply { playground = true; sfx = { s, _ -> heard.add(s) } }
        val box = FrameLayout(act)
        toys = PetToysView(act, world); box.addView(toys, FrameLayout.LayoutParams(-1, -1))
        for (w in who) BuddyView(act, w, null, 0.5f, world).apply { render3d = threeD; thinking = !threeD }.also { pets.add(it); box.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        act.setContentView(box)
        box.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        box.layout(0, 0, 1600, 720)
    }

    private fun run(seconds: Float, each: () -> Unit = {}) = repeat((seconds * 60).toInt()) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(16)); shadowOf(Looper.getMainLooper()).idle()
        toys.draw(canvas); pets.forEach { it.draw(canvas) }
        each()
    }

    @Test fun toysBopTokAndSparkle() {
        setUp()
        run(0.5f); heard.clear()
        toys.throwBall(); toys.dropTreat()
        run(3f)
        assertTrue("the ball bops as it bounces: $heard", heard.count { it == PetSound.BOUNCE } >= 2)
        assertTrue("the treat lands with a tok: $heard", PetSound.PLOP in heard)
        heard.clear(); run(2f)
        assertTrue("toys lying still are quiet: $heard", heard.count { it == PetSound.BOUNCE || it == PetSound.PLOP } <= 1)
        toys.spawnPowerUp(PowerUp.SPEED)
        assertTrue(PetSound.SPARKLE in heard)
    }

    @Test fun hoovesClopAndLandingsThump() {
        for ((who, foot) in listOf(BUDDY_STIFFLES to PetSound.CLOP, BUDDY_LARRY to PetSound.PAD)) {
            pets.clear(); heard.clear()
            setUp(who)
            val pet = pets[0]
            run(2.5f); heard.clear()
            pet.perform(BuddyAct.ZOOMIES)                                     // off they go
            run(3f)
            assertTrue("$who: $foot as they run: $heard", foot in heard)
            assertTrue("$who: one sound a stride, not a buzz (${pet.stepsTaken} steps in 3 s)", pet.stepsTaken in 4..80)
            if (who == BUDDY_STIFFLES) {
                heard.clear()
                var tries = 0
                while (!pet.standing && tries++ < 300) run(1f / 60f)
                pet.perform(BuddyAct.SHOW_OFF)
                run(2.5f)
                assertTrue("a big jump lands with a thump: $heard", PetSound.THUMP in heard)
                assertTrue("and Stiffles' bell jingles: $heard", PetSound.JINGLE in heard)
            }
        }
    }

    @Test fun backflipGoesRoundAndLandsUpright() {
        setUp(BUDDY_STIFFLES, threeD = true)
        val goat = pets[0]
        run(2.5f)
        var tries = 0
        while (!goat.standing && tries++ < 300) run(1f / 60f)
        goat.perform(BuddyAct.SHOW_OFF)
        var most = 0f; var prev = 0f; var backwards = false; var upsideDownInAir = false
        run(2.5f) {
            val f = goat.flipDeg3d
            if (f != 0f && f < prev - 0.01f) backwards = true
            if (f in 150f..210f && goat.secondsInAir > 0f) upsideDownInAir = true
            if (f != 0f) prev = f
            most = maxOf(most, f)
        }
        assertTrue("went most of the way round ($most)", most > 300f)
        assertTrue("upside down at the top of the jump", upsideDownInAir)
        assertTrue("never turns back the way it came", !backwards)
        assertEquals("upright again after landing", 0f, goat.flipDeg3d, 0.01f)
    }

    @Test fun rollGoesOverAndBack() {
        setUp(BUDDY_LARRY, threeD = true)
        val llama = pets[0]
        run(2.5f)
        var tries = 0
        while (!llama.standing && tries++ < 300) run(1f / 60f)
        llama.perform(BuddyAct.ROLL)
        var most = 0f
        run(1.5f) { most = maxOf(most, kotlin.math.abs(llama.rollDeg3dTrick)) }
        assertTrue("rolled right over ($most)", most > 300f)
        assertEquals(0f, llama.rollDeg3dTrick, 0.01f)
    }

    private fun wav(f: File, pcm: ShortArray) = RandomAccessFile(f, "rw").use { r ->
        r.setLength(0)
        fun i32(v: Int) = r.write(byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte()))
        fun i16(v: Int) = r.write(byteArrayOf(v.toByte(), (v shr 8).toByte()))
        r.writeBytes("RIFF"); i32(36 + pcm.size * 2); r.writeBytes("WAVEfmt "); i32(16); i16(1); i16(1)
        i32(BuddySynth.RATE); i32(BuddySynth.RATE * 2); i16(2); i16(16); r.writeBytes("data"); i32(pcm.size * 2)
        val b = ByteArray(pcm.size * 2); for (i in pcm.indices) { b[2 * i] = pcm[i].toByte(); b[2 * i + 1] = (pcm[i].toInt() shr 8).toByte() }
        r.write(b)
    }
}
