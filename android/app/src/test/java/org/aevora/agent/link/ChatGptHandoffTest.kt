package org.aevora.agent.link

import java.util.concurrent.Executor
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
import org.aevora.agent.core.FullControlGrant
import org.aevora.agent.core.HandoffReply
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.core.SignedKind
import org.aevora.agent.core.Signing
import org.aevora.agent.guardian.ApproveGate
import org.aevora.agent.guardian.CardLine
import org.aevora.agent.guardian.FullControlCard
import org.aevora.agent.guardian.Grants
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeChatGpt(
    var isInstalled: Boolean = true,
    var shares: Boolean = true,
    /** What boxShows answers after a share. */
    var shows: Boolean? = true,
    var fills: Boolean = true,
) : ChatGptApp {
    val calls = mutableListOf<String>()
    override fun installed() = isInstalled
    override fun share(text: String) = shares.also { calls += "share $text" }
    override fun launch() = true.also { calls += "launch" }
    override fun boxShows(text: String) = shows.also { calls += "boxShows" }
    override fun fillBox(text: String) = fills.also { calls += "fill $text" }
}

class FakeNotices : HandoffNotices {
    val events = mutableListOf<String>()
    override fun waiting(handoffId: String) { events += "waiting $handoffId" }
    override fun dismiss(handoffId: String) { events += "dismiss $handoffId" }
    override fun grantChanged() { events += "grant" }
}

/** The ChatGPT hand-off on the device (DESIGN section 12), end to end through [HubLink]. */
class ChatGptHandoffTest {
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
    private val lock = FakeLock()
    private val approvals = Approvals(guardian, Grants(SoftGrantKey()) { clock.now }, scheduler, clock, lock) { store.kill }
    private val chatgpt = FakeChatGpt()
    private val notices = FakeNotices()
    private val screen = FakeScreen(on = false)
    private val handoff = ChatGptHandoff(store, clock, chatgpt, notices)
    private val link = HubLink(
        store, deviceKey, KeyPath.WRAPPED, guardian, sockets, scheduler, clock, FakeStatus(), "0.1.0-test",
        approvals, NotificationsTool(guardian, FakeNotifications()), ScreenTools(guardian, screen, FakeLauncher(), "org.aevora.agent"),
        FilesTool(MemoryShare()), MemoryAudit(), Backoff(random = Random(7)), handoff = handoff,
    ).also { it.start() }

    private val hid = "0123456789abcdef0123456789abcdef"
    private val prompt = "Summarise this:\nline two \"quoted\""

    private fun open(id: String = "req-00000001", args: JsonObject = JsonObject(mapOf("handoff_id" to JsonPrimitive(hid), "prompt" to JsonPrimitive(prompt)))) =
        ActionRequest(id, "dev-a1b2", "chatgpt_open", args, "type_text", 3, clock.now, clock.now + 120)

    private fun grantReq(scope: String, id: String = "req-00000002") =
        ActionRequest(id, "dev-a1b2", "fullcontrol_grant", JsonObject(mapOf("scope" to JsonPrimitive(scope))), "ai_handoff", 3, clock.now, clock.now + 120)

    private fun send(r: ActionRequest) = sockets.last.receive(
        Envelope(EnvelopeType.ACTION_REQUEST, Signing.sign(r.toJson(), SignedKind.ActionRequest, hubKey)),
    )

    private fun results(): List<ActionResult> = sockets.last.frames().filter { it.type == EnvelopeType.ACTION_RESULT }.map {
        assertTrue(Signing.verify(it.msg, SignedKind.ActionResult, Signing.publicB64(deviceKey)))
        ActionResult.fromJson(it.msg)
    }

    private fun replies() = sockets.last.frames().filter { it.type == EnvelopeType.HANDOFF_REPLY }.map { it.msg }

    private fun ActionResult.reason() = result.jsonObject.str("reason")

    private fun placed() {
        send(open())
        assertTrue(approvals.approve("req-00000001"))
        assertEquals(ResultStatus.DONE, results().single().status)
    }

    // --- chatgpt_open ---------------------------------------------------------------------------

    @Test
    fun chatgptOpenAlwaysGetsTheOrdinaryCardWithTheFullPrompt() {
        store.preset = "operator" // allows type_text without asking
        send(open())
        val card = approvals.current()!!
        assertNull(card.fullControl)
        assertEquals("TYPE_TEXT", card.category)
        assertEquals(3, card.tier)
        assertEquals(prompt, card.args.single { it.name == "prompt" }.shown)
        assertEquals(ChatGptHandoff.OPEN_DETAIL, card.detail)
        assertEquals(emptyList<String>(), chatgpt.calls)
        assertEquals(emptyList<ActionResult>(), results())
    }

