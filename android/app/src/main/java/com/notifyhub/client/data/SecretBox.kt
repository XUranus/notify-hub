package com.notifyhub.client.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM sealing for the credential fields stored in SharedPreferences
 * (account password, JWT). The key lives in AndroidKeyStore and is non-exportable, so a
 * copied or cloud-restored prefs file is no longer sufficient to read the credentials on
 * another device.
 *
 * Sealed values are stored as `enc1:` + Base64(iv || ciphertext). Anything without the prefix
 * is legacy plaintext from before this existed and passes through unchanged, which makes the
 * migration one-way and lossless: ConfigStore re-seals legacy values on the first load and on
 * every subsequent write.
 */
object SecretBox {
    private const val TAG = "SecretBox"
    private const val KEY_ALIAS = "notifyhub_config"
    private const val PREFIX = "enc1:"
    private const val IV_LEN_BYTES = 12
    private const val GCM_TAG_BITS = 128

    fun isSealed(value: String): Boolean = value.startsWith(PREFIX)

    /**
     * Encrypt [plain]. Returns null when the Keystore is unusable on this device — the caller
     * falls back to storing the value unencrypted so notifications keep working, and logs the
     * cause.
     */
    fun seal(plain: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val blob = ByteArray(iv.size + ct.size)
        iv.copyInto(blob, 0)
        ct.copyInto(blob, iv.size)
        PREFIX + Base64.encodeToString(blob, Base64.NO_WRAP)
    } catch (e: Exception) {
        AppLogger.e(TAG, "Keystore seal failed", e)
        null
    }

    /**
     * Decrypt a value produced by [seal]. Returns null when it cannot be decrypted — e.g. prefs
     * restored onto a different device, where the Keystore key does not exist. The caller treats
     * that as "no stored credential", the same state as a fresh install, so the login flow
     * recovers instead of looping on a broken token.
     */
    fun unseal(value: String): String? = try {
        val blob = Base64.decode(value.removePrefix(PREFIX), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(GCM_TAG_BITS, blob, 0, IV_LEN_BYTES)
        )
        String(cipher.doFinal(blob, IV_LEN_BYTES, blob.size - IV_LEN_BYTES), Charsets.UTF_8)
    } catch (e: Exception) {
        AppLogger.e(TAG, "Keystore unseal failed", e)
        null
    }

    // Key creation is serialized: two threads racing would each generate a key and the second
    // would replace the first, silently destroying every value sealed with it in between.
    private val keyLock = Any()

    private fun key(): SecretKey = synchronized(keyLock) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        generator.generateKey()
    }
}
