package com.prnv.agent

import com.prnv.agent.core.audit.ApprovalDecision
import com.prnv.agent.core.audit.AuditClock
import com.prnv.agent.core.audit.AuditModuleKind
import com.prnv.agent.core.audit.AuditResumeState
import com.prnv.agent.core.audit.AuditTransport
import com.prnv.agent.core.audit.AuditedHttpOutcome
import com.prnv.agent.core.audit.BossApprovalInterface
import com.prnv.agent.core.audit.BossDecision
import com.prnv.agent.core.audit.CheckResult
import com.prnv.agent.core.audit.CheckStatus
import com.prnv.agent.core.audit.CheckpointCodec
import com.prnv.agent.core.audit.DefaultDenyBoss
import com.prnv.agent.core.audit.HttpRequestSpec
import com.prnv.agent.core.audit.MorningQueueItem
import com.prnv.agent.core.audit.MorningQueueStatus
import com.prnv.agent.core.audit.NightEnvelope
import com.prnv.agent.core.audit.NightEnvelopeValidator
import com.prnv.agent.core.audit.PermissionTier
import com.prnv.agent.core.audit.PermissionTierClassifier
import com.prnv.agent.core.audit.PlanEntry
import com.prnv.agent.core.audit.ProgramProfile
import com.prnv.agent.core.audit.RawHttpResponse
import com.prnv.agent.core.audit.RawTlsInfo
import com.prnv.agent.core.audit.RunMode
import com.prnv.agent.core.audit.ScopeAuditClassifier
import com.prnv.agent.core.audit.ScopeAuditRunner
import com.prnv.agent.core.audit.ScopeAuditedHttpClient
import com.prnv.agent.core.audit.ScopeEntry
import com.prnv.agent.core.audit.ScopeGate
import com.prnv.agent.core.audit.ShopifyTestCredentials
import com.prnv.agent.core.audit.StuckDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Unit tests for OLENTU Update 7 ("Smart Scope and Fast Engine").
 * Uses strictly fake transports and fake clocks (zero real network calls).
 */
class Update7SmartScopeAndFastEngineTest {

    private class FakeClock(startMs: Long = 1_760_000_000_000L) : AuditClock {
        private val now = AtomicLong(startMs)
        val sleeps = CopyOnWriteArrayList<Long>()
        override fun nowMs(): Long = now.get()
        override fun sleepMs(ms: Long) {
            sleeps.add(ms)
            if (ms > 0L) now.addAndGet(ms)
        }
        fun advance(ms: Long) = now.addAndGet(ms)
    }

    private data class CallRecord(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val maxBodyBytes: Int
    )

    private class FakeTransport(
        private val handler: (CallRecord) -> RawHttpResponse = { RawHttpResponse(200, emptyMap(), "ok") },
        private val rawGetHandler: (String, Int, String, Map<String, String>) -> RawHttpResponse = { host, _, _, _ ->
            RawHttpResponse(301, mapOf("location" to listOf("https://$host/")), "")
        }
    ) : AuditTransport {
        val calls = CopyOnWriteArrayList<CallRecord>()

        override fun execute(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
            maxBodyBytes: Int
        ): RawHttpResponse {
            val rec = CallRecord(method, url, headers, maxBodyBytes)
            calls.add(rec)
            return handler(rec)
        }

        override fun rawHttpGetHeadersOnly(
            host: String,
            port: Int,
            path: String,
            headers: Map<String, String>,
            timeoutMs: Int
        ): RawHttpResponse = rawGetHandler(host, port, path, headers)

        override fun inspectTls(host: String, port: Int, timeoutMs: Int): RawTlsInfo =
            RawTlsInfo("TLSv1.3", 1_760_000_000_000L + 60L * 86_400_000L, listOf(host), host, cipherSuite = "TLS_AES_256_GCM_SHA384")
    }

