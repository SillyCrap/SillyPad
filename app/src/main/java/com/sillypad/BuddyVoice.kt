package com.sillypad

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** What the companion is reacting to; each has its own noise. */
enum class BuddySound { TAP, HAPPY, STARTLED, LAUGH, BONK, DIZZY, SNORE, CHEER, SAD, SLURP, CHARGE, PURR, FART, HMPH, MUNCH, YAWN, BOING, SNEEZE, SPIT, SHAKE,
    TAG, HELLO, EW, HEY, WHOOSH, POW, YIPPEE, POWERUP, POWERDOWN, BELL, WHOA, GROAN }

/**
 * Goat and llama noises, synthesized: a buzzy "throat" (sawtooth plus a little breath noise)
 * shaped by a few resonant filters (the "mouth"), with the wobble that makes a bleat a bleat.
 * Pure math, no Android: [make] returns 16-bit mono samples at [RATE].
 */
object BuddySynth {
    const val RATE = 22050

    private class Formant(val f: Double, val bw: Double, val gain: Double)

    /** Band-pass biquad, 0 dB at the centre. */
    private class BandPass(f: Double, bw: Double) {
        private val b0: Double; private val a1: Double; private val a2: Double; private val a0: Double
        private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0
        init {
            val w = 2 * PI * f / RATE
            val q = max(0.5, f / bw)
            val alpha = sin(w) / (2 * q)
            a0 = 1 + alpha; b0 = alpha / a0; a1 = -2 * cos(w) / a0; a2 = (1 - alpha) / a0
        }
        fun run(x: Double): Double {
            val y = b0 * x - b0 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
    }

    private class Rng(seed: Long) {
        private var s = seed xor 0x5DEECE66DL
        fun next(): Double { s = s * 6364136223846793005L + 1442695040888963407L; return ((s ushr 11) and 0xFFFFFF).toDouble() / 0xFFFFFF }
        fun bi() = next() * 2 - 1
    }

    /**
     * One vocal sound. [pitch] and [amp] are functions of time (seconds), [wobbleHz]/[wobble] the bleat
     * tremolo (it shakes loudness and pitch together), [breath] how much hiss is mixed in.
     */
    private fun voice(out: DoubleArray, start: Int, dur: Double, rng: Rng, formants: List<Formant>,
                      pitch: (Double) -> Double, amp: (Double) -> Double,
                      wobbleHz: Double = 0.0, wobble: Double = 0.0, breath: Double = 0.05, rasp: Double = 0.0) {
        val n = (dur * RATE).toInt()
        val filters = formants.map { BandPass(it.f, it.bw) to it.gain }
        var phase = 0.0
        var jitter = 0.0
        var shimmer = 1.0
        for (i in 0 until n) {
            val t = i.toDouble() / RATE
            val wob = if (wobble > 0) 0.5 + 0.5 * sin(2 * PI * wobbleHz * t) else 1.0
            jitter += (rng.bi() * 0.02 - jitter) * 0.05                       // a slightly unsteady voice
            val f0 = pitch(t) * (1 + jitter + (if (wobble > 0) 0.05 * (wob - 0.5) else 0.0))
            phase += f0 / RATE
            if (phase >= 1) { phase -= 1; if (rasp > 0) shimmer = 1 - rasp * rng.next() }   // every pulse a bit different
            val src = ((2 * phase - 1) * (1 - breath) + rng.bi() * breath) * shimmer
            var y = 0.0
            for ((bp, g) in filters) y += bp.run(src) * g
            val a = amp(t) * (if (wobble > 0) 1 - wobble + wobble * wob else 1.0)
            val k = start + i
            if (k in out.indices) out[k] += y * a
        }
    }

    /** attack / hold / release envelope over [dur] seconds. */
    private fun env(dur: Double, attack: Double = 0.03, release: Double = 0.15): (Double) -> Double = { t ->
        when {
            t < attack -> t / attack
            t > dur - release -> max(0.0, (dur - t) / release)
            else -> 1.0
        }
    }

    private fun glide(from: Double, to: Double, dur: Double): (Double) -> Double = { t -> from + (to - from) * min(1.0, t / dur) }

