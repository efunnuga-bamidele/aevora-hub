package org.aevora.agent.link

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import org.aevora.agent.core.Fixtures
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationsToolTest {
    private val picklist = mutableSetOf("com.revolut.revolut")
    private val guardian = Guardian(Fixtures.taxonomy) { picklist }
    private val source = FakeNotifications()
    private val tool = NotificationsTool(guardian, source)

    private fun n(pkg: String, label: String, text: String, title: String = "Hello", key: String = "k-$pkg") =
        DeviceNotification(pkg, label, 1_765_152_000L, title, text, key)

    private fun listed() = (tool.run().also { assertEquals(ResultStatus.DONE, it.status) }.body.jsonObject
        .getValue("notifications") as JsonArray).map { it.jsonObject }

    @Test
    fun hidesPicklistedAndHeuristicAppsAndRedactsSecrets() {
        assertFalse(guardian.matchesHeuristic("com.revolut.revolut", "Revolut")) // hidden only by the picklist
        assertTrue(guardian.matchesHeuristic("com.chase.bank", "Chase"))
        source.items += listOf(
            n("com.revolut.revolut", "Revolut", "You paid £12"),
            n("com.chase.bank", "Chase", "Balance £100"),
            n("org.example.wallet", "Example Wallet", "Card added"), // heuristic on the id
            n("org.example.chat", "Chat", "My card is 4111 1111 1111 1111", title = "Ada"),
            n("org.example.mail", "Mail", "x".repeat(500), title = "Your code is 123456"),
        )
        val shown = listed()
        assertEquals(listOf("org.example.chat", "org.example.mail"), shown.map { it.str("package") })
        assertEquals("[hidden]", shown[0].str("text"))
        assertEquals("Ada", shown[0].str("title"))
        assertEquals("Chat", shown[0].str("app"))
        assertEquals("k-org.example.chat", shown[0].str("key"))
        assertEquals("1765152000", shown[0].str("posted_at"))
        assertEquals(300, shown[1].str("text").length)
    }

    @Test
    fun oneTimeCodesAreHiddenWhicheverWayRoundTheyAreWritten() {
        source.items += listOf(
            n("com.google.android.gm", "Gmail", "G-482913 is your Google verification code.", key = "k1"),
            n("com.whatsapp", "WhatsApp", "482913 is your WhatsApp code", key = "k2"),
            n("org.example.mail", "Mail", "Your Monzo login code is 482913", title = "PIN 4821", key = "k3"),
            n("org.example.cal", "Calendar", "Meeting at 1430", title = "£25.00", key = "k4"),
        )
        val shown = listed()
        assertEquals(listOf("[hidden]", "[hidden]", "[hidden]", "Meeting at 1430"), shown.map { it.str("text") })
        assertEquals(listOf("Hello", "Hello", "[hidden]", "£25.00"), shown.map { it.str("title") })
    }

    @Test
    fun titleAndTextAreCheckedTogether() {
        source.items += listOf(
            n("org.example.sms", "Messages", "482913", title = "Verification code", key = "k1"),
            n("org.example.a", "A", "482913", title = "Code", key = "k2"),
            n("org.example.b", "B", "Use 482913 to sign in", key = "k3"),
            n("org.example.c", "C", "O seu código é 482913", key = "k4"),
            n("org.example.d", "D", "Your code is 4 8 2 9 1 3", key = "k5"),
            n("org.example.e", "E", "Meeting at 1430", title = "Calendar", key = "k6"),
        )
        val shown = listed()
        assertEquals(listOf("[hidden]", "[hidden]", "[hidden]", "[hidden]", "[hidden]", "Meeting at 1430"), shown.map { it.str("text") })
        assertEquals(listOf("[hidden]", "[hidden]", "Hello", "Hello", "Hello", "Calendar"), shown.map { it.str("title") })
    }

    @Test
    fun picklistChangesApplyAtOnce() {
        source.items += n("co.uk.getmondo", "Monzo", "Coffee £3")
        assertEquals(1, listed().size)
        picklist += "co.uk.getmondo"
        assertEquals(0, listed().size)
        assertTrue(guardian.isSensitiveApp("co.uk.getmondo"))
    }

    @Test
    fun picklistIsStoredLocallyAndFeedsGuardian() {
        val kv = MemoryKv()
        AgentStore(kv).apply {
            assertFalse(picklistSeen)
            picklist = setOf("co.uk.getmondo", "com.revolut.revolut")
            picklistSeen = true
        }
        val store = AgentStore(kv) // as after a restart
        assertEquals(setOf("co.uk.getmondo", "com.revolut.revolut"), store.picklist)
        assertTrue(store.picklistSeen)
        assertTrue(Guardian(Fixtures.taxonomy) { store.picklist }.isSensitiveApp("co.uk.getmondo"))
    }

    @Test
    fun accessOffIsAnError() {
        source.granted = false
        val outcome = tool.run()
        assertEquals(ResultStatus.ERROR, outcome.status)
        assertEquals("notification access is off", outcome.body.jsonObject.str("reason"))
        assertEquals(0, source.reads)
    }

    @Test
    fun grantedButReaderNotStartedSaysSo() {
        source.started = false
        val outcome = tool.run()
        assertEquals(ResultStatus.ERROR, outcome.status)
        assertEquals(
            "notification reader not started; open Aevora Agent and tap Restart reader",
            outcome.body.jsonObject.str("reason"),
        )
        assertEquals(0, source.reads)
    }
}
