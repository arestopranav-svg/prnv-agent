package com.prnv.agent

import com.prnv.agent.core.ApiKeySlot
import com.prnv.agent.core.ApiVaultPolicy
import com.prnv.agent.core.GeminiClient
import com.prnv.agent.core.VaultProvider
import com.prnv.agent.core.audit.ApiVaultNightDutyBoss
import com.prnv.agent.core.audit.AuditClock
import com.prnv.agent.core.audit.AuditFinding
import com.prnv.agent.core.audit.AuditResumeState
import com.prnv.agent.core.audit.AuditTransport
import com.prnv.agent.core.audit.BossActionRequest
import com.prnv.agent.core.audit.BossApiUsage
import com.prnv.agent.core.audit.BossLlmCaller
import com.prnv.agent.core.audit.CheckResult
import com.prnv.agent.core.audit.CheckStatus
import com.prnv.agent.core.audit.MajorDecisionKind
import com.prnv.agent.core.audit.MorningQueueItem
import com.prnv.agent.core.audit.MorningReport
import com.prnv.agent.core.audit.NightDutyCodec
import com.prnv.agent.core.audit.NightDutyCoordinator
import com.prnv.agent.core.audit.NightDutyEnvironment
import com.prnv.agent.core.audit.NightDutyPersistence
import com.prnv.agent.core.audit.NightDutyPlan
import com.prnv.agent.core.audit.NightDutyProgramStatus
import com.prnv.agent.core.audit.NightDutyQueueEntry
import com.prnv.agent.core.audit.NightDutyState
import com.prnv.agent.core.audit.NightDutyStatus
import com.prnv.agent.core.audit.NightEnvelope
import com.prnv.agent.core.audit.PermissionTier
import com.prnv.agent.core.audit.ProgramProfile
import com.prnv.agent.core.audit.RawHttpResponse
import com.prnv.agent.core.audit.RawTlsInfo
import com.prnv.agent.core.audit.ScopeEntry
import com.prnv.agent.core.audit.StrictBossReplyParser
import com.prnv.agent.core.audit.SystemAuditClock
import com.prnv.agent.core.audit.TimeTrustAnchor
import com.prnv.agent.core.audit.TimeTrustChecker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Unit tests for OLENTU Update 8 ("Night Duty").
 * Uses strictly fake clocks, fake network/battery, fake transports, and fake Boss LLM callers.
 */
class Update8NightDutyTest {

    private class FakeClock(
        startWallMs: Long = 1_760_000_000_000L,
        startElapsedMs: Long = 10_000L,
        private val onSleep: ((Long) -> Unit)? = null
    ) : AuditClock {
        val wall = AtomicLong(startWallMs)
        val elapsed = AtomicLong(startElapsedMs)
        val sleeps = CopyOnWriteArrayList<Long>()
        override fun nowMs(): Long = wall.get()
        override fun sleepMs(ms: Long) {
            sleeps.add(ms)
            if (ms > 0L) {
                wall.addAndGet(ms)
                elapsed.addAndGet(ms)
            }
            onSleep?.invoke(ms)
        }
        fun advance(ms: Long) {
            wall.addAndGet(ms)
            elapsed.addAndGet(ms)
        }
    }

    private class FakeEnv(
        private val clock: FakeClock,
        @Volatile var networkValidated: Boolean = true,
        @Volatile var batteryPct: Int = 85,
        @Volatile var charging: Boolean = false,
        @Volatile var tzId: String = "UTC"
    ) : NightDutyEnvironment {
        override fun isNetworkValidated(): Boolean = networkValidated
        override fun batteryPercent(): Int = batteryPct
        override fun isCharging(): Boolean = charging
        override fun elapsedRealtimeMs(): Long = clock.elapsed.get()
        override fun timezoneId(): String = tzId
    }

    private class InMemoryPersistence : NightDutyPersistence {
        var state: NightDutyState? = null
        val checkpoints = LinkedHashMap<String, AuditResumeState>()
        var report: MorningReport? = null
        val queue = CopyOnWriteArrayList<MorningQueueItem>()
        var stopped = false

