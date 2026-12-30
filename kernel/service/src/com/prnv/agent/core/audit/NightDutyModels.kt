package com.prnv.agent.core.audit

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone

/**
 * Pure Kotlin models, validation, time-trust guard, and Morning Report codec
 * for OLENTU Update 8 ("Night Duty"). Zero Android dependencies.
 */
object NightDutyConstants {
    const val DEFAULT_MIN_BATTERY_PERCENT = 20
    const val MIN_BATTERY_LIMIT_PERCENT = 5
    const val MAX_BATTERY_LIMIT_PERCENT = 80

    const val DEFAULT_MAX_BOSS_API_CALLS = 20
    const val HARD_MAX_BOSS_API_CALLS = 60
    const val BOSS_TIMEOUT_MS = 15_000L
    const val BOSS_BACKOFF_INITIAL_MS = 30_000L
    const val BOSS_BACKOFF_MAX_MS = 5 * 60_000L

    const val NETWORK_RETRY_POLL_MS = 5_000L
    const val BATTERY_RETRY_POLL_MS = 15_000L
    const val TIME_TRUST_MAX_DRIFT_MS = 120_000L

    const val WAKE_LOCK_CHUNK_MS = 10 * 60_000L // 10-minute bounded wake lock chunks
    const val DEFAULT_DURATION_MINUTES = 60
    const val MIN_DURATION_MINUTES = 1
    const val MAX_DURATION_MINUTES = 14 * 60 // 14 hours hard safety cap
}

enum class NightDutyStatus {
    IDLE,
    RUNNING,
    PAUSED_OFFLINE,
    PAUSED_BATTERY,
    PAUSED_TIME_UNTRUSTED,
    PAUSED_WAITING_FOR_WINDOW,
    COMPLETED,
    EXPIRED,
    STOPPED,
    ERROR
}

enum class NightDutyProgramStatus {
    NOT_RUN,
    RUNNING,
    DONE,
    PARTIAL,
    SKIPPED,
    BLOCKED
}

data class NightDutyQueueEntry(
    val id: String,
    val profile: ProgramProfile,
    val scopeSubset: List<String>,
    val requestBudget: Int,
    val envelope: NightEnvelope
) {
    /** Evaluates whether this program is eligible to enter Night Duty. */
    fun blockReasons(): List<String> {
        val reasons = mutableListOf<String>()
        if (!profile.authorizedByUser) {
            reasons.add("Missing explicit user authorization.")
        }
        val profileErrors = profile.validationErrors().filterNot { it.contains("authorization", ignoreCase = true) }
        reasons.addAll(profileErrors)
        val classification = ScopeAuditClassifier.classifyAndDecide(profile)
        when (classification.automation) {
            AutomationStatus.AUTOMATION_PROHIBITED ->
                reasons.add("Automation is forbidden by program rules.")
            AutomationStatus.UNKNOWN ->
                reasons.add("Automation rules are unclear (must explicitly allow read-only automation).")
            AutomationStatus.AUTOMATION_ALLOWED -> Unit
        }
        when (classification.scope) {
            ScopeDecision.OUT_OF_SCOPE ->
                reasons.add("Target is out of scope: ${classification.scopeReason}")
            ScopeDecision.UNKNOWN ->
                reasons.add("Scope is invalid or unclear: ${classification.scopeReason}")
            ScopeDecision.IN_SCOPE -> Unit
        }
        if (requestBudget <= 0) {
            reasons.add("Request budget must be positive.")
        }
        if (scopeSubset.isEmpty()) {
            reasons.add("Scope subset is empty.")
        } else {
            val gate = ScopeGate(profile)
            for (raw in scopeSubset) {
                val clean = ScopeGate.normalizePattern(raw)
                if (clean == null) {
                    reasons.add("Invalid scope entry '$raw'.")
                } else if (ScopeGate.isOverlyBroadWildcard(clean)) {
                    reasons.add("Overly broad wildcard '$raw' is not allowed.")
                } else {
                    val sample = if (clean.startsWith("*.")) "sub.${clean.substring(2)}" else clean
                    if (gate.checkHost(sample, scheme = "https", port = 443) !is ScopeGate.Decision.Allowed) {
                        reasons.add("Subset entry '$raw' is outside the program profile scope.")
                    }
                }
            }
        }
        return reasons.distinct()
    }
}

