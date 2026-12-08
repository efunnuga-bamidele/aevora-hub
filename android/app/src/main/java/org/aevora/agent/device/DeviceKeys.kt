package org.aevora.agent.device

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.aevora.agent.core.BcSigner
import org.aevora.agent.core.Signer
import org.aevora.agent.core.Signing
import org.aevora.agent.link.KeyPath
import org.aevora.agent.link.KeyValueStore
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

data class DeviceKey(val signer: Signer, val path: KeyPath)

/**
 * The device's Ed25519 identity. First choice: a non-exportable Android Keystore key
 * ("Hardware key"). If this device's Keystore refuses Ed25519, a BouncyCastle key whose seed is
 * stored encrypted by a non-exportable Keystore AES-GCM key ("Wrapped key").
 */
object DeviceKeys {
    private const val TAG = "AevoraAgent"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val SIGN_ALIAS = "aevora_device_ed25519"
    private const val WRAP_ALIAS = "aevora_device_wrap"
    private const val PATH = "key_path"
    private const val WRAPPED_SEED = "wrapped_seed"

    /** X.509 SubjectPublicKeyInfo prefix of an Ed25519 key; the raw 32 bytes follow it. */
    private val ED25519_SPKI_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

    @Synchronized
    fun load(kv: KeyValueStore): DeviceKey {
        val key = when (kv.getString(PATH)) {
            KeyPath.HARDWARE.id -> DeviceKey(KeystoreSigner(keyStore().getKey(SIGN_ALIAS, null) as PrivateKey, publicRaw()), KeyPath.HARDWARE)
            KeyPath.WRAPPED.id -> DeviceKey(BcSigner.fromSeed(unwrap(kv.getString(WRAPPED_SEED)!!)), KeyPath.WRAPPED)
            else -> create(kv)
        }
        Log.i(TAG, "device key: ${key.path.label}")
        return key
    }

    private fun create(kv: KeyValueStore): DeviceKey {
        try {
            val signer = createHardware()
            kv.putString(PATH, KeyPath.HARDWARE.id)
            return DeviceKey(signer, KeyPath.HARDWARE)
        } catch (e: Exception) { // GeneralSecurityException, ProviderException, or a failed self-check
            Log.i(TAG, "Keystore refused Ed25519 (${e.javaClass.simpleName}: ${e.message}); using a wrapped key")
            keyStore().deleteEntry(SIGN_ALIAS)
        }
        val signer = BcSigner.generate()
        kv.putString(WRAPPED_SEED, wrap(signer.seed))
        kv.putString(PATH, KeyPath.WRAPPED.id)
        return DeviceKey(signer, KeyPath.WRAPPED)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun createHardware(): Signer {
        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
        gen.initialize(
            KeyGenParameterSpec.Builder(SIGN_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("ed25519"))
                .setDigests(KeyProperties.DIGEST_NONE)
                .build(),
        )
        val pair = gen.generateKeyPair()
        val signer = KeystoreSigner(pair.private, rawPublic(pair.public.encoded))
        // Self-check: the Keystore's signature must verify as pure Ed25519 under the raw key.
        val probe = "aevora-key-check".toByteArray()
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(signer.publicKey, 0))
        verifier.update(probe, 0, probe.size)
        check(verifier.verifySignature(signer.sign(probe))) { "Keystore Ed25519 signature does not verify" }
        return signer
    }

    private fun publicRaw(): ByteArray = rawPublic(keyStore().getCertificate(SIGN_ALIAS).publicKey.encoded)

    private fun rawPublic(spki: ByteArray): ByteArray {
        check(spki.size == ED25519_SPKI_PREFIX.size + Signing.PUBLIC_KEY_BYTES &&
            spki.copyOfRange(0, ED25519_SPKI_PREFIX.size).contentEquals(ED25519_SPKI_PREFIX)) { "not an Ed25519 public key" }
        return spki.copyOfRange(ED25519_SPKI_PREFIX.size, spki.size)
    }

    private fun wrapKey(): SecretKey {
        (keyStore().getKey(WRAP_ALIAS, null) as SecretKey?)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun wrap(seed: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey())
        return Signing.b64uEncode(cipher.iv) + "." + Signing.b64uEncode(cipher.doFinal(seed))
    }

    private fun unwrap(stored: String): ByteArray {
        val (iv, data) = stored.split(".").map { Signing.b64uDecode(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(data)
    }

    private class KeystoreSigner(private val key: PrivateKey, override val publicKey: ByteArray) : Signer {
        override fun sign(data: ByteArray): ByteArray =
            Signature.getInstance("Ed25519").run {
                initSign(key)
                update(data)
                sign()
            }
    }
}
