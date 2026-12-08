package org.aevora.agent.core

import java.security.SignatureException

/**
 * Models the Android Keystore's Ed25519 signer: it refuses inputs over [MAX_INPUT] bytes the way
 * the POCO X7 did (INVALID_INPUT_LENGTH), and records the size of every input it is given.
 */
class KeystoreLikeSigner(private val inner: Signer = BcSigner.generate()) : Signer {
    override val publicKey: ByteArray get() = inner.publicKey

    /** The length of every input, in order, including refused ones. */
    val inputs = mutableListOf<Int>()

    /** When true every input is refused, whatever its size. */
    var broken = false

    /** Refuse this many more inputs, whatever their size, then sign again. */
    var refuseNext = 0

    override fun sign(data: ByteArray): ByteArray {
        inputs += data.size
        val refuse = refuseNext > 0
        if (refuse) refuseNext--
        if (broken || refuse || data.size > MAX_INPUT) {
            throw SignatureException("KeyStoreException: Invalid input length (INVALID_INPUT_LENGTH)")
        }
        return inner.sign(data)
    }

    companion object {
        const val MAX_INPUT = 16 * 1024
    }
}
