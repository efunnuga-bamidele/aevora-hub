package org.aevora.agent.link

import kotlin.random.Random
import kotlinx.serialization.json.JsonElement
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
import org.aevora.agent.guardian.Grants
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The accessibility tools through [HubLink], Guardian and the approval cards. */
class ScreenFlowTest {
    private val hubKey = BcSigner.generate()
    private val deviceKey = BcSigner.generate()
    private val store = AgentStore(MemoryKv()).apply {
        savePairing(HubPairing("wss://hub.example.ts.net", Signing.publicB64(hubKey), "dev-a1b2"))
        picklistSeen = true
    }
    private val picklist = mutableSetOf<String>()
    private val guardian = Guardian(Fixtures.taxonomy) { picklist }
    private val clock = FakeClock()
    private val scheduler = ManualScheduler()
    private val sockets = FakeSockets()
    private val approvals = Approvals(guardian, Grants(SoftGrantKey()) { clock.now }, scheduler, clock, FakeLock())
    private val send = FakeNode(desc = "Send", bounds = Bounds(900, 1800, 1080, 1900))
    private val field = FakeNode("Message", bounds = Bounds(0, 1800, 900, 1900), editable = true)
    private val screen = FakeScreen(tree = FakeNode(kids = mutableListOf(field, send)))
    private val notes = FakeNotifications()
    private val launcher = FakeLauncher()
    private val share = MemoryShare()
    private val status = FakeStatus()
    private val link = HubLink(
        store, deviceKey, KeyPath.WRAPPED, guardian, sockets, scheduler, clock, status, "0.1.0-test",
        approvals, NotificationsTool(guardian, notes), ScreenTools(guardian, screen, launcher, "org.aevora.agent"), FilesTool(share),
        MemoryAudit(), Backoff(random = Random(7)),
    ).also { it.start() }
    private var nextId = 1

    private fun send(tool: String, vararg args: Pair<String, JsonElement>): String {
        val id = "req-%08d".format(nextId++)
        val category = guardian.tools.getValue(tool)
        val r = ActionRequest(id, "dev-a1b2", tool, JsonObject(args.toMap()), category, guardian.tier(category), clock.now, clock.now + 120)
        sockets.last.receive(Envelope(EnvelopeType.ACTION_REQUEST, Signing.sign(r.toJson(), SignedKind.ActionRequest, hubKey)))
        return id
    }

    private fun results(): List<ActionResult> = sockets.last.frames().filter { it.type == EnvelopeType.ACTION_RESULT }
        .map { ActionResult.fromJson(it.msg) }

    private fun ActionResult.reason() = result.jsonObject.str("reason")

    private val everyTool: List<Pair<String, Array<Pair<String, JsonElement>>>> = listOf(
        "read_screen" to arrayOf(),
        "screenshot" to arrayOf(),
        "open_app" to arrayOf("package" to JsonPrimitive("org.example.maps")),
        "tap" to arrayOf("node_id" to JsonPrimitive(1)),
        "scroll" to arrayOf("direction" to JsonPrimitive("down")),
        "back" to arrayOf(),
        "home" to arrayOf(),
        "type_text" to arrayOf("node_id" to JsonPrimitive(0), "text" to JsonPrimitive("hi")),
    )

    @Test
    fun foregroundChangedBetweenApprovalAndExecutionIsNotExecuted() {
        val id = send("back")
        val card = approvals.current()!!
        assertEquals("App in front: org.example.chat", card.detail)
        screen.front = "org.example.mail" // another app came up while the card waited
        assertTrue(approvals.approve(id))
        val r = results().single()
        assertEquals(ResultStatus.DENIED, r.status)
        assertEquals(ScreenTools.seen(ScreenTools.FOREGROUND_CHANGED, "org.example.mail"), r.reason())
        assertEquals(emptyList<String>(), screen.acts)
    }

