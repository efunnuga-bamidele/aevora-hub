package org.aevora.agent.link

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.ActionResult
import org.aevora.agent.core.BcSigner
import org.aevora.agent.core.Envelope
import org.aevora.agent.core.EnvelopeType
import org.aevora.agent.core.Fixtures
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.core.SignedKind
import org.aevora.agent.core.Signing
import org.aevora.agent.guardian.Grants
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The kill switch returns at once, even while an action in flight holds the link's lock. */
class KillSwitchTest {
    private val hubKey = BcSigner.generate()
    private val store = AgentStore(MemoryKv()).apply {
        savePairing(HubPairing("wss://hub.example.ts.net", Signing.publicB64(hubKey), "dev-a1b2"))
        picklistSeen = true
    }
    private val guardian = Guardian(Fixtures.taxonomy)
    private val clock = FakeClock()
    private val scheduler = ManualScheduler()
    private val sockets = FakeSockets()
    private val approvals = Approvals(guardian, Grants(SoftGrantKey()) { clock.now }, scheduler, clock, FakeLock()) { store.kill }
    private var link: HubLink? = null
    private val slot = LinkSlot {
        HubLink(
            store, BcSigner.generate(), KeyPath.WRAPPED, guardian, sockets, scheduler, clock, FakeStatus(), "t",
            approvals, NotificationsTool(guardian, FakeNotifications()),
            ScreenTools(guardian, FakeScreen(on = false), FakeLauncher(), "org.aevora.agent"), FilesTool(MemoryShare()),
        ).also { link = it }
    }

    @Test
    fun killReturnsPromptlyWhileAnActionHoldsTheLink() {
        assertTrue(slot.open())
        // A card waits (list_notifications asks under Assistant); its answer goes through the link's lock.
        val r = ActionRequest("req-00000001", "dev-a1b2", "list_notifications", JsonObject(emptyMap()), "read_device", 1, clock.now, clock.now + 120)
        sockets.last.receive(Envelope(EnvelopeType.ACTION_REQUEST, Signing.sign(r.toJson(), SignedKind.ActionRequest, hubKey)))
        assertEquals(r.id, approvals.current()!!.requestId)

        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val action = thread { // an allowed action running inside onMessage, holding the link's lock
            synchronized(link!!) {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        assertTrue(held.await(5, TimeUnit.SECONDS))
        val background = Executors.newSingleThreadExecutor()
        try {
            val started = System.nanoTime()
            KillSwitch(store, approvals, background).kill(slot)
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("kill took $tookMs ms", tookMs < 1_000)
            assertTrue(store.kill) // persisted before returning
            assertNull(approvals.current()) // the card is void at once
            assertFalse(approvals.approve(r.id))
            assertFalse(sockets.last.closed) // the link stops once the action lets go

            release.countDown()
            action.join(5_000)
            background.shutdown()
            assertTrue(background.awaitTermination(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            background.shutdownNow()
        }
        assertTrue(sockets.last.closed)
        assertEquals(LinkState.STOPPED, link!!.state)
        val answered = sockets.last.frames().filter { it.type == EnvelopeType.ACTION_RESULT }.map { ActionResult.fromJson(it.msg) }.single()
        assertEquals(ResultStatus.DENIED, answered.status)
        assertEquals(Approvals.STOPPED, answered.result.jsonObject.str("reason"))
        assertFalse(slot.open()) // closed for good
    }
}
