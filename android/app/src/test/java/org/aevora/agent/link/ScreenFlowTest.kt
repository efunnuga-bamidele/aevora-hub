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
    private val link = HubLink(
        store, deviceKey, KeyPath.WRAPPED, guardian, sockets, scheduler, clock, FakeStatus(), "0.1.0-test",
        approvals, NotificationsTool(guardian, notes), ScreenTools(guardian, screen, FakeLauncher(), "org.aevora.agent"), FilesTool(MemoryShare()),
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
        assertEquals(ScreenTools.FOREGROUND_CHANGED, r.reason())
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
    fun everyRunnableToolHasATaxonomyCategory() {
        assertTrue(HubLink.RUNNABLE.all { it in guardian.tools })
    }
}
