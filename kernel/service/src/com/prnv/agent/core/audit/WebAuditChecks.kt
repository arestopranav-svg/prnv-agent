package com.prnv.agent.core.audit

import java.util.Locale

fun interface WebCheckFn {
    fun run(target: String, ctx: WebCheckContext): CheckResult
}

/**
 * Per-run execution context for all web audit checks.
 * Caches ONLY header names/values (excluding Set-Cookie) and parsed [CookieFlagMeta]
 * so `cookie_flags` and `server_disclosure` reuse the single HTTPS GET response chain
 * without storing raw cookie values or body contents.
 */
class WebCheckContext(
    val scopeGate: ScopeGate,
    val httpClient: ScopeAuditedHttpClient,
    val clock: AuditClock = SystemAuditClock
) {
    data class CachedHttpsResponse(
        val statusCode: Int?,
        val headers: Map<String, String>,
        val cookies: List<CookieFlagMeta>,
        val error: String?
    )

    data class CachedHtmlResponse(
        val statusCode: Int?,
        val body: String,
        val error: String?
    )

    data class CachedJsResponse(
        val body: String,
        val sourceMapHeader: String
    )

    private val httpsCache = java.util.concurrent.ConcurrentHashMap<String, CachedHttpsResponse>()
    private val htmlCache = java.util.concurrent.ConcurrentHashMap<String, CachedHtmlResponse>()
    private val jsCache = java.util.concurrent.ConcurrentHashMap<String, CachedJsResponse>()
    private val jsNullMisses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun fetchHttpsOnce(normalizedHost: String): CachedHttpsResponse {
        httpsCache[normalizedHost]?.let { return it }
        val outcome = httpClient.execute(
            HttpRequestSpec(
                method = "GET",
                url = "https://$normalizedHost/",
                followRedirects = true,
                maxRedirects = AuditConstants.MAX_REDIRECTS,
                requireHttps = true,
                maxBodyBytes = AuditConstants.MAX_RESPONSE_PREVIEW_BYTES
            )
        )
        val entry = when (outcome) {
            is AuditedHttpOutcome.Ok -> {
                val flatHeaders = outcome.headers.entries
                    .filterNot { it.key.equals("set-cookie", ignoreCase = true) }
                    .associate { it.key.lowercase(Locale.US) to it.value.firstOrNull().orEmpty() }
                CachedHttpsResponse(
                    statusCode = outcome.statusCode,
                    headers = flatHeaders,
                    cookies = outcome.cookies,
                    error = null
                )
            }
            is AuditedHttpOutcome.Blocked -> CachedHttpsResponse(null, emptyMap(), emptyList(), outcome.reason)
            is AuditedHttpOutcome.BudgetExceeded -> CachedHttpsResponse(null, emptyMap(), emptyList(), outcome.reason)
            is AuditedHttpOutcome.Failure -> CachedHttpsResponse(null, emptyMap(), emptyList(), outcome.reason)
        }
        if (entry.error == null) httpsCache[normalizedHost] = entry
        return entry
    }

    /** Fetches homepage HTML once per host (strictly bounded at [AuditConstants.MAX_HTML_BYTES]). */
    fun fetchHomepageHtmlOnce(normalizedHost: String): CachedHtmlResponse {
        htmlCache[normalizedHost]?.let { return it }
        val outcome = httpClient.execute(
            HttpRequestSpec(
                method = "GET",
                url = "https://$normalizedHost/",
                followRedirects = true,
                maxRedirects = AuditConstants.MAX_REDIRECTS,
                requireHttps = true,
                maxBodyBytes = AuditConstants.MAX_HTML_BYTES
            )
        )
        val entry = when (outcome) {
            is AuditedHttpOutcome.Ok -> CachedHtmlResponse(outcome.statusCode, outcome.body, null)
            is AuditedHttpOutcome.Blocked -> CachedHtmlResponse(null, "", outcome.reason)
            is AuditedHttpOutcome.BudgetExceeded -> CachedHtmlResponse(null, "", outcome.reason)
            is AuditedHttpOutcome.Failure -> CachedHtmlResponse(null, "", outcome.reason)
        }
        if (entry.error == null) htmlCache[normalizedHost] = entry
        return entry
    }

    /** Fetches a same-origin JS file once (strictly bounded at [AuditConstants.MAX_JS_FILE_BYTES]). */
    fun fetchJsOnce(jsUrl: String): CachedJsResponse? {
        jsCache[jsUrl]?.let { return it }
        if (jsUrl in jsNullMisses) return null
        val outcome = httpClient.execute(
            HttpRequestSpec(
                method = "GET",
                url = jsUrl,
                followRedirects = false,
                requireHttps = true,
                maxBodyBytes = AuditConstants.MAX_JS_FILE_BYTES
            )
        )
        val entry = if (outcome is AuditedHttpOutcome.Ok && outcome.statusCode == 200) {
            val mapHdr = outcome.header("SourceMap") ?: outcome.header("X-SourceMap") ?: ""
            CachedJsResponse(outcome.body, mapHdr.trim())
        } else null
        if (entry != null) {
            jsCache[jsUrl] = entry
        } else if (outcome is AuditedHttpOutcome.Ok) {
            // Only cache non-200 HTTP responses, never transient network failures.
            jsNullMisses.add(jsUrl)
        }
        return entry
    }

    fun clearCache() {
        httpsCache.clear()
        htmlCache.clear()
        jsCache.clear()
        jsNullMisses.clear()
    }
}