data class NightDutyPlan(
    val dutyId: String,
    val entries: List<NightDutyQueueEntry>,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val minBatteryPercent: Int = NightDutyConstants.DEFAULT_MIN_BATTERY_PERCENT,
    val maxBossApiCalls: Int = NightDutyConstants.DEFAULT_MAX_BOSS_API_CALLS,
    val confirmedByUser: Boolean = false,
    val timezoneId: String = TimeZone.getDefault().id,
    val createdAtMs: Long = 0L
) {
    fun effectiveMinBattery(): Int =
        minBatteryPercent.coerceIn(
            NightDutyConstants.MIN_BATTERY_LIMIT_PERCENT,
            NightDutyConstants.MAX_BATTERY_LIMIT_PERCENT
        )

    fun effectiveMaxBossCalls(): Int =
        maxBossApiCalls.coerceIn(0, NightDutyConstants.HARD_MAX_BOSS_API_CALLS)
}

data class TimeTrustAnchor(
    val wallTimeMs: Long,
    val elapsedRealtimeMs: Long,
    val timezoneId: String
)

/**
 * Verifies system wall clock has not jumped unexpectedly relative to monotonic elapsed time
 * and that the time zone has not changed during an active Night Duty window.
 */
object TimeTrustChecker {
    sealed class Result {
        data object Trusted : Result()
        data class Untrusted(val reason: String) : Result()
    }

    fun check(
        anchor: TimeTrustAnchor?,
        nowWallMs: Long,
        nowElapsedMs: Long,
        currentTimezoneId: String,
        maxDriftMs: Long = NightDutyConstants.TIME_TRUST_MAX_DRIFT_MS
    ): Result {
        if (nowWallMs <= 0L) {
            return Result.Untrusted("System wall clock returned an invalid timestamp.")
        }
        if (anchor == null) return Result.Trusted
        if (anchor.timezoneId.isNotBlank() && currentTimezoneId.isNotBlank() && anchor.timezoneId != currentTimezoneId) {
            return Result.Untrusted("Time zone changed (${anchor.timezoneId} -> $currentTimezoneId); time cannot be trusted.")
        }
        val elapsedDelta = nowElapsedMs - anchor.elapsedRealtimeMs
        return if (elapsedDelta >= 0L) {
            // Same boot session: wall delta must roughly match monotonic elapsed delta.
            val wallDelta = nowWallMs - anchor.wallTimeMs
            val drift = kotlin.math.abs(wallDelta - elapsedDelta)
            if (drift > maxDriftMs) {
                Result.Untrusted("System clock jumped by ${drift / 1000}s; time cannot be trusted.")
            } else {
                Result.Trusted
            }
        } else {
            // Reboot occurred (monotonic clock reset): wall time must not move backward.
            if (nowWallMs + maxDriftMs < anchor.wallTimeMs) {
                Result.Untrusted("System clock moved backward after reboot; time cannot be trusted.")
            } else {
                Result.Trusted
            }
        }
    }
}

data class NightDutyProgramReport(
    val entryId: String,
    val programName: String,
    val targetDomain: String,
    val status: NightDutyProgramStatus,
    val requestsUsed: Int = 0,
    val requestBudget: Int = 0,
    val completedModules: List<String> = emptyList(),
    val skippedModules: Map<String, String> = emptyMap(),
    val heldMajorModules: List<String> = emptyList(),
    val findings: List<AuditFinding> = emptyList(),
    val note: String = ""
)

