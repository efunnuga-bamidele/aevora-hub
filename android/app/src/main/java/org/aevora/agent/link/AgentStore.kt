package org.aevora.agent.link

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
    }
}
