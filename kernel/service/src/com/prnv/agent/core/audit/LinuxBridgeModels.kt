package com.prnv.agent.core.audit

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin models, allowlists, HMAC-SHA256 protocol crypto, privacy guards,
 * and setup commands for OLENTU Update 9 ("Linux Bridge").
 *
 * Zero Android dependencies so every rule runs under JVM unit tests.
 */
object LinuxBridgeConstants {
    const val BRIDGE_HOST = "127.0.0.1"
    const val DEFAULT_PORT = 8787
    const val MIN_TOKEN_LENGTH = 32
    const val MAX_REQUEST_BYTES = 16_384
    const val MAX_RESPONSE_BYTES = 32_768
    const val DEFAULT_TIMEOUT_MS = 10_000
    const val MAX_JOB_TIMEOUT_MS = 25_000L
    const val MAX_CLOCK_SKEW_MS = 60_000L
    const val PROTO_PREFIX = "OLENTU_BRIDGE_V1"

    val ALLOWED_HTTP_METHODS = setOf("GET", "HEAD")

    val FIXED_SCOPE_AUDIT_CHECKS = listOf(
        "https_redirect",
        "security_headers",
        "cookie_flags",
        "tls_certificate",
        "cors_policy",
        "server_disclosure",
        "exposed_files",
        "security_txt"
    )
    private val FIXED_SCOPE_AUDIT_CHECK_SET = FIXED_SCOPE_AUDIT_CHECKS.toSet()

    fun isAllowedCheck(name: String): Boolean = name in FIXED_SCOPE_AUDIT_CHECK_SET
}

enum class BridgeJobType(val wireName: String) {
    DNS_LOOKUP("dns_lookup"),
    TLS_CERTIFICATE("tls_certificate"),
    HTTP_HEADERS("http_headers"),
    SCOPE_AUDIT_CHECK("scope_audit_check");

    companion object {
        fun fromWire(raw: String): BridgeJobType? =
            entries.firstOrNull { it.wireName == raw.trim() }
    }
}

data class BridgeJobRequest(
    val jobId: String,
    val jobType: BridgeJobType,
    val target: String,
    val httpMethod: String = "GET",
    val checkName: String = "",
    val scopeSnapshot: List<ScopeEntry>,
    val exclusions: List<String> = emptyList(),
    val redirectApprovedHosts: List<String> = emptyList(),
    val allowedPorts: List<Int> = listOf(80, 443),
    val allowListedPrivateTargets: Boolean = false,
    val userAgent: String,
    val rateLimitMs: Long = AuditConstants.DEFAULT_RATE_LIMIT_MS,
    val maxRequests: Int = 5,
    val expiresAtMs: Long,
    val extraFields: Map<String, String> = emptyMap()
) {
    fun effectiveModuleName(): String = when (jobType) {
        BridgeJobType.SCOPE_AUDIT_CHECK -> checkName.trim().lowercase(Locale.US)
        else -> jobType.wireName
    }

    fun validationErrors(): List<String> {
        val errors = mutableListOf<String>()
        if (extraFields.isNotEmpty()) {
            errors.add("Unknown job field(s) rejected: ${extraFields.keys.sorted().take(3).joinToString(", ")}.")
        }
        if (!JOB_ID_REGEX.matches(jobId)) {
            errors.add("Invalid jobId format.")
        }
        val t = target.trim()
        if (t.isEmpty() || t.length > 300 || ScopeGate.containsDangerousChars(t)) {
            errors.add("Invalid or unsafe target URL.")
        }
        val m = httpMethod.trim().uppercase(Locale.US)
        if (m !in LinuxBridgeConstants.ALLOWED_HTTP_METHODS) {
            errors.add("Only GET or HEAD httpMethod is allowed (got '$m').")
        }
        if (jobType == BridgeJobType.SCOPE_AUDIT_CHECK) {
            if (!LinuxBridgeConstants.isAllowedCheck(checkName.trim())) {
                errors.add("scope_audit_check '$checkName' is not in the fixed allowlist.")
            }
        } else if (checkName.isNotBlank()) {
            errors.add("checkName is only valid for scope_audit_check jobs.")
        }
        if (scopeSnapshot.isEmpty()) {
            errors.add("scopeSnapshot cannot be empty.")
        } else {
            for (e in scopeSnapshot) {
                val norm = ScopeGate.normalizePattern(e.pattern)
                if (norm == null || ScopeGate.isOverlyBroadWildcard(norm)) {
                    errors.add("Invalid or overly broad scope pattern '${e.pattern}'.")
                }
            }
        }
        if (!userAgent.startsWith("OLENTU-ScopeAudit/")) {
            errors.add("User-Agent must start with OLENTU-ScopeAudit/.")
        }
        if (maxRequests < 1 || maxRequests > 40) {
            errors.add("maxRequests must be between 1 and 40.")
        }
        if (allowedPorts.isEmpty() || allowedPorts.any { it !in 1..65535 }) {
            errors.add("allowedPorts must contain valid TCP ports.")
        }
        return errors
    }

    fun toCanonicalJson(): JSONObject {
        val scopeArr = JSONArray(
            scopeSnapshot.map { e ->
                JSONObject()
                    .put("pattern", e.pattern.trim())
                    .put("includeApex", e.includeApex)
            }
        )
        val obj = JSONObject()
            .put("jobId", jobId)
            .put("jobType", jobType.wireName)
            .put("target", target.trim())
            .put("httpMethod", httpMethod.trim().uppercase(Locale.US))
            .put("scopeSnapshot", scopeArr)
            .put("exclusions", JSONArray(exclusions.map { it.trim() }.filter { it.isNotEmpty() }))
            .put("redirectApprovedHosts", JSONArray(redirectApprovedHosts.map { it.trim() }.filter { it.isNotEmpty() }))
            .put("allowedPorts", JSONArray(allowedPorts.distinct()))
            .put("allowListedPrivateTargets", allowListedPrivateTargets)
            .put("userAgent", userAgent.trim().take(140))
            .put("rateLimitMs", rateLimitMs.coerceIn(AuditConstants.MIN_RATE_LIMIT_MS, AuditConstants.MAX_RATE_LIMIT_MS))
            .put("maxRequests", maxRequests.coerceIn(1, 40))
            .put("expiresAtMs", expiresAtMs)
        if (jobType == BridgeJobType.SCOPE_AUDIT_CHECK) {
            obj.put("checkName", checkName.trim())
        }
        extraFields.forEach { (k, v) -> obj.put(k, v) }
        return obj
    }

    companion object {
        private val JOB_ID_REGEX = Regex("""^[A-Za-z0-9._\-]{4,64}$""")

        fun fromProfile(
            jobId: String,
            jobType: BridgeJobType,
            profile: ProgramProfile,
            httpMethod: String = "GET",
            checkName: String = "",
            maxRequests: Int = 5,
            ttlMs: Long = LinuxBridgeConstants.MAX_JOB_TIMEOUT_MS,
            nowMs: Long = System.currentTimeMillis(),
            scopeSubset: List<String>? = null
        ): BridgeJobRequest {
            val scope = if (!scopeSubset.isNullOrEmpty()) {
                scopeSubset.map { ScopeEntry(it.trim(), includeApex = true) }
            } else {
                profile.effectiveScopeEntries()
            }
            return BridgeJobRequest(
                jobId = jobId,
                jobType = jobType,
                target = profile.targetUrl.trim(),
                httpMethod = httpMethod.uppercase(Locale.US),
                checkName = checkName,
                scopeSnapshot = scope,
                exclusions = profile.excludedDomains,
                redirectApprovedHosts = profile.redirectApprovedHosts,
                allowedPorts = profile.allowedPorts.ifEmpty { listOf(80, 443) },
                allowListedPrivateTargets = profile.allowListedPrivateTargets,
                userAgent = profile.userAgent(),
                rateLimitMs = profile.effectiveIntervalMs(),
                maxRequests = maxRequests.coerceIn(1, minOf(40, profile.effectiveMaxRequests())),
                expiresAtMs = nowMs + ttlMs.coerceIn(1_000L, 120_000L)
            )
        }
    }
}