        override fun loadState(): NightDutyState? = state
        override fun saveState(state: NightDutyState) { this.state = state }
        override fun loadProgramCheckpoint(entryId: String): AuditResumeState? = checkpoints[entryId]
        override fun saveProgramCheckpoint(entryId: String, state: AuditResumeState?) {
            if (state == null) checkpoints.remove(entryId) else checkpoints[entryId] = state
        }
        override fun loadMorningReport(): MorningReport? = report
        override fun saveMorningReport(report: MorningReport) { this.report = report }
        override fun loadMorningQueue(): List<MorningQueueItem> = queue.toList()
        override fun addMorningQueueItem(item: MorningQueueItem) { queue.add(item) }
        override fun isStoppedByUser(): Boolean = stopped
        override fun markStoppedByUser(reason: String) {
            stopped = true
            state = state?.copy(status = NightDutyStatus.STOPPED, running = false, stoppedByUser = true, statusReason = reason)
        }
    }

    private class FakeTransport(
        private val onCall: (String, String) -> RawHttpResponse = { _, _ ->
            RawHttpResponse(
                200,
                mapOf("content-type" to listOf("text/html"), "strict-transport-security" to listOf("max-age=31536000")),
                "<html><body>ok</body></html>"
            )
        }
    ) : AuditTransport {
        val calls = CopyOnWriteArrayList<Pair<String, String>>()
        override fun execute(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
            maxBodyBytes: Int
        ): RawHttpResponse {
            calls.add(method to url)
            return onCall(method, url)
        }

        override fun inspectTls(host: String, port: Int, timeoutMs: Int): RawTlsInfo =
            RawTlsInfo("TLSv1.3", System.currentTimeMillis() + 86_400_000L * 30, listOf(host), host)

        override fun rawHttpGetHeadersOnly(
            host: String,
            port: Int,
            path: String,
            headers: Map<String, String>,
            timeoutMs: Int
        ): RawHttpResponse {
            calls.add("GET_RAW" to "http://$host$path")
            return RawHttpResponse(301, mapOf("location" to listOf("https://$host/")), "")
        }
    }

    private class FakeBossCaller(
        private var slots: List<ApiKeySlot>,
        private val handler: (ApiKeySlot, String, String) -> GeminiClient.Outcome
    ) : BossLlmCaller {
        val calledSlots = CopyOnWriteArrayList<String>()
        val payloadsSeen = CopyOnWriteArrayList<String>()
        override fun loadSlots(): List<ApiKeySlot> = slots
        override fun onSlotUpdated(slot: ApiKeySlot) {
            slots = slots.map { if (it.slotKey == slot.slotKey) slot else it }
        }
        override suspend fun callSlot(
            slot: ApiKeySlot,
            systemPrompt: String,
            redactedActionPayload: String,
            timeoutMs: Long,
            stopFlag: AtomicBoolean
        ): GeminiClient.Outcome {
            calledSlots.add(slot.label)
            payloadsSeen.add(redactedActionPayload)
            return handler(slot, systemPrompt, redactedActionPayload)
        }
    }

    private fun slotsWith(geminiKey: String = "AIzaTestKey1234567890", groqKey: String = "gsk_TestGroqKey1234567890", openRouterKey: String = "sk-or-v1-TestKey1234567890123"): List<ApiKeySlot> {
        var s = ApiVaultPolicy.createEmptySlots()
        if (geminiKey.isNotEmpty()) s = ApiVaultPolicy.updateSlot(s, VaultProvider.GEMINI, 1, apiKey = geminiKey)
        if (groqKey.isNotEmpty()) s = ApiVaultPolicy.updateSlot(s, VaultProvider.GROQ, 1, apiKey = groqKey)
        if (openRouterKey.isNotEmpty()) s = ApiVaultPolicy.updateSlot(s, VaultProvider.OPENROUTER, 1, apiKey = openRouterKey)
        return s
    }

