package org.aevora.agent.link

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.FullControlGrant
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.core.SignedKind
import org.aevora.agent.core.Signer
import org.aevora.agent.core.Signing
import org.aevora.agent.guardian.FullControlCard

/** The ChatGPT app on this device, as the hand-off uses it (Android intents and the accessibility service). */
interface ChatGptApp {
    fun installed(): Boolean

    /** ACTION_SEND text/plain aimed at the ChatGPT app; false when it could not be started. */
    fun share(text: String): Boolean

    /** Starts the ChatGPT app; false when it could not be started. */
    fun launch(): Boolean

    /**
     * Whether ChatGPT's focused message box shows [text] within a short wait: true or false, or null
     * when it cannot be read (accessibility off). Reads that one input field only, never a reply.
     */
    fun boxShows(text: String): Boolean?

    /** ACTION_SET_TEXT on ChatGPT's focused editable field once ChatGPT is in front. Never presses Send. */
    fun fillBox(text: String): Boolean
}

/** The hand-off's notifications. */
interface HandoffNotices {
    /** The ongoing "ChatGPT hand-off waiting" notification with its Bring back action. */
    fun waiting(handoffId: String)

    fun dismiss(handoffId: String)

    /** A Full control grant started or ended: the persistent notification shows it with a countdown. */
    fun grantChanged()
}

/** The Full control grant this device issued and has not ended. */
data class ActiveGrant(val requestId: String, val scope: String, val expiresAt: Long, val dailyLimit: Int)

/** What the Bring back screen shows: the first [PREVIEW_LINES] lines of the clipboard text. */
data class BringBackView(val preview: List<String>, val moreLines: Int, val chars: Int, val cut: Boolean)

/**
 * The device side of Send to ChatGPT (DESIGN section 12, shared/protocol/README.md).
 *
 * `chatgpt_open` (Ask me): after its card is approved, shares the prompt to the ChatGPT app; if the
 * message box does not show it, opens ChatGPT and sets the box through the accessibility service.
 * It never presses Send. The hand-off then waits (at most [WAIT_S], as on the Hub) for Bring back:
 * the owner copies ChatGPT's reply, taps Bring back, and the reply goes to the Hub as a signed
 * HandoffReply only when they tap Send to Claude, once per hand-off.
 *
 * `fullcontrol_grant`: after the special card is approved, answers with a FullControlGrant signed
 * by the device key, for the requested scope (at most [FullControlCard.MAX_GRANT_S]) and the
 * device's own daily limit. The kill switch ends it here at once ([endGrant]); if the link is
 * connected, the link then sends a signed Heartbeat with kill=true before closing, and the Hub ends
 * its copy on receiving it. Otherwise the Hub ends it when the link drops or goes quiet.
 */
