package org.aevora.agent.link

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.guardian.Guardian

/**
 * The accessibility tools: `read_screen`, `screenshot`, `open_app`, `tap`, `scroll`, `back`, `home`
 * and `type_text`. The app in front is the authoritative foreground for Guardian ([foreground]).
 *
 * Every tool, at dispatch ([check]) and again right before it acts ([run]), is refused while
 * accessibility is off, while the app in front is unknown, sensitive (taxonomy heuristic or the
 * owner's picklist, through [Guardian.isSensitiveApp]) or the agent itself, and at execution when
 * the app in front is no longer the one the request was decided for. The taxonomy's
 * `screen_off_limits` ([Guardian.screenOffLimits]) is checked at the same two points: `open_app`,
 * `tap`, `scroll` and `type_text` never act on settings, install or permission screens (nor does
 * `open_app` open them), and `read_screen` and `screenshot` never read the notification shade or
 * the lock screen. The acting tools ([ACTING]) are also refused while the active window is a
 * system window ([ScreenPort.systemWindowActive]: the screen-capture consent, USB and VPN dialogs),
 * and while a window of the agent's own is listed without bounds; `tap` never lands inside a
 * window of the agent's own (its approval card) and `scroll` never runs while one is listed, so an
 * approval card beside the app in front cannot be approved by the agent.
 * `tap` and `type_text` also refuse to act when their target no longer reads as it did on the
 * approval card. The app in front comes from the window list ([Front]); refusals about it, except
 * the sensitive-app one, say what the device saw.
 *
 * Node ids are positions in `read_screen`'s list (pre-order, visible text, editable and password
 * nodes only, at most [MAX_NODES]). Password fields are never read or typed into; secret-looking
 * text (on its own or read with its neighbours, see [collect]) is replaced by "[hidden]". A screenshot is taken straight after the re-check and kept only
 * if the same, still allowed, app is in front once it is taken.
 */
