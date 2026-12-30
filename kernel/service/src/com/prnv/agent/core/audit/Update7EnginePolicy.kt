package com.prnv.agent.core.audit

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Update 7 policy primitives:
 * - Code-only [PermissionTierClassifier] (never AI; unknown = CRITICAL)
 * - [BossApprovalInterface] + [DefaultDenyBoss] (NO Meta AI connection; cannot widen limits/scope)
 * - [NightEnvelopeValidator] (strict profile digest, time window, budget, subset scope)
 * - [StuckDetector] (pauses while waiting on rate limit, quota/429, or user approval)
 * - [CheckpointCodec] (atomic schema-validated encoding with corrupt detection & redaction)
 */
object PermissionTierClassifier {
    private val normalModules = setOf(
        "https_redirect",
        "security_headers",
        "cookie_flags",
        "tls_certificate",
        "server_disclosure",
        "security_txt",
        "robots_txt",
        "sitemap_xml",
        "cache_headers",
        "csp_analysis",
        "clickjacking",
        "redirect_chain",
        "mixed_content",
        "well_known_endpoints"
    )

    private val majorModules = setOf(
        "cors_policy",
        "http_options",
        "exposed_files",
        "source_maps",
        "js_secret_scan"
    )

    private val criticalModules = setOf(
        "shopify_read_only_pipeline"
    )

    /** Pure code classification. Any unknown module is ALWAYS [PermissionTier.CRITICAL]. */
    fun classify(moduleName: String, kind: AuditModuleKind = AuditModuleKind.WEB_CHECK): PermissionTier {
        if (kind == AuditModuleKind.SHOPIFY_READ_ONLY) return PermissionTier.CRITICAL
        val clean = moduleName.trim().lowercase(Locale.US)
        return when {
            clean in criticalModules -> PermissionTier.CRITICAL
            clean in majorModules -> PermissionTier.MAJOR
            clean in normalModules -> PermissionTier.NORMAL
            else -> PermissionTier.CRITICAL
        }
    }

    fun isParallelSafe(entry: PlanEntry): Boolean =
        entry.kind == AuditModuleKind.WEB_CHECK &&
            entry.requestTypes.none { it.contains("POST", ignoreCase = true) }
}

/**
 * Boundary interface for future Boss approval integration (e.g., Meta AI).
 * Deliberately has NO ability to change permission tiers, scope, budgets, or Night Envelopes.
 */
interface BossApprovalInterface {
    fun evaluateMajor(entry: PlanEntry, profileProgramName: String, planDigest: String): BossDecision
}

/** Default Update 7 Boss implementation: always denies and queues for morning review. */
object DefaultDenyBoss : BossApprovalInterface {
    override fun evaluateMajor(entry: PlanEntry, profileProgramName: String, planDigest: String): BossDecision =
        BossDecision.DENY_AND_QUEUE
}

object NightEnvelopeValidator {
    sealed class ValidationResult {
        data class Valid(val envelope: NightEnvelope) : ValidationResult()
        data class Invalid(val reason: String) : ValidationResult()
    }

