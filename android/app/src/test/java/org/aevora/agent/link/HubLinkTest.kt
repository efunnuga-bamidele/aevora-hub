package org.aevora.agent.link

import kotlin.random.Random
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

class HubLinkTest {
    private val hubKey = BcSigner.generate()
    private val deviceKey = BcSigner.generate()
    private val kv = MemoryKv()
    private val store = AgentStore(kv).apply {
        savePairing(HubPairing("wss://hub.example.ts.net", Signing.publicB64(hubKey), "dev-a1b2"))
    }
    private val guardian = Guardian(Fixtures.taxonomy)
    private val clock = FakeClock()
    private val scheduler = ManualScheduler()
    private val status = FakeStatus()
    private val sockets = FakeSockets()

    private val lock = FakeLock()
    private val grants = Grants(SoftGrantKey()) { clock.now }
    private val approvals = Approvals(guardian, grants, scheduler, clock, lock)
    private val notes = FakeNotifications()
    private val audit = MemoryAudit()

    private fun link(
        sockets: SocketFactory = this.sockets,
        kv: KeyValueStore = this.kv,
        screen: ScreenPort = FakeScreen(on = false),
        status: DeviceStatusSource = this.status,
    ) = HubLink(
        AgentStore(kv), deviceKey, KeyPath.WRAPPED, guardian, sockets, scheduler, clock, status, "0.1.0-test",
        approvals, NotificationsTool(guardian, notes), ScreenTools(guardian, screen, FakeLauncher(), "org.aevora.agent"), FilesTool(MemoryShare()),
        audit, Backoff(random = Random(7)),
    )

    private fun request(
        tool: String = "device_status",
        args: JsonObject = JsonObject(emptyMap()),
        id: String = "req-00000001",
        signer: BcSigner = hubKey,
        issuedAt: Long = clock.now,
        category: String = guardian.tools.getValue(tool),
    ): Envelope {
        val req = ActionRequest(id, "dev-a1b2", tool, args, category, guardian.tier(category), issuedAt, issuedAt + 120)
        return Envelope(EnvelopeType.ACTION_REQUEST, Signing.sign(req.toJson(), SignedKind.ActionRequest, signer))
    }

    private fun FakeSocket.results(): List<JsonObject> =
        frames().filter { it.type == EnvelopeType.ACTION_RESULT }.map { it.msg }

    private fun FakeSocket.heartbeats(): List<Heartbeat> =
        frames().filter { it.type == EnvelopeType.HEARTBEAT }.map {
            assertTrue(Signing.verify(it.msg, SignedKind.Heartbeat, Signing.publicB64(deviceKey)))
            Heartbeat.fromJson(it.msg)
        }

    /** A tool that runs at once (no card) and throws: answered ERROR on the socket, nothing escapes. */
    @Test
    fun aToolThatThrowsWithoutACardIsAnsweredError() {
        val throwing = object : DeviceStatusSource {
            override fun battery() = 50
            override fun charging(): Boolean = throw UnsupportedOperationException("battery service text")
            override fun wifi() = true
            override fun tailnetReachable() = true
        }
        link(status = throwing).start()
        sockets.last.receive(request())
        val r = ActionResult.fromJson(sockets.last.results().single())
        assertTrue(Signing.verify(sockets.last.results().single(), SignedKind.ActionResult, Signing.publicB64(deviceKey)))
        assertEquals(ResultStatus.ERROR, r.status)
        assertEquals("the device could not answer (UnsupportedOperationException)", r.result.jsonObject.str("reason"))
        assertFalse(sockets.last.sent.any { "battery service text" in it })
        assertEquals(LastError(clock.now, "device_status", "UnsupportedOperationException"), store.lastError)
    }

    /** The device's own messages are signed scheme v2 (their legacy signature would differ). */
    @Test
    fun deviceMessagesAreSignedV2() {
        link().start()
        sockets.last.receive(request())
        val hb = sockets.last.frames().first { it.type == EnvelopeType.HEARTBEAT }.msg
        val result = sockets.last.results().single()
        for ((msg, kind) in listOf(hb to SignedKind.Heartbeat, result to SignedKind.ActionResult)) {
            val canonical = org.aevora.agent.core.CanonicalJson.encode(msg, kind.sigField)
            val v2 = Signing.b64uEncode(deviceKey.sign(Signing.v2Bytes(canonical)))
            assertEquals(kind.name, v2, msg.str(kind.sigField))
        }
    }

