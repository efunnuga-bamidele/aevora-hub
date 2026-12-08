package org.aevora.agent.link

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.aevora.agent.core.BcSigner
import org.aevora.agent.core.Fixtures
import org.aevora.agent.core.Signing
import org.aevora.agent.guardian.Grants
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The service's start/stop race: a Stop or kill that arrives while the link is starting. */
class LinkSlotTest {
    private val store = AgentStore(MemoryKv()).apply {
        savePairing(HubPairing("wss://hub.example.ts.net", Signing.publicB64(BcSigner.generate()), "dev-a1b2"))
    }
    private val guardian = Guardian(Fixtures.taxonomy)
    private val clock = FakeClock()
    private val scheduler = ManualScheduler()

    private fun slot(sockets: SocketFactory): Pair<LinkSlot, MutableList<HubLink>> {
        val made = mutableListOf<HubLink>()
        val approvals = Approvals(guardian, Grants(SoftGrantKey()) { clock.now }, scheduler, clock, FakeLock())
        return LinkSlot {
            HubLink(
                store, BcSigner.generate(), KeyPath.WRAPPED, guardian, sockets, scheduler, clock, FakeStatus(), "t",
                approvals, NotificationsTool(guardian, FakeNotifications()),
                ScreenTools(guardian, FakeScreen(on = false), FakeLauncher(), "org.aevora.agent"), FilesTool(MemoryShare()),
            ).also { made += it }
        } to made
    }

    @Test
    fun stopBeforeTheStartTaskRunsOpensNothing() {
        val sockets = FakeSockets()
        val (slot, made) = slot(sockets)
        slot.close() // onDestroy ran first
        assertFalse(slot.open()) // then the queued start task
        assertEquals(0, made.size)
        assertEquals(0, sockets.opened.size)
    }

    @Test
    fun stopWhileStartingClosesTheNewLink() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val inner = FakeSockets()
        val blocking = SocketFactory { url, listener ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            inner.open(url, listener)
        }
        val (slot, made) = slot(blocking)
        val starter = thread { slot.open() }
        assertTrue(entered.await(5, TimeUnit.SECONDS)) // the link is mid-start, dialling
        val stopper = thread { slot.close() }
        while (stopper.state != Thread.State.BLOCKED && stopper.isAlive) Thread.sleep(1)
        release.countDown()
        starter.join(5_000)
        stopper.join(5_000)
        assertEquals(1, inner.opened.size)
        assertTrue(inner.last.closed)
        assertEquals(LinkState.STOPPED, made.single().state)
        assertFalse(slot.open())
        assertEquals(1, inner.opened.size)
    }
}
