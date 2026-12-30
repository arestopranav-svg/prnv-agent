package com.prnv.agent.core.audit

/**
 * Pure Kotlin data models and constants for OLENTU Update 6 (Scope-Audit Engine).
 * Zero Android dependencies so the entire engine runs cleanly under JVM unit tests.
 */
object AuditConstants {
    const val REPORT_SCHEMA_VERSION = 1
    const val RESUME_SCHEMA_VERSION = 1
    const val CHECKPOINT_SCHEMA_VERSION = 2

    const val DEFAULT_RATE_LIMIT_MS = 1_000L // 1 request/second default
    const val MIN_RATE_LIMIT_MS = 250L
    const val MAX_RATE_LIMIT_MS = 60_000L

    const val DEFAULT_MAX_REQUESTS_PER_RUN = 40
    const val HARD_MAX_REQUESTS_PER_RUN = 200
    const val REQUEST_TIMEOUT_MS = 10_000
    const val MAX_REDIRECTS = 3
    const val MAX_REDIRECT_HOPS_LIMIT = 5
    const val MAX_RETRY_AFTER_MS = 60_000L
    const val MAX_RATE_LIMIT_RETRIES = 2

    const val DEFAULT_MAX_PARALLEL_CHECKS = 3
    const val MAX_PARALLEL_CHECKS = 4
    const val DEFAULT_MODULE_STUCK_TIMEOUT_MS = 20_000L
    const val MAX_MORNING_QUEUE_ITEMS = 50
    const val MAX_REQUEST_LEDGER_ENTRIES = 250

    const val MAX_EVIDENCE_CHARS = 800
    const val MAX_AI_EVIDENCE_CHARS = 600
    const val MAX_AI_FINDINGS = 12
    const val MAX_SAVED_REPORTS = 20
    const val MAX_FINDINGS_PER_REPORT = 64
    const val MAX_RESPONSE_PREVIEW_BYTES = 1_024
    const val MAX_HTML_BYTES = 65_536
    const val MAX_JS_SCAN_FILES = 3
    const val MAX_JS_FILE_BYTES = 32_768
    const val MAX_RAW_HTTP_HEADER_BYTES = 8_192
    const val MAX_SHOPIFY_JSON_BYTES = 65_536

    const val DEFAULT_SHOPIFY_API_VERSION = "2025-01"
    const val USER_AGENT_PREFIX = "OLENTU-ScopeAudit/1.0"

    const val CHROME_LIMITATION_NOTICE =
        "Limits: Third-party requests made by a web page inside Chrome cannot be intercepted by OLENTU. " +
            "Only engine HTTP/TLS requests and OLENTU's open_url/browser launch path are scope-locked. " +
            "SUSPICIOUS means a lead to verify manually — never a confirmed vulnerability."
}

enum class ScopeDecision {
    IN_SCOPE,
    OUT_OF_SCOPE,
    UNKNOWN
}

enum class AutomationStatus {
    AUTOMATION_ALLOWED,
    AUTOMATION_PROHIBITED,
    UNKNOWN
}

enum class RewardStatus {
    REWARD_YES,
    REWARD_NO,
    UNKNOWN
}

enum class TargetType {
    GENERIC_WEB,
    SHOPIFY_STORE,
    UNCLEAR
}

/**
 * Exact Update 6 / v3 web audit outcomes.
 * Errors, timeouts, and blocked requests are ALWAYS [INCONCLUSIVE], never [SAFE].
 * [SUSPICIOUS] is a lead for manual review, not a confirmed vulnerability.
 */
enum class CheckStatus {
    SAFE,
    BASELINE,
    INCONCLUSIVE,
    SUSPICIOUS
}

enum class FindingSeverity(val weight: Int) {
    INFO(0),
    LOW(1),
    MEDIUM(3),
    HIGH(6),
    CRITICAL(10)
}

enum class ConfidenceLevel {
    LOW,
    MEDIUM,
    HIGH
}

enum class ApprovalDecision {
    APPROVED,
    REJECTED
}

enum class AuditModuleKind {
    MANUAL_CHECKLIST_ONLY,
    WEB_CHECK,
    SHOPIFY_READ_ONLY
}

enum class PermissionTier {
    NORMAL,
    MAJOR,
    CRITICAL
}

enum class BossDecision {
    ALLOW,
    DENY_AND_QUEUE
}

enum class RunMode {
    MANUAL,
    NIGHT_ENVELOPE
}

enum class MorningQueueStatus {
    PENDING,
    APPROVED,
    DISMISSED,
    BLOCKED_SCOPE
}

/**
 * Per-entry in-scope pattern with explicit apex matching switch for wildcards.
 * Default [includeApex] = true so `*.example.com` includes `example.com` and subdomains.
 */
