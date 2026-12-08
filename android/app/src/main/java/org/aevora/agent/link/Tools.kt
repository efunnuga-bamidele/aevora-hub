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

        /**
         * Running an action or building, signing or sending its answer threw [t]: an ERROR naming
         * only the exception's class, never its message (which may carry content).
         */
        fun failed(t: Throwable) = reason(ResultStatus.ERROR, couldNotAnswer(exceptionName(t)))

        fun couldNotAnswer(exceptionName: String) = "the device could not answer ($exceptionName)"

        /** The exception's simple class name, e.g. `SignatureException`. */
        fun exceptionName(t: Throwable): String = t.javaClass.simpleName.ifEmpty { t.javaClass.name.substringAfterLast('.') }
    }
}

/**
 * `list_notifications` (READ_DEVICE): the active notifications, minus every notification from a
 * sensitive app (taxonomy heuristic or the owner's picklist, both through [Guardian.isSensitiveApp]),
 * with a secret-looking title or text replaced by "[hidden]", and both when only the two read
 * together look secret; texts are checked whole, before they are cut to [TEXT_CHARS], so a cut
 * cannot split a card number past the check.
 */
class NotificationsTool(private val guardian: Guardian, private val source: NotificationSource) {
    fun run(): ToolOutcome {
        when (source.state()) {
            NotificationAccess.OFF -> return ToolOutcome.reason(ResultStatus.ERROR, ACCESS_OFF)
            NotificationAccess.NOT_STARTED -> return ToolOutcome.reason(ResultStatus.ERROR, READER_NOT_STARTED)
            NotificationAccess.ON -> Unit
        }
        val shown = source.active().filter { !guardian.isSensitiveApp(it.packageName, it.appLabel) }.map {
            val title = guardian.looksSecret(it.title)
            val text = guardian.looksSecret(it.text)
            val together = !title && !text && guardian.looksSecretJoined(it.title, it.text) // "Verification code" over "482913"
            JsonObject(
                mapOf(
                    "package" to JsonPrimitive(it.packageName),
                    "app" to JsonPrimitive(it.appLabel),
                    "posted_at" to JsonPrimitive(it.postedAt),
                    "title" to JsonPrimitive(if (title || together) HIDDEN else it.title),
                    "text" to JsonPrimitive(if (text || together) HIDDEN else it.text.take(TEXT_CHARS)),
                    "key" to JsonPrimitive(it.key),
                ),
            )
        }
        return ToolOutcome(ResultStatus.DONE, JsonObject(mapOf("notifications" to JsonArray(shown))))
    }

    companion object {
        const val TOOL = "list_notifications"
        const val TEXT_CHARS = 300
        const val HIDDEN = "[hidden]"
        const val ACCESS_OFF = "notification access is off"
        const val READER_NOT_STARTED = "notification reader not started; open Aevora Agent and tap Restart reader"
    }
}
