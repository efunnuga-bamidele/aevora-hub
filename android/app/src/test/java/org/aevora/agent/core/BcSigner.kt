package org.aevora.agent.core

import java.security.SecureRandom
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/** Software Ed25519 signer for tests only; the app signs with an Android Keystore key. */
class BcSigner(private val key: Ed25519PrivateKeyParameters) : Signer {
    override val publicKey: ByteArray = key.generatePublicKey().encoded

    override fun sign(data: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, key)
        signer.update(data, 0, data.size)
        return signer.generateSignature()
    }

    companion object {
        fun fromSeed(seed: ByteArray) = BcSigner(Ed25519PrivateKeyParameters(seed, 0))

        fun generate() = BcSigner(Ed25519PrivateKeyParameters(SecureRandom()))
    }
}
