package com.sillypad

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** What the pet decides to do with itself when nothing is demanding its attention. */
enum class BuddyAct {
    REST, WANDER, LICK, LOOK, NAP, FOLLOW, INVESTIGATE, SULK, DANCE, SHOW_OFF,
    SCRATCH, ZOOMIES, ROLL, SNIFF, STRETCH, YAWN,          // little things they do on their own
    SIT, SNEEZE, REAR, GROOM, TAIL_CHASE, WAVE, SHAKE_OFF,  // more of their own
    SCOOT,                                                 // Larry's bum scoot
    FROLIC,                                                // bounding about for the joy of it
    GET_POWER,                                             // a power-up! race for it
    CHASE_BALL, EAT, PLAY_FRIEND,                          // only when there's a ball, a treat, or the other pet
    PLAY_TAG, SPIT_AT, GROOM_FRIEND, SNIFF_FRIEND, NAP_TOGETHER,   // only with the other pet around
    FLEE,                                                  // running from whoever's "it" (never chosen: tag starts it)
    SNIFF_POOP,                                            // going to see what got left behind (never chosen: a poop starts it)
}

/** Things that happen to the pet; each nudges its needs. */
enum class BuddyEvent { TAP, HEAD_PET, BUTT_POKE, MASH, BONK, SHAKE, RUMBLE, CONNECTED, CONTROLLER, INPUT, FED, THROWN, PLAYED, BULLIED }

/** What's around, when choosing what to do. */
data class BuddyContext(
    val fingerNear: Boolean = false,     // a finger is on the screen
    val tapRecent: Boolean = false,      // someone tapped somewhere recently
    val bass: Float = 0f,                // music thumping
    val ball: Boolean = false,           // there's a ball to chase
    val treat: Boolean = false,          // there's a treat to eat
    val friend: Boolean = false,         // the other pet is here
    val friendAsleep: Boolean = false,   // ...and fast asleep
    val powerUp: Boolean = false,        // a power-up is floating about
)

/** How a character's needs move, and what it likes doing. Stiffles is chaos; Larry is speed (and holds a grudge). */
class Personality(
    val boredPerSec: Float,      // how fast boredom builds while nothing happens
    val tiredPerSec: Float,      // energy used while awake
    val anger: Float,            // how much annoying things annoy
    val calmPerSec: Float,       // how fast annoyance fades
    val warmth: Float,           // how much pets count
    val jumpy: Float,            // how easily startled
    val hops: Boolean,           // gets around by hopping (goat) or scooting (llama)
    val speed: Float = 1f,       // how fast they get about
    val likes: Map<BuddyAct, Float> = emptyMap(),   // favourite activities (score multipliers)
) {
    companion object {
        // Stiffles: screaming, hopping chaos, and lazy with it: tires fast, loves a sit and a nap, but when he
        // does get going he jumps HIGH.
        val STIFFLES = Personality(1 / 45f, 1 / 240f, 1.0f, 1 / 40f, 1.0f, 1.0f, hops = true, speed = 0.85f,
            likes = mapOf(BuddyAct.ROLL to 1.4f, BuddyAct.SCRATCH to 1.3f, BuddyAct.SHOW_OFF to 1.3f, BuddyAct.LICK to 1.3f, BuddyAct.SNIFF to 1.2f,
                BuddyAct.REAR to 1.6f, BuddyAct.SNIFF_FRIEND to 1.4f, BuddyAct.TAIL_CHASE to 1.3f, BuddyAct.FROLIC to 1.3f,
                BuddyAct.REST to 1.5f, BuddyAct.SIT to 1.6f, BuddyAct.NAP to 1.4f, BuddyAct.YAWN to 1.4f, BuddyAct.ZOOMIES to 0.5f,
                BuddyAct.WANDER to 0.7f))
        // Larry, "Speed Scoot": cape and goggles for a reason. Fast, loves the zoomies and the ball, cool-headed but holds a grudge.
        val LARRY = Personality(1 / 50f, 1 / 450f, 0.6f, 1 / 110f, 0.8f, 0.6f, hops = false, speed = 1.8f,
            likes = mapOf(BuddyAct.ZOOMIES to 1.9f, BuddyAct.CHASE_BALL to 1.5f, BuddyAct.EAT to 1.3f, BuddyAct.SULK to 1.2f, BuddyAct.WANDER to 1.2f,
                BuddyAct.PLAY_TAG to 1.4f, BuddyAct.GROOM to 1.3f, BuddyAct.SIT to 1.3f))
        fun of(who: Int) = if (who == BUDDY_LARRY) LARRY else STIFFLES
    }
}