    private fun validProfile(name: String = "DemoProg", domain: String = "example.com", maxReqs: Int = 40, shopify: Boolean = false): ProgramProfile =
        ProgramProfile(
            programName = name,
            platformUsername = "tester",
            targetUrl = "https://$domain",
            inScopeDomains = listOf(domain),
            scopeEntries = listOf(ScopeEntry(domain, includeApex = true)),
            automationRulesText = "Limited read-only automated testing is allowed.",
            rewardInfoText = "Bounty eligible",
            minRequestIntervalMs = 250L,
            maxRequestsPerRun = maxReqs,
            authorizedByUser = true,
            shopifyModeEnabled = shopify,
            maxParallelChecks = 1,
            moduleStuckTimeoutMs = 5_000L
        )

    private fun entryOf(id: String, profile: ProgramProfile, startMs: Long, endMs: Long, budget: Int = profile.maxRequestsPerRun): NightDutyQueueEntry =
        NightDutyQueueEntry(
            id = id,
            profile = profile,
            scopeSubset = profile.effectiveScopeEntries().map { it.pattern },
            requestBudget = budget,
            envelope = NightEnvelope(
                id = "env_$id",
                programName = profile.programName,
                profileDigest = profile.profileDigest(),
                allowedScopeSubset = profile.effectiveScopeEntries().map { it.pattern },
                maxRequests = budget,
                startTimeMs = startMs,
                endTimeMs = endMs,
                confirmedByUser = true,
                cancelled = false
            )
        )

    // 1. Queue blocking & skip for unauthorized / forbidden automation / unclear automation / invalid scope
    @Test
    fun queueBlocksIneligiblePrograms_andContinuesValidProgram() {
        val clock = FakeClock()
        val env = FakeEnv(clock)
        val store = InMemoryPersistence()
        val transport = FakeTransport()

        val noAuth = validProfile("NoAuth", "a.example").copy(authorizedByUser = false)
        val forbiddenAuto = validProfile("Forbidden", "b.example").copy(automationRulesText = "Automated scanners are prohibited.")
        val unclearAuto = validProfile("Unclear", "c.example").copy(automationRulesText = "")
        val badScope = validProfile("BadScope", "d.example").copy(inScopeDomains = listOf("*.com"), scopeEntries = listOf(ScopeEntry("*.com", true)))
        val good = validProfile("Good", "example.com", maxReqs = 10)

        val start = clock.nowMs()
        val end = start + 600_000L
        val plan = NightDutyPlan(
            dutyId = "duty_1",
            entries = listOf(
                entryOf("e1", noAuth, start, end),
                entryOf("e2", forbiddenAuto, start, end),
                entryOf("e3", unclearAuto, start, end),
                entryOf("e4", badScope, start, end),
                entryOf("e5", good, start, end)
            ),
            startTimeMs = start,
            endTimeMs = end,
            confirmedByUser = true,
            timezoneId = env.tzId
        )

        val coord = NightDutyCoordinator(clock = clock, transport = transport, environment = env, persistence = store, waitPollMs = 50L)
        val report = coord.run(plan)
        assertEquals(NightDutyStatus.COMPLETED, report.status)
        assertEquals(NightDutyProgramStatus.BLOCKED, report.programs[0].status)
        assertEquals(NightDutyProgramStatus.BLOCKED, report.programs[1].status)
        assertEquals(NightDutyProgramStatus.BLOCKED, report.programs[2].status)
        assertEquals(NightDutyProgramStatus.BLOCKED, report.programs[3].status)
        assertTrue(report.programs[4].status == NightDutyProgramStatus.DONE || report.programs[4].status == NightDutyProgramStatus.PARTIAL)
        assertTrue(report.programs[0].note.contains("authorization", ignoreCase = true))
        assertTrue(report.programs[1].note.contains("forbidden", ignoreCase = true))
        assertTrue(report.programs[2].note.contains("unclear", ignoreCase = true))
        assertTrue(transport.calls.isNotEmpty())
    }

    // 2. Envelope expiry — no new requests outside time window
    @Test
    fun expiredEnvelope_sendsZeroRequestsAndMarksExpired() {
        val clock = FakeClock()
        val env = FakeEnv(clock)
        val store = InMemoryPersistence()
        val transport = FakeTransport()
        val p = validProfile()
        val start = clock.nowMs() - 120_000L
        val end = clock.nowMs() - 1_000L
        val plan = NightDutyPlan("duty_exp", listOf(entryOf("e1", p, start, end)), start, end, confirmedByUser = true, timezoneId = env.tzId)

        val report = NightDutyCoordinator(clock, transport, env, store, waitPollMs = 50L).run(plan)
        assertEquals(NightDutyStatus.EXPIRED, report.status)
        assertTrue("No requests may be sent after endTimeMs", transport.calls.isEmpty())
    }

