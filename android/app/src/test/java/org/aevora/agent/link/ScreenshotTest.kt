package org.aevora.agent.link

import java.util.Base64
import kotlin.random.Random
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.ActionResult
import org.aevora.agent.core.BcSigner
import org.aevora.agent.core.Envelope
import org.aevora.agent.core.EnvelopeType
import org.aevora.agent.core.Fixtures
import org.aevora.agent.core.KeystoreLikeSigner
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.core.SignedKind
import org.aevora.agent.core.Signing
import org.aevora.agent.guardian.Grants
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `screenshot` on its own and through [HubLink] and the approval cards. */
class ScreenshotTest {
    private val hubKey = BcSigner.generate()
    /** Like the phone's Keystore key: refuses to sign more than 16 KiB. */
    private val deviceKey = KeystoreLikeSigner()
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
    private val audit = MemoryAudit()
    private val screen = FakeScreen()
    private val tools = ScreenTools(guardian, screen, FakeLauncher(mapOf("org.example.chat" to "Chat")), "org.aevora.agent")
    private val link = HubLink(
        store, deviceKey, KeyPath.WRAPPED, guardian, sockets, scheduler, clock, FakeStatus(), "0.1.0-test",
        approvals, NotificationsTool(guardian, FakeNotifications()), tools, FilesTool(MemoryShare()),
        audit, Backoff(random = Random(7)),
    ).also { it.start() }
    private var nextId = 1

    private fun send(): String {
        val id = "req-%08d".format(nextId++)
        val r = ActionRequest(id, "dev-a1b2", "screenshot", JsonObject(emptyMap()), "read_device", 1, clock.now, clock.now + 120)
        sockets.last.receive(Envelope(EnvelopeType.ACTION_REQUEST, Signing.sign(r.toJson(), SignedKind.ActionRequest, hubKey)))
        return id
    }

    private fun results(): List<ActionResult> = sockets.last.frames().filter { it.type == EnvelopeType.ACTION_RESULT }
        .map {
            assertTrue(Signing.verify(it.msg, SignedKind.ActionResult, Signing.publicB64(deviceKey)))
            ActionResult.fromJson(it.msg)
        }

    private fun ActionResult.reason() = result.jsonObject.str("reason")

    @Test
    fun cardNamesTheAppInFrontAndTheResultIsAPng() {
        val id = send()
        val card = approvals.current()!!
        assertEquals("Take a screenshot of Chat", card.action)
        assertEquals("App in front: org.example.chat\n" + ScreenTools.SCREENSHOT_WARNING, card.detail)
        assertEquals("Nothing in a screenshot is hidden. Check the screen before you approve.", ScreenTools.SCREENSHOT_WARNING)
        assertEquals(0, screen.captures)
        assertTrue(approvals.approve(id))
        val r = results().single()
        assertEquals(ResultStatus.DONE, r.status)
        val body = r.result.jsonObject
        assertEquals("org.example.chat", body.str("package"))
        assertEquals("576", body.str("width"))
        assertEquals("1280", body.str("height"))
        assertEquals("jpeg", body.str("format"))
        assertArrayEquals((screen.shot as Capture.Jpeg).bytes, Base64.getDecoder().decode(body.str("image_base64")))
    }

    @Test
    fun blockedWithoutACardWhileASensitiveAppOrTheAgentIsInFront() {
        for (preset in listOf("assistant", "operator")) {
            store.preset = preset
            for (front in listOf("com.chase.bank", "org.aevora.agent")) {
                screen.front = front
                send()
            }
        }
        val rs = results()
        assertEquals(4, rs.size)
        rs.forEach { assertEquals(ResultStatus.BLOCKED, it.status) }
        assertEquals(ScreenTools.seen(ScreenTools.OWN_SCREEN, "org.aevora.agent"), rs[1].reason())
        assertNull(approvals.current())
        assertEquals(0, screen.captures)
    }

    @Test
    fun reCheckedRightBeforeTheCapture() {
        val id = send()
        screen.cardClosing { screen.front = "com.chase.bank" } // the bank came up as the card closed
        assertTrue(approvals.approve(id))
        assertEquals(ResultStatus.BLOCKED, results().single().status)
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, results().single().reason())
        assertEquals(0, screen.captures)