/**
 * A small utility-AI brain: a handful of needs (0..1) that rise and fall with what happens,
 * and a chooser that scores every possible activity against those needs and picks one
 * (weighted-random, so they aren't predictable). Affection is the long-term memory:
 * the app saves it, so a pet remembers how it's been treated.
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
            BuddyEvent.FED -> {
                affection = min(1f, affection + 0.06f * p.warmth); annoyance = max(0f, annoyance - 0.25f)
                energy = min(1f, energy + 0.15f); boredom = 0f
            }
            BuddyEvent.THROWN -> { excitement += 0.5f; boredom = 0f; annoyance += 0.05f * p.anger }
            BuddyEvent.PLAYED -> { boredom = max(0f, boredom - 0.5f); excitement += 0.2f; energy = max(0f, energy - 0.04f) }
            BuddyEvent.BULLIED -> { annoyance += 0.3f * p.anger; excitement += 0.2f }
        }
        annoyance = annoyance.coerceIn(0f, 1f); excitement = excitement.coerceIn(0f, 1f)
    }

    /** Is a jolt of this size enough to make them jump? (Larry shrugs off small ones.) */
    fun startles(level: Float) = level * personality.jumpy > 0.3f

    /** Will they enjoy this head pet, or turn away in a huff? */
    fun acceptsPet() = !(grumpy && affection < 0.5f && random() < annoyance)

    /** Scores for every activity right now (higher = more likely). */
    fun scores(c: BuddyContext): Map<BuddyAct, Float> {
        val s = linkedMapOf(
            BuddyAct.REST to 0.3f + (1 - boredom) * 0.3f,
            BuddyAct.WANDER to boredom * 0.9f + energy * 0.2f,
            BuddyAct.LICK to boredom * (0.4f + affection * 0.5f),
            BuddyAct.LOOK to 0.2f + curiosity * 0.3f,
            BuddyAct.NAP to if (sleepy) 1.6f * (1 - energy) else 0f,
            BuddyAct.FOLLOW to if (c.fingerNear) affection * 1.4f else 0f,
            BuddyAct.INVESTIGATE to if (c.tapRecent) curiosity * (0.6f + (1 - annoyance) * 0.4f) else 0f,
            BuddyAct.SULK to if (grumpy) annoyance * 1.6f else 0f,
            BuddyAct.DANCE to c.bass * 2.2f * (1 - annoyance * 0.5f),
            BuddyAct.SHOW_OFF to (excitement * 0.9f + affection * 0.25f) * energy,
            BuddyAct.SCRATCH to 0.28f,
            BuddyAct.SNIFF to 0.22f + curiosity * 0.2f,
            BuddyAct.STRETCH to 0.1f + (1 - energy) * 0.4f,
            BuddyAct.YAWN to if (energy < 0.6f) (0.6f - energy) * 1.3f else 0f,
            BuddyAct.ZOOMIES to energy * (excitement * 1.4f + boredom * 0.4f),
            BuddyAct.ROLL to (0.12f + excitement * 0.4f) * energy,
            BuddyAct.CHASE_BALL to if (c.ball) (0.5f + boredom * 0.7f + excitement * 0.3f) * (0.3f + energy) else 0f,
            BuddyAct.EAT to if (c.treat) 1.8f else 0f,
            BuddyAct.PLAY_FRIEND to if (c.friend) 0.15f + boredom * 0.6f + (if (grumpy) 0.4f else 0f) else 0f,
            BuddyAct.SIT to 0.12f + (1 - energy) * 0.25f,
            BuddyAct.SNEEZE to 0.07f,
            BuddyAct.REAR to (0.05f + excitement * 0.5f) * energy,
            BuddyAct.GROOM to 0.16f + boredom * 0.1f,
            BuddyAct.TAIL_CHASE to (0.05f + boredom * 0.3f + excitement * 0.3f) * energy,
            BuddyAct.WAVE to if (c.fingerNear && affection > 0.5f) affection * 0.7f else 0f,
            BuddyAct.SHAKE_OFF to 0.05f,
            BuddyAct.GET_POWER to if (c.powerUp) 2.6f else 0f,
            BuddyAct.FROLIC to (0.08f + excitement * 0.9f + boredom * 0.25f + affection * 0.1f) * energy,
            BuddyAct.SCOOT to if (who == BUDDY_LARRY) 0.14f + boredom * 0.25f else 0f,          // only Larry has the moves
            BuddyAct.PLAY_TAG to if (c.friend && !c.friendAsleep && !grumpy) (0.1f + boredom * 0.5f + excitement * 0.4f) * energy else 0f,
            // Larry, cross, spits. Stiffles has no such talent.
            BuddyAct.SPIT_AT to if (c.friend && who == BUDDY_LARRY && grumpy) annoyance * 1.4f else 0f,
            BuddyAct.GROOM_FRIEND to if (c.friend && !grumpy) 0.1f + affection * 0.25f else 0f,
            BuddyAct.SNIFF_FRIEND to if (c.friend) 0.12f + curiosity * 0.2f else 0f,
            BuddyAct.NAP_TOGETHER to if (c.friendAsleep && energy < 0.6f) 0.5f + (1 - energy) * 1.2f else 0f,
        )
        for ((a, m) in personality.likes) s[a] = (s[a] ?: 0f) * m
        return s
    }

    /** Pick the next thing to do: weighted-random, so likely things are likely but anything with a score can happen. */
    fun choose(c: BuddyContext): BuddyAct {
        val weights = scores(c).mapValues { (_, v) -> max(0f, v) * max(0f, v) }
        val total = weights.values.sum()
        if (total <= 0f) return BuddyAct.REST
        var r = random() * total
        for ((act, w) in weights) { r -= w; if (r <= 0f) return act }
        return BuddyAct.REST
    }

    fun choose(fingerNear: Boolean, tapRecent: Boolean, bass: Float) = choose(BuddyContext(fingerNear, tapRecent, bass))
}