    fun validate(
        envelope: NightEnvelope?,
        profile: ProgramProfile,
        nowMs: Long,
        requestsUsed: Int
    ): ValidationResult {
        if (envelope == null) return ValidationResult.Invalid("No Night Envelope configured.")
        if (!envelope.confirmedByUser) return ValidationResult.Invalid("Night Envelope was not confirmed by the user.")
        if (envelope.cancelled) return ValidationResult.Invalid("Night Envelope was cancelled.")
        if (envelope.programName.trim() != profile.programName.trim()) {
            return ValidationResult.Invalid("Night Envelope belongs to a different program.")
        }
        val currentDigest = profile.profileDigest()
        if (envelope.profileDigest.isBlank() || envelope.profileDigest != currentDigest) {
            return ValidationResult.Invalid("Program profile changed; Night Envelope is cancelled/invalid.")
        }
        if (envelope.startTimeMs <= 0L || envelope.endTimeMs <= envelope.startTimeMs) {
            return ValidationResult.Invalid("Night Envelope time window is invalid.")
        }
        if (nowMs < envelope.startTimeMs) {
            return ValidationResult.Invalid("Current time is before the Night Envelope start window.")
        }
        if (nowMs > envelope.endTimeMs) {
            return ValidationResult.Invalid("Night Envelope has expired (outside time window).")
        }
        val effectiveBudget = envelope.maxRequests.coerceAtMost(profile.effectiveMaxRequests())
        if (effectiveBudget <= 0) {
            return ValidationResult.Invalid("Night Envelope request budget must be positive.")
        }
        if (requestsUsed >= effectiveBudget) {
            return ValidationResult.Invalid("Night Envelope request budget reached ($effectiveBudget).")
        }
        if (envelope.allowedScopeSubset.isEmpty()) {
            return ValidationResult.Invalid("Night Envelope scope subset is empty.")
        }
        val gate = ScopeGate(profile)
        for (rawSubset in envelope.allowedScopeSubset) {
            val clean = ScopeGate.normalizePattern(rawSubset)
                ?: return ValidationResult.Invalid("Night Envelope contains invalid scope entry '$rawSubset'.")
            if (ScopeGate.isOverlyBroadWildcard(clean)) {
                return ValidationResult.Invalid("Night Envelope rejects overly broad wildcard '$rawSubset'.")
            }
            if (!isSubsetEntryAllowedByProfile(clean, gate, profile)) {
                return ValidationResult.Invalid("Night Envelope entry '$rawSubset' widens beyond the program profile scope.")
            }
        }
        return ValidationResult.Valid(envelope.copy(maxRequests = effectiveBudget))
    }

    private fun isSubsetEntryAllowedByProfile(
        normalizedSubsetPattern: String,
        profileGate: ScopeGate,
        profile: ProgramProfile
    ): Boolean {
        val sampleHost = if (normalizedSubsetPattern.startsWith("*.")) {
            "sub.${normalizedSubsetPattern.substring(2)}"
        } else {
            normalizedSubsetPattern
        }
        val allowed = profileGate.checkHost(sampleHost, scheme = "https", port = 443)
        if (allowed !is ScopeGate.Decision.Allowed) return false
        if (normalizedSubsetPattern.startsWith("*.")) {
            val base = normalizedSubsetPattern.substring(2)
            // Must be covered by a wildcard in profile whose apex/base covers base.
            return profile.effectiveScopeEntries().any { entry ->
                val ep = ScopeGate.normalizePattern(entry.pattern) ?: return@any false
                ep.startsWith("*.") && run {
                    val eb = ep.substring(2)
                    base == eb || base.endsWith(".$eb")
                }
            }
        }
        return true
    }
}

/**
 * Tracks active progress for a single audit module attempt.
 * Time spent waiting on rate limiting, 429 quota backoff, or user approval is explicitly
 * excluded so legitimate waits are NEVER treated as stuck.
 */
class StuckDetector(
    private val clock: AuditClock,
    private val timeoutMs: Long
) {
    private var lastProgressMs: Long = clock.nowMs()
    private var waitStartMs: Long? = null
    private var activeWaitDepth: Int = 0

    @Synchronized
    fun recordProgress(nowMs: Long = clock.nowMs()) {
        if (activeWaitDepth == 0) {
            lastProgressMs = nowMs
        } else {
            waitStartMs = nowMs
            lastProgressMs = nowMs
        }
    }

    @Synchronized
    fun beginWait(nowMs: Long = clock.nowMs()) {
        if (activeWaitDepth == 0) {
            waitStartMs = nowMs
        }
        activeWaitDepth++
    }

    @Synchronized
    fun endWait(nowMs: Long = clock.nowMs()) {
        if (activeWaitDepth <= 0) return
        activeWaitDepth--
        if (activeWaitDepth == 0) {
            val started = waitStartMs
            waitStartMs = null
            if (started != null && nowMs > started) {
                lastProgressMs += (nowMs - started)
            }
        }
    }

    @Synchronized
    fun isWaiting(): Boolean = activeWaitDepth > 0

    @Synchronized
    fun activeElapsedMs(nowMs: Long = clock.nowMs()): Long {
        if (activeWaitDepth > 0) {
            val started = waitStartMs ?: nowMs
            return (started - lastProgressMs).coerceAtLeast(0L)
        }
        return (nowMs - lastProgressMs).coerceAtLeast(0L)
    }

    @Synchronized
    fun isStuck(nowMs: Long = clock.nowMs()): Boolean =
        activeWaitDepth == 0 && activeElapsedMs(nowMs) >= timeoutMs
}

