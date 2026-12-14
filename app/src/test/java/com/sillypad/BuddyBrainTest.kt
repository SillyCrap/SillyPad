package com.sillypad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuddyBrainTest {
    private fun counts(b: BuddyBrain, finger: Boolean = false, tap: Boolean = false, bass: Float = 0f) =
        (0 until 2000).map { b.choose(finger, tap, bass) }.groupingBy { it }.eachCount()

    @Test fun mashingMakesThemFuriousAndPettingCalmsThemDown() {
        val b = BuddyBrain(BUDDY_STIFFLES)
        repeat(3) { b.on(BuddyEvent.MASH) }
        assertTrue(b.furious)
        repeat(10) { b.on(BuddyEvent.HEAD_PET) }
        assertFalse(b.grumpy)
        assertTrue(b.affection > 0.3f)
    }

    @Test fun grumpyBuddiesSulk() {
        val b = BuddyBrain(BUDDY_STIFFLES)
        repeat(2) { b.on(BuddyEvent.MASH) }
        val c = counts(b)
        assertEquals(BuddyAct.SULK, c.maxByOrNull { it.value }!!.key)
    }

    @Test fun boredomLeadsToWanderingAndLicking() {
        val b = BuddyBrain(BUDDY_LARRY)
        repeat(120) { b.tick(1f, asleep = false, busy = false, bass = 0f) }
        assertTrue(b.boredom > 0.9f)
        val c = counts(b)
        assertTrue("$c", (c[BuddyAct.WANDER] ?: 0) + (c[BuddyAct.LICK] ?: 0) > 700)
    }

    @Test fun stifflesIsLazy() {
        val goat = BuddyBrain(BUDDY_STIFFLES); val llama = BuddyBrain(BUDDY_LARRY)
        repeat(120) { goat.tick(1f, asleep = false, busy = false, bass = 0f); llama.tick(1f, asleep = false, busy = false, bass = 0f) }
        assertTrue("tires sooner", goat.energy < llama.energy)
        fun lazy(c: Map<BuddyAct, Int>) = (c[BuddyAct.REST] ?: 0) + (c[BuddyAct.SIT] ?: 0) + (c[BuddyAct.NAP] ?: 0) + (c[BuddyAct.YAWN] ?: 0)
        assertTrue("rests, sits and naps more", lazy(counts(goat)) > lazy(counts(llama)))
        assertTrue("wanders less", (counts(goat)[BuddyAct.WANDER] ?: 0) < (counts(llama)[BuddyAct.WANDER] ?: 0))
    }

    @Test fun tiredBuddiesNapAndSleepRefills() {
        val b = BuddyBrain(BUDDY_LARRY)
        repeat(600) { b.tick(1f, asleep = false, busy = true, bass = 0f) }
        assertTrue(b.sleepy)
        assertTrue((counts(b)[BuddyAct.NAP] ?: 0) > 300)
        repeat(60) { b.tick(1f, asleep = true, busy = false, bass = 0f) }
        assertTrue(b.energy > 0.99f)
    }

    @Test fun bassMakesThemDanceAndLovedOnesFollowYourFinger() {
        val b = BuddyBrain(BUDDY_STIFFLES, affection = 0.9f)
        assertTrue((counts(b, bass = 0.9f)[BuddyAct.DANCE] ?: 0) > 500)
        assertTrue((counts(b, finger = true)[BuddyAct.FOLLOW] ?: 0) > 500)
        assertEquals(0, counts(BuddyBrain(BUDDY_STIFFLES, affection = 0f), finger = true)[BuddyAct.FOLLOW] ?: 0)
    }

    @Test fun larryIsHarderToStartleThanStiffles() {
        assertTrue(BuddyBrain(BUDDY_STIFFLES).startles(0.4f))
        assertFalse(BuddyBrain(BUDDY_LARRY).startles(0.4f))
    }
}

class BuddyBrainPlayTest {
    private fun counts(b: BuddyBrain, c: BuddyContext) = (0 until 2000).map { b.choose(c) }.groupingBy { it }.eachCount()

    @Test fun aTreatIsHardToResist() {
        val c = counts(BuddyBrain(BUDDY_LARRY), BuddyContext(treat = true))
        assertTrue("$c", (c[BuddyAct.EAT] ?: 0) > 1000)
    }

