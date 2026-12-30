package com.prnv.agent.core.audit

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure Kotlin port of v4/classifier.py and v4/orchestrator.py:
 * - classifyScope
 * - classifyAutomation
 * - classifyReward
 * - classifyAndDecide
 * - detectTargetType
 * - buildExecutionPlan
 * - PlanApprovalGate (bound to exact planDigest; never persisted; no response = reject)
 */
object ScopeAuditClassifier {

    private val domainPatternRegex = Regex(
        """(?<![a-z0-9.*\-])(\*\.(?:[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}|(?:[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?\.)+[a-z]{2,63})(?![a-z0-9\-])""",
        RegexOption.IGNORE_CASE
    )
    private val validDomainRegex = Regex(
        """^(?:[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$""",
        RegexOption.IGNORE_CASE
    )

    private val oosHeaderRegex = Regex("""^\s*(?:#+\s*)?(?:out[- ]of[- ]scope|excluded|not\s+in\s+scope)\b""", RegexOption.IGNORE_CASE)
    private val inHeaderRegex = Regex("""^\s*(?:#+\s*)?(?:in[- ]scope|eligible\s+(?:assets|domains|targets)|targets?)\b""", RegexOption.IGNORE_CASE)
    private val oosInlineRegex = Regex("""\b(?:out[- ]of[- ]scope|excluded|not\s+in\s+scope|except)\b""", RegexOption.IGNORE_CASE)

    // Prohibition phrases checked FIRST — always win over any allowed keyword.
    private val automationProhibitionRegexes = listOf(
        Regex("""\b(?:no|not|never|without)\s+(?:any\s+)?(?:automated|automatic|auto)(?:\s+\w+){0,2}\s*(?:testing|scanning|scanners?|tools?|requests?|traffic|probes?)?\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:automated|automatic|auto)(?:\s+\w+){0,3}\s+(?:is|are|be|will\s+be)?\s*(?:strictly\s+)?(?:prohibited|forbidden|disallowed|banned|not\s+allowed|not\s+permitted|not\s+authorized)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:do\s+not|don't|must\s+not|may\s+not|shall\s+not|cannot|can't)\s+(?:use|run|perform|conduct|launch|send)\s+(?:any\s+)?(?:automated|automatic|auto|scanners?|scanning)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:prohibit|forbid|ban|disallow)(?:s|ed|ing)?\s+(?:all\s+|any\s+)?(?:automated|automatic|auto|scanners?|scanning)\b""", RegexOption.IGNORE_CASE),
        Regex("""\bno\s+(?:vulnerability\s+)?scanners?\b""", RegexOption.IGNORE_CASE),
        Regex("""\bmanual\s+testing\s+only\b""", RegexOption.IGNORE_CASE),
        Regex("""\bautomated\s+testing\s*:\s*(?:no|false|prohibited|forbidden|disallowed|not\s+allowed|not\s+permitted)\b""", RegexOption.IGNORE_CASE)
    )

    private val automationAllowedRegexes = listOf(
        Regex("""\b(?:automated|automatic)(?:\s+\w+){0,3}\s+(?:is|are)?\s*(?:allowed|permitted|authorized|welcome|encouraged|ok|okay)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:allow|permit|authorize)(?:s|ed|ing)?\s+(?:limited\s+|safe\s+|read-only\s+|light\s+|low-rate\s+)?(?:automated|automatic)(?:\s+\w+){0,2}\b""", RegexOption.IGNORE_CASE),
        Regex("""\bautomated\s+testing\s*:\s*(?:yes|true|allowed|permitted|authorized)\b""", RegexOption.IGNORE_CASE)
    )

    private val rewardNoRegexes = listOf(
        Regex("""\bno\s+(?:monetary\s+|cash\s+|financial\s+)?(?:reward|bounty|bounties|payout|compensation)s?\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:hall\s+of\s+fame\s+only|recognition\s+only|non-monetary|unpaid)\b""", RegexOption.IGNORE_CASE),
        Regex("""\bdoes\s+not\s+offer\s+(?:a\s+|any\s+)?(?:reward|bounty|bounties|payout)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:reward|bounty|bounties|payout)\s*:\s*(?:no|none|false|n/a)\b""", RegexOption.IGNORE_CASE)
    )

