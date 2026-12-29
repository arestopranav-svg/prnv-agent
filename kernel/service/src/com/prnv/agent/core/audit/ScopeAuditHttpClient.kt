package com.prnv.agent.core.audit

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Injectible clock for deterministic unit tests (zero real sleeps). */
interface AuditClock {
    fun nowMs(): Long
    fun sleepMs(ms: Long)
}

object SystemAuditClock : AuditClock {
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun sleepMs(ms: Long) {
        if (ms > 0L) Thread.sleep(ms)
    }
}

data class HttpRequestSpec(
    val method: String = "GET",
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val followRedirects: Boolean = false,
    val maxRedirects: Int = AuditConstants.MAX_REDIRECTS,
    val requireHttps: Boolean = true,
    val maxBodyBytes: Int = AuditConstants.MAX_RESPONSE_PREVIEW_BYTES,
    val timeoutMs: Int = AuditConstants.REQUEST_TIMEOUT_MS
)

data class RawHttpResponse(
    val statusCode: Int,
    val headers: Map<String, List<String>>,
    val body: String = ""
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    fun headerValues(name: String): List<String> =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
}

data class RawTlsInfo(
    val protocol: String,
    val expiresAtMs: Long?,
    val subjectDnsNames: List<String>,
    val commonName: String?,
    val verificationError: String? = null
)

sealed class AuditedHttpOutcome {
    data class Ok(
        val finalUrl: String,
        val statusCode: Int,
        val headers: Map<String, List<String>>,
        val body: String,
        val cookies: List<CookieFlagMeta>,
        val requestsUsed: Int
    ) : AuditedHttpOutcome() {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    }

    data class Blocked(val reason: String, val requestsUsed: Int = 0) : AuditedHttpOutcome()
    data class BudgetExceeded(val reason: String, val requestsUsed: Int) : AuditedHttpOutcome()
    data class Failure(val reason: String, val requestsUsed: Int = 0) : AuditedHttpOutcome()
}

sealed class AuditedTlsOutcome {
    data class Ok(val info: RawTlsInfo, val requestsUsed: Int = 1) : AuditedTlsOutcome()
    data class Blocked(val reason: String) : AuditedTlsOutcome()
    data class BudgetExceeded(val reason: String) : AuditedTlsOutcome()
    data class Failure(val reason: String) : AuditedTlsOutcome()
}

/** Low-level transport boundary so unit tests supply fake responses with zero network. */
interface AuditTransport {
    fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int,
        maxBodyBytes: Int
    ): RawHttpResponse

    fun inspectTls(host: String, port: Int, timeoutMs: Int): RawTlsInfo
}

