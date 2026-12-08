package org.aevora.agent.core

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/** The signed message kinds and their one signature field (shared/protocol/README.md). */
enum class SignedKind(val sigField: String) {
    ActionRequest("hub_sig"),
    ActionResult("device_sig"),
    Heartbeat("sig"),
    PairRequest("sig"),
    PairAccept("hub_sig"),
    HandoffReply("sig"),
    FullControlGrant("sig"),
}

/** Signs with the device key. On the device this is backed by the Android Keystore. */
interface Signer {
    /** Raw 32-byte Ed25519 public key. */
    val publicKey: ByteArray

    /** Pure Ed25519 (RFC 8032, no pre-hash) signature of [data], 64 bytes. */
    fun sign(data: ByteArray): ByteArray
}

/** Ed25519 over the canonical form; keys and signatures are base64url without padding. */
object Signing {
    const val PUBLIC_KEY_BYTES = 32
    const val SIGNATURE_BYTES = 64

    fun b64uEncode(raw: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)

    fun b64uDecode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    fun publicB64(signer: Signer): String = b64uEncode(signer.publicKey)

    /** A copy of [msg] with its signature field set by [signer]. */
    fun sign(msg: JsonObject, kind: SignedKind, signer: Signer): JsonObject {
        val body = msg.filterKeys { it != kind.sigField }
        val sig = signer.sign(CanonicalJson.encode(JsonObject(body)))
        return JsonObject(body + (kind.sigField to JsonPrimitive(b64uEncode(sig))))
    }

    /** True only if [msg] carries a valid signature by [publicKeyB64]; false on any malformation. */
    fun verify(msg: JsonObject, kind: SignedKind, publicKeyB64: String): Boolean {
        return try {
            val sigValue = msg[kind.sigField] as? JsonPrimitive ?: return false
            if (!sigValue.isString) return false
            val key = b64uDecode(publicKeyB64)
            val sig = b64uDecode(sigValue.content)
            if (key.size != PUBLIC_KEY_BYTES || sig.size != SIGNATURE_BYTES) return false
            val data = CanonicalJson.encode(msg, kind.sigField)
            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(key, 0))
            verifier.update(data, 0, data.size)
            verifier.verifySignature(sig)
        } catch (e: IllegalArgumentException) {
            false // bad base64, a bad key, or a message the canonical form refuses
        }
    }
}