    private val rewardYesRegexes = listOf(
        Regex("""\$\s*\d[\d,]*(?:\s*-\s*\$?\s*\d[\d,]*)?"""),
        Regex("""\b(?:offers?|provides?|pays?|eligible\s+for)\s+(?:a\s+|monetary\s+|cash\s+|financial\s+)?(?:rewards?|bounties?|bounty|payouts?|compensation)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:monetary|cash|financial)\s+(?:reward|bounty|bounties|payout)s?\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:reward|bounty|bounties|payout)\s*:\s*(?:yes|true)\b""", RegexOption.IGNORE_CASE),
        Regex("""\bbounty\s+range\b|\bpaid\s+(?:bug\s+)?bounty\b""", RegexOption.IGNORE_CASE)
    )

    fun extractTargetHostname(targetUrl: String): String {
        val raw = targetUrl.trim()
        if (raw.isEmpty() || ScopeGate.containsDangerousChars(raw)) return ""
        val candidate = if (raw.contains("://")) raw else "http://$raw"
        val uri = try {
            URI(candidate)
        } catch (_: Exception) {
            return ""
        }
        if (uri.rawUserInfo != null || uri.userInfo != null) return ""
        val host = uri.host ?: return ""
        return ScopeGate.normalizeHostname(host).orEmpty()
    }

    fun classifyScope(
        targetUrl: String,
        scopeText: String,
        defaultIncludeApex: Boolean = true
    ): Pair<ScopeDecision, String> {
        val hostname = extractTargetHostname(targetUrl)
        if (hostname.isEmpty()) {
            return ScopeDecision.UNKNOWN to "Target URL does not contain a valid hostname."
        }
        if (scopeText.isBlank()) {
            return ScopeDecision.UNKNOWN to "Scope text is empty."
        }
        val (inPatterns, outPatterns) = splitScopePatterns(scopeText)
        if (inPatterns.isEmpty() && outPatterns.isEmpty()) {
            return ScopeDecision.UNKNOWN to "No explicit domains or wildcard patterns found in scope text."
        }
        for (pat in outPatterns) {
            val normPat = ScopeGate.normalizePattern(pat) ?: continue
            if (ScopeGate.matchesWholeLabelPattern(hostname, normPat, includeApex = true)) {
                return ScopeDecision.OUT_OF_SCOPE to "Target '$hostname' matches out-of-scope pattern '$normPat'."
            }
        }
        for (pat in inPatterns) {
            val normPat = ScopeGate.normalizePattern(pat) ?: continue
            if (ScopeGate.isOverlyBroadWildcard(normPat)) continue
            if (ScopeGate.matchesWholeLabelPattern(hostname, normPat, includeApex = defaultIncludeApex)) {
                return ScopeDecision.IN_SCOPE to "Target '$hostname' matches in-scope pattern '$normPat'."
            }
        }
        return if (inPatterns.isNotEmpty()) {
            ScopeDecision.OUT_OF_SCOPE to "Target '$hostname' did not match any listed in-scope domain/wildcard."
        } else {
            ScopeDecision.UNKNOWN to "Only out-of-scope entries found; cannot confirm target is in scope."
        }
    }

    fun classifyAutomation(rulesText: String): Pair<AutomationStatus, String> {
        val text = rulesText.trim()
        if (text.isEmpty()) {
            return AutomationStatus.UNKNOWN to "Rules text is empty; automation permission unknown."
        }
        for (re in automationProhibitionRegexes) {
            val m = re.find(text)
            if (m != null) {
                return AutomationStatus.AUTOMATION_PROHIBITED to "Prohibition phrase matched: '${m.value.trim()}'."
            }
        }
        for (re in automationAllowedRegexes) {
            val m = re.find(text)
            if (m != null) {
                return AutomationStatus.AUTOMATION_ALLOWED to "Permission phrase matched: '${m.value.trim()}'."
            }
        }
        return AutomationStatus.UNKNOWN to "No clear statement permitting or prohibiting automated testing."
    }

