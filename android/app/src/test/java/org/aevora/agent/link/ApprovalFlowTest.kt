package org.aevora.agent.link

import kotlin.random.Random
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import org.aevora.agent.guardian.AuditRow
import org.aevora.agent.guardian.Grants
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guardian's ask_first through on-device approval cards, end to end through [HubLink]. */
class ApprovalFlowTest {
    private val hubKey = BcSigner.generate()
    private val deviceKey = BcSigner.generate()
    private val kv = MemoryKv()
    private val store = AgentStore(kv).apply {
        savePairing(HubPairing("wss://hub.example.ts.net", Signing.publicB64(hubKey), "dev-a1b2"))
        picklistSeen = true
    }
    private val guardian = Guardian(Fixtures.taxonomy)
    private val clock = FakeClock()
    private val scheduler = ManualScheduler()
    private val sockets = FakeSockets()
    private val lock = FakeLock()
    private val grants = Grants(SoftGrantKey()) { clock.now }
    private val approvals = Approvals(guardian, grants, scheduler, clock, lock)
    private val notes = FakeNotifications(
        items = mutableListOf(DeviceNotification("org.example.chat", "Chat", clock.now - 5, "Ada", "See you at 6", "k1")),
    )
    private val audit = MemoryAudit()
    private val link = HubLink(
        store, deviceKey, KeyPath.WRAPPED, guardian, sockets, scheduler, clock, FakeStatus(), "0.1.0-test",
        approvals, NotificationsTool(guardian, notes), ScreenTools(guardian, FakeScreen(on = false), FakeLauncher(), "org.aevora.agent"), FilesTool(MemoryShare()),
        audit, Backoff(random = Random(7)),
    ).also { it.start() }

    private fun req(id: String = "req-00000001", lifetime: Long = 120, args: JsonObject = JsonObject(emptyMap())) =
        ActionRequest(id, "dev-a1b2", "list_notifications", args, "read_device", 1, clock.now, clock.now + lifetime)

    private fun send(r: ActionRequest) = sockets.last.receive(
        Envelope(EnvelopeType.ACTION_REQUEST, Signing.sign(r.toJson(), SignedKind.ActionRequest, hubKey)),
    )

    private fun results(): List<ActionResult> = sockets.last.frames().filter { it.type == EnvelopeType.ACTION_RESULT }.map {
        assertTrue(Signing.verify(it.msg, SignedKind.ActionResult, Signing.publicB64(deviceKey)))
        ActionResult.fromJson(it.msg)
    }

    private fun ActionResult.reason() = result.jsonObject.str("reason")

    /** approve runs on the card's worker thread: a run or a reply that throws never escapes it. */
    @Test
    fun approveNeverThrows() {
        val replies = mutableListOf<ToolOutcome>()
        val r1 = req("req-00000071")
        assertTrue(approvals.submit(r1, { throw OutOfMemoryError("big") }) { replies += it })
        assertTrue(approvals.approve(r1.id))
        assertEquals(listOf(ToolOutcome.reason(ResultStatus.ERROR, "the device could not answer (OutOfMemoryError)")), replies)

        val r2 = req("req-00000072")
        assertTrue(approvals.submit(r2, { ToolOutcome(ResultStatus.DONE, JsonObject(emptyMap())) }) { throw IllegalStateException("socket") })
        assertTrue(approvals.approve(r2.id))
        assertNull(approvals.current())
    }

    @Test
    fun askFirstShowsACardAndAnswersNothingYet() {
        send(req())
        val card = approvals.current()!!
        assertEquals("req-00000001", card.requestId)
        assertEquals("Read your notifications", card.action)
        assertEquals("READ_DEVICE", card.category)
        assertEquals(1, card.tier)
        assertEquals(emptyList<ActionResult>(), results())
    }

    @Test
    fun cardTimeoutIsDeniedNoAnswer() {
        send(req(lifetime = 30)) // the request's own expiry, under the 120 s cap
        scheduler.advance(29_000)
        assertEquals(emptyList<ActionResult>(), results())
        scheduler.advance(1_000)
        val r = results().single()
        assertEquals(ResultStatus.DENIED, r.status)
        assertEquals("no answer", r.reason())
        assertNull(approvals.current())
        assertEquals(0, notes.reads)
        assertEquals(AuditRow(clock.now, "req-00000001", "list_notifications", "read_device", "ask_first", "denied: no answer"), audit.rows.single())
    }

    @Test
    fun denyIsDenied() {
        send(req())
        lock.unlocked = false // deny works from the lock screen
        assertTrue(approvals.deny("req-00000001"))
        val r = results().single()
        assertEquals(ResultStatus.DENIED, r.status)
        assertEquals("denied on the device", r.reason())
        assertEquals(0, notes.reads)
        scheduler.advance(120_000)
        assertEquals(1, results().size)
    }

    @Test
    fun approveWhileUnlockedExecutesOnce() {
        send(req())
        assertTrue(approvals.approve("req-00000001"))
        assertFalse(approvals.approve("req-00000001")) // the same approval again
        scheduler.advance(120_000)
        assertEquals(1, notes.reads)
        val r = results().single()
        assertEquals(ResultStatus.DONE, r.status)
        val listed = r.result.jsonObject.getValue("notifications") as JsonArray
        assertEquals("See you at 6", listed.single().jsonObject.str("text"))
        assertEquals(0, grants.size) // used up
        // The audit row is generic: no args, no notification text.
        assertEquals(AuditRow(clock.now, "req-00000001", "list_notifications", "read_device", "ask_first", "done"), audit.rows.single())
    }