    // 3. Boss strict parser: approve, deny, malformed, wrong actionId
    @Test
    fun strictBossReplyParser_acceptsOnlyExactApproveOrDeny() {
        val act = "abc123_m1"
        assertTrue(StrictBossReplyParser.parse("""{"report":"{\"decision\":\"APPROVE\",\"actionId\":\"$act\",\"reason\":\"safe\"}"}""", act) is StrictBossReplyParser.Parsed.Approve)
        assertTrue(StrictBossReplyParser.parse("""{"decision":"DENY","actionId":"$act","reason":"no"}""", act) is StrictBossReplyParser.Parsed.Deny)
        assertTrue(StrictBossReplyParser.parse("""{"decision":"APPROVE","actionId":"WRONG","reason":"x"}""", act) is StrictBossReplyParser.Parsed.Invalid)
        assertTrue(StrictBossReplyParser.parse("""{"decision":"MAYBE","actionId":"$act","reason":"x"}""", act) is StrictBossReplyParser.Parsed.Invalid)
        assertTrue(StrictBossReplyParser.parse("Sure, I approve it!", act) is StrictBossReplyParser.Parsed.Invalid)
        assertTrue(StrictBossReplyParser.parse("", act) is StrictBossReplyParser.Parsed.Invalid)
    }

    // 4. Boss DENY is FINAL (must NOT ask another provider!), timeout/malformed never approve, CRITICAL never calls boss
    @Test
    fun bossDenyIsFinal_andCriticalNeverCallsBoss() = runBlocking {
        val reqMajor = BossActionRequest("act_1", "Prog", 1, "example.com", "cors_policy", listOf("GET"), 1, PermissionTier.MAJOR, "digest")
        val reqCrit = BossActionRequest("act_2", "Prog", 1, "example.com", "shopify_read_only_pipeline", listOf("POST"), 5, PermissionTier.CRITICAL, "digest")

        val denyCaller = FakeBossCaller(slotsWith()) { slot, _, _ ->
            GeminiClient.Outcome.ReportOk("""{"decision":"DENY","actionId":"act_1","reason":"unsafe"}""")
        }
        val boss = ApiVaultNightDutyBoss(denyCaller, FakeClock(), maxBossCalls = 10)
        val denyRes = boss.evaluateMajor(reqMajor, AtomicBoolean(false))
        assertEquals(MajorDecisionKind.DENY_FINAL, denyRes.kind)
        assertEquals("DENY must be final — only 1 provider slot called", listOf("Gemini 1"), denyCaller.calledSlots)

        // Critical tier MUST NEVER touch the boss caller.
        val critRes = boss.evaluateMajor(reqCrit, AtomicBoolean(false))
        assertEquals(MajorDecisionKind.DENY_FINAL, critRes.kind)
        assertEquals(1, denyCaller.calledSlots.size)

        // Malformed reply is NOT approval.
        val malformedCaller = FakeBossCaller(slotsWith()) { _, _, _ ->
            GeminiClient.Outcome.ReportOk("looks fine to me, approve!")
        }
        val malBoss = ApiVaultNightDutyBoss(malformedCaller, FakeClock(), maxBossCalls = 10)
        val malRes = malBoss.evaluateMajor(reqMajor, AtomicBoolean(false))
        assertEquals(MajorDecisionKind.DENY_FINAL, malRes.kind)
        assertEquals(1, malformedCaller.calledSlots.size)

        // Timeout rotates once on Gemini 1 then moves to Groq 1; if all time out -> UNAVAILABLE (never approve).
        val timeoutCaller = FakeBossCaller(slotsWith(openRouterKey = "")) { _, _, _ ->
            GeminiClient.Outcome.Error(GeminiClient.ErrorKind.TIMEOUT, "timeout")
        }
        val toBoss = ApiVaultNightDutyBoss(timeoutCaller, FakeClock(), maxBossCalls = 10)
        val toRes = toBoss.evaluateMajor(reqMajor, AtomicBoolean(false))
        assertEquals(MajorDecisionKind.UNAVAILABLE, toRes.kind)
        assertTrue(timeoutCaller.calledSlots.contains("Gemini 1"))
        assertTrue(timeoutCaller.calledSlots.contains("Groq 1"))
    }

