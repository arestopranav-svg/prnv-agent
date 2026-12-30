package com.prnv.agent.core.audit

/**
 * Pure Kotlin data models and constants for OLENTU Update 6 (Scope-Audit Engine).
 * Zero Android dependencies so the entire engine runs cleanly under JVM unit tests.
 */
object AuditConstants {
    const val REPORT_SCHEMA_VERSION = 1
    const val RESUME_SCHEMA_VERSION = 1

    const val DEFAULT_RATE_LIMIT_MS = 1_000L // 1 request/second default
    const val MIN_RATE_LIMIT_MS = 250L
    const val MAX_RATE_LIMIT_MS = 60_000L

    const val DEFAULT_MAX_REQUESTS_PER_RUN = 40
    const val HARD_MAX_REQUESTS_PER_RUN = 200
    const val REQUEST_TIMEOUT_MS = 10_000
    const val MAX_REDIRECTS = 3
    const val MAX_RETRY_AFTER_MS = 60_000L
    const val MAX_RATE_LIMIT_RETRIES = 2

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
    val shopifyModeEnabled: Boolean = false
) {
    fun effectiveIntervalMs(): Long =
        if (minRequestIntervalMs <= 0L) AuditConstants.DEFAULT_RATE_LIMIT_MS
        else minRequestIntervalMs.coerceIn(AuditConstants.MIN_RATE_LIMIT_MS, AuditConstants.MAX_RATE_LIMIT_MS)

    fun effectiveMaxRequests(): Int =
        if (maxRequestsPerRun <= 0) AuditConstants.DEFAULT_MAX_REQUESTS_PER_RUN
        else maxRequestsPerRun.coerceIn(1, AuditConstants.HARD_MAX_REQUESTS_PER_RUN)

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
        if (inScopeDomains.isNotEmpty()) {
            appendLine("In-scope:")
            inScopeDomains.forEach { if (it.isNotBlank()) appendLine(it.trim()) }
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
        if (inScopeDomains.none { it.isNotBlank() }) errors.add("At least one in-scope domain is required.")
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
    val reason: String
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
    val planDigest: String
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
    val schemaVersion: Int = AuditConstants.RESUME_SCHEMA_VERSION,
    val runId: String,
    val programName: String,
    val targetUrl: String,
    val targetDomain: String,
    val planDigest: String,
    val completedModules: List<String>,
    val findings: List<AuditFinding>,
    val requestsUsed: Int,
    val updatedAtMs: Long,
    val haltedReason: String = ""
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