    fun classifyReward(rewardText: String): Pair<RewardStatus, String> {
        val text = rewardText.trim()
        if (text.isEmpty()) {
            return RewardStatus.UNKNOWN to "Reward text is empty."
        }
        for (re in rewardNoRegexes) {
            val m = re.find(text)
            if (m != null) {
                return RewardStatus.REWARD_NO to "No-reward phrase matched: '${m.value.trim()}'."
            }
        }
        for (re in rewardYesRegexes) {
            val m = re.find(text)
            if (m != null) {
                return RewardStatus.REWARD_YES to "Reward phrase matched: '${m.value.trim()}'."
            }
        }
        return RewardStatus.UNKNOWN to "No clear statement confirming or ruling out a monetary reward."
    }

    fun classifyAndDecide(profile: ProgramProfile): ClassificationResult {
        val hostname = extractTargetHostname(profile.targetUrl)
        val scopeEntries = profile.effectiveScopeEntries()
        val (scope, scopeReason) = if (hostname.isEmpty()) {
            ScopeDecision.UNKNOWN to "Target URL does not contain a valid hostname."
        } else if (scopeEntries.isEmpty() && profile.excludedDomains.isEmpty()) {
            ScopeDecision.UNKNOWN to "Scope list is empty."
        } else {
            val excludedHit = profile.excludedDomains
                .mapNotNull { ScopeGate.normalizePattern(it) }
                .firstOrNull { ScopeGate.matchesWholeLabelPattern(hostname, it, includeApex = true) }
            if (excludedHit != null) {
                ScopeDecision.OUT_OF_SCOPE to "Target '$hostname' matches out-of-scope pattern '$excludedHit'."
            } else {
                val includedHit = scopeEntries.firstOrNull { entry ->
                    val norm = ScopeGate.normalizePattern(entry.pattern) ?: return@firstOrNull false
                    !ScopeGate.isOverlyBroadWildcard(norm) &&
                        ScopeGate.matchesWholeLabelPattern(hostname, norm, includeApex = entry.includeApex)
                }
                when {
                    includedHit != null -> ScopeDecision.IN_SCOPE to
                        "Target '$hostname' matches in-scope pattern '${includedHit.pattern}' (includeApex=${includedHit.includeApex})."
                    scopeEntries.isNotEmpty() -> ScopeDecision.OUT_OF_SCOPE to
                        "Target '$hostname' did not match any listed in-scope domain/wildcard."
                    else -> ScopeDecision.UNKNOWN to
                        "Only out-of-scope entries found; cannot confirm target is in scope."
                }
            }
        }
        val (automation, autoReason) = classifyAutomation(profile.automationRulesText)
        val (reward, rewardReason) = classifyReward(profile.rewardInfoText)

        // Extra defense: verify through ScopeGate as well so private/local/IP/port/broad-wildcard rules always align.
        val gateResult = if (hostname.isNotEmpty() && scope == ScopeDecision.IN_SCOPE) {
            val gate = ScopeGate(profile)
            gate.checkUrl(profile.targetUrl)
        } else null

        val (effectiveScope, effectiveScopeReason) = when (gateResult) {
            is ScopeGate.Decision.Blocked -> ScopeDecision.OUT_OF_SCOPE to gateResult.reason
            else -> scope to scopeReason
        }

        val (decision, reason) = when {
            effectiveScope == ScopeDecision.UNKNOWN ->
                "REJECT, scope unknown" to effectiveScopeReason
            effectiveScope == ScopeDecision.OUT_OF_SCOPE ->
                "REJECT, out of scope" to effectiveScopeReason
            automation == AutomationStatus.AUTOMATION_PROHIBITED ->
                "manual checklist only, automation prohibited" to "$effectiveScopeReason $autoReason"
            automation == AutomationStatus.UNKNOWN ->
                "manual checklist only, automation status unknown" to "$effectiveScopeReason $autoReason"
            else ->
                "eligible for automated engine" to "$effectiveScopeReason $autoReason (Reward info: $rewardReason)"
        }

        return ClassificationResult(
            targetHostname = hostname,
            scope = effectiveScope,
            scopeReason = effectiveScopeReason,
            automation = automation,
            automationReason = autoReason,
            reward = reward,
            rewardReason = rewardReason,
            decision = decision,
            reason = reason
        )
    }