    // Mouth shapes
    private val EH = listOf(Formant(550.0, 110.0, 1.0), Formant(1800.0, 180.0, 0.7), Formant(2600.0, 260.0, 0.4))
    private val AH = listOf(Formant(850.0, 140.0, 1.0), Formant(1250.0, 180.0, 0.8), Formant(2700.0, 300.0, 0.35))
    private val MM = listOf(Formant(280.0, 70.0, 1.0), Formant(1100.0, 220.0, 0.25), Formant(2300.0, 300.0, 0.08))
    private val OO = listOf(Formant(330.0, 90.0, 1.0), Formant(800.0, 140.0, 0.5), Formant(2300.0, 300.0, 0.12))

    /** A goat's mouth: the same vowel, brighter and through the nose (that nasal "meh"). */
    private fun goaty(shape: List<Formant>) = shape.map { Formant(it.f * 1.15, it.bw * 1.2, it.gain) } +
        listOf(Formant(3300.0, 400.0, 0.35), Formant(260.0, 60.0, 0.25))
    /** A llama's hum: mostly through the nose with the mouth shut, soft and round. */
    private val HUM = listOf(Formant(240.0, 55.0, 1.0), Formant(950.0, 180.0, 0.3), Formant(2200.0, 300.0, 0.05))

    /** [who] is BUDDY_STIFFLES or BUDDY_LARRY; [variant] changes the pitch a little so repeats don't sound canned. */
    fun make(who: Int, what: BuddySound, variant: Int = 0): ShortArray {
        val goat = who != BUDDY_LARRY
        val rng = Rng(who * 1000L + what.ordinal * 10L + variant)
        val p = 1.0 + (variant % 3 - 1) * 0.07                                   // ±7% pitch per variant
        val len = when (what) { BuddySound.SNORE -> 1.6; BuddySound.LAUGH -> 1.0; BuddySound.DIZZY -> 0.9; BuddySound.SLURP -> 1.1; else -> 0.8 }
        val out = DoubleArray((len * RATE).toInt())

        // Stiffles: a raspy, nasal, shaking goat "meh-eh-eh" (the shake is what makes a bleat a bleat).
        // Larry: a soft llama hum, mouth shut unless he means it, with a slow wobble and some breath.
        fun bleat(at: Double, dur: Double, from: Double, to: Double, shape: List<Formant> = EH, wobHz: Double = 9.0, loud: Double = 1.0) {
            val e = env(dur, 0.02, dur * 0.3)
            if (goat) voice(out, (at * RATE).toInt(), dur, rng, goaty(shape), glide(from * p, to * p, dur), { t -> e(t) * loud },
                maxOf(wobHz, 11.0), 0.85, 0.12, rasp = 0.45)
            else {
                val mouth = if (shape === AH) AH else HUM                       // he only opens up to cheer or yelp
                val ee = env(dur, 0.05, dur * 0.4)
                voice(out, (at * RATE).toInt(), dur, rng, mouth, { t -> glide(from * p, to * p, dur)(t) * (1 + 0.03 * sin(2 * PI * 5 * t)) },
                    { t -> ee(t) * loud }, 5.0, 0.18, 0.07, rasp = 0.04)
            }
        }
        /** Larry's tongue cluck: a wet little click (llamas cluck to say hello and when they're pleased). */
        fun cluck(at: Double, loud: Double = 1.0) {
            val k0 = (at * RATE).toInt(); val bp = BandPass(1900.0, 900.0); val lo = BandPass(700.0, 300.0)
            for (i in 0 until (0.05 * RATE).toInt()) if (k0 + i < out.size) {
                val t = i.toDouble() / RATE
                val burst = if (i < 40) rng.bi() * (1 - i / 40.0) * 3.0 else 0.0
                out[k0 + i] += (bp.run(burst) * 1.6 + lo.run(burst) * 0.8) * exp(-t * 60) * loud
            }
        }

        when (what) {
            BuddySound.TAP -> if (goat) bleat(0.0, 0.28, 520.0, 470.0) else { cluck(0.0); bleat(0.06, 0.28, 220.0, 265.0, MM) }  // "hm?"
            BuddySound.HAPPY -> if (goat) bleat(0.0, 0.62, 440.0, 400.0) else {                // "hmm-mm" up and down, then a cluck
                bleat(0.0, 0.32, 210.0, 270.0, MM); bleat(0.3, 0.32, 265.0, 215.0, MM, loud = 0.9); cluck(0.66, 0.8)
            }
            BuddySound.CHEER -> if (goat) bleat(0.0, 0.7, 420.0, 680.0, AH, 11.0) else {
                cluck(0.0); cluck(0.09); bleat(0.18, 0.2, 240.0, 300.0, MM); bleat(0.36, 0.42, 300.0, 470.0, AH)
            }
            BuddySound.SAD -> if (goat) bleat(0.0, 0.75, 460.0, 300.0, EH, 6.0) else bleat(0.0, 0.75, 260.0, 170.0, OO)
            BuddySound.STARTLED -> if (goat) {
                // the screaming-goat scream
                voice(out, 0, 0.75, rng, AH, { t -> p * (680 + 260 * sin(PI * min(1.0, t / 0.75))) },
                    env(0.75, 0.01, 0.25), 14.0, 0.45, 0.25)
            } else {
                // a llama alarm call: a rising, gurgly squeal
                voice(out, 0, 0.6, rng, AH, glide(320 * p, 820 * p, 0.45), env(0.6, 0.01, 0.2), 28.0, 0.35, 0.12)
            }
            BuddySound.LAUGH -> for (i in 0 until 6) {
                val at = i * 0.15
                val f = (if (goat) 560.0 else 300.0) - i * (if (goat) 25.0 else 15.0)
                if (goat) bleat(at, 0.1, f, f * 0.9, EH, 22.0)
                else if (i % 2 == 0) cluck(at, 0.9) else bleat(at, 0.11, f, f * 0.9, MM)       // cluck-hm, cluck-hm: a llama chuckle
            }
            BuddySound.BONK -> {
                // a cartoon thud (sinking sine), then a short "oof"
                var ph = 0.0
                for (i in 0 until (0.3 * RATE).toInt()) {
                    val t = i.toDouble() / RATE
                    ph += (60 + 160 * exp(-t * 18)) / RATE
                    out[i] += sin(2 * PI * ph) * exp(-t * 11) * 1.4 + (if (i < 220) rng.bi() * 0.6 * (1 - i / 220.0) else 0.0)
                }
                if (goat) bleat(0.2, 0.3, 380.0, 330.0, OO, 8.0, 0.6) else bleat(0.2, 0.3, 200.0, 170.0, OO, 5.0, 0.6)
            }
            BuddySound.DIZZY -> {
                // a wobbly "boing", then (llama) a spit or (goat) a woozy bleat
                var ph = 0.0
                for (i in 0 until (0.55 * RATE).toInt()) {
                    val t = i.toDouble() / RATE
                    ph += 320 * (1 + 0.3 * sin(2 * PI * 9 * t)) / RATE
                    out[i] += sin(2 * PI * ph) * exp(-t * 4) * 0.7
                }
                if (goat) bleat(0.45, 0.42, 420.0, 340.0, EH, 4.0, 0.8)
                else {
                    val at = (0.5 * RATE).toInt()                         // "ptoo"
                    val bp = BandPass(2800.0, 1500.0)
                    for (i in 0 until (0.16 * RATE).toInt()) {
                        val t = i.toDouble() / RATE
                        if (at + i < out.size) out[at + i] += bp.run(rng.bi()) * 3.0 * exp(-t * 22) * min(1.0, t / 0.004)
                    }
                }
            }
            BuddySound.SLURP -> {
                // three wet licks: hiss through a mouth that opens and closes, with little smacks
                for (lick in 0 until 3) {
                    val at = (lick * 0.33 * RATE).toInt()
                    val len = (0.28 * RATE).toInt()
                    var bp = BandPass(700.0, 400.0)
                    for (i in 0 until len) {
                        val t = i.toDouble() / len
                        if (i % 64 == 0) bp = BandPass(700.0 + 1900.0 * sin(PI * t), 500.0)   // tongue sweeps
                        val k = at + i
                        if (k < out.size) out[k] += bp.run(rng.bi()) * sin(PI * t) * 2.2
                    }
                    val smack = at + len
                    for (i in 0 until 300) if (smack + i < out.size) out[smack + i] += rng.bi() * exp(-i / 50.0) * 0.9
                }
            }
            BuddySound.CHARGE -> if (goat) {
                voice(out, 0, 0.65, rng, AH, glide(340 * p, 290 * p, 0.65), env(0.65, 0.02, 0.2), 10.0, 0.6, 0.15)
            } else {
                voice(out, 0, 0.6, rng, AH, glide(190 * p, 240 * p, 0.6), env(0.6, 0.02, 0.15), 30.0, 0.45, 0.1)
            }
            BuddySound.PURR -> if (goat) {
                bleat(0.0, 0.45, 340.0, 320.0, OO, 6.0, 0.7); bleat(0.5, 0.4, 330.0, 300.0, MM, 5.0, 0.6)
            } else {
                voice(out, 0, 0.95, rng, MM, { t -> p * (205 + 18 * sin(2 * PI * 1.2 * t)) }, env(0.95, 0.08, 0.3), 5.0, 0.12, 0.03)
            }
            BuddySound.FART -> {
                // a flappy, sinking raspberry, then a little "pfft"
                voice(out, 0, 0.6, rng, listOf(Formant(180.0, 90.0, 1.0), Formant(450.0, 200.0, 0.6), Formant(1200.0, 400.0, 0.15)),
                    { t -> p * (100 - 40 * t / 0.6) * (1 + 0.15 * sin(2 * PI * 7 * t)) }, env(0.6, 0.01, 0.12), 24.0, 0.7, 0.15)
                val bp = BandPass(700.0, 600.0)
                val at = (0.62 * RATE).toInt()
                for (i in 0 until (0.14 * RATE).toInt()) if (at + i < out.size)
                    out[at + i] += bp.run(rng.bi()) * 0.35 * exp(-i / (0.04 * RATE))
            }
            BuddySound.HMPH -> if (goat) {
                bleat(0.0, 0.22, 300.0, 250.0, OO, 8.0, 0.9)               // a grumpy little "mbeh"
            } else {
                voice(out, 0, 0.25, rng, MM, glide(190 * p, 150 * p, 0.25), env(0.25, 0.01, 0.08), 5.0, 0.1, 0.05)
                val at = (0.3 * RATE).toInt()                               // and a spit
                val bp = BandPass(2800.0, 1500.0)
                for (i in 0 until (0.15 * RATE).toInt()) if (at + i < out.size)
                    out[at + i] += bp.run(rng.bi()) * 3.0 * exp(-i.toDouble() / RATE * 22) * min(1.0, i.toDouble() / RATE / 0.004)
            }
            BuddySound.MUNCH -> for (bite in 0 until 4) {
                // crunchy bites: a burst of crunch noise, then a little chew
                val at = (bite * 0.2 * RATE).toInt()
                val bp = BandPass(if (bite % 2 == 0) 1800.0 else 1300.0, 1400.0)
                for (i in 0 until (0.09 * RATE).toInt()) {
                    val k = at + i
                    if (k < out.size) out[k] += bp.run(rng.bi()) * 2.4 * exp(-i.toDouble() / RATE * 30) * (0.5 + 0.5 * (if (rng.next() < 0.3) 1.0 else 0.2))
                }
                if (bite == 3) { if (goat) bleat(0.62, 0.18, 420.0, 470.0, EH, 9.0, 0.5) else bleat(0.62, 0.2, 230.0, 260.0, MM, 5.0, 0.5) }
            }
            BuddySound.YAWN -> if (goat) {
                voice(out, 0, 0.75, rng, listOf(Formant(700.0, 150.0, 1.0), Formant(1100.0, 200.0, 0.6)),
                    { t -> p * (380 - 120 * t / 0.75) }, env(0.75, 0.1, 0.3), 5.0, 0.25, 0.2)
            } else {
                voice(out, 0, 0.8, rng, listOf(Formant(650.0, 150.0, 1.0), Formant(1000.0, 200.0, 0.6)),
                    { t -> p * (230 - 90 * t / 0.8) }, env(0.8, 0.12, 0.3), 4.0, 0.15, 0.2)
            }
            BuddySound.SNEEZE -> {
                // "ah... ah..." (two rising breaths), then a noisy "CHOO"
                if (goat) { bleat(0.0, 0.18, 380.0, 450.0, AH, 6.0, 0.45); bleat(0.22, 0.2, 430.0, 520.0, AH, 6.0, 0.55) }
                else { bleat(0.0, 0.18, 210.0, 250.0, AH, 4.0, 0.45); bleat(0.22, 0.2, 240.0, 290.0, AH, 4.0, 0.55) }
                val at = (0.48 * RATE).toInt()
                val bp = BandPass(if (goat) 3200.0 else 2400.0, 2200.0)
                for (i in 0 until (0.25 * RATE).toInt()) if (at + i < out.size) {
                    val t = i.toDouble() / RATE
                    out[at + i] += bp.run(rng.bi()) * 3.2 * exp(-t * 12) * min(1.0, t / 0.006)
                }
                if (goat) bleat(0.5, 0.16, 600.0, 520.0, EH, 9.0, 0.5) else bleat(0.5, 0.16, 300.0, 260.0, EH, 5.0, 0.5)
            }
            BuddySound.SPIT -> {
                // a gathering "hhhk", then a wet "PTOO"
                val bp1 = BandPass(1500.0, 900.0)
                for (i in 0 until (0.3 * RATE).toInt()) out[i] += bp1.run(rng.bi()) * 1.2 * (i.toDouble() / (0.3 * RATE))
                val at = (0.36 * RATE).toInt()
                val bp = BandPass(2800.0, 1500.0)
                for (i in 0 until (0.2 * RATE).toInt()) if (at + i < out.size) {
                    val t = i.toDouble() / RATE
                    out[at + i] += bp.run(rng.bi()) * 3.5 * exp(-t * 18) * min(1.0, t / 0.004)
                }
                voice(out, at, 0.12, rng, OO, { 160 * p }, env(0.12, 0.005, 0.08), 0.0, 0.0, 0.3)
            }
            BuddySound.SHAKE -> {
                // a flappy, rattling shake: fur and ears going brrrr
                val bp = BandPass(900.0, 1100.0)
                for (i in 0 until (0.7 * RATE).toInt()) {
                    val t = i.toDouble() / RATE
                    val flap = 0.5 + 0.5 * sin(2 * PI * 16 * t)
                    out[i] += bp.run(rng.bi()) * 1.6 * flap * flap * sin(PI * t / 0.7)
                }
            }
            // ---- a noise for every word they shout
            BuddySound.TAG -> if (goat) {                                     // "neh-NEH!": a cheeky two-note bleat
                bleat(0.0, 0.16, 520.0, 560.0, EH, 12.0, 0.8); bleat(0.2, 0.3, 700.0, 760.0, AH, 14.0, 1.0)
            } else { bleat(0.0, 0.15, 260.0, 290.0, MM, 6.0, 0.8); bleat(0.18, 0.32, 360.0, 420.0, AH, 6.0, 1.0) }
            BuddySound.WHOA -> if (goat) {                                    // sliding: a wobbly "whoa-oa-oa!"
                bleat(0.0, 0.55, 620.0, 430.0, OO, 14.0, 1.0)
            } else bleat(0.0, 0.6, 300.0, 200.0, AH, 9.0, 1.0)
            BuddySound.GROAN -> if (goat) {                                   // a big stretch: "mmmmeh-hhh"
                bleat(0.0, 0.6, 330.0, 410.0, MM, 6.0, 0.8); bleat(0.55, 0.2, 400.0, 300.0, EH, 8.0, 0.5)
            } else bleat(0.0, 0.75, 170.0, 230.0, MM, 4.0, 0.9)
            BuddySound.HELLO -> if (goat) {                                   // a bright rising "meh-heh?"
                bleat(0.0, 0.2, 420.0, 470.0, EH, 9.0, 0.8); bleat(0.24, 0.32, 480.0, 600.0, EH, 10.0, 0.9)
            } else { cluck(0.0); cluck(0.1, 0.8); bleat(0.2, 0.4, 230.0, 320.0, MM, 5.0, 0.9) }
            BuddySound.EW -> {                                                // a disgusted, sinking "eeugh" with a sputter
                voice(out, 0, 0.55, rng, EH, glide((if (goat) 520.0 else 280.0) * p, (if (goat) 300.0 else 170.0) * p, 0.55),
                    env(0.55, 0.02, 0.2), 20.0, 0.5, 0.25)
                val bp = BandPass(2500.0, 1500.0); val at = (0.58 * RATE).toInt()
                for (i in 0 until (0.12 * RATE).toInt()) if (at + i < out.size) out[at + i] += bp.run(rng.bi()) * 2.0 * exp(-i.toDouble() / RATE * 25)
            }
            BuddySound.HEY -> if (goat) bleat(0.0, 0.3, 560.0, 440.0, AH, 10.0, 1.0)   // an indignant "HEH!"
                else bleat(0.0, 0.3, 300.0, 230.0, AH, 6.0, 1.0)
            BuddySound.WHOOSH -> {                                            // cartoon zip: noise sweeping up, then away
                var bp = BandPass(400.0, 300.0)
                val n = (0.55 * RATE).toInt()
                for (i in 0 until n) {
                    val t = i.toDouble() / n
                    if (i % 64 == 0) bp = BandPass(400.0 + 3600.0 * t, 300.0 + 1200.0 * t)
                    out[i] += bp.run(rng.bi()) * 3.0 * sin(PI * min(1.0, t * 1.3))
                }
            }
            BuddySound.POW -> {                                               // a punchy comic-book hit and a ringing "dink"
                var ph = 0.0
                for (i in 0 until (0.25 * RATE).toInt()) {
                    val t = i.toDouble() / RATE
                    ph += (90 + 260 * exp(-t * 30)) / RATE
                    out[i] += sin(2 * PI * ph) * exp(-t * 14) * 1.5 + (if (i < 400) rng.bi() * (1 - i / 400.0) else 0.0)
                }
                for (i in 0 until (0.5 * RATE).toInt()) {
                    val t = i.toDouble() / RATE; val k = (0.08 * RATE).toInt() + i
                    if (k < out.size) out[k] += (sin(2 * PI * 1760 * t) + 0.5 * sin(2 * PI * 2637 * t)) * exp(-t * 7) * 0.35
                }
            }
            BuddySound.YIPPEE -> if (goat) {                                  // "meh-eh-EHHH!" rising with joy
                bleat(0.0, 0.12, 480.0, 520.0, EH, 12.0, 0.7); bleat(0.14, 0.12, 560.0, 600.0, EH, 12.0, 0.8)
                bleat(0.28, 0.42, 640.0, 820.0, AH, 13.0, 1.0)
            } else { cluck(0.0); cluck(0.08); bleat(0.16, 0.5, 280.0, 460.0, AH, 6.0, 1.0) }
            BuddySound.POWERUP -> {                                           // a rising arpeggio with a shimmer: power!
                val notes = doubleArrayOf(523.0, 659.0, 784.0, 1047.0, 1319.0, 1568.0)
                for ((i, f) in notes.withIndex()) {
                    val at = (i * 0.07 * RATE).toInt()
                    for (j in 0 until (0.35 * RATE).toInt()) {
                        val t = j.toDouble() / RATE; val k = at + j
                        if (k < out.size) out[k] += (sin(2 * PI * f * t) + 0.3 * sin(2 * PI * f * 2 * t)) * exp(-t * 6) * min(1.0, t / 0.005) * 0.4
                    }
                }
                var bp = BandPass(2000.0, 1500.0)
                for (j in 0 until (0.6 * RATE).toInt()) {
                    if (j % 64 == 0) bp = BandPass(2000.0 + 4000.0 * j / (0.6 * RATE), 1500.0)
                    out[j] += bp.run(rng.bi()) * 0.5 * sin(PI * j / (0.6 * RATE))
                }
            }
            BuddySound.BELL -> for (k in 0 until 3) {                          // the boxing bell: ding ding ding
                val at = (k * 0.22 * RATE).toInt()
                for (j in 0 until (0.3 * RATE).toInt()) {
                    val t = j.toDouble() / RATE; val i = at + j
                    if (i < out.size) out[i] += (sin(2 * PI * 1320 * t) + 0.6 * sin(2 * PI * 2980 * t) + 0.3 * sin(2 * PI * 4400 * t)) * exp(-t * 9) * 0.45
                }
            }
            BuddySound.POWERDOWN -> {                                         // a sad sliding "wah-wah"
                for (i in 0 until 2) {
                    val at = (i * 0.3 * RATE).toInt(); val f0 = if (i == 0) 440.0 else 330.0
                    var ph = 0.0
                    for (j in 0 until (0.32 * RATE).toInt()) {
                        val t = j.toDouble() / RATE; val k = at + j
                        ph += (f0 - 60 * t / 0.32) * (1 + 0.03 * sin(2 * PI * 6 * t)) / RATE
                        if (k < out.size) out[k] += (2 * (ph % 1.0) - 1) * 0.35 * sin(PI * min(1.0, t / 0.32))
                    }
                }
            }
            BuddySound.BOING -> {
                var ph = 0.0
                for (i in 0 until (0.35 * RATE).toInt()) {
                    val t = i.toDouble() / RATE
                    ph += (220 + 380 * exp(-t * 9) + 30 * sin(2 * PI * 14 * t)) / RATE
                    out[i] += sin(2 * PI * ph) * exp(-t * 7)
                }
            }
            BuddySound.SNORE -> {
                // breathe in through a rattle, breathe out softly
                val f = if (goat) 85.0 else 70.0
                voice(out, 0, 0.9, rng, listOf(Formant(300.0, 120.0, 1.0), Formant(700.0, 200.0, 0.4)), { f * p },
                    { t -> sin(PI * t / 0.9) * 0.6 }, 30.0, 0.5, 0.3)
                val lp = BandPass(350.0, 300.0)
                for (i in (0.95 * RATE).toInt() until out.size) {
                    val t = (i - 0.95 * RATE) / RATE
                    out[i] += lp.run(rng.bi()) * sin(PI * min(1.0, t / 0.6)) * 0.5
                }
            }
        }

        // Normalize, with a short fade at both ends so nothing clicks.
        val peak = out.maxOf { abs(it) }.takeIf { it > 1e-9 } ?: 1.0
        val fade = (0.004 * RATE).toInt()
        var last = out.size - 1
        while (last > 0 && abs(out[last]) < peak * 0.002) last--
        return ShortArray(min(out.size, last + fade + 1)) { i ->
            val edge = min(1.0, min(i, out.size - 1 - i).toDouble() / fade)
            (out[i] / peak * 0.85 * edge * 32767).toInt().coerceIn(-32768, 32767).toShort()
        }
    }
}

/** Plays the companion's noises, one at a time (a new noise cuts the previous one off). */
class BuddyVoice {
    @Volatile var volume = 0.7f
    @Volatile var enabled = true
    private val thread = HandlerThread("buddy-voice").apply { start() }
    private val handler = Handler(thread.looper)
    private val cache = HashMap<String, ShortArray>()
    private var playing: AudioTrack? = null
    private var count = 0

    fun play(who: Int, what: BuddySound) {
        if (!enabled || volume <= 0f) return
        val variant = count++ % 3
        handler.post {
            runCatching {
                val pcm = cache.getOrPut("$who/$what/$variant") { BuddySynth.make(who, what, variant) }
                playing?.let { runCatching { it.stop(); it.release() } }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(BuddySynth.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.setVolume(volume)
                track.play()
                playing = track
                val ms = pcm.size * 1000L / BuddySynth.RATE + 150
                handler.postDelayed({
                    if (playing === track) playing = null
                    runCatching { track.release() }
                }, ms)
            }
        }
    }

    fun release() {
        handler.post { playing?.let { runCatching { it.release() } }; playing = null }
        thread.quitSafely()
    }
}