    @Test
    fun approveWhileLockedIsNotExecuted() {
        send(req())
        lock.unlocked = false
        assertFalse(approvals.approve("req-00000001"))
        assertEquals(0, notes.reads)
        assertEquals(emptyList<ActionResult>(), results())
        assertEquals("req-00000001", approvals.current()?.requestId) // still waiting for an answer
        scheduler.advance(120_000)
        assertEquals(0, notes.reads)
        assertEquals("no answer", results().single().reason())
    }

    @Test
    fun replayedGrantIsRefused() {
        val r = req()
        val grant = grants.mint(r.id, r.tool, r.args, clock.now + 30)
        var runs = 0
        val run = { _: ActionRequest -> runs++; ToolOutcome(ResultStatus.DONE, JsonObject(emptyMap())) }
        assertEquals(ResultStatus.DONE, approvals.runGranted(grant, r, run).status)
        val again = approvals.runGranted(grant, r, run)
        assertEquals(ResultStatus.DENIED, again.status)
        assertEquals(1, runs)
    }

    @Test
    fun grantForOtherArgsIsRefused() {
        val approved = req(args = JsonObject(mapOf("text" to JsonPrimitive("See you at 6"))))
        val grant = grants.mint(approved.id, approved.tool, approved.args, clock.now + 30)
        val altered = approved.copy(args = JsonObject(mapOf("text" to JsonPrimitive("See you at 7")))) // one byte
        var runs = 0
        val outcome = approvals.runGranted(grant, altered) { runs++; ToolOutcome(ResultStatus.DONE, JsonObject(emptyMap())) }
        assertEquals(ResultStatus.DENIED, outcome.status)
        assertEquals(Approvals.GRANT_REFUSED, outcome.body.jsonObject.str("reason"))
        assertEquals(0, runs)
    }

    @Test
    fun expiredGrantIsRefused() {
        val r = req()
        val grant = grants.mint(r.id, r.tool, r.args, clock.now + 30)
        clock.now += 30
        var runs = 0
        assertEquals(ResultStatus.DENIED, approvals.runGranted(grant, r) { runs++; ToolOutcome(ResultStatus.DONE, JsonObject(emptyMap())) }.status)
        assertEquals(0, runs)
    }

    @Test
    fun killVoidsPendingCardAndGrant() {
        send(req())
        val other = req(id = "req-00000009")
        val grant = grants.mint(other.id, other.tool, other.args, clock.now + 30)
        link.kill()
        assertNull(approvals.current())
        assertFalse(approvals.approve("req-00000001"))
        var runs = 0
        assertEquals(ResultStatus.DENIED, approvals.runGranted(grant, other) { runs++; ToolOutcome(ResultStatus.DONE, JsonObject(emptyMap())) }.status)
        assertEquals(0, runs)
        assertEquals(0, notes.reads)
        assertEquals("denied: the agent stopped", audit.rows.single().outcome)
        scheduler.advance(120_000)
        assertEquals(1, audit.rows.size) // the voided card's timer is gone too
    }

    @Test
    fun noCardIsShownOrApprovedOnceKilled() {
        var killed = false
        val gated = Approvals(guardian, grants, scheduler, clock, lock) { killed }
        val ran = mutableListOf<String>()
        val replies = mutableListOf<ToolOutcome>()
        val run = { r: ActionRequest -> ran += r.id; ToolOutcome(ResultStatus.DONE, JsonObject(emptyMap())) }
        assertTrue(gated.submit(req(), run) { replies += it })
        killed = true // AgentControl.kill sets the flag before it stops the link
        assertFalse(gated.approve("req-00000001"))
        assertFalse(gated.submit(req(id = "req-00000002"), run) { replies += it })
        killed = false
        assertEquals(listOf("req-00000001"), listOfNotNull(gated.current()?.requestId))
        assertEquals(emptyList<String>(), ran)
        assertEquals(emptyList<ToolOutcome>(), replies)
    }

    @Test
    fun withoutAScreenLockNothingIsApprovedAndTheCardAnswersNoScreenLock() {
        lock.secure = false // unlocked is only a swipe
        send(req())
        assertFalse(approvals.approve("req-00000001"))
        assertEquals(0, notes.reads)
        assertTrue(approvals.deny("req-00000001", Approvals.NO_SCREEN_LOCK))
        val r = results().single()
        assertEquals(ResultStatus.DENIED, r.status)
        assertEquals("no screen lock", r.reason())
        assertEquals(0, notes.reads)
        assertNull(approvals.current())
    }

    @Test
    fun queueOverflowIsBusy() {
        for (i in 1..7) send(req(id = "req-0000000$i"))
        val r = results().single()
        assertEquals("req-00000007", r.id)
        assertEquals(ResultStatus.DENIED, r.status)
        assertEquals("busy", r.reason())
        assertEquals("req-00000001", approvals.current()?.requestId)
        assertTrue(approvals.deny("req-00000001"))
        assertEquals("req-00000002", approvals.current()?.requestId) // one card at a time, in order
        assertFalse(approvals.approve("req-00000003")) // only the card on screen can be answered
    }
}