    @Test
    fun approvedOpenSharesThePromptAndWaitsForBringBack() {
        placed()
        assertEquals(JsonObject(emptyMap()), results().single().result)
        assertEquals(listOf("share $prompt", "boxShows"), chatgpt.calls) // shared and seen: no accessibility fill, never Send
        assertEquals(listOf("waiting $hid"), notices.events)
        assertTrue(handoff.isWaiting(hid))
    }

    @Test
    fun notInstalledIsAnError() {
        chatgpt.isInstalled = false
        send(open())
        approvals.approve("req-00000001")
        val r = results().single()
        assertEquals(ResultStatus.ERROR, r.status)
        assertEquals("ChatGPT app is not installed", r.reason())
        assertFalse(handoff.isWaiting(hid))
        assertEquals(emptyList<String>(), notices.events)
    }

    @Test
    fun sharedTextNotInTheBoxFallsBackToSettingItThroughAccessibility() {
        chatgpt.shows = false
        placed()
        assertEquals(listOf("share $prompt", "boxShows", "fill $prompt"), chatgpt.calls)

        val other = FakeChatGpt(shares = false)
        val h2 = ChatGptHandoff(store, clock, other, FakeNotices())
        assertEquals(ResultStatus.DONE, h2.run(open(), "dev-a1b2", deviceKey) { false }.status)
        assertEquals(listOf("share $prompt", "launch", "fill $prompt"), other.calls)

        val noBox = ChatGptHandoff(store, clock, FakeChatGpt(shows = false, fills = false), FakeNotices())
        assertEquals(ChatGptHandoff.NOT_PLACED, (noBox.run(open(), "dev-a1b2", deviceKey) { false }.body as JsonObject).str("reason"))
    }

    @Test
    fun unreadableBoxTrustsTheShare() {
        chatgpt.shows = null // accessibility off
        placed()
        assertEquals(listOf("share $prompt", "boxShows"), chatgpt.calls)
    }

    @Test
    fun malformedOpenArgsAreRefusedBeforeACard() {
        send(open(args = JsonObject(mapOf("handoff_id" to JsonPrimitive("short"), "prompt" to JsonPrimitive("x")))))
        assertNull(approvals.current())
        assertEquals(ChatGptHandoff.BAD_ARGS, results().single().reason())
    }

    @Test
    fun sensitiveAppInFrontWhenTheCardIsApprovedRefusesTheOpen() {
        screen.on = true
        send(open())
        screen.cardClosing { screen.front = "com.barclays.android.barclaysmobilebanking" }
        approvals.approve("req-00000001")
        assertEquals(ResultStatus.BLOCKED, results().single().status)
        assertEquals(emptyList<String>(), chatgpt.calls)
    }

    // --- Bring back -----------------------------------------------------------------------------

    @Test
    fun bringBackSendsOnlyOnTheExplicitTapAndOnlyOnce() {
        placed()
        val screen = handoff.bringBack(hid, link::sendHandoffReply)
        assertTrue(screen.wantsClipboard)
        screen.load("Here is the summary.\nSecond line")
        assertFalse(screen.wantsClipboard)
        screen.load("something else copied later") // read once: ignored
        assertEquals(listOf("Here is the summary.", "Second line"), screen.view!!.preview)
        assertEquals(emptyList<JsonObject>(), replies()) // loading sends nothing

        assertEquals(ChatGptHandoff.SendOutcome.SENT, screen.send())
        assertEquals(ChatGptHandoff.SendOutcome.ALREADY_SENT, screen.send())
        assertEquals(ChatGptHandoff.SendOutcome.NOT_WAITING, handoff.bringBack(hid, link::sendHandoffReply).apply { load("again") }.send())
        val msg = replies().single()
        assertTrue(Signing.verify(msg, SignedKind.HandoffReply, Signing.publicB64(deviceKey)))
        assertEquals(HandoffReply(hid, "dev-a1b2", "Here is the summary.\nSecond line", clock.now, msg.str("sig")), HandoffReply.fromJson(msg))
        assertEquals(listOf("waiting $hid", "dismiss $hid"), notices.events)
        assertFalse(handoff.isWaiting(hid))
    }