data class BossApiUsage(
    val totalCalls: Int = 0,
    val maxCalls: Int = NightDutyConstants.DEFAULT_MAX_BOSS_API_CALLS,
    val callsBySlot: Map<String, Int> = emptyMap()
) {
    fun recordCall(slotLabel: String): BossApiUsage {
        val safeLabel = ScopeAuditRedactor.redact(slotLabel.trim().ifEmpty { "Unknown" }, maxChars = 48)
        val next = LinkedHashMap(callsBySlot)
        next[safeLabel] = (next[safeLabel] ?: 0) + 1
        return copy(totalCalls = totalCalls + 1, callsBySlot = next)
    }

    fun remaining(): Int = (maxCalls - totalCalls).coerceAtLeast(0)
}

data class NightDutyState(
    val dutyId: String,
    val status: NightDutyStatus = NightDutyStatus.IDLE,
    val running: Boolean = false,
    val stoppedByUser: Boolean = false,
    val currentProgramIndex: Int = 0,
    val currentProgramName: String = "",
    val statusReason: String = "",
    val timeAnchor: TimeTrustAnchor? = null,
    val bossApiUsage: BossApiUsage = BossApiUsage(),
    val bossBackoffUntilMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val lastBatteryPercent: Int = 100,
    val lastCharging: Boolean = true,
    val lastNetworkValidated: Boolean = true
)

data class MorningReport(
    val dutyId: String,
    val status: NightDutyStatus,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val updatedAtMs: Long,
    val haltedReason: String = "",
    val programs: List<NightDutyProgramReport> = emptyList(),
    val criticalQueue: List<MorningQueueItem> = emptyList(),
    val bossApiUsage: BossApiUsage = BossApiUsage(),
    val limitationsNotice: String = AuditConstants.CHROME_LIMITATION_NOTICE +
        " Night Duty runs HTTP/TLS checks only (no phone taps, browser automation, or Shopify POST queries)."
)

/** Strictly redacted JSON and plain-text codecs for Night Duty plans, state, and Morning Reports. */
object NightDutyCodec {

    fun encodePlan(plan: NightDutyPlan, extraSecrets: List<String> = emptyList()): String {
        val entriesArr = JSONArray(plan.entries.map { e ->
            JSONObject()
                .put("id", e.id)
                .put("profile", encodeProfile(e.profile))
                .put("scopeSubset", JSONArray(e.scopeSubset))
                .put("requestBudget", e.requestBudget)
                .put("envelope", encodeEnvelope(e.envelope))
        })
        return JSONObject()
            .put("schemaVersion", 1)
            .put("dutyId", plan.dutyId)
            .put("startTimeMs", plan.startTimeMs)
            .put("endTimeMs", plan.endTimeMs)
            .put("minBatteryPercent", plan.effectiveMinBattery())
            .put("maxBossApiCalls", plan.effectiveMaxBossCalls())
            .put("confirmedByUser", plan.confirmedByUser)
            .put("timezoneId", plan.timezoneId)
            .put("createdAtMs", plan.createdAtMs)
            .put("entries", entriesArr)
            .toString()
    }

