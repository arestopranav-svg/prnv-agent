package com.prnv.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.prnv.agent.core.audit.AuditConstants
import com.prnv.agent.core.audit.AuditReport
import com.prnv.agent.core.audit.AuditReportCodec
import com.prnv.agent.core.audit.AuditResumeState
import com.prnv.agent.core.audit.CheckpointCodec
import com.prnv.agent.core.audit.MorningQueueItem
import com.prnv.agent.core.audit.MorningQueueStatus
import com.prnv.agent.core.audit.NightEnvelope
import com.prnv.agent.core.audit.PermissionTier
import com.prnv.agent.core.audit.ProgramProfile
import com.prnv.agent.core.audit.ScopeEntry
import com.prnv.agent.core.audit.ScopeGate
import com.prnv.agent.core.audit.ShopifyTestCredentials
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * On-device private storage for OLENTU Scope-Audit Engine.
 * - ProgramProfile in MODE_PRIVATE SharedPreferences (no approvals persisted).
 * - ShopifyTestCredentials encrypted with its OWN Android Keystore AES-256-GCM key alias
 *   (`olentu_shopify_test_creds_aes_v1`), strictly separate from ApiVaultStorage.
 * - Bounded report storage under filesDir/scope_audit_reports/ (max 20, atomic write, redacted).
 * - Resume state stores completed module names + redacted findings only (NO approvals/creds/cookies).
 */
