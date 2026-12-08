package org.aevora.agent.link

import java.util.Base64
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Aevora Share folder tools through [HubLink], Guardian and the approval cards. */
class FilesFlowTest {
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
    private val approvals = Approvals(guardian, Grants(SoftGrantKey()) { clock.now }, scheduler, clock, FakeLock())
    private val share = MemoryShare().apply { files["notes.txt"] = "old notes".toByteArray() }
    private val audit = MemoryAudit()
    private val link = HubLink(
        store, deviceKey, KeyPath.WRAPPED, guardian, sockets, scheduler, clock, FakeStatus(), "0.1.0-test",
        approvals, NotificationsTool(guardian, FakeNotifications()),
        ScreenTools(guardian, FakeScreen(on = false), FakeLauncher(), "org.aevora.agent"), FilesTool(share),
        audit, Backoff(random = Random(7)),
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

    private fun s(text: String) = JsonPrimitive(text)

    private fun b64(bytes: ByteArray) = s(Base64.getEncoder().encodeToString(bytes))

    @Test
    fun noFolderIsAnErrorWithoutACard() {
        share.chosen = false
        store.preset = "operator"
        send("list_files")
        send("get_file", "path" to s("notes.txt"))
        send("put_file", "path" to s("a.txt"), "base64" to b64(byteArrayOf(1)))
        send("delete_file", "path" to s("notes.txt"))
        results().forEach {
            assertEquals(ResultStatus.ERROR, it.status)
            assertEquals("choose the Aevora Share folder first", it.reason())
        }
        assertEquals(4, results().size)
        assertNull(approvals.current())
    }

    @Test
    fun traversalIsRefusedWithoutACard() {
        for (path in listOf("../x", "/etc/x", "a/../../x", "%2e%2e/x")) {
            send("get_file", "path" to s(path))
            send("delete_file", "path" to s(path))
        }
        results().forEach {
            assertEquals(ResultStatus.BLOCKED, it.status)
            assertEquals(FilesTool.BAD_PATH, it.reason())
        }
        assertEquals(8, results().size)
        assertNull(approvals.current())
        assertEquals(emptyList<List<String>>(), share.touched)
    }

    @Test
    fun deleteAlwaysAsksEvenUnderOperatorAndAutopilot() {
        share.files["a.txt"] = byteArrayOf(1)
        for (preset in listOf("operator", "autopilot")) {
            store.preset = preset
            val id = send("delete_file", "path" to s("a.txt"))
            val card = approvals.current()
            assertNotNull("$preset shows a card", card)
            assertEquals("Delete a file", card!!.action)
            assertEquals("a.txt", card.target)
            assertTrue(share.files.containsKey("a.txt")) // nothing deleted before the owner answers
            assertTrue(approvals.deny(id))
        }
        store.preset = "operator"
        val id = send("delete_file", "path" to s("a.txt"))
        assertTrue(approvals.approve(id))
        assertEquals(ResultStatus.DONE, results().last().status)
        assertFalse(share.files.containsKey("a.txt"))
    }

    @Test
    fun overwriteNeedsTheFlagAndTheCardShowsIt() {
        send("put_file", "path" to s("notes.txt"), "base64" to b64("new".toByteArray()))
        assertEquals(FilesTool.EXISTS, results().single().reason())
        assertNull(approvals.current())
        val id = send("put_file", "path" to s("notes.txt"), "base64" to b64("new".toByteArray()), "overwrite" to JsonPrimitive(true))
        val card = approvals.current()!!
        assertEquals("Put a file in the Aevora Share folder", card.action)
        assertTrue(card.detail!!, card.detail!!.contains("Overwrite: yes, replaces the existing file notes.txt"))
        assertEquals("true", card.args.single { it.name == "overwrite" }.shown)
        assertTrue(approvals.approve(id))
        assertEquals(ResultStatus.DONE, results().last().status)
        assertArrayEquals("new".toByteArray(), share.files["notes.txt"])
    }

    @Test
    fun overwriteAlwaysAsksEvenWhereThePresetAllowsFileWrite() {
        store.preset = "autopilot" // file_write (tier 2) runs without a card
        send("put_file", "path" to s("new.txt"), "base64" to b64(byteArrayOf(1)))
        assertEquals(ResultStatus.DONE, results().single().status) // a new file: no card
        assertNull(approvals.current())
        val id = send("put_file", "path" to s("notes.txt"), "base64" to b64("new".toByteArray()), "overwrite" to JsonPrimitive(true))
        assertEquals(id, approvals.current()?.requestId)
        assertEquals(1, results().size)
        assertArrayEquals("old notes".toByteArray(), share.files["notes.txt"])
        assertTrue(approvals.approve(id))
        assertEquals(ResultStatus.DONE, results().last().status)
        assertArrayEquals("new".toByteArray(), share.files["notes.txt"])
    }

    @Test
    fun aFileThatAppearedWhileTheCardWaitedIsNotReplaced() {
        val id = send("put_file", "path" to s("fresh.txt"), "base64" to b64("mine".toByteArray()))
        share.files["fresh.txt"] = "theirs".toByteArray()
        assertTrue(approvals.approve(id))
        assertEquals(FilesTool.EXISTS, results().single().reason())
        assertArrayEquals("theirs".toByteArray(), share.files["fresh.txt"])
    }

    @Test
    fun fileBytesAreNotTextForTheSecretFloorButThePathIs() {
        val ibanLike = "GB82WEST12345698765432AA" // valid base64 that reads as an IBAN
        assertTrue(guardian.looksSecret(ibanLike))
        val id = send("put_file", "path" to s("scan.bin"), "base64" to s(ibanLike))
        assertNotNull(approvals.current())
        assertTrue(approvals.approve(id))
        assertEquals(ResultStatus.DONE, results().last().status)
        send("put_file", "path" to s("card 4111 1111 1111 1111.txt"), "base64" to b64(byteArrayOf(1)))
        assertEquals("blocked by the device guardian", results().last().reason())
    }

    @Test
    fun fileContentsNeverReachTheAuditLog() {
        store.preset = "operator" // read_device runs at once
        val secret = "the quarterly figures".toByteArray()
        share.files["q.txt"] = secret
        send("get_file", "path" to s("q.txt"))
        val got = results().last()
        assertEquals(ResultStatus.DONE, got.status)
        val sentB64 = Base64.getEncoder().encodeToString(secret)
        assertEquals(sentB64, got.result.jsonObject.str("base64"))
        val putB64 = Base64.getEncoder().encodeToString("uploaded body".toByteArray())
        val id = send("put_file", "path" to s("up.txt"), "base64" to s(putB64))
        assertTrue(approvals.approve(id))
        assertEquals(2, audit.rows.size)
        val logged = audit.rows.joinToString("\n")
        for (needle in listOf(sentB64, putB64, "quarterly", "uploaded")) assertFalse(needle, logged.contains(needle))
    }
}
