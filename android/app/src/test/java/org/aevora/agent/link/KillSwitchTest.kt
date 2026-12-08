package org.aevora.agent.link

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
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
import org.aevora.agent.core.Heartbeat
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

/** The kill switch returns at once, even while an action in flight holds the link's lock, and reports the kill to the Hub. */
class KillSwitchTest {
    private val hubKey = BcSigner.generate()
    private val deviceKey = BcSigner.generate()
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
            store, deviceKey, KeyPath.WRAPPED, guardian, sockets, scheduler, clock, FakeStatus(), "t",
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

    private fun FakeSocket.heartbeats(): List<Heartbeat> =
        frames().filter { it.type == EnvelopeType.HEARTBEAT }.map {
            assertTrue(Signing.verify(it.msg, SignedKind.Heartbeat, Signing.publicB64(deviceKey)))
            Heartbeat.fromJson(it.msg)
        }

    @Test
    fun killWithAnOpenLinkReportsItOnceBeforeClosing() {
        assertTrue(slot.open())
        scheduler.advance(HubLink.HEARTBEAT_MS) // a second ordinary heartbeat
        clock.now += 7
        val socket = sockets.last
        val before = socket.heartbeats()
        assertTrue(before.none { it.kill })

        KillSwitch(store, approvals, Executor { it.run() }).kill(slot)

        val after = socket.heartbeats() // each one verified against the device key
        val report = after.filter { it.kill }.single()
        assertEquals(before + report, after)
        assertTrue(report.seq > before.maxOf { it.seq })
        assertEquals(clock.now, report.issuedAt)
        assertEquals(listOf("send", "send", "send", "await", "close"), socket.events) // written, then closed
        assertEquals(LinkState.STOPPED, link!!.state)
        scheduler.advance(120_000)
        assertEquals(1, sockets.opened.size)
        assertEquals(1, socket.heartbeats().count { it.kill })
    }

    @Test
    fun killWithNoOpenLinkSendsNothingAndNeverReconnects() {
        assertTrue(slot.open())
        val dropped = sockets.last
        dropped.drop() // a reconnect is now pending
        assertEquals(LinkState.RECONNECTING, link!!.state)

        KillSwitch(store, approvals, Executor { it.run() }).kill(slot)

        scheduler.advance(120_000)
        assertEquals(1, sockets.opened.size) // never reconnected
        assertTrue(dropped.heartbeats().none { it.kill })
        assertEquals(listOf("send"), dropped.events) // only the connect heartbeat, before the drop
        assertEquals(LinkState.STOPPED, link!!.state)
        assertFalse(slot.open())
    }

    @Test
    fun killReturnsPromptlyWhenTheReportStalls() {
        assertTrue(slot.open())
        val socket = sockets.last
        socket.stalled = true // the kill heartbeat is never written
        val background = Executors.newSingleThreadExecutor()
        try {
            val started = System.nanoTime()
            KillSwitch(store, approvals, background).kill(slot)
            val callerMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("kill took $callerMs ms on the caller's thread", callerMs < HubLink.KILL_REPORT_MS / 2)
            background.shutdown()
            assertTrue(background.awaitTermination(5, TimeUnit.SECONDS))
            val closeMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("closed after $closeMs ms", closeMs >= HubLink.KILL_REPORT_MS - 50 && closeMs < 3 * HubLink.KILL_REPORT_MS)
        } finally {
            background.shutdownNow()
        }
        assertEquals(1, socket.heartbeats().count { it.kill })
        assertEquals(listOf("await", "close"), socket.events.takeLast(2)) // the 1 s cap ran out, then it closed
        assertTrue(socket.closed)
    }
}
