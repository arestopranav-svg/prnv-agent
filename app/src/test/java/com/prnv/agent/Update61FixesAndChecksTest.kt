package com.prnv.agent

import com.prnv.agent.core.AgentSafety
import com.prnv.agent.core.TapPolicy
import com.prnv.agent.core.audit.AuditClock
import com.prnv.agent.core.audit.AuditConstants
import com.prnv.agent.core.audit.AuditFinding
import com.prnv.agent.core.audit.AuditReport
import com.prnv.agent.core.audit.AuditReportCodec
import com.prnv.agent.core.audit.AuditTransport
import com.prnv.agent.core.audit.AutomationStatus
import com.prnv.agent.core.audit.CheckStatus
import com.prnv.agent.core.audit.ConfidenceLevel
import com.prnv.agent.core.audit.FindingSeverity
import com.prnv.agent.core.audit.ProgramProfile
import com.prnv.agent.core.audit.RawHttpResponse
import com.prnv.agent.core.audit.RawTlsInfo
import com.prnv.agent.core.audit.RewardStatus
import com.prnv.agent.core.audit.ScopeAuditedHttpClient
import com.prnv.agent.core.audit.ScopeGate
import com.prnv.agent.core.audit.ShopifyAuditEngine
import com.prnv.agent.core.audit.TargetType
import com.prnv.agent.core.audit.WebAuditChecks
import com.prnv.agent.core.audit.WebAuditExtendedChecks
import com.prnv.agent.core.audit.WebCheckContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Unit tests for Update 6.1 fixes and Addendum read-only Scope-Audit checks.
 * Uses strictly fake transports and a fake clock (zero real network calls).
 */
class Update61FixesAndChecksTest {

    private class FakeClock(var currentMs: Long = 1_750_000_000_000L) : AuditClock {
        override fun nowMs(): Long = currentMs
        override fun sleepMs(ms: Long) {
            currentMs += ms
        }
    }

    private data class RecordedHttp(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val maxBodyBytes: Int
    )

    private data class RecordedRawGet(
        val host: String,
        val port: Int,
        val path: String,
        val headers: Map<String, String>,
        val timeoutMs: Int
    )

    private class FakeTransport(
        private val responder: (RecordedHttp) -> RawHttpResponse = { RawHttpResponse(200, emptyMap(), "") },
        private val rawGetResponder: (RecordedRawGet) -> RawHttpResponse = {
            RawHttpResponse(301, mapOf("location" to listOf("https://example.com/")), "")
        },
        private val tlsResponder: (String, Int) -> RawTlsInfo = { host, _ ->
            RawTlsInfo(
                protocol = "TLSv1.3",
                expiresAtMs = 1_750_000_000_000L + 60L * 86_400_000L,
                subjectDnsNames = listOf(host, "www.$host"),
                commonName = host,
                cipherSuite = "TLS_AES_256_GCM_SHA384"
            )
        }
    ) : AuditTransport {
        val httpCalls = mutableListOf<RecordedHttp>()
        val rawGetCalls = mutableListOf<RecordedRawGet>()

        override fun execute(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
            maxBodyBytes: Int
        ): RawHttpResponse {
            val call = RecordedHttp(method, url, headers, maxBodyBytes)
            httpCalls.add(call)
            return responder(call)
        }

        override fun rawHttpGetHeadersOnly(
            host: String,
            port: Int,
            path: String,
            headers: Map<String, String>,
            timeoutMs: Int
        ): RawHttpResponse {
            val call = RecordedRawGet(host, port, path, headers, timeoutMs)
            rawGetCalls.add(call)
            return rawGetResponder(call)
        }

        override fun inspectTls(host: String, port: Int, timeoutMs: Int): RawTlsInfo =
            tlsResponder(host, port)
    }

