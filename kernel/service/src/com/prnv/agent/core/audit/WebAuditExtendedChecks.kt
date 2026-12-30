package com.prnv.agent.core.audit

import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Extended read-only, authorized defensive web checks for Update 6.1 Addendum.
 *
 * Guarantees:
 * - Zero brute force, zero login attempts, zero exploit payloads, zero write requests,
 *   zero subdomain enumeration.
 * - Every request flows through [ScopeAuditedHttpClient] (ScopeGate + DNS guard + rate limit + budget).
 * - Strict file count and byte limits for homepage HTML and same-origin JS inspection.
 * - Secret pattern hits are ALWAYS redacted; raw secret values never enter findings or logs.
 */
object WebAuditExtendedChecks {
    private val redirectStatuses = setOf(301, 302, 303, 307, 308)
    private val riskyMethods = setOf("PUT", "DELETE", "TRACE", "CONNECT", "PATCH")
    private val scriptSrcRegex = Regex("""<script\b[^>]*\bsrc\s*=\s*["']([^"'#]+)["']""", RegexOption.IGNORE_CASE)
    private val mixedAttrRegex = Regex("""\b(src|href|action)\s*=\s*["'](http://[^"']+)["']""", RegexOption.IGNORE_CASE)
    private val sourceMapCommentRegex = Regex("""//#\s*sourceMappingURL=([^\s*]+)""")
    private val ignoredMixedHosts = setOf("www.w3.org", "w3.org", "schema.org", "xmlns.com", "purl.org", "ogp.me")

    private val wellKnownPaths = listOf(
        "/.well-known/security.txt",
        "/.well-known/openid-configuration",
        "/.well-known/apple-app-site-association",
        "/.well-known/assetlinks.json"
    )

    private fun extractAllowedHttpsHost(target: String, ctx: WebCheckContext): Pair<String?, String?> {
        val raw = target.trim()
        val candidate = if (raw.contains("://")) raw else "https://$raw"
        return when (val d = ctx.scopeGate.checkUrl(candidate, requireHttps = true)) {
            is ScopeGate.Decision.Allowed -> d.normalizedHost to null
            is ScopeGate.Decision.Blocked -> null to d.reason
        }
    }