data class ScopeEntry(
    val pattern: String,
    val includeApex: Boolean = true
)

data class NightEnvelope(
    val id: String = "",
    val programName: String = "",
    val profileDigest: String = "",
    val allowedScopeSubset: List<String> = emptyList(),
    val maxRequests: Int = AuditConstants.DEFAULT_MAX_REQUESTS_PER_RUN,
    val startTimeMs: Long = 0L,
    val endTimeMs: Long = 0L,
    val confirmedByUser: Boolean = false,
    val cancelled: Boolean = false
)

data class MorningQueueItem(
    val id: String,
    val programName: String,
    val profileDigest: String,
    val module: String,
    val target: String,
    val tier: PermissionTier,
    val reason: String,
    val createdAtMs: Long,
    val status: MorningQueueStatus = MorningQueueStatus.PENDING,
    val resolutionNote: String = ""
)

data class RequestLedgerEntry(
    val method: String,
    val safeUrl: String,
    val statusCode: Int,
    val cached: Boolean,
    val timestampMs: Long
)

data class RateLimitSnapshot(
    val lastRequestAtMs: Long = -1L,
    val backoffUntilMs: Long = 0L
)

data class ProgramProfile(
    val programName: String = "",
    val platformUsername: String = "",
    val targetUrl: String = "",
    val inScopeDomains: List<String> = emptyList(),
    val excludedDomains: List<String> = emptyList(),
    val allowedPorts: List<Int> = listOf(80, 443),
    val allowListedPrivateTargets: Boolean = false,
    val automationRulesText: String = "",
    val rewardInfoText: String = "",
    val minRequestIntervalMs: Long = AuditConstants.DEFAULT_RATE_LIMIT_MS,
    val maxRequestsPerRun: Int = AuditConstants.DEFAULT_MAX_REQUESTS_PER_RUN,
    val authorizedByUser: Boolean = false,
    val shopifyModeEnabled: Boolean = false,
    val scopeEntries: List<ScopeEntry> = emptyList(),
    val redirectApprovedHosts: List<String> = emptyList(),
    val shopifyCheckoutHosts: List<String> = emptyList(),
    val profileVersion: Int = 1,
    val maxParallelChecks: Int = AuditConstants.DEFAULT_MAX_PARALLEL_CHECKS,
    val moduleStuckTimeoutMs: Long = AuditConstants.DEFAULT_MODULE_STUCK_TIMEOUT_MS
) {
    fun effectiveIntervalMs(): Long =
        if (minRequestIntervalMs <= 0L) AuditConstants.DEFAULT_RATE_LIMIT_MS
        else minRequestIntervalMs.coerceIn(AuditConstants.MIN_RATE_LIMIT_MS, AuditConstants.MAX_RATE_LIMIT_MS)

    fun effectiveMaxRequests(): Int =
        if (maxRequestsPerRun <= 0) AuditConstants.DEFAULT_MAX_REQUESTS_PER_RUN
        else maxRequestsPerRun.coerceIn(1, AuditConstants.HARD_MAX_REQUESTS_PER_RUN)

    fun effectiveMaxParallelChecks(): Int =
        maxParallelChecks.coerceIn(1, AuditConstants.MAX_PARALLEL_CHECKS)

    fun effectiveModuleStuckTimeoutMs(): Long =
        if (moduleStuckTimeoutMs <= 0L) AuditConstants.DEFAULT_MODULE_STUCK_TIMEOUT_MS
        else moduleStuckTimeoutMs.coerceIn(200L, 120_000L)

    /**
     * Authoritative list of in-scope entries preserving per-entry [ScopeEntry.includeApex].
     * If [scopeEntries] is empty, derives entries from [inScopeDomains] with `includeApex = true`.
     */
    fun effectiveScopeEntries(): List<ScopeEntry> {
        val raw = if (scopeEntries.isNotEmpty()) {
            scopeEntries
        } else {
            inScopeDomains.map { ScopeEntry(pattern = it, includeApex = true) }
        }
        return raw.filter { it.pattern.isNotBlank() }.map { it.copy(pattern = it.pattern.trim()) }
    }

    /** Stable SHA-256 digest binding a Night Envelope strictly to this exact profile state. */
    fun profileDigest(): String {
        val canonical = buildString {
            append(profileVersion).append('|')
            append(programName.trim()).append('|')
            append(platformUsername.trim()).append('|')
            append(targetUrl.trim().lowercase()).append('|')
            effectiveScopeEntries()
                .sortedWith(compareBy({ it.pattern.lowercase() }, { it.includeApex }))
                .forEach { append(it.pattern.lowercase()).append(':').append(it.includeApex).append(',') }
            append('|')
            excludedDomains.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.sorted().forEach { append(it).append(',') }
            append('|')
            redirectApprovedHosts.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.sorted().forEach { append(it).append(',') }
            append('|')
            shopifyCheckoutHosts.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.sorted().forEach { append(it).append(',') }
            append('|')
            allowedPorts.sorted().joinTo(this, ",")
            append('|').append(allowListedPrivateTargets)
            append('|').append(automationRulesText.trim())
            append('|').append(rewardInfoText.trim())
            append('|').append(effectiveIntervalMs())
            append('|').append(effectiveMaxRequests())
            append('|').append(authorizedByUser)
            append('|').append(shopifyModeEnabled)
        }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }.take(24)
    }

    fun userAgent(): String {
        val cleanUser = platformUsername
            .trim()
            .replace(Regex("""[^A-Za-z0-9._\-]"""), "")
            .take(40)
            .ifEmpty { "unspecified" }
        return "${AuditConstants.USER_AGENT_PREFIX} (+user:$cleanUser)"
    }

    /** Formats scope text compatible with the ported v4 classifier rules. */
    fun toScopeText(): String = buildString {
        val entries = effectiveScopeEntries()
        if (entries.isNotEmpty()) {
            appendLine("In-scope:")
            entries.forEach { if (it.pattern.isNotBlank()) appendLine(it.pattern.trim()) }
        }
        if (excludedDomains.isNotEmpty()) {
            appendLine("Out-of-scope:")
            excludedDomains.forEach { if (it.isNotBlank()) appendLine(it.trim()) }
        }
    }.trim()

    fun validationErrors(): List<String> {
        val errors = mutableListOf<String>()
        if (programName.isBlank()) errors.add("Program name is required.")
        if (platformUsername.isBlank()) errors.add("Platform username is required for User-Agent.")
        if (targetUrl.isBlank()) errors.add("Target URL or domain is required.")
        val entries = effectiveScopeEntries()
        if (entries.isEmpty()) {
            errors.add("At least one in-scope domain is required.")
        } else {
            entries.forEach { e ->
                if (ScopeGate.isOverlyBroadWildcard(e.pattern)) {
                    errors.add("Overly broad wildcard '${e.pattern}' is not allowed.")
                }
            }
        }
        redirectApprovedHosts.forEach { h ->
            val trimmed = h.trim()
            if (trimmed.startsWith("*.")) {
                errors.add("Redirect host '$trimmed' must be an exact hostname, not a wildcard.")
            }
        }
        shopifyCheckoutHosts.forEach { h ->
            val trimmed = h.trim()
            if (trimmed.startsWith("*.")) {
                errors.add("Shopify checkout host '$trimmed' must be an exact hostname, not a wildcard.")
            }
        }
        if (!authorizedByUser) errors.add("Explicit user authorization checkbox is required.")
        return errors
    }

    fun isValidForAudit(): Boolean = validationErrors().isEmpty()
}