    fun decodePlan(raw: String?): NightDutyPlan? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val o = JSONObject(raw)
            val entriesArr = o.optJSONArray("entries") ?: JSONArray()
            val entries = (0 until entriesArr.length()).mapNotNull { i ->
                val eo = entriesArr.optJSONObject(i) ?: return@mapNotNull null
                val prof = decodeProfile(eo.optJSONObject("profile") ?: return@mapNotNull null) ?: return@mapNotNull null
                val env = decodeEnvelope(eo.optJSONObject("envelope") ?: return@mapNotNull null) ?: return@mapNotNull null
                NightDutyQueueEntry(
                    id = eo.optString("id"),
                    profile = prof,
                    scopeSubset = jsonArrayStrings(eo.optJSONArray("scopeSubset")),
                    requestBudget = eo.optInt("requestBudget", AuditConstants.DEFAULT_MAX_REQUESTS_PER_RUN),
                    envelope = env
                )
            }
            NightDutyPlan(
                dutyId = o.optString("dutyId"),
                entries = entries,
                startTimeMs = o.optLong("startTimeMs", 0L),
                endTimeMs = o.optLong("endTimeMs", 0L),
                minBatteryPercent = o.optInt("minBatteryPercent", NightDutyConstants.DEFAULT_MIN_BATTERY_PERCENT),
                maxBossApiCalls = o.optInt("maxBossApiCalls", NightDutyConstants.DEFAULT_MAX_BOSS_API_CALLS),
                confirmedByUser = o.optBoolean("confirmedByUser", false),
                timezoneId = o.optString("timezoneId", TimeZone.getDefault().id),
                createdAtMs = o.optLong("createdAtMs", 0L)
            )
        }.getOrNull()
    }

    fun encodeState(state: NightDutyState, extraSecrets: List<String> = emptyList()): String {
        val slotsObj = JSONObject()
        state.bossApiUsage.callsBySlot.forEach { (k, v) ->
            slotsObj.put(ScopeAuditRedactor.redact(k, extraSecrets, 48), v.coerceAtLeast(0))
        }
        val anchorObj = state.timeAnchor?.let {
            JSONObject()
                .put("wallTimeMs", it.wallTimeMs)
                .put("elapsedRealtimeMs", it.elapsedRealtimeMs)
                .put("timezoneId", it.timezoneId)
        }
        return JSONObject()
            .put("dutyId", state.dutyId)
            .put("status", state.status.name)
            .put("running", state.running)
            .put("stoppedByUser", state.stoppedByUser)
            .put("currentProgramIndex", state.currentProgramIndex)
            .put("currentProgramName", ScopeAuditRedactor.redact(state.currentProgramName, extraSecrets, 80))
            .put("statusReason", ScopeAuditRedactor.redact(state.statusReason, extraSecrets, 240))
            .put("bossTotalCalls", state.bossApiUsage.totalCalls)
            .put("bossMaxCalls", state.bossApiUsage.maxCalls)
            .put("bossCallsBySlot", slotsObj)
            .put("bossBackoffUntilMs", state.bossBackoffUntilMs)
            .put("updatedAtMs", state.updatedAtMs)
            .put("lastBatteryPercent", state.lastBatteryPercent)
            .put("lastCharging", state.lastCharging)
            .put("lastNetworkValidated", state.lastNetworkValidated)
            .apply { if (anchorObj != null) put("timeAnchor", anchorObj) }
            .toString()
    }

    fun decodeState(raw: String?): NightDutyState? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val o = JSONObject(raw)
            val slotsMap = LinkedHashMap<String, Int>()
            o.optJSONObject("bossCallsBySlot")?.let { so ->
                val keys = so.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    slotsMap[k] = so.optInt(k, 0).coerceAtLeast(0)
                }
            }
            val anchor = o.optJSONObject("timeAnchor")?.let {
                TimeTrustAnchor(
                    wallTimeMs = it.optLong("wallTimeMs", 0L),
                    elapsedRealtimeMs = it.optLong("elapsedRealtimeMs", 0L),
                    timezoneId = it.optString("timezoneId")
                )
            }
            NightDutyState(
                dutyId = o.optString("dutyId"),
                status = runCatching { NightDutyStatus.valueOf(o.optString("status")) }.getOrDefault(NightDutyStatus.IDLE),
                running = o.optBoolean("running", false),
                stoppedByUser = o.optBoolean("stoppedByUser", false),
                currentProgramIndex = o.optInt("currentProgramIndex", 0),
                currentProgramName = o.optString("currentProgramName"),
                statusReason = o.optString("statusReason"),
                timeAnchor = anchor,
                bossApiUsage = BossApiUsage(
                    totalCalls = o.optInt("bossTotalCalls", 0),
                    maxCalls = o.optInt("bossMaxCalls", NightDutyConstants.DEFAULT_MAX_BOSS_API_CALLS),
                    callsBySlot = slotsMap
                ),
                bossBackoffUntilMs = o.optLong("bossBackoffUntilMs", 0L),
                updatedAtMs = o.optLong("updatedAtMs", 0L),
                lastBatteryPercent = o.optInt("lastBatteryPercent", 100),
                lastCharging = o.optBoolean("lastCharging", true),
                lastNetworkValidated = o.optBoolean("lastNetworkValidated", true)
            )
        }.getOrNull()
    }

    fun encodeMorningReport(report: MorningReport, extraSecrets: List<String> = emptyList()): String {
        val programsArr = JSONArray(report.programs.map { p ->
            val skipObj = JSONObject()
            p.skippedModules.forEach { (k, v) -> skipObj.put(k, ScopeAuditRedactor.redact(v, extraSecrets, 220)) }
            val findArr = JSONArray(p.findings.take(AuditConstants.MAX_FINDINGS_PER_REPORT).map { raw ->
                val f = ScopeAuditRedactor.sanitizeFinding(raw, extraSecrets)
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
            })
            JSONObject()
                .put("entryId", p.entryId)
                .put("programName", ScopeAuditRedactor.redact(p.programName, extraSecrets, 80))
                .put("targetDomain", ScopeAuditRedactor.redact(p.targetDomain, extraSecrets, 128))
                .put("status", p.status.name)
                .put("requestsUsed", p.requestsUsed)
                .put("requestBudget", p.requestBudget)
                .put("completedModules", JSONArray(p.completedModules))
                .put("skippedModules", skipObj)
                .put("heldMajorModules", JSONArray(p.heldMajorModules))
                .put("findings", findArr)
                .put("note", ScopeAuditRedactor.redact(p.note, extraSecrets, 240))
        })
        val queueArr = JSONArray(report.criticalQueue.take(AuditConstants.MAX_MORNING_QUEUE_ITEMS).map { q ->
            JSONObject()
                .put("id", q.id)
                .put("programName", ScopeAuditRedactor.redact(q.programName, extraSecrets, 80))
                .put("profileDigest", q.profileDigest)
                .put("module", q.module)
                .put("target", ScopeAuditRedactor.safeUrlForLog(q.target))
                .put("tier", q.tier.name)
                .put("reason", ScopeAuditRedactor.redact(q.reason, extraSecrets, 240))
                .put("createdAtMs", q.createdAtMs)
                .put("status", q.status.name)
                .put("resolutionNote", ScopeAuditRedactor.redact(q.resolutionNote, extraSecrets, 240))
        })
        val slotsObj = JSONObject()
        report.bossApiUsage.callsBySlot.forEach { (k, v) ->
            slotsObj.put(ScopeAuditRedactor.redact(k, extraSecrets, 48), v.coerceAtLeast(0))
        }
        return JSONObject()
            .put("dutyId", report.dutyId)
            .put("status", report.status.name)
            .put("startTimeMs", report.startTimeMs)
            .put("endTimeMs", report.endTimeMs)
            .put("updatedAtMs", report.updatedAtMs)
            .put("haltedReason", ScopeAuditRedactor.redact(report.haltedReason, extraSecrets, 240))
            .put("programs", programsArr)
            .put("criticalQueue", queueArr)
            .put("bossTotalCalls", report.bossApiUsage.totalCalls)
            .put("bossMaxCalls", report.bossApiUsage.maxCalls)
            .put("bossCallsBySlot", slotsObj)
            .put("limitationsNotice", report.limitationsNotice)
            .toString()
    }

    fun decodeMorningReport(raw: String?): MorningReport? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val o = JSONObject(raw)
            val programsArr = o.optJSONArray("programs") ?: JSONArray()
            val programs = (0 until programsArr.length()).mapNotNull { i ->
                val p = programsArr.optJSONObject(i) ?: return@mapNotNull null
                val skipped = LinkedHashMap<String, String>()
                p.optJSONObject("skippedModules")?.let { sk ->
                    val keys = sk.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        skipped[k] = sk.optString(k)
                    }
                }
                val findArr = p.optJSONArray("findings") ?: JSONArray()
                val findings = (0 until findArr.length()).mapNotNull { j ->
                    val f = findArr.optJSONObject(j) ?: return@mapNotNull null
                    AuditFinding(
                        targetDomain = f.optString("targetDomain"),
                        checkName = f.optString("checkName"),
                        status = runCatching { CheckStatus.valueOf(f.optString("status")) }.getOrDefault(CheckStatus.INCONCLUSIVE),
                        evidence = f.optString("evidence"),
                        timestampMs = f.optLong("timestampMs", 0L),
                        category = f.optString("category", "web"),
                        severity = runCatching { FindingSeverity.valueOf(f.optString("severity")) }.getOrDefault(FindingSeverity.INFO),
                        confidence = runCatching { ConfidenceLevel.valueOf(f.optString("confidence")) }.getOrDefault(ConfidenceLevel.MEDIUM),
                        falsePositiveNote = f.optString("falsePositiveNote")
                    )
                }
                NightDutyProgramReport(
                    entryId = p.optString("entryId"),
                    programName = p.optString("programName"),
                    targetDomain = p.optString("targetDomain"),
                    status = runCatching { NightDutyProgramStatus.valueOf(p.optString("status")) }.getOrDefault(NightDutyProgramStatus.NOT_RUN),
                    requestsUsed = p.optInt("requestsUsed", 0),
                    requestBudget = p.optInt("requestBudget", 0),
                    completedModules = jsonArrayStrings(p.optJSONArray("completedModules")),
                    skippedModules = skipped,
                    heldMajorModules = jsonArrayStrings(p.optJSONArray("heldMajorModules")),
                    findings = findings,
                    note = p.optString("note")
                )
            }
            val queueArr = o.optJSONArray("criticalQueue") ?: JSONArray()
            val queue = (0 until queueArr.length()).mapNotNull { i ->
                val q = queueArr.optJSONObject(i) ?: return@mapNotNull null
                MorningQueueItem(
                    id = q.optString("id"),
                    programName = q.optString("programName"),
                    profileDigest = q.optString("profileDigest"),
                    module = q.optString("module"),
                    target = q.optString("target"),
                    tier = runCatching { PermissionTier.valueOf(q.optString("tier")) }.getOrDefault(PermissionTier.CRITICAL),
                    reason = q.optString("reason"),
                    createdAtMs = q.optLong("createdAtMs", 0L),
                    status = runCatching { MorningQueueStatus.valueOf(q.optString("status")) }.getOrDefault(MorningQueueStatus.PENDING),
                    resolutionNote = q.optString("resolutionNote")
                )
            }
            val slotsMap = LinkedHashMap<String, Int>()
            o.optJSONObject("bossCallsBySlot")?.let { so ->
                val keys = so.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    slotsMap[k] = so.optInt(k, 0).coerceAtLeast(0)
                }
            }
            MorningReport(
                dutyId = o.optString("dutyId"),
                status = runCatching { NightDutyStatus.valueOf(o.optString("status")) }.getOrDefault(NightDutyStatus.IDLE),
                startTimeMs = o.optLong("startTimeMs", 0L),
                endTimeMs = o.optLong("endTimeMs", 0L),
                updatedAtMs = o.optLong("updatedAtMs", 0L),
                haltedReason = o.optString("haltedReason"),
                programs = programs,
                criticalQueue = queue,
                bossApiUsage = BossApiUsage(
                    totalCalls = o.optInt("bossTotalCalls", 0),
                    maxCalls = o.optInt("bossMaxCalls", NightDutyConstants.DEFAULT_MAX_BOSS_API_CALLS),
                    callsBySlot = slotsMap
                ),
                limitationsNotice = o.optString("limitationsNotice", AuditConstants.CHROME_LIMITATION_NOTICE)
            )
        }.getOrNull()
    }

    fun toPlainText(report: MorningReport, extraSecrets: List<String> = emptyList()): String = buildString {
        appendLine("OLENTU Night Duty — Morning Report")
        appendLine("Status: ${report.status.name}")
        if (report.haltedReason.isNotBlank()) {
            appendLine("Note: ${ScopeAuditRedactor.redact(report.haltedReason, extraSecrets, 240)}")
        }
        val done = report.programs.count { it.status == NightDutyProgramStatus.DONE }
        val partial = report.programs.count { it.status == NightDutyProgramStatus.PARTIAL }
        val notRun = report.programs.count {
            it.status == NightDutyProgramStatus.NOT_RUN ||
                it.status == NightDutyProgramStatus.SKIPPED ||
                it.status == NightDutyProgramStatus.BLOCKED
        }
        appendLine("Programs: $done done, $partial partial, $notRun not run/skipped")
        appendLine("Boss API calls: ${report.bossApiUsage.totalCalls}/${report.bossApiUsage.maxCalls}")
        if (report.bossApiUsage.callsBySlot.isNotEmpty()) {
            val breakdown = report.bossApiUsage.callsBySlot.entries.joinToString(", ") { "${it.key}: ${it.value}" }
            appendLine("Boss calls by slot: $breakdown")
        }
        appendLine()
        report.programs.forEach { p ->
            appendLine("Program: ${ScopeAuditRedactor.redact(p.programName, extraSecrets, 80)} [${p.status.name}] (${p.requestsUsed}/${p.requestBudget} req)")
            if (p.note.isNotBlank()) appendLine("  Note: ${ScopeAuditRedactor.redact(p.note, extraSecrets, 220)}")
            p.findings.forEach { raw ->
                val f = ScopeAuditRedactor.sanitizeFinding(raw, extraSecrets)
                appendLine("  - [${f.status.name} | ${f.severity.name}] ${f.checkName}: ${f.evidence}")
            }
            p.skippedModules.forEach { (m, r) ->
                appendLine("  - Skipped $m: ${ScopeAuditRedactor.redact(r, extraSecrets, 200)}")
            }
            if (p.heldMajorModules.isNotEmpty()) {
                appendLine("  - Held MAJOR (boss unavailable): ${p.heldMajorModules.joinToString(", ")}")
            }
        }
        if (report.criticalQueue.isNotEmpty()) {
            appendLine()
            appendLine("Morning Approval Queue (${report.criticalQueue.size}):")
            report.criticalQueue.forEach { q ->
                appendLine("- [${q.status.name} | ${q.tier.name}] ${q.module} on ${ScopeAuditRedactor.safeUrlForLog(q.target)} — ${ScopeAuditRedactor.redact(q.reason, extraSecrets, 180)}")
            }
        }
        appendLine()
        appendLine(report.limitationsNotice)
    }.trim()

    fun encodeProfile(p: ProgramProfile): JSONObject {
        val entries = p.effectiveScopeEntries()
        return JSONObject()
            .put("programName", p.programName)
            .put("platformUsername", p.platformUsername)
            .put("targetUrl", p.targetUrl)
            .put("inScopeDomains", JSONArray(entries.map { it.pattern }))
            .put("scopeEntries", JSONArray(entries.map { JSONObject().put("pattern", it.pattern).put("includeApex", it.includeApex) }))
            .put("excludedDomains", JSONArray(p.excludedDomains))
            .put("redirectApprovedHosts", JSONArray(p.redirectApprovedHosts))
            .put("shopifyCheckoutHosts", JSONArray(p.shopifyCheckoutHosts))
            .put("allowedPorts", JSONArray(p.allowedPorts))
            .put("allowListedPrivateTargets", p.allowListedPrivateTargets)
            .put("automationRulesText", p.automationRulesText)
            .put("rewardInfoText", p.rewardInfoText)
            .put("minRequestIntervalMs", p.minRequestIntervalMs)
            .put("maxRequestsPerRun", p.maxRequestsPerRun)
            .put("authorizedByUser", p.authorizedByUser)
            .put("shopifyModeEnabled", p.shopifyModeEnabled)
            .put("profileVersion", p.profileVersion)
            .put("maxParallelChecks", p.maxParallelChecks)
            .put("moduleStuckTimeoutMs", p.moduleStuckTimeoutMs)
    }

    fun decodeProfile(o: JSONObject): ProgramProfile? = runCatching {
        val domains = jsonArrayStrings(o.optJSONArray("inScopeDomains"))
        val parsedEntries = o.optJSONArray("scopeEntries")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val eo = arr.optJSONObject(i) ?: return@mapNotNull null
                val pat = eo.optString("pattern").trim()
                if (pat.isEmpty()) null else ScopeEntry(pat, eo.optBoolean("includeApex", true))
            }
        }.orEmpty()
        val effDomains = if (domains.isNotEmpty()) domains else parsedEntries.map { it.pattern }
        val effEntries = if (parsedEntries.isNotEmpty()) parsedEntries else effDomains.map { ScopeEntry(it, true) }
        ProgramProfile(
            programName = o.optString("programName"),
            platformUsername = o.optString("platformUsername"),
            targetUrl = o.optString("targetUrl"),
            inScopeDomains = effDomains,
            excludedDomains = jsonArrayStrings(o.optJSONArray("excludedDomains")),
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
            scopeEntries = effEntries,
            redirectApprovedHosts = jsonArrayStrings(o.optJSONArray("redirectApprovedHosts")),
            shopifyCheckoutHosts = jsonArrayStrings(o.optJSONArray("shopifyCheckoutHosts")),
            profileVersion = o.optInt("profileVersion", 1).coerceAtLeast(1),
            maxParallelChecks = o.optInt("maxParallelChecks", AuditConstants.DEFAULT_MAX_PARALLEL_CHECKS),
            moduleStuckTimeoutMs = o.optLong("moduleStuckTimeoutMs", AuditConstants.DEFAULT_MODULE_STUCK_TIMEOUT_MS)
        )
    }.getOrNull()

    private fun encodeEnvelope(e: NightEnvelope): JSONObject = JSONObject()
        .put("id", e.id)
        .put("programName", e.programName)
        .put("profileDigest", e.profileDigest)
        .put("allowedScopeSubset", JSONArray(e.allowedScopeSubset))
        .put("maxRequests", e.maxRequests)
        .put("startTimeMs", e.startTimeMs)
        .put("endTimeMs", e.endTimeMs)
        .put("confirmedByUser", e.confirmedByUser)
        .put("cancelled", e.cancelled)

    private fun decodeEnvelope(o: JSONObject): NightEnvelope? = runCatching {
        NightEnvelope(
            id = o.optString("id"),
            programName = o.optString("programName"),
            profileDigest = o.optString("profileDigest"),
            allowedScopeSubset = jsonArrayStrings(o.optJSONArray("allowedScopeSubset")),
            maxRequests = o.optInt("maxRequests", AuditConstants.DEFAULT_MAX_REQUESTS_PER_RUN),
            startTimeMs = o.optLong("startTimeMs", 0L),
            endTimeMs = o.optLong("endTimeMs", 0L),
            confirmedByUser = o.optBoolean("confirmedByUser", false),
            cancelled = o.optBoolean("cancelled", false)
        )
    }.getOrNull()

    private fun jsonArrayStrings(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { s -> s.isNotEmpty() } }
    }
}

/** Formats an unambiguous strict JSON prompt for [NightDutyBoss] without target instruction injection. */
internal fun normalizeBossDecisionToken(raw: String): String =
    raw.trim().uppercase(Locale.US)
