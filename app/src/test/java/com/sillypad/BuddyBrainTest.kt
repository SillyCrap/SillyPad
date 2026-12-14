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
        val b = BuddyBrain(BUDDY_STIFFLES)
        repeat(120) { b.tick(1f, asleep = false, busy = false, bass = 0f) }
        assertTrue(b.boredom > 0.9f)
        val c = counts(b)
        assertTrue((c[BuddyAct.WANDER] ?: 0) + (c[BuddyAct.LICK] ?: 0) > 1000)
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