/**
 * Plugin registry mirroring checks/registry.py with the original 8 checks
 * plus the 11 Update 6.1 Addendum read-only checks (19 total).
 */
object CheckRegistry {
    private val plugins = LinkedHashMap<String, WebCheckFn>()

    init {
        register("https_redirect", WebCheckFn { target, ctx -> WebAuditChecks.check_https_redirect(target, ctx) })
        register("security_headers", WebCheckFn { target, ctx -> WebAuditChecks.check_security_headers(target, ctx) })
        register("cookie_flags", WebCheckFn { target, ctx -> WebAuditChecks.check_cookie_flags(target, ctx) })
        register("tls_certificate", WebCheckFn { target, ctx -> WebAuditChecks.check_tls_certificate(target, ctx) })
        register("cors_policy", WebCheckFn { target, ctx -> WebAuditChecks.check_cors_policy(target, ctx) })
        register("server_disclosure", WebCheckFn { target, ctx -> WebAuditChecks.check_server_disclosure(target, ctx) })
        register("exposed_files", WebCheckFn { target, ctx -> WebAuditChecks.check_exposed_files(target, ctx) })
        register("security_txt", WebCheckFn { target, ctx -> WebAuditChecks.check_security_txt(target, ctx) })
        register("robots_txt", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_robots_txt(target, ctx) })
        register("sitemap_xml", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_sitemap_xml(target, ctx) })
        register("http_options", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_http_options(target, ctx) })
        register("redirect_chain", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_redirect_chain(target, ctx) })
        register("mixed_content", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_mixed_content(target, ctx) })
        register("cache_headers", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_cache_headers(target, ctx) })
        register("csp_analysis", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_csp_analysis(target, ctx) })
        register("clickjacking", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_clickjacking(target, ctx) })
        register("source_maps", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_source_maps(target, ctx) })
        register("js_secret_scan", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_js_secret_scan(target, ctx) })
        register("well_known_endpoints", WebCheckFn { target, ctx -> WebAuditExtendedChecks.check_well_known_endpoints(target, ctx) })
    }

    fun register(name: String, fn: WebCheckFn) {
        plugins[name] = fn
    }

    fun get(name: String): WebCheckFn? = plugins[name]

    fun names(): List<String> = plugins.keys.toList()

    fun run(name: String, target: String, ctx: WebCheckContext): CheckResult {
        val fn = plugins[name]
            ?: return CheckResult(name, CheckStatus.INCONCLUSIVE, "Unknown check '$name'.", ctx.clock.nowMs())
        val before = ctx.httpClient.requestsSentCount()
        val result = fn.run(target, ctx)
        val after = ctx.httpClient.requestsSentCount()
        return result.copy(
            evidence = ScopeAuditRedactor.redact(result.evidence),
            falsePositiveNote = ScopeAuditRedactor.redact(result.falsePositiveNote, maxChars = 240),
            timestampMs = if (result.timestampMs > 0L) result.timestampMs else ctx.clock.nowMs(),
            requestsUsed = (after - before).coerceAtLeast(0)
        )
    }
}

