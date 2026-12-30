package com.prnv.agent.bridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.prnv.agent.core.audit.LinuxBridgeConstants
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore-backed storage for the OLENTU Linux Bridge shared token.
 * - Uses its OWN AES-256-GCM Keystore key alias (`olentu_linux_bridge_token_aes_v1`),
 *   strictly separate from API Vault and Shopify credentials.
 * - NO plaintext fallback: if Android Keystore is unavailable, saving fails closed.
 * - Never logs the token, ciphertext, or decrypted value.
 */
class BridgeTokenStorage(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun loadToken(): String? {
        val enc = prefs.getString(KEY_TOKEN_CIPHER, null) ?: return null
        if (enc.isBlank()) return null
        val dec = BridgeKeystoreCipher.decrypt(enc) ?: return null
        return dec.trim().takeIf { it.length >= LinuxBridgeConstants.MIN_TOKEN_LENGTH }
    }

    @Synchronized
    fun saveToken(rawToken: String): Boolean {
        val trimmed = rawToken.trim()
        if (trimmed.length < LinuxBridgeConstants.MIN_TOKEN_LENGTH) return false
        if (trimmed.contains('\n') || trimmed.contains('\r')) return false
        val enc = BridgeKeystoreCipher.encrypt(trimmed) ?: return false
        return prefs.edit()
            .putString(KEY_TOKEN_CIPHER, enc)
            .commit()
    }

    @Synchronized
    fun clearToken(): Boolean = prefs.edit()
        .remove(KEY_TOKEN_CIPHER)
        .commit()

    @Synchronized
    fun hasToken(): Boolean = loadToken() != null

    /** Non-sensitive summary safe for UI display (never reveals characters of the token). */
    @Synchronized
    fun maskedSummary(): String {
        val tok = loadToken() ?: return "Not configured"
        return "Configured (Keystore AES-256-GCM, ${tok.length} chars)"
    }

    @Synchronized
    fun loadPort(): Int = prefs.getInt(KEY_PORT, LinuxBridgeConstants.DEFAULT_PORT)
        .coerceIn(1024, 65535)

    @Synchronized
    fun savePort(port: Int): Boolean {
        if (port !in 1024..65535) return false
        return prefs.edit().putInt(KEY_PORT, port).commit()
    }

    private object BridgeKeystoreCipher {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "olentu_linux_bridge_token_aes_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128

        private fun getOrCreateKey(): SecretKey? = try {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            gen.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            gen.generateKey()
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }

        fun encrypt(plainText: String): String? = try {
            val key = getOrCreateKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val ct = Base64.encodeToString(cipher.doFinal(plainText.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            "$iv:$ct"
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }

        fun decrypt(encoded: String): String? = try {
            val parts = encoded.split(':')
            if (parts.size != 2) return null
            val key = getOrCreateKey() ?: return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    companion object {
        private const val PREFS_NAME = "linux_bridge"
        private const val KEY_TOKEN_CIPHER = "bridge_token_cipher_v1"
        private const val KEY_PORT = "bridge_port_v1"
    }
}