class RealAuditTransport : AuditTransport {
    override fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int,
        maxBodyBytes: Int
    ): RawHttpResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection)
        try {
            conn.instanceFollowRedirects = false
            conn.requestMethod = method
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.useCaches = false
            conn.setRequestProperty("Connection", "close")
            for ((k, v) in headers) {
                conn.setRequestProperty(k, v)
            }
            if (body != null && method == "POST") {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val headerMap = mutableMapOf<String, List<String>>()
            for ((k, v) in conn.headerFields) {
                if (k != null && v != null) headerMap[k.lowercase(Locale.US)] = v
            }
            val text = if (maxBodyBytes <= 0) {
                ""
            } else {
                val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                stream?.use { readBounded(it, maxBodyBytes) }.orEmpty()
            }
            return RawHttpResponse(code, headerMap, text)
        } finally {
            conn.disconnect()
        }
    }

    override fun inspectTls(host: String, port: Int, timeoutMs: Int): RawTlsInfo {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        var rawSocket: SSLSocket? = null
        try {
            rawSocket = factory.createSocket() as SSLSocket
            rawSocket.soTimeout = timeoutMs
            val params = rawSocket.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            rawSocket.sslParameters = params
            rawSocket.connect(InetSocketAddress(host, port), timeoutMs)
            rawSocket.startHandshake()

            val session = rawSocket.session
            val protocol = session.protocol ?: "unknown"
            val certs = session.peerCertificates
            val leaf = certs.firstOrNull() as? X509Certificate
            val sans = mutableListOf<String>()
            if (leaf != null) {
                try {
                    leaf.subjectAlternativeNames?.forEach { entry ->
                        if (entry.size >= 2 && (entry[0] as? Int) == 2) {
                            (entry[1] as? String)?.let { sans.add(it) }
                        }
                    }
                } catch (_: CertificateParsingException) {
                    // Leave SAN list empty and fall back to CN.
                }
            }
            val cn = leaf?.subjectX500Principal?.name?.let { dn ->
                Regex("""CN=([^,]+)""").find(dn)?.groupValues?.get(1)?.trim()
            }
            return RawTlsInfo(
                protocol = protocol,
                expiresAtMs = leaf?.notAfter?.time,
                subjectDnsNames = sans,
                commonName = cn
            )
        } catch (e: SSLPeerUnverifiedException) {
            return RawTlsInfo("unknown", null, emptyList(), null, verificationError = "hostname mismatch: ${e.message}")
        } catch (e: SSLException) {
            return RawTlsInfo("unknown", null, emptyList(), null, verificationError = e.message ?: "TLS error")
        } finally {
            runCatching { rawSocket?.close() }
        }
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var remaining = maxBytes
        while (remaining > 0) {
            val n = stream.read(buf, 0, minOf(buf.size, remaining))
            if (n <= 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

/**
 * The ONE HTTP/TLS client for all Scope-Audit Engine requests.
 * Enforces ScopeGate on every request + every redirect hop + DNS resolution + TLS handshake,
 * global rate limiting (default 1 req/s), 429 Retry-After obeying, bounded run request budget,
 * custom User-Agent containing platform username, and immediate Set-Cookie value stripping.
 */
class ScopeAuditedHttpClient(
    private val scopeGate: ScopeGate,
    private val profile: ProgramProfile,
    private val transport: AuditTransport = RealAuditTransport(),
    private val clock: AuditClock = SystemAuditClock,
    private val extraSecretsProvider: () -> List<String> = { emptyList() }
) {
    private var lastRequestAtMs: Long = -1L
    private var totalRequestsSent: Int = 0
    private val minIntervalMs: Long = profile.effectiveIntervalMs()
    private val maxBudget: Int = profile.effectiveMaxRequests()
    private val userAgent: String = profile.userAgent()

    @Synchronized
    fun requestsSentCount(): Int = totalRequestsSent

    @Synchronized
    fun remainingBudget(): Int = (maxBudget - totalRequestsSent).coerceAtLeast(0)

    /** Only GET and read-only POST (for GraphQL queries) are permitted. */
    fun execute(spec: HttpRequestSpec): AuditedHttpOutcome {
        val method = spec.method.uppercase(Locale.US)
        if (method != "GET" && method != "POST") {
            return AuditedHttpOutcome.Blocked("Method '$method' is blocked by read-only policy.")
        }

        var currentUrl = spec.url.trim()
        val collectedCookies = mutableListOf<CookieFlagMeta>()
        val seenCookies = mutableSetOf<CookieFlagMeta>()
        var usedHere = 0
        val maxHops = if (spec.followRedirects) spec.maxRedirects.coerceIn(0, AuditConstants.MAX_REDIRECTS) else 0

        for (hop in 0..maxHops) {
            val gateDecision = scopeGate.checkUrl(currentUrl, requireHttps = spec.requireHttps)
            if (gateDecision is ScopeGate.Decision.Blocked) {
                return AuditedHttpOutcome.Blocked(gateDecision.reason, usedHere)
            }
            val allowed = gateDecision as ScopeGate.Decision.Allowed

            // DNS rebinding guard before opening socket
            val dnsBlock = scopeGate.checkResolvedAddresses(allowed.normalizedHost, allowed.isExplicitPrivateIp)
            if (dnsBlock is ScopeGate.Decision.Blocked) {
                return AuditedHttpOutcome.Blocked(dnsBlock.reason, usedHere)
            }

            val headers = LinkedHashMap<String, String>()
            for ((k, v) in spec.headers) {
                if (!k.equals("User-Agent", ignoreCase = true) && !k.equals("Host", ignoreCase = true)) {
                    headers[k] = v
                }
            }
            headers["User-Agent"] = userAgent

            var response: RawHttpResponse? = null
            var lastFailure: String? = null
            for (attempt in 0..AuditConstants.MAX_RATE_LIMIT_RETRIES) {
                if (!consumeBudgetAndPace()) {
                    return AuditedHttpOutcome.BudgetExceeded(
                        "Request budget reached ($maxBudget max requests per run).",
                        usedHere
                    )
                }
                usedHere++
                response = try {
                    transport.execute(
                        method = method,
                        url = currentUrl,
                        headers = headers,
                        body = if (method == "POST") spec.body else null,
                        timeoutMs = spec.timeoutMs,
                        maxBodyBytes = spec.maxBodyBytes
                    )
                } catch (e: Exception) {
                    lastFailure = formatError(e, spec.timeoutMs)
                    break
                }
                if (response.statusCode == 429 && attempt < AuditConstants.MAX_RATE_LIMIT_RETRIES) {
                    val waitMs = parseRetryAfterMs(response.header("Retry-After"))
                        ?: (minIntervalMs * (attempt + 2))
                    clock.sleepMs(waitMs.coerceIn(minIntervalMs, AuditConstants.MAX_RETRY_AFTER_MS))
                    continue
                }
                break
            }

            if (response == null) {
                return AuditedHttpOutcome.Failure(lastFailure ?: "Request failed.", usedHere)
            }

            // Immediately strip raw cookie values and retain only name + flags.
            val rawSetCookies = response.headerValues("Set-Cookie")
            for (meta in parseSetCookieMetadata(rawSetCookies)) {
                if (seenCookies.add(meta)) collectedCookies.add(meta)
            }
            val safeHeaders = response.headers.entries
                .filterNot { it.key.equals("set-cookie", ignoreCase = true) }
                .associate { it.key.lowercase(Locale.US) to it.value }

            val status = response.statusCode
            val isRedirect = status in setOf(301, 302, 303, 307, 308)
            if (!spec.followRedirects || !isRedirect) {
                return AuditedHttpOutcome.Ok(
                    finalUrl = currentUrl,
                    statusCode = status,
                    headers = safeHeaders,
                    body = response.body,
                    cookies = collectedCookies.toList(),
                    requestsUsed = usedHere
                )
            }

            val location = response.header("Location")?.trim().orEmpty()
            if (location.isEmpty()) {
                return AuditedHttpOutcome.Failure("HTTP $status redirect missing Location header.", usedHere)
            }
            if (hop >= maxHops) {
                return AuditedHttpOutcome.Failure(
                    "Exceeded maximum of $maxHops redirects (last HTTP $status).",
                    usedHere
                )
            }
            val (nextUrl, redirectDecision) = scopeGate.checkRedirect(
                currentUrl = currentUrl,
                location = location,
                requireHttps = spec.requireHttps
            )
            if (nextUrl == null || redirectDecision is ScopeGate.Decision.Blocked) {
                val why = (redirectDecision as? ScopeGate.Decision.Blocked)?.reason ?: "Blocked redirect."
                return AuditedHttpOutcome.Blocked("Redirect blocked: $why", usedHere)
            }
            currentUrl = nextUrl
        }
        return AuditedHttpOutcome.Failure("No response received.", usedHere)
    }

    fun inspectTls(rawHost: String, port: Int = 443, timeoutMs: Int = AuditConstants.REQUEST_TIMEOUT_MS): AuditedTlsOutcome {
        val gateDecision = scopeGate.checkHost(rawHost, scheme = "https", port = port)
        if (gateDecision is ScopeGate.Decision.Blocked) {
            return AuditedTlsOutcome.Blocked(gateDecision.reason)
        }
        val allowed = gateDecision as ScopeGate.Decision.Allowed
        val dnsBlock = scopeGate.checkResolvedAddresses(allowed.normalizedHost, allowed.isExplicitPrivateIp)
        if (dnsBlock is ScopeGate.Decision.Blocked) {
            return AuditedTlsOutcome.Blocked(dnsBlock.reason)
        }
        if (!consumeBudgetAndPace()) {
            return AuditedTlsOutcome.BudgetExceeded("Request budget reached ($maxBudget max requests per run).")
        }
        return try {
            val info = transport.inspectTls(allowed.normalizedHost, allowed.port, timeoutMs)
            AuditedTlsOutcome.Ok(info, requestsUsed = 1)
        } catch (e: Exception) {
            AuditedTlsOutcome.Failure(formatError(e, timeoutMs))
        }
    }

    @Synchronized
    private fun consumeBudgetAndPace(): Boolean {
        if (totalRequestsSent >= maxBudget) return false
        val now = clock.nowMs()
        if (lastRequestAtMs >= 0L) {
            val elapsed = now - lastRequestAtMs
            val wait = minIntervalMs - elapsed
            if (wait > 0L) clock.sleepMs(wait)
        }
        lastRequestAtMs = clock.nowMs()
        totalRequestsSent++
        return true
    }

    private fun formatError(e: Exception, timeoutMs: Int): String {
        val raw = when (e) {
            is UnknownHostException -> "DNS lookup failed"
            is SocketTimeoutException -> "Request timed out after ${timeoutMs / 1000}s"
            is SSLException -> "TLS/SSL error (${e.message ?: "handshake failed"})"
            is IOException -> "${e.javaClass.simpleName}: ${e.message ?: "network error"}"
            else -> "${e.javaClass.simpleName}: ${e.message ?: "error"}"
        }
        return ScopeAuditRedactor.redact(raw, extraSecretsProvider(), maxChars = 160)
    }

    companion object {
        fun parseRetryAfterMs(headerValue: String?, nowMs: Long = System.currentTimeMillis()): Long? {
            val raw = headerValue?.trim().orEmpty()
            if (raw.isEmpty()) return null
            raw.toLongOrNull()?.let { seconds ->
                return (seconds.coerceAtLeast(0L) * 1_000L).coerceAtMost(AuditConstants.MAX_RETRY_AFTER_MS)
            }
            return try {
                val targetMs = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli()
                (targetMs - nowMs).coerceIn(0L, AuditConstants.MAX_RETRY_AFTER_MS)
            } catch (_: Exception) {
                null
            }
        }

        /** Extracts ONLY cookie names and Secure/HttpOnly/SameSite booleans; values are discarded. */
        fun parseSetCookieMetadata(setCookieHeaders: List<String>): List<CookieFlagMeta> {
            val out = mutableListOf<CookieFlagMeta>()
            for (rawHeader in setCookieHeaders) {
                val parts = rawHeader.split(';').map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.isEmpty()) continue
                val namePair = parts[0]
                val cookieName = (if ('=' in namePair) namePair.substringBefore('=') else namePair)
                    .trim()
                    .ifEmpty { "<unnamed>" }
                    .take(64)
                val attrs = parts.drop(1).map { it.lowercase(Locale.US) }
                val hasSecure = attrs.any { it == "secure" }
                val hasHttpOnly = attrs.any { it == "httponly" }
                val hasSameSite = attrs.any { it == "samesite" || it.startsWith("samesite=") }
                out.add(CookieFlagMeta(cookieName, hasSecure, hasHttpOnly, hasSameSite))
            }
            return out
        }
    }
}