class ScreenTools(
    private val guardian: Guardian,
    private val port: ScreenPort,
    private val launcher: AppLauncher,
    private val selfPackage: String,
) {
    /** A listed node: its id, the node, and its text as shown (null for a password field). */
    private class Found(val id: Int, val node: ScreenNode, val text: String?)

    /** What `tap` or `type_text` is aimed at: the card's target text, or why there is none. */
    class Aim(val target: String?, val refused: ToolOutcome?)

    /**
     * For Guardian's foregroundApp: the app in front, or "" while accessibility is off. While the
     * app in front or the other active window is sensitive, the sensitive one, so Guardian's
     * sensitive-app floor applies even when the app in front itself is unknown.
     */
    fun foreground(): String {
        if (!port.enabled()) return ""
        val front = front()
        return listOfNotNull(front.pkg, front.alsoActive).firstOrNull { sensitive(it) } ?: front.pkg
    }

    /** The app in front, from the window list as it is now ([Front.of]); sensitive apps are never named in its [Front.seen]. */
    private fun front(): Front = Front.of(port.windows()) { sensitive(it) }

    /** The listed windows of the agent's own app (its approval card), on screen beside the app in front. */
    private fun ownWindows(): List<ScreenWindow> = port.windows().orEmpty().filter { it.pkg == selfPackage }

    /**
     * The checks every screen tool passes: null when [tool] may go on. [expected] is the app that
     * was in front when the request was decided; null at dispatch.
     */
    fun check(tool: String, expected: String? = null): ToolOutcome? {
        if (!port.enabled()) return ToolOutcome.reason(ResultStatus.ERROR, ACCESSIBILITY_OFF)
        val front = front()
        if (sensitive(front)) return ToolOutcome.reason(ResultStatus.BLOCKED, SENSITIVE_FOREGROUND)
        val fg = front.pkg
        if (fg.isEmpty()) return ToolOutcome.reason(ResultStatus.ERROR, seen(FOREGROUND_UNKNOWN, front.seen))
        if (fg == selfPackage) return ToolOutcome.reason(ResultStatus.BLOCKED, seen(OWN_SCREEN, front.seen))
        listOfNotNull(fg, front.alsoActive).firstNotNullOfOrNull { guardian.screenOffLimits(tool, it) }
            ?.let { return ToolOutcome.reason(ResultStatus.BLOCKED, seen(it, front.seen)) }
        if (tool in ACTING && port.systemWindowActive()) return ToolOutcome.reason(ResultStatus.BLOCKED, SYSTEM_WINDOW)
        if (tool in ACTING && ownWindows().any { it.bounds == null }) return ToolOutcome.reason(ResultStatus.BLOCKED, OWN_WINDOW)
        if (expected != null && fg != expected) return ToolOutcome.reason(ResultStatus.DENIED, seen(FOREGROUND_CHANGED, front.seen))
        return null
    }

    /**
     * The re-check right before a tool that is not a screen tool runs (files, notifications): refused
     * while a sensitive app or the agent itself is in front, after the screen settles ([settle]).
     * Categories Guardian lets run in front of a sensitive app (`compute`) are not checked. With
     * accessibility on, an app in front that cannot be read is refused (fail-safe). With
     * accessibility off the app in front is unknown, and these tools, which do not need
     * accessibility, go on as Guardian decided.
     */
    fun checkFront(category: String): ToolOutcome? {
        if (!guardian.blocksInSensitiveApp(category) || !port.enabled()) return null
        settle()
        val front = front()
        return when {
            sensitive(front) -> ToolOutcome.reason(ResultStatus.BLOCKED, SENSITIVE_FOREGROUND)
            // Fail-safe: an app that hides its window from accessibility could be a protected one.
            front.pkg.isEmpty() -> ToolOutcome.reason(ResultStatus.ERROR, seen(FOREGROUND_UNKNOWN, front.seen))
            front.pkg == selfPackage -> ToolOutcome.reason(ResultStatus.BLOCKED, seen(OWN_SCREEN, front.seen))
            else -> null
        }
    }

    /**
     * The re-check right before the ChatGPT hand-off acts, which works in ChatGPT and not on the app
     * in front: refused only while a sensitive app is in front, after the screen settles ([settle]).
     * With accessibility off the app in front is unknown, and the hand-off goes on as Guardian
     * decided.
     */
    fun checkSensitiveFront(category: String): ToolOutcome? {
        if (!guardian.blocksInSensitiveApp(category) || !port.enabled()) return null
        settle()
        val front = front()
        return when {
            sensitive(front) -> ToolOutcome.reason(ResultStatus.BLOCKED, SENSITIVE_FOREGROUND)
            front.pkg.isEmpty() -> ToolOutcome.reason(ResultStatus.ERROR, seen(FOREGROUND_UNKNOWN, front.seen))
            else -> null
        }
    }

    /** The target of `tap` or `type_text` on the screen now; `open_app` is refused here for an off-limits package. */
    fun aim(req: ActionRequest): Aim = when (req.tool) {
        TAP -> aimTap(req.args)
        TYPE_TEXT -> aimTypeText(req.args)
        OPEN_APP -> Aim(null, offLimitsTarget(req.args))
        else -> Aim(null, null)
    }

    /** The approval card's title, where it names the app in front; null for the default title. */
    fun cardAction(tool: String, foreground: String): String? =
        if (tool == SCREENSHOT) "Take a screenshot of ${launcher.label(foreground).ifEmpty { foreground }}" else null

    /** The approval card's extra lines: the app in front, the target if any, and for a screenshot a warning. */
    fun cardDetail(tool: String, foreground: String, target: String?): String =
        listOfNotNull(
            "App in front: $foreground",
            target?.let { "Target: $it" },
            SCREENSHOT_WARNING.takeIf { tool == SCREENSHOT },
        ).joinToString("\n")

    /**
     * Runs [req] after the screen settles ([settle]), re-checking the app in front against
     * [expected], the target against [expectedTarget] and the kill switch ([halted]) right before
     * acting.
     */
    fun run(req: ActionRequest, expected: String, expectedTarget: String?, halted: () -> Boolean = { false }): ToolOutcome {
        settle()
        check(req.tool, expected)?.let { return it }
        if (req.tool == TAP || req.tool == TYPE_TEXT) {
            val aim = aim(req)
            aim.refused?.let { return it }
            if (aim.target != expectedTarget) return ToolOutcome.reason(ResultStatus.DENIED, SCREEN_CHANGED)
        }
        if (halted()) return ToolOutcome.stopped() // killed while the card or the settle wait was up
        return when (req.tool) {
            READ_SCREEN -> readScreen(expected)
            SCREENSHOT -> screenshot(expected, halted)
            OPEN_APP -> openApp(req.args)
            TAP -> tap(req.args)
            SCROLL -> scroll(req.args)
            BACK -> acted(port.back())
            HOME -> acted(port.home())
            TYPE_TEXT -> typeText(req.args)
            else -> ToolOutcome.reason(ResultStatus.BLOCKED, "not available yet")
        }
    }

    /**
     * After an approval card closes, waits (at most [SETTLE_MS], polling every [SETTLE_POLL_MS]) until
     * the window list shows a readable application window of another app in front and no window of
     * the agent's own is focused or active. Right after a card closes, HyperOS still reports the card
     * as focused, or no focused or active window at all, for a moment. It only waits: whatever the
     * screen shows when it returns, settled or not, the checks after it decide, unchanged. Not used
     * before a card is shown.
     */
    private fun settle() {
        if (!port.enabled()) return
        val until = port.uptimeMs() + SETTLE_MS
        while (!settled(port.windows()) && port.uptimeMs() < until) port.pause(SETTLE_POLL_MS)
    }

    private fun settled(windows: List<ScreenWindow>?): Boolean {
        if (windows == null || windows.any { it.pkg == selfPackage && (it.focused || it.active) }) return false
        val front = Front.of(windows)
        return front.pkg.isNotEmpty() && front.pkg != selfPackage &&
            windows.firstOrNull { it.id == front.windowId }?.kind == WindowKind.APPLICATION
    }

    private fun sensitive(pkg: String) = pkg.isNotEmpty() && guardian.isSensitiveApp(pkg, launcher.label(pkg))

    /** The app in front, or an active window that is not the focused one, is sensitive. */
    private fun sensitive(front: Front) = sensitive(front.pkg) || front.alsoActive?.let { sensitive(it) } == true

    private fun readScreen(fg: String): ToolOutcome {
        val (found, truncated) = collect(MAX_NODES)
        val nodes = found.map { f ->
            val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>("id" to JsonPrimitive(f.id))
            f.text?.let { fields["text"] = JsonPrimitive(it) }
            val b = f.node.bounds
            fields["bounds"] = JsonArray(listOf(b.left, b.top, b.right, b.bottom).map { JsonPrimitive(it) })
            fields["editable"] = JsonPrimitive(f.node.editable)
            fields["password"] = JsonPrimitive(f.node.password)
            JsonObject(fields)
        }
        return ToolOutcome(
            ResultStatus.DONE,
            JsonObject(mapOf("package" to JsonPrimitive(fg), "nodes" to JsonArray(nodes), "truncated" to JsonPrimitive(truncated))),
        )
    }

    /** Called right after [run]'s re-check, so nothing else runs between the check and the capture. */
    private fun screenshot(fg: String, halted: () -> Boolean): ToolOutcome {
        val shot = port.capture(MAX_SIDE)
        check(SCREENSHOT, fg)?.let { return it } // another, a sensitive or an off-limits app came up while it was taken: discard it
        if (halted()) return ToolOutcome.stopped() // killed while it was taken: discard it
        return when (shot) {
            is Capture.Failed -> ToolOutcome.reason(ResultStatus.ERROR, shot.reason)
            is Capture.Jpeg -> ToolOutcome(
                ResultStatus.DONE,
                JsonObject(
                    mapOf(
                        "package" to JsonPrimitive(fg), "width" to JsonPrimitive(shot.width), "height" to JsonPrimitive(shot.height),
                        "format" to JsonPrimitive("jpeg"),
                        "image_base64" to JsonPrimitive(java.util.Base64.getEncoder().encodeToString(shot.bytes)),
                    ),
                ),
            )
        }
    }

    private fun openApp(args: JsonObject): ToolOutcome {
        val pkg = string(args, "package") ?: return bad("open_app needs package")
        if (pkg == selfPackage || sensitive(pkg)) return ToolOutcome.reason(ResultStatus.BLOCKED, SENSITIVE_APP)
        offLimitsTarget(args)?.let { return it }
        return if (launcher.launch(pkg)) done() else ToolOutcome.reason(ResultStatus.ERROR, "no app to open with that package")
    }

    /** `open_app` aimed at a settings, install or permission app: refused. */
    private fun offLimitsTarget(args: JsonObject): ToolOutcome? =
        string(args, "package")?.let { guardian.screenOffLimits(OPEN_APP, it) }?.let { ToolOutcome.reason(ResultStatus.BLOCKED, it) }

    private fun tap(args: JsonObject): ToolOutcome {
        val id = int(args, "node_id")
        if (id != null) {
            val f = find(id) ?: return ToolOutcome.reason(ResultStatus.ERROR, NO_NODE)
            return tapAt(f.node.bounds.centerX, f.node.bounds.centerY)
        }
        return tapAt(int(args, "x")!!, int(args, "y")!!) // aimTap checked both
    }

    /** An injected tap is not flagged as obscured: it never lands inside a window of the agent's own. */
    private fun tapAt(x: Int, y: Int): ToolOutcome {
        if (ownWindows().any { it.bounds?.contains(x, y) != false }) return ToolOutcome.reason(ResultStatus.BLOCKED, OWN_WINDOW_AT)
        return acted(port.tap(x, y))
    }

    private fun scroll(args: JsonObject): ToolOutcome {
        val direction = string(args, "direction")?.let { ScrollDirection.fromId(it) }
            ?: return bad("scroll needs direction: up, down, left or right")
        // The swipe's points are the port's; none may cross a window of the agent's own.
        if (ownWindows().any { it.bounds?.area != 0L }) return ToolOutcome.reason(ResultStatus.BLOCKED, OWN_WINDOW)
        return acted(port.scroll(direction))
    }

    private fun typeText(args: JsonObject): ToolOutcome {
        val f = find(int(args, "node_id")!!)!! // aimTypeText checked both
        return acted(f.node.setText(string(args, "text")!!))
    }

    private fun aimTap(args: JsonObject): Aim {
        val id = int(args, "node_id")
        if (id != null) {
            val f = find(id) ?: return Aim(null, ToolOutcome.reason(ResultStatus.ERROR, NO_NODE))
            return Aim(describe(f), null)
        }
        val x = int(args, "x")
        val y = int(args, "y")
        if (x == null || y == null) return Aim(null, bad("tap needs node_id, or x and y"))
        val under = collect(MAX_NODES).first.filter { it.node.bounds.contains(x, y) }.minByOrNull { it.node.bounds.area }
        return Aim("($x, $y)" + (under?.let { " on ${describe(it)}" } ?: ""), null)
    }

    private fun aimTypeText(args: JsonObject): Aim {
        val id = int(args, "node_id") ?: return Aim(null, bad("type_text needs node_id"))
        if (string(args, "text") == null) return Aim(null, bad("type_text needs text"))
        val f = find(id) ?: return Aim(null, ToolOutcome.reason(ResultStatus.ERROR, NO_NODE))
        if (f.node.password) return Aim(null, ToolOutcome.reason(ResultStatus.BLOCKED, PASSWORD_FIELD))
        if (!f.node.editable) return Aim(null, ToolOutcome.reason(ResultStatus.ERROR, NOT_EDITABLE))
        return Aim(describe(f), null)
    }

    private fun describe(f: Found): String =
        (if (f.node.password) "password field" else "\"${f.text.orEmpty()}\"") + " ${f.node.bounds}"

    private fun find(id: Int): Found? = if (id !in 0 until MAX_NODES) null else collect(id + 1).first.getOrNull(id)

    /**
     * Up to [limit] listed nodes in pre-order, and whether more were left out. A node's text is
     * hidden when it looks secret on its own, or read together with the listed text just before or
     * just after it (a "Verification code" label and its "482913": both are hidden), or when it is
     * an editable field holding 4-8 digits only (a code typed or autofilled into it).
     */
    private fun collect(limit: Int): Pair<List<Found>, Boolean> {
        val raw = ArrayList<Pair<ScreenNode, String?>>()
        val stack = ArrayDeque<ScreenNode>()
        port.root()?.let { stack.addLast(it) }
        while (stack.isNotEmpty() && raw.size <= limit) { // one past the limit: the last node's next neighbour
            val node = stack.removeLast()
            node.children().asReversed().forEach { stack.addLast(it) }
            if (!node.visible) continue
            val text = if (node.password) null else (node.text()?.takeIf { it.isNotBlank() } ?: node.description()?.takeIf { it.isNotBlank() })
            if (!node.password && !node.editable && text == null) continue
            raw += node to text
        }
        val texts = raw.map { it.second }
        val alone = texts.map { it != null && guardian.looksSecret(it) }
        val shown = raw.take(limit).mapIndexed { i, (node, text) ->
            val before = neighbour(texts, i, -1)
            val after = neighbour(texts, i, +1)
            // A neighbour that is secret on its own is hidden by itself; it does not hide this text too.
            val hide = text != null && (
                alone[i] ||
                    (before != null && !alone[before] && guardian.looksSecretJoined(texts[before], text)) ||
                    (after != null && !alone[after] && guardian.looksSecretJoined(text, texts[after])) ||
                    (node.editable && CODE_ENTRY.matches(text.trim()))
                )
            Found(i, node, if (hide) HIDDEN else text)
        }
        return shown to (raw.size > limit)
    }

    /** The position of the nearest listed text before ([step] -1) or after (+1) position [i], or null. */
    private fun neighbour(texts: List<String?>, i: Int, step: Int): Int? {
        var j = i + step
        while (j in texts.indices) {
            if (texts[j] != null) return j
            j += step
        }
        return null
    }

    private fun acted(ok: Boolean) = if (ok) done() else ToolOutcome.reason(ResultStatus.ERROR, ACTION_FAILED)

    private fun done() = ToolOutcome(ResultStatus.DONE, JsonObject(emptyMap()))

    private fun bad(text: String) = ToolOutcome.reason(ResultStatus.ERROR, text)

    private fun string(args: JsonObject, name: String): String? =
        (args[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun int(args: JsonObject, name: String): Int? =
        (args[name] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    companion object {
        const val READ_SCREEN = "read_screen"
        const val SCREENSHOT = "screenshot"
        const val OPEN_APP = "open_app"
        const val TAP = "tap"
        const val SCROLL = "scroll"
        const val BACK = "back"
        const val HOME = "home"
        const val TYPE_TEXT = "type_text"
        val TOOLS = setOf(READ_SCREEN, SCREENSHOT, OPEN_APP, TAP, SCROLL, BACK, HOME, TYPE_TEXT)

        const val MAX_NODES = 400
        /** How long an approved action waits, at most, for the screen to settle after its card closes. */
        const val SETTLE_MS = 3_000L
        const val SETTLE_POLL_MS = 100L
        /** A screenshot's long side, in px, at most. */
        const val MAX_SIDE = 1080

        /** [width] x [height] scaled down, keeping its shape, so the long side is at most [maxSide]. */
        fun scaledSize(width: Int, height: Int, maxSide: Int = MAX_SIDE): Pair<Int, Int> {
            val long = maxOf(width, height)
            if (long <= maxSide) return width to height
            val scale = maxSide.toDouble() / long
            return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
        }
        const val HIDDEN = "[hidden]"

        /** An editable field's whole text that reads as a one-time code typed or autofilled into it. */
        private val CODE_ENTRY = Regex("\\d{4,8}")

        /** The tools that act on the screen: refused while a system window (a SystemUI dialog) is active. */
        val ACTING = setOf(OPEN_APP, TAP, SCROLL, TYPE_TEXT)

        /** The taxonomy's `screen_off_limits` reasons (shared/guardian/taxonomy.json). */
        const val OFF_LIMITS_SETTINGS = "settings, install and permission screens are off-limits"
        const val OFF_LIMITS_SYSTEM_UI = "notification shade and lock screen are off-limits"

        /** The screenshot card's last line: redaction cannot reach pixels. */
        const val SCREENSHOT_WARNING = "Nothing in a screenshot is hidden. Check the screen before you approve."

        const val SYSTEM_WINDOW = "a system window is in front"
        const val ACCESSIBILITY_OFF = "accessibility is off"
        const val FOREGROUND_UNKNOWN = "the app in front is unknown"
        const val SENSITIVE_FOREGROUND = "a banking, wallet, password or authenticator app is in front"
        const val OWN_SCREEN = "the Aevora Agent app is in front"
        const val FOREGROUND_CHANGED = "the app in front changed"
        const val SCREEN_CHANGED = "the target changed on the screen"
        const val SENSITIVE_APP = "will not open a banking, wallet, password or authenticator app"
        const val PASSWORD_FIELD = "will not type into a password field"
        const val NOT_EDITABLE = "not an editable field"
        const val NO_NODE = "no such node on the screen"
        const val ACTION_FAILED = "the action did not go through"
        const val OWN_WINDOW = "an Aevora Agent window is on the screen"
        const val OWN_WINDOW_AT = "that point is on an Aevora Agent window"

        /** A refusal about the app in front, with what the device saw ([Front.seen]); never for a sensitive app. */
        fun seen(reason: String, seen: String) = "$reason (seen: $seen)"
    }
}
