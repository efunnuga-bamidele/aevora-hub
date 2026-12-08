package org.aevora.agent.device

import android.app.KeyguardManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import org.aevora.agent.guardian.GrantKey
import org.aevora.agent.link.DeviceLock

/** The grant HMAC key: HMAC-SHA256 in the Android Keystore, never exported. */
class KeystoreGrantKey : GrantKey {
    private val key: SecretKey by lazy { load() }

    override fun mac(data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(key)
        doFinal(data)
    }

    private fun load(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as SecretKey?)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KEYSTORE)
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN).build())
        return gen.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "aevora_grant_hmac"
    }
}

/** Unlocked means no keyguard is showing and no PIN, pattern or password is needed. */
class AndroidDeviceLock(private val context: Context) : DeviceLock {
    override fun unlocked(): Boolean {
        val km = context.getSystemService(KeyguardManager::class.java)
        return !km.isKeyguardLocked && !km.isDeviceLocked
    }

    override fun secure(): Boolean = context.getSystemService(KeyguardManager::class.java).isDeviceSecure
}
