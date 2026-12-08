package org.aevora.agent.core

import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * The signed message kinds, their one signature field and who signs them (shared/protocol/README.md).
 * The device signs its kinds with scheme v2; the Hub's kinds stay on the legacy scheme.
 */
enum class SignedKind(val sigField: String, val deviceSigned: Boolean) {
    ActionRequest("hub_sig", false),
    ActionResult("device_sig", true),
    Heartbeat("sig", true),
    PairRequest("sig", true),
    PairAccept("hub_sig", false),
    HandoffReply("sig", true),
    FullControlGrant("sig", true),
}

/** Signs with the device key. On the device this is backed by the Android Keystore. */
interface Signer {
    /** Raw 32-byte Ed25519 public key. */
    val publicKey: ByteArray

    /** Pure Ed25519 (RFC 8032, no pre-hash) signature of [data], 64 bytes. */
    fun sign(data: ByteArray): ByteArray
}

/**
 * Ed25519 over the canonical form; keys and signatures are base64url without padding.
 *
 * Two schemes (shared/protocol/README.md): legacy signs the canonical bytes themselves; v2 signs
 * [V2_PREFIX] + SHA-256(canonical bytes), 46 bytes whatever the message size, because the Android
 * Keystore's Ed25519 refuses inputs above about 16 KiB (a screenshot result is about 1 MB).
 * Canonical bytes are a JSON object and always begin with `{`, while v2 input begins with `a`, so
 * no signed input of one scheme can equal one of the other.
 */
object Signing {
    const val PUBLIC_KEY_BYTES = 32
    const val SIGNATURE_BYTES = 64

    /** ASCII "aevora-sig-v2" and a newline. */
    val V2_PREFIX: ByteArray = "aevora-sig-v2\n".toByteArray(Charsets.US_ASCII)

    /** What a v2 signature covers: [V2_PREFIX] + SHA-256([canonical]). */
    fun v2Bytes(canonical: ByteArray): ByteArray = V2_PREFIX + MessageDigest.getInstance("SHA-256").digest(canonical)

    fun b64uEncode(raw: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)

    fun b64uDecode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    fun publicB64(signer: Signer): String = b64uEncode(signer.publicKey)

    /**
     * A copy of [msg] with its signature field set by [signer]: scheme v2 for the device's kinds,
     * legacy for the Hub's (which only the tests sign here, standing in for the Hub).
     */
    fun sign(msg: JsonObject, kind: SignedKind, signer: Signer): JsonObject {
        val body = msg.filterKeys { it != kind.sigField }
        val canonical = CanonicalJson.encode(JsonObject(body))
        val sig = signer.sign(if (kind.deviceSigned) v2Bytes(canonical) else canonical)
        return JsonObject(body + (kind.sigField to JsonPrimitive(b64uEncode(sig))))
    }

    /**
     * True only if [msg] carries a valid v2 or legacy signature by [publicKeyB64]; false on any
     * malformation.
     */
    fun verify(msg: JsonObject, kind: SignedKind, publicKeyB64: String): Boolean {
        return try {
            val sigValue = msg[kind.sigField] as? JsonPrimitive ?: return false
            if (!sigValue.isString) return false
            val key = b64uDecode(publicKeyB64)
            val sig = b64uDecode(sigValue.content)
            if (key.size != PUBLIC_KEY_BYTES || sig.size != SIGNATURE_BYTES) return false
            val data = CanonicalJson.encode(msg, kind.sigField)
            val public = Ed25519PublicKeyParameters(key, 0)
            listOf(v2Bytes(data), data).any { signed ->
                val verifier = Ed25519Signer()
                verifier.init(false, public)
                verifier.update(signed, 0, signed.size)
                verifier.verifySignature(sig)
            }
        } catch (e: IllegalArgumentException) {
            false // bad base64, a bad key, or a message the canonical form refuses
        }
    }
}
