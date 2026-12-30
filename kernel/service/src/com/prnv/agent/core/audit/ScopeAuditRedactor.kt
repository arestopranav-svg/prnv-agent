package com.prnv.agent.core.audit

import com.prnv.agent.core.ApiKeyRedactor

/**
 * Redacts cookies, tokens, API keys, secrets, emails, phone numbers, query secret values,
 * userinfo, and custom caller-supplied secret strings BEFORE saving, logging, sending to AI,
 * or exporting reports.
 */
object ScopeAuditRedactor {
    private val headerSecretRegex = Regex(
        """(?im)\b(set-cookie|cookie|authorization|proxy-authorization|x-shopify-access-token|x-api-key|x-auth-token)\s*:\s*[^\r\n]+"""
    )
    private val authSchemeRegex = Regex(
        """(?i)\b(bearer|basic|token)\s+[A-Za-z0-9._\-+/=]{6,}"""
    )
    private val shopifyTokenRegex = Regex("""\bshp(?:at|ca|ss|pa|ui)_[A-Za-z0-9]{12,}\b""")
    private val knownApiTokenRegex = Regex(
        """\b(?:AIza[0-9A-Za-z\-_]{20,}|gsk_[A-Za-z0-9]{16,}|sk-or-v1-[A-Za-z0-9]{16,}|sk-[A-Za-z0-9\-_]{16,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16})\b"""
    )
    private val keyValueSecretRegex = Regex(
        """(?i)\b(api[_-]?key|client[_-]?secret|access[_-]?token|refresh[_-]?token|auth[_-]?token|session[_-]?id|password|passwd|pwd|secret|token|cookie|sid|jwt|otp|cvv|ssn)\s*([:=])\s*(?:"[^"]*"|'[^']*'|[^\s;,&]+)""".trimIndent()
    )
    private val querySecretRegex = Regex(
        """(?i)([?&](?:token|key|api_key|apikey|access_token|secret|password|sig|signature|auth|session|code)=)[^&#\s]+"""
    )
    private val userInfoInUrlRegex = Regex("""(https?://)[^/@\s]+@""", RegexOption.IGNORE_CASE)
    private val emailRegex = Regex("""\b[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}\b""")
    private val phoneRegex = Regex("""(?<!\w)(?:\+?\d{1,3}[\s\-.]?)?(?:\(\d{2,4}\)|\d{2,4})[\s\-.]\d{3,4}[\s\-.]\d{3,4}(?!\w)""")
    private val jwtRegex = Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\b""")
    private val longHexSecretRegex = Regex("""\b[0-9a-fA-F]{32,}\b""")
    private val controlCharRegex = Regex("""[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]""")

    private val piiKeyNames = setOf(
        "email", "e_mail", "email_address", "phone", "mobile", "phone_number",
        "first_name", "last_name", "default_address", "addresses", "billing_address",
        "shipping_address", "ip", "browser_ip", "note", "sms_marketing_consent",
        "tax_exemptions", "customer"
    )

    fun redact(
        raw: String,
        extraSecrets: List<String> = emptyList(),
        maxChars: Int = AuditConstants.MAX_EVIDENCE_CHARS
    ): String {
        if (raw.isEmpty()) return ""
        var s = raw
        for (secret in extraSecrets) {
            val clean = secret.trim()
            if (clean.length >= 4) {
                s = s.replace(clean, "[redacted]")
            }
        }
        s = ApiKeyRedactor.redact(s)
        s = userInfoInUrlRegex.replace(s) { "${it.groupValues[1]}[redacted]@" }
        s = headerSecretRegex.replace(s) { "${it.groupValues[1]}: [redacted]" }
        s = shopifyTokenRegex.replace(s, "[redacted-token]")
        s = knownApiTokenRegex.replace(s, "[redacted-key]")
        s = jwtRegex.replace(s, "[redacted-jwt]")
        s = authSchemeRegex.replace(s) { "${it.groupValues[1]} [redacted]" }
        s = querySecretRegex.replace(s) { "${it.groupValues[1]}[redacted]" }
        s = keyValueSecretRegex.replace(s) { "${it.groupValues[1]}${it.groupValues[2]}[redacted]" }
        s = emailRegex.replace(s, "[redacted-email]")
        s = phoneRegex.replace(s, "[redacted-phone]")
        s = longHexSecretRegex.replace(s, "[redacted-hex]")
        s = controlCharRegex.replace(s, " ")
        s = s.replace(Regex("""[ \t]+"""), " ").trim()
        return if (maxChars > 0 && s.length > maxChars) {
            s.take((maxChars - 3).coerceAtLeast(1)) + "..."
        } else s
    }

    /** Strips query string, fragment, and userinfo from a URL before storing or showing it. */
    fun safeUrlForLog(rawUrl: String): String {
        val noUser = userInfoInUrlRegex.replace(rawUrl.trim()) { "${it.groupValues[1]}[redacted]@" }
        val noQuery = noUser.substringBefore('?').substringBefore('#')
        return redact(noQuery, maxChars = 160)
    }

    /**
     * Detects likely real customer PII in a Shopify JSON payload (e.g., real emails, phone numbers,
     * street addresses) so the engine can immediately halt without storing the payload.
     */
    fun containsCustomerPii(body: String): Boolean {
        if (body.isBlank()) return false
        if (emailRegex.containsMatchIn(body)) return true
        // Ignore empty arrays/nulls; look for non-empty values under customer PII JSON keys.
        for (key in piiKeyNames) {
            if (key == "customer" || key == "addresses" || key == "default_address" ||
                key == "billing_address" || key == "shipping_address"
            ) {
                val objPattern = Regex(""""$key"\s*:\s*\{[^}]{4,}""")
                val arrPattern = Regex(""""$key"\s*:\s*\[\s*\{""")
                if (objPattern.containsMatchIn(body) || arrPattern.containsMatchIn(body)) return true
            } else {
                val valPattern = Regex(""""$key"\s*:\s*"[^"]{2,}"""")
                if (valPattern.containsMatchIn(body)) return true
            }
        }
        return false
    }

    data class SecretPatternHit(
        val patternName: String,
        val redactedPreview: String
    )

    private val jsSecretPatterns: List<Pair<String, Regex>> = listOf(
        "aws_access_key" to Regex("""\bAKIA[0-9A-Z]{16}\b"""),
        "google_api_key" to Regex("""\bAIza[0-9A-Za-z\-_]{20,}\b"""),
        "github_token" to Regex("""\b(?:ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})\b"""),
        "slack_token" to Regex("""\bxox[baprs]-[0-9A-Za-z\-]{10,}\b"""),
        "shopify_token" to Regex("""\bshp(?:at|ca|ss|pa|ui)_[A-Za-z0-9]{12,}\b"""),
        "openai_or_openrouter_key" to Regex("""\bsk-(?:or-v1-)?[A-Za-z0-9\-_]{16,}\b"""),
        "groq_api_key" to Regex("""\bgsk_[A-Za-z0-9]{16,}\b"""),
        "private_key_block" to Regex("""-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----"""),
        "jwt_literal" to Regex("""\beyJ[A-Za-z0-9_\-]{12,}\.[A-Za-z0-9_\-]{12,}\.[A-Za-z0-9_\-]{12,}\b""")
    )

    /**
     * Scans bounded same-origin JS text for likely hardcoded secret patterns.
     * NEVER returns raw matched secret strings — only the pattern name and a redacted marker.
     */
    fun scanJsSecrets(jsContent: String, maxHits: Int = 5): List<SecretPatternHit> {
        if (jsContent.isBlank()) return emptyList()
        val hits = mutableListOf<SecretPatternHit>()
        val seen = mutableSetOf<String>()
        for ((name, regex) in jsSecretPatterns) {
            for (m in regex.findAll(jsContent)) {
                val raw = m.value
                val prefix = raw.take(4)
                val preview = if (name == "private_key_block") "[redacted-pem-header]" else "$prefix***[redacted]"
                val key = "$name:$prefix:${raw.length}"
                if (seen.add(key)) {
                    hits.add(SecretPatternHit(name, preview))
                    if (hits.size >= maxHits) return hits
                }
            }
        }
        return hits
    }

    /** Truncates and redacts a finding before storage, AI review, or export. */
    fun sanitizeFinding(finding: AuditFinding, extraSecrets: List<String> = emptyList()): AuditFinding =
        finding.copy(
            targetDomain = redact(finding.targetDomain, extraSecrets, maxChars = 128),
            checkName = redact(finding.checkName, extraSecrets, maxChars = 80),
            evidence = redact(finding.evidence, extraSecrets, maxChars = AuditConstants.MAX_EVIDENCE_CHARS),
            category = finding.category.take(32),
            falsePositiveNote = redact(finding.falsePositiveNote, extraSecrets, maxChars = 240)
        )
}
