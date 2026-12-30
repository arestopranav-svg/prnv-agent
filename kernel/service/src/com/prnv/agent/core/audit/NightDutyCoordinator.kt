package com.prnv.agent.core.audit

import kotlinx.coroutines.runBlocking
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/** Environmental snapshot interface so Night Duty runs identically in Android Service and JVM tests. */
interface NightDutyEnvironment {
    fun isNetworkValidated(): Boolean
    fun batteryPercent(): Int
    fun isCharging(): Boolean
    fun elapsedRealtimeMs(): Long
    fun timezoneId(): String = TimeZone.getDefault().id
}

/** Persistence boundary implemented by NightDutyStorage on Android and in-memory fakes in tests. */
interface NightDutyPersistence {
    fun loadState(): NightDutyState?
    fun saveState(state: NightDutyState)
    fun loadProgramCheckpoint(entryId: String): AuditResumeState?
    fun saveProgramCheckpoint(entryId: String, state: AuditResumeState?)
    fun loadMorningReport(): MorningReport?
    fun saveMorningReport(report: MorningReport)
    fun loadMorningQueue(): List<MorningQueueItem>
    fun addMorningQueueItem(item: MorningQueueItem)
    fun isStoppedByUser(): Boolean
    fun markStoppedByUser(reason: String)
}

/**
 * Pure Kotlin coordinator for OLENTU Update 8 ("Night Duty").
 * Executes an ordered program queue strictly through [ScopeAuditRunner] / [ScopeAuditedHttpClient]
 * with zero phone taps, zero browser automation, and zero Shopify POST queries at night.
 */
