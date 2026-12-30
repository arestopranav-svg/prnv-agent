package com.prnv.agent

import com.prnv.agent.core.audit.ApprovalDecision
import com.prnv.agent.core.audit.AuditClock
import com.prnv.agent.core.audit.AuditConstants
import com.prnv.agent.core.audit.AuditFinding
import com.prnv.agent.core.audit.AuditReport
import com.prnv.agent.core.audit.AuditReportCodec
import com.prnv.agent.core.audit.AuditTransport
import com.prnv.agent.core.audit.AuditedHttpOutcome
import com.prnv.agent.core.audit.AutomationStatus
import com.prnv.agent.core.audit.CheckRegistry
import com.prnv.agent.core.audit.CheckStatus
import com.prnv.agent.core.audit.HttpRequestSpec
import com.prnv.agent.core.audit.PlanApprovalGate
import com.prnv.agent.core.audit.ProgramProfile
import com.prnv.agent.core.audit.RawHttpResponse
import com.prnv.agent.core.audit.RawTlsInfo
import com.prnv.agent.core.audit.RewardStatus
import com.prnv.agent.core.audit.ScopeAuditAiGateway
import com.prnv.agent.core.audit.ScopeAuditAiPipeline
import com.prnv.agent.core.audit.ScopeAuditClassifier
import com.prnv.agent.core.audit.ScopeAuditRedactor
import com.prnv.agent.core.audit.ScopeAuditRunner
import com.prnv.agent.core.audit.ScopeAuditRuntime
import com.prnv.agent.core.audit.ScopeAuditedHttpClient
import com.prnv.agent.core.audit.ScopeDecision
import com.prnv.agent.core.audit.ScopeGate
import com.prnv.agent.core.audit.ShopifyAuditEngine
import com.prnv.agent.core.audit.ShopifyTestCredentials
import com.prnv.agent.core.audit.TargetType
import com.prnv.agent.core.audit.WebAuditChecks
import com.prnv.agent.core.audit.WebCheckContext
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException

class Update6ScopeAuditTest {

    private class FakeClock(var currentMs: Long = 1_750_000_000_000L) : AuditClock {
        val sleeps = mutableListOf<Long>()
        override fun nowMs(): Long = currentMs
        override fun sleepMs(ms: Long) {
            sleeps.add(ms)
            currentMs += ms
        }
    }

    private data class RecordedCall(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val body: String?,
        val maxBodyBytes: Int
    )

    private class FakeTransport(
        private val responder: (RecordedCall) -> RawHttpResponse = {
            RawHttpResponse(200, emptyMap(), "")
        },
        private val tlsResponder: (String, Int) -> RawTlsInfo = { host, _ ->
            RawTlsInfo(
                protocol = "TLSv1.3",
                expiresAtMs = 1_750_000_000_000L + 60L * 86_400_000L,
                subjectDnsNames = listOf(host),
                commonName = host
            )
        }
    ) : AuditTransport {
        val calls = mutableListOf<RecordedCall>()
        val tlsCalls = mutableListOf<Pair<String, Int>>()

        override fun execute(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
            maxBodyBytes: Int
        ): RawHttpResponse {
            val call = RecordedCall(method, url, headers, body, maxBodyBytes)
            calls.add(call)
            return responder(call)
        }

        override fun inspectTls(host: String, port: Int, timeoutMs: Int): RawTlsInfo {
            tlsCalls.add(host to port)
            return tlsResponder(host, port)
        }
    }

    private fun baseProfile(
        inScope: List<String> = listOf("example.com", "*.app.example.com"),
        excluded: List<String> = listOf("admin.app.example.com"),
        target: String = "https://example.com",
        rules: String = "Limited read-only automated testing allowed.",
        reward: String = "Bounty range $100 - $1000",
        authorized: Boolean = true,
        shopifyMode: Boolean = false,
        rateMs: Long = 1_000L,
        maxReqs: Int = 40,
        allowPrivate: Boolean = false,
        ports: List<Int> = listOf(80, 443)
    ) = ProgramProfile(
        programName = "TestProgram",
        platformUsername = "tester_handle",
        targetUrl = target,
        inScopeDomains = inScope,
        excludedDomains = excluded,
        allowedPorts = ports,
        allowListedPrivateTargets = allowPrivate,
        automationRulesText = rules,
        rewardInfoText = reward,
        minRequestIntervalMs = rateMs,
        maxRequestsPerRun = maxReqs,
        authorizedByUser = authorized,
        shopifyModeEnabled = shopifyMode
    )

