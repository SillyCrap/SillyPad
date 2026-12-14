package com.sillypad

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/** Every buddy noise renders, isn't silent, isn't clipped to bits, and fits in a short clip. Writes WAVs to listen to. */
class BuddySynthTest {
    @Test fun allSoundsRender() {
        val dir = File("build/buddy-sounds").apply { mkdirs() }
        for (who in listOf(BUDDY_STIFFLES, BUDDY_LARRY)) for (s in BuddySound.values()) for (v in 0 until 3) {
            val pcm = BuddySynth.make(who, s, v)
            assertTrue("$who $s too short", pcm.size > BuddySynth.RATE / 10)
            assertTrue("$who $s too long", pcm.size < BuddySynth.RATE * 2)
            val rms = Math.sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size)
            assertTrue("$who $s silent ($rms)", rms > 800)
            if (v == 0) wav(File(dir, "${if (who == BUDDY_LARRY) "larry" else "stiffles"}_${s.name.lowercase()}.wav"), pcm)
        }
    }

    /** How bright a sound is: high-frequency energy (differences between samples) against its total energy. */
    private fun brightness(pcm: ShortArray): Double {
        var d = 0.0; var e = 0.0
        for (i in 1 until pcm.size) { val x = pcm[i].toDouble(); val dx = x - pcm[i - 1]; d += dx * dx; e += x * x }
        return d / e.coerceAtLeast(1.0)
    }

    @Test fun aGoatAndALlamaSoundDifferent() {
        for (s in listOf(BuddySound.TAP, BuddySound.HAPPY, BuddySound.HELLO, BuddySound.SAD)) {
            val goat = brightness(BuddySynth.make(BUDDY_STIFFLES, s)); val llama = brightness(BuddySynth.make(BUDDY_LARRY, s))
            assertTrue("$s: Stiffles' nasal bleat should be brighter than Larry's hum ($goat vs $llama)", goat > llama * 1.5)
        }
    }

    private fun wav(f: File, pcm: ShortArray) = RandomAccessFile(f, "rw").use { r ->
        r.setLength(0)
        fun i32(v: Int) = r.write(byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte()))
        fun i16(v: Int) = r.write(byteArrayOf(v.toByte(), (v shr 8).toByte()))
        r.writeBytes("RIFF"); i32(36 + pcm.size * 2); r.writeBytes("WAVEfmt "); i32(16); i16(1); i16(1)
        i32(BuddySynth.RATE); i32(BuddySynth.RATE * 2); i16(2); i16(16); r.writeBytes("data"); i32(pcm.size * 2)
        val b = ByteArray(pcm.size * 2); pcm.forEachIndexed { i, s -> b[2 * i] = s.toByte(); b[2 * i + 1] = (s.toInt() shr 8).toByte() }
        r.write(b)
    }
}