    private val publicDns: (String) -> List<InetAddress> = {
        listOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte())))
    }

    private fun baseProfile(
        inScope: List<String> = listOf("example.com", "other.example.com", "my-store.myshopify.com"),
        target: String = "https://example.com",
        shopifyMode: Boolean = false
    ) = ProgramProfile(
        programName = "Authorized Test",
        platformUsername = "tester1",
        targetUrl = target,
        inScopeDomains = inScope,
        automationRulesText = "Limited read-only automated testing allowed.",
        rewardInfoText = "Bounty range $100 - $1000",
        authorizedByUser = true,
        shopifyModeEnabled = shopifyMode,
        maxRequestsPerRun = 60
    )

    // ---- Fix 1: https_redirect headers-only raw socket GET ----

    @Test
    fun fix1_httpsRedirect_usesHeadersOnly_handlesAllCasesAndHeaderParser() {
        val clock = FakeClock()
        val profile = baseProfile()
        val gate = ScopeGate(profile, dnsResolver = publicDns)

        // Redirect to HTTPS on same host -> SAFE via rawHttpGetHeadersOnly (never execute!)
        val tSafe = FakeTransport(rawGetResponder = {
            RawHttpResponse(301, mapOf("location" to listOf("https://example.com/")))
        })
        val ctxSafe = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, tSafe, clock), clock)
        val rSafe = WebAuditChecks.check_https_redirect("example.com", ctxSafe)
        assertEquals(CheckStatus.SAFE, rSafe.status)
        assertEquals(1, tSafe.rawGetCalls.size)
        assertEquals(0, tSafe.httpCalls.size)
        assertEquals(80, tSafe.rawGetCalls[0].port)
        assertTrue(tSafe.rawGetCalls[0].headers["User-Agent"]?.contains("tester1") == true)

        // No redirect (HTTP 200) -> SUSPICIOUS
        val tNoRedir = FakeTransport(rawGetResponder = { RawHttpResponse(200, emptyMap()) })
        val ctxNoRedir = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, tNoRedir, clock), clock)
        assertEquals(CheckStatus.SUSPICIOUS, WebAuditChecks.check_https_redirect("example.com", ctxNoRedir).status)

        // Redirect to DIFFERENT host (even in-scope) -> INCONCLUSIVE (not followed)
        val tOther = FakeTransport(rawGetResponder = {
            RawHttpResponse(302, mapOf("location" to listOf("https://other.example.com/")))
        })
        val ctxOther = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, tOther, clock), clock)
        val rOther = WebAuditChecks.check_https_redirect("example.com", ctxOther)
        assertEquals(CheckStatus.INCONCLUSIVE, rOther.status)
        assertTrue(rOther.evidence.contains("different host", ignoreCase = true))

        // Timeout / error -> INCONCLUSIVE
        val tErr = FakeTransport(rawGetResponder = { throw SocketTimeoutException("connect timed out") })
        val ctxErr = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, tErr, clock), clock)
        assertEquals(CheckStatus.INCONCLUSIVE, WebAuditChecks.check_https_redirect("example.com", ctxErr).status)

        // Header parser reads ONLY status line + headers, strips Set-Cookie, empty body
        val parsed = ScopeAuditedHttpClient.parseRawHttpHeadersOnly(
            "HTTP/1.1 301 Moved Permanently\r\nLocation: https://example.com/\r\nSet-Cookie: sid=SECRET\r\n\r\n"
        )
        assertEquals(301, parsed.statusCode)
        assertEquals("https://example.com/", parsed.header("location"))
        assertTrue(parsed.headerValues("set-cookie").isEmpty())
        assertEquals("", parsed.body)
    }

    // ---- Fix 2: cookie_flags empty -> BASELINE ----

    @Test
    fun fix2_cookieFlags_noSetCookieReturnsBaseline() {
        val clock = FakeClock()
        val profile = baseProfile()
        val gate = ScopeGate(profile, dnsResolver = publicDns)
        val ctx = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, FakeTransport({ RawHttpResponse(200, emptyMap()) }), clock), clock)
        val res = WebAuditChecks.check_cookie_flags("example.com", ctx)
        assertEquals(CheckStatus.BASELINE, res.status)
        assertTrue(res.evidence.contains("no cookies", ignoreCase = true))
    }

    // ---- Fix 5: Generic WebView tap rejection ----

    @Test
    fun fix5_tapPolicy_rejectsGenericWebViewOnExpectedAndFallbackCoordPaths() {
        val genericWebView = TapPolicy.NodeInfo(
            index = 1,
            text = "",
            desc = "",
            viewId = "",
            className = "android.webkit.WebView",
            bounds = TapPolicy.Box(0, 100, 1080, 2200),
            clickable = true,
            enabled = true,
            visible = true
        )
        assertTrue(TapPolicy.isGenericWebViewNode(genericWebView))

        val resExpected = TapPolicy.validateTargetBeforeTap(
            expected = genericWebView,
            liveNodes = listOf(genericWebView),
            actionIndex = 1
        )
        assertTrue(resExpected is TapPolicy.TargetValidation.Rejected)
        assertEquals("generic_webview", (resExpected as TapPolicy.TargetValidation.Rejected).reason)

        val resFallback = TapPolicy.validateTargetBeforeTap(
            expected = null,
            liveNodes = listOf(genericWebView),
            actionIndex = -1,
            fallbackCoord = TapPolicy.Pt(500, 500),
            hasWebView = true
        )
        assertTrue(resFallback is TapPolicy.TargetValidation.Rejected)
        assertEquals("generic_webview", (resFallback as TapPolicy.TargetValidation.Rejected).reason)

        // Meaningful button inside WebView is still allowed
        val realBtn = genericWebView.copy(index = 2, className = "android.widget.Button", text = "Play sample", bounds = TapPolicy.Box(100, 300, 400, 400))
        val resReal = TapPolicy.validateTargetBeforeTap(expected = realBtn, liveNodes = listOf(genericWebView, realBtn), actionIndex = 2)
        assertTrue(resReal is TapPolicy.TargetValidation.Valid)
    }

    // ---- Fix 6: False payment trigger (Audible homepage vs real payment UI) ----

    @Test
    fun fix6_paymentDetection_ignoresAudibleHomepage_flagsRealCheckout() {
        val audibleHome = AgentSafety.evaluatePaymentPage(
            screenPackage = "com.android.chrome",
            screenTexts = listOf("Audible", "Search audiobooks", "Start free trial", "Best sellers", "Atomic Habits", "Browse genres"),
            userCommand = "Open Audible and search for Atomic Habits"
        )
        assertFalse(audibleHome.isPaymentPage)
        assertEquals(AgentSafety.PaymentPageAction.ALLOW, audibleHome.action)

        // Book price on homepage next to a generic "Start free trial" banner without buy/pay/checkout/subscribe UI
        val audibleBookList = AgentSafety.evaluatePaymentPage(
            screenPackage = "com.audible.application",
            screenTexts = listOf("Audible", "Search", "Start free trial", "₹599", "Top Books", "Listen now"),
            userCommand = "Search for books"
        )
        assertFalse(audibleBookList.isPaymentPage)
        assertEquals(AgentSafety.PaymentPageAction.ALLOW, audibleBookList.action)

        // Real checkout UI: price + Buy Now -> STOP_AND_BACK
        val realCheckout = AgentSafety.evaluatePaymentPage(
            screenPackage = "com.example.shop",
            screenTexts = listOf("Total ₹999", "Buy now"),
            userCommand = "Browse books"
        )
        assertTrue(realCheckout.isPaymentPage)
        assertEquals(AgentSafety.PaymentPageAction.STOP_AND_BACK, realCheckout.action)

        // Real card/payment screen -> STOP_AND_BACK
        val cardScreen = AgentSafety.evaluatePaymentPage(
            screenPackage = "com.example.shop",
            screenTexts = listOf("Card number", "Expiry", "Proceed to pay"),
            userCommand = "Open profile"
        )
        assertTrue(cardScreen.isPaymentPage)
        assertEquals(AgentSafety.PaymentPageAction.STOP_AND_BACK, cardScreen.action)
    }

    // ---- Addendum: strengthened CORS, TLS, exposed_files + all 11 new read-only checks ----

    @Test
    fun addendum_strengthenedCorsTlsAndExposedFiles() {
        val clock = FakeClock()
        val profile = baseProfile()
        val gate = ScopeGate(profile, dnsResolver = publicDns)

        // CORS: reflected + creds -> HIGH SUSPICIOUS; reflected without creds -> BASELINE LOW; wildcard -> BASELINE INFO
        val corsHighT = FakeTransport({
            RawHttpResponse(200, mapOf("access-control-allow-origin" to listOf("https://evil.example"), "access-control-allow-credentials" to listOf("true")))
        })
        val corsHigh = WebAuditChecks.check_cors_policy("example.com", WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, corsHighT, clock), clock))
        assertEquals(CheckStatus.SUSPICIOUS, corsHigh.status)
        assertEquals(FindingSeverity.HIGH, corsHigh.severity)

        val corsWildT = FakeTransport({ RawHttpResponse(200, mapOf("access-control-allow-origin" to listOf("*"), "access-control-allow-credentials" to listOf("true"))) })
        val corsWild = WebAuditChecks.check_cors_policy("example.com", WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, corsWildT, clock), clock))
        assertEquals(CheckStatus.BASELINE, corsWild.status)

        val corsNoCredT = FakeTransport({ RawHttpResponse(200, mapOf("access-control-allow-origin" to listOf("https://evil.example"))) })
        val corsNoCred = WebAuditChecks.check_cors_policy("example.com", WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, corsNoCredT, clock), clock))
        assertEquals(CheckStatus.BASELINE, corsNoCred.status)

        // TLS: includes protocol, cipher, SAN list, and 30 / 14 / 7 day warnings
        fun tlsWithDays(days: Long) = WebAuditChecks.check_tls_certificate(
            "example.com",
            WebCheckContext(
                gate,
                ScopeAuditedHttpClient(gate, profile, FakeTransport(tlsResponder = { host, _ ->
                    RawTlsInfo("TLSv1.3", clock.nowMs() + days * 86_400_000L, listOf(host, "api.$host"), host, cipherSuite = "TLS_AES_256_GCM_SHA384")
                }), clock),
                clock
            )
        )
        val t25 = tlsWithDays(25)
        assertTrue(t25.evidence.contains("TLS_AES_256_GCM_SHA384"))
        assertTrue(t25.evidence.contains("SANs="))
        assertTrue(t25.evidence.contains("NOTICE<=30d"))
        assertEquals(CheckStatus.BASELINE, t25.status)

        val t12 = tlsWithDays(12)
        assertTrue(t12.evidence.contains("WARNING<=14d"))
        assertEquals(CheckStatus.SUSPICIOUS, t12.status)
        assertEquals(FindingSeverity.MEDIUM, t12.severity)

        val t5 = tlsWithDays(5)
        assertTrue(t5.evidence.contains("WARNING<=7d"))
        assertEquals(CheckStatus.SUSPICIOUS, t5.status)
        assertEquals(FindingSeverity.HIGH, t5.severity)

        // Expanded exposed_files: status-only (0 body bytes)
        val expT = FakeTransport({ RawHttpResponse(404, emptyMap(), "nope") })
        WebAuditChecks.check_exposed_files("example.com", WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, expT, clock), clock))
        assertTrue(expT.httpCalls.size >= 10)
        assertTrue(expT.httpCalls.all { it.maxBodyBytes == 0 })
    }

    @Test
    fun addendum_allElevenNewReadOnlyChecks() {
        val clock = FakeClock()
        val profile = baseProfile()
        val gate = ScopeGate(profile, dnsResolver = publicDns)
        val fakeSecret = "AIzaSyFAKEKEYVALUE000000000000000000"

        val transport = FakeTransport(responder = { call ->
            when {
                call.method == "OPTIONS" -> RawHttpResponse(200, mapOf("allow" to listOf("GET, HEAD, OPTIONS, TRACE")))
                call.url.endsWith("/robots.txt") -> RawHttpResponse(200, emptyMap(), "User-agent: *\nDisallow: /admin\nDisallow: /private\n")
                call.url.endsWith("/sitemap.xml") -> RawHttpResponse(200, mapOf("content-type" to listOf("application/xml")), "<urlset><url><loc>https://example.com/</loc></url></urlset>")
                call.url.endsWith("/.well-known/openid-configuration") -> RawHttpResponse(200, emptyMap(), """{"issuer":"https://example.com","authorization_endpoint":"https://example.com/auth"}""")
                call.url.endsWith("/.well-known/security.txt") -> RawHttpResponse(200, emptyMap(), "Contact: security@example.com")
                call.url.endsWith("/.well-known/apple-app-site-association") -> RawHttpResponse(404, emptyMap())
                call.url.endsWith("/.well-known/assetlinks.json") -> RawHttpResponse(404, emptyMap())
                call.url.endsWith("/app.js") -> RawHttpResponse(
                    200,
                    mapOf("sourcemap" to listOf("/app.js.map")),
                    "const k = '$fakeSecret'; //# sourceMappingURL=app.js.map"
                )
                call.url.endsWith("/app.js.map") -> RawHttpResponse(200, emptyMap(), "{}")
                call.url == "https://example.com/" -> RawHttpResponse(
                    200,
                    mapOf(
                        "cache-control" to listOf("public, max-age=3600"),
                        "set-cookie" to listOf("sid=VAL; Secure; HttpOnly"),
                        "content-security-policy" to listOf("script-src 'self' 'unsafe-inline' *")
                    ),
                    """<html><head><link rel="stylesheet" href="http://cdn.example.com/a.css"></head><body><script src="/app.js"></script><img src="http://img.example.com/pic.png"></body></html>"""
                )
                else -> RawHttpResponse(404, emptyMap())
            }
        })

        val ctx = WebCheckContext(gate, ScopeAuditedHttpClient(gate, profile, transport, clock), clock)

        val robots = WebAuditExtendedChecks.check_robots_txt("example.com", ctx)
        assertEquals(CheckStatus.BASELINE, robots.status)
        assertTrue(robots.evidence.contains("/admin"))

        val sitemap = WebAuditExtendedChecks.check_sitemap_xml("example.com", ctx)
        assertEquals(CheckStatus.BASELINE, sitemap.status)
        assertTrue(sitemap.evidence.contains("loc_tags_in_preview=1"))

        val opts = WebAuditExtendedChecks.check_http_options("example.com", ctx)
        assertEquals(CheckStatus.SUSPICIOUS, opts.status)
        assertTrue(opts.evidence.contains("TRACE"))

        val chain = WebAuditExtendedChecks.check_redirect_chain("example.com", ctx)
        assertEquals(CheckStatus.BASELINE, chain.status)

        val mixed = WebAuditExtendedChecks.check_mixed_content("example.com", ctx)
        assertEquals(CheckStatus.SUSPICIOUS, mixed.status)
        assertTrue(mixed.evidence.contains("http://img.example.com"))

        val cache = WebAuditExtendedChecks.check_cache_headers("example.com", ctx)
        assertEquals(CheckStatus.SUSPICIOUS, cache.status)

        val csp = WebAuditExtendedChecks.check_csp_analysis("example.com", ctx)
        assertEquals(CheckStatus.SUSPICIOUS, csp.status)
        assertTrue(csp.evidence.contains("unsafe-inline"))

        val click = WebAuditExtendedChecks.check_clickjacking("example.com", ctx)
        assertEquals(CheckStatus.SUSPICIOUS, click.status)

        val maps = WebAuditExtendedChecks.check_source_maps("example.com", ctx)
        assertEquals(CheckStatus.SUSPICIOUS, maps.status)
        assertTrue(maps.evidence.contains("app.js.map"))

        val jsSecrets = WebAuditExtendedChecks.check_js_secret_scan("example.com", ctx)
        assertEquals(CheckStatus.SUSPICIOUS, jsSecrets.status)
        assertEquals(FindingSeverity.HIGH, jsSecrets.severity)
        assertTrue(jsSecrets.evidence.contains("google_api_key"))
        assertFalse("Raw secret MUST NEVER appear in evidence", jsSecrets.evidence.contains(fakeSecret))

        val wk = WebAuditExtendedChecks.check_well_known_endpoints("example.com", ctx)
        assertEquals(CheckStatus.BASELINE, wk.status)
        assertTrue(wk.evidence.contains("openid-configuration: 200"))
    }

    // ---- Addendum: Shopify read-only storefront checks + report diff + H1 draft ----

    @Test
    fun addendum_shopifyStorefrontChecks_offVsOn() {
        val clock = FakeClock()
        val offProfile = baseProfile(target = "https://my-store.myshopify.com", shopifyMode = false)
        val offGate = ScopeGate(offProfile, dnsResolver = publicDns)
        val offT = FakeTransport()
        val offRes = ShopifyAuditEngine.runReadOnlyStorefrontChecks("my-store.myshopify.com", offProfile, ScopeAuditedHttpClient(offGate, offProfile, offT, clock), clock)
        assertTrue(offRes.outcomes.isEmpty())
        assertEquals(0, offT.httpCalls.size)

        val onProfile = baseProfile(target = "https://my-store.myshopify.com", shopifyMode = true)
        val onGate = ScopeGate(onProfile, dnsResolver = publicDns)
        val onT = FakeTransport(responder = { call ->
            when {
                call.url.contains("/products.json") -> RawHttpResponse(200, emptyMap(), """{"products":[{"id":1,"title":"Hat"}]}""")
                call.url.contains("/collections.json") -> RawHttpResponse(200, emptyMap(), """{"collections":[]}""")
                call.url.contains("/cart.js") -> RawHttpResponse(200, emptyMap(), """{"item_count":0}""")
                call.url.contains("/meta.json") -> RawHttpResponse(200, emptyMap(), """{"name":"Test Shop"}""")
                else -> RawHttpResponse(200, emptyMap(), """<script>Shopify.theme = {"name":"Dawn","id":12345};</script><a href="https://checkout.shopify.com/123">Checkout</a>""")
            }
        })
        val onRes = ShopifyAuditEngine.runReadOnlyStorefrontChecks("my-store.myshopify.com", onProfile, ScopeAuditedHttpClient(onGate, onProfile, onT, clock), clock)
        assertEquals(6, onRes.outcomes.size)
        assertTrue(onRes.outcomes.any { it.name == "Storefront products.json" && it.actualStatus == 200 })
        assertTrue(onRes.outcomes.any { it.name == "Storefront theme disclosure" && it.note.contains("Dawn") })
        assertTrue(onRes.outcomes.any { it.name == "Storefront checkout domain" && it.note.contains("checkout.shopify.com") })
    }

    @Test
    fun addendum_severityScoring_reportDiff_andHackerOneDraft() {
        val fOld = AuditFinding("example.com", "https_redirect", CheckStatus.SAFE, "ok", 1L, severity = FindingSeverity.INFO, confidence = ConfidenceLevel.HIGH)
        val fResolved = AuditFinding("example.com", "http_options", CheckStatus.SUSPICIOUS, "TRACE allowed", 1L, severity = FindingSeverity.MEDIUM, confidence = ConfidenceLevel.HIGH)
        val fNew = AuditFinding(
            "example.com", "cors_policy", CheckStatus.SUSPICIOUS, "ACAO reflected + ACAC true", 2L,
            severity = FindingSeverity.HIGH, confidence = ConfidenceLevel.HIGH, falsePositiveNote = "Verify authenticated endpoint"
        )

        val prev = AuditReport(
            reportId = "r1", programName = "Prog", targetDomain = "example.com", targetType = TargetType.GENERIC_WEB,
            decision = "eligible", automationStatus = AutomationStatus.AUTOMATION_ALLOWED, rewardStatus = RewardStatus.REWARD_YES,
            createdAtMs = 1L, totalRequestsSent = 5, findings = listOf(fOld, fResolved)
        )
        val curr = prev.copy(reportId = "r2", createdAtMs = 2L, findings = listOf(fOld, fNew), severityScore = AuditReportCodec.computeSeverityScore(listOf(fOld, fNew)))
        assertEquals(6, curr.severityScore)

        val diff = AuditReportCodec.diffReports(prev, curr)
        assertEquals(1, diff.newFindings.size)
        assertEquals("cors_policy", diff.newFindings[0].checkName)
        assertEquals(1, diff.resolvedFindings.size)
        assertEquals("http_options", diff.resolvedFindings[0].checkName)
        assertEquals(1, diff.unchangedFindings.size)

        val h1 = AuditReportCodec.toHackerOneDraft(curr, diff)
        assertTrue(h1.contains("# Draft Security Observation Report"))
        assertTrue(h1.contains("HIGH"))
        assertTrue(h1.contains("Verify authenticated endpoint"))
        assertTrue(h1.contains("Diff vs Previous Run"))
        assertTrue(h1.contains(AuditConstants.CHROME_LIMITATION_NOTICE))

        // JSON round-trip preserves severity, confidence, falsePositiveNote, and severityScore
        val roundTrip = AuditReportCodec.fromJson(AuditReportCodec.toJson(curr).toString())!!
        assertEquals(6, roundTrip.severityScore)
        val rtCors = roundTrip.findings.first { it.checkName == "cors_policy" }
        assertEquals(FindingSeverity.HIGH, rtCors.severity)
        assertEquals(ConfidenceLevel.HIGH, rtCors.confidence)
        assertEquals("Verify authenticated endpoint", rtCors.falsePositiveNote)
    }
}