    private val publicDns: (String) -> List<InetAddress> = {
        listOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte())))
    }

    private fun baseProfile(
        entries: List<ScopeEntry> = listOf(ScopeEntry("*.example.com", includeApex = true)),
        excluded: List<String> = listOf("admin.example.com"),
        redirectHosts: List<String> = listOf("sso.partner.org"),
        checkoutHosts: List<String> = listOf("checkout.shopify.com"),
        shopifyMode: Boolean = false,
        rateMs: Long = 250L,
        maxReqs: Int = 40,
        target: String = "https://example.com"
    ) = ProgramProfile(
        programName = "Update7Test",
        platformUsername = "tester7",
        targetUrl = target,
        inScopeDomains = entries.map { it.pattern },
        scopeEntries = entries,
        excludedDomains = excluded,
        redirectApprovedHosts = redirectHosts,
        shopifyCheckoutHosts = checkoutHosts,
        automationRulesText = "Limited read-only automated testing allowed.",
        rewardInfoText = "Bounty range $100 - $1000",
        minRequestIntervalMs = rateMs,
        maxRequestsPerRun = maxReqs,
        authorizedByUser = true,
        shopifyModeEnabled = shopifyMode,
        maxParallelChecks = 3,
        moduleStuckTimeoutMs = 300L
    )

    // ---- 1. Wildcard scope & apex toggle + overly broad rejection ----

    @Test
    fun wildcardScope_includeApexSwitch_wholeLabels_andRejectsBroadWildcards() {
        val gateOn = ScopeGate(baseProfile(entries = listOf(ScopeEntry("*.example.com", includeApex = true))), dnsResolver = publicDns)
        assertTrue(gateOn.checkUrl("https://example.com/") is ScopeGate.Decision.Allowed)
        assertTrue(gateOn.checkUrl("https://a.example.com/") is ScopeGate.Decision.Allowed)
        assertTrue(gateOn.checkUrl("https://a.b.c.example.com/") is ScopeGate.Decision.Allowed)
        assertTrue(gateOn.checkUrl("https://evilexample.com/") is ScopeGate.Decision.Blocked)
        assertTrue(gateOn.checkUrl("https://example.com.evil.net/") is ScopeGate.Decision.Blocked)
        assertTrue(gateOn.checkUrl("https://admin.example.com/") is ScopeGate.Decision.Blocked) // exclusion wins

        val gateOff = ScopeGate(baseProfile(entries = listOf(ScopeEntry("*.example.com", includeApex = false))), dnsResolver = publicDns)
        assertTrue(gateOff.checkUrl("https://example.com/") is ScopeGate.Decision.Blocked)
        assertTrue(gateOff.checkUrl("https://a.example.com/") is ScopeGate.Decision.Allowed)

        // Overly broad wildcards MUST be rejected
        listOf("*.com", "*.net", "*.org", "*.co.uk", "*.com.au", "*.gov.in", "*.myshopify.com", "*.github.io").forEach { bad ->
            assertTrue("Expected broad wildcard rejected: $bad", ScopeGate.isOverlyBroadWildcard(bad))
            val p = baseProfile(entries = listOf(ScopeEntry(bad, true)))
            assertTrue(p.validationErrors().any { it.contains("broad", ignoreCase = true) })
        }
    }

    // ---- 2. Redirect hosts & cross-host credential stripping ----

    @Test
    fun redirectHosts_followOnly_hopLimit_andStripCredentialsCrossHost() {
        val clock = FakeClock()
        val profile = baseProfile(redirectHosts = listOf("sso.partner.org"), excluded = listOf("blocked.partner.org"))
        val gate = ScopeGate(profile, dnsResolver = publicDns)

        // Approved redirect host is NOT a direct test target
        assertTrue(gate.checkUrl("https://sso.partner.org/") is ScopeGate.Decision.Blocked)
        // ...but IS allowed as a redirect destination
        val redir = gate.checkRedirect("https://example.com/", "https://sso.partner.org/login", requireHttps = true)
        assertNotNull(redir.first)
        assertTrue((redir.second as ScopeGate.Decision.Allowed).isRedirectOnly)

        // Unlisted host still blocked as redirect
        assertNull(gate.checkRedirect("https://example.com/", "https://evil.org/", requireHttps = true).first)

        // HTTP client follows redirect to approved host AND strips Authorization / Cookie / X-Api-Key!
        val transport = FakeTransport(handler = { call ->
            if (call.url.startsWith("https://example.com/")) {
                RawHttpResponse(302, mapOf("location" to listOf("https://sso.partner.org/callback")))
            } else {
                RawHttpResponse(200, emptyMap(), "ok")
            }
        })
        val client = ScopeAuditedHttpClient(gate, profile, transport, clock)
        val out = client.execute(
            HttpRequestSpec(
                url = "https://example.com/start",
                headers = mapOf(
                    "Authorization" to "Bearer SECRET_TOKEN",
                    "Cookie" to "sid=SECRET_COOKIE",
                    "X-Api-Key" to "SECRET_KEY",
                    "Accept" to "text/html"
                ),
                followRedirects = true,
                maxRedirects = 3
            )
        )
        assertTrue(out is AuditedHttpOutcome.Ok)
        val secondCall = transport.calls.first { it.url.contains("sso.partner.org") }
        assertFalse(secondCall.headers.keys.any { it.equals("Authorization", ignoreCase = true) })
        assertFalse(secondCall.headers.keys.any { it.equals("Cookie", ignoreCase = true) })
        assertFalse(secondCall.headers.keys.any { it.equals("X-Api-Key", ignoreCase = true) })
        assertEquals("text/html", secondCall.headers["Accept"])
    }

    // ---- 3. Shopify checkout hosts ON vs OFF ----

    @Test
    fun shopifyCheckoutHosts_allowedOnlyWhenShopifyModeOn_andNeverTestTarget() {
        val offGate = ScopeGate(baseProfile(shopifyMode = false, checkoutHosts = listOf("checkout.shopify.com")), dnsResolver = publicDns)
        assertNull(offGate.checkRedirect("https://example.com/", "https://checkout.shopify.com/123", requireHttps = true).first)
        assertTrue(offGate.checkUrl("https://checkout.shopify.com/123") is ScopeGate.Decision.Blocked)

        val onGate = ScopeGate(baseProfile(shopifyMode = true, checkoutHosts = listOf("checkout.shopify.com")), dnsResolver = publicDns)
        // Still NOT a test target
        assertTrue(onGate.checkUrl("https://checkout.shopify.com/123") is ScopeGate.Decision.Blocked)
        // Allowed ONLY as redirect hop
        val hop = onGate.checkRedirect("https://example.com/", "https://checkout.shopify.com/123", requireHttps = true)
        assertNotNull(hop.first)
        assertTrue((hop.second as ScopeGate.Decision.Allowed).isCheckoutHost)

        // POST to checkout host is blocked by HTTP client
        val client = ScopeAuditedHttpClient(onGate, baseProfile(shopifyMode = true), FakeTransport(handler = {
            if (it.url.startsWith("https://example.com/")) {
                RawHttpResponse(302, mapOf("location" to listOf("https://checkout.shopify.com/pay")))
            } else {
                RawHttpResponse(200, emptyMap(), "nope")
            }
        }), FakeClock())
        val postOut = client.execute(HttpRequestSpec(method = "POST", url = "https://example.com/buy", body = "{}", followRedirects = true))
        assertTrue(postOut is AuditedHttpOutcome.Blocked)
    }

    // ---- 4. Single-flight cache (simultaneous identical requests, query strings, no caching failures) ----

    @Test
    fun singleFlightCache_deduplicatesSimultaneousRequests_preservesQuery_andDoesNotCacheFailures() {
        val clock = FakeClock()
        val profile = baseProfile(rateMs = 250L, maxReqs = 20)
        val gate = ScopeGate(profile, dnsResolver = publicDns)
        val networkCalls = AtomicInteger(0)
        val enterLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)

        val transport = FakeTransport(handler = { call ->
            networkCalls.incrementAndGet()
            if (call.url.endsWith("/fail-once")) {
                if (networkCalls.get() == 1) throw IOException("transient failure")
                return@FakeTransport RawHttpResponse(200, emptyMap(), "recovered")
            }
            if (call.url.endsWith("/same?a=1")) {
                enterLatch.countDown()
                releaseLatch.await(2, TimeUnit.SECONDS)
            }
            RawHttpResponse(200, emptyMap(), "body:${call.url}")
        })

        val client = ScopeAuditedHttpClient(gate, profile, transport, clock)

        // 4a. Failure is NOT cached
        val f1 = client.execute(HttpRequestSpec(url = "https://example.com/fail-once"))
        assertTrue(f1 is AuditedHttpOutcome.Failure)
        val f2 = client.execute(HttpRequestSpec(url = "https://example.com/fail-once"))
        assertTrue(f2 is AuditedHttpOutcome.Ok)

        // 4b. Simultaneous identical requests send ONCE
        networkCalls.set(0)
        val pool = Executors.newFixedThreadPool(4)
        val futures = (1..4).map {
            pool.submit<AuditedHttpOutcome> {
                client.execute(HttpRequestSpec(url = "https://example.com/same?a=1"))
            }
        }
        assertTrue(enterLatch.await(2, TimeUnit.SECONDS))
        releaseLatch.countDown()
        val results = futures.map { it.get(3, TimeUnit.SECONDS) }
        pool.shutdownNow()
        assertTrue(results.all { it is AuditedHttpOutcome.Ok })
        assertEquals("Simultaneous identical requests must hit transport ONCE", 1, networkCalls.get())

        // 4c. Different query string is a separate cache entry
        val q2 = client.execute(HttpRequestSpec(url = "https://example.com/same?a=2"))
        assertTrue(q2 is AuditedHttpOutcome.Ok)
        assertEquals(2, networkCalls.get())
    }

    // ---- 5. Shared rate limiter, global 429 backoff, and atomic budget reservation under parallel load ----

    @Test
    fun parallelWorkers_shareSingleBudgetAndGlobal429Backoff() {
        // 5a. Strict atomic budget across 5 parallel workers (6 requests, budget = 3).
        val budgetClock = FakeClock()
        val budgetProfile = baseProfile(rateMs = 500L, maxReqs = 3)
        val budgetGate = ScopeGate(budgetProfile, dnsResolver = publicDns)
        val callCount = AtomicInteger(0)
        val budgetTransport = FakeTransport(handler = {
            val n = callCount.incrementAndGet()
            RawHttpResponse(200, emptyMap(), "ok-$n")
        })
        val budgetClient = ScopeAuditedHttpClient(budgetGate, budgetProfile, budgetTransport, budgetClock)

        val pool = Executors.newFixedThreadPool(5)
        val futures = (1..6).map { i ->
            pool.submit<AuditedHttpOutcome> {
                budgetClient.execute(HttpRequestSpec(url = "https://example.com/p$i"))
            }
        }
        val outcomes = futures.map { it.get(5, TimeUnit.SECONDS) }
        pool.shutdownNow()

        assertEquals("Must NEVER exceed reserved budget of 3", 3, callCount.get())
        assertEquals(3, budgetClient.requestsSentCount())
        assertTrue(outcomes.any { it is AuditedHttpOutcome.BudgetExceeded })

        // 5b. 429 Retry-After sets a global backoff honored on retry and shared via snapshot.
        val startMs = 1_760_000_000_000L
        val rlClock = FakeClock(startMs = startMs)
        val rlProfile = baseProfile(rateMs = 500L, maxReqs = 5)
        val rlGate = ScopeGate(rlProfile, dnsResolver = publicDns)
        val rlCalls = AtomicInteger(0)
        val rlTransport = FakeTransport(handler = {
            if (rlCalls.incrementAndGet() == 1) {
                RawHttpResponse(429, mapOf("retry-after" to listOf("4")), "")
            } else {
                RawHttpResponse(200, emptyMap(), "ok")
            }
        })
        val rlClient = ScopeAuditedHttpClient(rlGate, rlProfile, rlTransport, rlClock)
        val rlRes = rlClient.execute(HttpRequestSpec(url = "https://example.com/rate-limited"))
        assertTrue(rlRes is AuditedHttpOutcome.Ok)
        assertTrue("Global 429 Retry-After (4s) must be honored", rlClock.sleeps.any { it >= 4_000L })
        assertTrue(
            "RateLimitSnapshot must record global backoffUntilMs",
            rlClient.exportRateLimitSnapshot().backoffUntilMs >= startMs + 4_000L
        )
        assertEquals(2, rlClient.requestsSentCount())

        // Another worker receiving the shared snapshot must obey the remaining backoff window.
        val workerClock = FakeClock(startMs = startMs + 500L)
        val workerClient = ScopeAuditedHttpClient(rlGate, rlProfile, rlTransport, workerClock)
        workerClient.importRateLimitSnapshot(rlClient.exportRateLimitSnapshot())
        val workerRes = workerClient.execute(HttpRequestSpec(url = "https://example.com/other-worker"))
        assertTrue(workerRes is AuditedHttpOutcome.Ok)
        assertTrue("Second worker must obey shared 429 backoff", workerClock.sleeps.any { it >= 3_500L })
    }

    // ---- 6. Checkpoints: resume continuity & corrupt discard ----

    @Test
    fun checkpointCodec_roundTripsFullState_andRejectsCorruptJson() {
        val cp = AuditResumeState(
            runId = "run_abc",
            programName = "Prog",
            targetUrl = "https://example.com/?token=SECRET123",
            targetDomain = "example.com",
            planDigest = "deadbeef",
            completedModules = listOf("https_redirect", "security_headers"),
            findings = emptyList(),
            requestsUsed = 5,
            updatedAtMs = 1234L,
            remainingModules = listOf("cookie_flags"),
            skippedModules = mapOf("cors_policy" to "SKIPPED: timeout"),
            sanitizedCachedMeta = mapOf("targetDomain" to "example.com", "cookie" to "SHOULD_BE_STRIPPED"),
            profileDigest = "prof_1",
            budgetLimit = 10
        )
        val encoded = CheckpointCodec.encode(cp)
        assertFalse(encoded.contains("SECRET123"))
        assertFalse(encoded.contains("SHOULD_BE_STRIPPED"))

        val ok = CheckpointCodec.decodeWithStatus(encoded)
        assertTrue(ok is CheckpointCodec.DecodeResult.Ok)
        val decoded = (ok as CheckpointCodec.DecodeResult.Ok).state
        assertEquals(5, decoded.requestsUsed)
        assertEquals(listOf("https_redirect", "security_headers"), decoded.completedModules)
        assertEquals("SKIPPED: timeout", decoded.skippedModules["cors_policy"])
        assertNull(decoded.sanitizedCachedMeta["cookie"])

        // Corrupt JSON is safely rejected with message
        val corrupt = CheckpointCodec.decodeWithStatus("{not valid json")
        assertTrue(corrupt is CheckpointCodec.DecodeResult.Corrupt)
        val badVer = CheckpointCodec.decodeWithStatus("""{"schemaVersion":99,"runId":"x","planDigest":"y","requestsUsed":0}""")
        assertTrue(badVer is CheckpointCodec.DecodeResult.Corrupt)
    }

    @Test
    fun runner_resumePreservesBudget_andDoesNotRepeatCompletedModules() {
        val clock = FakeClock()
        val profile = baseProfile(maxReqs = 40)
        val transport = FakeTransport()
        val runner = ScopeAuditRunner(clock = clock, transport = transport)

        val checkpoints = CopyOnWriteArrayList<AuditResumeState>()
        var firstCount = 0
        val run1 = runner.execute(
            profile = profile,
            approvalPrompt = {
                firstCount++
                if (firstCount <= 2) ApprovalDecision.APPROVED else ApprovalDecision.REJECTED
            },
            onCheckpoint = { checkpoints.add(it) },
            registerNavigationLock = false
        )
        assertNotNull(run1.resumeState)
        assertTrue(checkpoints.isNotEmpty())
        val budgetAfterRun1 = run1.resumeState!!.requestsUsed
        assertTrue(budgetAfterRun1 > 0)

        val promptedSecond = mutableListOf<String>()
        val run2 = runner.execute(
            profile = profile,
            resumeFrom = run1.resumeState,
            approvalPrompt = { req ->
                promptedSecond.add(req.entry.module)
                ApprovalDecision.APPROVED
            },
            registerNavigationLock = false
        )
        assertNull(run2.resumeState)
        assertEquals(17, promptedSecond.size)
        assertTrue("Resumed budget must continue from prior count", run2.report.totalRequestsSent >= budgetAfterRun1)
    }

    // ---- 7. Stuck detector: excludes waits, cancels old attempt, retries once, skips as INCONCLUSIVE ----

    @Test
    fun stuckDetector_ignoresWaitTime_andRunnerRetriesOnceThenSkipsNeverSafe() {
        val clock = FakeClock(1_000L)
        val detector = StuckDetector(clock, timeoutMs = 500L)

        detector.beginWait(1_000L)
        clock.advance(5_000L) // Long rate-limit/quota/approval wait
        detector.endWait(clock.nowMs())
        assertFalse("Waits MUST NOT count as stuck", detector.isStuck(clock.nowMs()))

        clock.advance(600L)
        assertTrue(detector.isStuck(clock.nowMs()))

        // Runner retries a stuck module once, then skips it as INCONCLUSIVE (never SAFE), and continues!
        val attempts = AtomicInteger(0)
        val profile = baseProfile(maxReqs = 30)
        val runner = ScopeAuditRunner(clock = com.prnv.agent.core.audit.SystemAuditClock, transport = FakeTransport())
        val stopFlag = AtomicBoolean(false)
        val res = runner.execute(
            profile = profile.copy(moduleStuckTimeoutMs = 200L, maxParallelChecks = 1),
            approvalPrompt = { req ->
                if (req.entry.module == "security_headers" || req.entry.module == "security_txt") {
                    ApprovalDecision.APPROVED
                } else ApprovalDecision.REJECTED
            },
            stopFlag = stopFlag,
            moduleStuckOverride = { entry ->
                if (entry.module == "security_headers") {
                    attempts.incrementAndGet()
                    Thread.sleep(600L) // Exceeds 200ms stuck timeout
                    CheckResult(entry.module, CheckStatus.SAFE, "late", 0L)
                } else {
                    CheckResult(entry.module, CheckStatus.BASELINE, "ok", 0L)
                }
            },
            registerNavigationLock = false
        )
        assertEquals("Stuck module must be retried exactly once (2 attempts)", 2, attempts.get())
        val skipped = res.report.findings.first { it.checkName == "security_headers" }
        assertEquals("Skipped module must NEVER be SAFE", CheckStatus.INCONCLUSIVE, skipped.status)
        assertTrue(skipped.evidence.startsWith("SKIPPED:"))
        assertTrue(res.report.findings.any { it.checkName == "security_txt" && it.status == CheckStatus.BASELINE })
    }

    // ---- 8. Permission tiers, default-deny Boss, Morning Queue, and Night Envelope limits ----

    @Test
    fun permissionTiers_nightEnvelope_bossDefaultDeny_andMorningQueue() {
        assertEquals(PermissionTier.NORMAL, PermissionTierClassifier.classify("security_headers"))
        assertEquals(PermissionTier.MAJOR, PermissionTierClassifier.classify("cors_policy"))
        assertEquals(PermissionTier.CRITICAL, PermissionTierClassifier.classify("shopify_read_only_pipeline", AuditModuleKind.SHOPIFY_READ_ONLY))
        assertEquals("Unknown module MUST be CRITICAL", PermissionTier.CRITICAL, PermissionTierClassifier.classify("some_future_unknown_check"))
        assertEquals(
            BossDecision.DENY_AND_QUEUE,
            DefaultDenyBoss.evaluateMajor(
                PlanEntry("1", "cors_policy", AuditModuleKind.WEB_CHECK, "example.com", listOf("GET"), 1, true, "test", PermissionTier.MAJOR),
                "Prog", "dig"
            )
        )

        val clock = FakeClock(1_760_000_000_000L)
        val profile = baseProfile(maxReqs = 30)
        val validEnv = NightEnvelope(
            id = "env1",
            programName = profile.programName,
            profileDigest = profile.profileDigest(),
            allowedScopeSubset = listOf("example.com"),
            maxRequests = 15,
            startTimeMs = clock.nowMs() - 1_000L,
            endTimeMs = clock.nowMs() + 60_000L,
            confirmedByUser = true,
            cancelled = false
        )

        // All Night Envelope boundary rejections
        assertTrue(NightEnvelopeValidator.validate(validEnv.copy(confirmedByUser = false), profile, clock.nowMs(), 0) is NightEnvelopeValidator.ValidationResult.Invalid)
        assertTrue(NightEnvelopeValidator.validate(validEnv.copy(cancelled = true), profile, clock.nowMs(), 0) is NightEnvelopeValidator.ValidationResult.Invalid)
        assertTrue(NightEnvelopeValidator.validate(validEnv.copy(profileDigest = "stale_digest"), profile, clock.nowMs(), 0) is NightEnvelopeValidator.ValidationResult.Invalid)
        assertTrue(NightEnvelopeValidator.validate(validEnv, profile, validEnv.endTimeMs + 1, 0) is NightEnvelopeValidator.ValidationResult.Invalid)
        assertTrue(NightEnvelopeValidator.validate(validEnv, profile, validEnv.startTimeMs - 1, 0) is NightEnvelopeValidator.ValidationResult.Invalid)
        assertTrue(NightEnvelopeValidator.validate(validEnv, profile, clock.nowMs(), 15) is NightEnvelopeValidator.ValidationResult.Invalid)
        assertTrue(NightEnvelopeValidator.validate(validEnv.copy(allowedScopeSubset = listOf("evil.org")), profile, clock.nowMs(), 0) is NightEnvelopeValidator.ValidationResult.Invalid)
        // Profile change invalidates envelope immediately
        val changedProfile = profile.copy(excludedDomains = listOf("admin.example.com", "billing.example.com"))
        assertTrue(NightEnvelopeValidator.validate(validEnv, changedProfile, clock.nowMs(), 0) is NightEnvelopeValidator.ValidationResult.Invalid)

        // Run under valid Night Envelope: NORMAL runs, MAJOR queued by DefaultDenyBoss!
        val queued = CopyOnWriteArrayList<MorningQueueItem>()
        val runner = ScopeAuditRunner(clock = clock, transport = FakeTransport())
        val nightRes = runner.execute(
            profile = profile,
            approvalPrompt = { error("Night Envelope must not prompt interactively for NORMAL checks") },
            runMode = RunMode.NIGHT_ENVELOPE,
            nightEnvelope = validEnv,
            boss = DefaultDenyBoss,
            onMorningQueueAdd = { queued.add(it) },
            registerNavigationLock = false
        )
        assertTrue(queued.isNotEmpty())
        assertTrue(queued.all { it.status == MorningQueueStatus.PENDING && it.tier != PermissionTier.NORMAL })
        assertTrue(nightRes.report.findings.any { it.checkName == "security_headers" })

        // Shopify POST pipeline MUST NOT run at night
        val shopifyProfile = baseProfile(
            entries = listOf(ScopeEntry("demo-dev.myshopify.com", true)),
            target = "https://demo-dev.myshopify.com",
            shopifyMode = true
        )
        val shopEnv = NightEnvelope(
            id = "env_shop",
            programName = shopifyProfile.programName,
            profileDigest = shopifyProfile.profileDigest(),
            allowedScopeSubset = listOf("demo-dev.myshopify.com"),
            maxRequests = 10,
            startTimeMs = clock.nowMs() - 1_000L,
            endTimeMs = clock.nowMs() + 60_000L,
            confirmedByUser = true
        )
        val shopQueued = CopyOnWriteArrayList<MorningQueueItem>()
        val shopT = FakeTransport()
        ScopeAuditRunner(clock = clock, transport = shopT).execute(
            profile = shopifyProfile,
            shopifyCreds = ShopifyTestCredentials("demo-dev.myshopify.com", "cid", "csec", ownTestStoreConfirmed = true),
            approvalPrompt = { null },
            runMode = RunMode.NIGHT_ENVELOPE,
            nightEnvelope = shopEnv,
            onMorningQueueAdd = { shopQueued.add(it) },
            registerNavigationLock = false
        )
        assertEquals("Shopify POST queries MUST NEVER send at night", 0, shopT.calls.size)
        assertTrue(shopQueued.any { it.module == "shopify_read_only_pipeline" && it.tier == PermissionTier.CRITICAL })
    }

    @Test
    fun stopFlag_haltsRunImmediately() {
        val stopFlag = AtomicBoolean(true)
        val transport = FakeTransport()
        val res = ScopeAuditRunner(clock = FakeClock(), transport = transport).execute(
            profile = baseProfile(),
            approvalPrompt = { ApprovalDecision.APPROVED },
            stopFlag = stopFlag,
            registerNavigationLock = false
        )
        assertEquals(0, transport.calls.size)
        assertTrue(res.report.haltedReason.contains("Stopped", ignoreCase = true))
    }
}