    @Test fun theyChaseTheBallAndPlayWithEachOther() {
        val b = BuddyBrain(BUDDY_STIFFLES)
        repeat(60) { b.tick(1f, asleep = false, busy = false, bass = 0f) }
        assertTrue((counts(b, BuddyContext(ball = true))[BuddyAct.CHASE_BALL] ?: 0) > 300)
        assertTrue((counts(b, BuddyContext(friend = true))[BuddyAct.PLAY_FRIEND] ?: 0) > 150)
        assertEquals(0, counts(b, BuddyContext())[BuddyAct.CHASE_BALL] ?: 0)          // no ball, no chasing
    }

    @Test fun larryIsTheSpeedsterStifflesIsChaos() {
        val goat = BuddyBrain(BUDDY_STIFFLES); val llama = BuddyBrain(BUDDY_LARRY)
        goat.on(BuddyEvent.CONTROLLER); llama.on(BuddyEvent.CONTROLLER)
        val c = BuddyContext(ball = true)
        assertTrue(llama.scores(c)[BuddyAct.ZOOMIES]!! > goat.scores(c)[BuddyAct.ZOOMIES]!!)
        assertTrue(llama.scores(c)[BuddyAct.CHASE_BALL]!! > goat.scores(c)[BuddyAct.CHASE_BALL]!!)
        assertTrue(llama.personality.speed > goat.personality.speed)
        assertTrue(goat.scores(c)[BuddyAct.ROLL]!! > llama.scores(c)[BuddyAct.ROLL]!!)
        assertTrue(goat.startles(0.4f) && !llama.startles(0.4f))
    }

    @Test fun treatsCheerThemUp() {
        val b = BuddyBrain(BUDDY_STIFFLES)
        repeat(2) { b.on(BuddyEvent.MASH) }
        assertTrue(b.grumpy)
        repeat(3) { b.on(BuddyEvent.FED) }
        assertFalse(b.grumpy)
    }

    @Test fun onlyACrossLlamaSpits() {
        val f = BuddyContext(friend = true)
        val goat = BuddyBrain(BUDDY_STIFFLES); val llama = BuddyBrain(BUDDY_LARRY)
        assertEquals(0f, llama.scores(f)[BuddyAct.SPIT_AT])                     // happy Larry doesn't
        repeat(3) { goat.on(BuddyEvent.MASH); llama.on(BuddyEvent.MASH) }
        assertTrue(llama.grumpy && goat.grumpy)
        assertTrue((counts(llama, f)[BuddyAct.SPIT_AT] ?: 0) > 150)
        assertEquals(0, counts(goat, f)[BuddyAct.SPIT_AT] ?: 0)                 // Stiffles can't
        assertEquals(0, counts(llama, BuddyContext())[BuddyAct.SPIT_AT] ?: 0)   // nobody to spit at
    }

    @Test fun theyPlayTagWhenTheOtherIsAwakeAndNapTogetherWhenNot() {
        val b = BuddyBrain(BUDDY_LARRY)
        repeat(60) { b.tick(1f, asleep = false, busy = false, bass = 0f) }
        assertTrue((counts(b, BuddyContext(friend = true))[BuddyAct.PLAY_TAG] ?: 0) > 100)
        assertEquals(0, counts(b, BuddyContext(friend = true, friendAsleep = true))[BuddyAct.PLAY_TAG] ?: 0)
        assertEquals(0, counts(b, BuddyContext(friend = true))[BuddyAct.NAP_TOGETHER] ?: 0)
        repeat(400) { b.tick(1f, asleep = false, busy = true, bass = 0f) }     // worn out
        assertTrue((counts(b, BuddyContext(friend = true, friendAsleep = true))[BuddyAct.NAP_TOGETHER] ?: 0) > 300)
        assertEquals(0, counts(b, BuddyContext())[BuddyAct.FLEE] ?: 0)          // running away only happens in a game
    }

    @Test fun onlyLarryScootsOnHisBum() {
        val b = BuddyBrain(BUDDY_LARRY)
        repeat(60) { b.tick(1f, asleep = false, busy = false, bass = 0f) }
        assertTrue((counts(b, BuddyContext())[BuddyAct.SCOOT] ?: 0) > 20)
        assertEquals(0f, BuddyBrain(BUDDY_STIFFLES).scores(BuddyContext())[BuddyAct.SCOOT])
    }
}