/**
 * Strict, sanitized JSON codec for atomic checkpoints (never persists tokens, cookies, or raw bodies).
 */
object CheckpointCodec {
    sealed class DecodeResult {
        data object Missing : DecodeResult()
        data class Ok(val state: AuditResumeState) : DecodeResult()
        data class Corrupt(val message: String) : DecodeResult()
    }

    fun encode(state: AuditResumeState, extraSecrets: List<String> = emptyList()): String {
        val findingsArr = JSONArray(
            state.findings.take(AuditConstants.MAX_FINDINGS_PER_REPORT).map {
                val f = ScopeAuditRedactor.sanitizeFinding(it, extraSecrets)
                JSONObject()
                    .put("targetDomain", f.targetDomain)
                    .put("checkName", f.checkName)
                    .put("status", f.status.name)
                    .put("evidence", f.evidence)
                    .put("timestampMs", f.timestampMs)
                    .put("category", f.category)
                    .put("severity", f.severity.name)
                    .put("confidence", f.confidence.name)
                    .put("falsePositiveNote", f.falsePositiveNote)
            }
        )
        val skippedObj = JSONObject()
        state.skippedModules.forEach { (mod, reason) ->
            skippedObj.put(mod, ScopeAuditRedactor.redact(reason, extraSecrets, 200))
        }
        val metaObj = JSONObject()
        state.sanitizedCachedMeta.forEach { (k, v) ->
            val lk = k.lowercase(Locale.US)
            if (!lk.contains("cookie") && !lk.contains("token") && !lk.contains("auth") && !lk.contains("secret")) {
                metaObj.put(k, ScopeAuditRedactor.redact(v, extraSecrets, 160))
            }
        }
        val ledgerArr = JSONArray(
            state.requestLedger.takeLast(AuditConstants.MAX_REQUEST_LEDGER_ENTRIES).map { e ->
                JSONObject()
                    .put("method", e.method)
                    .put("safeUrl", ScopeAuditRedactor.safeUrlForLog(e.safeUrl))
                    .put("statusCode", e.statusCode)
                    .put("cached", e.cached)
                    .put("timestampMs", e.timestampMs)
            }
        )
        val rlObj = state.rateLimitSnapshot?.let {
            JSONObject()
                .put("lastRequestAtMs", it.lastRequestAtMs)
                .put("backoffUntilMs", it.backoffUntilMs)
        }
        return JSONObject()
            .put("schemaVersion", AuditConstants.CHECKPOINT_SCHEMA_VERSION)
            .put("runId", state.runId)
            .put("programName", ScopeAuditRedactor.redact(state.programName, extraSecrets, 80))
            .put("targetUrl", ScopeAuditRedactor.safeUrlForLog(state.targetUrl))
            .put("targetDomain", ScopeAuditRedactor.redact(state.targetDomain, extraSecrets, 128))
            .put("planDigest", state.planDigest)
            .put("profileDigest", state.profileDigest)
            .put("completedModules", JSONArray(state.completedModules))
            .put("remainingModules", JSONArray(state.remainingModules))
            .put("skippedModules", skippedObj)
            .put("findings", findingsArr)
            .put("requestsUsed", state.requestsUsed.coerceAtLeast(0))
            .put("budgetLimit", state.budgetLimit.coerceAtLeast(0))
            .put("updatedAtMs", state.updatedAtMs)
            .put("haltedReason", ScopeAuditRedactor.redact(state.haltedReason, extraSecrets, 240))
            .put("requestLedger", ledgerArr)
            .put("sanitizedCachedMeta", metaObj)
            .apply { if (rlObj != null) put("rateLimitSnapshot", rlObj) }
            .toString()
    }