internal class NightDutyCoordinator(
    private val clock: AuditClock = SystemAuditClock,
    private val transport: AuditTransport = RealAuditTransport(),
    private val environment: NightDutyEnvironment,
    private val persistence: NightDutyPersistence,
    private val boss: ApiVaultNightDutyBoss? = null,
    private val waitPollMs: Long = 1_000L,
    private val moduleStuckOverride: ((PlanEntry) -> CheckResult)? = null,
    private val onStatusUpdate: (NightDutyState) -> Unit = {}
) {
    private val runner = ScopeAuditRunner(clock = clock, transport = transport)

    fun run(
        plan: NightDutyPlan,
        stopFlag: AtomicBoolean = AtomicBoolean(false),
        isResume: Boolean = false
    ): MorningReport {
        val existingState = persistence.loadState()?.takeIf { it.dutyId == plan.dutyId }

        // Persistent Stop ALWAYS survives restarts and blocks resume.
        if (stopFlag.get() || persistence.isStoppedByUser() || existingState?.stoppedByUser == true) {
            val stoppedReport = buildStoppedReport(plan, existingState, "Stopped by user.")
            persistence.saveMorningReport(stoppedReport)
            return stoppedReport
        }

        // Verify plan confirmation & window bounds.
        if (!plan.confirmedByUser) {
            return abortWithReport(plan, NightDutyStatus.ERROR, "Night Duty was not confirmed by the user.")
        }
        if (plan.startTimeMs <= 0L || plan.endTimeMs <= plan.startTimeMs) {
            return abortWithReport(plan, NightDutyStatus.ERROR, "Night Duty time window is invalid.")
        }

        // Restore Boss API usage & backoff (never reset Boss counters on resume!).
        if (boss != null && existingState != null) {
            boss.restoreState(existingState.bossApiUsage, existingState.bossBackoffUntilMs)
        }

        val programReports = LinkedHashMap<String, NightDutyProgramReport>()
        val existingReport = persistence.loadMorningReport()?.takeIf { it.dutyId == plan.dutyId }
        plan.entries.forEach { entry ->
            val prior = existingReport?.programs?.firstOrNull { it.entryId == entry.id }
            programReports[entry.id] = prior ?: NightDutyProgramReport(
                entryId = entry.id,
                programName = entry.profile.programName,
                targetDomain = ScopeAuditClassifier.classifyAndDecide(entry.profile).targetHostname,
                status = NightDutyProgramStatus.NOT_RUN,
                requestBudget = entry.requestBudget.coerceAtMost(entry.profile.effectiveMaxRequests())
            )
        }

        var state = NightDutyState(
            dutyId = plan.dutyId,
            status = NightDutyStatus.RUNNING,
            running = true,
            stoppedByUser = false,
            currentProgramIndex = existingState?.currentProgramIndex ?: 0,
            currentProgramName = "",
            statusReason = if (isResume) "Resuming Night Duty…" else "Starting Night Duty…",
            timeAnchor = existingState?.timeAnchor ?: newAnchor(),
            bossApiUsage = boss?.currentUsage() ?: existingState?.bossApiUsage ?: BossApiUsage(maxCalls = plan.effectiveMaxBossCalls()),
            bossBackoffUntilMs = boss?.currentBackoffUntilMs() ?: existingState?.bossBackoffUntilMs ?: 0L,
            updatedAtMs = clock.nowMs(),
            lastBatteryPercent = environment.batteryPercent(),
            lastCharging = environment.isCharging(),
            lastNetworkValidated = environment.isNetworkValidated()
        )

        // Check time trust immediately on resume before doing anything.
        if (isResume && existingState != null) {
            if (!existingState.running) {
                return existingReport ?: buildStoppedReport(plan, existingState, "Night Duty is not marked running.")
            }
            val trust = TimeTrustChecker.check(
                anchor = existingState.timeAnchor,
                nowWallMs = clock.nowMs(),
                nowElapsedMs = environment.elapsedRealtimeMs(),
                currentTimezoneId = environment.timezoneId()
            )
            if (trust is TimeTrustChecker.Result.Untrusted) {
                state = state.copy(
                    status = NightDutyStatus.PAUSED_TIME_UNTRUSTED,
                    running = true,
                    statusReason = trust.reason,
                    updatedAtMs = clock.nowMs()
                )
                return persistAll(plan, state, programReports)
            }
        }

        fun checkHardGuard(): String? {
            if (stopFlag.get() || persistence.isStoppedByUser()) {
                return "Stopped by user."
            }
            val now = clock.nowMs()
            val trust = TimeTrustChecker.check(
                anchor = state.timeAnchor,
                nowWallMs = now,
                nowElapsedMs = environment.elapsedRealtimeMs(),
                currentTimezoneId = environment.timezoneId()
            )
            if (trust is TimeTrustChecker.Result.Untrusted) {
                state = state.copy(
                    status = NightDutyStatus.PAUSED_TIME_UNTRUSTED,
                    statusReason = trust.reason,
                    updatedAtMs = now
                )
                return trust.reason
            }
            if (now > plan.endTimeMs) {
                return "Night Duty window ended."
            }
            // Refresh monotonic anchor periodically when time is confirmed trusted.
            state = state.copy(timeAnchor = newAnchor(), updatedAtMs = now)
            return null
        }

        fun checkWaitReason(): String? {
            if (!environment.isNetworkValidated()) {
                state = state.copy(
                    status = NightDutyStatus.PAUSED_OFFLINE,
                    lastNetworkValidated = false,
                    statusReason = "Paused: waiting for validated internet connection.",
                    updatedAtMs = clock.nowMs()
                )
                onStatusUpdate(state)
                persistence.saveState(state)
                return state.statusReason
            }
            val pct = environment.batteryPercent()
            val charging = environment.isCharging()
            if (!charging && pct < plan.effectiveMinBattery()) {
                state = state.copy(
                    status = NightDutyStatus.PAUSED_BATTERY,
                    lastBatteryPercent = pct,
                    lastCharging = false,
                    statusReason = "Paused: battery $pct% below ${plan.effectiveMinBattery()}% threshold (not charging).",
                    updatedAtMs = clock.nowMs()
                )
                onStatusUpdate(state)
                persistence.saveState(state)
                return state.statusReason
            }
            if (state.status != NightDutyStatus.RUNNING) {
                state = state.copy(
                    status = NightDutyStatus.RUNNING,
                    lastNetworkValidated = true,
                    lastBatteryPercent = pct,
                    lastCharging = charging,
                    statusReason = "Running ${state.currentProgramName}".trim(),
                    updatedAtMs = clock.nowMs()
                )
                onStatusUpdate(state)
                persistence.saveState(state)
            }
            return null
        }

        persistAll(plan, state, programReports)

        // Wait until start time (bounded by stopFlag & time trust).
        while (clock.nowMs() < plan.startTimeMs) {
            val guard = checkHardGuard()
            if (guard != null) {
                val finalStatus = when {
                    stopFlag.get() || persistence.isStoppedByUser() -> NightDutyStatus.STOPPED
                    guard.contains("time cannot be trusted", ignoreCase = true) -> NightDutyStatus.PAUSED_TIME_UNTRUSTED
                    else -> NightDutyStatus.EXPIRED
                }
                state = state.copy(
                    status = finalStatus,
                    running = finalStatus == NightDutyStatus.PAUSED_TIME_UNTRUSTED,
                    stoppedByUser = finalStatus == NightDutyStatus.STOPPED,
                    statusReason = guard,
                    updatedAtMs = clock.nowMs()
                )
                return persistAll(plan, state, programReports)
            }
            val remain = (plan.startTimeMs - clock.nowMs()).coerceAtLeast(0L)
            state = state.copy(
                status = NightDutyStatus.PAUSED_WAITING_FOR_WINDOW,
                statusReason = "Waiting for Night Duty start window (${(remain / 1000L).coerceAtLeast(1L)}s)…",
                updatedAtMs = clock.nowMs()
            )
            onStatusUpdate(state)
            persistence.saveState(state)
            clock.sleepMs(minOf(remain, waitPollMs.coerceIn(50L, NightDutyConstants.NETWORK_RETRY_POLL_MS)))
        }

        // Check if already expired before starting.
        if (clock.nowMs() > plan.endTimeMs) {
            state = state.copy(
                status = NightDutyStatus.EXPIRED,
                running = false,
                statusReason = "Night Duty window has already expired.",
                updatedAtMs = clock.nowMs()
            )
            return persistAll(plan, state, programReports)
        }

        // Sequential queue execution: one program at a time.
        for ((index, entry) in plan.entries.withIndex()) {
            val existingProg = programReports[entry.id]
            if (existingProg != null &&
                (existingProg.status == NightDutyProgramStatus.DONE ||
                    existingProg.status == NightDutyProgramStatus.BLOCKED ||
                    existingProg.status == NightDutyProgramStatus.SKIPPED)
            ) {
                continue
            }

            val hardGuard = checkHardGuard()
            if (hardGuard != null) {
                val finalStatus = statusForGuard(hardGuard, stopFlag)
                state = state.copy(
                    status = finalStatus,
                    running = finalStatus == NightDutyStatus.PAUSED_TIME_UNTRUSTED,
                    stoppedByUser = finalStatus == NightDutyStatus.STOPPED,
                    statusReason = hardGuard,
                    updatedAtMs = clock.nowMs()
                )
                return persistAll(plan, state, programReports)
            }

            // Block ineligible programs with explicit reasons.
            val blockReasons = entry.blockReasons()
            if (blockReasons.isNotEmpty()) {
                programReports[entry.id] = NightDutyProgramReport(
                    entryId = entry.id,
                    programName = entry.profile.programName,
                    targetDomain = ScopeAuditClassifier.classifyAndDecide(entry.profile).targetHostname,
                    status = NightDutyProgramStatus.BLOCKED,
                    requestBudget = entry.requestBudget,
                    note = blockReasons.joinToString(" ")
                )
                persistAll(plan, state, programReports)
                continue
            }

            val priorCheckpoint = persistence.loadProgramCheckpoint(entry.id)
            val envCheck = NightEnvelopeValidator.validate(
                envelope = entry.envelope,
                profile = entry.profile,
                nowMs = clock.nowMs(),
                requestsUsed = priorCheckpoint?.requestsUsed ?: 0
            )
            if (envCheck is NightEnvelopeValidator.ValidationResult.Invalid) {
                programReports[entry.id] = NightDutyProgramReport(
                    entryId = entry.id,
                    programName = entry.profile.programName,
                    targetDomain = ScopeAuditClassifier.classifyAndDecide(entry.profile).targetHostname,
                    status = if (envCheck.reason.contains("budget", ignoreCase = true)) {
                        NightDutyProgramStatus.PARTIAL
                    } else {
                        NightDutyProgramStatus.SKIPPED
                    },
                    requestsUsed = priorCheckpoint?.requestsUsed ?: 0,
                    requestBudget = entry.requestBudget,
                    completedModules = priorCheckpoint?.completedModules.orEmpty(),
                    skippedModules = priorCheckpoint?.skippedModules.orEmpty(),
                    findings = priorCheckpoint?.findings.orEmpty(),
                    note = "Envelope check failed: ${envCheck.reason}"
                )
                persistAll(plan, state, programReports)
                continue
            }

            state = state.copy(
                status = NightDutyStatus.RUNNING,
                currentProgramIndex = index,
                currentProgramName = entry.profile.programName,
                statusReason = "Running ${entry.profile.programName} (${index + 1}/${plan.entries.size})",
                updatedAtMs = clock.nowMs()
            )
            programReports[entry.id] = (programReports[entry.id] ?: NightDutyProgramReport(
                entryId = entry.id,
                programName = entry.profile.programName,
                targetDomain = ScopeAuditClassifier.classifyAndDecide(entry.profile).targetHostname,
                status = NightDutyProgramStatus.RUNNING,
                requestBudget = entry.requestBudget
            )).copy(status = NightDutyProgramStatus.RUNNING)
            persistAll(plan, state, programReports)

            // Wait cleanly if offline or low battery before starting program (still bounded by endTimeMs).
            while (true) {
                val g = checkHardGuard()
                if (g != null) {
                    val finalStatus = statusForGuard(g, stopFlag)
                    state = state.copy(
                        status = finalStatus,
                        running = finalStatus == NightDutyStatus.PAUSED_TIME_UNTRUSTED,
                        stoppedByUser = finalStatus == NightDutyStatus.STOPPED,
                        statusReason = g,
                        updatedAtMs = clock.nowMs()
                    )
                    return persistAll(plan, state, programReports)
                }
                val waitWhy = checkWaitReason() ?: break
                persistAll(plan, state.copy(statusReason = waitWhy), programReports)
                val poll = waitPollMs.coerceIn(50L, NightDutyConstants.NETWORK_RETRY_POLL_MS)
                val remain = (plan.endTimeMs - clock.nowMs()).coerceAtLeast(0L)
                if (remain <= 0L) break
                clock.sleepMs(minOf(poll, remain))
            }

            val runResult = try {
                runner.execute(
                    profile = entry.profile,
                    shopifyCreds = null, // Never run Shopify credentials/POST queries at night!
                    resumeFrom = priorCheckpoint,
                    approvalPrompt = { ApprovalDecision.REJECTED }, // Never used in NIGHT_ENVELOPE mode.
                    registerNavigationLock = false, // Night Duty is HTTP-only, no browser/tap automation.
                    runMode = RunMode.NIGHT_ENVELOPE,
                    nightEnvelope = entry.envelope,
                    boss = DefaultDenyBoss,
                    stopFlag = stopFlag,
                    onCheckpoint = { cp ->
                        persistence.saveProgramCheckpoint(entry.id, cp)
                        programReports[entry.id] = NightDutyProgramReport(
                            entryId = entry.id,
                            programName = entry.profile.programName,
                            targetDomain = cp.targetDomain,
                            status = NightDutyProgramStatus.RUNNING,
                            requestsUsed = cp.requestsUsed,
                            requestBudget = entry.requestBudget,
                            completedModules = cp.completedModules,
                            skippedModules = cp.skippedModules,
                            findings = cp.findings,
                            note = cp.haltedReason
                        )
                        persistence.saveMorningReport(buildMorningReport(plan, state, programReports))
                    },
                    onMorningQueueAdd = { item -> persistence.addMorningQueueItem(item) },
                    moduleStuckOverride = moduleStuckOverride,
                    preRequestGuard = ::checkHardGuard,
                    waitReasonProvider = ::checkWaitReason,
                    onRequestReserved = { reserved ->
                        val cur = programReports[entry.id]
                        if (cur != null && reserved > cur.requestsUsed) {
                            programReports[entry.id] = cur.copy(requestsUsed = reserved)
                        }
                    },
                    waitPollMs = waitPollMs,
                    majorEvaluator = { planEntry, execPlan, prof ->
                        evaluateMajorWithBoss(planEntry, execPlan, prof, stopFlag) { updatedUsage, updatedBackoff ->
                            state = state.copy(
                                bossApiUsage = updatedUsage,
                                bossBackoffUntilMs = updatedBackoff,
                                updatedAtMs = clock.nowMs()
                            )
                            persistence.saveState(state)
                        }
                    }
                )
            } catch (e: Exception) {
                val safeErr = ScopeAuditRedactor.redact(e.javaClass.simpleName, maxChars = 80)
                programReports[entry.id] = NightDutyProgramReport(
                    entryId = entry.id,
                    programName = entry.profile.programName,
                    targetDomain = ScopeAuditClassifier.classifyAndDecide(entry.profile).targetHostname,
                    status = NightDutyProgramStatus.SKIPPED,
                    requestsUsed = persistence.loadProgramCheckpoint(entry.id)?.requestsUsed ?: 0,
                    requestBudget = entry.requestBudget,
                    note = "Skipped after unexpected error: $safeErr"
                )
                persistAll(plan, state, programReports)
                continue
            }

            // Persist final checkpoint/report for this program.
            persistence.saveProgramCheckpoint(entry.id, runResult.resumeState)
            val totalActionable = runResult.plan.entries.count { it.kind != AuditModuleKind.MANUAL_CHECKLIST_ONLY }
            val completedCount = runResult.report.findings.count { !it.evidence.startsWith("SKIPPED:") }
            val skippedMap = runResult.resumeState?.skippedModules
                ?: runResult.report.findings
                    .filter { it.evidence.startsWith("SKIPPED:") }
                    .associate { it.checkName to it.evidence }
            val progStatus = when {
                stopFlag.get() || persistence.isStoppedByUser() -> NightDutyProgramStatus.PARTIAL
                runResult.heldMajorModules.isNotEmpty() -> NightDutyProgramStatus.PARTIAL
                runResult.resumeState != null -> NightDutyProgramStatus.PARTIAL
                totalActionable == 0 -> NightDutyProgramStatus.SKIPPED
                completedCount == 0 && skippedMap.isNotEmpty() -> NightDutyProgramStatus.SKIPPED
                else -> NightDutyProgramStatus.DONE
            }
            programReports[entry.id] = NightDutyProgramReport(
                entryId = entry.id,
                programName = entry.profile.programName,
                targetDomain = runResult.report.targetDomain,
                status = progStatus,
                requestsUsed = runResult.report.totalRequestsSent,
                requestBudget = entry.requestBudget,
                completedModules = runResult.resumeState?.completedModules
                    ?: runResult.report.findings.filterNot { it.evidence.startsWith("SKIPPED:") }.map { it.checkName },
                skippedModules = skippedMap,
                heldMajorModules = runResult.heldMajorModules,
                findings = runResult.report.findings,
                note = runResult.report.haltedReason
            )
            state = state.copy(
                bossApiUsage = boss?.currentUsage() ?: state.bossApiUsage,
                bossBackoffUntilMs = boss?.currentBackoffUntilMs() ?: state.bossBackoffUntilMs,
                updatedAtMs = clock.nowMs()
            )
            persistAll(plan, state, programReports)

            // If stopped, expired, or clock untrusted mid-program, halt the queue immediately.
            if (stopFlag.get() || persistence.isStoppedByUser()) {
                state = state.copy(
                    status = NightDutyStatus.STOPPED,
                    running = false,
                    stoppedByUser = true,
                    statusReason = "Stopped by user.",
                    updatedAtMs = clock.nowMs()
                )
                return persistAll(plan, state, programReports)
            }
            if (state.status == NightDutyStatus.PAUSED_TIME_UNTRUSTED) {
                return persistAll(plan, state, programReports)
            }
            if (clock.nowMs() > plan.endTimeMs) {
                state = state.copy(
                    status = NightDutyStatus.EXPIRED,
                    running = false,
                    statusReason = "Night Duty window ended.",
                    updatedAtMs = clock.nowMs()
                )
                return persistAll(plan, state, programReports)
            }
        }

        state = state.copy(
            status = NightDutyStatus.COMPLETED,
            running = false,
            stoppedByUser = false,
            currentProgramName = "",
            statusReason = "Night Duty finished.",
            updatedAtMs = clock.nowMs()
        )
        return persistAll(plan, state, programReports)
    }

    private fun evaluateMajorWithBoss(
        entry: PlanEntry,
        execPlan: ExecutionPlan,
        profile: ProgramProfile,
        stopFlag: AtomicBoolean,
        onBossState: (BossApiUsage, Long) -> Unit
    ): MajorDecisionResult {
        val activeBoss = boss
            ?: return MajorDecisionResult(MajorDecisionKind.DENY_FINAL, "No API Boss configured.")
        val req = BossActionRequest(
            actionId = "${execPlan.planDigest.take(12)}_${entry.id}",
            programName = profile.programName,
            profileVersion = profile.profileVersion,
            targetHost = execPlan.targetHostname,
            module = entry.module,
            requestTypes = entry.requestTypes,
            estimatedRequests = entry.estimatedRequestCount,
            tier = PermissionTierClassifier.classify(entry.module, entry.kind),
            planDigest = execPlan.planDigest
        )
        val decision = runBlocking {
            activeBoss.evaluateMajor(req, stopFlag)
        }
        onBossState(activeBoss.currentUsage(), activeBoss.currentBackoffUntilMs())
        return decision
    }

    private fun statusForGuard(reason: String, stopFlag: AtomicBoolean): NightDutyStatus = when {
        stopFlag.get() || persistence.isStoppedByUser() -> NightDutyStatus.STOPPED
        reason.contains("time cannot be trusted", ignoreCase = true) ||
            reason.contains("clock", ignoreCase = true) ||
            reason.contains("time zone", ignoreCase = true) -> NightDutyStatus.PAUSED_TIME_UNTRUSTED
        else -> NightDutyStatus.EXPIRED
    }

    private fun newAnchor() = TimeTrustAnchor(
        wallTimeMs = clock.nowMs(),
        elapsedRealtimeMs = environment.elapsedRealtimeMs(),
        timezoneId = environment.timezoneId()
    )

    private fun buildMorningReport(
        plan: NightDutyPlan,
        state: NightDutyState,
        programReports: Map<String, NightDutyProgramReport>
    ): MorningReport = MorningReport(
        dutyId = plan.dutyId,
        status = state.status,
        startTimeMs = plan.startTimeMs,
        endTimeMs = plan.endTimeMs,
        updatedAtMs = clock.nowMs(),
        haltedReason = state.statusReason,
        programs = plan.entries.mapNotNull { programReports[it.id] },
        criticalQueue = persistence.loadMorningQueue(),
        bossApiUsage = state.bossApiUsage
    )

    private fun persistAll(
        plan: NightDutyPlan,
        state: NightDutyState,
        programReports: Map<String, NightDutyProgramReport>
    ): MorningReport {
        persistence.saveState(state)
        onStatusUpdate(state)
        val report = buildMorningReport(plan, state, programReports)
        persistence.saveMorningReport(report)
        return report
    }

    private fun abortWithReport(plan: NightDutyPlan, status: NightDutyStatus, reason: String): MorningReport {
        val state = NightDutyState(
            dutyId = plan.dutyId,
            status = status,
            running = false,
            stoppedByUser = false,
            statusReason = reason,
            updatedAtMs = clock.nowMs()
        )
        persistence.saveState(state)
        onStatusUpdate(state)
        val report = MorningReport(
            dutyId = plan.dutyId,
            status = status,
            startTimeMs = plan.startTimeMs,
            endTimeMs = plan.endTimeMs,
            updatedAtMs = clock.nowMs(),
            haltedReason = reason,
            programs = plan.entries.map {
                NightDutyProgramReport(
                    entryId = it.id,
                    programName = it.profile.programName,
                    targetDomain = ScopeAuditClassifier.classifyAndDecide(it.profile).targetHostname,
                    status = NightDutyProgramStatus.NOT_RUN,
                    requestBudget = it.requestBudget
                )
            },
            criticalQueue = persistence.loadMorningQueue(),
            bossApiUsage = BossApiUsage(maxCalls = plan.effectiveMaxBossCalls())
        )
        persistence.saveMorningReport(report)
        return report
    }

    private fun buildStoppedReport(
        plan: NightDutyPlan,
        existingState: NightDutyState?,
        reason: String
    ): MorningReport {
        val state = (existingState ?: NightDutyState(dutyId = plan.dutyId)).copy(
            status = NightDutyStatus.STOPPED,
            running = false,
            stoppedByUser = true,
            statusReason = reason,
            updatedAtMs = clock.nowMs()
        )
        persistence.saveState(state)
        onStatusUpdate(state)
        val prior = persistence.loadMorningReport()?.takeIf { it.dutyId == plan.dutyId }
        return prior?.copy(
            status = NightDutyStatus.STOPPED,
            updatedAtMs = clock.nowMs(),
            haltedReason = reason,
            criticalQueue = persistence.loadMorningQueue(),
            bossApiUsage = state.bossApiUsage
        ) ?: MorningReport(
            dutyId = plan.dutyId,
            status = NightDutyStatus.STOPPED,
            startTimeMs = plan.startTimeMs,
            endTimeMs = plan.endTimeMs,
            updatedAtMs = clock.nowMs(),
            haltedReason = reason,
            programs = plan.entries.map {
                NightDutyProgramReport(
                    entryId = it.id,
                    programName = it.profile.programName,
                    targetDomain = ScopeAuditClassifier.classifyAndDecide(it.profile).targetHostname,
                    status = NightDutyProgramStatus.NOT_RUN,
                    requestBudget = it.requestBudget
                )
            },
            criticalQueue = persistence.loadMorningQueue(),
            bossApiUsage = state.bossApiUsage
        )
    }
}
