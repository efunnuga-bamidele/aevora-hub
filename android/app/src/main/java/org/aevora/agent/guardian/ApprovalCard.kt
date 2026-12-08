package org.aevora.agent.guardian

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.CanonicalJson

/** One argument as the card shows it: [shown] is [full], or its first part when [truncated]. */
data class ArgLine(val name: String, val full: String, val shown: String, val truncated: Boolean)

/**
 * What an approval card shows, independent of the UI: the action in plain words, the app or
 * recipient, the category and tier, and the exact args. Messages (SEND, POST, SHARE, CALL) and
 * TYPE_TEXT always show every arg in full; other args may be cut to [PREVIEW_CHARS] with "show all".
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
) {
    companion object {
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
        )

        /** Arg names that say who or what the action is aimed at, most specific first. */
        private val TARGET_ARGS = listOf("recipient", "to", "number", "app", "package", "key", "path")

        fun of(req: ActionRequest, guardian: Guardian, deadline: Long): ApprovalCard {
            val full = req.category in guardian.messageCategories || req.category == TYPE_TEXT
            val lines = req.args.map { (name, value) ->
                val text = render(value)
                val cut = !full && text.length > PREVIEW_CHARS
                ArgLine(name, text, if (cut) text.take(PREVIEW_CHARS) else text, cut)
            }
            val target = TARGET_ARGS.firstNotNullOfOrNull { name -> req.args[name]?.let { render(it) } }
            return ApprovalCard(
                req.id, ACTIONS[req.tool] ?: "Run ${req.tool}", target, req.category.uppercase(),
                guardian.tier(req.category), lines, deadline,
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
