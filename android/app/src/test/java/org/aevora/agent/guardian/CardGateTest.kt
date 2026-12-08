package org.aevora.agent.guardian

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The approval card's render and approve model: [CardMode] and [ApproveGate]. */
class CardGateTest {
    private var now = 10_000L
    private val gate = ApproveGate { now }

    @Test
    fun approveIsGreyedFor1500MsAfterACardAppears() {
        gate.shown("req-a")
        assertEquals(1_500L, gate.waitMs())
        now += 1_499
        assertFalse(gate.down())
        assertNull(gate.up())
        now += 1
        assertEquals(0L, gate.waitMs())
        assertTrue(gate.down())
        assertEquals("req-a", gate.up())
    }

    @Test
    fun cardSwappedBetweenDownAndUpApprovesNothing() {
        gate.shown("req-a")
        now += 2_000
        assertTrue(gate.down()) // the finger goes down on card A
        gate.shown("req-b") // A times out or is denied; B takes its place
        now += 1_600 // B would be live by now
        assertNull(gate.up())
        assertTrue(gate.down()) // a fresh press on B is fine
        assertEquals("req-b", gate.up())
    }

    @Test
    fun aSwapRestartsTheWait() {
        gate.shown("req-a")
        now += 5_000
        gate.shown("req-b")
        assertFalse(gate.down())
        now += 1_000
        assertNull(gate.up())
        assertEquals(500L, gate.waitMs())
    }

    @Test
    fun aPressThatStartedBeforeApproveWasLiveDoesNotCount() {
        gate.shown("req-a")
        now += 1_000
        assertFalse(gate.down())
        now += 1_000
        assertNull(gate.up())
    }

    @Test
    fun hidingTheDetailsRestartsTheWaitForTheSameCard() {
        gate.shown("req-a")
        now += 3_000
        assertTrue(gate.down())
        gate.shown(null) // the screen went off, or the device locked
        gate.shown("req-a")
        assertNull(gate.up())
        assertFalse(gate.down())
        now += 1_500
        assertTrue(gate.down())
        assertEquals("req-a", gate.up())
    }

    @Test
    fun cancelledOrObscuredPressApprovesNothing() {
        gate.shown("req-a")
        now += 2_000
        assertTrue(gate.down())
        gate.cancel()
        assertNull(gate.up())
    }

    @Test
    fun obscuredPressApprovesNothingAndSaysWhy() {
        gate.shown("req-a")
        now += 2_000
        assertTrue(gate.down())
        assertEquals("Something is covering this card. Close floating windows and try again.", gate.obscured())
        assertNull(gate.up())
        assertTrue(gate.down()) // a clear press afterwards still works
        assertEquals("req-a", gate.up())
    }

    @Test
    fun noCardMeansNothingToApprove() {
        assertFalse(gate.down())
        assertNull(gate.up())
    }

    @Test
    fun cardModeFromTheLockState() {
        for (locked in listOf(false, true)) for (off in listOf(false, true)) {
            assertEquals(CardMode.NO_LOCK, CardMode.of(secure = false, locked = locked, screenOff = off))
        }
        assertEquals(CardMode.OPEN, CardMode.of(secure = true, locked = false, screenOff = false))
        assertEquals(CardMode.LOCKED, CardMode.of(secure = true, locked = true, screenOff = false))
        assertEquals(CardMode.LOCKED, CardMode.of(secure = true, locked = false, screenOff = true)) // before the keyguard is up
        assertEquals(CardMode.LOCKED, CardMode.of(secure = true, locked = true, screenOff = true))
        assertEquals("Set a screen lock (PIN, pattern or fingerprint) to approve requests", CardMode.NO_LOCK_MESSAGE)
    }
}
