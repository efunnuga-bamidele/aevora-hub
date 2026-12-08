package org.aevora.agent.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * One class per message definition in shared/protocol/schema.json. Each maps to and from the
 * JsonObject that is signed and sent; signatures are always checked on the received JsonObject
 * (Signing.verify), never on a re-encoding of these classes. Field patterns and enums are the
 * schema's job; fromJson checks presence, JSON types and that no unknown field is present.
 */

/** Reads the fields of one message, refusing missing, mistyped and unknown fields. */
private class Fields(private val obj: JsonObject, private val kind: String, allowed: Set<String>) {
    init {
        val extra = obj.keys - allowed
        if (extra.isNotEmpty()) throw ProtocolException("$kind has unknown fields: ${extra.sorted()}")
    }

    fun any(name: String): JsonElement = obj[name] ?: throw ProtocolException("$kind: missing $name")

    private fun primitive(name: String): JsonPrimitive =
        any(name) as? JsonPrimitive ?: throw ProtocolException("$kind: $name must be a scalar")

    fun string(name: String): String {
        val p = primitive(name)
        if (!p.isString) throw ProtocolException("$kind: $name must be a string")
        return p.content
    }

    fun long(name: String): Long {
        val p = primitive(name)
        if (p.isString || p is JsonNull) throw ProtocolException("$kind: $name must be an integer")
        return p.content.toLongOrNull() ?: throw ProtocolException("$kind: $name must be an integer")
    }

    fun longOrNull(name: String): Long? = if (any(name) is JsonNull) null else long(name)

    fun boolean(name: String): Boolean {
        val p = primitive(name)
        if (p.isString || (p.content != "true" && p.content != "false")) {
            throw ProtocolException("$kind: $name must be a boolean")
        }
        return p.content == "true"
    }

    fun obj(name: String): JsonObject =
        any(name) as? JsonObject ?: throw ProtocolException("$kind: $name must be an object")
}

private fun JsonObject.withOptional(name: String, value: String?): JsonObject =
    if (value == null) this else JsonObject(this + (name to JsonPrimitive(value)))

/** Hub to device. Signed with `hub_sig`. */
data class ActionRequest(
    val id: String,
    val device: String,
    val tool: String,
    val args: JsonObject,
    val category: String,
    val tier: Int,
    val issuedAt: Long,
    val expiresAt: Long,
    val hubSig: String? = null,
) {
    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "id" to JsonPrimitive(id), "device" to JsonPrimitive(device), "tool" to JsonPrimitive(tool),
            "args" to args, "category" to JsonPrimitive(category), "tier" to JsonPrimitive(tier),
            "issued_at" to JsonPrimitive(issuedAt), "expires_at" to JsonPrimitive(expiresAt),
        ),
    ).withOptional("hub_sig", hubSig)

    companion object {
        private val FIELDS = setOf("id", "device", "tool", "args", "category", "tier", "issued_at", "expires_at", "hub_sig")

        fun fromJson(obj: JsonObject): ActionRequest = Fields(obj, "ActionRequest", FIELDS).run {
            ActionRequest(
                string("id"), string("device"), string("tool"), obj("args"), string("category"),
                long("tier").toInt(), long("issued_at"), long("expires_at"), string("hub_sig"),
            )
        }
    }
}

/** ActionResult status values. */
enum class ResultStatus(val id: String) {
    DONE("done"), DENIED("denied"), BLOCKED("blocked"), EXPIRED("expired"), ERROR("error");

    companion object {
        fun fromId(id: String): ResultStatus =
            entries.firstOrNull { it.id == id } ?: throw ProtocolException("unknown status: $id")
    }
}

/** Device to Hub, answering the ActionRequest with the same id. Signed with `device_sig`. */
data class ActionResult(
    val id: String,
    val status: ResultStatus,
    val result: JsonElement,
    val auditRef: String,
    val deviceSig: String? = null,
) {
    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "id" to JsonPrimitive(id), "status" to JsonPrimitive(status.id), "result" to result,
            "audit_ref" to JsonPrimitive(auditRef),
        ),
    ).withOptional("device_sig", deviceSig)

    companion object {
        private val FIELDS = setOf("id", "status", "result", "device_sig", "audit_ref")

        fun fromJson(obj: JsonObject): ActionResult = Fields(obj, "ActionResult", FIELDS).run {
            ActionResult(
                string("id"), ResultStatus.fromId(string("status")), any("result"), string("audit_ref"),
                string("device_sig"),
            )
        }
    }
}

