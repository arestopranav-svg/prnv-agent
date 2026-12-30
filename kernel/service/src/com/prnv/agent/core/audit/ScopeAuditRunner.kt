package com.prnv.agent.core.audit

import com.prnv.agent.core.ChecklistStep
import com.prnv.agent.core.SessionChecklistUiState
import com.prnv.agent.core.StepStatus
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure Kotlin orchestrator separating the Scope-Audit Engine from Android UI.
 * Update 7:
 * - Parallel execution strictly for independent read-only WEB_CHECK modules (fixed pool <= 4).
 * - Never runs Shopify POST queries in parallel or inside a Night Envelope.
 * - Enforces permission tiers (code-only): manual runs prompt user per module at every tier;
 *   Night Envelope auto-approves NORMAL, consults Boss interface for MAJOR, and ALWAYS queues
 *   CRITICAL (or unknown) to the persistent Morning Queue.
 * - Per-module stuck detector (pauses during rate-limit, quota/429, or user approval waits):
 *   cancels old attempt, retries once, then skips as INCONCLUSIVE (never SAFE) and continues.
 * - Atomic checkpoint callback after every module with budget/rate-limit/ledger continuity.
 */
class ScopeAuditRunner(
    private val clock: AuditClock = SystemAuditClock,
    private val transport: AuditTransport = RealAuditTransport()
) {
    data class RunResult(
        val plan: ExecutionPlan,
        val report: AuditReport,
        val resumeState: AuditResumeState?,
        val checklistState: SessionChecklistUiState,
        val heldMajorModules: List<String> = emptyList()
    )

    fun plan(
        profile: ProgramProfile,
        shopifyCredsPresent: Boolean = false
    ): ExecutionPlan {
        val classification = ScopeAuditClassifier.classifyAndDecide(profile)
        return ScopeAuditClassifier.buildExecutionPlan(
            profile = profile,
            classification = classification,
            shopifyCredsPresent = shopifyCredsPresent
        )
    }

    /** Converts an execution plan into OLENTU's existing [SessionChecklistUiState] model. */
    fun toChecklistState(
        plan: ExecutionPlan,
        completedModules: Set<String> = emptySet(),
        activeModule: String? = null,
        haltedNotice: String = "",
        resumable: Boolean = false
    ): SessionChecklistUiState {
        val steps = plan.entries.mapIndexed { idx, entry ->
            val status = when {
                entry.module in completedModules -> StepStatus.DONE
                entry.module == activeModule -> StepStatus.IN_PROGRESS
                else -> StepStatus.PENDING
            }
            ChecklistStep(
                id = "step_${idx + 1}",
                title = "${entry.module} (${entry.target})",
                status = status,
                attempts = if (status == StepStatus.DONE) 1 else 0,
                note = entry.requestTypes.joinToString(", ").ifEmpty { "Manual only" },
                isSideEffect = entry.risky,
                isOriginalGoal = true
            )
        }
        return SessionChecklistUiState(
            sessionId = "audit_${plan.planDigest.take(8)}",
            redactedGoal = "Scope Audit: ${ScopeAuditRedactor.redact(plan.targetHostname, maxChars = 64)}",
            steps = steps,
            currentStepId = steps.firstOrNull { it.status == StepStatus.IN_PROGRESS }?.id,
            usedSteps = completedModules.size,
            maxSteps = plan.entries.size.coerceAtLeast(1),
            resumable = resumable,
            finished = !resumable && plan.entries.isNotEmpty() && completedModules.size >= plan.entries.size,
            notice = haltedNotice.ifEmpty { plan.reason }
        )
    }

    /**
     * Executes approved modules only, under one [ScopeGate] and one [ScopeAuditedHttpClient].
     * On resume:
     * - Skips modules already in [resumeFrom.completedModules] ONLY if target/plan still matches.
     * - ALWAYS rechecks scope and asks fresh per-module approval (never auto-resumes or reuses approvals).
     */
    fun execute(
        profile: ProgramProfile,
        shopifyCreds: ShopifyTestCredentials? = null,
        resumeFrom: AuditResumeState? = null,
        approvalPrompt: (ApprovalRequest) -> ApprovalDecision?,
        onProgress: (SessionChecklistUiState) -> Unit = {},
        registerNavigationLock: Boolean = true,
        runMode: RunMode = RunMode.MANUAL,
        nightEnvelope: NightEnvelope? = null,
        boss: BossApprovalInterface = DefaultDenyBoss,
        stopFlag: AtomicBoolean = AtomicBoolean(false),
        onCheckpoint: (AuditResumeState) -> Unit = {},
        onMorningQueueAdd: (MorningQueueItem) -> Unit = {},
        moduleStuckOverride: ((PlanEntry) -> CheckResult)? = null,
        preRequestGuard: (() -> String?)? = null,
        waitReasonProvider: (() -> String?)? = null,
        onRequestReserved: ((Int) -> Unit)? = null,
        waitPollMs: Long = 1_000L,
        majorEvaluator: ((PlanEntry, ExecutionPlan, ProgramProfile) -> MajorDecisionResult)? = null
    ): RunResult {
        val extraHosts = if (profile.shopifyModeEnabled && shopifyCreds != null && shopifyCreds.ownTestStoreConfirmed) {
            buildSet {
                ShopifyAuditEngine.normalizeStoreDomain(shopifyCreds.storeADomain).takeIf { it.isNotEmpty() }?.let(::add)
                if (shopifyCreds.hasStoreB()) {
                    ShopifyAuditEngine.normalizeStoreDomain(shopifyCreds.storeBDomain).takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        } else emptySet()

        val executionPlan = plan(profile, shopifyCredsPresent = shopifyCreds?.hasStoreACreds() == true)
        val validationErrors = profile.validationErrors()
        if (validationErrors.isNotEmpty()) {
            val report = buildEmptyReport(profile, executionPlan, validationErrors.joinToString(" "))
            return RunResult(executionPlan, report, null, toChecklistState(executionPlan, haltedNotice = report.haltedReason))
        }

        val completed = LinkedHashSet<String>()
        val skippedModules = LinkedHashMap<String, String>()
        val findings = mutableListOf<AuditFinding>()
        val secrets = shopifyCreds?.secretValues().orEmpty()
        val resumeValid = if (resumeFrom != null && resumeFrom.planDigest == executionPlan.planDigest) resumeFrom else null
        val canResume = resumeValid != null
        var priorRequests = 0
        if (resumeValid != null) {
            completed.addAll(resumeValid.completedModules)
            skippedModules.putAll(resumeValid.skippedModules)
            findings.addAll(resumeValid.findings.map { ScopeAuditRedactor.sanitizeFinding(it, secrets) })
            priorRequests = resumeValid.requestsUsed.coerceAtLeast(0)
        }

        // Validate Night Envelope strictly before creating any gate or sending any request.
        val validatedEnvelope: NightEnvelope? = if (runMode == RunMode.NIGHT_ENVELOPE) {
            when (val res = NightEnvelopeValidator.validate(nightEnvelope, profile, clock.nowMs(), priorRequests)) {
                is NightEnvelopeValidator.ValidationResult.Invalid -> {
                    val report = buildEmptyReport(profile, executionPlan, "Night Envelope blocked: ${res.reason}")
                        .copy(totalRequestsSent = priorRequests, findings = findings.toList())
                    return RunResult(executionPlan, report, resumeFrom, toChecklistState(executionPlan, completed, haltedNotice = report.haltedReason, resumable = canResume))
                }
                is NightEnvelopeValidator.ValidationResult.Valid -> res.envelope
            }
        } else null

        val gate = ScopeGate(
            profile = profile,
            extraOwnedShopifyHosts = extraHosts,
            scopeSubset = validatedEnvelope?.allowedScopeSubset
        )
        val waitObserverState = AtomicBoolean(false)
        val activeDetectors = java.util.concurrent.ConcurrentHashMap<String, StuckDetector>()
        val waitObserver: (Boolean) -> Unit = { waiting ->
            waitObserverState.set(waiting)
            val now = clock.nowMs()
            activeDetectors.values.forEach { d -> if (waiting) d.beginWait(now) else d.endWait(now) }
        }
        var buildCheckpointRef: ((String) -> AuditResumeState)? = null
        val httpClient = ScopeAuditedHttpClient(
            scopeGate = gate,
            profile = profile,
            transport = transport,
            clock = clock,
            extraSecretsProvider = { secrets },
            stopFlag = stopFlag,
            nightEnvelope = validatedEnvelope,
            waitObserver = waitObserver,
            preRequestGuard = preRequestGuard,
            waitReasonProvider = waitReasonProvider,
            onRequestReserved = { reserved ->
                onRequestReserved?.invoke(reserved)
                buildCheckpointRef?.invoke("")?.let { cp ->
                    onCheckpoint(cp.copy(requestsUsed = maxOf(cp.requestsUsed, reserved)))
                }
            },
            waitPollMs = waitPollMs
        )
        if (resumeValid != null) {
            // Preserve budget used and rate-limit state across resume — never reset budget!
            httpClient.importInitialBudgetUsed(priorRequests)
            httpClient.importRateLimitSnapshot(resumeValid.rateLimitSnapshot)
            httpClient.importLedger(resumeValid.requestLedger)
        }

        val approvalGate = PlanApprovalGate(clock)
        val remainingEntries = executionPlan.entries.filter {
            it.kind != AuditModuleKind.MANUAL_CHECKLIST_ONLY && it.module !in completed && it.module !in skippedModules
        }

        var haltedReason = ""
        val runId = resumeValid?.runId ?: "run_${UUID.randomUUID().toString().take(10)}"
        val profileDigest = profile.profileDigest()
        val effectiveBudgetLimit = validatedEnvelope?.maxRequests ?: profile.effectiveMaxRequests()

        fun buildCheckpoint(currentHalted: String): AuditResumeState {
            val left = executionPlan.entries
                .filter { it.kind != AuditModuleKind.MANUAL_CHECKLIST_ONLY && it.module !in completed && it.module !in skippedModules }
                .map { it.module }
            return AuditResumeState(
                schemaVersion = AuditConstants.CHECKPOINT_SCHEMA_VERSION,
                runId = runId,
                programName = ScopeAuditRedactor.redact(profile.programName, secrets, 80),
                targetUrl = ScopeAuditRedactor.safeUrlForLog(profile.targetUrl),
                targetDomain = ScopeAuditRedactor.redact(executionPlan.targetHostname, secrets, 128),
                planDigest = executionPlan.planDigest,
                completedModules = completed.toList(),
                findings = findings.take(AuditConstants.MAX_FINDINGS_PER_REPORT),
                requestsUsed = httpClient.requestsSentCount(),
                updatedAtMs = clock.nowMs(),
                haltedReason = ScopeAuditRedactor.redact(currentHalted, secrets, 240),
                remainingModules = left,
                skippedModules = skippedModules.toMap(),
                rateLimitSnapshot = httpClient.exportRateLimitSnapshot(),
                requestLedger = httpClient.exportLedger(),
                sanitizedCachedMeta = mapOf(
                    "targetDomain" to executionPlan.targetHostname,
                    "planDigest" to executionPlan.planDigest
                ),
                profileDigest = profileDigest,
                budgetLimit = effectiveBudgetLimit
            )
        }
        buildCheckpointRef = ::buildCheckpoint
        val heldMajorModules = mutableListOf<String>()

        fun queueMorningItem(entry: PlanEntry, reason: String) {
            onMorningQueueAdd(
                MorningQueueItem(
                    id = "mq_${UUID.randomUUID().toString().take(10)}",
                    programName = profile.programName,
                    profileDigest = profileDigest,
                    module = entry.module,
                    target = entry.target,
                    tier = entry.tier,
                    reason = ScopeAuditRedactor.redact(reason, secrets, 240),
                    createdAtMs = clock.nowMs()
                )
            )
        }

        fun recordSkipped(entry: PlanEntry, reason: String) {
            val safeReason = "SKIPPED: ${ScopeAuditRedactor.redact(reason, secrets, 220)}"
            skippedModules[entry.module] = safeReason
            synchronized(findings) {
                findings.add(
                    ScopeAuditRedactor.sanitizeFinding(
                        AuditFinding(
                            targetDomain = executionPlan.targetHostname,
                            checkName = entry.module,
                            status = CheckStatus.INCONCLUSIVE,
                            evidence = safeReason,
                            timestampMs = clock.nowMs(),
                            category = if (entry.kind == AuditModuleKind.SHOPIFY_READ_ONLY) "shopify" else "web",
                            severity = FindingSeverity.INFO,
                            confidence = ConfidenceLevel.LOW,
                            falsePositiveNote = "Skipped checks are never marked SAFE."
                        ),
                        secrets
                    )
                )
            }
        }

        if (registerNavigationLock) {
            ScopeAuditRuntime.setActiveGate(gate)
        }
        try {
            val webCtx = WebCheckContext(gate, httpClient, clock)
            val approvedParallelWeb = mutableListOf<PlanEntry>()
            val approvedSequential = mutableListOf<PlanEntry>()

            // Phase 1: Scope recheck + tier/approval decision for every remaining module.
            for ((idx, entry) in remainingEntries.withIndex()) {
                if (stopFlag.get()) {
                    haltedReason = "Stopped by user."
                    break
                }
                val scopeCheck = gate.checkUrl(profile.targetUrl)
                if (scopeCheck is ScopeGate.Decision.Blocked) {
                    haltedReason = "Scope check blocked before ${entry.module}: ${scopeCheck.reason}"
                    break
                }
                val guardReason = preRequestGuard?.invoke()
                if (guardReason != null) {
                    haltedReason = guardReason
                    break
                }
                val tier = PermissionTierClassifier.classify(entry.module, entry.kind)
                if (runMode == RunMode.NIGHT_ENVELOPE) {
                    when (tier) {
                        PermissionTier.NORMAL -> {
                            approvalGate.approve(executionPlan, entry)
                        }
                        PermissionTier.MAJOR -> {
                            if (majorEvaluator != null) {
                                val res = majorEvaluator.invoke(entry, executionPlan, profile)
                                when (res.kind) {
                                    MajorDecisionKind.APPROVE -> {
                                        // Recheck stop, guard, scope, envelope, time, and budget AFTER boss reply.
                                        if (stopFlag.get()) {
                                            haltedReason = "Stopped by user."
                                            break
                                        }
                                        val postGuard = preRequestGuard?.invoke()
                                        if (postGuard != null) {
                                            haltedReason = postGuard
                                            break
                                        }
                                        val reScope = gate.checkUrl(profile.targetUrl)
                                        if (reScope is ScopeGate.Decision.Blocked) {
                                            val why = "Scope recheck blocked after boss approval: ${reScope.reason}"
                                            recordSkipped(entry, why)
                                            onCheckpoint(buildCheckpoint(haltedReason))
                                            continue
                                        }
                                        val reEnv = NightEnvelopeValidator.validate(
                                            validatedEnvelope, profile, clock.nowMs(), httpClient.requestsSentCount()
                                        )
                                        if (reEnv is NightEnvelopeValidator.ValidationResult.Invalid) {
                                            haltedReason = "Night Envelope blocked after boss reply: ${reEnv.reason}"
                                            break
                                        }
                                        approvalGate.approve(executionPlan, entry)
                                    }
                                    MajorDecisionKind.DENY_FINAL -> {
                                        val why = "Queued for morning review (MAJOR denied by boss: ${res.reason})."
                                        queueMorningItem(entry, why)
                                        recordSkipped(entry, why)
                                        onCheckpoint(buildCheckpoint(haltedReason))
                                        continue
                                    }
                                    MajorDecisionKind.UNAVAILABLE -> {
                                        // Hold MAJOR action without denying or burning it; continue NORMAL work!
                                        heldMajorModules.add(entry.module)
                                        continue
                                    }
                                }
                            } else {
                                val bd = boss.evaluateMajor(entry, profile.programName, executionPlan.planDigest)
                                if (bd == BossDecision.ALLOW) {
                                    approvalGate.approve(executionPlan, entry)
                                } else {
                                    val why = "Queued for morning review (MAJOR tier denied by default Boss)."
                                    queueMorningItem(entry, why)
                                    recordSkipped(entry, why)
                                    onCheckpoint(buildCheckpoint(haltedReason))
                                    continue
                                }
                            }
                        }
                        PermissionTier.CRITICAL -> {
                            val why = "Queued for morning review (CRITICAL tier is never auto-approved at night)."
                            queueMorningItem(entry, why)
                            recordSkipped(entry, why)
                            onCheckpoint(buildCheckpoint(haltedReason))
                            continue
                        }
                    }
                    // Never run Shopify POST queries at night even if somehow approved.
                    if (entry.kind == AuditModuleKind.SHOPIFY_READ_ONLY || !PermissionTierClassifier.isParallelSafe(entry)) {
                        val why = "Queued for morning review (POST/Shopify queries do not run at night)."
                        queueMorningItem(entry, why)
                        recordSkipped(entry, why)
                        onCheckpoint(buildCheckpoint(haltedReason))
                        continue
                    }
                    approvedParallelWeb.add(entry)
                } else {
                    // Manual mode: ALWAYS prompt the user per module at every tier.
                    val waitDetector = StuckDetector(clock, profile.effectiveModuleStuckTimeoutMs())
                    waitDetector.beginWait(clock.nowMs())
                    val decision = try {
                        approvalPrompt(
                            ApprovalRequest(entry, idx + 1, remainingEntries.size, executionPlan.planDigest, tier)
                        )
                    } finally {
                        waitDetector.endWait(clock.nowMs())
                    }
                    if (stopFlag.get()) {
                        haltedReason = "Stopped by user."
                        break
                    }
                    if (decision != ApprovalDecision.APPROVED) {
                        haltedReason = "Approval declined for ${entry.module}; remaining modules skipped."
                        continue
                    }
                    approvalGate.approve(executionPlan, entry)
                    if (!approvalGate.isApproved(executionPlan, entry)) {
                        haltedReason = "Approval digest mismatch for ${entry.module}."
                        break
                    }
                    if (PermissionTierClassifier.isParallelSafe(entry)) {
                        approvedParallelWeb.add(entry)
                    } else {
                        approvedSequential.add(entry)
                    }
                }
            }

            // Phase 2: Execute independent read-only WEB_CHECK modules in parallel (fixed pool).
            if (approvedParallelWeb.isNotEmpty() && !stopFlag.get()) {
                val poolSize = profile.effectiveMaxParallelChecks().coerceAtMost(approvedParallelWeb.size)
                val workerPool = Executors.newFixedThreadPool(poolSize)
                val attemptPool = Executors.newCachedThreadPool()
                try {
                    val futures = approvedParallelWeb.map { entry ->
                        workerPool.submit(Callable {
                            if (stopFlag.get()) return@Callable
                            onProgress(toChecklistState(executionPlan, completed, activeModule = entry.module, resumable = true))
                            val outcome = runWebModuleWithStuckRetry(
                                entry = entry,
                                targetUrl = profile.targetUrl,
                                webCtx = webCtx,
                                timeoutMs = profile.effectiveModuleStuckTimeoutMs(),
                                stopFlag = stopFlag,
                                attemptPool = attemptPool,
                                activeDetectors = activeDetectors,
                                overrideRunner = moduleStuckOverride
                            )
                            if (stopFlag.get()) return@Callable
                            synchronized(findings) {
                                when (outcome) {
                                    is ModuleExecOutcome.Done -> {
                                        findings.add(
                                            ScopeAuditRedactor.sanitizeFinding(
                                                AuditFinding(
                                                    targetDomain = executionPlan.targetHostname,
                                                    checkName = outcome.result.name,
                                                    status = outcome.result.status,
                                                    evidence = outcome.result.evidence,
                                                    timestampMs = outcome.result.timestampMs,
                                                    category = "web",
                                                    severity = outcome.result.severity,
                                                    confidence = outcome.result.confidence,
                                                    falsePositiveNote = outcome.result.falsePositiveNote
                                                ),
                                                secrets
                                            )
                                        )
                                        completed.add(entry.module)
                                    }
                                    is ModuleExecOutcome.Skipped -> {
                                        recordSkipped(entry, outcome.reason)
                                    }
                                }
                                onCheckpoint(buildCheckpoint(haltedReason))
                            }
                        })
                    }
                    futures.forEach { f ->
                        runCatching { f.get() }
                    }
                } finally {
                    workerPool.shutdownNow()
                    attemptPool.shutdownNow()
                }
            }

            // Phase 3: Execute sequential modules (Shopify read-only POST queries — never parallel!).
            for (entry in approvedSequential) {
                if (stopFlag.get()) {
                    haltedReason = "Stopped by user."
                    break
                }
                if (entry.kind == AuditModuleKind.SHOPIFY_READ_ONLY) {
                    onProgress(toChecklistState(executionPlan, completed, activeModule = entry.module, resumable = true))
                    val shopifyRes = ShopifyAuditEngine.runReadOnlyAudit(
                        profile = profile,
                        creds = shopifyCreds ?: ShopifyTestCredentials(),
                        httpClient = httpClient,
                        clock = clock
                    )
                    shopifyRes.outcomes.forEach { o ->
                        synchronized(findings) {
                            findings.add(
                                ScopeAuditRedactor.sanitizeFinding(
                                    AuditFinding(
                                        targetDomain = executionPlan.targetHostname,
                                        checkName = o.name,
                                        status = o.status,
                                        evidence = "${o.method} ${o.endpoint} -> ${o.actualStatus ?: "ERR"} | ${o.note}",
                                        timestampMs = o.timestampMs,
                                        category = o.category
                                    ),
                                    secrets
                                )
                            )
                        }
                    }
                    if (shopifyRes.customerDataDetected) {
                        haltedReason = shopifyRes.haltedReason
                        onCheckpoint(buildCheckpoint(haltedReason))
                        break
                    }
                    if (shopifyRes.haltedReason.isNotBlank()) {
                        haltedReason = shopifyRes.haltedReason
                    } else {
                        completed.add(entry.module)
                    }
                    onCheckpoint(buildCheckpoint(haltedReason))
                }
            }
        } finally {
            approvalGate.clear()
            activeDetectors.clear()
            if (registerNavigationLock) {
                ScopeAuditRuntime.setActiveGate(null)
            }
        }

        val cappedFindings = findings.take(AuditConstants.MAX_FINDINGS_PER_REPORT)
        val totalActionable = executionPlan.entries.count { it.kind != AuditModuleKind.MANUAL_CHECKLIST_ONLY }
        val isIncomplete = totalActionable > 0 &&
            (completed.size + skippedModules.size) < totalActionable &&
            (haltedReason.isNotBlank() || heldMajorModules.isNotEmpty()) &&
            !haltedReason.contains("customer PII", ignoreCase = true)
        val totalReqs = httpClient.requestsSentCount()

        val report = AuditReport(
            reportId = "rep_${UUID.randomUUID().toString().take(10)}",
            programName = ScopeAuditRedactor.redact(profile.programName, secrets, 80),
            targetDomain = ScopeAuditRedactor.redact(executionPlan.targetHostname, secrets, 128),
            targetType = executionPlan.targetType,
            decision = executionPlan.classification.decision,
            automationStatus = executionPlan.classification.automation,
            rewardStatus = executionPlan.classification.reward,
            createdAtMs = clock.nowMs(),
            totalRequestsSent = totalReqs,
            haltedReason = ScopeAuditRedactor.redact(haltedReason, secrets, 240),
            findings = cappedFindings,
            omittedTestsNotice = if (executionPlan.targetType == TargetType.SHOPIFY_STORE) {
                ShopifyAuditEngine.omittedMutatingTests
            } else emptyList(),
            severityScore = AuditReportCodec.computeSeverityScore(cappedFindings)
        )

        val resumeState = if (isIncomplete) buildCheckpoint(report.haltedReason) else null

        val finalChecklist = toChecklistState(
            executionPlan, completed, activeModule = null, haltedNotice = report.haltedReason, resumable = isIncomplete
        )
        onProgress(finalChecklist)
        return RunResult(executionPlan, report, resumeState, finalChecklist, heldMajorModules.toList())
    }

    private sealed class ModuleExecOutcome {
        data class Done(val result: CheckResult) : ModuleExecOutcome()
        data class Skipped(val reason: String) : ModuleExecOutcome()
    }

    private fun runWebModuleWithStuckRetry(
        entry: PlanEntry,
        targetUrl: String,
        webCtx: WebCheckContext,
        timeoutMs: Long,
        stopFlag: AtomicBoolean,
        attemptPool: java.util.concurrent.ExecutorService,
        activeDetectors: java.util.concurrent.ConcurrentHashMap<String, StuckDetector>,
        overrideRunner: ((PlanEntry) -> CheckResult)?
    ): ModuleExecOutcome {
        var lastReason = "no progress"
        for (attempt in 1..2) {
            if (stopFlag.get()) return ModuleExecOutcome.Skipped("stopped by user")
            val detector = StuckDetector(clock, timeoutMs)
            activeDetectors[entry.module] = detector
            val attemptCancel = AtomicBoolean(false)
            val future: Future<CheckResult> = attemptPool.submit(Callable {
                if (attemptCancel.get() || stopFlag.get()) {
                    CheckResult(entry.module, CheckStatus.INCONCLUSIVE, "Cancelled before start.", clock.nowMs())
                } else {
                    overrideRunner?.invoke(entry) ?: CheckRegistry.run(entry.module, targetUrl, webCtx)
                }
            })
            try {
                while (true) {
                    if (stopFlag.get()) {
                        attemptCancel.set(true)
                        future.cancel(true)
                        return ModuleExecOutcome.Skipped("stopped by user")
                    }
                    try {
                        val res = future.get(minOf(50L, timeoutMs.coerceAtLeast(10L)), TimeUnit.MILLISECONDS)
                        return ModuleExecOutcome.Done(res)
                    } catch (_: TimeoutException) {
                        if (detector.isStuck(clock.nowMs())) {
                            // Cancel old attempt first so it cannot send later before retrying.
                            attemptCancel.set(true)
                            future.cancel(true)
                            lastReason = "module stuck after ${timeoutMs}ms (attempt $attempt)"
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                attemptCancel.set(true)
                future.cancel(true)
                lastReason = "module error: ${e.javaClass.simpleName}"
            } finally {
                activeDetectors.remove(entry.module, detector)
            }
        }
        return ModuleExecOutcome.Skipped("$lastReason (retried once)")
    }

    private fun buildEmptyReport(profile: ProgramProfile, plan: ExecutionPlan, reason: String) = AuditReport(
        reportId = "rep_${UUID.randomUUID().toString().take(10)}",
        programName = ScopeAuditRedactor.redact(profile.programName, maxChars = 80),
        targetDomain = ScopeAuditRedactor.redact(plan.targetHostname, maxChars = 128),
        targetType = plan.targetType,
        decision = plan.classification.decision,
        automationStatus = plan.classification.automation,
        rewardStatus = plan.classification.reward,
        createdAtMs = clock.nowMs(),
        totalRequestsSent = 0,
        haltedReason = ScopeAuditRedactor.redact(reason, maxChars = 240),
        findings = emptyList()
    )
}

/** Redacted JSON, plain-text, diff, and HackerOne-style draft export for Scope-Audit reports. */
object AuditReportCodec {

    /** Weighted severity score across findings (higher means more urgent manual review). */
    fun computeSeverityScore(findings: List<AuditFinding>): Int =
        findings.sumOf { f ->
            when {
                f.status == CheckStatus.SUSPICIOUS -> f.severity.weight.coerceAtLeast(1)
                f.status == CheckStatus.BASELINE && f.severity != FindingSeverity.INFO -> 1
                else -> 0
            }
        }

    /** Compares two reports for the same target to highlight new, resolved, and unchanged findings. */
    fun diffReports(previous: AuditReport, current: AuditReport): AuditReportDiff {
        fun keyOf(f: AuditFinding) = "${f.targetDomain.lowercase()}|${f.checkName.lowercase()}|${f.status.name}"
        val prevMap = previous.findings.associateBy(::keyOf)
        val currMap = current.findings.associateBy(::keyOf)
        val newOnes = current.findings.filter { keyOf(it) !in prevMap }
        val resolved = previous.findings.filter { keyOf(it) !in currMap }
        val unchanged = current.findings.filter { keyOf(it) in prevMap }
        return AuditReportDiff(
            previousReportId = previous.reportId,
            newFindings = newOnes,
            resolvedFindings = resolved,
            unchangedFindings = unchanged
        )
    }

    fun toJson(report: AuditReport, extraSecrets: List<String> = emptyList()): JSONObject {
        val safeFindings = report.findings.take(AuditConstants.MAX_FINDINGS_PER_REPORT).map {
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
        val score = if (report.severityScore > 0) report.severityScore else computeSeverityScore(report.findings)
        return JSONObject()
            .put("schemaVersion", report.schemaVersion)
            .put("reportId", report.reportId)
            .put("programName", ScopeAuditRedactor.redact(report.programName, extraSecrets, 80))
            .put("targetDomain", ScopeAuditRedactor.redact(report.targetDomain, extraSecrets, 128))
            .put("targetType", report.targetType.name)
            .put("decision", report.decision)
            .put("automationStatus", report.automationStatus.name)
            .put("rewardStatus", report.rewardStatus.name)
            .put("createdAtMs", report.createdAtMs)
            .put("totalRequestsSent", report.totalRequestsSent)
            .put("haltedReason", ScopeAuditRedactor.redact(report.haltedReason, extraSecrets, 240))
            .put("limitationsNotice", report.limitationsNotice)
            .put("severityScore", score)
            .put("findings", JSONArray(safeFindings))
            .put("advisoryNotes", JSONArray(report.advisoryNotes.map { ScopeAuditRedactor.redact(it, extraSecrets, 600) }))
            .put("omittedTestsNotice", JSONArray(report.omittedTestsNotice))
    }

    fun fromJson(raw: String): AuditReport? = runCatching {
        val o = JSONObject(raw)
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
        val notesArr = o.optJSONArray("advisoryNotes") ?: JSONArray()
        val notes = (0 until notesArr.length()).map { notesArr.optString(it) }.filter { it.isNotBlank() }
        val omitArr = o.optJSONArray("omittedTestsNotice") ?: JSONArray()
        val omitted = (0 until omitArr.length()).map { omitArr.optString(it) }.filter { it.isNotBlank() }
        val score = o.optInt("severityScore", computeSeverityScore(findings))
        AuditReport(
            schemaVersion = o.optInt("schemaVersion", AuditConstants.REPORT_SCHEMA_VERSION),
            reportId = o.optString("reportId"),
            programName = o.optString("programName"),
            targetDomain = o.optString("targetDomain"),
            targetType = runCatching { TargetType.valueOf(o.optString("targetType")) }.getOrDefault(TargetType.UNCLEAR),
            decision = o.optString("decision"),
            automationStatus = runCatching { AutomationStatus.valueOf(o.optString("automationStatus")) }.getOrDefault(AutomationStatus.UNKNOWN),
            rewardStatus = runCatching { RewardStatus.valueOf(o.optString("rewardStatus")) }.getOrDefault(RewardStatus.UNKNOWN),
            createdAtMs = o.optLong("createdAtMs", 0L),
            totalRequestsSent = o.optInt("totalRequestsSent", 0),
            haltedReason = o.optString("haltedReason"),
            findings = findings,
            advisoryNotes = notes,
            omittedTestsNotice = omitted,
            limitationsNotice = o.optString("limitationsNotice", AuditConstants.CHROME_LIMITATION_NOTICE),
            severityScore = score
        )
    }.getOrNull()

    fun toPlainText(report: AuditReport, extraSecrets: List<String> = emptyList()): String = buildString {
        val score = if (report.severityScore > 0) report.severityScore else computeSeverityScore(report.findings)
        appendLine("OLENTU Scope-Audit Report")
        appendLine("Program: ${ScopeAuditRedactor.redact(report.programName, extraSecrets, 80)}")
        appendLine("Target: ${ScopeAuditRedactor.redact(report.targetDomain, extraSecrets, 128)} (${report.targetType.name})")
        appendLine("Decision: ${report.decision}")
        appendLine("Automation: ${report.automationStatus.name} | Reward: ${report.rewardStatus.name}")
        appendLine("Severity score: $score | Requests sent: ${report.totalRequestsSent}")
        if (report.haltedReason.isNotBlank()) {
            appendLine("Note: ${ScopeAuditRedactor.redact(report.haltedReason, extraSecrets, 240)}")
        }
        appendLine()
        appendLine("Findings (${report.findings.size}):")
        report.findings.forEach { raw ->
            val f = ScopeAuditRedactor.sanitizeFinding(raw, extraSecrets)
            appendLine("- [${f.status.name} | ${f.severity.name} | conf=${f.confidence.name}] ${f.checkName} (${f.targetDomain}): ${f.evidence}")
            if (f.falsePositiveNote.isNotBlank()) {
                appendLine("  FP note: ${f.falsePositiveNote}")
            }
        }
        if (report.advisoryNotes.isNotEmpty()) {
            appendLine()
            appendLine("Advisory AI Notes:")
            report.advisoryNotes.forEach { appendLine("- ${ScopeAuditRedactor.redact(it, extraSecrets, 600)}") }
        }
        if (report.omittedTestsNotice.isNotEmpty()) {
            appendLine()
            appendLine("Omitted Mutating Tests:")
            report.omittedTestsNotice.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine(report.limitationsNotice)
    }.trim()

    /** Exports a redacted HackerOne-style markdown draft for manual review before submission. */
    fun toHackerOneDraft(
        report: AuditReport,
        diff: AuditReportDiff? = null,
        extraSecrets: List<String> = emptyList()
    ): String = buildString {
        val score = if (report.severityScore > 0) report.severityScore else computeSeverityScore(report.findings)
        val suspicious = report.findings.filter { it.status == CheckStatus.SUSPICIOUS }
        val maxSev = suspicious.maxByOrNull { it.severity.weight }?.severity ?: FindingSeverity.INFO
        appendLine("# Draft Security Observation Report — ${ScopeAuditRedactor.redact(report.targetDomain, extraSecrets, 128)}")
        appendLine()
        appendLine("**DRAFT ONLY — Verify every lead manually before submitting to any program.**")
        appendLine()
        appendLine("## Summary")
        appendLine("- **Program:** ${ScopeAuditRedactor.redact(report.programName, extraSecrets, 80)}")
        appendLine("- **Asset:** `${ScopeAuditRedactor.redact(report.targetDomain, extraSecrets, 128)}` (${report.targetType.name})")
        appendLine("- **Highest Lead Severity:** ${maxSev.name} (Risk Score: $score)")
        appendLine("- **Decision:** ${report.decision}")
        appendLine("- **Read-Only Requests Sent:** ${report.totalRequestsSent}")
        if (report.haltedReason.isNotBlank()) {
            appendLine("- **Run Note:** ${ScopeAuditRedactor.redact(report.haltedReason, extraSecrets, 240)}")
        }
        appendLine()
        appendLine("## Findings (${report.findings.size})")
        if (suspicious.isNotEmpty()) {
            appendLine()
            appendLine("### Leads Requiring Manual Verification (${suspicious.size})")
            suspicious.forEachIndexed { idx, raw ->
                val f = ScopeAuditRedactor.sanitizeFinding(raw, extraSecrets)
                appendLine("${idx + 1}. **${f.checkName}** — `${f.severity.name}` (Confidence: `${f.confidence.name}`)")
                appendLine("   - **Evidence:** ${f.evidence}")
                if (f.falsePositiveNote.isNotBlank()) {
                    appendLine("   - **False-Positive Check:** ${f.falsePositiveNote}")
                }
            }
        } else {
            appendLine("- No `SUSPICIOUS` leads were flagged during this read-only run.")
        }
        val other = report.findings.filter { it.status != CheckStatus.SUSPICIOUS }
        if (other.isNotEmpty()) {
            appendLine()
            appendLine("### Baseline & Inconclusive Checks (${other.size})")
            other.forEach { raw ->
                val f = ScopeAuditRedactor.sanitizeFinding(raw, extraSecrets)
                appendLine("- `[${f.status.name}]` **${f.checkName}** (${f.severity.name}, conf=${f.confidence.name}): ${f.evidence}")
            }
        }
        if (diff != null) {
            appendLine()
            appendLine("## Diff vs Previous Run (`${diff.previousReportId}`)")
            appendLine("- **New:** ${diff.newFindings.size}")
            appendLine("- **Resolved:** ${diff.resolvedFindings.size}")
            appendLine("- **Unchanged:** ${diff.unchangedFindings.size}")
        }
        if (report.advisoryNotes.isNotEmpty()) {
            appendLine()
            appendLine("## Advisory Review Notes")
            report.advisoryNotes.forEach { appendLine("- ${ScopeAuditRedactor.redact(it, extraSecrets, 600)}") }
        }
        if (report.omittedTestsNotice.isNotEmpty()) {
            appendLine()
            appendLine("## Omitted Mutating Tests")
            report.omittedTestsNotice.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("## Limitations & Safety Notice")
        appendLine(report.limitationsNotice)
    }.trim()

    fun encodeResume(state: AuditResumeState, extraSecrets: List<String> = emptyList()): String =
        CheckpointCodec.encode(state, extraSecrets)

    fun decodeResume(raw: String?): AuditResumeState? =
        (CheckpointCodec.decodeWithStatus(raw) as? CheckpointCodec.DecodeResult.Ok)?.state
}
