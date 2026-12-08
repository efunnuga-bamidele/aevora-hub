package org.aevora.agent.guardian

import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One generic audit row per answered request. It never carries args, message text or results:
 * [outcome] is the result status, plus a reason written by the agent's own code (never one taken
 * from the request).
 */
data class AuditRow(
    val time: Long,
    val requestId: String,
    val tool: String,
    val category: String,
    val decision: String,
    val outcome: String,
)

fun interface AuditLog {
    fun append(row: AuditRow)
}

/** Appends one JSON line per row to [file] (in the app's private storage on the device). */
class FileAuditLog(private val file: File) : AuditLog {
    @Synchronized
    override fun append(row: AuditRow) {
        val line = JsonObject(
            mapOf(
                "time" to JsonPrimitive(row.time), "request_id" to JsonPrimitive(row.requestId),
                "tool" to JsonPrimitive(row.tool), "category" to JsonPrimitive(row.category),
                "decision" to JsonPrimitive(row.decision), "outcome" to JsonPrimitive(row.outcome),
            ),
        ).toString()
        file.appendText(line + "\n")
    }
}