/** Device to Hub. Signed with `sig`; `seq` strictly increases per device. */
data class Heartbeat(
    val device: String,
    val issuedAt: Long,
    val seq: Long,
    val battery: Int?,
    val preset: String,
    val kill: Boolean,
    val appVersion: String,
    val sig: String? = null,
) {
    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "device" to JsonPrimitive(device), "issued_at" to JsonPrimitive(issuedAt),
            "seq" to JsonPrimitive(seq), "battery" to (battery?.let { JsonPrimitive(it) } ?: JsonNull),
            "preset" to JsonPrimitive(preset), "kill" to JsonPrimitive(kill),
            "app_version" to JsonPrimitive(appVersion),
        ),
    ).withOptional("sig", sig)

    companion object {
        private val FIELDS = setOf("device", "issued_at", "seq", "battery", "preset", "kill", "app_version", "sig")

        fun fromJson(obj: JsonObject): Heartbeat = Fields(obj, "Heartbeat", FIELDS).run {
            Heartbeat(
                string("device"), long("issued_at"), long("seq"), longOrNull("battery")?.toInt(),
                string("preset"), boolean("kill"), string("app_version"), string("sig"),
            )
        }
    }
}

/** QR content shown on the Hub admin page. Unsigned. */
data class PairingPayload(
    val hubUrl: String,
    val hubPubkey: String,
    val pairingCode: String,
    val expiresAt: Long,
) {
    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "hub_url" to JsonPrimitive(hubUrl), "hub_pubkey" to JsonPrimitive(hubPubkey),
            "pairing_code" to JsonPrimitive(pairingCode), "expires_at" to JsonPrimitive(expiresAt),
        ),
    )

    companion object {
        private val FIELDS = setOf("hub_url", "hub_pubkey", "pairing_code", "expires_at")

        fun fromJson(obj: JsonObject): PairingPayload = Fields(obj, "PairingPayload", FIELDS).run {
            PairingPayload(string("hub_url"), string("hub_pubkey"), string("pairing_code"), long("expires_at"))
        }
    }
}

/** PairRequest device kinds. */
enum class DeviceKind(val id: String) {
    PHONE("phone"), TABLET("tablet"), LAPTOP("laptop");

    companion object {
        fun fromId(id: String): DeviceKind =
            entries.firstOrNull { it.id == id } ?: throw ProtocolException("unknown device kind: $id")
    }
}

/** Device to Hub. Signed with `sig` by the private half of [devicePubkey]. */
data class PairRequest(
    val deviceName: String,
    val deviceKind: DeviceKind,
    val devicePubkey: String,
    val pairingCode: String,
    val sig: String? = null,
) {
    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "device_name" to JsonPrimitive(deviceName), "device_kind" to JsonPrimitive(deviceKind.id),
            "device_pubkey" to JsonPrimitive(devicePubkey), "pairing_code" to JsonPrimitive(pairingCode),
        ),
    ).withOptional("sig", sig)

    companion object {
        private val FIELDS = setOf("device_name", "device_kind", "device_pubkey", "pairing_code", "sig")

        fun fromJson(obj: JsonObject): PairRequest = Fields(obj, "PairRequest", FIELDS).run {
            PairRequest(
                string("device_name"), DeviceKind.fromId(string("device_kind")), string("device_pubkey"),
                string("pairing_code"), string("sig"),
            )
        }
    }
}

/** Hub to device, signed with the key from the PairingPayload. */
data class PairAccept(
    val deviceId: String,
    val devicePubkey: String,
    val deviceName: String,
    val hubSig: String? = null,
) {
    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "device_id" to JsonPrimitive(deviceId), "device_pubkey" to JsonPrimitive(devicePubkey),
            "device_name" to JsonPrimitive(deviceName),
        ),
    ).withOptional("hub_sig", hubSig)

    companion object {
        private val FIELDS = setOf("device_id", "device_pubkey", "device_name", "hub_sig")

        fun fromJson(obj: JsonObject): PairAccept = Fields(obj, "PairAccept", FIELDS).run {
            PairAccept(string("device_id"), string("device_pubkey"), string("device_name"), string("hub_sig"))
        }
    }
}

