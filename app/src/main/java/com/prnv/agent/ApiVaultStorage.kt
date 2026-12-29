package com.prnv.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.prnv.agent.core.ApiKeySlot
import com.prnv.agent.core.ApiVaultPolicy
import com.prnv.agent.core.VaultProvider
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Private on-device API Vault storage backed by Android Keystore AES-256-GCM encryption
 * (built into Android SDK; zero extra dependencies). Stored inside MODE_PRIVATE prefs with
 * android:allowBackup="false" and backup.xml excluding all sharedpref domains.
 * Never logs API keys, ciphertexts, or decrypted payloads.
 */
class ApiVaultStorage(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val legacyConfig = AgentConfig(appContext)

    @Synchronized
    fun loadSlots(): List<ApiKeySlot> {
        ensureMigrated()
        val encrypted = prefs.getString(KEY_VAULT_CIPHER, null)
        if (!encrypted.isNullOrBlank()) {
            val decrypted = KeystoreCipher.decrypt(encrypted)
            if (decrypted != null) {
                return ApiVaultPolicy.decodeSlots(decrypted)
            }
            // If Keystore key was reset/invalidated by the OS, avoid crashing and return empty slots.
            return ApiVaultPolicy.createEmptySlots()
        }
        val plain = prefs.getString(KEY_VAULT_FALLBACK, null)
        return ApiVaultPolicy.decodeSlots(plain)
    }

    @Synchronized
    fun saveSlots(slots: List<ApiKeySlot>): Boolean {
        val json = ApiVaultPolicy.encodeSlots(slots)
        val encrypted = KeystoreCipher.encrypt(json)
        val editor = prefs.edit().putBoolean(KEY_MIGRATED, true)
        if (encrypted != null) {
            editor.putString(KEY_VAULT_CIPHER, encrypted).remove(KEY_VAULT_FALLBACK)
        } else {
            // Only used if Android Keystore is unavailable on a restricted device.
            editor.putString(KEY_VAULT_FALLBACK, json).remove(KEY_VAULT_CIPHER)
        }
        return editor.commit()
    }

    @Synchronized
    fun updateSlot(
        provider: VaultProvider,
        index: Int,
        apiKey: String? = null,
        model: String? = null,
        enabled: Boolean? = null
    ): List<ApiKeySlot> {
        val updated = ApiVaultPolicy.updateSlot(loadSlots(), provider, index, apiKey, model, enabled)
        saveSlots(updated)
        return updated
    }

    @Synchronized
    fun clearSlot(provider: VaultProvider, index: Int): List<ApiKeySlot> {
        val updated = ApiVaultPolicy.clearSlot(loadSlots(), provider, index)
        saveSlots(updated)
        if (index == 1) {
            when (provider) {
                VaultProvider.GEMINI -> legacyConfig.clearApiKey()
                VaultProvider.GROQ -> legacyConfig.clearGroqApiKey()
                VaultProvider.OPENROUTER -> legacyConfig.clearOpenRouterApiKey()
            }
        }
        return updated
    }

    @Synchronized
    fun applyRuntimeSlotState(updatedSlot: ApiKeySlot) {
        val current = loadSlots()
        val next = current.map { slot ->
            if (slot.slotKey != updatedSlot.slotKey) slot
            else slot.copy(
                cooldownUntilMs = maxOf(slot.cooldownUntilMs, updatedSlot.cooldownUntilMs),
                invalid = slot.invalid || updatedSlot.invalid,
                visionUnsupported = slot.visionUnsupported || updatedSlot.visionUnsupported
            )
        }
        saveSlots(next)
    }

    @Synchronized
    fun hasAnyConfiguredKey(): Boolean = ApiVaultPolicy.hasAnyConfiguredKey(loadSlots())

    @Synchronized
    fun ensureMigrated() {
        if (prefs.getBoolean(KEY_MIGRATED, false)) return
        val migrated = ApiVaultPolicy.migrateFromLegacy(
            geminiKey = legacyConfig.apiKey,
            geminiModel = legacyConfig.model,
            groqKey = legacyConfig.groqApiKey,
            groqModel = legacyConfig.groqModel,
            openRouterKey = legacyConfig.openRouterApiKey,
            openRouterModel = legacyConfig.openRouterModel
        )
        if (saveSlots(migrated)) {
            // Remove plaintext legacy copies once safely migrated into the vault.
            legacyConfig.clearApiKey()
            legacyConfig.clearGroqApiKey()
            legacyConfig.clearOpenRouterApiKey()
        }
    }

    private object KeystoreCipher {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "olentu_api_vault_aes_v1"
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
            val iv = cipher.iv
            val ct = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
            "$ivB64:$ctB64"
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
        private const val PREFS_NAME = "api_vault"
        private const val KEY_MIGRATED = "vault_migrated_v1"
        private const val KEY_VAULT_CIPHER = "vault_cipher_v1"
        private const val KEY_VAULT_FALLBACK = "vault_fallback_v1"
    }
}