    @Test
    fun signedHeartbeatOnConnectAndEvery30s() {
        link().start()
        scheduler.advance(HubLink.HEARTBEAT_MS * 2)
        val beats = sockets.last.heartbeats()
        assertEquals(listOf(0L, 1L, 2L), beats.map { it.seq })
        val hb = beats.first()
        assertEquals("dev-a1b2", hb.device)
        assertEquals(clock.now, hb.issuedAt)
        assertEquals(81, hb.battery)
        assertEquals("assistant", hb.preset)
        assertFalse(hb.kill)
        assertEquals("0.1.0-test", hb.appVersion)
    }

    @Test
    fun heartbeatSeqStaysMonotonicAcrossRestart() {
        val first = link()
        first.start()
        scheduler.advance(HubLink.HEARTBEAT_MS)
        first.stop()
        val before = sockets.opened.flatMap { it.heartbeats() }.map { it.seq }

        val again = FakeSockets()
        link(again, MemoryKv().apply { values.putAll(kv.values) }).start() // a process restart
        val after = again.last.heartbeats().map { it.seq }
        assertEquals(listOf(0L, 1L), before)
        assertEquals(listOf(2L), after)
    }

    @Test
    fun backoffStaysWithinBoundsAndGrows() {
        val backoff = Backoff(random = Random(1))
        val delays = List(40) { backoff.nextDelayMs() }
        assertTrue(delays.all { it in 2_000L..60_000L })
        assertTrue(delays[0] <= 2_400)
        assertTrue(delays[3] in 12_800L..19_200L)
        assertTrue(delays.drop(6).all { it >= 48_000 })
        backoff.reset()
        assertTrue(backoff.nextDelayMs() <= 2_400)
    }

    @Test
    fun reconnectsWithBackoffAfterDrop() {
        val link = link()
        link.start()
        sockets.last.drop()
        assertEquals(LinkState.RECONNECTING, link.state)
        assertEquals(1, sockets.opened.size)
        scheduler.advance(scheduler.delays.last())
        assertEquals(2, sockets.opened.size)
        assertEquals(LinkState.CONNECTED, link.state)
    }

    @Test
    fun deviceStatusResultIsSignedAndVerifiesWithStoredKey() {
        link().start()
        sockets.last.receive(request())
        val result = sockets.last.results().single()
        assertTrue(Signing.verify(result, SignedKind.ActionResult, Signing.publicB64(deviceKey)))
        val parsed = ActionResult.fromJson(result)
        assertEquals(ResultStatus.DONE, parsed.status)
        assertEquals("req-00000001", parsed.id)
        val body = parsed.result.jsonObject
        assertEquals(JsonPrimitive(81), body["battery"])
        assertEquals(JsonPrimitive(true), body["charging"])
        assertEquals(JsonPrimitive(true), body["wifi"])
        assertEquals(JsonPrimitive(false), body["tailnet_reachable"])
        assertEquals(JsonPrimitive("0.1.0-test"), body["app_version"])
        assertEquals(JsonPrimitive("wrapped"), body["key_path"])
    }

    @Test
    fun anActiveBankBesideAFocusedWindowThatCannotBeReadBlocksNotifications() {
        store.picklistSeen = true
        val screen = FakeScreen().apply {
            windowList = listOf(
                ScreenWindow(6, WindowKind.APPLICATION, active = false, focused = true, pkg = ""),
                ScreenWindow(7, WindowKind.APPLICATION, active = true, focused = false, pkg = "com.chase.bank"),
            )
        }
        link(screen = screen).start()
        sockets.last.receive(request(tool = "list_notifications"))
        val result = ActionResult.fromJson(sockets.last.results().single())
        assertEquals(ResultStatus.BLOCKED, result.status)
        assertFalse(result.result.toString().contains("chase"))
        assertNull(approvals.current())
        assertEquals(0, notes.reads)
    }

    @Test
    fun badHubSignatureIsNotExecuted() {
        link().start()
        sockets.last.receive(request(signer = BcSigner.generate()))
        assertEquals(0, status.statusReads)
        assertEquals(emptyList<JsonObject>(), sockets.last.results())
    }