    @Test
    fun cancelDiscardsAndSendsNothing() {
        placed()
        val screen = handoff.bringBack(hid, link::sendHandoffReply)
        screen.load("reply")
        screen.cancel()
        assertNull(screen.view)
        assertEquals(ChatGptHandoff.SendOutcome.ALREADY_SENT, screen.send())
        assertEquals(emptyList<JsonObject>(), replies())
        assertTrue(handoff.isWaiting(hid)) // a later Bring back may still send
    }

    @Test
    fun nothingIsSentForAnUnknownHandoffAnEmptyClipboardOrWithoutAConnection() {
        val stray = handoff.bringBack(hid, link::sendHandoffReply)
        assertFalse(stray.wantsClipboard) // not waiting: the clipboard is not even read
        stray.load("x")
        assertEquals(ChatGptHandoff.SendOutcome.NOT_WAITING, stray.send())

        placed()
        val empty = handoff.bringBack(hid, link::sendHandoffReply).apply { load("  ") }
        assertNull(empty.view)
        assertEquals(ChatGptHandoff.SendOutcome.NOTHING_TO_SEND, empty.send())

        sockets.last.drop()
        val offline = handoff.bringBack(hid, link::sendHandoffReply).apply { load("reply") }
        assertEquals(ChatGptHandoff.SendOutcome.NOT_CONNECTED, offline.send())
        assertTrue(handoff.isWaiting(hid)) // still waiting: the owner can try again
        scheduler.advance(60_000)
        assertEquals(ChatGptHandoff.SendOutcome.SENT, offline.send())
        assertEquals(1, replies().size)
    }

    @Test
    fun aHandoffStopsWaitingAfterAnHour() {
        placed()
        clock.now += ChatGptHandoff.WAIT_S + 1
        assertFalse(handoff.isWaiting(hid))
    }

    @Test
    fun longRepliesAreCutWithANoteAndNeverSplitASurrogatePair() {
        val long = "a".repeat(150_000)
        val cut = ChatGptHandoff.replyText(long)
        assertTrue(cut.length <= ChatGptHandoff.MAX_REPLY_CHARS)
        assertTrue(cut.endsWith("[Aevora cut this reply: it was 150000 characters; only the first part is here.]"))
        assertTrue(ChatGptHandoff.preview(long).cut)
        val emoji = "😀".repeat(60_000) // 120000 UTF-16 units
        val cutEmoji = ChatGptHandoff.replyText(emoji)
        assertTrue(cutEmoji.length <= ChatGptHandoff.MAX_REPLY_CHARS)
        assertFalse(cutEmoji.substringBefore("\n\n[Aevora").last().isHighSurrogate())
        assertEquals("a�b", ChatGptHandoff.replyText("a\uD800b"))
        assertEquals("short", ChatGptHandoff.replyText("short"))
        val view = ChatGptHandoff.preview((1..15).joinToString("\n") { "line $it" })
        assertEquals(10, view.preview.size)
        assertEquals(5, view.moreLines)
    }

    // --- fullcontrol_grant ----------------------------------------------------------------------

    private fun grantResult(): FullControlGrant {
        val r = results().single()
        assertEquals(ResultStatus.DONE, r.status)
        val g = r.result.jsonObject
        assertTrue(Signing.verify(g, SignedKind.FullControlGrant, Signing.publicB64(deviceKey)))
        return FullControlGrant.fromJson(g)
    }

    @Test
    fun approvedGrantIsADeviceSignedFullControlGrant() {
        store.fullControlDailyLimit = 7
        send(grantReq("minutes:60"))
        assertTrue(approvals.approve("req-00000002"))
        val g = grantResult()
        assertEquals(FullControlGrant("req-00000002", "dev-a1b2", "minutes:60", clock.now, clock.now + 3600, 7, g.sig), g)
        assertEquals(ActiveGrant("req-00000002", "minutes:60", clock.now + 3600, 7), handoff.activeGrant())
        assertEquals(listOf("grant"), notices.events)
        clock.now += 3600
        assertNull(handoff.activeGrant())
    }

    @Test
    fun grantExpiryIsBoundedAndTaskScopeIsFourHours() {
        val expected = mapOf("minutes:15" to 900L, "minutes:60" to 3600L, "minutes:120" to 7200L, "minutes:240" to 14_400L, "task:abc_1-2" to 14_400L)
        for ((scope, seconds) in expected) {
            val h = ChatGptHandoff(store, clock, chatgpt, FakeNotices())
            val g = FullControlGrant.fromJson(h.run(grantReq(scope), "dev-a1b2", deviceKey) { false }.body as JsonObject)
            assertEquals(scope, seconds, g.expiresAt - g.issuedAt)
            assertTrue(scope, g.expiresAt <= g.issuedAt + 4 * 3600)
        }
        for (bad in listOf("minutes:30", "minutes:480", "task:", "task:a b", "forever")) {
            assertNull(bad, FullControlCard.seconds(bad))
        }
    }