/**
 * Pure Kotlin port of checks/http_basics.py, checks/http_advanced.py, and checks/exposure.py.
 * Preserves exact Python function names, outcomes (SAFE, BASELINE, INCONCLUSIVE, SUSPICIOUS),
 * and hardens redirect validation, rate limiting, and zero-byte exposure checks.
 */
object WebAuditChecks {
    private const val EVIL_ORIGIN = "https://evil.example"
    private const val MIN_EXPIRY_DAYS = 14L
    private const val SECURITY_TXT_PATH = "/.well-known/security.txt"

    val EXPOSED_PATHS = listOf(
        "/.env",
        "/.git/config",
        "/backup.zip",
        "/config.php.bak",
        "/.DS_Store",
        "/wp-config.php.bak",
        "/phpinfo.php",
        "/server-status",
        "/.htpasswd",
        "/swagger.json"
    )

    private val sessionCookieTerms = listOf("session", "sess", "auth", "token", "jwt", "sid", "login")
    private val versionRegex = Regex("""(?:/|\s|v)\d+(?:\.\d+)+|\b\d+\.\d+(?:\.\d+)?\b""", RegexOption.IGNORE_CASE)
    private val redirectStatuses = setOf(301, 302, 303, 307, 308)

    private fun extractAllowedHost(target: String, ctx: WebCheckContext, scheme: String): Pair<String?, String?> {
        val raw = target.trim()
        val candidate = if (raw.contains("://")) raw else "$scheme://$raw"
        return when (val d = ctx.scopeGate.checkUrl(candidate, requireHttps = scheme == "https")) {
            is ScopeGate.Decision.Allowed -> d.normalizedHost to null
            is ScopeGate.Decision.Blocked -> null to d.reason
        }
    }