    @Test
    fun replayedRequestIsNotExecutedTwice() {
        link().start()
        sockets.last.receive(request())
        sockets.last.receive(request())
        assertEquals(1, status.statusReads)
        assertEquals(1, sockets.last.results().size)
    }

    @Test
    fun requestFromBeforeARestartIsNotExecutedAgain() {
        val first = request()
        link().start()
        sockets.last.receive(first)
        assertEquals(clock.now, store.linkStartedAt)
        clock.now += 30 // the app restarts: a new link, a new (empty) replay guard, the same store
        link().start()
        sockets.last.receive(first) // the same signed request, still unexpired
        val refused = sockets.last.results().single()
        assertEquals(ResultStatus.BLOCKED, ActionResult.fromJson(refused).status)
        assertEquals("before_link_start", (refused["result"] as JsonObject).str("reason"))
        sockets.last.receive(request(id = "req-00000002"))
        assertEquals(2, status.statusReads)
    }

    @Test
    fun futureDatedRequestIsNotExecuted() {
        link().start()
        sockets.last.receive(request(issuedAt = clock.now + 10 * 86_400))
        val refused = sockets.last.results().single()
        assertEquals(ResultStatus.BLOCKED, ActionResult.fromJson(refused).status)
        assertEquals("future", (refused["result"] as JsonObject).str("reason"))
        assertEquals(0, status.statusReads)
    }

    @Test
    fun expiredRequestIsNotExecuted() {
        link().start()
        sockets.last.receive(request(issuedAt = clock.now - 120))
        assertEquals(0, status.statusReads)
        val result = sockets.last.results().single()
        assertTrue(Signing.verify(result, SignedKind.ActionResult, Signing.publicB64(deviceKey)))
        assertEquals(ResultStatus.EXPIRED, ActionResult.fromJson(result).status)
    }

    @Test
    fun otherToolsAreBlockedOrDeniedAndSigned() {
        link().start()
        val reply = JsonObject(mapOf("key" to JsonPrimitive("k1"), "text" to JsonPrimitive("on my way")))
        sockets.last.receive(request(tool = "reply_notification", args = reply))
        sockets.last.receive(request(tool = "type_text", id = "req-00000002",
            args = JsonObject(mapOf("text" to JsonPrimitive("4111 1111 1111 1111")))))
        sockets.last.receive(request(tool = "device_status", id = "req-00000003", category = "send"))
        store.preset = "operator"
        sockets.last.receive(request(tool = "reply_notification", id = "req-00000004", args = reply))
        val results = sockets.last.results()
        results.forEach { assertTrue(Signing.verify(it, SignedKind.ActionResult, Signing.publicB64(deviceKey))) }
        assertEquals(
            listOf(
                "blocked" to "not available yet", // ask_first, but this version cannot send replies: no card
                "blocked" to "blocked by the device guardian",
                "blocked" to "category does not match the tool",
                "blocked" to "not available yet",
            ),
            results.map { it.str("status") to (it["result"] as JsonObject).str("reason") },
        )
        assertEquals(0, status.statusReads)
    }

    @Test
    fun killClosesVoidsAndRefusesToStart() {
        val link = link()
        link.start()
        val socket = sockets.last
        socket.drop() // a reconnect is now pending
        link.kill()
        assertTrue(store.kill)
        assertEquals(LinkState.STOPPED, link.state)
        scheduler.advance(120_000)
        assertEquals(1, sockets.opened.size)
        assertFalse(link.start())
        assertFalse(link(FakeSockets(), kv).start())
        socket.receive(request()) // a late frame on the old connection is void
        assertEquals(0, status.statusReads)
    }

    @Test
    fun killSetElsewhereBlocksPendingReconnect() {
        val link = link()
        link.start()
        sockets.last.drop()
        store.kill = true // e.g. the Quick Settings tile, through the shared store
        scheduler.advance(120_000)
        assertEquals(1, sockets.opened.size)
        assertEquals(LinkState.STOPPED, link.state)
    }

    @Test
    fun startsAgainOnceKillIsTurnedOff() {
        val link = link()
        store.kill = true
        assertFalse(link.start())
        store.kill = false
        assertTrue(link.start())
        assertEquals(LinkState.CONNECTED, link.state)
    }
}
