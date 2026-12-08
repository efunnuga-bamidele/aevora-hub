package org.aevora.agent.guardian

import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.aevora.agent.core.CanonicalJson
import org.aevora.agent.core.Signing

/** HMAC-SHA256 under a key that never leaves this device (Android Keystore on the phone). */
fun interface GrantKey {
    fun mac(data: ByteArray): ByteArray
}

/** One approval, as minted: the HMAC token and the Unix second it stops being valid. */
class Grant internal constructor(val token: ByteArray, val expiresAt: Long)

/**
 * Single-use grants, as in ECHO's guardian.py: each is an HMAC over the request id, the tool and
 * the canonical bytes of the exact args, valid once, until it expires, and voided by the kill
 * switch. [consume] executes nothing; the caller runs the action only when it returns true.
 */
class Grants(private val key: GrantKey, private val now: () -> Long) {
    private val live = HashMap<String, Long>()

    @Synchronized
    fun mint(requestId: String, tool: String, args: JsonObject, expiresAt: Long): Grant {
        val token = key.mac(bound(requestId, tool, args))
        live[Signing.b64uEncode(token)] = expiresAt
        return Grant(token, expiresAt)
    }

    /** True only if [grant] is live, unexpired and bound to exactly this id, tool and args; it is used up either way. */
    @Synchronized
    fun consume(grant: Grant, requestId: String, tool: String, args: JsonObject): Boolean {
        val expiresAt = live.remove(Signing.b64uEncode(grant.token)) ?: return false
        if (now() >= expiresAt) return false
        if (!MessageDigest.isEqual(key.mac(bound(requestId, tool, args)), grant.token)) return false
        return true
    }

    /** The kill switch: every grant not yet used is void. */
    @Synchronized
    fun voidAll() = live.clear()

    val size: Int @Synchronized get() = live.size

    private fun bound(requestId: String, tool: String, args: JsonObject): ByteArray = CanonicalJson.encode(
        JsonObject(mapOf("id" to JsonPrimitive(requestId), "tool" to JsonPrimitive(tool), "args" to args)),
    )
}