class ScopeAuditStorage(context: Context) {
    private val appContext = context.applicationContext
    private val profilePrefs = appContext.getSharedPreferences(PROFILE_PREFS, Context.MODE_PRIVATE)
    private val shopifyPrefs = appContext.getSharedPreferences(SHOPIFY_PREFS, Context.MODE_PRIVATE)
    private val resumePrefs = appContext.getSharedPreferences(RESUME_PREFS, Context.MODE_PRIVATE)
    private val envelopePrefs = appContext.getSharedPreferences(ENVELOPE_PREFS, Context.MODE_PRIVATE)
    private val queuePrefs = appContext.getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE)
    private val reportsDir = File(appContext.filesDir, REPORTS_DIR_NAME).apply { mkdirs() }
    private val checkpointFile = File(appContext.filesDir, CHECKPOINT_FILE_NAME)

    @Synchronized
    fun loadProfile(): ProgramProfile {
        val raw = profilePrefs.getString(KEY_PROFILE_JSON, null) ?: return ProgramProfile()
        return runCatching {
            val o = JSONObject(raw)
            val domains = jsonArrayToList(o.optJSONArray("inScopeDomains"))
            val parsedEntries = o.optJSONArray("scopeEntries")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val eo = arr.optJSONObject(i) ?: return@mapNotNull null
                    val pat = eo.optString("pattern").trim()
                    if (pat.isEmpty()) null else ScopeEntry(pat, eo.optBoolean("includeApex", true))
                }
            }.orEmpty()
            val effectiveDomains = if (domains.isNotEmpty()) domains else parsedEntries.map { it.pattern }
            val effectiveEntries = if (parsedEntries.isNotEmpty()) parsedEntries else effectiveDomains.map { ScopeEntry(it, true) }
            ProgramProfile(
                programName = o.optString("programName"),
                platformUsername = o.optString("platformUsername"),
                targetUrl = o.optString("targetUrl"),
                inScopeDomains = effectiveDomains,
                excludedDomains = jsonArrayToList(o.optJSONArray("excludedDomains")),
                allowedPorts = o.optJSONArray("allowedPorts")?.let { arr ->
                    (0 until arr.length()).map { arr.optInt(it) }.filter { it in 1..65535 }
                }?.ifEmpty { listOf(80, 443) } ?: listOf(80, 443),
                allowListedPrivateTargets = o.optBoolean("allowListedPrivateTargets", false),
                automationRulesText = o.optString("automationRulesText"),
                rewardInfoText = o.optString("rewardInfoText"),
                minRequestIntervalMs = o.optLong("minRequestIntervalMs", AuditConstants.DEFAULT_RATE_LIMIT_MS),
                maxRequestsPerRun = o.optInt("maxRequestsPerRun", AuditConstants.DEFAULT_MAX_REQUESTS_PER_RUN),
                authorizedByUser = o.optBoolean("authorizedByUser", false),
                shopifyModeEnabled = o.optBoolean("shopifyModeEnabled", false),
                scopeEntries = effectiveEntries,
                redirectApprovedHosts = jsonArrayToList(o.optJSONArray("redirectApprovedHosts")),
                shopifyCheckoutHosts = jsonArrayToList(o.optJSONArray("shopifyCheckoutHosts")),
                profileVersion = o.optInt("profileVersion", 1).coerceAtLeast(1),
                maxParallelChecks = o.optInt("maxParallelChecks", AuditConstants.DEFAULT_MAX_PARALLEL_CHECKS)
                    .coerceIn(1, AuditConstants.MAX_PARALLEL_CHECKS),
                moduleStuckTimeoutMs = o.optLong("moduleStuckTimeoutMs", AuditConstants.DEFAULT_MODULE_STUCK_TIMEOUT_MS)
            )
        }.getOrDefault(ProgramProfile())
    }

    @Synchronized
    fun saveProfile(profile: ProgramProfile): Boolean {
        val previous = loadProfile()
        val prevDigestNoVer = previous.copy(profileVersion = 1).profileDigest()
        val nextDigestNoVer = profile.copy(profileVersion = 1).profileDigest()
        val changed = prevDigestNoVer != nextDigestNoVer
        val newVersion = if (changed) previous.profileVersion + 1 else previous.profileVersion
        val normalizedEntries = profile.effectiveScopeEntries()
        val entriesJson = JSONArray(normalizedEntries.map { e ->
            JSONObject().put("pattern", e.pattern).put("includeApex", e.includeApex)
        })
        val o = JSONObject()
            .put("programName", profile.programName.trim().take(120))
            .put("platformUsername", profile.platformUsername.trim().take(80))
            .put("targetUrl", profile.targetUrl.trim().take(300))
            .put("inScopeDomains", JSONArray(normalizedEntries.map { it.pattern }))
            .put("scopeEntries", entriesJson)
            .put("excludedDomains", JSONArray(profile.excludedDomains.map { it.trim() }.filter { it.isNotEmpty() }))
            .put("redirectApprovedHosts", JSONArray(profile.redirectApprovedHosts.map { it.trim() }.filter { it.isNotEmpty() }))
            .put("shopifyCheckoutHosts", JSONArray(profile.shopifyCheckoutHosts.map { it.trim() }.filter { it.isNotEmpty() }))
            .put("allowedPorts", JSONArray(profile.allowedPorts.filter { it in 1..65535 }.ifEmpty { listOf(80, 443) }))
            .put("allowListedPrivateTargets", profile.allowListedPrivateTargets)
            .put("automationRulesText", profile.automationRulesText.trim().take(1_200))
            .put("rewardInfoText", profile.rewardInfoText.trim().take(600))
            .put("minRequestIntervalMs", profile.effectiveIntervalMs())
            .put("maxRequestsPerRun", profile.effectiveMaxRequests())
            .put("authorizedByUser", profile.authorizedByUser)
            .put("shopifyModeEnabled", profile.shopifyModeEnabled)
            .put("profileVersion", newVersion)
            .put("maxParallelChecks", profile.effectiveMaxParallelChecks())
            .put("moduleStuckTimeoutMs", profile.effectiveModuleStuckTimeoutMs())
        val saved = profilePrefs.edit().putString(KEY_PROFILE_JSON, o.toString()).commit()
        if (saved && changed) {
            // Any profile change immediately cancels any active Night Envelope.
            cancelNightEnvelope()
        }
        if (saved && profile.programName.isNotBlank()) {
            saveProfileToLibrary(profile.copy(profileVersion = newVersion))
        }
        return saved
    }

    /** Returns all saved program profiles for Night Duty queue selection (auto-seeds current profile). */
    @Synchronized
    fun loadSavedProfiles(): List<ProgramProfile> {
        val raw = profilePrefs.getString(KEY_PROFILES_LIST_JSON, null)
        val parsed = if (!raw.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { com.prnv.agent.core.audit.NightDutyCodec.decodeProfile(it) }
                }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        if (parsed.isNotEmpty()) return parsed
        val single = loadProfile()
        return if (single.programName.isNotBlank() || single.targetUrl.isNotBlank()) listOf(single) else emptyList()
    }

    @Synchronized
    fun saveProfileToLibrary(profile: ProgramProfile): Boolean {
        val nameKey = profile.programName.trim().lowercase()
        if (nameKey.isEmpty()) return false
        val list = loadSavedProfiles().toMutableList()
        val idx = list.indexOfFirst { it.programName.trim().lowercase() == nameKey }
        if (idx >= 0) {
            val prev = list[idx]
            val changed = prev.copy(profileVersion = 1).profileDigest() != profile.copy(profileVersion = 1).profileDigest()
            val ver = if (changed) maxOf(prev.profileVersion + 1, profile.profileVersion) else maxOf(prev.profileVersion, profile.profileVersion)
            list[idx] = profile.copy(profileVersion = ver)
        } else {
            list.add(profile)
        }
        val arr = JSONArray(list.take(30).map { com.prnv.agent.core.audit.NightDutyCodec.encodeProfile(it) })
        return profilePrefs.edit().putString(KEY_PROFILES_LIST_JSON, arr.toString()).commit()
    }

    @Synchronized
    fun deleteProfileFromLibrary(programName: String): Boolean {
        val key = programName.trim().lowercase()
        val next = loadSavedProfiles().filterNot { it.programName.trim().lowercase() == key }
        val arr = JSONArray(next.map { com.prnv.agent.core.audit.NightDutyCodec.encodeProfile(it) })
        return profilePrefs.edit().putString(KEY_PROFILES_LIST_JSON, arr.toString()).commit()
    }

    /** Loads Shopify test credentials encrypted under its own Keystore alias (never API Vault). */
    @Synchronized
    fun loadShopifyCredentials(): ShopifyTestCredentials {
        val encrypted = shopifyPrefs.getString(KEY_SHOPIFY_CIPHER, null)
        val raw = if (!encrypted.isNullOrBlank()) {
            ShopifyKeystoreCipher.decrypt(encrypted) ?: return ShopifyTestCredentials()
        } else {
            return ShopifyTestCredentials()
        }
        return runCatching {
            val o = JSONObject(raw)
            ShopifyTestCredentials(
                storeADomain = o.optString("storeADomain"),
                storeAClientId = o.optString("storeAClientId"),
                storeAClientSecret = o.optString("storeAClientSecret"),
                storeBEnabled = o.optBoolean("storeBEnabled", false),
                storeBDomain = o.optString("storeBDomain"),
                apiVersion = o.optString("apiVersion", AuditConstants.DEFAULT_SHOPIFY_API_VERSION),
                expectedScopes = jsonArrayToList(o.optJSONArray("expectedScopes")),
                oldApiVersions = jsonArrayToList(o.optJSONArray("oldApiVersions")).ifEmpty { listOf("2024-04", "2024-10") },
                ownTestStoreConfirmed = o.optBoolean("ownTestStoreConfirmed", false)
            )
        }.getOrDefault(ShopifyTestCredentials())
    }

    /**
     * Encrypts and stores Shopify test credentials with Android Keystore AES-256-GCM.
     * Refuses plaintext fallback so secrets are never persisted unencrypted.
     */
    @Synchronized
    fun saveShopifyCredentials(creds: ShopifyTestCredentials): Boolean {
        val o = JSONObject()
            .put("storeADomain", creds.storeADomain.trim())
            .put("storeAClientId", creds.storeAClientId.trim())
            .put("storeAClientSecret", creds.storeAClientSecret.trim())
            .put("storeBEnabled", creds.storeBEnabled)
            .put("storeBDomain", creds.storeBDomain.trim())
            .put("apiVersion", creds.apiVersion.trim().ifEmpty { AuditConstants.DEFAULT_SHOPIFY_API_VERSION })
            .put("expectedScopes", JSONArray(creds.expectedScopes.map { it.trim() }.filter { it.isNotEmpty() }))
            .put("oldApiVersions", JSONArray(creds.oldApiVersions.map { it.trim() }.filter { it.isNotEmpty() }))
            .put("ownTestStoreConfirmed", creds.ownTestStoreConfirmed)
        val encrypted = ShopifyKeystoreCipher.encrypt(o.toString()) ?: return false
        return shopifyPrefs.edit().putString(KEY_SHOPIFY_CIPHER, encrypted).commit()
    }

    @Synchronized
    fun clearShopifyCredentials(): Boolean =
        shopifyPrefs.edit().remove(KEY_SHOPIFY_CIPHER).commit()

    /**
     * Loads the latest checkpoint atomically. If corrupt, deletes it safely and returns
     * [CheckpointCodec.DecodeResult.Corrupt] with a user-facing message.
     */
    @Synchronized
    fun loadCheckpointResult(): CheckpointCodec.DecodeResult {
        val raw = if (checkpointFile.exists()) {
            runCatching { checkpointFile.readText(Charsets.UTF_8) }.getOrNull()
        } else {
            resumePrefs.getString(KEY_RESUME_JSON, null)
        }
        val res = CheckpointCodec.decodeWithStatus(raw)
        if (res is CheckpointCodec.DecodeResult.Corrupt) {
            runCatching { checkpointFile.delete() }
            resumePrefs.edit().remove(KEY_RESUME_JSON).commit()
        }
        return res
    }

    @Synchronized
    fun loadResumeState(): AuditResumeState? =
        (loadCheckpointResult() as? CheckpointCodec.DecodeResult.Ok)?.state

    @Synchronized
    fun saveResumeState(state: AuditResumeState?, extraSecrets: List<String> = emptyList()): Boolean {
        return if (state == null) {
            runCatching { checkpointFile.delete() }
            resumePrefs.edit().remove(KEY_RESUME_JSON).commit()
        } else {
            val encoded = CheckpointCodec.encode(state, extraSecrets)
            val tmpFile = File(appContext.filesDir, "$CHECKPOINT_FILE_NAME.tmp")
            val fileOk = runCatching {
                tmpFile.writeText(encoded, Charsets.UTF_8)
                if (!tmpFile.renameTo(checkpointFile)) {
                    tmpFile.copyTo(checkpointFile, overwrite = true)
                    tmpFile.delete()
                }
                true
            }.getOrElse {
                runCatching { tmpFile.delete() }
                false
            }
            val prefOk = resumePrefs.edit().putString(KEY_RESUME_JSON, encoded).commit()
            fileOk || prefOk
        }
    }

    @Synchronized
    fun loadNightEnvelope(): NightEnvelope? {
        val raw = envelopePrefs.getString(KEY_ENVELOPE_JSON, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            NightEnvelope(
                id = o.optString("id"),
                programName = o.optString("programName"),
                profileDigest = o.optString("profileDigest"),
                allowedScopeSubset = jsonArrayToList(o.optJSONArray("allowedScopeSubset")),
                maxRequests = o.optInt("maxRequests", AuditConstants.DEFAULT_MAX_REQUESTS_PER_RUN),
                startTimeMs = o.optLong("startTimeMs", 0L),
                endTimeMs = o.optLong("endTimeMs", 0L),
                confirmedByUser = o.optBoolean("confirmedByUser", false),
                cancelled = o.optBoolean("cancelled", false)
            )
        }.getOrNull()
    }

    @Synchronized
    fun saveNightEnvelope(envelope: NightEnvelope?): Boolean {
        if (envelope == null) return envelopePrefs.edit().remove(KEY_ENVELOPE_JSON).commit()
        val o = JSONObject()
            .put("id", envelope.id)
            .put("programName", envelope.programName)
            .put("profileDigest", envelope.profileDigest)
            .put("allowedScopeSubset", JSONArray(envelope.allowedScopeSubset))
            .put("maxRequests", envelope.maxRequests)
            .put("startTimeMs", envelope.startTimeMs)
            .put("endTimeMs", envelope.endTimeMs)
            .put("confirmedByUser", envelope.confirmedByUser)
            .put("cancelled", envelope.cancelled)
        return envelopePrefs.edit().putString(KEY_ENVELOPE_JSON, o.toString()).commit()
    }

    @Synchronized
    fun cancelNightEnvelope(): Boolean {
        val cur = loadNightEnvelope() ?: return true
        return saveNightEnvelope(cur.copy(cancelled = true))
    }

    @Synchronized
    fun loadMorningQueue(): List<MorningQueueItem> {
        val raw = queuePrefs.getString(KEY_QUEUE_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until minOf(arr.length(), AuditConstants.MAX_MORNING_QUEUE_ITEMS)).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                MorningQueueItem(
                    id = o.optString("id"),
                    programName = o.optString("programName"),
                    profileDigest = o.optString("profileDigest"),
                    module = o.optString("module"),
                    target = o.optString("target"),
                    tier = runCatching { PermissionTier.valueOf(o.optString("tier")) }.getOrDefault(PermissionTier.CRITICAL),
                    reason = o.optString("reason"),
                    createdAtMs = o.optLong("createdAtMs", 0L),
                    status = runCatching { MorningQueueStatus.valueOf(o.optString("status")) }.getOrDefault(MorningQueueStatus.PENDING),
                    resolutionNote = o.optString("resolutionNote")
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun addMorningQueueItem(item: MorningQueueItem): Boolean {
        val list = loadMorningQueue().toMutableList()
        if (list.any { it.module == item.module && it.target == item.target && it.status == MorningQueueStatus.PENDING }) {
            return true
        }
        list.add(0, item)
        return persistMorningQueue(list.take(AuditConstants.MAX_MORNING_QUEUE_ITEMS))
    }

    /**
     * Approves a pending morning-queue item ONLY after rechecking scope against the current profile.
     * Waiting never auto-approves any item.
     */
    @Synchronized
    fun approveMorningQueueItem(itemId: String, profile: ProgramProfile): MorningQueueItem? {
        val list = loadMorningQueue().toMutableList()
        val idx = list.indexOfFirst { it.id == itemId }
        if (idx < 0) return null
        val cur = list[idx]
        val gate = ScopeGate(profile)
        val updated = when (val d = gate.checkUrl(cur.target)) {
            is ScopeGate.Decision.Allowed -> cur.copy(
                status = MorningQueueStatus.APPROVED,
                resolutionNote = "Approved by user after scope recheck."
            )
            is ScopeGate.Decision.Blocked -> cur.copy(
                status = MorningQueueStatus.BLOCKED_SCOPE,
                resolutionNote = "Scope recheck blocked: ${d.reason}"
            )
        }
        list[idx] = updated
        persistMorningQueue(list)
        return updated
    }

    @Synchronized
    fun dismissMorningQueueItem(itemId: String): Boolean {
        val list = loadMorningQueue().filterNot { it.id == itemId }
        return persistMorningQueue(list)
    }

    private fun persistMorningQueue(items: List<MorningQueueItem>): Boolean {
        val arr = JSONArray(items.map { item ->
            JSONObject()
                .put("id", item.id)
                .put("programName", item.programName)
                .put("profileDigest", item.profileDigest)
                .put("module", item.module)
                .put("target", item.target)
                .put("tier", item.tier.name)
                .put("reason", item.reason)
                .put("createdAtMs", item.createdAtMs)
                .put("status", item.status.name)
                .put("resolutionNote", item.resolutionNote)
        })
        return queuePrefs.edit().putString(KEY_QUEUE_JSON, arr.toString()).commit()
    }

    @Synchronized
    fun saveReport(report: AuditReport, extraSecrets: List<String> = emptyList()): Boolean {
        val safeId = report.reportId.replace(Regex("""[^A-Za-z0-9_\-]"""), "_").take(48).ifEmpty { "rep_${System.currentTimeMillis()}" }
        val targetFile = File(reportsDir, "$safeId.json")
        val tmpFile = File(reportsDir, "$safeId.json.tmp")
        val json = AuditReportCodec.toJson(report, extraSecrets).toString(2)
        val ok = runCatching {
            tmpFile.writeText(json, Charsets.UTF_8)
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            true
        }.getOrElse {
            runCatching { tmpFile.delete() }
            false
        }
        pruneOldReports()
        return ok
    }

    @Synchronized
    fun listReports(): List<AuditReport> {
        val files = reportsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
        return files
            .mapNotNull { file -> runCatching { AuditReportCodec.fromJson(file.readText(Charsets.UTF_8)) }.getOrNull() }
            .sortedByDescending { it.createdAtMs }
            .take(AuditConstants.MAX_SAVED_REPORTS)
    }

    @Synchronized
    fun deleteReport(reportId: String): Boolean {
        val safeId = reportId.replace(Regex("""[^A-Za-z0-9_\-]"""), "_")
        val f = File(reportsDir, "$safeId.json")
        return if (f.exists()) f.delete() else false
    }

    private fun pruneOldReports() {
        val files = reportsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
        if (files.size <= AuditConstants.MAX_SAVED_REPORTS) return
        files
            .sortedByDescending { it.lastModified() }
            .drop(AuditConstants.MAX_SAVED_REPORTS)
            .forEach { runCatching { it.delete() } }
    }

    private fun jsonArrayToList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { s -> s.isNotEmpty() } }
    }

    private object ShopifyKeystoreCipher {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "olentu_shopify_test_creds_aes_v1"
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
        private const val PROFILE_PREFS = "scope_audit_profile"
        private const val SHOPIFY_PREFS = "scope_audit_shopify_creds"
        private const val RESUME_PREFS = "scope_audit_resume"
        private const val ENVELOPE_PREFS = "scope_audit_night_envelope"
        private const val QUEUE_PREFS = "scope_audit_morning_queue"
        private const val REPORTS_DIR_NAME = "scope_audit_reports"
        private const val CHECKPOINT_FILE_NAME = "scope_audit_checkpoint.json"
        private const val KEY_PROFILE_JSON = "profile_v1"
        private const val KEY_PROFILES_LIST_JSON = "profiles_list_v1"
        private const val KEY_SHOPIFY_CIPHER = "shopify_creds_cipher_v1"
        private const val KEY_RESUME_JSON = "resume_v1"
        private const val KEY_ENVELOPE_JSON = "envelope_v1"
        private const val KEY_QUEUE_JSON = "queue_v1"
    }
}
