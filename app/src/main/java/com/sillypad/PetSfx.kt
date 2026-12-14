package com.sillypad

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** Pet World's sound effects (not voices): toys, hooves, the bell, birds and crickets, the cut-scene sting. */
enum class PetSound {
    BOUNCE, KICK, PLOP, SPARKLE, CLOP, PAD, THUMP, JINGLE, BZZT, SCRITCH, SNUFFLE, TUNE, STING, CHIRP, CRICKET, OWL
}

/**
 * The effects, synthesized like the voices (pure maths, no Android): [make] gives 16-bit mono samples at
 * [BuddySynth.RATE]. Each is normalized; how loud it plays is up to the caller (hooves soft, a sting loud).
 */
object SfxSynth {
    private const val RATE = BuddySynth.RATE

    private class Rng(seed: Long) {
        private var s = seed * 2862933555777941757L + 3037000493L
        fun next(): Double { s = s * 6364136223846793005L + 1442695040888963407L; return ((s ushr 11) and 0xFFFFFF).toDouble() / 0xFFFFFF }
        fun bi() = next() * 2 - 1
    }

    /** Band-pass biquad, 0 dB at the centre (the same filter the voices use). */
    private class Band(f: Double, bw: Double) {
        private val b0: Double; private val a1: Double; private val a2: Double
        private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0
        init {
            val w = 2 * PI * f / RATE
            val alpha = sin(w) / (2 * maxOf(0.5, f / bw))
            val a0 = 1 + alpha; b0 = alpha / a0; a1 = -2 * kotlin.math.cos(w) / a0; a2 = (1 - alpha) / a0
        }
        fun run(x: Double): Double {
            val y = b0 * x - b0 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y * 2.5                                       // filtered noise is quieter than a tone: even them up
        }
    }

    private fun tone(out: DoubleArray, at: Double, dur: Double, f: (Double) -> Double, amp: (Double) -> Double, harm: Double = 0.0) {
        var ph = 0.0; val k0 = (at * RATE).toInt()
        for (i in 0 until (dur * RATE).toInt()) {
            val k = k0 + i; if (k >= out.size) break
            val t = i.toDouble() / RATE
            ph += f(t) / RATE
            out[k] += (sin(2 * PI * ph) + harm * sin(4 * PI * ph)) * amp(t) * min(1.0, t / 0.002)
        }
    }

    /** Band-passed noise; [soft] filters it twice, for a duller, rounder sound (no hiss on the edges). */
    private fun noise(out: DoubleArray, rng: Rng, at: Double, dur: Double, f: Double, bw: Double, soft: Boolean = false, amp: (Double) -> Double) {
        val b = Band(f, bw); val b2 = Band(f, bw); val k0 = (at * RATE).toInt()
        for (i in 0 until (dur * RATE).toInt()) {
            val k = k0 + i; if (k >= out.size) break
            val x = b.run(rng.bi())
            out[k] += (if (soft) b2.run(x) else x) * amp(i.toDouble() / RATE)
        }
    }