    fun decodeWithStatus(raw: String?): DecodeResult {
        if (raw.isNullOrBlank()) return DecodeResult.Missing
        return try {
            val o = JSONObject(raw)
            val ver = o.optInt("schemaVersion", -1)
            if (ver != AuditConstants.RESUME_SCHEMA_VERSION && ver != AuditConstants.CHECKPOINT_SCHEMA_VERSION) {
                return DecodeResult.Corrupt("Unsupported checkpoint version ($ver); discarded safely.")
            }
            val runId = o.optString("runId")
            val planDigest = o.optString("planDigest")
            if (runId.isBlank() || planDigest.isBlank()) {
                return DecodeResult.Corrupt("Checkpoint is missing required runId or planDigest; discarded safely.")
            }
            val requestsUsed = o.optInt("requestsUsed", -1)
            if (requestsUsed < 0) {
                return DecodeResult.Corrupt("Checkpoint has invalid budget count; discarded safely.")
            }
            val completedArr = o.optJSONArray("completedModules") ?: JSONArray()
            val completed = (0 until completedArr.length()).map { completedArr.optString(it) }.filter { it.isNotBlank() }
            val remArr = o.optJSONArray("remainingModules") ?: JSONArray()
            val remaining = (0 until remArr.length()).map { remArr.optString(it) }.filter { it.isNotBlank() }
            val skipped = LinkedHashMap<String, String>()
            o.optJSONObject("skippedModules")?.let { sk ->
                val keys = sk.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    skipped[k] = sk.optString(k)
                }
            }
            val meta = LinkedHashMap<String, String>()
            o.optJSONObject("sanitizedCachedMeta")?.let { m ->
                val keys = m.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val lk = k.lowercase(Locale.US)
                    if (!lk.contains("cookie") && !lk.contains("token") && !lk.contains("auth") && !lk.contains("secret")) {
                        meta[k] = m.optString(k)
                    }
                }
            }
            val ledgerArr = o.optJSONArray("requestLedger") ?: JSONArray()
            val ledger = (0 until minOf(ledgerArr.length(), AuditConstants.MAX_REQUEST_LEDGER_ENTRIES)).mapNotNull { i ->
                val e = ledgerArr.optJSONObject(i) ?: return@mapNotNull null
                RequestLedgerEntry(
                    method = e.optString("method", "GET"),
                    safeUrl = ScopeAuditRedactor.safeUrlForLog(e.optString("safeUrl")),
                    statusCode = e.optInt("statusCode", 0),
                    cached = e.optBoolean("cached", false),
                    timestampMs = e.optLong("timestampMs", 0L)
                )
            }
            val rl = o.optJSONObject("rateLimitSnapshot")?.let {
                RateLimitSnapshot(
                    lastRequestAtMs = it.optLong("lastRequestAtMs", -1L),
                    backoffUntilMs = it.optLong("backoffUntilMs", 0L)
                )
            }
            val findingsArr = o.optJSONArray("findings") ?: JSONArray()
            val findings = (0 until minOf(findingsArr.length(), AuditConstants.MAX_FINDINGS_PER_REPORT)).mapNotNull { i ->
                val f = findingsArr.optJSONObject(i) ?: return@mapNotNull null
                AuditFinding(
                    targetDomain = f.optString("targetDomain"),
                    checkName = f.optString("checkName"),
                    status = runCatching { CheckStatus.valueOf(f.optString("status")) }.getOrDefault(CheckStatus.INCONCLUSIVE),
                    evidence = f.optString("evidence"),
                    timestampMs = f.optLong("timestampMs", 0L),
                    category = f.optString("category", "web"),
                    severity = runCatching { FindingSeverity.valueOf(f.optString("severity")) }.getOrDefault(FindingSeverity.INFO),
                    confidence = runCatching { ConfidenceLevel.valueOf(f.optString("confidence")) }.getOrDefault(ConfidenceLevel.MEDIUM),
                    falsePositiveNote = f.optString("falsePositiveNote", "")
                )
            }
            DecodeResult.Ok(
                AuditResumeState(
                    schemaVersion = ver,
                    runId = runId,
                    programName = o.optString("programName"),
                    targetUrl = o.optString("targetUrl"),
                    targetDomain = o.optString("targetDomain"),
                    planDigest = planDigest,
                    completedModules = completed,
                    findings = findings,
                    requestsUsed = requestsUsed,
                    updatedAtMs = o.optLong("updatedAtMs", 0L),
                    haltedReason = o.optString("haltedReason"),
                    remainingModules = remaining,
                    skippedModules = skipped,
                    rateLimitSnapshot = rl,
                    requestLedger = ledger,
                    sanitizedCachedMeta = meta,
                    profileDigest = o.optString("profileDigest"),
                    budgetLimit = o.optInt("budgetLimit", 0)
                )
            )
        } catch (e: Exception) {
            DecodeResult.Corrupt("Checkpoint data is corrupt (${e.javaClass.simpleName}); discarded safely.")
        }
    }
}