    @Test
    fun appPicklistedWhileTheCardWaitedIsBlocked() {
        screen.front = "com.revolut.revolut"
        val id = send("back")
        picklist += "com.revolut.revolut" // ticked on the picklist before the owner approved
        assertTrue(approvals.approve(id))
        val r = results().single()
        assertEquals(ResultStatus.BLOCKED, r.status)
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, r.reason())
        assertEquals(emptyList<String>(), screen.acts)
    }

    @Test
    fun sensitiveForegroundBlocksEveryToolWithoutACard() {
        screen.front = "com.chase.bank"
        for (preset in listOf("assistant", "operator")) {
            store.preset = preset
            everyTool.forEach { (tool, args) -> send(tool, *args) }
        }
        val rs = results()
        assertEquals(everyTool.size * 2, rs.size)
        rs.forEach { assertEquals(ResultStatus.BLOCKED, it.status) }
        assertNull(approvals.current())
        assertEquals(emptyList<String>(), screen.acts)
        // list_notifications too: the app in front is Guardian's foregroundApp now.
        send("list_notifications")
        assertEquals(ResultStatus.BLOCKED, results().last().status)
        assertEquals(0, notes.reads)
    }

    @Test
    fun approvedTapActsOnTheShownTarget() {
        val id = send("tap", "node_id" to JsonPrimitive(1))
        assertEquals("App in front: org.example.chat\nTarget: \"Send\" [900,1800,1080,1900]", approvals.current()!!.detail)
        assertTrue(approvals.approve(id))
        assertEquals(ResultStatus.DONE, results().single().status)
        assertEquals(listOf("tap 990,1850"), screen.acts)
    }

    @Test
    fun typeTextCardShowsTheExactText() {
        val text = "Running late, " + "really ".repeat(100)
        val id = send("type_text", "node_id" to JsonPrimitive(0), "text" to JsonPrimitive(text))
        val card = approvals.current()!!
        assertEquals(text, card.args.single { it.name == "text" }.shown)
        assertTrue(card.detail!!.endsWith("Target: \"Message\" [0,1800,900,1900]"))
        assertTrue(approvals.approve(id))
        assertEquals(listOf(text), field.typed)
    }

    @Test
    fun picklistNotSeenGatesNotificationsAndScreenTools() {
        store.picklistSeen = false
        store.preset = "operator" // read_device would run at once
        send("list_notifications")
        everyTool.forEach { (tool, args) -> send(tool, *args) }
        results().forEach {
            assertEquals(ResultStatus.ERROR, it.status)
            assertEquals("pick your banking apps first", it.reason())
        }
        assertEquals(everyTool.size + 1, results().size)
        assertEquals(0, notes.reads)
        assertEquals(emptyList<String>(), screen.acts)
        assertNull(approvals.current())
        store.picklistSeen = true
        send("list_notifications")
        assertEquals(ResultStatus.DONE, results().last().status)
        send("device_status") // not gated
        assertEquals(ResultStatus.DONE, results().last().status)
    }

    @Test
    fun accessibilityOffIsAnErrorWithoutACard() {
        screen.on = false
        everyTool.forEach { (tool, args) -> send(tool, *args) }
        results().forEach {
            assertEquals(ResultStatus.ERROR, it.status)
            assertEquals("accessibility is off", it.reason())
        }
        assertNull(approvals.current())
    }

    @Test
    fun anApprovedActionRunsOnTheLauncherOnceTheClosingCardHasGone() {
        // Seen on HyperOS (v0.1.3): after Approve the card stays focused, then nothing is focused, then Home.
        val home = "com.mi.android.globallauncher"
        val card = ScreenWindow(9, WindowKind.APPLICATION, active = true, focused = true, pkg = "org.aevora.agent", cls = "org.aevora.agent.ui.ApprovalActivity")
        screen.front = home
        val id = send("open_app", "package" to JsonPrimitive("com.miui.calculator"))
        assertEquals("App in front: $home", approvals.current()?.detail)
        screen.steps(
            listOf(card),
            listOf(ScreenWindow(1, WindowKind.APPLICATION, active = false, focused = false, pkg = home), card.copy(active = false, focused = false)),
            null,
        )
        assertTrue(approvals.approve(id))
        assertEquals(ResultStatus.DONE, results().single().status)
        assertEquals(listOf("com.miui.calculator"), launcher.launched)
    }

    @Test
    fun killBetweenApproveAndTheEndOfTheSettleWaitActsOnNothing() {
        for ((tool, args) in everyTool) {
            val id = send(tool, *args)
            assertEquals(id, approvals.current()?.requestId)
            screen.cardClosing { store.kill = true } // the tile, the notification's Stop or the app, mid-wait
            assertTrue(approvals.approve(id))
            store.kill = false
        }
        val rs = results()
        assertEquals(everyTool.size, rs.size)
        rs.forEach {
            assertEquals(ResultStatus.DENIED, it.status)
            assertEquals(Approvals.STOPPED, it.reason())
        }
        assertEquals(emptyList<String>(), screen.acts)
        assertEquals(emptyList<String>(), field.typed)
        assertEquals(emptyList<String>(), launcher.launched)
        assertEquals(0, screen.captures)
    }

    @Test
    fun requestArrivingAfterKillButBeforeTheLinkStopsGetsNoCard() {
        store.kill = true // set by AgentControl.kill before it stops the link
        everyTool.forEach { (tool, args) -> send(tool, *args) }
        send("list_notifications")
        results().forEach {
            assertEquals(ResultStatus.DENIED, it.status)
            assertEquals(Approvals.STOPPED, it.reason())
        }
        assertEquals(everyTool.size + 1, results().size)
        assertNull(approvals.current())
        assertEquals(emptyList<String>(), screen.acts)
    }

    @Test
    fun notificationsAndFilesRecheckTheAppInFrontAtExecution() {
        share.files["a.txt"] = "hi".toByteArray()
        val cases = listOf(
            "com.chase.bank" to ScreenTools.SENSITIVE_FOREGROUND, // came up while the card waited
            "org.aevora.agent" to ScreenTools.seen(ScreenTools.OWN_SCREEN, "org.aevora.agent"), // the agent's own screen never left
        )
        for ((front, why) in cases) {
            val ids = listOf(
                send("list_notifications"),
                send("put_file", "path" to JsonPrimitive("b.txt"), "base64" to JsonPrimitive("aGk=")),
                send("get_file", "path" to JsonPrimitive("a.txt")),
            )
            screen.front = front
            ids.forEach { assertTrue(approvals.approve(it)) }
            screen.front = "org.example.chat"
            results().takeLast(3).forEach {
                assertEquals(ResultStatus.BLOCKED, it.status)
                assertEquals(why, it.reason())
            }
        }
        assertEquals(0, notes.reads)
        assertEquals(setOf("a.txt"), share.files.keys) // b.txt never written
        // device_status (compute) runs in front of a sensitive app, as Guardian's floor allows.
        screen.front = "com.chase.bank"
        send("device_status")
        assertEquals(ResultStatus.DONE, results().last().status)
        assertEquals(1, status.statusReads)
    }

    @Test
    fun everyRunnableToolHasATaxonomyCategory() {
        assertTrue(HubLink.RUNNABLE.all { it in guardian.tools })
    }
}
