package dev.streamdroplet.signin

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class SessionCipher(private val key: () -> SecretKey) {
    fun seal(data: ByteArray, revision: Long): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == IV_BYTES)
        cipher.updateAAD(context(revision))
        return cipher.iv + cipher.doFinal(data)
    }

    fun open(data: ByteArray, revision: Long): ByteArray {
        if (data.size < IV_BYTES + TAG_BITS / 8) throw GeneralSecurityException("Incomplete session")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, data, 0, IV_BYTES))
        cipher.updateAAD(context(revision))
        return cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES)
    }

    private fun context(revision: Long) = "youtube.com/default/v1/$revision".toByteArray()

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val ALIAS = "streamdroplet.youtube.v1"
        private const val PROVIDER = "AndroidKeyStore"

        fun android() = SessionCipher {
            val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
            store.getKey(ALIAS, null) as? SecretKey ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
                init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
                generateKey()
            }
        }
    }
}