    // 5. Boss API rotation + separate call cap + slot counts + key redaction
    @Test
    fun bossRotatesProviders_countsCallsBySlot_andRedactsKeys() = runBlocking {
        val secretGemini = "AIzaSuperSecretGeminiKey999999"
        val secretGroq = "gsk_SuperSecretGroqKey999999"
        val caller = FakeBossCaller(slotsWith(geminiKey = secretGemini, groqKey = secretGroq)) { slot, _, _ ->
            if (slot.provider == VaultProvider.GEMINI) {
                GeminiClient.Outcome.Error(GeminiClient.ErrorKind.QUOTA_RATE_LIMIT, "429 key=$secretGemini")
            } else {
                GeminiClient.Outcome.ReportOk("""{"decision":"APPROVE","actionId":"act_rot","reason":"safe"}""")
            }
        }
        val boss = ApiVaultNightDutyBoss(caller, FakeClock(), maxBossCalls = 2)
        val req = BossActionRequest(
            "act_rot", "Prog", 1, "example.com", "cors_policy",
            listOf("GET"), 1, PermissionTier.MAJOR, "digest"
        )
        val res = boss.evaluateMajor(req, AtomicBoolean(false))
        assertEquals(MajorDecisionKind.APPROVE, res.kind)
        assertEquals("Groq 1", res.slotLabel)
        assertEquals(2, boss.currentUsage().totalCalls)
        assertEquals(1, boss.currentUsage().callsBySlot["Gemini 1"])
        assertEquals(1, boss.currentUsage().callsBySlot["Groq 1"])
        assertFalse(caller.payloadsSeen.any { it.contains(secretGemini) || it.contains(secretGroq) })

        // Verify boss cap is strictly enforced (maxBossCalls = 2 reached).
        val capped = boss.evaluateMajor(req, AtomicBoolean(false))
        assertEquals(MajorDecisionKind.UNAVAILABLE, capped.kind)
    }

    // 6. All providers down: bounded backoff, continues NORMAL work, holds MAJOR modules
    @Test
    fun allBossProvidersDown_continuesNormalWorkAndHoldsMajor() {
        val clock = FakeClock()
        val env = FakeEnv(clock)
        val store = InMemoryPersistence()
        val transport = FakeTransport()
        val downCaller = FakeBossCaller(slotsWith()) { _, _, _ ->
            GeminiClient.Outcome.Error(GeminiClient.ErrorKind.QUOTA_RATE_LIMIT, "429")
        }
        val boss = ApiVaultNightDutyBoss(downCaller, clock, maxBossCalls = 10)
        val p = validProfile(maxReqs = 40)
        val start = clock.nowMs()
        val end = start + 600_000L
        val plan = NightDutyPlan("duty_down", listOf(entryOf("e1", p, start, end, 40)), start, end, confirmedByUser = true, timezoneId = env.tzId)

        val report = NightDutyCoordinator(clock, transport, env, store, boss = boss, waitPollMs = 50L).run(plan)
        val prog = report.programs.single()
        assertEquals("Should be PARTIAL while MAJOR modules are held", NightDutyProgramStatus.PARTIAL, prog.status)
        assertTrue("NORMAL modules must still complete", prog.completedModules.isNotEmpty())
        assertTrue("MAJOR modules must be held, not silently dropped", prog.heldMajorModules.isNotEmpty())
        assertTrue(boss.currentBackoffUntilMs() > clock.nowMs())
    }

