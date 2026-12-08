package org.aevora.agent.link

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.guardian.Guardian

/** What running one tool produced: the ActionResult status and its `result` body. */
data class ToolOutcome(val status: ResultStatus, val body: JsonElement) {
    companion object {
        fun reason(status: ResultStatus, text: String) = ToolOutcome(status, JsonObject(mapOf("reason" to JsonPrimitive(text))))

        /** The kill switch went on before the action acted. */
        fun stopped() = reason(ResultStatus.DENIED, Approvals.STOPPED)
    }
}

/**
 * `list_notifications` (READ_DEVICE): the active notifications, minus every notification from a
 * sensitive app (taxonomy heuristic or the owner's picklist, both through [Guardian.isSensitiveApp]),
 * with secret-looking titles and texts replaced by "[hidden]" and texts cut to [TEXT_CHARS].
 */
class NotificationsTool(private val guardian: Guardian, private val source: NotificationSource) {
    fun run(): ToolOutcome {
        if (!source.accessGranted()) return ToolOutcome.reason(ResultStatus.ERROR, ACCESS_OFF)
        val shown = source.active().filter { !guardian.isSensitiveApp(it.packageName, it.appLabel) }.map {
            JsonObject(
                mapOf(
                    "package" to JsonPrimitive(it.packageName),
                    "app" to JsonPrimitive(it.appLabel),
                    "posted_at" to JsonPrimitive(it.postedAt),
                    "title" to JsonPrimitive(redact(it.title)),
                    "text" to JsonPrimitive(redact(it.text).take(TEXT_CHARS)),
                    "key" to JsonPrimitive(it.key),
                ),
            )
        }
        return ToolOutcome(ResultStatus.DONE, JsonObject(mapOf("notifications" to JsonArray(shown))))
    }

    /** Checked on the whole text, before it is cut, so a cut cannot split a card number past the check. */
    private fun redact(text: String) = if (guardian.looksSecret(text)) HIDDEN else text

    companion object {
        const val TOOL = "list_notifications"
        const val TEXT_CHARS = 300
        const val HIDDEN = "[hidden]"
        const val ACCESS_OFF = "notification access is off"
    }
}