    fun detectTargetType(targetUrl: String, explicitShopify: Boolean = false): TargetType {
        val raw = targetUrl.trim()
        if (raw.isEmpty() || ScopeGate.containsDangerousChars(raw)) return TargetType.UNCLEAR
        val host = if (raw.contains("://")) {
            val uri = try { URI(raw) } catch (_: Exception) { return TargetType.UNCLEAR }
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            if (scheme != "http" && scheme != "https") return TargetType.UNCLEAR
            if (uri.rawUserInfo != null || uri.userInfo != null) return TargetType.UNCLEAR
            ScopeGate.normalizeHostname(uri.host.orEmpty()).orEmpty()
        } else {
            extractTargetHostname(raw)
        }
        if (host.isEmpty()) return TargetType.UNCLEAR
        if (!validDomainRegex.matches(host) && !ScopeGate.isIpLiteral(host)) return TargetType.UNCLEAR
        if (explicitShopify) return TargetType.SHOPIFY_STORE
        if (host.endsWith(".myshopify.com") && host != "myshopify.com") return TargetType.SHOPIFY_STORE
        return TargetType.GENERIC_WEB
    }

    fun buildExecutionPlan(
        profile: ProgramProfile,
        classification: ClassificationResult,
        shopifyCredsPresent: Boolean,
        webCheckNames: List<String> = CheckRegistry.names()
    ): ExecutionPlan {
        val targetType = detectTargetType(profile.targetUrl, explicitShopify = profile.shopifyModeEnabled)
        val entries: List<PlanEntry>
        val planReason: String

        when {
            classification.isRejected -> {
                entries = emptyList()
                planReason = classification.reason
            }
            classification.isManualOnly -> {
                entries = listOf(
                    PlanEntry(
                        id = "manual_1",
                        module = "MANUAL_CHECKLIST_ONLY",
                        kind = AuditModuleKind.MANUAL_CHECKLIST_ONLY,
                        target = classification.targetHostname,
                        requestTypes = emptyList(),
                        estimatedRequestCount = 0,
                        risky = false,
                        reason = classification.reason
                    )
                )
                planReason = classification.reason
            }
            classification.isAutomationEligible && targetType == TargetType.SHOPIFY_STORE -> {
                if (!profile.shopifyModeEnabled) {
                    entries = emptyList()
                    planReason = "Shopify target detected, but Shopify Mode is OFF by default. Enable it explicitly to plan read-only store checks."
                } else if (!shopifyCredsPresent) {
                    entries = emptyList()
                    planReason = "Shopify Mode enabled, but no confirmed own-test-store credentials are configured."
                } else {
                    entries = listOf(
                        PlanEntry(
                            id = "shopify_ro_1",
                            module = "shopify_read_only_pipeline",
                            kind = AuditModuleKind.SHOPIFY_READ_ONLY,
                            target = classification.targetHostname,
                            requestTypes = listOf("GET", "POST (read-only GraphQL query)"),
                            estimatedRequestCount = 18,
                            risky = true,
                            reason = "Read-only Shopify Admin checks on your own test store(s). Write/delete/metafield mutations are omitted.",
                            tier = PermissionTier.CRITICAL
                        )
                    )
                    planReason = "1 read-only Shopify module planned (CRITICAL tier; requires explicit manual approval)."
                }
            }
            classification.isAutomationEligible && targetType == TargetType.GENERIC_WEB -> {
                if (webCheckNames.isEmpty()) {
                    entries = emptyList()
                    planReason = "No web audit checks registered."
                } else {
                    entries = webCheckNames.mapIndexed { idx, name ->
                        val spec = WebAuditCheckSpecs.forName(name)
                        val tier = PermissionTierClassifier.classify(name, AuditModuleKind.WEB_CHECK)
                        PlanEntry(
                            id = "web_${idx + 1}_$name",
                            module = name,
                            kind = AuditModuleKind.WEB_CHECK,
                            target = classification.targetHostname,
                            requestTypes = spec.requestTypes,
                            estimatedRequestCount = spec.estimatedRequests,
                            risky = spec.risky || tier != PermissionTier.NORMAL,
                            reason = spec.summary,
                            tier = tier
                        )
                    }
                    planReason = "${entries.size} read-only web check(s) planned (not executed)."
                }
            }
            else -> {
                entries = emptyList()
                planReason = "Target type could not be determined; refusing to select any module."
            }
        }

        val digest = computePlanDigest(profile, targetType, classification.decision, entries)
        return ExecutionPlan(
            targetUrl = profile.targetUrl.trim(),
            targetHostname = classification.targetHostname,
            targetType = targetType,
            shopifyModeEnabled = profile.shopifyModeEnabled,
            shopifyCredsPresent = shopifyCredsPresent,
            classification = classification,
            entries = entries,
            planDigest = digest,
            reason = planReason
        )
    }

