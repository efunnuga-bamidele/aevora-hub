package org.aevora.agent.setup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** What the Hub on this device answers at [URL] (hub/aevora_hub/admin.py), or why it did not. */
sealed interface HubHealth {
    data class Up(val version: String, val uptimeS: Long, val off: Boolean, val devicesOnline: Int, val devicesTotal: Int) : HubHealth
    data class Down(val reason: String) : HubHealth

    companion object {
        const val URL = "http://127.0.0.1:8712/health"

        /** [status] and [body] of the HTTP answer; anything but the expected JSON counts as down. */
        fun parse(status: Int, body: String?): HubHealth {
            if (status != 200) return Down("answered HTTP $status")
            val json = try {
                Json.parseToJsonElement(body ?: "") as? JsonObject
            } catch (e: IllegalArgumentException) {
                null
            } ?: return Down(UNEXPECTED)
            fun prim(key: String) = json[key] as? JsonPrimitive
            val version = prim("version")?.takeIf { it.isString }?.content
            val uptime = prim("uptime_s")?.longOrNull
            val off = prim("off")?.takeIf { !it.isString }?.booleanOrNull
            val online = prim("devices_online")?.intOrNull
            val total = prim("devices_total")?.intOrNull
            if (version == null || uptime == null || off == null || online == null || total == null) return Down(UNEXPECTED)
            return Up(version, uptime, off, online, total)
        }

        const val UNEXPECTED = "unexpected answer"
        const val NOT_ANSWERING = "not answering"
    }
}

/** "45 s", "12 min", "2 h 5 min", "3 d 4 h". */
fun formatUptime(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    return when {
        s < 60 -> "$s s"
        s < 3600 -> "${s / 60} min"
        s < 86_400 -> "${s / 3600} h ${s % 3600 / 60} min"
        else -> "${s / 86_400} d ${s % 86_400 / 3600} h"
    }
}