    fun make(what: PetSound, variant: Int = 0): ShortArray {
        val rng = Rng(what.ordinal * 100L + variant)
        val p = 1.0 + (variant % 3 - 1) * 0.06                                   // a little different each time
        val len = when (what) { PetSound.TUNE -> 2.0; PetSound.STING -> 1.4; PetSound.OWL -> 1.3; PetSound.CRICKET -> 0.9; else -> 0.7 }
        val out = DoubleArray((len * RATE).toInt())
        when (what) {
            PetSound.BOUNCE -> {                                              // a rubber ball: "bop"
                tone(out, 0.0, 0.18, { t -> (260 + 160 * exp(-t * 40)) * p }, { t -> exp(-t * 22) })
                noise(out, rng, 0.0, 0.02, 1800.0, 1500.0) { t -> 0.5 * (1 - t / 0.02) }
            }
            PetSound.KICK -> {                                                // a hoof meets the ball: thock + bop
                tone(out, 0.0, 0.12, { t -> (140 + 120 * exp(-t * 60)) * p }, { t -> exp(-t * 35) })
                noise(out, rng, 0.0, 0.03, 900.0, 700.0) { t -> 0.9 * (1 - t / 0.03) }
                tone(out, 0.03, 0.16, { t -> (330 + 150 * exp(-t * 40)) * p }, { t -> 0.6 * exp(-t * 20) })
            }
            PetSound.PLOP -> {                                                // a treat lands: a little woody "tok"
                tone(out, 0.0, 0.09, { t -> (720 - 300 * t / 0.09) * p }, { t -> exp(-t * 45) })
                noise(out, rng, 0.0, 0.015, 2500.0, 2000.0) { t -> 0.4 * (1 - t / 0.015) }
            }
            PetSound.SPARKLE -> for (k in 0 until 7) {                          // twinkling pings, up and up
                val f = (2200 + 350 * k + 500 * rng.next()) * p
                tone(out, k * 0.07, 0.3, { f }, { t -> 0.5 * exp(-t * 14) }, 0.2)
            }
            PetSound.CLOP -> {                                                // a goat's hard little hoof: "tk"
                noise(out, rng, 0.0, 0.035, 1400.0 * p, 900.0) { t -> exp(-t * 120) }
                tone(out, 0.0, 0.05, { 190.0 * p }, { t -> 0.6 * exp(-t * 90) })
            }
            PetSound.PAD -> {                                                 // a llama's soft padded foot: "puff"
                noise(out, rng, 0.0, 0.08, 420.0 * p, 300.0, soft = true) { t -> sin(PI * t / 0.08) * 0.8 }
                tone(out, 0.0, 0.07, { 110.0 * p }, { t -> 0.5 * exp(-t * 50) })
            }
            PetSound.THUMP -> {                                               // landing: a soft low thud
                tone(out, 0.0, 0.22, { t -> (95 + 60 * exp(-t * 30)) * p }, { t -> exp(-t * 18) })
                noise(out, rng, 0.0, 0.06, 400.0, 350.0) { t -> 0.7 * exp(-t * 50) }
            }
            PetSound.JINGLE -> for (k in 0 until 3) {                           // the bell on Stiffles' collar
                val at = k * (0.06 + 0.03 * rng.next())
                for ((f, a) in listOf(2350.0 to 1.0, 3900.0 to 0.5, 5600.0 to 0.3))
                    tone(out, at, 0.35, { f * p * (1 + 0.004 * k) }, { t -> a * (0.9 - k * 0.2) * exp(-t * 11) })
            }
            PetSound.BZZT -> {                                                // the rumble: an electric buzz
                var ph = 0.0
                for (i in 0 until (0.32 * RATE).toInt()) {
                    val t = i.toDouble() / RATE
                    ph += 118 * p * (1 + 0.05 * sin(2 * PI * 9 * t)) / RATE
                    out[i] += (if (ph % 1.0 < 0.5) 0.6 else -0.6) * sin(PI * min(1.0, t / 0.32)) + rng.bi() * 0.15
                }
            }
            PetSound.SCRITCH -> for (k in 0 until 6) {                          // a hoof scratching an itch
                noise(out, rng, k * 0.075, 0.05, 3200.0 * p, 1800.0) { t -> sin(PI * t / 0.05) }
            }
            PetSound.SNUFFLE -> for (k in 0 until 4) {                          // sniff-sniff-sniff-sniff
                noise(out, rng, k * 0.11, 0.07, (1300.0 + 200 * (k % 2)) * p, 900.0) { t -> sin(PI * t / 0.07) * (if (k == 3) 1.0 else 0.7) }
            }
            PetSound.TUNE -> {                                                // a music box: a bouncy little dance
                val notes = intArrayOf(0, 4, 7, 12, 9, 7, 4, 7, 0, 4, 7, 12, 14, 12)
                for ((i, n) in notes.withIndex()) {
                    val f = 784.0 * Math.pow(2.0, n / 12.0)
                    tone(out, i * 0.13, 0.5, { f }, { t -> 0.45 * exp(-t * 7) }, 0.25)
                    if (i % 4 == 0) tone(out, i * 0.13, 0.4, { f / 4 }, { t -> 0.35 * exp(-t * 6) })   // an oom on the beat
                }
            }
            PetSound.STING -> {                                               // anime cut-in: whoosh, then a bright chord stab
                var b = Band(300.0, 200.0)
                for (i in 0 until (0.35 * RATE).toInt()) {
                    val t = i.toDouble() / (0.35 * RATE)
                    if (i % 64 == 0) b = Band(300.0 + 5000.0 * t * t, 200.0 + 1500.0 * t)
                    out[i] += b.run(rng.bi()) * 1.2 * t
                }
                for (f in doubleArrayOf(523.3, 659.3, 784.0, 1046.5, 1568.0))
                    tone(out, 0.33, 1.0, { f }, { t -> 0.35 * exp(-t * 2.8) * (1 + 0.15 * sin(2 * PI * 6 * t)) }, 0.3)
                noise(out, rng, 0.33, 0.8, 6000.0, 3000.0) { t -> 0.25 * exp(-t * 4) }          // and a shimmer
            }
            PetSound.CHIRP -> {                                               // a small bird: two or three quick tweets
                val n = 2 + variant % 2
                for (k in 0 until n) {
                    val top = (3600 + 900 * rng.next()) * p
                    tone(out, k * 0.11, 0.075, { t -> top - 1500 * t / 0.075 + 250 * sin(2 * PI * 60 * t) }, { t -> sin(PI * t / 0.075) })
                }
            }
            PetSound.CRICKET -> for (burst in 0 until 3) {                      // chirr-chirr-chirr
                for (pulse in 0 until 4) {
                    val at = burst * 0.28 + pulse * 0.028
                    tone(out, at, 0.022, { 4600.0 * p }, { t -> sin(PI * t / 0.022) * 0.8 })
                }
            }
            PetSound.OWL -> for ((k, d) in listOf(0.0 to 0.45, 0.6 to 0.2, 0.85 to 0.42).withIndex()) {   // hoo... hoo-hoo
                val (at, dur) = d
                tone(out, at, dur, { t -> (370 - 25 * t / dur - (if (k == 0) 0 else 15)) * p }, { t -> sin(PI * t / dur) * 0.8 })
                noise(out, rng, at, dur, 380.0, 150.0) { t -> sin(PI * t / dur) * 0.15 }
            }
        }
        val peak = out.maxOf { abs(it) }.takeIf { it > 1e-9 } ?: 1.0
        var last = out.size - 1
        while (last > 0 && abs(out[last]) < peak * 0.002) last--
        val n = min(out.size, last + 90)
        return ShortArray(n) { i ->
            val edge = min(1.0, (n - 1 - i) / 88.0)
            (out[i] / peak * 0.85 * edge * 32767).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** How loud each one plays next to a pet's voice (hooves and birds are background). */
    fun level(s: PetSound) = when (s) {
        PetSound.CLOP, PetSound.PAD -> 0.22f
        PetSound.CHIRP, PetSound.CRICKET -> 0.16f
        PetSound.OWL -> 0.2f
        PetSound.JINGLE, PetSound.SNUFFLE, PetSound.SCRITCH, PetSound.PLOP -> 0.35f
        PetSound.THUMP, PetSound.BOUNCE, PetSound.SPARKLE -> 0.45f
        PetSound.TUNE -> 0.4f
        PetSound.KICK, PetSound.BZZT -> 0.55f
        PetSound.STING -> 0.8f
    }
}

/**
 * Plays [PetSound]s, several at once (a hoof clop mustn't cut off a bleat or another clop), at the voice's
 * volume and only when the pets' sounds are on.
 */
class PetSfx(private val voice: BuddyVoice) {
    private val thread = HandlerThread("pet-sfx").apply { start() }
    private val handler = Handler(thread.looper)
    private val cache = HashMap<String, ShortArray>()
    private val live = ArrayList<AudioTrack>()
    private var count = 0

    /** [loud] scales the sound's own [SfxSynth.level] (a big landing thumps harder than a hop). */
    fun play(what: PetSound, loud: Float = 1f) {
        if (!voice.enabled || voice.volume <= 0f || loud <= 0f) return
        val variant = count++ % 3
        handler.post {
            runCatching {
                if (live.size >= 5) return@runCatching                       // plenty going on already
                val pcm = cache.getOrPut("$what/$variant") { SfxSynth.make(what, variant) }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(BuddySynth.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.setVolume((voice.volume * SfxSynth.level(what) * loud).coerceIn(0f, 1f))
                track.play()
                live.add(track)
                handler.postDelayed({ live.remove(track); runCatching { track.release() } }, pcm.size * 1000L / BuddySynth.RATE + 150)
            }
        }
    }

    fun release() {
        handler.post { live.forEach { runCatching { it.release() } }; live.clear() }
        thread.quitSafely()
    }
}