class ChatGptHandoff(
    private val store: AgentStore,
    private val clock: Clock,
    private val app: ChatGptApp,
    private val notices: HandoffNotices,
) {
    private val waiting = HashMap<String, Long>() // handoff_id -> when its prompt was placed
    private var active: ActiveGrant? = null

    /** Refusals before any card: malformed args. */
    fun check(req: ActionRequest): ToolOutcome? = when (req.tool) {
        OPEN -> if (str(req.args, "handoff_id")?.let(ID::matches) == true && str(req.args, "prompt") != null) {
            null
        } else {
            ToolOutcome.reason(ResultStatus.BLOCKED, BAD_ARGS)
        }
        GRANT -> if (str(req.args, "scope")?.let(FullControlCard::seconds) != null) null else ToolOutcome.reason(ResultStatus.BLOCKED, BAD_ARGS)
        else -> ToolOutcome.reason(ResultStatus.BLOCKED, "not available yet")
    }

    /** The ordinary card's extra line for `chatgpt_open`. */
    fun cardDetail(req: ActionRequest): String? = if (req.tool == OPEN) OPEN_DETAIL else null

    /** Runs an approved hand-off tool; [halted] is the kill switch, checked right before acting. */
    fun run(req: ActionRequest, deviceId: String, signer: Signer, halted: () -> Boolean): ToolOutcome {
        check(req)?.let { return it }
        if (halted()) return ToolOutcome.stopped()
        return if (req.tool == OPEN) open(str(req.args, "handoff_id")!!, str(req.args, "prompt")!!, halted) else grant(req, deviceId, signer)
    }

    private fun open(handoffId: String, prompt: String, halted: () -> Boolean): ToolOutcome {
        if (!app.installed()) return ToolOutcome.reason(ResultStatus.ERROR, NOT_INSTALLED)
        val shared = app.share(prompt)
        val shown = if (shared) app.boxShows(prompt) else false
        if (shown == false) { // ChatGPT did not take the shared text: set the box through accessibility
            if (halted()) return ToolOutcome.stopped()
            if (!shared && !app.launch()) return ToolOutcome.reason(ResultStatus.ERROR, NOT_OPENED)
            if (!app.fillBox(prompt)) return ToolOutcome.reason(ResultStatus.ERROR, NOT_PLACED)
        }
        synchronized(this) {
            prune()
            waiting[handoffId] = clock.now()
        }
        notices.waiting(handoffId)
        return ToolOutcome(ResultStatus.DONE, JsonObject(emptyMap()))
    }

    private fun grant(req: ActionRequest, deviceId: String, signer: Signer): ToolOutcome {
        val scope = str(req.args, "scope")!!
        val now = clock.now()
        val limit = store.fullControlDailyLimit
        val grant = FullControlGrant(req.id, deviceId, scope, now, now + FullControlCard.seconds(scope)!!, limit)
        val signed = Signing.sign(grant.toJson(), SignedKind.FullControlGrant, signer)
        synchronized(this) { active = ActiveGrant(req.id, scope, grant.expiresAt, limit) }
        notices.grantChanged()
        return ToolOutcome(ResultStatus.DONE, signed)
    }

    /** The grant in force now, or null (none, ended, or past its expiry). */
    @Synchronized
    fun activeGrant(): ActiveGrant? = active?.takeIf { clock.now() < it.expiresAt }

    /** The kill switch or Stop: the grant ends on this device at once. */
    fun endGrant() {
        val had = synchronized(this) { active.also { active = null } != null }
        if (had) notices.grantChanged()
    }

    @Synchronized
    fun isWaiting(handoffId: String): Boolean {
        prune()
        return handoffId in waiting
    }

    /** A Bring back screen for [handoffId]; [send] signs and sends a HandoffReply (HubLink.sendHandoffReply). */
    fun bringBack(handoffId: String, send: (String, String) -> Boolean) = BringBack(handoffId, send)

    private fun prune() {
        val cutoff = clock.now() - WAIT_S
        waiting.entries.removeAll { it.value < cutoff }
    }

    /**
     * One Bring back screen. The clipboard is read by the screen once, on focus ([load]); nothing
     * is sent until the owner taps Send to Claude ([send]), and a hand-off is sent at most once.
     */
    inner class BringBack internal constructor(val handoffId: String, private val sender: (String, String) -> Boolean) {
        private var text: String? = null
        private var loaded = false
        private var done = false

        var view: BringBackView? = null
            private set

        /** True until the clipboard was read once, while the hand-off waits; the screen reads it only then. */
        val wantsClipboard: Boolean get() = synchronized(this) { !loaded && !done } && isWaiting(handoffId)

        /** The clipboard text, read once on focus; later calls are ignored. */
        @Synchronized
        fun load(clipboard: String?) {
            if (loaded) return
            loaded = true
            text = clipboard?.takeIf { it.isNotBlank() }
            view = text?.let { preview(it) }
        }

        /** Send to Claude. */
        fun send(): SendOutcome {
            val reply: String
            synchronized(this) {
                if (done) return SendOutcome.ALREADY_SENT
                reply = replyText(text ?: return SendOutcome.NOTHING_TO_SEND)
            }
            synchronized(this@ChatGptHandoff) {
                prune()
                // Claimed before sending, so two screens cannot both send this hand-off.
                waiting.remove(handoffId) ?: return SendOutcome.NOT_WAITING
            }.let { placedAt ->
                if (!sender(handoffId, reply)) {
                    synchronized(this@ChatGptHandoff) { waiting[handoffId] = placedAt }
                    return SendOutcome.NOT_CONNECTED
                }
            }
            synchronized(this) { done = true }
            notices.dismiss(handoffId)
            return SendOutcome.SENT
        }

        /** Cancel: the text is dropped and the hand-off keeps waiting. */
        @Synchronized
        fun cancel() {
            done = true
            text = null
            view = null
        }
    }

    enum class SendOutcome { SENT, ALREADY_SENT, NOTHING_TO_SEND, NOT_WAITING, NOT_CONNECTED }

    companion object {
        const val OPEN = "chatgpt_open"
        const val GRANT = FullControlCard.TOOL
        val TOOLS = setOf(OPEN, GRANT)

        const val CHATGPT_PACKAGE = "com.openai.chatgpt"
        /** How long a placed prompt waits for Bring back (the Hub's WAIT_KEEP_SECONDS). */
        const val WAIT_S = 3600L
        const val MAX_REPLY_CHARS = 100_000
        const val PREVIEW_LINES = 10

        const val NOT_INSTALLED = "ChatGPT app is not installed"
        const val NOT_OPENED = "could not open the ChatGPT app"
        const val NOT_PLACED = "could not put the prompt in ChatGPT's message box"
        const val BAD_ARGS = "bad arguments"
        const val OPEN_DETAIL = "Opens the ChatGPT app with this prompt in the message box. Aevora never presses Send."

        private val ID = Regex("^[A-Za-z0-9_-]{8,64}$")

        private fun str(args: JsonObject, name: String): String? =
            (args[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

        /**
         * The text as sent: lone surrogates (which the canonical form refuses) replaced by U+FFFD,
         * and cut to [MAX_REPLY_CHARS] with a note saying so.
         */
        fun replyText(raw: String): String {
            val clean = buildString(raw.length) {
                var i = 0
                while (i < raw.length) {
                    val c = raw[i]
                    if (c.isHighSurrogate() && i + 1 < raw.length && raw[i + 1].isLowSurrogate()) {
                        append(c).append(raw[i + 1])
                        i += 2
                        continue
                    }
                    append(if (c.isSurrogate()) '�' else c)
                    i++
                }
            }
            if (clean.length <= MAX_REPLY_CHARS) return clean
            val note = "\n\n[Aevora cut this reply: it was ${clean.length} characters; only the first part is here.]"
            var keep = MAX_REPLY_CHARS - note.length
            if (clean[keep - 1].isHighSurrogate()) keep-- // never split a pair
            return clean.substring(0, keep) + note
        }

        fun preview(text: String): BringBackView {
            val lines = text.lines()
            return BringBackView(lines.take(PREVIEW_LINES), maxOf(0, lines.size - PREVIEW_LINES), text.length, text.length > MAX_REPLY_CHARS)
        }
    }
}