    @Test
    fun badScopeIsRefusedBeforeACard() {
        send(grantReq("minutes:480"))
        assertNull(approvals.current())
        assertEquals(ChatGptHandoff.BAD_ARGS, results().single().reason())
    }

    @Test
    fun dailyLimitDefaultsToTenAndStaysWithinZeroToHundred() {
        assertEquals(10, store.fullControlDailyLimit)
        store.fullControlDailyLimit = 150
        assertEquals(100, store.fullControlDailyLimit)
        store.fullControlDailyLimit = -3
        assertEquals(0, store.fullControlDailyLimit)
        assertEquals(100, FullControlCard.step(100, 1))
        assertEquals(0, FullControlCard.step(0, -1))
        assertEquals(11, FullControlCard.step(10, 1))
        val kv = MemoryKv().apply { putLong(AgentStore.FULL_CONTROL_DAILY_LIMIT, 500) }
        assertEquals(100, AgentStore(kv).fullControlDailyLimit) // a stored value out of range is never used
    }

    @Test
    fun everyGrantCardRenderModelCarriesTheWarningInBold() {
        val warning = "Full control conflicts with OpenAI's terms (no automatic or programmatic extraction of output) " +
            "and could put your ChatGPT account at risk."
        val scopes = listOf("minutes:15" to "for 15 minutes", "minutes:60" to "for 60 minutes", "minutes:120" to "for 120 minutes", "minutes:240" to "for 240 minutes", "task:t1" to "for this task")
        scopes.forEachIndexed { i, (scope, text) ->
            send(grantReq(scope, id = "req-0000010$i"))
            val card = approvals.current()!!
            val fc = card.fullControl!!
            assertEquals(CardLine(warning, bold = true), fc.lines.first())
            assertEquals(text, fc.scopeText)
            assertTrue(fc.lines.any { text in it.text })
            approvals.deny(card.requestId)
        }
        assertNull(approvals.current())
    }

    @Test
    fun lockedOrInsecureDeviceIssuesNoGrant() {
        send(grantReq("minutes:15"))
        lock.unlocked = false
        assertFalse(approvals.approve("req-00000002"))
        lock.unlocked = true
        lock.secure = false
        assertFalse(approvals.approve("req-00000002"))
        assertEquals(emptyList<ActionResult>(), results())
        assertNull(handoff.activeGrant())
        assertEquals(emptyList<String>(), notices.events)
    }

    @Test
    fun cardSwapProtectionAppliesToTheGrantCard() {
        var ms = 0L
        val gate = ApproveGate { ms }
        // An ordinary card is up; the grant card waits behind it.
        send(ActionRequest("req-00000001", "dev-a1b2", "list_notifications", JsonObject(emptyMap()), "read_device", 1, clock.now, clock.now + 10))
        send(grantReq("minutes:60"))
        gate.shown(approvals.current()!!.requestId)
        ms += ApproveGate.ARM_MS
        assertTrue(gate.down()) // the finger goes down on the ordinary card
        scheduler.advance(10_000) // it times out and the grant card takes its place under the finger
        val grantCard = approvals.current()!!
        assertNotNull(grantCard.fullControl)
        gate.shown(grantCard.requestId)
        assertNull(gate.up()) // the lift approves nothing
        assertFalse(gate.down()) // and the grant card's Approve is not live yet
        ms += ApproveGate.ARM_MS
        assertTrue(gate.down())
        assertEquals("req-00000002", gate.up())
        assertNull(handoff.activeGrant())
    }

    @Test
    fun killSwitchEndsTheGrantLocally() {
        send(grantReq("minutes:60"))
        approvals.approve("req-00000002")
        assertNotNull(handoff.activeGrant())
        KillSwitch(store, approvals, Executor { it.run() }, handoff::endGrant).kill(null)
        assertNull(handoff.activeGrant())
        assertEquals(listOf("grant", "grant"), notices.events)
        assertFalse(link.sendHandoffReply(hid, "x")) // nothing goes out once killed
    }

    @Test
    fun linkKillEndsTheGrantToo() {
        send(grantReq("minutes:60"))
        approvals.approve("req-00000002")
        link.kill()
        assertNull(handoff.activeGrant())
    }
}
