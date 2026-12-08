package org.aevora.agent.link

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.aevora.agent.core.DeviceKind
import org.aevora.agent.core.Envelope
import org.aevora.agent.core.EnvelopeType
import org.aevora.agent.core.ErrorMessage
import org.aevora.agent.core.PairAccept
import org.aevora.agent.core.PairRequest
import org.aevora.agent.core.PairingPayload
import org.aevora.agent.core.ProtocolException
import org.aevora.agent.core.SignedKind
import org.aevora.agent.core.Signer
import org.aevora.agent.core.Signing

/** Pairing was abandoned; [message] says why, for the pairing screen. */
class PairingException(message: String) : Exception(message)

/**
 * Field patterns read from shared/protocol/schema.json (packaged as the asset `schema.json`), so
 * the device checks a QR with the same rules as the Python reference, without a second copy.
 */
class SchemaRules(schemaJson: String) {
    private val defs: JsonObject = Json.parseToJsonElement(schemaJson).jsonObject.getValue("\$defs").jsonObject

    private fun pattern(def: String, prop: String): Regex {
        var spec = defs.getValue(def).jsonObject.getValue("properties").jsonObject.getValue(prop).jsonObject
        spec["\$ref"]?.let { spec = defs.getValue(it.jsonPrimitive.content.removePrefix("#/\$defs/")).jsonObject }
        return Regex(spec.getValue("pattern").jsonPrimitive.content)
    }

    private val rules: Map<Pair<String, String>, Regex> = listOf(
        "PairingPayload" to "hub_url", "PairingPayload" to "hub_pubkey", "PairingPayload" to "pairing_code",
        "PairAccept" to "device_id", "PairAccept" to "device_pubkey",
    ).associateWith { (def, prop) -> pattern(def, prop) }

    fun matches(def: String, prop: String, value: String): Boolean =
        rules.getValue(def to prop).containsMatchIn(value)
}

/**
 * The pairing box's state for its text: Pair is enabled only for text that parses as a pairing
 * payload, and any other text shows [NOT_A_PAIRING_CODE], never the parser's own words.
 */
class PairingInput(val payload: PairingPayload?, val message: String?) {
    val canPair: Boolean get() = payload != null

    companion object {
        const val NOT_A_PAIRING_CODE = "That isn't a pairing code. Scan the QR shown on your Hub."
    }
}

/** The pairing checks, without any socket: parse the QR, build the request, check the answer. */
class Pairing(private val rules: SchemaRules, private val clock: Clock) {
    /** Parses and checks QR or pasted text: wss:// only (ws:// to loopback for tests), unexpired. */
    fun parsePayload(text: String): PairingPayload {
        val payload = try {
            PairingPayload.fromJson(Json.parseToJsonElement(text.trim()).jsonObject)
        } catch (e: IllegalArgumentException) { // ProtocolException, bad JSON, not an object
            throw PairingException("not a pairing code: ${e.message}")
        }
        if (!rules.matches("PairingPayload", "hub_url", payload.hubUrl)) {
            throw PairingException("hub address must be wss:// (ws:// only to this device itself)")
        }
        if (!rules.matches("PairingPayload", "hub_pubkey", payload.hubPubkey)) throw PairingException("bad hub key")
        if (!rules.matches("PairingPayload", "pairing_code", payload.pairingCode)) throw PairingException("bad pairing code")
        if (payload.expiresAt <= clock.now()) throw PairingException("pairing code has expired; make a new one on the Hub")
        return payload
    }

    /** [parsePayload] for the pairing box: blank text shows nothing, any failure the friendly text. */
    fun checkInput(text: String): PairingInput {
        if (text.isBlank()) return PairingInput(null, null)
        return try {
            PairingInput(parsePayload(text), null)
        } catch (e: PairingException) {
            PairingInput(null, PairingInput.NOT_A_PAIRING_CODE)
        }
    }

    fun request(payload: PairingPayload, signer: Signer, name: String, kind: DeviceKind): JsonObject {
        val shortName = name.trim().take(64).ifEmpty { "Android device" }
        val req = PairRequest(shortName, kind, Signing.publicB64(signer), payload.pairingCode)
        return Signing.sign(req.toJson(), SignedKind.PairRequest, signer)
    }

    /** Accepts only a PairAccept signed by the QR's Hub key that names our own public key. */
    fun accept(payload: PairingPayload, signer: Signer, msg: JsonObject): HubPairing {
        val accept = try {
            PairAccept.fromJson(msg)
        } catch (e: ProtocolException) {
            throw PairingException("malformed answer from the hub: ${e.message}")
        }
        if (!Signing.verify(msg, SignedKind.PairAccept, payload.hubPubkey)) {
            throw PairingException("hub signature does not verify")
        }
        if (accept.devicePubkey != Signing.publicB64(signer)) {
            throw PairingException("the hub paired a different device key")
        }
        if (!rules.matches("PairAccept", "device_id", accept.deviceId)) throw PairingException("bad device id")
        return HubPairing(payload.hubUrl, payload.hubPubkey, accept.deviceId)
    }
}

/** Pairs over one short connection and persists the result. Blocking: call off the main thread. */
class PairingClient(
    private val pairing: Pairing,
    private val sockets: SocketFactory,
    private val store: AgentStore,
) {
    fun pair(payload: PairingPayload, signer: Signer, name: String, kind: DeviceKind, timeoutMs: Long = 15_000): HubPairing {
        val done = CompletableFuture<HubPairing>()
        val socket = sockets.open(payload.hubUrl, object : SocketListener {
            override fun onOpen(socket: LinkSocket) {
                socket.send(Envelope(EnvelopeType.PAIR_REQUEST, pairing.request(payload, signer, name, kind)).encode())
            }

            override fun onMessage(text: String) {
                try {
                    val env = Envelope.parse(text)
                    when (env.type) {
                        EnvelopeType.PAIR_ACCEPT -> done.complete(pairing.accept(payload, signer, env.msg))
                        EnvelopeType.ERROR -> throw PairingException("hub refused: ${ErrorMessage.fromJson(env.msg).reason}")
                        else -> throw PairingException("unexpected ${env.type.id} from the hub")
                    }
                } catch (e: ProtocolException) {
                    done.completeExceptionally(PairingException("malformed answer from the hub: ${e.message}"))
                } catch (e: PairingException) {
                    done.completeExceptionally(e)
                }
            }

            override fun onClosed(reason: String) {
                done.completeExceptionally(PairingException("connection closed: $reason"))
            }
        })
        try {
            val result = done.get(timeoutMs, TimeUnit.MILLISECONDS)
            store.savePairing(result)
            return result
        } catch (e: ExecutionException) {
            throw e.cause as? PairingException ?: PairingException("pairing failed: ${e.cause}")
        } catch (e: TimeoutException) {
            throw PairingException("no answer from the hub")
        } finally {
            socket.close()
        }
    }
}
