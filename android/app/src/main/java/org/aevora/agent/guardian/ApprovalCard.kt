package org.aevora.agent.guardian

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.CanonicalJson

/** One argument as the card shows it: [shown] is [full], or its first part when [truncated]. */
data class ArgLine(val name: String, val full: String, val shown: String, val truncated: Boolean)

/** What the card shows while the device is locked: one line naming the device, nothing about the request. */
data class LockedCardView(val requestId: String, val deadline: Long, val title: String)

/**
 * What an approval card shows, independent of the UI: the action in plain words, the app or
 * recipient, the category and tier, the exact args, and an optional [detail] (for screen tools,
 * the app in front and the target node). Messages (SEND, POST, SHARE, CALL) and TYPE_TEXT always
 * show every arg in full; other args may be cut to [PREVIEW_CHARS] with "show all". While the
 * device is locked only [locked] is shown.
 */
data class ApprovalCard(
    val requestId: String,
    val action: String,
    val target: String?,
    val category: String,
    val tier: Int,
    val args: List<ArgLine>,
    /** Unix second after which the card is answered "denied" by itself. */
    val deadline: Long,
    val detail: String? = null,
    /** Set for `fullcontrol_grant`: the special card replaces the ordinary body. */
    val fullControl: FullControlCard? = null,
) {
    /** The lock-screen view: no action, target, args or detail. */
    fun locked(device: String): LockedCardView = LockedCardView(requestId, deadline, lockedTitle(device))

    companion object {
        /** The only words shown about a request on the lock screen, in the card and its notification. */
        fun lockedTitle(device: String) = "Aevora request on $device \u2014 unlock to view"

        const val PREVIEW_CHARS = 200

        private val ACTIONS = mapOf(
            "device_status" to "Read the device status",
            "list_notifications" to "Read your notifications",
            "read_screen" to "Read the text on the screen",
            "screenshot" to "Take a screenshot",
            "list_files" to "List files",
            "get_file" to "Copy a file to the Hub",
            "open_app" to "Open an app",
            "tap" to "Tap on the screen",
            "scroll" to "Scroll the screen",
            "back" to "Press Back",
            "home" to "Go to the home screen",
            "type_text" to "Type text",
            "put_file" to "Put a file in the Aevora Share folder",
            "reply_notification" to "Send a reply to a notification",
            "delete_file" to "Delete a file",
            "chatgpt_open" to "Put this prompt in ChatGPT (you press Send)",
            FullControlCard.TOOL to "Give Aevora Full control of ChatGPT",
        )

        /** Arg names that say who or what the action is aimed at, most specific first. */
        private val TARGET_ARGS = listOf("recipient", "to", "number", "app", "package", "key", "path")

        /** [action] replaces the tool's plain-words title when the caller knows more (the app in front). */
        fun of(req: ActionRequest, guardian: Guardian, deadline: Long, detail: String? = null, action: String? = null): ApprovalCard {
            val full = req.category in guardian.messageCategories || req.category == TYPE_TEXT
            val lines = req.args.map { (name, value) ->
                val text = render(value)
                val cut = !full && text.length > PREVIEW_CHARS
                ArgLine(name, text, if (cut) text.take(PREVIEW_CHARS) else text, cut)
            }
            val target = TARGET_ARGS.firstNotNullOfOrNull { name -> req.args[name]?.let { render(it) } }
            return ApprovalCard(
                req.id, action ?: ACTIONS[req.tool] ?: "Run ${req.tool}", target, req.category.uppercase(),
                guardian.tier(req.category), lines, deadline, detail,
                if (req.tool == FullControlCard.TOOL) (req.args["scope"] as? JsonPrimitive)?.takeIf { it.isString }?.let { FullControlCard.of(it.content) } else null,
            )
        }

        private const val TYPE_TEXT = "type_text"

        private fun render(value: JsonElement): String = when {
            value is JsonPrimitive && value.isString -> value.content
            value is JsonObject -> CanonicalJson.encodeToString(value)
            else -> value.toString()
        }
    }
}
