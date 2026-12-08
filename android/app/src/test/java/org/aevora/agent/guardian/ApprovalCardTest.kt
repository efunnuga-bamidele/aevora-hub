package org.aevora.agent.guardian

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalCardTest {
    private val guardian = Guardian(Fixtures.taxonomy)

    private fun card(tool: String, vararg args: Pair<String, String>): ApprovalCard {
        val category = guardian.tools.getValue(tool)
        val req = ActionRequest(
            "req-00000001", "dev-a1b2", tool, JsonObject(args.associate { it.first to JsonPrimitive(it.second) }),
            category, guardian.tier(category), 1_765_152_000L, 1_765_152_120L,
        )
        return ApprovalCard.of(req, guardian, req.expiresAt)
    }

    @Test
    fun sendCardShowsTheFullTextAndRecipient() {
        val text = "Running late, " + "really ".repeat(150) + "sorry. Last word."
        val c = card("reply_notification", "key" to "0|com.whatsapp|42|Ada", "text" to text)
        assertEquals("Send a reply to a notification", c.action)
        assertEquals("SEND", c.category)
        assertEquals(3, c.tier)
        assertEquals("0|com.whatsapp|42|Ada", c.target)
        val line = c.args.single { it.name == "text" }
        assertTrue(text.length > ApprovalCard.PREVIEW_CHARS)
        assertEquals(text, line.shown)
        assertFalse(line.truncated)
    }

    @Test
    fun typeTextCardShowsTheFullText() {
        val text = "y".repeat(1000)
        val line = card("type_text", "text" to text).args.single()
        assertEquals(text, line.shown)
        assertFalse(line.truncated)
    }

    @Test
    fun otherArgsMayBeCutWithShowAll() {
        val path = "/sdcard/" + "d/".repeat(200) + "file.txt"
        val line = card("get_file", "path" to path).args.single()
        assertTrue(line.truncated)
        assertEquals(ApprovalCard.PREVIEW_CHARS, line.shown.length)
        assertEquals(path, line.full)
    }

    @Test
    fun lockScreenViewCarriesNoArgsOrText() {
        val c = card("reply_notification", "key" to "0|com.whatsapp|42|Ada", "text" to "Meet me at the bank at 6")
            .copy(detail = "App in front: com.whatsapp")
        val view = c.locked("POCO X7")
        assertEquals("Aevora request on POCO X7 \u2014 unlock to view", view.title)
        assertEquals(c.requestId, view.requestId)
        val shown = view.toString()
        listOf("Meet me", "whatsapp", "Ada", c.action, "SEND", "text", "key").forEach {
            assertFalse(it, shown.contains(it))
        }
    }
}