data class BridgeJobResult(
    val jobId: String,
    val status: CheckStatus,
    val evidence: String,
    val error: String = "",
    val durationMs: Long = 0L,
    val requestsUsed: Int = 0
)

data class BridgeHealthStatus(
    val online: Boolean,
    val message: String,
    val version: String = "",
    val checkedAtMs: Long = 0L
)

/**
 * Pure code permission tiering for Linux Bridge jobs.
 * Models, web pages, and the bridge server can NEVER override these tiers.
 * Unknown job types or check names ALWAYS classify as [PermissionTier.CRITICAL].
 */
object BridgePermissionTier {
    fun classify(jobType: BridgeJobType?, checkName: String = ""): PermissionTier = when (jobType) {
        BridgeJobType.DNS_LOOKUP,
        BridgeJobType.TLS_CERTIFICATE,
        BridgeJobType.HTTP_HEADERS -> PermissionTier.NORMAL
        BridgeJobType.SCOPE_AUDIT_CHECK -> {
            val clean = checkName.trim().lowercase(Locale.US)
            if (!LinuxBridgeConstants.isAllowedCheck(clean)) PermissionTier.CRITICAL
            else PermissionTierClassifier.classify(clean, AuditModuleKind.WEB_CHECK)
        }
        null -> PermissionTier.CRITICAL
    }

    fun classifyRaw(rawJobType: String, checkName: String = ""): PermissionTier =
        classify(BridgeJobType.fromWire(rawJobType), checkName)
}

/**
 * Byte-for-byte compatible HMAC-SHA256 challenge-response protocol matching `bridge/olentu_bridge.py`.
 * Never transmits the shared token over loopback.
 */
object BridgeAuthCrypto {
    private val rng = SecureRandom()