    // 7. Offline pause & resume + battery pause & resume (never burns retries/budget while waiting)
    @Test
    fun offlineAndBatteryPauses_resumeWithoutBurningBudget() {
        val polls = AtomicInteger(0)
        val clock = FakeClock()
        val env = object : NightDutyEnvironment {
            override fun isNetworkValidated(): Boolean = polls.incrementAndGet() >= 3
            override fun batteryPercent(): Int = if (polls.get() >= 5) 15 else 80
            override fun isCharging(): Boolean = polls.get() >= 7
            override fun elapsedRealtimeMs(): Long = clock.elapsed.get()
            override fun timezoneId(): String = "UTC"
        }
        val store = InMemoryPersistence()
        val transport = FakeTransport()
        val p = validProfile(maxReqs = 10)
        val start = clock.nowMs()
        val end = start + 600_000L
        val plan = NightDutyPlan("duty_wait", listOf(entryOf("e1", p, start, end, 10)), start, end, minBatteryPercent = 20, confirmedByUser = true, timezoneId = "UTC")

        val report = NightDutyCoordinator(clock, transport, env, store, waitPollMs = 50L).run(plan)
        assertTrue(clock.sleeps.isNotEmpty())
        assertTrue(report.programs.single().requestsUsed <= 10)
        assertTrue(report.programs.single().requestsUsed > 0)
    }

    // 8. Kill & reboot resume preserves budget, completed modules, and counts in-flight request; Stop persists
    @Test
    fun killAndRebootResume_preservesBudgetAndStopSurvivesRestart() {
        val clock = FakeClock()
        val env = FakeEnv(clock)
        val store = InMemoryPersistence()
        val transport = FakeTransport()
        val p = validProfile(maxReqs = 10)
        val start = clock.nowMs()
        val end = start + 600_000L
        val entry = entryOf("e1", p, start, end, 10)
        val plan = NightDutyPlan("duty_res", listOf(entry), start, end, confirmedByUser = true, timezoneId = env.tzId)

        // Simulate crash state: 4 requests already reserved (including 1 in-flight), 1 module done.
        store.saveState(
            NightDutyState(
                dutyId = "duty_res",
                status = NightDutyStatus.RUNNING,
                running = true,
                stoppedByUser = false,
                timeAnchor = TimeTrustAnchor(clock.nowMs(), clock.elapsed.get(), env.tzId),
                bossApiUsage = BossApiUsage(totalCalls = 2, maxCalls = 10, callsBySlot = mapOf("Gemini 1" to 2))
            )
        )
        val planDigest = com.prnv.agent.core.audit.ScopeAuditRunner(clock, transport).plan(p).planDigest
        store.saveProgramCheckpoint(
            "e1",
            AuditResumeState(
                runId = "run_prev",
                programName = p.programName,
                targetUrl = p.targetUrl,
                targetDomain = "example.com",
                planDigest = planDigest,
                completedModules = listOf("https_redirect"),
                findings = emptyList(),
                requestsUsed = 4,
                updatedAtMs = clock.nowMs(),
                profileDigest = p.profileDigest(),
                budgetLimit = 10
            )
        )

        // Simulate reboot: elapsed reset to 500ms while wall clock stayed forward.
        clock.elapsed.set(500L)
        clock.wall.addAndGet(5_000L)
        val report = NightDutyCoordinator(clock, transport, env, store, waitPollMs = 50L).run(plan, isResume = true)
        assertTrue("Resumed budget MUST include prior 4 requests", report.programs.single().requestsUsed >= 4)
        assertEquals("Boss API usage MUST persist across resume", 2, report.bossApiUsage.totalCalls)
        assertEquals("https_redirect must NOT re-run after resume", 0, transport.calls.count { it.first == "GET_RAW" })

        // Now test persistent Stop: once stopped, restart MUST NOT resume!
        store.markStoppedByUser("User tapped Stop.")
        val callsBefore = transport.calls.size
        val stoppedReport = NightDutyCoordinator(clock, transport, env, store, waitPollMs = 50L).run(plan, isResume = true)
        assertEquals(NightDutyStatus.STOPPED, stoppedReport.status)
        assertEquals(callsBefore, transport.calls.size)
    }

