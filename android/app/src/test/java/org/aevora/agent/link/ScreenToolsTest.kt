package org.aevora.agent.link

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.Fixtures
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenToolsTest {
    private val picklist = mutableSetOf("com.revolut.revolut")
    private val guardian = Guardian(Fixtures.taxonomy) { picklist }
    private val title = FakeNode("Chats", bounds = Bounds(0, 0, 1080, 100))
    private val field = FakeNode("Message", bounds = Bounds(0, 1800, 900, 1900), editable = true)
    private val send = FakeNode(desc = "Send", bounds = Bounds(900, 1800, 1080, 1900))
    private val password = FakeNode("hunter2", desc = "hunter2", bounds = Bounds(0, 600, 1080, 700), password = true, editable = true)
    private val secret = FakeNode("Card 4111 1111 1111 1111", bounds = Bounds(0, 200, 1080, 300))
    private val ghost = FakeNode("Ghost", visible = false)
    private val root = FakeNode(bounds = Bounds(0, 0, 1080, 2400), kids = mutableListOf(title, secret, password, ghost, field, send))
    private val screen = FakeScreen(tree = root)
    private val launcher = FakeLauncher()
    private val tools = ScreenTools(guardian, screen, launcher, "org.aevora.agent")

    private fun req(tool: String, vararg args: Pair<String, JsonElement>): ActionRequest {
        val category = guardian.tools.getValue(tool)
        return ActionRequest(
            "req-00000001", "dev-a1b2", tool, JsonObject(args.toMap()), category, guardian.tier(category),
            1_765_152_000L, 1_765_152_120L,
        )
    }

    private fun s(v: String) = JsonPrimitive(v)
    private fun n(v: Int) = JsonPrimitive(v)

    /** One valid request per tool; node 3 is the "Message" field, node 4 the "Send" button. */
    private val everyTool = listOf(
        req("read_screen"),
        req("open_app", "package" to s("org.example.maps")),
        req("tap", "node_id" to n(4)),
        req("tap", "x" to n(10), "y" to n(10)),
        req("scroll", "direction" to s("down")),
        req("back"),
        req("home"),
        req("type_text", "node_id" to n(3), "text" to s("hello")),
    )

    /** Runs [r] as HubLink does: aimed now, with the app in front now as the expected one. */
    private fun runNow(r: ActionRequest, expected: String = screen.front) = tools.run(r, expected, tools.aim(r).target)

    private fun reason(o: ToolOutcome) = o.body.jsonObject.str("reason")

    private fun nothingActed() {
        assertEquals(emptyList<String>(), screen.acts)
        assertEquals(emptyList<String>(), launcher.launched)
        assertEquals(emptyList<String>(), field.typed + password.typed)
    }

    @Test
    fun sensitiveForegroundBlocksEveryTool() {
        for (front in listOf("com.chase.bank", "com.revolut.revolut")) { // heuristic, then the picklist
            screen.front = front
            for (r in everyTool) {
                val outcome = tools.run(r, front, null)
                assertEquals(r.tool, ResultStatus.BLOCKED, outcome.status)
                assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(outcome))
                assertEquals(ResultStatus.BLOCKED, tools.check(r.tool)!!.status)
            }
        }
        nothingActed()
        assertEquals(0, title.textReads)
    }

    @Test
    fun sensitiveByDisplayNameIsBlockedToo() {
        screen.front = "org.example.x"
        val named = ScreenTools(guardian, screen, FakeLauncher(mapOf("org.example.x" to "My Bank")), "org.aevora.agent")
        assertTrue(guardian.matchesHeuristic("org.example.x", "My Bank"))
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(named.run(req("back"), "org.example.x", null)))
        nothingActed()
    }

    @Test
    fun foregroundChangedSinceTheDecisionIsNotExecuted() {
        for (r in everyTool) {
            val aimed = tools.aim(r).target
            screen.front = "org.example.mail"
            val outcome = tools.run(r, "org.example.chat", aimed)
            assertEquals(r.tool, ResultStatus.DENIED, outcome.status)
            assertEquals(ScreenTools.seen(ScreenTools.FOREGROUND_CHANGED, "org.example.mail"), reason(outcome))
            screen.front = "org.example.chat"
        }
        nothingActed()
    }

    @Test
    fun ownAppInFrontIsBlockedAndNeverOpened() {
        screen.front = "org.aevora.agent"
        assertEquals(ScreenTools.seen(ScreenTools.OWN_SCREEN, "org.aevora.agent"), reason(runNow(req("tap", "x" to n(10), "y" to n(10)))))
        screen.front = "org.example.chat"
        assertEquals(ResultStatus.BLOCKED, runNow(req("open_app", "package" to s("org.aevora.agent"))).status)
        nothingActed()
    }

    private fun window(
        id: Int, pkg: String, active: Boolean, focused: Boolean, cls: String = "", kind: WindowKind = WindowKind.APPLICATION,
        bounds: Bounds? = null,
    ) = ScreenWindow(id, kind, active, focused, pkg, cls, bounds)

    private val card = "org.aevora.agent.ui.ApprovalActivity"

    @Test
    fun anAgentWindowThatIsActiveButNotFocusedDoesNotBlockTheAppInFront() {
        // The live bug: after a card was answered, the agent's window stayed the active one while Chrome had focus.
        screen.windowList = listOf(
            window(7, "org.aevora.agent", active = true, focused = false, cls = card, bounds = Bounds(0, 0, 1080, 2400)),
            window(6, "com.android.chrome", active = false, focused = true),
        )
        assertEquals("com.android.chrome", tools.foreground())
        assertNull(tools.check("open_app"))
        assertNull(tools.checkFront(guardian.tools.getValue("list_notifications")))
        assertEquals(ResultStatus.DONE, tools.run(req("open_app", "package" to s("org.example.maps")), "com.android.chrome", null).status)
        assertEquals(listOf("org.example.maps"), launcher.launched)
    }

    @Test
    fun theHomeScreenIsTheLauncherNotAnOverlayOrTheAgent() {
        screen.windowList = listOf(
            window(2, "com.example.screenlock", active = true, focused = true, kind = WindowKind.ACCESSIBILITY_OVERLAY),
            window(1, "com.android.systemui", active = false, focused = false, kind = WindowKind.SYSTEM),
            window(5, "com.miui.home", active = false, focused = true),
        )
        assertEquals("com.miui.home", tools.foreground())
        assertNull(tools.check("open_app"))
    }

    @Test
    fun refusalsAboutTheAppInFrontSayWhatTheDeviceSaw() {
        screen.windowList = listOf(window(7, "org.aevora.agent", active = true, focused = true, cls = card))
        assertEquals("the Aevora Agent app is in front (seen: org.aevora.agent/ApprovalActivity)", reason(tools.check("open_app")!!))
        assertEquals(
            "the Aevora Agent app is in front (seen: org.aevora.agent/ApprovalActivity)",
            reason(tools.checkFront(guardian.tools.getValue("list_notifications"))!!),
        )
        screen.windowList = listOf(window(1, "com.android.chrome", active = false, focused = false))
        assertEquals("the app in front is unknown (seen: no focused or active window (1 listed))", reason(tools.check("open_app")!!))
        screen.unreadable = true
        assertEquals(ResultStatus.ERROR, tools.check("read_screen")!!.status)
        assertEquals("the app in front is unknown (seen: window list unreadable)", reason(tools.check("read_screen")!!))
        screen.unreadable = false
        screen.windowList = listOf(window(1, "com." + "x".repeat(250), active = true, focused = true))
        val changed = reason(tools.check("tap", "org.example.chat")!!)
        assertTrue(changed, changed.startsWith(ScreenTools.FOREGROUND_CHANGED) && changed.length <= 200) // the protocol's reason limit
        nothingActed()
    }

    @Test
    fun nonScreenToolsRefuseWhileTheAppInFrontCannotBeRead() {
        // A focused window whose root is hidden from accessibility (it could be a protected app).
        screen.windowList = listOf(window(6, "", active = true, focused = true))
        val front = tools.checkFront(guardian.tools.getValue("list_notifications"))!!
        assertEquals(ResultStatus.ERROR, front.status)
        assertTrue(reason(front), reason(front).startsWith(ScreenTools.FOREGROUND_UNKNOWN))
        val handoff = tools.checkSensitiveFront(guardian.tools.getValue("list_notifications"))!!
        assertTrue(reason(handoff), reason(handoff).startsWith(ScreenTools.FOREGROUND_UNKNOWN))
        nothingActed()
    }

    @Test
    fun anActiveSensitiveOrOffLimitsAppThatIsNotFocusedStillRefuses() {
        screen.windowList = listOf(
            window(7, "com.chase.bank", active = true, focused = false),
            window(6, "com.android.chrome", active = false, focused = true),
        )
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(tools.check("read_screen")!!)) // never says which app
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(tools.checkFront(guardian.tools.getValue("list_notifications"))!!))
        screen.windowList = listOf(
            window(7, "com.android.settings", active = true, focused = false),
            window(6, "com.android.chrome", active = false, focused = true),
        )
        assertEquals(
            ScreenTools.seen(ScreenTools.OFF_LIMITS_SETTINGS, "com.android.chrome; active: com.android.settings"),
            reason(tools.check("tap")!!),
        )
        nothingActed()
    }

    @Test
    fun anActiveBankBesideAFocusedWindowThatCannotBeReadRefusesWithoutNamingIt() {
        screen.windowList = listOf(
            window(6, "", active = false, focused = true),
            window(7, "com.chase.bank", active = true, focused = false),
        )
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(tools.checkFront(guardian.tools.getValue("list_notifications"))!!))
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(tools.check("read_screen")!!))
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(tools.check("open_app")!!))
        assertEquals("com.chase.bank", tools.foreground()) // Guardian's sensitive-app floor applies
        nothingActed()
    }

    @Test
    fun anActiveWindowThatCannotBeReadMakesTheAppInFrontUnknown() {
        screen.windowList = listOf(
            window(7, "", active = true, focused = false),
            window(6, "com.android.chrome", active = false, focused = true),
        )
        assertEquals("", tools.foreground())
        assertEquals("the app in front is unknown (seen: com.android.chrome; active: unreadable)", reason(tools.check("open_app")!!))
        assertEquals(ResultStatus.ERROR, tools.check("read_screen")!!.status)
        nothingActed()
    }

    @Test
    fun tapNeverLandsOnAnAgentWindowBesideTheAppInFront() {
        // Split screen: the approval card in the lower half, Chrome focused in the upper half.
        screen.windowList = listOf(
            window(7, "org.aevora.agent", active = false, focused = false, cls = card, bounds = Bounds(0, 1200, 1080, 2400)),
            window(6, "com.android.chrome", active = true, focused = true, bounds = Bounds(0, 0, 1080, 1200)),
        )
        val chrome = "com.android.chrome"
        for (r in listOf(req("tap", "x" to n(540), "y" to n(1800)), req("tap", "node_id" to n(4)))) { // node 4 is at 990,1850
            val out = runNow(r, chrome)
            assertEquals(ResultStatus.BLOCKED, out.status)
            assertEquals(ScreenTools.OWN_WINDOW_AT, reason(out))
        }
        assertEquals(ScreenTools.OWN_WINDOW, reason(runNow(req("scroll", "direction" to s("down")), chrome)))
        assertEquals(emptyList<String>(), screen.acts)
        assertEquals(ResultStatus.DONE, runNow(req("tap", "x" to n(10), "y" to n(10)), chrome).status)
        assertEquals(listOf("tap 10,10"), screen.acts)
    }

    @Test
    fun anAgentWindowWithoutBoundsRefusesEveryActingTool() {
        screen.windowList = listOf(
            window(7, "org.aevora.agent", active = false, focused = false, cls = card),
            window(6, "com.android.chrome", active = true, focused = true),
        )
        for (tool in ScreenTools.ACTING) assertEquals(ScreenTools.OWN_WINDOW, reason(tools.check(tool)!!))
        assertNull(tools.check("read_screen"))
        for (r in everyTool.filter { it.tool in ScreenTools.ACTING }) {
            assertEquals(ResultStatus.BLOCKED, runNow(r, "com.android.chrome").status)
        }
        assertEquals(emptyList<String>(), screen.acts)
        assertEquals(emptyList<String>(), launcher.launched)
    }

    @Test
    fun accessibilityOffIsAnError() {
        screen.on = false
        assertEquals("", tools.foreground())
        for (r in everyTool) {
            val outcome = tools.run(r, "org.example.chat", null)
            assertEquals(ResultStatus.ERROR, outcome.status)
            assertEquals("accessibility is off", reason(outcome))
        }
        nothingActed()
    }

    @Test
    fun readScreenListsTextHidesSecretsAndNeverReadsPasswords() {
        val out = runNow(req("read_screen"))
        assertEquals(ResultStatus.DONE, out.status)
        val body = out.body.jsonObject
        assertEquals("org.example.chat", body.str("package"))
        assertEquals("false", body.str("truncated"))
        val nodes = (body.getValue("nodes") as JsonArray).map { it.jsonObject }
        assertEquals(listOf("0", "1", "2", "3", "4"), nodes.map { it.str("id") })
        assertEquals(listOf("Chats", "[hidden]", null, "Message", "Send"), nodes.map { (it["text"] as JsonPrimitive?)?.content })
        assertEquals("true", nodes[2].str("password"))
        assertNull(nodes[2]["text"])
        assertEquals(0, password.textReads)
        assertEquals(0, ghost.textReads)
        assertEquals("[0,0,1080,100]", (nodes[0].getValue("bounds") as JsonArray).joinToString(",", "[", "]"))
        assertEquals("true", nodes[3].str("editable"))
        assertFalse(out.body.toString().contains("4111"))
        assertFalse(out.body.toString().contains("hunter2"))
    }

    @Test
    fun readScreenIsCappedAt400Nodes() {
        root.kids.clear()
        repeat(1000) { root.kids += FakeNode("row $it") }
        val body = runNow(req("read_screen")).body.jsonObject
        assertEquals(400, (body.getValue("nodes") as JsonArray).size)
        assertEquals("true", body.str("truncated"))
        assertEquals(ScreenTools.NO_NODE, reason(tools.aim(req("tap", "node_id" to n(400))).refused!!))
        assertEquals(401, root.kids.count { it.textReads > 0 }) // stops once the cap is passed
    }

    @Test
    fun typeTextNeverTypesIntoPasswordFields() {
        val outcome = runNow(req("type_text", "node_id" to n(2), "text" to s("hello")))
        assertEquals(ResultStatus.BLOCKED, outcome.status)
        assertEquals(ScreenTools.PASSWORD_FIELD, reason(outcome))
        assertEquals(emptyList<String>(), password.typed)
        assertEquals(0, password.textReads)
    }

    @Test
    fun typeTextIntoNonEditableIsAnError() {
        val outcome = runNow(req("type_text", "node_id" to n(0), "text" to s("hello")))
        assertEquals(ResultStatus.ERROR, outcome.status)
        assertEquals(ScreenTools.NOT_EDITABLE, reason(outcome))
        nothingActed()
    }

    @Test
    fun typeTextSetsTheEditableField() {
        val r = req("type_text", "node_id" to n(3), "text" to s("See you at 6"))
        assertEquals("\"Message\" [0,1800,900,1900]", tools.aim(r).target)
        assertEquals(ResultStatus.DONE, runNow(r).status)
        assertEquals(listOf("See you at 6"), field.typed)
    }

    @Test
    fun tapHitsTheNodeCentreOrThePoint() {
        val byNode = req("tap", "node_id" to n(4))
        assertEquals("\"Send\" [900,1800,1080,1900]", tools.aim(byNode).target)
        assertEquals(ResultStatus.DONE, runNow(byNode).status)
        val byPoint = req("tap", "x" to n(950), "y" to n(1850))
        assertEquals("(950, 1850) on \"Send\" [900,1800,1080,1900]", tools.aim(byPoint).target)
        assertEquals(ResultStatus.DONE, runNow(byPoint).status)
        assertEquals(listOf("tap 990,1850", "tap 950,1850"), screen.acts)
        assertEquals(ScreenTools.NO_NODE, reason(tools.aim(req("tap", "node_id" to n(99))).refused!!))
        assertEquals(ResultStatus.ERROR, tools.aim(req("tap", "x" to n(1))).refused!!.status)
    }

    @Test
    fun targetChangedSinceTheCardIsNotExecuted() {
        val r = req("tap", "node_id" to n(4))
        val shown = tools.aim(r).target
        root.kids.add(0, FakeNode("New message banner")) // node 4 is now the "Message" field
        val outcome = tools.run(r, "org.example.chat", shown)
        assertEquals(ResultStatus.DENIED, outcome.status)
        assertEquals(ScreenTools.SCREEN_CHANGED, reason(outcome))
        nothingActed()
    }

    @Test
    fun openAppLaunchesButRefusesSensitivePackages() {
        assertEquals(ResultStatus.DONE, runNow(req("open_app", "package" to s("org.example.maps"))).status)
        assertEquals(ResultStatus.BLOCKED, runNow(req("open_app", "package" to s("com.chase.bank"))).status)
        assertEquals(ResultStatus.BLOCKED, runNow(req("open_app", "package" to s("com.revolut.revolut"))).status)
        assertEquals(listOf("org.example.maps"), launcher.launched)
    }

    /** Settings, the package installers, Play Store, permission controllers, Play services, MIUI security. */
    private val settingsFamily = listOf(
        "com.android.settings", "com.samsung.android.settings", "com.google.android.packageinstaller",
        "com.android.packageinstaller", "com.miui.packageinstaller", "com.android.vending",
        "com.google.android.permissioncontroller", "com.android.permissioncontroller",
        "com.google.android.gms", "com.miui.securitycenter",
    )

    @Test
    fun actingToolsRefuseSettingsInstallAndPermissionScreens() {
        for (front in settingsFamily) {
            screen.front = front
            for (r in everyTool.filter { it.tool in setOf("tap", "scroll", "type_text") }) {
                assertEquals("$front ${r.tool}", ScreenTools.seen(ScreenTools.OFF_LIMITS_SETTINGS, front), reason(tools.check(r.tool)!!)) // decision time
                val outcome = runNow(r) // execution re-check
                assertEquals(ResultStatus.BLOCKED, outcome.status)
                assertEquals(ScreenTools.seen(ScreenTools.OFF_LIMITS_SETTINGS, front), reason(outcome))
            }
            assertNull(tools.check("read_screen")) // reading Settings is fine
            assertNull(tools.check("back"))
        }
        nothingActed()
    }

    @Test
    fun openAppRefusesSettingsInstallAndPermissionApps() {
        for (pkg in settingsFamily) {
            val r = req("open_app", "package" to s(pkg))
            assertEquals(pkg, ScreenTools.OFF_LIMITS_SETTINGS, reason(tools.aim(r).refused!!)) // decision time
            assertEquals(ScreenTools.OFF_LIMITS_SETTINGS, reason(tools.run(r, screen.front, null))) // execution
        }
        nothingActed()
    }

    @Test
    fun theSettingsAppCanStillBeChangedAwayFromWhileOrdinaryAppsAct() {
        screen.front = "com.android.settings"
        runNow(req("back"))
        runNow(req("home"))
        assertEquals(listOf("back", "home"), screen.acts)
        screen.front = "com.google.android.gms.maps" // only Play services itself is off-limits
        assertNull(tools.check("tap"))
    }

    @Test
    fun notificationShadeAndLockScreenAreNotRead() {
        for (front in listOf("com.android.systemui", "com.android.keyguard")) {
            screen.front = front
            for (tool in listOf("read_screen", "screenshot")) {
                assertEquals(ScreenTools.seen(ScreenTools.OFF_LIMITS_SYSTEM_UI, front), reason(tools.check(tool)!!))
            }
            val outcome = runNow(req("read_screen"))
            assertEquals(ResultStatus.BLOCKED, outcome.status)
            assertEquals(ScreenTools.seen(ScreenTools.OFF_LIMITS_SYSTEM_UI, front), reason(outcome))
        }
        assertEquals(0, title.textReads)
        assertEquals(0, screen.captures)
    }

    @Test
    fun scrollBackHomeAndSettleBeforeActing() {
        screen.cardClosing {}
        assertEquals(ResultStatus.DONE, runNow(req("scroll", "direction" to s("up"))).status)
        screen.cardClosing {}
        assertEquals(ResultStatus.ERROR, runNow(req("scroll", "direction" to s("sideways"))).status)
        screen.cardClosing {}
        runNow(req("back"))
        screen.cardClosing {}
        runNow(req("home"))
        assertEquals(listOf("scroll up", "back", "home"), screen.acts)
        assertEquals(4, screen.pauses)
    }

    // --- Settling after a card closes (seen on HyperOS, v0.1.3) ---------------------------------

    private val home = "com.mi.android.globallauncher"
    private val cardUp = listOf(window(9, "org.aevora.agent", active = true, focused = true, cls = card))
    private val noneInFront = listOf(window(1, home, active = false, focused = false), window(9, "org.aevora.agent", active = false, focused = false, cls = card))
    private val homeUp = listOf(window(1, home, active = true, focused = true))
    private val bankUp = listOf(window(3, "com.chase.bank", active = true, focused = true))
    private val notes = guardian.tools.getValue("list_notifications")
    private val openCalculator = req("open_app", "package" to s("com.miui.calculator"))

    @Test
    fun anApprovedActionWaitsForTheClosingCardAndRunsOnTheLauncher() {
        screen.steps(cardUp, noneInFront, homeUp)
        assertEquals(ResultStatus.DONE, tools.run(openCalculator, home, null).status)
        assertEquals(listOf("com.miui.calculator"), launcher.launched)
        assertEquals(2 * ScreenTools.SETTLE_POLL_MS, screen.now)

        screen.steps(cardUp, noneInFront, homeUp)
        assertNull(tools.checkFront(notes))
        screen.steps(cardUp, noneInFront, homeUp)
        assertNull(tools.checkSensitiveFront(notes))
    }

    @Test
    fun aScreenThatNeverSettlesIsRefusedAfterABoundedWait() {
        for ((stuck, expected) in listOf(
            cardUp to ScreenTools.seen(ScreenTools.OWN_SCREEN, "org.aevora.agent/ApprovalActivity"),
            noneInFront to ScreenTools.seen(ScreenTools.FOREGROUND_UNKNOWN, "no focused or active window (2 listed)"),
            null to ScreenTools.seen(ScreenTools.FOREGROUND_UNKNOWN, "window list unreadable"),
        )) {
            for (check in listOf<() -> ToolOutcome?>({ tools.run(openCalculator, home, null) }, { tools.checkFront(notes) })) {
                screen.now = 0
                if (stuck == null) screen.unreadable = true else screen.steps(stuck)
                assertEquals(expected, reason(check()!!))
                assertTrue("waited ${screen.now} ms", screen.now in ScreenTools.SETTLE_MS..ScreenTools.SETTLE_MS + ScreenTools.SETTLE_POLL_MS)
                screen.unreadable = false
            }
        }
        nothingActed()
    }

    @Test
    fun aSensitiveAppThatComesUpAsTheCardClosesStillBlocks() {
        screen.steps(cardUp, bankUp)
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(tools.run(openCalculator, home, null)))
        screen.steps(cardUp, bankUp)
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(tools.checkFront(notes)!!))
        screen.steps(cardUp, bankUp)
        assertEquals(ScreenTools.SENSITIVE_FOREGROUND, reason(tools.checkSensitiveFront(notes)!!))
        nothingActed()
    }

    @Test
    fun theCheckBeforeACardDoesNotWait() {
        screen.steps(cardUp, homeUp)
        assertEquals(ScreenTools.seen(ScreenTools.OWN_SCREEN, "org.aevora.agent/ApprovalActivity"), reason(tools.check("open_app")!!))
        assertEquals("org.aevora.agent", tools.foreground())
        assertEquals(0, screen.pauses)
    }

    @Test
    fun systemUiAndSystemDialogPackagesRefuseActingTools() {
        // the screen-capture consent and USB prompts (SystemUI), VPN and certificate dialogs, MIUI permissions, Settings search
        for (front in listOf(
            "com.android.systemui", "com.android.vpndialogs", "com.android.certinstaller", "com.lbe.security.miui",
            "com.xiaomi.market", "com.android.settings.intelligence",
        )) {
            screen.front = front
            for (r in everyTool.filter { it.tool in setOf("tap", "scroll", "type_text") }) {
                assertEquals("$front ${r.tool}", ScreenTools.seen(ScreenTools.OFF_LIMITS_SETTINGS, front), reason(tools.check(r.tool)!!))
                assertEquals(ScreenTools.seen(ScreenTools.OFF_LIMITS_SETTINGS, front), reason(runNow(r)))
            }
            val open = req("open_app", "package" to s(front))
            assertEquals(ScreenTools.OFF_LIMITS_SETTINGS, reason(tools.aim(open).refused!!))
        }
        nothingActed()
    }

    @Test
    fun aSystemWindowInFrontRefusesEveryActingTool() {
        screen.systemWindow = true // e.g. "Start recording or casting?" over an ordinary app
        for (r in everyTool.filter { it.tool in ScreenTools.ACTING }) {
            assertEquals(r.tool, ScreenTools.SYSTEM_WINDOW, reason(tools.check(r.tool)!!)) // decision time
            val outcome = runNow(r) // execution re-check
            assertEquals(r.tool, ResultStatus.BLOCKED, outcome.status)
            assertEquals(ScreenTools.SYSTEM_WINDOW, reason(outcome))
        }
        assertEquals(setOf("open_app", "tap", "scroll", "type_text"), ScreenTools.ACTING)
        nothingActed()
        assertNull(tools.check("read_screen")) // reads and the global keys are not acting on the dialog
        assertNull(tools.check("back"))
        screen.systemWindow = false
        assertNull(tools.check("tap"))
    }

    @Test
    fun aSystemWindowThatComesUpAfterApprovalStopsTheAction() {
        val r = req("tap", "node_id" to n(4))
        val target = tools.aim(r).target
        screen.cardClosing { screen.systemWindow = true } // the consent dialog came up as the card closed
        val outcome = tools.run(r, screen.front, target)
        assertEquals(ScreenTools.SYSTEM_WINDOW, reason(outcome))
        nothingActed()
    }

    private fun readTexts(vararg nodes: FakeNode): List<String?> {
        screen.tree = FakeNode(bounds = Bounds(0, 0, 1080, 2400), kids = nodes.toMutableList())
        val body = runNow(req("read_screen")).body.jsonObject
        return (body.getValue("nodes") as JsonArray).map { (it.jsonObject["text"] as JsonPrimitive?)?.content }
    }

    @Test
    fun aCodeSplitFromItsLabelIsHidden() {
        assertEquals(listOf("[hidden]", "[hidden]", "Chats"), readTexts(FakeNode("Verification code"), FakeNode("482913"), FakeNode("Chats")))
        assertEquals(listOf("Inbox", "[hidden]", "[hidden]"), readTexts(FakeNode("Inbox"), FakeNode("482913"), FakeNode("is your WhatsApp code")))
        assertEquals(listOf("[hidden]", "[hidden]"), readTexts(FakeNode("O seu código"), FakeNode(desc = "482913")))
        // a neighbour secret on its own is hidden by itself and does not hide its label
        assertEquals(listOf("Card", "[hidden]"), readTexts(FakeNode("Card"), FakeNode("4111 1111 1111 1111")))
        assertEquals(listOf("Calendar", "Meeting at 1430", "£25.00"), readTexts(FakeNode("Calendar"), FakeNode("Meeting at 1430"), FakeNode("£25.00")))
    }

    @Test
    fun aCodeInAnEditableFieldIsHidden() {
        val texts = readTexts(
            FakeNode("Enter the code we sent", desc = null), FakeNode("Chats"),
            FakeNode("482913", editable = true), FakeNode(" 4821 ", editable = true),
            FakeNode("123456789", editable = true), FakeNode("1430"), FakeNode("Hi 4821", editable = true),
        )
        assertEquals(listOf("Enter the code we sent", "Chats", "[hidden]", "[hidden]", "123456789", "1430", "Hi 4821"), texts)
    }

    @Test
    fun theLastListedNodeIsCheckedWithTheOneAfterTheCap() {
        val filler = (0 until ScreenTools.MAX_NODES - 1).map { FakeNode("Item $it") }
        screen.tree = FakeNode(kids = (filler + FakeNode("482913") + FakeNode("is your code")).toMutableList())
        val nodes = (runNow(req("read_screen")).body.jsonObject.getValue("nodes") as JsonArray).map { it.jsonObject }
        assertEquals(ScreenTools.MAX_NODES, nodes.size)
        assertEquals("[hidden]", nodes.last().str("text"))
    }
}
