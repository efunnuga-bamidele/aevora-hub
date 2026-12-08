package org.aevora.agent.link

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.aevora.agent.guardian.FullControlCard

/**
 * The last action the device could not answer normally (a tool or its reply threw): when (Unix
 * seconds), which tool, and the exception's class. Never args, content or the exception message.
 */
data class LastError(val at: Long, val tool: String, val exception: String)

/** What pairing stored: the Hub to dial, the Hub key to trust, and our id there. */
data class HubPairing(val hubUrl: String, val hubPubkey: String, val deviceId: String)

/** The agent's persisted state, over any [KeyValueStore]. */
class AgentStore(private val kv: KeyValueStore) {
    val pairing: HubPairing?
        @Synchronized get() {
            val url = kv.getString(HUB_URL) ?: return null
            val key = kv.getString(HUB_PUBKEY) ?: return null
            val id = kv.getString(DEVICE_ID) ?: return null
            return HubPairing(url, key, id)
        }

    @Synchronized
    fun savePairing(p: HubPairing) {
        kv.putString(HUB_URL, p.hubUrl)
        kv.putString(HUB_PUBKEY, p.hubPubkey)
        kv.putString(DEVICE_ID, p.deviceId)
    }

    /** Unpair: forget the Hub. The heartbeat counter is kept, so seq never goes backwards. */
    @Synchronized
    fun clearPairing() = kv.remove(listOf(HUB_URL, HUB_PUBKEY, DEVICE_ID))

    /** Kill switch: while true the agent does not connect or start. */
    var kill: Boolean
        @Synchronized get() = kv.getBoolean(KILL) ?: false
        @Synchronized set(value) = kv.putBoolean(KILL, value)

    /** Guardian preset id; null means the taxonomy default. */
    var preset: String?
        @Synchronized get() = kv.getString(PRESET)
        @Synchronized set(value) = if (value == null) kv.remove(listOf(PRESET)) else kv.putString(PRESET, value)

    @Volatile
    private var picklistCache: Set<String>? = null

    /**
     * Package names the owner ticked as banking or payment apps on this device. Guardian treats
     * them as sensitive apps, on top of the taxonomy heuristic. Kept across unpairing.
     */
    var picklist: Set<String>
        @Synchronized get() = picklistCache ?: (
            kv.getString(PICKLIST)?.let { text -> Json.parseToJsonElement(text).jsonArray.map { it.jsonPrimitive.content }.toSet() }
                ?: emptySet()
            ).also { picklistCache = it }
        @Synchronized set(value) {
            kv.putString(PICKLIST, JsonArray(value.sorted().map { JsonPrimitive(it) }).toString())
            picklistCache = value.toSet()
        }

    /** True once the owner has been through the banking-apps screen. */
    var picklistSeen: Boolean
        @Synchronized get() = kv.getBoolean(PICKLIST_SEEN) ?: false
        @Synchronized set(value) = kv.putBoolean(PICKLIST_SEEN, value)

    /** The Aevora Share folder's tree URI (Storage Access Framework), or null. Kept across unpairing. */
    var shareTree: String?
        @Synchronized get() = kv.getString(SHARE_TREE)
        @Synchronized set(value) = if (value == null) kv.remove(listOf(SHARE_TREE)) else kv.putString(SHARE_TREE, value)

    /**
     * Full control's daily auto-send limit (DESIGN section 12), changed only on the grant card;
     * kept within [FullControlCard.DAILY_LIMIT_MIN]..[FullControlCard.DAILY_LIMIT_MAX]. Kept across unpairing.
     */
    var fullControlDailyLimit: Int
        @Synchronized get() = (kv.getLong(FULL_CONTROL_DAILY_LIMIT) ?: FullControlCard.DAILY_LIMIT_DEFAULT.toLong())
            .coerceIn(FullControlCard.DAILY_LIMIT_MIN.toLong(), FullControlCard.DAILY_LIMIT_MAX.toLong()).toInt()
        @Synchronized set(value) =
            kv.putLong(FULL_CONTROL_DAILY_LIMIT, value.coerceIn(FullControlCard.DAILY_LIMIT_MIN, FullControlCard.DAILY_LIMIT_MAX).toLong())

    /** The owner says this device runs the Hub in Termux: the setup checklist shows the Hub rows. */
    var hostsHub: Boolean
        @Synchronized get() = kv.getBoolean(HOSTS_HUB) ?: false
        @Synchronized set(value) = kv.putBoolean(HOSTS_HUB, value)

    /** True once the setup checklist has been shown (it opens by itself once, after the first launch). */
    var checklistSeen: Boolean
        @Synchronized get() = kv.getBoolean(CHECKLIST_SEEN) ?: false
        @Synchronized set(value) = kv.putBoolean(CHECKLIST_SEEN, value)

    /** When the link last started (Unix seconds): ActionRequests issued before it are refused. */
    var linkStartedAt: Long?
        @Synchronized get() = kv.getLong(LINK_STARTED_AT)
        @Synchronized set(value) = if (value == null) kv.remove(listOf(LINK_STARTED_AT)) else kv.putLong(LINK_STARTED_AT, value)

    /** Shown on the main screen until the owner clears it (null clears it). Kept across unpairing. */
    var lastError: LastError?
        @Synchronized get() {
            val at = kv.getLong(LAST_ERROR_AT) ?: return null
            val tool = kv.getString(LAST_ERROR_TOOL) ?: return null
            val exception = kv.getString(LAST_ERROR_CLASS) ?: return null
            return LastError(at, tool, exception)
        }
        @Synchronized set(value) {
            if (value == null) return kv.remove(listOf(LAST_ERROR_AT, LAST_ERROR_TOOL, LAST_ERROR_CLASS))
            kv.putLong(LAST_ERROR_AT, value.at)
            kv.putString(LAST_ERROR_TOOL, value.tool)
            kv.putString(LAST_ERROR_CLASS, value.exception)
        }

    /** The next Heartbeat seq, persisted before it is used so a restart never repeats one. */
    @Synchronized
    fun nextSeq(): Long {
        val next = (kv.getLong(SEQ) ?: -1L) + 1
        kv.putLong(SEQ, next)
        return next
    }

    companion object {
        const val HUB_URL = "hub_url"
        const val HUB_PUBKEY = "hub_pubkey"
        const val DEVICE_ID = "device_id"
        const val KILL = "kill"
        const val PRESET = "preset"
        const val SEQ = "heartbeat_seq"
        const val LINK_STARTED_AT = "link_started_at"
        const val PICKLIST = "sensitive_app_picklist"
        const val PICKLIST_SEEN = "sensitive_app_picklist_seen"
        const val SHARE_TREE = "share_tree_uri"
        const val FULL_CONTROL_DAILY_LIMIT = "full_control_daily_limit"
        const val HOSTS_HUB = "hosts_hub"
        const val CHECKLIST_SEEN = "setup_checklist_seen"
        const val LAST_ERROR_AT = "last_error_at"
        const val LAST_ERROR_TOOL = "last_error_tool"
        const val LAST_ERROR_CLASS = "last_error_class"
    }
}