data class ClassificationResult(
    val targetHostname: String,
    val scope: ScopeDecision,
    val scopeReason: String,
    val automation: AutomationStatus,
    val automationReason: String,
    val reward: RewardStatus,
    val rewardReason: String,
    val decision: String,
    val reason: String
) {
    val isRejected: Boolean get() = decision.startsWith("REJECT")
    val isManualOnly: Boolean get() = decision.startsWith("manual checklist only")
    val isAutomationEligible: Boolean get() = decision == "eligible for automated engine"
}

data class PlanEntry(
    val id: String,
    val module: String,
    val kind: AuditModuleKind,
    val target: String,
    val requestTypes: List<String>,
    val estimatedRequestCount: Int,
    val risky: Boolean,
    val reason: String,
    val tier: PermissionTier = PermissionTier.CRITICAL
)

data class ExecutionPlan(
    val targetUrl: String,
    val targetHostname: String,
    val targetType: TargetType,
    val shopifyModeEnabled: Boolean,
    val shopifyCredsPresent: Boolean,
    val classification: ClassificationResult,
    val entries: List<PlanEntry>,
    val planDigest: String,
    val reason: String
)

/**
 * Ephemeral in-memory approval token bound to one exact plan digest and module entry ID.
 * Never persisted to disk and never created by AI.
 */
data class PlanApprovalToken(
    val planDigest: String,
    val entryId: String,
    val approvedAtMs: Long
)

data class ApprovalRequest(
    val entry: PlanEntry,
    val index: Int,
    val total: Int,
    val planDigest: String,
    val tier: PermissionTier = entry.tier
)