    @Suppress("FunctionName")
    fun check_robots_txt(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("robots_txt", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        return when (val out = ctx.httpClient.execute(
            HttpRequestSpec(method = "GET", url = "https://$host/robots.txt", followRedirects = false, requireHttps = true, maxBodyBytes = 4_096)
        )) {
            is AuditedHttpOutcome.Blocked -> CheckResult("robots_txt", CheckStatus.INCONCLUSIVE, out.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.BudgetExceeded -> CheckResult("robots_txt", CheckStatus.INCONCLUSIVE, out.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Failure -> CheckResult("robots_txt", CheckStatus.INCONCLUSIVE, out.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Ok -> {
                if (out.statusCode != 200) {
                    CheckResult(
                        "robots_txt", CheckStatus.BASELINE,
                        "/robots.txt HTTP ${out.statusCode} (not present or redirected).",
                        ctx.clock.nowMs(),
                        severity = FindingSeverity.INFO,
                        confidence = ConfidenceLevel.HIGH,
                        falsePositiveNote = "Absence of robots.txt is normal for APIs or non-indexed apps."
                    )
                } else {
                    val disallows = out.body.lineSequence()
                        .map { it.trim() }
                        .filter { it.lowercase(Locale.US).startsWith("disallow:") }
                        .map { it.substringAfter(':').trim() }
                        .filter { it.isNotEmpty() && it != "/" }
                        .distinct()
                        .toList()
                    val preview = disallows.take(6).joinToString(", ").ifEmpty { "none" }
                    val hasSensitiveHint = disallows.any { p ->
                        val l = p.lowercase(Locale.US)
                        "/admin" in l || "/internal" in l || "/backup" in l || "/private" in l || "/debug" in l
                    }
                    CheckResult(
                        "robots_txt",
                        if (hasSensitiveHint) CheckStatus.BASELINE else CheckStatus.BASELINE,
                        "/robots.txt HTTP 200 | Disallow entries: ${disallows.size} ($preview)",
                        ctx.clock.nowMs(),
                        severity = if (hasSensitiveHint) FindingSeverity.LOW else FindingSeverity.INFO,
                        confidence = ConfidenceLevel.HIGH,
                        falsePositiveNote = "robots.txt entries are public guidance, not a vulnerability by themselves; verify access controls manually."
                    )
                }
            }
        }
    }

    @Suppress("FunctionName")
    fun check_sitemap_xml(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("sitemap_xml", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        return when (val out = ctx.httpClient.execute(
            HttpRequestSpec(method = "GET", url = "https://$host/sitemap.xml", followRedirects = false, requireHttps = true, maxBodyBytes = 4_096)
        )) {
            is AuditedHttpOutcome.Blocked -> CheckResult("sitemap_xml", CheckStatus.INCONCLUSIVE, out.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.BudgetExceeded -> CheckResult("sitemap_xml", CheckStatus.INCONCLUSIVE, out.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Failure -> CheckResult("sitemap_xml", CheckStatus.INCONCLUSIVE, out.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Ok -> {
                if (out.statusCode != 200) {
                    CheckResult("sitemap_xml", CheckStatus.BASELINE, "/sitemap.xml HTTP ${out.statusCode}.", ctx.clock.nowMs(), severity = FindingSeverity.INFO, confidence = ConfidenceLevel.HIGH)
                } else {
                    val locCount = Regex("""<loc\s*>""", RegexOption.IGNORE_CASE).findAll(out.body).count()
                    val isXml = out.header("Content-Type").orEmpty().lowercase(Locale.US).contains("xml") || out.body.contains("<urlset") || out.body.contains("<sitemapindex")
                    CheckResult(
                        "sitemap_xml",
                        CheckStatus.BASELINE,
                        "/sitemap.xml HTTP 200 | xml=$isXml | loc_tags_in_preview=$locCount",
                        ctx.clock.nowMs(),
                        severity = FindingSeverity.INFO,
                        confidence = ConfidenceLevel.HIGH,
                        falsePositiveNote = "Public sitemaps are expected for SEO."
                    )
                }
            }
        }
    }

    @Suppress("FunctionName")
    fun check_http_options(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("http_options", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        return when (val out = ctx.httpClient.execute(
            HttpRequestSpec(method = "OPTIONS", url = "https://$host/", followRedirects = false, requireHttps = true, maxBodyBytes = 0)
        )) {
            is AuditedHttpOutcome.Blocked -> CheckResult("http_options", CheckStatus.INCONCLUSIVE, out.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.BudgetExceeded -> CheckResult("http_options", CheckStatus.INCONCLUSIVE, out.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Failure -> CheckResult("http_options", CheckStatus.INCONCLUSIVE, out.reason, ctx.clock.nowMs())
            is AuditedHttpOutcome.Ok -> {
                val allowHeader = out.header("Allow").orEmpty().trim()
                val methods = allowHeader.split(',').map { it.trim().uppercase(Locale.US) }.filter { it.isNotEmpty() }
                val risky = methods.filter { it in riskyMethods }
                if (risky.isNotEmpty()) {
                    CheckResult(
                        "http_options",
                        CheckStatus.SUSPICIOUS,
                        "OPTIONS HTTP ${out.statusCode} | Allow=${methods.joinToString(",")} | risky=${risky.joinToString(",")}",
                        ctx.clock.nowMs(),
                        severity = if ("TRACE" in risky) FindingSeverity.MEDIUM else FindingSeverity.LOW,
                        confidence = ConfidenceLevel.MEDIUM,
                        falsePositiveNote = "Advertising a method in Allow does not confirm it succeeds without auth."
                    )
                } else {
                    CheckResult(
                        "http_options",
                        CheckStatus.BASELINE,
                        "OPTIONS HTTP ${out.statusCode} | Allow=${if (methods.isEmpty()) "not advertised" else methods.joinToString(",")}",
                        ctx.clock.nowMs(),
                        severity = FindingSeverity.INFO,
                        confidence = ConfidenceLevel.HIGH
                    )
                }
            }
        }
    }

    @Suppress("FunctionName")
    fun check_redirect_chain(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("redirect_chain", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val hops = mutableListOf<String>()
        var currentUrl = "https://$host/"
        var blockedReason: String? = null
        var finalNonRedirect = false

        for (i in 0..AuditConstants.MAX_REDIRECTS) {
            val out = ctx.httpClient.execute(
                HttpRequestSpec(method = "GET", url = currentUrl, followRedirects = false, requireHttps = true, maxBodyBytes = 0)
            )
            when (out) {
                is AuditedHttpOutcome.Blocked -> {
                    blockedReason = out.reason
                    break
                }
                is AuditedHttpOutcome.BudgetExceeded -> {
                    blockedReason = out.reason
                    break
                }
                is AuditedHttpOutcome.Failure -> {
                    blockedReason = out.reason
                    break
                }
                is AuditedHttpOutcome.Ok -> {
                    val safeCur = ScopeAuditRedactor.safeUrlForLog(currentUrl)
                    hops.add("${out.statusCode} $safeCur")
                    if (out.statusCode !in redirectStatuses) {
                        finalNonRedirect = true
                        break
                    }
                    val location = out.header("Location")?.trim().orEmpty()
                    if (location.isEmpty()) {
                        blockedReason = "Redirect missing Location header."
                        break
                    }
                    val (nextUrl, decision) = ctx.scopeGate.checkRedirect(currentUrl, location, requireHttps = true)
                    if (nextUrl == null || decision is ScopeGate.Decision.Blocked) {
                        val why = (decision as? ScopeGate.Decision.Blocked)?.reason ?: "blocked target"
                        hops.add("STOP(${ScopeAuditRedactor.safeUrlForLog(location)}: $why)")
                        blockedReason = why
                        break
                    }
                    currentUrl = nextUrl
                }
            }
        }
        if (hops.isEmpty()) {
            return CheckResult("redirect_chain", CheckStatus.INCONCLUSIVE, blockedReason ?: "No response.", ctx.clock.nowMs())
        }
        val downgradeOrStop = blockedReason != null || !finalNonRedirect
        return CheckResult(
            "redirect_chain",
            if (downgradeOrStop) CheckStatus.INCONCLUSIVE else CheckStatus.BASELINE,
            "Chain (${hops.size}): ${hops.joinToString(" -> ")}",
            ctx.clock.nowMs(),
            severity = if (downgradeOrStop) FindingSeverity.LOW else FindingSeverity.INFO,
            confidence = ConfidenceLevel.HIGH,
            falsePositiveNote = "External SSO or CDN redirects are intentionally stopped by scope lock."
        )
    }

    @Suppress("FunctionName")
    fun check_mixed_content(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("mixed_content", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val html = ctx.fetchHomepageHtmlOnce(host)
        if (html.error != null) {
            return CheckResult("mixed_content", CheckStatus.INCONCLUSIVE, html.error, ctx.clock.nowMs())
        }
        val activeHits = mutableListOf<String>()
        val passiveHits = mutableListOf<String>()
        for (m in mixedAttrRegex.findAll(html.body)) {
            val attr = m.groupValues[1].lowercase(Locale.US)
            val urlStr = m.groupValues[2]
            val parsedHost = runCatching { URI(urlStr).host?.lowercase(Locale.US).orEmpty() }.getOrDefault("")
            if (parsedHost.isEmpty() || parsedHost in ignoredMixedHosts) continue
            val safe = ScopeAuditRedactor.safeUrlForLog(urlStr)
            if (attr == "src" || attr == "action") {
                if (activeHits.size < 5 && safe !in activeHits) activeHits.add(safe)
            } else {
                // Only flag <link href="http://..."> stylesheet/resource references, not normal outbound <a href> links.
                val start = (m.range.first - 60).coerceAtLeast(0)
                val prefix = html.body.substring(start, m.range.first).lowercase(Locale.US)
                if ("<link" in prefix && passiveHits.size < 5 && safe !in passiveHits) passiveHits.add(safe)
            }
        }
        val total = activeHits.size + passiveHits.size
        return if (total > 0) {
            CheckResult(
                "mixed_content",
                CheckStatus.SUSPICIOUS,
                "Found $total plain HTTP resource reference(s) on HTTPS page | src/action: ${activeHits.joinToString(", ").ifEmpty { "none" }} | link: ${passiveHits.joinToString(", ").ifEmpty { "none" }}",
                ctx.clock.nowMs(),
                severity = if (activeHits.isNotEmpty()) FindingSeverity.MEDIUM else FindingSeverity.LOW,
                confidence = ConfidenceLevel.MEDIUM,
                falsePositiveNote = "Verify in a browser whether references load over HTTP or are upgraded via CSP upgrade-insecure-requests."
            )
        } else {
            CheckResult(
                "mixed_content",
                CheckStatus.SAFE,
                "No plain HTTP subresource references found in homepage HTML preview (${html.body.length} bytes inspected).",
                ctx.clock.nowMs(),
                severity = FindingSeverity.INFO,
                confidence = ConfidenceLevel.MEDIUM
            )
        }
    }

    @Suppress("FunctionName")
    fun check_cache_headers(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("cache_headers", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val resp = ctx.fetchHttpsOnce(host)
        if (resp.error != null || resp.statusCode == null) {
            return CheckResult("cache_headers", CheckStatus.INCONCLUSIVE, resp.error ?: "HTTPS fetch failed.", ctx.clock.nowMs())
        }
        val cc = resp.headers["cache-control"].orEmpty().trim()
        val pragma = resp.headers["pragma"].orEmpty().trim()
        val expires = resp.headers["expires"].orEmpty().trim()
        val vary = resp.headers["vary"].orEmpty().trim()
        val ccLower = cc.lowercase(Locale.US)
        val hasNoStore = "no-store" in ccLower
        val isPublic = "public" in ccLower
        val setsCookies = resp.cookies.isNotEmpty()
        val riskyCacheWithCookie = setsCookies && !hasNoStore && isPublic

        val evidence = "Cache-Control=${cc.ifEmpty { "absent" }} | Pragma=${pragma.ifEmpty { "absent" }} | Expires=${expires.ifEmpty { "absent" }} | Vary=${vary.ifEmpty { "absent" }} | sets_cookies=$setsCookies"
        return CheckResult(
            "cache_headers",
            if (riskyCacheWithCookie) CheckStatus.SUSPICIOUS else CheckStatus.BASELINE,
            evidence,
            ctx.clock.nowMs(),
            severity = if (riskyCacheWithCookie) FindingSeverity.LOW else FindingSeverity.INFO,
            confidence = ConfidenceLevel.MEDIUM,
            falsePositiveNote = "Public caching is normal on anonymous landing pages; verify whether authenticated pages omit no-store."
        )
    }

    @Suppress("FunctionName")
    fun check_csp_analysis(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("csp_analysis", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val resp = ctx.fetchHttpsOnce(host)
        if (resp.error != null || resp.statusCode == null) {
            return CheckResult("csp_analysis", CheckStatus.INCONCLUSIVE, resp.error ?: "HTTPS fetch failed.", ctx.clock.nowMs())
        }
        val csp = resp.headers["content-security-policy"].orEmpty().trim()
        if (csp.isEmpty()) {
            return CheckResult(
                "csp_analysis",
                CheckStatus.SUSPICIOUS,
                "Content-Security-Policy header is absent on HTTPS homepage.",
                ctx.clock.nowMs(),
                severity = FindingSeverity.LOW,
                confidence = ConfidenceLevel.HIGH,
                falsePositiveNote = "Missing CSP is a defense-in-depth hardening gap, not a standalone exploitable issue."
            )
        }
        val directives = parseCspDirectives(csp)
        val findings = mutableListOf<String>()
        val scriptSrc = directives["script-src"] ?: directives["default-src"]
        if (!directives.containsKey("default-src")) findings.add("missing default-src")
        if (!directives.containsKey("object-src")) findings.add("missing object-src")
        if (!directives.containsKey("base-uri")) findings.add("missing base-uri")
        if (!directives.containsKey("frame-ancestors")) findings.add("missing frame-ancestors")
        if (scriptSrc != null) {
            if ("'unsafe-inline'" in scriptSrc) findings.add("unsafe-inline in script/default-src")
            if ("'unsafe-eval'" in scriptSrc) findings.add("unsafe-eval in script/default-src")
            if (scriptSrc.any { it == "*" || it == "https:" || it == "http:" }) findings.add("broad wildcard scheme in script/default-src")
        }
        val severe = findings.any { "unsafe-inline" in it || "unsafe-eval" in it || "wildcard" in it }
        return CheckResult(
            "csp_analysis",
            if (severe) CheckStatus.SUSPICIOUS else CheckStatus.BASELINE,
            "CSP directives=${directives.keys.sorted().joinToString(",")} | notes=${findings.joinToString("; ").ifEmpty { "strong baseline" }}",
            ctx.clock.nowMs(),
            severity = when {
                severe -> FindingSeverity.LOW
                findings.isNotEmpty() -> FindingSeverity.INFO
                else -> FindingSeverity.INFO
            },
            confidence = ConfidenceLevel.HIGH,
            falsePositiveNote = "Check if nonces or hashes override unsafe-inline in modern browsers."
        )
    }

    @Suppress("FunctionName")
    fun check_clickjacking(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("clickjacking", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val resp = ctx.fetchHttpsOnce(host)
        if (resp.error != null || resp.statusCode == null) {
            return CheckResult("clickjacking", CheckStatus.INCONCLUSIVE, resp.error ?: "HTTPS fetch failed.", ctx.clock.nowMs())
        }
        val xfo = resp.headers["x-frame-options"].orEmpty().trim().uppercase(Locale.US)
        val csp = resp.headers["content-security-policy"].orEmpty()
        val directives = parseCspDirectives(csp)
        val frameAncestors = directives["frame-ancestors"].orEmpty()
        val xfoProtected = xfo == "DENY" || xfo == "SAMEORIGIN"
        val faProtected = frameAncestors.isNotEmpty() && frameAncestors.none { it == "*" }

        val evidence = "X-Frame-Options=${xfo.ifEmpty { "absent" }} | frame-ancestors=${if (frameAncestors.isEmpty()) "absent" else frameAncestors.joinToString(" ")}"
        return if (xfoProtected || faProtected) {
            CheckResult("clickjacking", CheckStatus.SAFE, evidence, ctx.clock.nowMs(), severity = FindingSeverity.INFO, confidence = ConfidenceLevel.HIGH)
        } else {
            CheckResult(
                "clickjacking",
                CheckStatus.SUSPICIOUS,
                "$evidence | No effective framing restriction header found.",
                ctx.clock.nowMs(),
                severity = FindingSeverity.LOW,
                confidence = ConfidenceLevel.MEDIUM,
                falsePositiveNote = "Verify whether sensitive state-changing pages (not just public homepages) allow framing."
            )
        }
    }

    @Suppress("FunctionName")
    fun check_source_maps(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("source_maps", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val html = ctx.fetchHomepageHtmlOnce(host)
        if (html.error != null) {
            return CheckResult("source_maps", CheckStatus.INCONCLUSIVE, html.error, ctx.clock.nowMs())
        }
        val jsUrls = extractSameOriginJsUrls(host, html.body, AuditConstants.MAX_JS_SCAN_FILES)
        val exposed = mutableListOf<String>()
        var checked = 0

        for (jsUrl in jsUrls) {
            val jsRes = ctx.fetchJsOnce(jsUrl) ?: continue
            checked++
            val mapHeader = jsRes.sourceMapHeader
            val mapComment = sourceMapCommentRegex.find(jsRes.body)?.groupValues?.get(1)?.trim()
            val candidate = mapHeader.ifEmpty { mapComment.orEmpty() }
            if (candidate.isEmpty() || candidate.startsWith("data:", ignoreCase = true)) continue
            val resolvedMapUrl = resolveSameOriginUrl(jsUrl, candidate, host) ?: continue
            val mapProbe = ctx.httpClient.execute(
                HttpRequestSpec(method = "GET", url = resolvedMapUrl, followRedirects = false, requireHttps = true, maxBodyBytes = 0)
            )
            if (mapProbe is AuditedHttpOutcome.Ok && mapProbe.statusCode == 200) {
                exposed.add(ScopeAuditRedactor.safeUrlForLog(resolvedMapUrl))
            }
        }
        return if (exposed.isNotEmpty()) {
            CheckResult(
                "source_maps",
                CheckStatus.SUSPICIOUS,
                "Exposed source map(s) HTTP 200 (status-only, 0 body bytes): ${exposed.joinToString(", ")}",
                ctx.clock.nowMs(),
                severity = FindingSeverity.LOW,
                confidence = ConfidenceLevel.HIGH,
                falsePositiveNote = "Public open-source libraries often intentionally ship source maps; review whether proprietary code is exposed."
            )
        } else {
            CheckResult(
                "source_maps",
                CheckStatus.BASELINE,
                "Checked $checked same-origin JS file(s) (limit ${AuditConstants.MAX_JS_SCAN_FILES}); no accessible source map found.",
                ctx.clock.nowMs(),
                severity = FindingSeverity.INFO,
                confidence = ConfidenceLevel.MEDIUM
            )
        }
    }

    @Suppress("FunctionName")
    fun check_js_secret_scan(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("js_secret_scan", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val html = ctx.fetchHomepageHtmlOnce(host)
        if (html.error != null) {
            return CheckResult("js_secret_scan", CheckStatus.INCONCLUSIVE, html.error, ctx.clock.nowMs())
        }
        val jsUrls = extractSameOriginJsUrls(host, html.body, AuditConstants.MAX_JS_SCAN_FILES)
        if (jsUrls.isEmpty()) {
            return CheckResult(
                "js_secret_scan",
                CheckStatus.BASELINE,
                "No same-origin external <script src> files found in homepage preview.",
                ctx.clock.nowMs(),
                severity = FindingSeverity.INFO,
                confidence = ConfidenceLevel.LOW
            )
        }
        val findings = mutableListOf<String>()
        var filesScanned = 0
        var totalBytes = 0

        for (jsUrl in jsUrls) {
            val jsRes = ctx.fetchJsOnce(jsUrl) ?: continue
            filesScanned++
            totalBytes += jsRes.body.length
            val hits = ScopeAuditRedactor.scanJsSecrets(jsRes.body, maxHits = 3)
            if (hits.isNotEmpty()) {
                val safeFile = ScopeAuditRedactor.safeUrlForLog(jsUrl)
                val desc = hits.joinToString(", ") { "${it.patternName}(${it.redactedPreview})" }
                findings.add("$safeFile: $desc")
            }
        }
        return if (findings.isNotEmpty()) {
            CheckResult(
                "js_secret_scan",
                CheckStatus.SUSPICIOUS,
                "Potential hardcoded token pattern(s) (redacted) across $filesScanned JS file(s): ${findings.joinToString("; ")}",
                ctx.clock.nowMs(),
                severity = FindingSeverity.HIGH,
                confidence = ConfidenceLevel.MEDIUM,
                falsePositiveNote = "Client-side keys (e.g., restricted browser map/analytics keys) can be intentional; verify key scope and restrictions manually."
            )
        } else {
            CheckResult(
                "js_secret_scan",
                CheckStatus.BASELINE,
                "Scanned $filesScanned same-origin JS file(s) ($totalBytes bytes, max ${AuditConstants.MAX_JS_SCAN_FILES} files / ${AuditConstants.MAX_JS_FILE_BYTES}B each); no secret patterns matched.",
                ctx.clock.nowMs(),
                severity = FindingSeverity.INFO,
                confidence = ConfidenceLevel.MEDIUM
            )
        }
    }

    @Suppress("FunctionName")
    fun check_well_known_endpoints(target: String, ctx: WebCheckContext): CheckResult {
        val (host, blockReason) = extractAllowedHttpsHost(target, ctx)
        if (host == null) {
            return CheckResult("well_known_endpoints", CheckStatus.INCONCLUSIVE, blockReason ?: "Blocked by scope gate.", ctx.clock.nowMs())
        }
        val parts = mutableListOf<String>()
        var okCount = 0
        var lastErr = ""
        for (path in wellKnownPaths) {
            when (val out = ctx.httpClient.execute(
                HttpRequestSpec(method = "GET", url = "https://$host$path", followRedirects = false, requireHttps = true, maxBodyBytes = 1_024)
            )) {
                is AuditedHttpOutcome.Blocked -> {
                    lastErr = out.reason
                    parts.add("$path: blocked")
                }
                is AuditedHttpOutcome.BudgetExceeded -> {
                    lastErr = out.reason
                    parts.add("$path: budget")
                    break
                }
                is AuditedHttpOutcome.Failure -> {
                    lastErr = out.reason
                    parts.add("$path: error")
                }
                is AuditedHttpOutcome.Ok -> {
                    okCount++
                    val extra = if (out.statusCode == 200 && path.endsWith("openid-configuration")) {
                        val keys = runCatching { JSONObject(out.body).length() }.getOrDefault(0)
                        if (keys > 0) " (json_keys=$keys)" else ""
                    } else ""
                    parts.add("$path: ${out.statusCode}$extra")
                }
            }
        }
        if (okCount == 0) {
            return CheckResult("well_known_endpoints", CheckStatus.INCONCLUSIVE, "All well-known probes failed ($lastErr).", ctx.clock.nowMs())
        }
        return CheckResult(
            "well_known_endpoints",
            CheckStatus.BASELINE,
            parts.joinToString(", "),
            ctx.clock.nowMs(),
            severity = FindingSeverity.INFO,
            confidence = ConfidenceLevel.HIGH,
            falsePositiveNote = "Well-known discovery endpoints are standard public metadata."
        )
    }

    internal fun parseCspDirectives(csp: String): Map<String, List<String>> {
        val map = LinkedHashMap<String, List<String>>()
        for (part in csp.split(';')) {
            val tokens = part.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) continue
            val name = tokens[0].lowercase(Locale.US)
            val values = tokens.drop(1).map { it.lowercase(Locale.US) }
            map.putIfAbsent(name, values)
        }
        return map
    }

    internal fun extractSameOriginJsUrls(host: String, html: String, limit: Int): List<String> {
        val out = LinkedHashSet<String>()
        val baseUrl = "https://$host/"
        for (m in scriptSrcRegex.findAll(html)) {
            val rawSrc = m.groupValues[1].trim()
            val resolved = resolveSameOriginUrl(baseUrl, rawSrc, host) ?: continue
            val clean = resolved.substringBefore('#')
            if (clean.contains(".js", ignoreCase = true) || !clean.contains(".")) {
                out.add(clean)
                if (out.size >= limit) break
            }
        }
        return out.toList()
    }

    private fun resolveSameOriginUrl(baseUrl: String, candidate: String, expectedHost: String): String? {
        if (candidate.isBlank() || candidate.startsWith("data:", true) || candidate.startsWith("javascript:", true)) return null
        return runCatching {
            val resolved = URI(baseUrl).resolve(candidate)
            val scheme = resolved.scheme?.lowercase(Locale.US).orEmpty()
            val h = ScopeGate.normalizeHostname(resolved.host.orEmpty()).orEmpty()
            if (scheme == "https" && h == expectedHost && resolved.rawUserInfo == null) {
                resolved.toString()
            } else null
        }.getOrNull()
    }
}