    private val publicDns: (String) -> List<InetAddress> = {
        listOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte())))
    }

    @After
    fun tearDown() {
        ScopeAuditRuntime.setActiveGate(null)
    }

    // ---- 1. Scope matching & bypass attempts ----

    @Test
    fun scopeGate_enforcesExclusionsWildcardsAndBypasses() {
        val gate = ScopeGate(baseProfile(), dnsResolver = publicDns)

        assertTrue(gate.checkUrl("https://EXAMPLE.COM./path") is ScopeGate.Decision.Allowed)
        assertTrue(gate.checkUrl("https://sub.app.example.com") is ScopeGate.Decision.Allowed)
        // Update 7: wildcard *.app.example.com defaults to includeApex = true (matches apex + subdomains)
        assertTrue(gate.checkUrl("https://app.example.com") is ScopeGate.Decision.Allowed)
        // Explicit includeApex = false blocks apex while still allowing subdomains
        val noApexGate = ScopeGate(
            baseProfile().copy(
                scopeEntries = listOf(
                    com.prnv.agent.core.audit.ScopeEntry("example.com", includeApex = true),
                    com.prnv.agent.core.audit.ScopeEntry("*.app.example.com", includeApex = false)
                )
            ),
            dnsResolver = publicDns
        )
        assertTrue(noApexGate.checkUrl("https://app.example.com") is ScopeGate.Decision.Blocked)
        assertTrue(noApexGate.checkUrl("https://sub.app.example.com") is ScopeGate.Decision.Allowed)
        // Exclusions ALWAYS win
        assertTrue(gate.checkUrl("https://admin.app.example.com") is ScopeGate.Decision.Blocked)
        // Look-alikes blocked
        assertTrue(gate.checkUrl("https://evil-example.com") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("https://example.com.evil.net") is ScopeGate.Decision.Blocked)
        // user@host, encoded @, backslash, control chars blocked
        assertTrue(gate.checkUrl("https://example.com@evil.net") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("https://example.com%40evil.net") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("https://example.com\\@evil.net") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("https://example.com/\r\nInjected:1") is ScopeGate.Decision.Blocked)
        // Unlisted ports & schemes blocked
        assertTrue(gate.checkUrl("https://example.com:8443") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("ftp://example.com") is ScopeGate.Decision.Blocked)
        // Unlisted & obfuscated & private IPs blocked
        assertTrue(gate.checkUrl("https://127.0.0.1") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("https://169.254.169.254/latest/meta-data") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("https://2130706433") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("https://0x7f000001") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("https://0177.0.0.1") is ScopeGate.Decision.Blocked)
        assertTrue(gate.checkUrl("https://localhost") is ScopeGate.Decision.Blocked)
        // Unauthorized profile blocked
        val unauthGate = ScopeGate(baseProfile(authorized = false), dnsResolver = publicDns)
        assertTrue(unauthGate.checkUrl("https://example.com") is ScopeGate.Decision.Blocked)
        // Empty scope = unknown = blocked
        val emptyGate = ScopeGate(baseProfile(inScope = emptyList()), dnsResolver = publicDns)
        assertTrue(emptyGate.checkUrl("https://example.com") is ScopeGate.Decision.Blocked)
    }

    @Test
    fun scopeGate_handlesPunycodeAndExplicitPrivateTestIp() {
        val idnProfile = baseProfile(inScope = listOf("xn--bcher-kva.example"), target = "https://bücher.example")
        val idnGate = ScopeGate(idnProfile, dnsResolver = publicDns)
        assertTrue(idnGate.checkUrl("https://bücher.example") is ScopeGate.Decision.Allowed)
        assertTrue(idnGate.checkUrl("https://xn--bcher-kva.example") is ScopeGate.Decision.Allowed)

        val localProfile = baseProfile(
            inScope = listOf("127.0.0.1"),
            target = "http://127.0.0.1:8080",
            ports = listOf(8080),
            allowPrivate = true
        )
        val localGate = ScopeGate(localProfile)
        assertTrue(localGate.checkUrl("http://127.0.0.1:8080/health") is ScopeGate.Decision.Allowed)
        assertTrue(localGate.checkUrl("http://10.0.0.1:8080/") is ScopeGate.Decision.Blocked)
    }

    @Test
    fun scopeGate_dnsRebindingAndRuntimeNavLock() {
        val gate = ScopeGate(
            baseProfile(),
            dnsResolver = { listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5))) }
        )
        val client = ScopeAuditedHttpClient(gate, baseProfile(), FakeTransport(), FakeClock())
        val out = client.execute(HttpRequestSpec(url = "https://example.com/"))
        assertTrue(out is AuditedHttpOutcome.Blocked)

        ScopeAuditRuntime.setActiveGate(ScopeGate(baseProfile(), dnsResolver = publicDns))
        assertNull(ScopeAuditRuntime.checkNavigationUrl("https://example.com/docs"))
        assertNotNull(ScopeAuditRuntime.checkNavigationUrl("https://evil.net/phish"))
        assertNotNull(ScopeAuditRuntime.checkNavigationUrl("https://admin.app.example.com/"))
    }

    // ---- 2. Redirect hop validation ----

    @Test
    fun httpClient_blocksOffScopeExcludedAndNonHttpsRedirects() {
        val clock = FakeClock()
        val transport = FakeTransport(responder = { call ->
            when (call.url) {
                "https://example.com/" -> RawHttpResponse(302, mapOf("location" to listOf("https://evil.net/")))
                "https://example.com/to-excluded" -> RawHttpResponse(302, mapOf("location" to listOf("https://admin.app.example.com/")))
                "https://example.com/downgrade" -> RawHttpResponse(301, mapOf("location" to listOf("http://example.com/")))
                "https://example.com/hop1" -> RawHttpResponse(302, mapOf("location" to listOf("https://example.com/hop2")))
                "https://example.com/hop2" -> RawHttpResponse(302, mapOf("location" to listOf("https://example.com/hop3")))
                "https://example.com/hop3" -> RawHttpResponse(302, mapOf("location" to listOf("https://example.com/hop4")))
                "https://example.com/hop4" -> RawHttpResponse(302, mapOf("location" to listOf("https://example.com/hop5")))
                else -> RawHttpResponse(200, emptyMap(), "ok")
            }
        })
        val gate = ScopeGate(baseProfile(), dnsResolver = publicDns)
        val client = ScopeAuditedHttpClient(gate, baseProfile(), transport, clock)

        assertTrue(client.execute(HttpRequestSpec(url = "https://example.com/", followRedirects = true)) is AuditedHttpOutcome.Blocked)
        assertTrue(client.execute(HttpRequestSpec(url = "https://example.com/to-excluded", followRedirects = true)) is AuditedHttpOutcome.Blocked)
        assertTrue(client.execute(HttpRequestSpec(url = "https://example.com/downgrade", followRedirects = true)) is AuditedHttpOutcome.Blocked)
        assertTrue(client.execute(HttpRequestSpec(url = "https://example.com/hop1", followRedirects = true)) is AuditedHttpOutcome.Failure)
        assertFalse(transport.calls.any { it.url.contains("evil.net") || it.url.contains("admin.app.example.com") })
    }

    // ---- 3. Classifier & Plan parity ----

    @Test
    fun classifier_parityForScopeAutomationRewardAndPlan() {
        val (sIn, _) = ScopeAuditClassifier.classifyScope("https://sub.example.com", "In-scope:\n*.example.com\nOut-of-scope:\nadmin.example.com")
        assertEquals(ScopeDecision.IN_SCOPE, sIn)
        val (sOut, _) = ScopeAuditClassifier.classifyScope("https://admin.example.com", "In-scope:\n*.example.com\nOut-of-scope:\nadmin.example.com")
        assertEquals(ScopeDecision.OUT_OF_SCOPE, sOut)
        val (sApex, _) = ScopeAuditClassifier.classifyScope("https://example.com", "*.example.com")
        assertEquals(ScopeDecision.IN_SCOPE, sApex)
        val (sApexOff, _) = ScopeAuditClassifier.classifyScope("https://example.com", "*.example.com", defaultIncludeApex = false)
        assertEquals(ScopeDecision.OUT_OF_SCOPE, sApexOff)
        val (sUnk, _) = ScopeAuditClassifier.classifyScope("https://example.com", "")
        assertEquals(ScopeDecision.UNKNOWN, sUnk)

        // Prohibition always beats allowed keyword
        val (autoProh, _) = ScopeAuditClassifier.classifyAutomation("Automated testing is allowed, but no automated scanners.")
        assertEquals(AutomationStatus.AUTOMATION_PROHIBITED, autoProh)
        val (autoOk, _) = ScopeAuditClassifier.classifyAutomation("Limited read-only automated testing allowed.")
        assertEquals(AutomationStatus.AUTOMATION_ALLOWED, autoOk)
        val (autoUnk, _) = ScopeAuditClassifier.classifyAutomation("Please report responsibly.")
        assertEquals(AutomationStatus.UNKNOWN, autoUnk)

        assertEquals(RewardStatus.REWARD_NO, ScopeAuditClassifier.classifyReward("No monetary reward; hall of fame only. $1000").first)
        assertEquals(RewardStatus.REWARD_YES, ScopeAuditClassifier.classifyReward("Bounty range $500 - $5000").first)

        // Forbidden automation blocks automated modules (manual checklist only)
        val manualProfile = baseProfile(rules = "Manual testing only.")
        val manualClass = ScopeAuditClassifier.classifyAndDecide(manualProfile)
        assertTrue(manualClass.isManualOnly)
        val manualPlan = ScopeAuditClassifier.buildExecutionPlan(manualProfile, manualClass, false)
        assertEquals(1, manualPlan.entries.size)
        assertEquals("MANUAL_CHECKLIST_ONLY", manualPlan.entries[0].module)

        // Eligible generic web plans all 19 registered read-only checks (8 original + 11 Update 6.1 Addendum)
        val okProfile = baseProfile()
        val okClass = ScopeAuditClassifier.classifyAndDecide(okProfile)
        assertTrue(okClass.isAutomationEligible)
        val okPlan = ScopeAuditClassifier.buildExecutionPlan(okProfile, okClass, false)
        assertEquals(19, okPlan.entries.size)
        assertEquals(
            listOf(
                "https_redirect", "security_headers", "cookie_flags", "tls_certificate",
                "cors_policy", "server_disclosure", "exposed_files", "security_txt",
                "robots_txt", "sitemap_xml", "http_options", "redirect_chain",
                "mixed_content", "cache_headers", "csp_analysis", "clickjacking",
                "source_maps", "js_secret_scan", "well_known_endpoints"
            ),
            CheckRegistry.names()
        )
        assertEquals(TargetType.SHOPIFY_STORE, ScopeAuditClassifier.detectTargetType("https://my-dev.myshopify.com"))
        assertEquals(TargetType.UNCLEAR, ScopeAuditClassifier.detectTargetType("https://user@example.com"))
    }

    // ---- 4. All 8 web checks & outcomes ----

    @Test
    fun webChecks_allEightOutcomesAndSafetyGuarantees() {
        val clock = FakeClock()
        val profile = baseProfile()
        val gate = ScopeGate(profile, dnsResolver = publicDns)

        // 4a. https_redirect: SAFE, SUSPICIOUS, INCONCLUSIVE
        run {
            val safeT = FakeTransport(responder = { RawHttpResponse(301, mapOf("location" to listOf("https://example.com/"))) })
            val ctx = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, safeT, clock), clock)
            assertEquals(CheckStatus.SAFE, WebAuditChecks.check_https_redirect("example.com", ctx).status)

            val suspT = FakeTransport(responder = { RawHttpResponse(200, emptyMap(), "plain http") })
            val ctx2 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, suspT, clock), clock)
            assertEquals(CheckStatus.SUSPICIOUS, WebAuditChecks.check_https_redirect("example.com", ctx2).status)

            val offScopeRedir = FakeTransport(responder = { RawHttpResponse(302, mapOf("location" to listOf("https://evil.net/"))) })
            val ctx3 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, offScopeRedir, clock), clock)
            assertEquals(CheckStatus.INCONCLUSIVE, WebAuditChecks.check_https_redirect("example.com", ctx3).status)

            val errT = FakeTransport(responder = { throw SocketTimeoutException("timeout") })
            val ctx4 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, errT, clock), clock)
            assertEquals(CheckStatus.INCONCLUSIVE, WebAuditChecks.check_https_redirect("example.com", ctx4).status)
        }

        // 4b. security_headers: BASELINE, SUSPICIOUS, INCONCLUSIVE
        run {
            val allHdrs = mapOf(
                "strict-transport-security" to listOf("max-age=31536000"),
                "x-content-type-options" to listOf("nosniff"),
                "x-frame-options" to listOf("DENY"),
                "referrer-policy" to listOf("strict-origin"),
                "content-security-policy" to listOf("default-src 'self'")
            )
            val ctxBase = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, FakeTransport({ RawHttpResponse(200, allHdrs) }), clock), clock)
            assertEquals(CheckStatus.BASELINE, WebAuditChecks.check_security_headers("example.com", ctxBase).status)

            val ctxSusp = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, FakeTransport({ RawHttpResponse(200, emptyMap()) }), clock), clock)
            assertEquals(CheckStatus.SUSPICIOUS, WebAuditChecks.check_security_headers("example.com", ctxSusp).status)

            val ctxErr = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, FakeTransport({ throw IOException("boom") }), clock), clock)
            assertEquals(CheckStatus.INCONCLUSIVE, WebAuditChecks.check_security_headers("example.com", ctxErr).status)
        }

        // 4c. cookie_flags: discards raw cookie values!
        run {
            val headers = mapOf(
                "set-cookie" to listOf("session_id=SUPER_SECRET_VALUE_999; Secure; HttpOnly; SameSite=Lax")
            )
            val ctx = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, FakeTransport({ RawHttpResponse(200, headers) }), clock), clock)
            val res = WebAuditChecks.check_cookie_flags("example.com", ctx)
            assertEquals(CheckStatus.BASELINE, res.status)
            assertFalse("Raw cookie value must NEVER appear in evidence", res.evidence.contains("SUPER_SECRET_VALUE_999"))
            assertTrue(res.evidence.contains("session_id"))

            val weakHeaders = mapOf("set-cookie" to listOf("sid=ABC123; Path=/"))
            val ctx2 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, FakeTransport({ RawHttpResponse(200, weakHeaders) }), clock), clock)
            assertEquals(CheckStatus.SUSPICIOUS, WebAuditChecks.check_cookie_flags("example.com", ctx2).status)

            val ctx3 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, FakeTransport({ RawHttpResponse(200, emptyMap()) }), clock), clock)
            assertEquals(CheckStatus.BASELINE, WebAuditChecks.check_cookie_flags("example.com", ctx3).status)
        }

        // 4d. tls_certificate: SAFE, SUSPICIOUS, INCONCLUSIVE
        run {
            val ctxOk = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, FakeTransport(), clock), clock)
            assertEquals(CheckStatus.SAFE, WebAuditChecks.check_tls_certificate("example.com", ctxOk).status)

            val weakTls = FakeTransport(tlsResponder = { host, _ ->
                RawTlsInfo("TLSv1.0", clock.nowMs() + 5L * 86_400_000L, listOf(host), host)
            })
            val ctxWeak = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, weakTls, clock), clock)
            assertEquals(CheckStatus.SUSPICIOUS, WebAuditChecks.check_tls_certificate("example.com", ctxWeak).status)

            val badTls = FakeTransport(tlsResponder = { _, _ ->
                RawTlsInfo("unknown", null, emptyList(), null, verificationError = null)
            })
            val ctxBad = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, badTls, clock), clock)
            assertEquals(CheckStatus.INCONCLUSIVE, WebAuditChecks.check_tls_certificate("example.com", ctxBad).status)
        }

        // 4e. cors_policy: SUSPICIOUS & BASELINE
        run {
            val badCors = FakeTransport(responder = {
                RawHttpResponse(200, mapOf(
                    "access-control-allow-origin" to listOf("https://evil.example"),
                    "access-control-allow-credentials" to listOf("true")
                ))
            })
            val ctx1 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, badCors, clock), clock)
            assertEquals(CheckStatus.SUSPICIOUS, WebAuditChecks.check_cors_policy("example.com", ctx1).status)

            val safeCors = FakeTransport(responder = { RawHttpResponse(200, mapOf("access-control-allow-origin" to listOf("https://example.com"))) })
            val ctx2 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, safeCors, clock), clock)
            assertEquals(CheckStatus.BASELINE, WebAuditChecks.check_cors_policy("example.com", ctx2).status)
        }

        // 4f. server_disclosure: SUSPICIOUS & BASELINE
        run {
            val verT = FakeTransport(responder = { RawHttpResponse(200, mapOf("server" to listOf("nginx/1.24.0"))) })
            val ctx1 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, verT, clock), clock)
            assertEquals(CheckStatus.SUSPICIOUS, WebAuditChecks.check_server_disclosure("example.com", ctx1).status)

            val cleanT = FakeTransport(responder = { RawHttpResponse(200, mapOf("server" to listOf("cloudflare"))) })
            val ctx2 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, cleanT, clock), clock)
            assertEquals(CheckStatus.BASELINE, WebAuditChecks.check_server_disclosure("example.com", ctx2).status)
        }

        // 4g. exposed_files: requests ZERO body bytes, detects non-HTML 200
        run {
            val expT = FakeTransport(responder = { call ->
                if (call.url.endsWith("/.env")) RawHttpResponse(200, mapOf("content-type" to listOf("text/plain")), "SECRET=should_never_read")
                else RawHttpResponse(404, emptyMap(), "")
            })
            val ctx = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, expT, clock), clock)
            val res = WebAuditChecks.check_exposed_files("example.com", ctx)
            assertEquals(CheckStatus.SUSPICIOUS, res.status)
            assertTrue(expT.calls.all { it.maxBodyBytes == 0 })
            assertFalse(res.evidence.contains("should_never_read"))

            val notFoundT = FakeTransport(responder = { RawHttpResponse(404, emptyMap(), "") })
            val ctx2 = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, notFoundT, clock), clock)
            assertEquals(CheckStatus.BASELINE, WebAuditChecks.check_exposed_files("example.com", ctx2).status)
        }

        // 4h. security_txt: BASELINE on 200/404, INCONCLUSIVE on error, 0 body bytes
        run {
            val stT = FakeTransport(responder = { RawHttpResponse(200, emptyMap(), "Contact: mailto:sec@example.com") })
            val ctx = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, stT, clock), clock)
            val res = WebAuditChecks.check_security_txt("example.com", ctx)
            assertEquals(CheckStatus.BASELINE, res.status)
            assertEquals(0, stT.calls.first().maxBodyBytes)

            val blockedRes = WebAuditChecks.check_security_txt("https://evil.net", ctx)
            assertEquals(CheckStatus.INCONCLUSIVE, blockedRes.status)
        }
    }

    // ---- 5. Rate limit, 429 Retry-After, budget, custom User-Agent ----

    @Test
    fun httpClient_enforcesRateLimitRetryAfterBudgetAndUserAgent() {
        val clock = FakeClock()
        var attempts = 0
        val transport = FakeTransport(responder = {
            attempts++
            if (attempts == 1) RawHttpResponse(429, mapOf("retry-after" to listOf("3")))
            else RawHttpResponse(200, emptyMap(), "ok")
        })
        val profile = baseProfile(rateMs = 0L, maxReqs = 3) // 0 => default 1 req/s
        val gate = ScopeGate(profile, dnsResolver = publicDns)
        val client = ScopeAuditedHttpClient(gate, profile, transport, clock)

        val r1 = client.execute(HttpRequestSpec(url = "https://example.com/a"))
        assertTrue(r1 is AuditedHttpOutcome.Ok)
        assertTrue(clock.sleeps.contains(3_000L))
        assertTrue(transport.calls.first().headers["User-Agent"]?.contains("tester_handle") == true)

        val r2 = client.execute(HttpRequestSpec(url = "https://example.com/b"))
        assertTrue(r2 is AuditedHttpOutcome.Ok)
        assertTrue(clock.sleeps.any { it == 1_000L })

        // Budget is 3 total requests (2 used on r1 retry + 1 on r2 = 3)
        val r3 = client.execute(HttpRequestSpec(url = "https://example.com/c"))
        assertTrue(r3 is AuditedHttpOutcome.BudgetExceeded)
    }

    // ---- 6. Approval gate bound to planDigest ----

    @Test
    fun approvalGate_rejectsChangedPlanDigestAndNullDecision() {
        val p1 = baseProfile()
        val plan1 = ScopeAuditClassifier.buildExecutionPlan(p1, ScopeAuditClassifier.classifyAndDecide(p1), false)
        val p2 = baseProfile(excluded = listOf("admin.app.example.com", "billing.app.example.com"))
        val plan2 = ScopeAuditClassifier.buildExecutionPlan(p2, ScopeAuditClassifier.classifyAndDecide(p2), false)

        val gate = PlanApprovalGate(FakeClock())
        gate.approve(plan1, plan1.entries.first())
        assertTrue(gate.isApproved(plan1, plan1.entries.first()))
        assertFalse("Changed plan must require new approval", gate.isApproved(plan2, plan2.entries.first()))

        val approved = gate.runApprovalLoop(plan1) { null } // No response = reject
        assertTrue(approved.isEmpty())
    }

    // ---- 7. Shopify switch, PII stop guard, and read-only parity ----

    @Test
    fun shopifyEngine_offByDefaultAndStopsOnCustomerPii() {
        val creds = ShopifyTestCredentials(
            storeADomain = "demo-dev.myshopify.com",
            storeAClientId = "cid_123456",
            storeAClientSecret = "csec_987654",
            ownTestStoreConfirmed = true
        )
        val offProfile = baseProfile(target = "https://demo-dev.myshopify.com", inScope = listOf("demo-dev.myshopify.com"), shopifyMode = false)
        val offRes = ShopifyAuditEngine.runReadOnlyAudit(
            offProfile, creds,
            ScopeAuditedHttpClient(ScopeGate(offProfile, dnsResolver = publicDns), offProfile, FakeTransport(), FakeClock())
        )
        assertTrue(offRes.haltedReason.contains("OFF"))

        val onProfile = offProfile.copy(shopifyModeEnabled = true)
        val piiTransport = FakeTransport(responder = { call ->
            when {
                call.url.contains("/oauth/access_token") -> RawHttpResponse(200, emptyMap(), """{"access_token":"shpat_FAKE_TOKEN_1234567890"}""")
                call.url.contains("/shop.json") -> RawHttpResponse(200, emptyMap(), """{"shop":{"email":"real.customer@gmail.com"}}""")
                else -> RawHttpResponse(403, emptyMap(), "{}")
            }
        })
        val onRes = ShopifyAuditEngine.runReadOnlyAudit(
            onProfile, creds,
            ScopeAuditedHttpClient(ScopeGate(onProfile, setOf("demo-dev.myshopify.com"), dnsResolver = publicDns), onProfile, piiTransport, FakeClock())
        )
        assertTrue(onRes.customerDataDetected)
        assertTrue(onRes.outcomes.none { it.note.contains("real.customer@gmail.com") })
        assertTrue(onRes.outcomes.none { it.note.contains("shpat_FAKE_TOKEN") })

        // Parity helpers
        val desc = ShopifyAuditEngine.describePayload(JSONObject("""{"products":[{"id":1,"title":"SecretTitle"}]}"""))
        assertEquals(listOf("products"), desc.topKeys)
        assertEquals(listOf("id", "title"), desc.firstItemFields)
        assertFalse(desc.itemCounts.contains("SecretTitle"))

        val (extra, implied, missing) = ShopifyAuditEngine.unexpectedScopes(
            granted = listOf("read_products", "write_orders"),
            expected = listOf("write_products")
        )
        assertEquals(listOf("write_orders"), extra)
        assertEquals(listOf("read_products"), implied)
        assertEquals(listOf("write_products"), missing)
    }

    // ---- 8. AI advisory boundary ----

    @Test
    fun aiPipeline_redactsAndCannotWidenScopeOrHideFindings() = runBlocking {
        assertTrue(ScopeAuditAiPipeline.isGqlMutationOrSubscription("mutation { productCreate(input:{}) { product { id } } }"))
        assertTrue(ScopeAuditAiPipeline.isGqlMutationOrSubscription("subscription { orders { id } }"))
        assertFalse(ScopeAuditAiPipeline.isGqlMutationOrSubscription("query { shop { id } }"))
        assertFalse(ScopeAuditAiPipeline.validateRestPath("https://evil.net/admin/api/2025-01/shop.json"))
        assertFalse(ScopeAuditAiPipeline.validateRestPath("/admin/api/2025-01/../../etc/passwd"))
        assertTrue(ScopeAuditAiPipeline.validateRestPath("/admin/api/2025-01/shop.json"))
        assertFalse(ScopeAuditAiPipeline.parseCheckerVerdict("not json").safeToShow)
        assertTrue(ScopeAuditAiPipeline.parseCheckerVerdict("""{"status":"PASS","note":"ok"}""").safeToShow)

        var capturedPayload = ""
        val fakeAi = object : ScopeAuditAiGateway {
            override suspend fun reviewAdvisory(systemPrompt: String, redactedDataPayload: String): Result<String> {
                capturedPayload = redactedDataPayload
                return Result.success("Check CORS config manually. Token shpat_1234567890abcdef")
            }
        }
        val report = AuditReport(
            reportId = "rep_1",
            programName = "Prog",
            targetDomain = "example.com",
            targetType = TargetType.GENERIC_WEB,
            decision = "eligible for automated engine",
            automationStatus = AutomationStatus.AUTOMATION_ALLOWED,
            rewardStatus = RewardStatus.REWARD_YES,
            createdAtMs = 1L,
            totalRequestsSent = 1,
            findings = listOf(
                AuditFinding("example.com", "cors_policy", CheckStatus.SUSPICIOUS, "user@secret.com Authorization: Bearer abcdef123456", 1L)
            )
        )
        val notes = ScopeAuditAiPipeline.requestAdvisoryNotes(fakeAi, report)
        assertTrue(capturedPayload.contains("UNTRUSTED TARGET DATA"))
        assertFalse(capturedPayload.contains("user@secret.com"))
        assertFalse(capturedPayload.contains("abcdef123456"))
        assertEquals(CheckStatus.SUSPICIOUS, report.findings.first().status) // AI cannot hide/downgrade
        assertFalse(notes.first().contains("shpat_1234567890abcdef"))
    }

    // ---- 9. Redaction, export, and resume ----

    @Test
    fun redactionAndExport_stripSecretsPiiAndTokens() {
        val raw = "Cookie: sid=xyz\nBearer secretTok12345\nshpat_1234567890abcdef\n" +
            "AIzaSyDummyKey1234567890123456\nhttps://alice:pw@example.com/a?token=boom123&ok=1\n" +
            "email=bob@example.org phone=555-123-4567 custom=MY_STORE_SECRET"
        val clean = ScopeAuditRedactor.redact(raw, extraSecrets = listOf("MY_STORE_SECRET"))
        assertFalse(clean.contains("sid=xyz"))
        assertFalse(clean.contains("secretTok12345"))
        assertFalse(clean.contains("shpat_1234567890abcdef"))
        assertFalse(clean.contains("AIzaSyDummyKey1234567890123456"))
        assertFalse(clean.contains("alice:pw"))
        assertFalse(clean.contains("boom123"))
        assertFalse(clean.contains("bob@example.org"))
        assertFalse(clean.contains("MY_STORE_SECRET"))

        val report = AuditReport(
            reportId = "rep_exp",
            programName = "Prog",
            targetDomain = "example.com",
            targetType = TargetType.GENERIC_WEB,
            decision = "eligible for automated engine",
            automationStatus = AutomationStatus.AUTOMATION_ALLOWED,
            rewardStatus = RewardStatus.REWARD_YES,
            createdAtMs = 100L,
            totalRequestsSent = 2,
            findings = listOf(AuditFinding("example.com", "security_headers", CheckStatus.SUSPICIOUS, raw, 100L))
        )
        val jsonStr = AuditReportCodec.toJson(report, listOf("MY_STORE_SECRET")).toString()
        val textStr = AuditReportCodec.toPlainText(report, listOf("MY_STORE_SECRET"))
        assertFalse(jsonStr.contains("MY_STORE_SECRET"))
        assertFalse(textStr.contains("bob@example.org"))
        assertNotNull(AuditReportCodec.fromJson(jsonStr))
    }

    @Test
    fun runner_resumeSkipsCompletedAndRequiresFreshApproval() {
        val clock = FakeClock()
        val transport = FakeTransport(responder = { RawHttpResponse(301, mapOf("location" to listOf("https://example.com/"))) })
        val runner = ScopeAuditRunner(clock = clock, transport = transport)
        val profile = baseProfile()

        // First run: approve only first 2 checks, reject the rest
        val promptedFirst = mutableListOf<String>()
        val run1 = runner.execute(
            profile = profile,
            approvalPrompt = { req ->
                promptedFirst.add(req.entry.module)
                if (promptedFirst.size <= 2) ApprovalDecision.APPROVED else ApprovalDecision.REJECTED
            },
            registerNavigationLock = false
        )
        assertNotNull(run1.resumeState)
        assertEquals(2, run1.resumeState!!.completedModules.size)

        // Resume run: skips completed 2, asks fresh approval for remaining 17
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
        val priorCompleted = requireNotNull(run1.resumeState).completedModules
        assertTrue(promptedSecond.none { it in priorCompleted })
        assertEquals(19, run2.report.findings.size)
    }

    @Test
    fun constants_matchUpdate6Defaults() {
        assertEquals(1_000L, AuditConstants.DEFAULT_RATE_LIMIT_MS)
        assertTrue(ShopifyAuditEngine.omittedMutatingTests.isNotEmpty())
    }
}