/** Device to Hub, when the owner taps Send to Claude after Bring back. Signed with `sig` (device key). */
data class HandoffReply(
    val handoffId: String,
    val device: String,
    val text: String,
    val issuedAt: Long,
    val sig: String? = null,
) {
    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "handoff_id" to JsonPrimitive(handoffId), "device" to JsonPrimitive(device),
            "text" to JsonPrimitive(text), "issued_at" to JsonPrimitive(issuedAt),
        ),
    ).withOptional("sig", sig)

    companion object {
        private val FIELDS = setOf("handoff_id", "device", "text", "issued_at", "sig")

        fun fromJson(obj: JsonObject): HandoffReply = Fields(obj, "HandoffReply", FIELDS).run {
            HandoffReply(string("handoff_id"), string("device"), string("text"), long("issued_at"), string("sig"))
        }
    }
}

/**
 * Device to Hub, as the `result` of an approved `fullcontrol_grant`. Signed on its own with `sig`
 * (device key), so the Hub can check it again on every use.
 */
data class FullControlGrant(
    val requestId: String,
    val device: String,
    val scope: String,
    val issuedAt: Long,
    val expiresAt: Long,
    val dailyLimit: Int,
    val sig: String? = null,
) {
    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "request_id" to JsonPrimitive(requestId), "device" to JsonPrimitive(device),
            "scope" to JsonPrimitive(scope), "issued_at" to JsonPrimitive(issuedAt),
            "expires_at" to JsonPrimitive(expiresAt), "daily_limit" to JsonPrimitive(dailyLimit),
        ),
    ).withOptional("sig", sig)

    companion object {
        private val FIELDS = setOf("request_id", "device", "scope", "issued_at", "expires_at", "daily_limit", "sig")

        fun fromJson(obj: JsonObject): FullControlGrant = Fields(obj, "FullControlGrant", FIELDS).run {
            FullControlGrant(
                string("request_id"), string("device"), string("scope"), long("issued_at"), long("expires_at"),
                long("daily_limit").toInt(), string("sig"),
            )
        }
    }
}

/** Either side; unsigned. The sender closes the connection after it. */
data class ErrorMessage(val reason: String) {
    fun toJson(): JsonObject = JsonObject(mapOf("reason" to JsonPrimitive(reason)))

    companion object {
        private val FIELDS = setOf("reason")

        fun fromJson(obj: JsonObject): ErrorMessage = Fields(obj, "Error", FIELDS).run { ErrorMessage(string("reason")) }
    }
}

/** Socket frame types. */
enum class EnvelopeType(val id: String) {
    PAIR_REQUEST("pair_request"),
    PAIR_ACCEPT("pair_accept"),
    HEARTBEAT("heartbeat"),
    ACTION_REQUEST("action_request"),
    ACTION_RESULT("action_result"),
    HANDOFF_REPLY("handoff_reply"),
    ERROR("error");

    companion object {
        fun fromId(id: String): EnvelopeType =
            entries.firstOrNull { it.id == id } ?: throw ProtocolException("unknown frame type: $id")
    }
}

/** Every socket frame: `{"type": ..., "msg": {...}}`. */
data class Envelope(val type: EnvelopeType, val msg: JsonObject) {
    fun toJson(): JsonObject = JsonObject(mapOf("type" to JsonPrimitive(type.id), "msg" to msg))

    fun encode(): String = toJson().toString()

    companion object {
        private val FIELDS = setOf("type", "msg")

        fun fromJson(obj: JsonObject): Envelope = Fields(obj, "Envelope", FIELDS).run {
            Envelope(EnvelopeType.fromId(string("type")), obj("msg"))
        }

        fun parse(text: String): Envelope {
            val element = try {
                Json.parseToJsonElement(text)
            } catch (e: IllegalArgumentException) {
                throw ProtocolException("frame is not JSON")
            }
            return fromJson(element as? JsonObject ?: throw ProtocolException("frame is not an object"))
        }
    }
}
