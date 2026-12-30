package com.prnv.agent.core.audit

import java.net.IDN
import java.net.InetAddress
import java.net.URI
import java.util.Locale

/**
 * Single authoritative scope gate for OLENTU Scope-Audit Engine.
 *
 * Enforces:
 * - Exclusions always win over inclusions.
 * - Unknown / malformed / unparseable inputs are always blocked.
 * - Whole-label domain matching (`*.example.com` matches `sub.example.com`, NOT `example.com`).
 * - Blocks look-alike domains (`evil-example.com`, `example.com.evil.net`).
 * - Blocks userinfo (`user@host`), encoded `@` (`%40`), backslashes, whitespace, control chars.
 * - Blocks unlisted ports (defaults to 80 and 443 only).
 * - Blocks unlisted IP literals, obfuscated IP encodings (decimal/hex/octal/shortened), and
 *   private/loopback/link-local/metadata/multicast/unspecified addresses unless the exact IP is
 *   listed in scope AND [ProgramProfile.allowListedPrivateTargets] is true.
 * - Normalizes case, trailing dots, and punycode via [IDN.toASCII].
 * - Used for every engine HTTP request, every TLS handshake, every redirect hop, and
 *   OLENTU's open_url/browser launch path during an active audit lock.
 */
class ScopeGate(
    private val profile: ProgramProfile,
    private val extraOwnedShopifyHosts: Set<String> = emptySet(),
    private val dnsResolver: (String) -> List<InetAddress> = { host ->
        runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
    },
    private val scopeSubset: List<String>? = null
) {
    sealed class Decision {
        data class Allowed(
            val normalizedHost: String,
            val scheme: String,
            val port: Int,
            val isExplicitPrivateIp: Boolean,
            val reason: String,
            val isRedirectOnly: Boolean = false,
            val isCheckoutHost: Boolean = false
        ) : Decision()

        data class Blocked(
            val reason: String,
            val normalizedHost: String = ""
        ) : Decision()
    }

    private val normalizedInScopeEntries: List<ScopeEntry> = buildList {
        profile.effectiveScopeEntries().forEach { entry ->
            val norm = normalizePattern(entry.pattern) ?: return@forEach
            if (!isOverlyBroadWildcard(norm)) {
                add(ScopeEntry(pattern = norm, includeApex = entry.includeApex))
            }
        }
        if (profile.shopifyModeEnabled) {
            extraOwnedShopifyHosts.forEach { raw ->
                val norm = normalizePattern(raw) ?: return@forEach
                if (!norm.startsWith("*.") && !isOverlyBroadWildcard(norm)) {
                    add(ScopeEntry(pattern = norm, includeApex = true))
                }
            }
        }
    }.distinct()

    private val normalizedSubsetPatterns: List<String>? = scopeSubset?.let { rawList ->
        rawList.mapNotNull { raw ->
            val norm = normalizePattern(raw) ?: return@mapNotNull null
            if (isOverlyBroadWildcard(norm)) null else norm
        }.distinct()
    }

    private val normalizedExcluded: List<String> = profile.excludedDomains
        .mapNotNull { normalizePattern(it) }
        .distinct()

    private val normalizedRedirectHosts: Set<String> = profile.redirectApprovedHosts
        .mapNotNull { raw ->
            val trimmed = raw.trim()
            if (trimmed.startsWith("*.")) return@mapNotNull null
            val norm = normalizePattern(trimmed) ?: return@mapNotNull null
            if (norm.startsWith("*.")) null else norm
        }
        .toSet()

    private val normalizedCheckoutHosts: Set<String> = if (profile.shopifyModeEnabled) {
        profile.shopifyCheckoutHosts
            .mapNotNull { raw ->
                val trimmed = raw.trim()
                if (trimmed.startsWith("*.")) return@mapNotNull null
                val norm = normalizePattern(trimmed) ?: return@mapNotNull null
                if (norm.startsWith("*.")) null else norm
            }
            .toSet()
    } else {
        emptySet()
    }

    private val allowedPortSet: Set<Int> = profile.allowedPorts
        .filter { it in 1..65535 }
        .ifEmpty { listOf(80, 443) }
        .toSet()

    /** True when [rawHost] is approved strictly as a follow-only redirect host (never a test target). */
    fun isRedirectApprovedHost(rawHost: String): Boolean {
        val norm = normalizeHostname(rawHost) ?: return false
        return norm in normalizedRedirectHosts
    }

    /** True when [rawHost] is listed as a Shopify checkout host AND Shopify Mode is currently ON. */
    fun isShopifyCheckoutHost(rawHost: String): Boolean {
        if (!profile.shopifyModeEnabled) return false
        val norm = normalizeHostname(rawHost) ?: return false
        return norm in normalizedCheckoutHosts
    }

    fun checkUrl(rawUrl: String, requireHttps: Boolean = false): Decision =
        checkUrlInternal(rawUrl, requireHttps = requireHttps, allowFollowOnlyHosts = false)

    /**
     * Checks a redirect destination URL. Allows:
     * - in-scope test targets (subject to optional Night Envelope subset)
     * - exact user-approved redirect hosts (follow-only, NOT test targets)
     * - exact Shopify checkout hosts ONLY while Shopify Mode is ON (follow/read redirect only)
     * Exclusions ALWAYS win over all three lists.
     */
    fun checkRedirectTarget(rawUrl: String, requireHttps: Boolean = false): Decision =
        checkUrlInternal(rawUrl, requireHttps = requireHttps, allowFollowOnlyHosts = true)

    private fun checkUrlInternal(
        rawUrl: String,
        requireHttps: Boolean,
        allowFollowOnlyHosts: Boolean
    ): Decision {
        if (!profile.authorizedByUser) {
            return Decision.Blocked("Authorization is not enabled in the Program Profile.")
        }
        if (normalizedInScopeEntries.isEmpty() && !(allowFollowOnlyHosts && (normalizedRedirectHosts.isNotEmpty() || normalizedCheckoutHosts.isNotEmpty()))) {
            return Decision.Blocked("No valid in-scope domains are configured (unknown = blocked).")
        }
        val raw = rawUrl.trim()
        if (raw.isEmpty()) return Decision.Blocked("Empty URL.")
        if (containsDangerousChars(raw)) {
            return Decision.Blocked("URL contains blocked characters (userinfo/@, encoded @, backslash, whitespace, or control chars).")
        }

        val withScheme = if (raw.contains("://")) raw else "https://$raw"
        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return Decision.Blocked("Malformed URL.")
        }

        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "http" && scheme != "https") {
            return Decision.Blocked("Blocked URL scheme '$scheme' (only http/https allowed).")
        }
        if (requireHttps && scheme != "https") {
            return Decision.Blocked("HTTPS is required for this request (got '$scheme').")
        }
        if (uri.rawUserInfo != null || uri.userInfo != null) {
            return Decision.Blocked("Userinfo (user@host) is blocked.")
        }

        val authority = uri.rawAuthority.orEmpty()
        if (authority.isEmpty() || authority.contains('@') || authority.contains('\\')) {
            return Decision.Blocked("Invalid URL authority.")
        }

        // Parse host and port manually so URI never silently accepts weird IPv4/port syntax.
        val hostPort = splitAuthorityHostAndPort(authority)
            ?: return Decision.Blocked("Could not parse host and port from URL authority.")
        val rawHost = hostPort.first
        val explicitPort = hostPort.second

        val port = explicitPort ?: if (scheme == "https") 443 else 80
        if (port !in allowedPortSet) {
            return Decision.Blocked("Port $port is not in allowed ports ($allowedPortSet).")
        }

        return checkHostInternal(rawHost, scheme, port, requireHttps, allowFollowOnlyHosts)
    }

    fun checkHost(rawHost: String, scheme: String = "https", port: Int = 443): Decision {
        if (!profile.authorizedByUser) {
            return Decision.Blocked("Authorization is not enabled in the Program Profile.")
        }
        if (normalizedInScopeEntries.isEmpty()) {
            return Decision.Blocked("No valid in-scope domains are configured (unknown = blocked).")
        }
        val cleanScheme = scheme.lowercase(Locale.US)
        if (cleanScheme != "http" && cleanScheme != "https") {
            return Decision.Blocked("Blocked scheme '$cleanScheme'.")
        }
        if (port !in allowedPortSet) {
            return Decision.Blocked("Port $port is not in allowed ports ($allowedPortSet).")
        }
        return checkHostInternal(rawHost.trim(), cleanScheme, port, requireHttps = cleanScheme == "https", allowFollowOnlyHosts = false)
    }

    /**
     * Validates a redirect Location against the current URL before any connection is made.
     * Redirect hops may land on exact approved redirect hosts or Shopify checkout hosts (when
     * Shopify Mode is ON), but exclusions always win.
     */
    fun checkRedirect(
        currentUrl: String,
        location: String,
        requireHttps: Boolean = false,
        allowApprovedRedirectHosts: Boolean = true
    ): Pair<String?, Decision> {
        val loc = location.trim()
        if (loc.isEmpty()) return null to Decision.Blocked("Empty redirect Location.")
        if (containsDangerousChars(loc)) {
            return null to Decision.Blocked("Redirect Location contains blocked characters.")
        }
        val resolved = try {
            val base = URI(if (currentUrl.contains("://")) currentUrl else "https://$currentUrl")
            base.resolve(loc).toString()
        } catch (_: Exception) {
            return null to Decision.Blocked("Could not resolve redirect Location.")
        }
        val decision = checkUrlInternal(
            resolved,
            requireHttps = requireHttps,
            allowFollowOnlyHosts = allowApprovedRedirectHosts
        )
        return if (decision is Decision.Allowed) resolved to decision else null to decision
    }

    /** Checks whether a hostname resolves to private/local/metadata addresses (DNS rebinding guard). */
    fun checkResolvedAddresses(normalizedHost: String, isExplicitPrivateIp: Boolean): Decision? {
        if (isIpLiteral(normalizedHost)) {
            return validateIpSafety(normalizedHost, isExplicitPrivateIp)
        }
        val addresses = dnsResolver(normalizedHost)
        if (addresses.isEmpty()) return null // Let HTTP layer return INCONCLUSIVE on DNS failure.
        for (addr in addresses) {
            if (isNonPublicAddress(addr)) {
                return Decision.Blocked(
                    "Host '$normalizedHost' resolved to a private/local/metadata address (${addr.hostAddress}).",
                    normalizedHost
                )
            }
        }
        return null
    }

    private fun checkHostInternal(
        rawHost: String,
        scheme: String,
        port: Int,
        requireHttps: Boolean,
        allowFollowOnlyHosts: Boolean
    ): Decision {
        if (rawHost.isEmpty() || containsDangerousChars(rawHost)) {
            return Decision.Blocked("Invalid or empty hostname.")
        }

        val unbracketed = if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
            rawHost.substring(1, rawHost.length - 1)
        } else {
            rawHost
        }

        if (unbracketed.isEmpty()) return Decision.Blocked("Empty hostname.")

        // Reject obfuscated IPv4 notations (decimal int, hex, octal, shortened dotted quads) immediately.
        if (isObfuscatedIpLiteral(unbracketed)) {
            return Decision.Blocked("Obfuscated IP literal '$unbracketed' is blocked.")
        }

        val normalized = normalizeHostname(unbracketed)
            ?: return Decision.Blocked("Hostname could not be normalized to valid ASCII/punycode.")

        if (requireHttps && scheme != "https") {
            return Decision.Blocked("HTTPS required.", normalized)
        }

        // Exclusions ALWAYS win over inclusions, approved redirect hosts, and checkout hosts.
        for (pattern in normalizedExcluded) {
            if (matchesWholeLabelPattern(normalized, pattern, includeApex = true)) {
                return Decision.Blocked("Host '$normalized' matches excluded pattern '$pattern'.", normalized)
            }
        }

        val isIp = isIpLiteral(normalized)
        val matchedInScope = normalizedInScopeEntries.firstOrNull { entry ->
            if (isIp) {
                entry.pattern == normalized // Wildcards never match IP literals.
            } else {
                matchesScopeEntry(normalized, entry)
            }
        }

        if (matchedInScope != null) {
            // Optional Night Envelope scope subset can only narrow, never widen.
            val subset = normalizedSubsetPatterns
            if (subset != null) {
                val inSubset = subset.any { pat ->
                    if (isIp) pat == normalized else matchesWholeLabelPattern(normalized, pat, includeApex = true)
                }
                if (!inSubset) {
                    return Decision.Blocked("Host '$normalized' is outside the active Night Envelope scope subset.", normalized)
                }
            }
            val ipBlock = if (isIp) {
                validateIpSafety(normalized, allowListedPrivate = profile.allowListedPrivateTargets && matchedInScope.pattern == normalized)
            } else {
                if (isLocalHostname(normalized) && !profile.allowListedPrivateTargets) {
                    Decision.Blocked("Local hostname '$normalized' is blocked unless explicitly listed as own test target.", normalized)
                } else null
            }
            if (ipBlock != null) return ipBlock

            return Decision.Allowed(
                normalizedHost = normalized,
                scheme = scheme,
                port = port,
                isExplicitPrivateIp = isIp && profile.allowListedPrivateTargets && matchedInScope.pattern == normalized,
                reason = "Matched in-scope pattern '${matchedInScope.pattern}' (includeApex=${matchedInScope.includeApex})."
            )
        }

        if (allowFollowOnlyHosts && !isIp) {
            if (normalized in normalizedCheckoutHosts) {
                if (isLocalHostname(normalized) && !profile.allowListedPrivateTargets) {
                    return Decision.Blocked("Local hostname '$normalized' is blocked.", normalized)
                }
                return Decision.Allowed(
                    normalizedHost = normalized,
                    scheme = scheme,
                    port = port,
                    isExplicitPrivateIp = false,
                    reason = "Matched Shopify checkout host '$normalized' (follow/read redirect only).",
                    isRedirectOnly = true,
                    isCheckoutHost = true
                )
            }
            if (normalized in normalizedRedirectHosts) {
                if (isLocalHostname(normalized) && !profile.allowListedPrivateTargets) {
                    return Decision.Blocked("Local hostname '$normalized' is blocked.", normalized)
                }
                return Decision.Allowed(
                    normalizedHost = normalized,
                    scheme = scheme,
                    port = port,
                    isExplicitPrivateIp = false,
                    reason = "Matched exact approved redirect host '$normalized' (follow-only, not a test target).",
                    isRedirectOnly = true,
                    isCheckoutHost = false
                )
            }
        } else if (!isIp) {
            if (normalized in normalizedRedirectHosts) {
                return Decision.Blocked("Host '$normalized' is approved as follow-only redirect host, not a test target.", normalized)
            }
            if (normalized in normalizedCheckoutHosts) {
                return Decision.Blocked("Host '$normalized' is a Shopify checkout host (follow/read redirect only, not a test target).", normalized)
            }
        }

        return Decision.Blocked("Host '$normalized' is not in the authorized scope list.", normalized)
    }

    private fun validateIpSafety(ipStr: String, allowListedPrivate: Boolean): Decision? {
        val addr = try {
            InetAddress.getByName(ipStr)
        } catch (_: Exception) {
            return Decision.Blocked("Unparseable IP literal '$ipStr'.", ipStr)
        }
        if (isNonPublicAddress(addr) && !allowListedPrivate) {
            return Decision.Blocked("Private/local/metadata IP '$ipStr' is blocked.", ipStr)
        }
        return null
    }

    companion object {
        private val dangerousEncodedRegex = Regex("""%(?:40|5c|00|0d|0a|20|09)""", RegexOption.IGNORE_CASE)
        private val validDomainRegex = Regex(
            """^(?:[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?\.)+[a-z0-9\-]{2,63}$"""
        )
        private val canonicalIpv4Regex = Regex(
            """^(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$"""
        )
        private val hexOrSingleIntHostRegex = Regex("""^(?:0x[0-9a-f]+|\d+)$""", RegexOption.IGNORE_CASE)
        private val numericOrHexLabelsRegex = Regex("""^(?:0x[0-9a-f]+|\d+)(?:\.(?:0x[0-9a-f]+|\d+)){0,3}$""", RegexOption.IGNORE_CASE)
        private val ipv6CharsRegex = Regex("""^[0-9a-fA-F:.]+$""")

        fun containsDangerousChars(input: String): Boolean {
            if (input.contains('@') || input.contains('\\')) return true
            if (dangerousEncodedRegex.containsMatchIn(input)) return true
            for (ch in input) {
                if (ch.code <= 0x20 || ch.code == 0x7F) return true
            }
            return false
        }

        fun normalizeHostname(raw: String): String? {
            val trimmed = raw.trim().trimEnd('.')
            if (trimmed.isEmpty()) return null
            if (containsDangerousChars(trimmed)) return null
            val unbracketed = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                trimmed.substring(1, trimmed.length - 1)
            } else trimmed
            if (unbracketed.contains(':')) {
                return if (isValidIpv6Literal(unbracketed)) {
                    runCatching { InetAddress.getByName(unbracketed).hostAddress?.lowercase(Locale.US) }.getOrNull()
                } else null
            }
            if (canonicalIpv4Regex.matches(unbracketed)) {
                return unbracketed
            }
            val ascii = try {
                IDN.toASCII(unbracketed, IDN.ALLOW_UNASSIGNED or IDN.USE_STD3_ASCII_RULES)
            } catch (_: IllegalArgumentException) {
                return null
            }.lowercase(Locale.US).trimEnd('.')
            if (ascii.isEmpty() || ascii.length > 253 || ascii.contains("..")) return null
            if (ascii == "localhost") return ascii
            return if (validDomainRegex.matches(ascii)) ascii else null
        }

        fun normalizePattern(raw: String): String? {
            var s = raw.trim().lowercase(Locale.US)
            if (s.isEmpty()) return null
            if (s.contains("://")) {
                if (containsDangerousChars(s)) return null
                s = try {
                    URI(s).host.orEmpty()
                } catch (_: Exception) {
                    return null
                }
            } else {
                // Strip optional path if user pasted "example.com/path"
                s = s.substringBefore('/').substringBefore('?').substringBefore('#')
            }
            s = s.trimEnd('.')
            if (s.isEmpty() || containsDangerousChars(s)) return null
            if (s.startsWith("*.")) {
                val base = normalizeHostname(s.substring(2)) ?: return null
                if (isIpLiteral(base)) return null
                return "*.$base"
            }
            return normalizeHostname(s)
        }

        private val broadMultiLabelSuffixes = setOf(
            "co.uk", "org.uk", "gov.uk", "ac.uk", "me.uk", "net.uk", "ltd.uk", "plc.uk",
            "com.au", "net.au", "org.au", "edu.au", "gov.au",
            "co.in", "net.in", "org.in", "gov.in", "ac.in", "edu.in",
            "co.jp", "ne.jp", "or.jp", "ac.jp", "go.jp",
            "com.br", "net.br", "org.br", "gov.br",
            "com.mx", "co.nz", "co.za", "com.sg", "com.hk", "com.cn", "co.kr",
            "com.tr", "com.ar", "com.my", "com.ph", "co.id", "co.th", "com.vn",
            "com.ua", "com.pl", "com.es", "com.pt", "com.eg", "com.ng",
            "eu.org", "github.io", "gitlab.io", "netlify.app", "vercel.app",
            "herokuapp.com", "amazonaws.com", "cloudfront.net", "azurewebsites.net",
            "myshopify.com", "shopify.com"
        )

        /**
         * Rejects overly broad wildcards such as `*.com`, `*.io`, `*.co.uk`, `*.com.au`,
         * or shared multi-tenant platform roots like `*.myshopify.com` / `*.github.io`.
         */
        fun isOverlyBroadWildcard(rawPattern: String): Boolean {
            val s = rawPattern.trim().lowercase(Locale.US).trimEnd('.')
            if (!s.startsWith("*.")) return false
            val base = s.substring(2)
            if (base.isEmpty() || base.contains('*')) return true
            val labels = base.split('.').filter { it.isNotEmpty() }
            if (labels.size < 2) return true // e.g., *.com, *.net, *.org
            if (base in broadMultiLabelSuffixes) return true
            return false
        }

        /**
         * Matches [normalizedHost] against a [ScopeEntry] preserving per-entry [ScopeEntry.includeApex].
         */
        fun matchesScopeEntry(normalizedHost: String, entry: ScopeEntry): Boolean {
            val normPattern = normalizePattern(entry.pattern) ?: return false
            if (isOverlyBroadWildcard(normPattern)) return false
            return matchesWholeLabelPattern(normalizedHost, normPattern, includeApex = entry.includeApex)
        }

        /**
         * Strict whole-label matching:
         * - Exact pattern `example.com` matches only `example.com`.
         * - Wildcard `*.example.com` matches `a.example.com` and `a.b.example.com` at any depth,
         *   and matches apex `example.com` ONLY when [includeApex] is true (default in Update 7).
         * - Never matches `notexample.com`, `evil-example.com`, or `example.com.evil.net`.
         * - Rejects overly broad wildcards such as `*.com` or `*.co.uk`.
         */
        fun matchesWholeLabelPattern(
            normalizedHost: String,
            normalizedPattern: String,
            includeApex: Boolean = true
        ): Boolean {
            if (normalizedHost.isEmpty() || normalizedPattern.isEmpty()) return false
            if (normalizedPattern.startsWith("*.")) {
                if (isOverlyBroadWildcard(normalizedPattern)) return false
                val base = normalizedPattern.substring(2)
                if (base.isEmpty()) return false
                if (includeApex && normalizedHost == base) return true
                return normalizedHost.endsWith(".$base") && normalizedHost.length > base.length + 1
            }
            return normalizedHost == normalizedPattern
        }

        fun isIpLiteral(host: String): Boolean =
            canonicalIpv4Regex.matches(host) || (host.contains(':') && isValidIpv6Literal(host))

        fun isObfuscatedIpLiteral(host: String): Boolean {
            val h = host.trim().trimEnd('.')
            if (h.isEmpty() || h.contains(':')) return false
            if (hexOrSingleIntHostRegex.matches(h)) return true
            if (numericOrHexLabelsRegex.matches(h)) {
                val parts = h.split('.')
                if (parts.size != 4) return true
                for (p in parts) {
                    if (p.startsWith("0x", ignoreCase = true)) return true
                    if (p.length > 1 && p.startsWith("0")) return true // octal leading zero
                }
            }
            return false
        }

        private fun isValidIpv6Literal(s: String): Boolean {
            if (!ipv6CharsRegex.matches(s) || !s.contains(':')) return false
            return runCatching { InetAddress.getByName(s) }.isSuccess
        }

        private fun isLocalHostname(host: String): Boolean =
            host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")

        fun isNonPublicAddress(addr: InetAddress): Boolean {
            if (addr.isLoopbackAddress ||
                addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress ||
                addr.isAnyLocalAddress ||
                addr.isMulticastAddress
            ) return true
            val bytes = addr.address
            if (bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                // 0.0.0.0/8, 100.64.0.0/10 (CGNAT), 169.254.0.0/16 (cloud metadata), 192.0.2.0/24 etc.
                if (b0 == 0) return true
                if (b0 == 100 && b1 in 64..127) return true
                if (b0 == 169 && b1 == 254) return true
                if (b0 == 198 && b1 in 18..19) return true
            } else if (bytes.size == 16) {
                val b0 = bytes[0].toInt() and 0xFF
                // Unique local IPv6 fc00::/7
                if ((b0 and 0xFE) == 0xFC) return true
            }
            return false
        }

        private fun splitAuthorityHostAndPort(authority: String): Pair<String, Int?>? {
            if (authority.startsWith('[')) {
                val closeIdx = authority.indexOf(']')
                if (closeIdx <= 1) return null
                val host = authority.substring(0, closeIdx + 1)
                val rest = authority.substring(closeIdx + 1)
                if (rest.isEmpty()) return host to null
                if (!rest.startsWith(':')) return null
                val port = rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return host to port
            }
            val colonIdx = authority.indexOf(':')
            if (colonIdx < 0) return authority to null
            if (authority.indexOf(':', colonIdx + 1) >= 0) return null // unbracketed IPv6 or malformed
            val host = authority.substring(0, colonIdx)
            val portStr = authority.substring(colonIdx + 1)
            val port = portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return host to port
        }
    }
}

/**
 * Process-wide holder for the currently active audit's [ScopeGate].
 * Consulted by PrnvForeground.openUrl() so no model, AI provider, or web page can bypass
 * the scope lock during an active audit.
 */
object ScopeAuditRuntime {
    @Volatile
    private var activeGate: ScopeGate? = null

    fun setActiveGate(gate: ScopeGate?) {
        activeGate = gate
    }

    fun hasActiveGate(): Boolean = activeGate != null

    /** Returns null if allowed (or no audit lock is active); returns a block reason if denied. */
    fun checkNavigationUrl(rawUrl: String): String? {
        val gate = activeGate ?: return null
        return when (val d = gate.checkUrl(rawUrl)) {
            is ScopeGate.Decision.Allowed -> null
            is ScopeGate.Decision.Blocked -> d.reason
        }
    }
}