    // 9. Clock / time zone change -> PAUSED_TIME_UNTRUSTED
    @Test
    fun timeTrustChecker_pausesOnClockJumpOrTimezoneChange() {
        val anchor = TimeTrustAnchor(wallTimeMs = 1_000_000L, elapsedRealtimeMs = 50_000L, timezoneId = "UTC")
        assertTrue(TimeTrustChecker.check(anchor, 1_060_000L, 110_000L, "UTC") is TimeTrustChecker.Result.Trusted)
        assertTrue(TimeTrustChecker.check(anchor, 1_500_000L, 60_000L, "UTC") is TimeTrustChecker.Result.Untrusted)
        assertTrue(TimeTrustChecker.check(anchor, 1_060_000L, 110_000L, "Asia/Kolkata") is TimeTrustChecker.Result.Untrusted)
        // Reboot with backward wall clock jump is untrusted.
        assertTrue(TimeTrustChecker.check(anchor, 500_000L, 1_000L, "UTC") is TimeTrustChecker.Result.Untrusted)
    }

    // 10. Watchdog retry once & skip (never SAFE) + Shopify POST exclusion + Morning Report redaction
    @Test
    fun watchdogRetrySkip_shopifyExcluded_andMorningReportRedactsSecrets() {
        val env = FakeEnv(FakeClock())
        val store = InMemoryPersistence()
        val transport = FakeTransport()
        val attempts = AtomicInteger(0)
        val p = validProfile(name = "WatchProg", domain = "example.com", maxReqs = 20, shopify = false)
            .copy(moduleStuckTimeoutMs = 200L)
        val now = System.currentTimeMillis()
        val plan = NightDutyPlan("duty_wd", listOf(entryOf("e1", p, now, now + 60_000L, 20)), now, now + 60_000L, confirmedByUser = true, timezoneId = env.tzId)

        val report = NightDutyCoordinator(
            clock = SystemAuditClock,
            transport = transport,
            environment = env,
            persistence = store,
            waitPollMs = 50L,
            moduleStuckOverride = { entry ->
                if (entry.module == "security_headers") {
                    attempts.incrementAndGet()
                    Thread.sleep(600L)
                }
                CheckResult(entry.module, CheckStatus.SAFE, "ok", System.currentTimeMillis())
            }
        ).run(plan)

        assertTrue("Stuck module must retry once (2 attempts)", attempts.get() >= 2)
        val prog = report.programs.single()
        val skipped = prog.skippedModules["security_headers"]
        assertNotNull("Stuck module must be recorded as skipped", skipped)
        assertTrue(skipped!!.startsWith("SKIPPED:"))

        // Verify Shopify POST queries NEVER run at night even when Shopify mode is ON.
        val shopifyProfile = validProfile(name = "ShopProg", domain = "mystore.myshopify.com", maxReqs = 20, shopify = true)
        val shopTransport = FakeTransport()
        val shopStore = InMemoryPersistence()
        val shopNow = System.currentTimeMillis()
        val shopPlan = NightDutyPlan(
            "duty_shop",
            listOf(entryOf("s1", shopifyProfile, shopNow, shopNow + 60_000L, 20)),
            shopNow,
            shopNow + 60_000L,
            confirmedByUser = true,
            timezoneId = env.tzId
        )
        NightDutyCoordinator(SystemAuditClock, shopTransport, env, shopStore, waitPollMs = 50L).run(shopPlan)
        assertFalse("Shopify POST must NEVER run at night", shopTransport.calls.any { it.first == "POST" })

        // Verify Morning Report codec round-trip & secret redaction.
        val leaked = "AIzaLeakedSecretKey1234567890"
        val dirty = report.copy(
            haltedReason = "err with $leaked",
            programs = listOf(
                prog.copy(
                    findings = listOf(
                        AuditFinding("example.com", "test", CheckStatus.SUSPICIOUS, "Authorization: Bearer $leaked", now)
                    )
                )
            )
        )
        val json = NightDutyCodec.encodeMorningReport(dirty)
        val txt = NightDutyCodec.toPlainText(dirty)
        assertFalse(json.contains(leaked))
        assertFalse(txt.contains(leaked))
        val decoded = NightDutyCodec.decodeMorningReport(json)
        assertNotNull(decoded)
        assertEquals("duty_wd", decoded!!.dutyId)
    }
}