data class CheckResult(
    val name: String,
    val status: CheckStatus,
    val evidence: String,
    val timestampMs: Long = 0L,
    val requestsUsed: Int = 0,
    val severity: FindingSeverity = FindingSeverity.INFO,
    val confidence: ConfidenceLevel = ConfidenceLevel.MEDIUM,
    val falsePositiveNote: String = ""
)

data class AuditFinding(
    val targetDomain: String,
    val checkName: String,
    val status: CheckStatus,
    val evidence: String,
    val timestampMs: Long,
    val category: String = "web",
    val severity: FindingSeverity = FindingSeverity.INFO,
    val confidence: ConfidenceLevel = ConfidenceLevel.MEDIUM,
    val falsePositiveNote: String = ""
)

data class AuditReportDiff(
    val previousReportId: String,
    val newFindings: List<AuditFinding>,
    val resolvedFindings: List<AuditFinding>,
    val unchangedFindings: List<AuditFinding>
)

data class AuditReport(
    val schemaVersion: Int = AuditConstants.REPORT_SCHEMA_VERSION,
    val reportId: String,
    val programName: String,
    val targetDomain: String,
    val targetType: TargetType,
    val decision: String,
    val automationStatus: AutomationStatus,
    val rewardStatus: RewardStatus,
    val createdAtMs: Long,
    val totalRequestsSent: Int,
    val haltedReason: String = "",
    val findings: List<AuditFinding>,
    val advisoryNotes: List<String> = emptyList(),
    val omittedTestsNotice: List<String> = emptyList(),
    val limitationsNotice: String = AuditConstants.CHROME_LIMITATION_NOTICE,
    val severityScore: Int = 0
)

/**
 * Resumable audit state stored on device.
 * Intentionally stores NO approvals, NO credentials, NO cookies, and NO raw response bodies.
 */
data class AuditResumeState(
    val schemaVersion: Int = AuditConstants.CHECKPOINT_SCHEMA_VERSION,
    val runId: String,
    val programName: String,
    val targetUrl: String,
    val targetDomain: String,
    val planDigest: String,
    val completedModules: List<String>,
    val findings: List<AuditFinding>,
    val requestsUsed: Int,
    val updatedAtMs: Long,
    val haltedReason: String = "",
    val remainingModules: List<String> = emptyList(),
    val skippedModules: Map<String, String> = emptyMap(),
    val rateLimitSnapshot: RateLimitSnapshot? = null,
    val requestLedger: List<RequestLedgerEntry> = emptyList(),
    val sanitizedCachedMeta: Map<String, String> = emptyMap(),
    val profileDigest: String = "",
    val budgetLimit: Int = 0
)

/**
 * User-supplied credentials for the user's OWN Shopify test store(s).
 * Stored separately from the API Vault using its own Android Keystore key.
 */
data class ShopifyTestCredentials(
    val storeADomain: String = "",
    val storeAClientId: String = "",
    val storeAClientSecret: String = "",
    val storeBEnabled: Boolean = false,
    val storeBDomain: String = "",
    val apiVersion: String = AuditConstants.DEFAULT_SHOPIFY_API_VERSION,
    val expectedScopes: List<String> = emptyList(),
    val oldApiVersions: List<String> = listOf("2024-04", "2024-10"),
    val ownTestStoreConfirmed: Boolean = false
) {
    fun hasStoreACreds(): Boolean =
        storeADomain.isNotBlank() &&
            storeAClientId.isNotBlank() &&
            storeAClientSecret.isNotBlank() &&
            ownTestStoreConfirmed

    fun hasStoreB(): Boolean =
        storeBEnabled && storeBDomain.isNotBlank() && ownTestStoreConfirmed

    fun secretValues(): List<String> = listOf(storeAClientId, storeAClientSecret).filter { it.isNotBlank() }
}

data class SchemaDescription(
    val topKeys: List<String>,
    val itemCounts: String,
    val firstItemFields: List<String>
)

data class ShopifyCheckOutcome(
    val name: String,
    val category: String,
    val method: String,
    val endpoint: String,
    val expectedSafeStatuses: Set<Int>,
    val actualStatus: Int?,
    val status: CheckStatus,
    val note: String,
    val timestampMs: Long = 0L
)

data class ShopifyAuditResult(
    val outcomes: List<ShopifyCheckOutcome>,
    val customerDataDetected: Boolean = false,
    val haltedReason: String = "",
    val requestsUsed: Int = 0
)

/** Cookie metadata extracted from Set-Cookie; raw cookie values are discarded immediately. */
data class CookieFlagMeta(
    val cookieName: String,
    val secure: Boolean,
    val httpOnly: Boolean,
    val sameSite: Boolean
)