    fun randomNonceHex(bytes: Int = 16): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        return buf.toHex()
    }

    fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).toHex()

    fun hmacSha256Hex(token: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(StandardCharsets.UTF_8)).toHex()
    }

    fun constantTimeEquals(expectedHex: String, actualHex: String): Boolean {
        val a = expectedHex.lowercase(Locale.US).toByteArray(StandardCharsets.UTF_8)
        val b = actualHex.lowercase(Locale.US).toByteArray(StandardCharsets.UTF_8)
        return a.isNotEmpty() && MessageDigest.isEqual(a, b)
    }

    fun challengeProofMessage(
        clientNonce: String,
        serverNonce: String,
        timestampMs: Long,
        expiresAtMs: Long
    ): String = "${LinuxBridgeConstants.PROTO_PREFIX}\nCHALLENGE_RESPONSE\n$clientNonce\n$serverNonce\n$timestampMs\n$expiresAtMs"

    fun requestSigMessage(
        clientNonce: String,
        serverNonce: String,
        path: String,
        bodyBytes: ByteArray
    ): String = "${LinuxBridgeConstants.PROTO_PREFIX}\nREQUEST\n$clientNonce\n$serverNonce\n$path\n${sha256Hex(bodyBytes)}"

    fun responseSigMessage(
        clientNonce: String,
        serverNonce: String,
        path: String,
        responseBytes: ByteArray
    ): String = "${LinuxBridgeConstants.PROTO_PREFIX}\nRESPONSE\n$clientNonce\n$serverNonce\n$path\n${sha256Hex(responseBytes)}"

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}

/**
 * In-process guard preventing OLENTU's own Accessibility screen capture / agent loop
 * and `terminal_type` tool from reaching the Linux Bridge token or setup screen.
 */
object BridgePrivacyGuard {
    @Volatile
    private var bridgeSetupVisible: Boolean = false

    fun setBridgeSetupVisible(visible: Boolean) {
        bridgeSetupVisible = visible
    }

    fun isBridgeSetupVisible(): Boolean = bridgeSetupVisible

    private val blockedTokenPatterns = listOf(
        Regex("""(?:^|[/\s"'=:])bridge/\.token(?=$|[\s"'=:;])""", RegexOption.IGNORE_CASE),
        Regex("""\bolentu_bridge\.token\b""", RegexOption.IGNORE_CASE),
        Regex("""\bOLENTU_BRIDGE_TOKEN\b""", RegexOption.IGNORE_CASE),
        Regex("""(?:^|[\s"'=])--token-file(?=$|[\s"'=])""", RegexOption.IGNORE_CASE),
        Regex("""(?:^|[/\s"'=:])\.token(?=$|[\s"'=:;])""", RegexOption.IGNORE_CASE),
        Regex("""\bolentu_bridge\.py\b""", RegexOption.IGNORE_CASE),
        Regex("""\blinux_bridge\b""", RegexOption.IGNORE_CASE),
        Regex("""\bbridge_token_cipher_v1\b""", RegexOption.IGNORE_CASE)
    )

    fun isTokenSensitiveCommand(rawCommand: String): Boolean {
        val cmd = rawCommand.trim()
        if (cmd.isEmpty()) return false
        return blockedTokenPatterns.any { it.containsMatchIn(cmd) }
    }

    fun isBridgeSensitiveLabel(value: CharSequence?): Boolean {
        if (value.isNullOrBlank()) return false
        val lower = value.toString().lowercase(Locale.US)
        return "bridge token" in lower || "olentu_bridge" in lower || "linux bridge token" in lower
    }
}

/**
 * Exact English one-time setup commands for Termux Debian.
 * NEVER includes any token literal or prints secrets into shell history.
 */
object BridgeSetupCommands {
    const val INSTALL = """mkdir -p ~/olentu-bridge && cd ~/olentu-bridge && pkg update -y && pkg install -y python"""

    const val SET_TOKEN_HIDDEN =
        """mkdir -p ~/olentu-bridge && (set +o history 2>/dev/null || true; IFS= read -rs -p "Enter OLENTU bridge token (32+ chars): " T; echo; [ "${'$'}{#T}" -ge 32 ] && (umask 077; printf '%s\n' "${'$'}T" > ~/olentu-bridge/.token) && chmod 600 ~/olentu-bridge/.token && echo "Token saved (chmod 600)." || echo "Token too short (min 32 chars)."; unset T)"""

    fun startCommand(port: Int = LinuxBridgeConstants.DEFAULT_PORT): String {
        val p = port.coerceIn(1024, 65535)
        return "python3 ~/olentu-bridge/olentu_bridge.py --host 127.0.0.1 --port $p --write-pid"
    }

    const val STOP =
        """[ -f ~/olentu-bridge/.olentu_bridge.pid ] && kill "$(cat ~/olentu-bridge/.olentu_bridge.pid)" && echo "Bridge stopped." || echo "No PID file found." """

    const val LIMITATION_NOTE =
        "What the agent block covers: OLENTU refuses terminal_type commands referencing the bridge token/script, " +
            "skips OLENTU's own package during accessibility tree reading, refuses takeScreenshot while this tab is open, " +
            "and sets FLAG_SECURE on this screen. " +
            "What it cannot cover: other apps with root/ADB access, Termux itself if you echo the token there, " +
            "a physical camera, or third-party clipboard managers if you manually copy the token."
}