    fun computePlanDigest(
        profile: ProgramProfile,
        targetType: TargetType,
        decision: String,
        entries: List<PlanEntry>
    ): String {
        val canonical = buildString {
            append(profile.profileVersion).append('|')
            append(profile.programName.trim()).append('|')
            append(profile.targetUrl.trim().lowercase(Locale.US)).append('|')
            profile.effectiveScopeEntries()
                .sortedWith(compareBy({ it.pattern.lowercase(Locale.US) }, { it.includeApex }))
                .forEach { append(it.pattern.lowercase(Locale.US)).append(':').append(it.includeApex).append(',') }
            append('|')
            append(profile.excludedDomains.sorted().joinToString(",")).append('|')
            append(profile.redirectApprovedHosts.sorted().joinToString(",")).append('|')
            append(profile.shopifyCheckoutHosts.sorted().joinToString(",")).append('|')
            append(profile.allowedPorts.sorted().joinToString(",")).append('|')
            append(profile.shopifyModeEnabled).append('|')
            append(targetType.name).append('|')
            append(decision).append('|')
            entries.forEach { e ->
                append(e.id).append(':').append(e.module).append(':')
                    .append(e.target).append(':').append(e.tier.name).append(':')
                    .append(e.requestTypes.joinToString("+"))
                    .append(':').append(e.estimatedRequestCount).append(';')
            }
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }.take(24)
    }

    private fun splitScopePatterns(scopeText: String): Pair<List<String>, List<String>> {
        val inPatterns = mutableListOf<String>()
        val outPatterns = mutableListOf<String>()
        var section = "in"
        for (rawLine in scopeText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                oosHeaderRegex.containsMatchIn(line) -> section = "out"
                inHeaderRegex.containsMatchIn(line) -> section = "in"
            }
            val found = domainPatternRegex.findAll(line).map { it.groupValues[1].lowercase(Locale.US) }.toList()
            if (found.isEmpty()) continue
            if (section == "out" || oosInlineRegex.containsMatchIn(line)) {
                outPatterns.addAll(found)
            } else {
                inPatterns.addAll(found)
            }
        }
        return inPatterns to outPatterns
    }
}

/**
 * Ephemeral in-memory approval gate bound to one exact [ExecutionPlan.planDigest].
 * Never persisted, never auto-approved, never approved by AI. No response/cancel = REJECTED.
 */
class PlanApprovalGate(private val clock: AuditClock = SystemAuditClock) {
    private val approvals = mutableMapOf<String, PlanApprovalToken>()

    fun approve(plan: ExecutionPlan, entry: PlanEntry): PlanApprovalToken {
        val token = PlanApprovalToken(plan.planDigest, entry.id, clock.nowMs())
        approvals[entry.id] = token
        return token
    }

    fun isApproved(plan: ExecutionPlan, entry: PlanEntry): Boolean {
        val token = approvals[entry.id] ?: return false
        return token.planDigest == plan.planDigest && token.entryId == entry.id
    }

    fun clear() {
        approvals.clear()
    }

    fun runApprovalLoop(
        plan: ExecutionPlan,
        prompt: (ApprovalRequest) -> ApprovalDecision?
    ): List<PlanEntry> {
        clear()
        val approved = mutableListOf<PlanEntry>()
        for ((idx, entry) in plan.entries.withIndex()) {
            if (entry.kind == AuditModuleKind.MANUAL_CHECKLIST_ONLY) continue
            val decision = prompt(ApprovalRequest(entry, idx + 1, plan.entries.size, plan.planDigest))
            if (decision == ApprovalDecision.APPROVED) {
                approve(plan, entry)
                approved.add(entry)
            }
        }
        return approved
    }
}