    @Suppress("FunctionName")
    fun check_https_redirect(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHost(target, ctx, "http")
        if (host == null) {
            return CheckResult("https_redirect", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        // Uses dedicated headers-only raw socket GET on port 80 so Android global usesCleartextTraffic stays false.
        val outcome = ctx.httpClient.httpGetHeadersOnly("http://$host/")
        return when (outcome) {
            is AuditedHttpOutcome.Blocked ->
                CheckResult("https_redirect", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.BudgetExceeded ->
                CheckResult("https_redirect", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Failure ->
                CheckResult("https_redirect", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Ok -> {
                val status = outcome.statusCode
                val location = outcome.header("Location")?.trim().orEmpty()
                val safeLoc = if (location.isNotEmpty()) ScopeAuditRedactor.safeUrlForLog(location) else ""
                when {
                    status in redirectStatuses -> {
                        if (location.lowercase(Locale.US).startsWith("https://")) {
                            val (_, hopDecision) = ctx.scopeGate.checkRedirect("http://$host/", location, requireHttps = true)
                            if (hopDecision is ScopeGate.Decision.Blocked) {
                                CheckResult(
                                    "https_redirect",
                                    CheckStatus.INCONCLUSIVE,
                                    "HTTP $status redirects to HTTPS target blocked by scope gate ($safeLoc): ${hopDecision.reason}",
                                    ctx.clock.nowMs(),
                                    severity = FindingSeverity.INFO,
                                    confidence = ConfidenceLevel.HIGH,
                                    falsePositiveNote = "Redirect to a different/out-of-scope host is intentionally not followed."
                                )
                            } else {
                                val allowedDest = hopDecision as ScopeGate.Decision.Allowed
                                if (allowedDest.normalizedHost != host) {
                                    CheckResult(
                                        "https_redirect",
                                        CheckStatus.INCONCLUSIVE,
                                        "HTTP $status redirects to a different host ($safeLoc); not followed.",
                                        ctx.clock.nowMs(),
                                        severity = FindingSeverity.INFO,
                                        confidence = ConfidenceLevel.HIGH
                                    )
                                } else {
                                    CheckResult(
                                        "https_redirect",
                                        CheckStatus.SAFE,
                                        "HTTP $status redirects to HTTPS ($safeLoc).",
                                        ctx.clock.nowMs(),
                                        severity = FindingSeverity.INFO,
                                        confidence = ConfidenceLevel.HIGH
                                    )
                                }
                            }
                        } else {
                            CheckResult(
                                "https_redirect",
                                CheckStatus.SUSPICIOUS,
                                "HTTP $status redirects to non-HTTPS Location (${safeLoc.ifEmpty { "empty" }}).",
                                ctx.clock.nowMs(),
                                severity = FindingSeverity.MEDIUM,
                                confidence = ConfidenceLevel.HIGH
                            )
                        }
                    }
                    status in 200..299 -> CheckResult(
                        "https_redirect",
                        CheckStatus.SUSPICIOUS,
                        "HTTP $status served over plain HTTP without redirecting to HTTPS (headers only).",
                        ctx.clock.nowMs(),
                        severity = FindingSeverity.MEDIUM,
                        confidence = ConfidenceLevel.HIGH
                    )
                    else -> CheckResult(
                        "https_redirect",
                        CheckStatus.INCONCLUSIVE,
                        "HTTP $status returned over plain HTTP without redirect.",
                        ctx.clock.nowMs(),
                        severity = FindingSeverity.INFO,
                        confidence = ConfidenceLevel.LOW
                    )
                }
            }
        }
    }

    @Suppress("FunctionName")
    fun check_security_headers(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHost(target, ctx, "https")
        if (host == null) {
            return CheckResult("security_headers", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val resp = ctx.fetchHttpsOnce(host)
        if (resp.error != null || resp.statusCode == null) {
            return CheckResult("security_headers", CheckStatus.INCONCLUSIVE, resp.error ?: "HTTPS fetch failed.", ctx.clock.nowMs())
        }
        val h = resp.headers
        val cspVal = h["content-security-policy"].orEmpty()
        val hasHsts = h.containsKey("strict-transport-security")
        val hasXcto = h.containsKey("x-content-type-options")
        val hasXfoOrFa = h.containsKey("x-frame-options") || cspVal.lowercase(Locale.US).contains("frame-ancestors")
        val hasReferrer = h.containsKey("referrer-policy")
        val hasCsp = h.containsKey("content-security-policy")

        val checks = listOf(
            "Strict-Transport-Security" to hasHsts,
            "X-Content-Type-Options" to hasXcto,
            "X-Frame-Options/frame-ancestors" to hasXfoOrFa,
            "Referrer-Policy" to hasReferrer,
            "Content-Security-Policy" to hasCsp
        )
        val present = checks.filter { it.second }.map { it.first }
        val missing = checks.filterNot { it.second }.map { it.first }
        val keyMissingCount = listOf(hasHsts, hasXfoOrFa, hasCsp).count { !it }
        val evidence = "HTTP ${resp.statusCode} | Present: ${present.joinToString(", ").ifEmpty { "none" }} " +
            "| Missing: ${missing.joinToString(", ").ifEmpty { "none" }}"

        val status = when {
            missing.isEmpty() -> CheckStatus.BASELINE
            keyMissingCount >= 2 -> CheckStatus.SUSPICIOUS
            else -> CheckStatus.INCONCLUSIVE
        }
        return CheckResult("security_headers", status, evidence, ctx.clock.nowMs())
    }

    @Suppress("FunctionName")
    fun check_cookie_flags(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHost(target, ctx, "https")
        if (host == null) {
            return CheckResult("cookie_flags", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val resp = ctx.fetchHttpsOnce(host)
        if (resp.error != null) {
            return CheckResult("cookie_flags", CheckStatus.INCONCLUSIVE, resp.error, ctx.clock.nowMs())
        }
        if (resp.cookies.isEmpty()) {
            return CheckResult(
                "cookie_flags",
                CheckStatus.BASELINE,
                "No Set-Cookie headers returned on HTTPS response (baseline — no cookies set).",
                ctx.clock.nowMs(),
                severity = FindingSeverity.INFO,
                confidence = ConfidenceLevel.HIGH
            )
        }

        val parts = mutableListOf<String>()
        var suspicious = false
        for (c in resp.cookies) {
            val flags = mutableListOf<String>()
            val notes = mutableListOf<String>()
            if (c.secure) {
                flags.add("Secure")
            } else {
                suspicious = true
                notes.add("missing Secure")
            }
            if (c.httpOnly) {
                flags.add("HttpOnly")
            } else if (isSessionLikeCookie(c.cookieName)) {
                suspicious = true
                notes.add("missing HttpOnly on session/auth cookie")
            } else {
                notes.add("non-session cookie, HttpOnly not required")
            }
            if (c.sameSite) flags.add("SameSite")

            val flagStr = flags.joinToString(",").ifEmpty { "none" }
            val noteStr = if (notes.isNotEmpty()) " (${notes.joinToString("; ")})" else ""
            parts.add("${c.cookieName}[$flagStr]$noteStr")
        }
        val evidence = "Cookies (${resp.cookies.size}): ${parts.joinToString("; ")}"
        return CheckResult(
            "cookie_flags",
            if (suspicious) CheckStatus.SUSPICIOUS else CheckStatus.BASELINE,
            evidence,
            ctx.clock.nowMs()
        )
    }

    @Suppress("FunctionName")
    fun check_tls_certificate(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHost(target, ctx, "https")
        if (host == null) {
            return CheckResult("tls_certificate", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        return when (val outcome = ctx.httpClient.inspectTls(host, port = 443)) {
            is AuditedTlsOutcome.Blocked ->
                CheckResult("tls_certificate", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
            is AuditedTlsOutcome.BudgetExceeded ->
                CheckResult("tls_certificate", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
            is AuditedTlsOutcome.Failure ->
                CheckResult("tls_certificate", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
            is AuditedTlsOutcome.Ok -> {
                val info = outcome.info
                if (!info.verificationError.isNullOrBlank()) {
                    val lower = info.verificationError.lowercase(Locale.US)
                    val detail = when {
                        "expired" in lower || "not yet valid" in lower ->
                            "Certificate validity failure: ${info.verificationError.take(120)}"
                        "hostname mismatch" in lower || "doesn't match" in lower || "ip address mismatch" in lower ->
                            "Certificate hostname_match=false (${info.verificationError.take(120)})"
                        else ->
                            "Certificate verification failed: ${info.verificationError.take(120)}"
                    }
                    return CheckResult("tls_certificate", CheckStatus.SUSPICIOUS, detail, ctx.clock.nowMs())
                }
                val expiresAt = info.expiresAtMs
                    ?: return CheckResult(
                        "tls_certificate",
                        CheckStatus.INCONCLUSIVE,
                        "TLS=${info.protocol} | Certificate expiry field missing.",
                        ctx.clock.nowMs()
                    )
                val daysLeft = (expiresAt - ctx.clock.nowMs()) / 86_400_000L
                val hostnameMatch = certMatchesHost(info, host)
                val versionOk = info.protocol == "TLSv1.2" || info.protocol == "TLSv1.3"
                val sanPreview = if (info.subjectDnsNames.isNotEmpty()) {
                    info.subjectDnsNames.take(5).joinToString(",") + if (info.subjectDnsNames.size > 5) "+${info.subjectDnsNames.size - 5}" else ""
                } else info.commonName.orEmpty().ifEmpty { "none" }
                val expiryWarning = when {
                    daysLeft < 0L -> "EXPIRED"
                    daysLeft <= 7L -> "WARNING<=7d"
                    daysLeft <= 14L -> "WARNING<=14d"
                    daysLeft <= 30L -> "NOTICE<=30d"
                    else -> "ok"
                }
                val severity = when {
                    !hostnameMatch || !versionOk || daysLeft <= 7L -> FindingSeverity.HIGH
                    daysLeft <= 14L -> FindingSeverity.MEDIUM
                    daysLeft <= 30L -> FindingSeverity.LOW
                    else -> FindingSeverity.INFO
                }
                val status = when {
                    !versionOk || !hostnameMatch || daysLeft < MIN_EXPIRY_DAYS -> CheckStatus.SUSPICIOUS
                    daysLeft <= 30L -> CheckStatus.BASELINE
                    else -> CheckStatus.SAFE
                }
                val evidence = "TLS=${info.protocol} | cipher=${info.cipherSuite} | SANs=[$sanPreview] | expires_in=${daysLeft}d ($expiryWarning) | hostname_match=$hostnameMatch"
                CheckResult(
                    "tls_certificate",
                    status,
                    evidence,
                    ctx.clock.nowMs(),
                    severity = severity,
                    confidence = ConfidenceLevel.HIGH
                )
            }
        }
    }

    @Suppress("FunctionName")
    fun check_cors_policy(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHost(target, ctx, "https")
        if (host == null) {
            return CheckResult("cors_policy", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        var currentUrl = "https://$host/"
        var lastStatus = 0
        var lastAcao = ""
        var lastAcac = ""

        for (hop in 0..AuditConstants.MAX_REDIRECTS) {
            val outcome = ctx.httpClient.execute(
                HttpRequestSpec(
                    method = "GET",
                    url = currentUrl,
                    headers = mapOf("Origin" to EVIL_ORIGIN),
                    followRedirects = false,
                    requireHttps = true,
                    maxBodyBytes = AuditConstants.MAX_RESPONSE_PREVIEW_BYTES
                )
            )
            when (outcome) {
                is AuditedHttpOutcome.Blocked ->
                    return CheckResult("cors_policy", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
                is AuditedHttpOutcome.BudgetExceeded ->
                    return CheckResult("cors_policy", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
                is AuditedHttpOutcome.Failure ->
                    return CheckResult("cors_policy", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
                is AuditedHttpOutcome.Ok -> {
                    lastStatus = outcome.statusCode
                    lastAcao = outcome.header("Access-Control-Allow-Origin")?.trim().orEmpty()
                    lastAcac = outcome.header("Access-Control-Allow-Credentials")?.trim().orEmpty()
                    val acaoNorm = lastAcao.lowercase(Locale.US)
                    val acacTrue = lastAcac.equals("true", ignoreCase = true)
                    if (acaoNorm == EVIL_ORIGIN && acacTrue) {
                        return CheckResult(
                            "cors_policy",
                            CheckStatus.SUSPICIOUS,
                            "HTTP $lastStatus | ACAO=$lastAcao | ACAC=$lastAcac | Origin reflection with credentials enabled.",
                            ctx.clock.nowMs(),
                            severity = FindingSeverity.HIGH,
                            confidence = ConfidenceLevel.HIGH,
                            falsePositiveNote = "Verify in a browser whether authenticated endpoints return sensitive data under this policy."
                        )
                    }
                    if (acaoNorm == "*" && acacTrue) {
                        return CheckResult(
                            "cors_policy",
                            CheckStatus.BASELINE,
                            "HTTP $lastStatus | ACAO=* | ACAC=$lastAcac | Wildcard with credentials (browsers reject this combination).",
                            ctx.clock.nowMs(),
                            severity = FindingSeverity.LOW,
                            confidence = ConfidenceLevel.HIGH,
                            falsePositiveNote = "Standard browsers refuse Access-Control-Allow-Origin: * with credentials."
                        )
                    }
                    if (lastStatus !in redirectStatuses) break
                    val location = outcome.header("Location")?.trim().orEmpty()
                    if (location.isEmpty()) break
                    if (hop >= AuditConstants.MAX_REDIRECTS) {
                        return CheckResult(
                            "cors_policy",
                            CheckStatus.INCONCLUSIVE,
                            "Exceeded maximum of ${AuditConstants.MAX_REDIRECTS} same-host redirects.",
                            ctx.clock.nowMs()
                        )
                    }
                    val (nextUrl, hopDecision) = ctx.scopeGate.checkRedirect(currentUrl, location, requireHttps = true)
                    if (nextUrl == null || hopDecision !is ScopeGate.Decision.Allowed || hopDecision.normalizedHost != host || hopDecision.port != 443) {
                        return CheckResult(
                            "cors_policy",
                            CheckStatus.INCONCLUSIVE,
                            "HTTP $lastStatus redirected off-host/non-HTTPS/blocked; stopped.",
                            ctx.clock.nowMs()
                        )
                    }
                    currentUrl = nextUrl
                }
            }
        }
        val acaoLower = lastAcao.lowercase(Locale.US)
        val note = when {
            acaoLower == EVIL_ORIGIN -> " (reflected WITHOUT credentials)"
            acaoLower == "*" -> " (public wildcard without credentials)"
            else -> ""
        }
        val evidence = "HTTP $lastStatus | ACAO=${lastAcao.ifEmpty { "none" }} | ACAC=${lastAcac.ifEmpty { "none" }}$note"
        return CheckResult(
            "cors_policy",
            CheckStatus.BASELINE,
            evidence,
            ctx.clock.nowMs(),
            severity = if (acaoLower == EVIL_ORIGIN) FindingSeverity.LOW else FindingSeverity.INFO,
            confidence = ConfidenceLevel.HIGH,
            falsePositiveNote = if (acaoLower == "*") "Wildcard CORS without credentials is common for public resources." else ""
        )
    }

    @Suppress("FunctionName")
    fun check_server_disclosure(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHost(target, ctx, "https")
        if (host == null) {
            return CheckResult("server_disclosure", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val resp = ctx.fetchHttpsOnce(host)
        if (resp.error != null) {
            return CheckResult("server_disclosure", CheckStatus.INCONCLUSIVE, resp.error, ctx.clock.nowMs())
        }
        val server = resp.headers["server"].orEmpty().trim().take(80)
        val poweredBy = resp.headers["x-powered-by"].orEmpty().trim().take(80)
        val hasVersion = (server.isNotEmpty() && versionRegex.containsMatchIn(server)) ||
            (poweredBy.isNotEmpty() && versionRegex.containsMatchIn(poweredBy))
        val evidence = "Server=${server.ifEmpty { "absent" }} | X-Powered-By=${poweredBy.ifEmpty { "absent" }}"
        return CheckResult(
            "server_disclosure",
            if (hasVersion) CheckStatus.SUSPICIOUS else CheckStatus.BASELINE,
            evidence,
            ctx.clock.nowMs()
        )
    }

    @Suppress("FunctionName")
    fun check_exposed_files(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHost(target, ctx, "https")
        if (host == null) {
            return CheckResult("exposed_files", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val parts = mutableListOf<String>()
        var suspicious = false
        var successCount = 0
        var lastErr = ""

        for (path in EXPOSED_PATHS) {
            // Read ZERO body bytes — status code and Content-Type only.
            val outcome = ctx.httpClient.execute(
                HttpRequestSpec(
                    method = "GET",
                    url = "https://$host$path",
                    followRedirects = false,
                    requireHttps = true,
                    maxBodyBytes = 0
                )
            )
            when (outcome) {
                is AuditedHttpOutcome.Blocked -> {
                    lastErr = outcome.reason
                    parts.add("$path: blocked (${outcome.reason})")
                }
                is AuditedHttpOutcome.BudgetExceeded -> {
                    lastErr = outcome.reason
                    parts.add("$path: budget (${outcome.reason})")
                    break
                }
                is AuditedHttpOutcome.Failure -> {
                    lastErr = outcome.reason
                    parts.add("$path: error (${outcome.reason})")
                }
                is AuditedHttpOutcome.Ok -> {
                    successCount++
                    val rawCt = outcome.header("Content-Type").orEmpty().trim()
                    val baseCt = rawCt.substringBefore(';').trim().lowercase(Locale.US)
                    when (outcome.statusCode) {
                        in redirectStatuses -> parts.add("$path: ${outcome.statusCode} (redirected)")
                        200 -> {
                            val ctLabel = baseCt.ifEmpty { "unknown" }
                            parts.add("$path: 200 ($ctLabel)")
                            if (baseCt != "text/html") suspicious = true
                        }
                        else -> parts.add("$path: ${outcome.statusCode}")
                    }
                }
            }
        }
        if (successCount == 0) {
            return CheckResult(
                "exposed_files",
                CheckStatus.INCONCLUSIVE,
                "All requests failed (${lastErr.ifEmpty { "connection error" }}).",
                ctx.clock.nowMs()
            )
        }
        val status = if (suspicious) CheckStatus.SUSPICIOUS else CheckStatus.BASELINE
        return CheckResult("exposed_files", status, parts.joinToString(", "), ctx.clock.nowMs())
    }

    @Suppress("FunctionName")
    fun check_security_txt(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHost(target, ctx, "https")
        if (host == null) {
            return CheckResult("security_txt", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val outcome = ctx.httpClient.execute(
            HttpRequestSpec(
                method = "GET",
                url = "https://$host$SECURITY_TXT_PATH",
                followRedirects = false,
                requireHttps = true,
                maxBodyBytes = 0
            )
        )
        return when (outcome) {
            is AuditedHttpOutcome.Blocked ->
                CheckResult("security_txt", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.BudgetExceeded ->
                CheckResult("security_txt", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Failure ->
                CheckResult("security_txt", CheckStatus.INCONCLUSIVE, outcome.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Ok -> when (outcome.statusCode) {
                200 -> CheckResult("security_txt", CheckStatus.BASELINE, "$SECURITY_TXT_PATH: present (HTTP 200)", ctx.clock.nowMs())
                in redirectStatuses -> CheckResult(
                    "security_txt",
                    CheckStatus.BASELINE,
                    "$SECURITY_TXT_PATH: redirected (HTTP ${outcome.statusCode}, not followed)",
                    ctx.clock.nowMs()
                )
                else -> CheckResult(
                    "security_txt",
                    CheckStatus.BASELINE,
                    "$SECURITY_TXT_PATH: absent (HTTP ${outcome.statusCode})",
                    ctx.clock.nowMs()
                )
            }
        }
    }

    private fun isSessionLikeCookie(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.US)
        return sessionCookieTerms.any { it in lower }
    }

    internal fun certMatchesHost(info: RawTlsInfo, host: String): Boolean {
        if (info.subjectDnsNames.isNotEmpty()) {
            return info.subjectDnsNames.any { matchCertPattern(it, host) }
        }
        return info.commonName?.let { matchCertPattern(it, host) } == true
    }

    private fun matchCertPattern(pattern: String, host: String): Boolean {
        val pat = pattern.trim().lowercase(Locale.US).trimEnd('.')
        val hst = host.trim().lowercase(Locale.US).trimEnd('.')
        if (pat.isEmpty() || hst.isEmpty()) return false
        if (pat == hst) return true
        if (pat.startsWith("*.")) {
            val suffix = pat.substring(1) // ".example.com"
            return hst.endsWith(suffix) && hst.count { it == '.' } == pat.count { it == '.' }
        }
        return false
    }
}