        screen.front = "org.example.chat"
        val again = send()
        picklist += "org.example.chat" // ticked as a banking app while the card waited
        assertTrue(approvals.approve(again))
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, results().last().reason())
        assertEquals(0, screen.captures)
    }

    @Test
    fun aCaptureTakenAsAnotherAppCameUpIsDiscarded() {
        screen.onCapture = { screen.front = "com.chase.bank" }
        val r = tools.run(ActionRequest("req-00000009", "dev-a1b2", "screenshot", JsonObject(emptyMap()), "read_device", 1, 0, 120), "org.example.chat", null)
        assertEquals(1, screen.captures)
        assertEquals(ResultStatus.BLOCKED, r.status)
        assertTrue("image_base64" !in r.body.jsonObject)
    }

    @Test
    fun theNotificationShadeIsNeverCaptured() {
        screen.front = "com.android.systemui"
        send()
        assertNull(approvals.current())
        assertEquals(ScreenTools.seen(ScreenTools.OFF_LIMITS_SYSTEM_UI, "com.android.systemui"), results().single().reason())

        screen.front = "org.example.chat"
        val id = send()
        screen.cardClosing { screen.front = "com.android.systemui" } // the shade was pulled down as the card closed
        assertTrue(approvals.approve(id))
        assertEquals(ScreenTools.seen(ScreenTools.OFF_LIMITS_SYSTEM_UI, "com.android.systemui"), results().last().reason())
        assertEquals(0, screen.captures)
    }

    @Test
    fun everyPresetAsksBeforeAScreenshot() {
        for (preset in listOf("operator", "autopilot")) { // read_device runs at once there, but not a screenshot
            store.preset = preset
            val before = screen.captures
            val id = send()
            val card = approvals.current()!!
            assertEquals(id, card.requestId)
            assertTrue(card.detail!!.endsWith(ScreenTools.SCREENSHOT_WARNING))
            assertEquals(before, screen.captures)
            assertEquals(emptyList<ActionResult>(), results().filter { it.id == id })
            assertTrue(approvals.approve(id))
            assertEquals(ResultStatus.DONE, results().single { it.id == id }.status)
        }
        assertEquals(2, screen.captures)
    }

    @Test
    fun aRefusedCaptureIsAnError() {
        store.preset = "operator"
        screen.shot = Capture.Failed("the app in front does not allow screenshots")
        assertTrue(approvals.approve(send()))
        val r = results().single()
        assertEquals(ResultStatus.ERROR, r.status)
        assertEquals("the app in front does not allow screenshots", r.reason())
    }

    /** The POCO X7 crash (0.1.4): a ~1 MB screenshot result went whole to the Keystore signer. */
    @Test
    fun aLargeScreenshotIsSignedV2AndTheKeystoreSeesAtMost64Bytes() {
        val jpeg = Random(3).nextBytes(1024 * 1024)
        screen.shot = Capture.Jpeg(jpeg, 576, 1280)
        val id = send()
        deviceKey.inputs.clear()
        assertTrue(approvals.approve(id))
        val r = results().single()
        assertEquals(ResultStatus.DONE, r.status)
        assertArrayEquals(jpeg, Base64.getDecoder().decode(r.result.jsonObject.str("image_base64")))
        assertTrue(deviceKey.inputs.toString(), deviceKey.inputs.isNotEmpty() && deviceKey.inputs.all { it <= 64 })
        assertNull(store.lastError)
    }

    @Test
    fun aToolThatThrowsIsAnsweredErrorNamingOnlyTheClass() {
        screen.onCapture = { throw IllegalStateException("private screen text") }
        clock.now += 5
        val id = send()
        assertTrue(approvals.approve(id)) // nothing escapes to the card's worker thread
        val r = results().single()
        assertEquals(ResultStatus.ERROR, r.status)
        assertEquals("the device could not answer (IllegalStateException)", r.reason())
        assertFalse(sockets.last.sent.any { "private screen text" in it })
        assertEquals(LastError(clock.now, "screenshot", "IllegalStateException"), store.lastError)
        assertEquals("error: the device could not answer (IllegalStateException)", audit.rows.last().outcome)
    }

    @Test
    fun aResultTheKeystoreRefusesIsAnsweredWithASmallSignedError() {
        val id = send()
        deviceKey.refuseNext = 1 // the screenshot's result; the error after it signs
        assertTrue(approvals.approve(id))
        val r = results().single()
        assertEquals(ResultStatus.ERROR, r.status)
        assertEquals("the device could not answer (SignatureException)", r.reason())
        assertEquals("screenshot", store.lastError!!.tool)
        assertEquals("SignatureException", store.lastError!!.exception)
        assertEquals(1, screen.captures)
    }

    @Test
    fun whenNotEvenTheErrorCanBeSignedTheAnswerIsDroppedWithoutACrash() {
        val id = send()
        deviceKey.broken = true
        assertTrue(approvals.approve(id))
        assertEquals(emptyList<ActionResult>(), results())
        assertEquals(LastError(clock.now, "screenshot", "SignatureException"), store.lastError)
        store.lastError = null
        assertNull(store.lastError)
    }

    @Test
    fun scaledToAtMost1080OnTheLongSide() {
        assertEquals(486 to 1080, ScreenTools.scaledSize(1080, 2400))
        assertEquals(1080 to 675, ScreenTools.scaledSize(2560, 1600))
        assertEquals(800 to 600, ScreenTools.scaledSize(800, 600))
        assertEquals(1080 to 1080, ScreenTools.scaledSize(1800, 1800))
    }
}