internal data class CheckSpecMeta(
    val requestTypes: List<String>,
    val estimatedRequests: Int,
    val risky: Boolean,
    val summary: String
)

internal object WebAuditCheckSpecs {
    fun forName(name: String): CheckSpecMeta = when (name) {
        "https_redirect" -> CheckSpecMeta(listOf("GET (HTTP headers-only socket)"), 1, false, "Check plain HTTP -> HTTPS redirect via port-80 headers only.")
        "security_headers" -> CheckSpecMeta(listOf("GET (HTTPS)"), 1, false, "Check presence of key security headers (names only).")
        "cookie_flags" -> CheckSpecMeta(listOf("GET (HTTPS cached)"), 1, false, "Check Set-Cookie names and flags only (values discarded).")
        "tls_certificate" -> CheckSpecMeta(listOf("TLS handshake"), 1, false, "Inspect TLS version, cipher, SAN list, expiry (30/14/7d warnings).")
        "cors_policy" -> CheckSpecMeta(listOf("GET (HTTPS)"), 2, false, "Send Origin: https://evil.example and inspect ACAO/ACAC (HIGH only on reflected+creds).")
        "server_disclosure" -> CheckSpecMeta(listOf("GET (HTTPS cached)"), 1, false, "Inspect Server / X-Powered-By for version disclosure.")
        "exposed_files" -> CheckSpecMeta(listOf("GET (HTTPS, 0 body bytes)"), WebAuditChecks.EXPOSED_PATHS.size, true, "Check ${WebAuditChecks.EXPOSED_PATHS.size} common sensitive paths (status + Content-Type only).")
        "security_txt" -> CheckSpecMeta(listOf("GET (HTTPS, 0 body bytes)"), 1, false, "Check /.well-known/security.txt presence only.")
        "robots_txt" -> CheckSpecMeta(listOf("GET (HTTPS, 4KB max)"), 1, false, "Inspect /robots.txt Disallow entries (bounded).")
        "sitemap_xml" -> CheckSpecMeta(listOf("GET (HTTPS, 4KB max)"), 1, false, "Inspect /sitemap.xml presence and entry count (bounded).")
        "http_options" -> CheckSpecMeta(listOf("OPTIONS (HTTPS, 0 body bytes)"), 1, false, "Inspect Allow header for risky HTTP methods.")
        "redirect_chain" -> CheckSpecMeta(listOf("GET (HTTPS, max 3 hops)"), 3, false, "Trace HTTPS redirect chain and stop at any scope block.")
        "mixed_content" -> CheckSpecMeta(listOf("GET (HTTPS HTML cached)"), 1, false, "Inspect homepage HTML for plain http:// subresource references.")
        "cache_headers" -> CheckSpecMeta(listOf("GET (HTTPS cached)"), 1, false, "Inspect Cache-Control, Pragma, Expires, and Vary headers.")
        "csp_analysis" -> CheckSpecMeta(listOf("GET (HTTPS cached)"), 1, false, "Deep CSP analysis for unsafe-inline/eval, wildcards, missing directives.")
        "clickjacking" -> CheckSpecMeta(listOf("GET (HTTPS cached)"), 1, false, "Check X-Frame-Options and CSP frame-ancestors protection.")
        "source_maps" -> CheckSpecMeta(listOf("GET (HTTPS, 0 body bytes map probe)"), 4, false, "Check SourceMap header and bounded same-origin JS sourceMappingURL.")
        "js_secret_scan" -> CheckSpecMeta(listOf("GET (HTTPS, max 3 JS x 32KB)"), 3, false, "Scan bounded same-origin JS files for secret patterns (redacted only).")
        "well_known_endpoints" -> CheckSpecMeta(listOf("GET (HTTPS, 1KB max)"), 4, false, "Check security.txt, openid-configuration, AASA, and assetlinks.json.")
        else -> CheckSpecMeta(listOf("GET"), 1, true, "Read-only web audit check.")
    }
}
