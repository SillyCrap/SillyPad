package com.sillypad

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** What the buddy decides to do with itself when nothing is demanding its attention. */
enum class BuddyAct { REST, WANDER, LICK, LOOK, NAP, FOLLOW, INVESTIGATE, SULK, DANCE, SHOW_OFF }

/** Things that happen to the buddy; each nudges its needs. */
enum class BuddyEvent { TAP, HEAD_PET, BUTT_POKE, MASH, BONK, SHAKE, RUMBLE, CONNECTED, CONTROLLER, INPUT }

/** How a character's needs move. Stiffles is chaos; Larry is chill but holds a grudge. */
class Personality(
    val boredPerSec: Float,      // how fast boredom builds while nothing happens
    val tiredPerSec: Float,      // energy used while awake
    val anger: Float,            // how much annoying things annoy
    val calmPerSec: Float,       // how fast annoyance fades
    val warmth: Float,           // how much pets count
    val jumpy: Float,            // how easily startled
    val hops: Boolean,           // gets around by hopping (goat) or scooting (llama)
) {
    companion object {
        val STIFFLES = Personality(1 / 35f, 1 / 400f, 1.0f, 1 / 40f, 1.0f, 1.0f, hops = true)
        val LARRY = Personality(1 / 70f, 1 / 550f, 0.6f, 1 / 110f, 0.8f, 0.6f, hops = false)
        fun of(who: Int) = if (who == BUDDY_LARRY) LARRY else STIFFLES
    }
}

/**
 * A small utility-AI brain: a handful of needs (0..1) that rise and fall with what happens,
 * and a chooser that scores every possible activity against those needs and picks one
 * (weighted-random, so they aren't predictable). Affection is the long-term memory:
 * the app saves it, so a buddy remembers how it's been treated.
 * Plain Kotlin, no Android, so it can be unit tested.
 */
class BuddyBrain(val who: Int, affection: Float = 0.3f, private val random: () -> Float = { Math.random().toFloat() }) {
    val personality = Personality.of(who)

    var energy = 1f; private set
    var boredom = 0f; private set
    var annoyance = 0f; private set
    var excitement = 0f; private set
    var affection = affection.coerceIn(0f, 1f); private set
    var curiosity = 0f; private set      // something interesting happened at a spot (a tap)

    val grumpy get() = annoyance > 0.55f
    val furious get() = annoyance > 0.85f
    val sleepy get() = energy < 0.25f

    /** Time passes. [asleep]: napping refills energy. [busy]: the player is doing things right now. */
    fun tick(dt: Float, asleep: Boolean, busy: Boolean, bass: Float) {
        val p = personality
        if (asleep) energy = min(1f, energy + dt / 45f) else energy = max(0f, energy - dt * p.tiredPerSec * (if (busy) 1.5f else 1f))
        boredom = if (busy || asleep) max(0f, boredom - dt / 6f) else min(1f, boredom + dt * p.boredPerSec)
        annoyance = max(0f, annoyance - dt * p.calmPerSec)
        excitement = max(0f, excitement * exp(-dt / 4f) + bass * dt * 0.3f)
        curiosity = max(0f, curiosity - dt / 8f)
        affection = max(0f, affection - dt / 3600f)                      // fades slowly if ignored
    }

    fun on(e: BuddyEvent) {
        val p = personality
        when (e) {
            BuddyEvent.TAP -> { boredom = 0f; curiosity = 1f; excitement += 0.1f; if (grumpy) annoyance += 0.08f * p.anger }
            BuddyEvent.HEAD_PET -> {
                affection = min(1f, affection + 0.04f * p.warmth)
                annoyance = max(0f, annoyance - 0.12f * p.warmth); boredom = 0f
            }
            BuddyEvent.BUTT_POKE -> { annoyance += 0.12f * p.anger; boredom = 0f }
            BuddyEvent.MASH -> annoyance += 0.35f * p.anger
            BuddyEvent.BONK -> { annoyance += 0.08f * p.anger; energy = max(0f, energy - 0.03f) }
            BuddyEvent.SHAKE -> { annoyance += 0.25f * p.anger; excitement += 0.3f }
            BuddyEvent.RUMBLE -> { excitement += 0.2f * p.jumpy; boredom = 0f }
            BuddyEvent.CONNECTED -> { excitement += 0.5f; affection = min(1f, affection + 0.02f) }
            BuddyEvent.CONTROLLER -> { excitement += 0.4f; boredom = 0f }
            BuddyEvent.INPUT -> boredom = max(0f, boredom - 0.05f)
        }
        annoyance = annoyance.coerceIn(0f, 1f); excitement = excitement.coerceIn(0f, 1f)
    }

    /** Is a jolt of this size enough to make them jump? (Larry shrugs off small ones.) */
    fun startles(level: Float) = level * personality.jumpy > 0.3f

    /** Will they enjoy this head pet, or turn away in a huff? */
    fun acceptsPet() = !(grumpy && affection < 0.5f && random() < annoyance)

    /**
     * Pick the next thing to do. [fingerNear]: a finger is on the screen; [tapRecent]: a tap happened
     * in the last few seconds somewhere they could go look at; [bass]: music is thumping.
     */
    fun choose(fingerNear: Boolean, tapRecent: Boolean, bass: Float): BuddyAct {
        val scores = linkedMapOf(
            BuddyAct.REST to 0.35f + (1 - boredom) * 0.35f,
            BuddyAct.WANDER to boredom * 1.1f + energy * 0.25f,
            BuddyAct.LICK to boredom * (0.5f + affection * 0.6f),
            BuddyAct.LOOK to 0.25f + curiosity * 0.3f,
            BuddyAct.NAP to if (sleepy) 1.6f * (1 - energy) else 0f,
            BuddyAct.FOLLOW to if (fingerNear) affection * 1.4f else 0f,
            BuddyAct.INVESTIGATE to if (tapRecent) curiosity * (0.6f + (1 - annoyance) * 0.4f) else 0f,
            BuddyAct.SULK to if (grumpy) annoyance * 1.6f else 0f,
            BuddyAct.DANCE to bass * 2.2f * (1 - annoyance * 0.5f),
            BuddyAct.SHOW_OFF to (excitement * 0.9f + affection * 0.25f) * energy,
        )
        // Weighted random: likely things are likely, but anything with a score can happen.
        val weights = scores.mapValues { (_, v) -> max(0f, v) * max(0f, v) }
        val total = weights.values.sum()
        if (total <= 0f) return BuddyAct.REST
        var r = random() * total
        for ((act, w) in weights) { r -= w; if (r <= 0f) return act }
        return BuddyAct.REST
    }
}
