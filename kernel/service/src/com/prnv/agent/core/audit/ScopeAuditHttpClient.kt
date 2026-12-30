package com.prnv.agent.core.audit

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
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
    val verificationError: String? = null,
    val cipherSuite: String = "unknown"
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

    /**
     * Headers-only plain HTTP GET (no body read, no redirects) used solely by `https_redirect`
     * so Android's global `usesCleartextTraffic="false"` does not need to be weakened.
     */
    fun rawHttpGetHeadersOnly(
        host: String,
        port: Int,
        path: String,
        headers: Map<String, String>,
        timeoutMs: Int
    ): RawHttpResponse = execute(
        method = "GET",
        url = "http://$host:$port$path",
        headers = headers,
        body = null,
        timeoutMs = timeoutMs,
        maxBodyBytes = 0
    )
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

    override fun rawHttpGetHeadersOnly(
        host: String,
        port: Int,
        path: String,
        headers: Map<String, String>,
        timeoutMs: Int
    ): RawHttpResponse {
        val safeHost = host.replace("\r", "").replace("\n", "").trim()
        val rawPath = path.replace("\r", "").replace("\n", "").ifEmpty { "/" }
        val safePath = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        val hostHeader = if (port == 80) safeHost else "$safeHost:$port"
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value?.replace("\r", "")?.replace("\n", "").orEmpty()
            .ifEmpty { AuditConstants.USER_AGENT_PREFIX }

        val socket = Socket()
        try {
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(safeHost, port), timeoutMs)
            val request = buildString {
                append("GET ").append(safePath).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: ").append(ua).append("\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }
            val out = socket.getOutputStream()
            out.write(request.toByteArray(Charsets.US_ASCII))
            out.flush()

            // Read ONLY headers up to \r\n\r\n (or \n\n), strictly bounded; never read the body.
            val headerBytes = ByteArrayOutputStream()
            val input = socket.getInputStream()
            var state = 0
            while (headerBytes.size() < AuditConstants.MAX_RAW_HTTP_HEADER_BYTES) {
                val b = input.read()
                if (b < 0) break
                headerBytes.write(b)
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    b == '\n'.code -> 4
                    else -> 0
                }
                if (state == 4) break
            }
            return ScopeAuditedHttpClient.parseRawHttpHeadersOnly(headerBytes.toString(Charsets.ISO_8859_1.name()))
        } finally {
            runCatching { socket.close() }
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
            val cipher = session.cipherSuite ?: "unknown"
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
                commonName = cn,
                cipherSuite = cipher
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
 * Update 7 guarantees:
 * - Enforces ScopeGate on every request + every redirect hop + DNS resolution + TLS handshake.
 * - Single shared rate limiter & global 429/Retry-After backoff across ALL parallel workers.
 * - Reserves request budget atomically BEFORE sending (counts redirects & retries).
 * - Enforces optional NightEnvelope window/budget/profileDigest before every send.
 * - Single-flight per-run cache keyed by (method, normalized URL preserving query, relevant headers):
 *   simultaneous identical requests send ONCE; caches 200..599; never caches network failures;
 *   rechecks ScopeGate before following cached redirects.
 * - Strips credentials/cookies/Authorization headers when redirecting to a different host.
 * - Records sanitized [RequestLedgerEntry] items (zero tokens/cookies).
 */
class ScopeAuditedHttpClient(
    private val scopeGate: ScopeGate,
    private val profile: ProgramProfile,
    private val transport: AuditTransport = RealAuditTransport(),
    private val clock: AuditClock = SystemAuditClock,
    private val extraSecretsProvider: () -> List<String> = { emptyList() },
    private val stopFlag: AtomicBoolean = AtomicBoolean(false),
    private val nightEnvelope: NightEnvelope? = null,
    private val waitObserver: ((Boolean) -> Unit)? = null,
    private val preRequestGuard: (() -> String?)? = null,
    private val waitReasonProvider: (() -> String?)? = null,
    private val onRequestReserved: ((Int) -> Unit)? = null,
    private val waitPollMs: Long = 1_000L
) {
    private data class CacheKey(
        val method: String,
        val normalizedUrl: String,
        val relevantHeaders: String,
        val bodyHash: Int
    )

    private data class CachedHttpEntry(
        val statusCode: Int,
        val safeHeaders: Map<String, List<String>>,
        val body: String,
        val cookies: List<CookieFlagMeta>,
        val requestedMaxBodyBytes: Int,
        val mayBeTruncated: Boolean
    )

    private sealed class SingleFlightResult {
        data class Hit(val entry: CachedHttpEntry, val fromCache: Boolean, val requestsUsed: Int) : SingleFlightResult()
        data class BudgetExceeded(val reason: String, val requestsUsed: Int) : SingleFlightResult()
        data class Failure(val reason: String, val requestsUsed: Int) : SingleFlightResult()
    }

    private val rateLock = Any()
    private var lastRequestAtMs: Long = -1L
    private var backoffUntilMs: Long = 0L
    private var totalRequestsSent: Int = 0
    private val minIntervalMs: Long = profile.effectiveIntervalMs()
    private val maxBudget: Int = if (nightEnvelope != null) {
        nightEnvelope.maxRequests.coerceAtMost(profile.effectiveMaxRequests())
    } else {
        profile.effectiveMaxRequests()
    }
    private val userAgent: String = profile.userAgent()

    private val cacheLock = Any()
    private val responseCache = ConcurrentHashMap<CacheKey, CompletableFuture<SingleFlightResult>>()
    private val ledger = mutableListOf<RequestLedgerEntry>()

    fun requestsSentCount(): Int = synchronized(rateLock) { totalRequestsSent }

    fun remainingBudget(): Int = synchronized(rateLock) { (maxBudget - totalRequestsSent).coerceAtLeast(0) }

    fun exportRateLimitSnapshot(): RateLimitSnapshot = synchronized(rateLock) {
        RateLimitSnapshot(lastRequestAtMs = lastRequestAtMs, backoffUntilMs = backoffUntilMs)
    }

    fun importRateLimitSnapshot(snapshot: RateLimitSnapshot?) {
        if (snapshot == null) return
        synchronized(rateLock) {
            if (snapshot.lastRequestAtMs > lastRequestAtMs) lastRequestAtMs = snapshot.lastRequestAtMs
            if (snapshot.backoffUntilMs > backoffUntilMs) backoffUntilMs = snapshot.backoffUntilMs
        }
    }

    fun importInitialBudgetUsed(used: Int) {
        if (used <= 0) return
        synchronized(rateLock) {
            totalRequestsSent = maxOf(totalRequestsSent, used)
        }
    }

    fun exportLedger(): List<RequestLedgerEntry> = synchronized(ledger) { ledger.toList() }

    fun importLedger(entries: List<RequestLedgerEntry>) {
        synchronized(ledger) {
            ledger.clear()
            ledger.addAll(entries.takeLast(AuditConstants.MAX_REQUEST_LEDGER_ENTRIES))
        }
    }

    fun clearCache() {
        synchronized(cacheLock) { responseCache.clear() }
    }

    private fun recordLedger(method: String, url: String, statusCode: Int, cached: Boolean) {
        val entry = RequestLedgerEntry(
            method = method,
            safeUrl = ScopeAuditRedactor.safeUrlForLog(url),
            statusCode = statusCode,
            cached = cached,
            timestampMs = clock.nowMs()
        )
        synchronized(ledger) {
            if (ledger.size >= AuditConstants.MAX_REQUEST_LEDGER_ENTRIES) ledger.removeAt(0)
            ledger.add(entry)
        }
    }

    /** Only GET, OPTIONS, and read-only POST (for GraphQL queries) are permitted. */
    fun execute(
        spec: HttpRequestSpec,
        cancelFlag: AtomicBoolean? = null
    ): AuditedHttpOutcome {
        val method = spec.method.uppercase(Locale.US)
        if (method != "GET" && method != "POST" && method != "OPTIONS") {
            return AuditedHttpOutcome.Blocked("Method '$method' is blocked by read-only policy.")
        }

        var currentUrl = spec.url.trim()
        var currentHeaders = LinkedHashMap<String, String>().apply {
            for ((k, v) in spec.headers) {
                if (!k.equals("User-Agent", ignoreCase = true) && !k.equals("Host", ignoreCase = true)) {
                    this[k] = v
                }
            }
            this["User-Agent"] = userAgent
        }
        var previousHost: String? = null
        val collectedCookies = mutableListOf<CookieFlagMeta>()
        val seenCookies = mutableSetOf<CookieFlagMeta>()
        var usedHere = 0
        val maxHops = if (spec.followRedirects) {
            spec.maxRedirects.coerceIn(0, AuditConstants.MAX_REDIRECT_HOPS_LIMIT)
        } else 0

        for (hop in 0..maxHops) {
            if (isCancelled(cancelFlag)) {
                return AuditedHttpOutcome.Failure("Request cancelled.", usedHere)
            }
            val gateDecision = if (hop == 0) {
                scopeGate.checkUrl(currentUrl, requireHttps = spec.requireHttps)
            } else {
                scopeGate.checkRedirectTarget(currentUrl, requireHttps = spec.requireHttps)
            }
            if (gateDecision is ScopeGate.Decision.Blocked) {
                return AuditedHttpOutcome.Blocked(gateDecision.reason, usedHere)
            }
            val allowed = gateDecision as ScopeGate.Decision.Allowed

            // Never forward credentials, cookies, or auth headers to a different host.
            if (previousHost != null && previousHost != allowed.normalizedHost) {
                currentHeaders = stripCrossHostSensitiveHeaders(currentHeaders)
            }
            previousHost = allowed.normalizedHost

            // DNS rebinding guard before opening socket (or using cached entry).
            val dnsBlock = scopeGate.checkResolvedAddresses(allowed.normalizedHost, allowed.isExplicitPrivateIp)
            if (dnsBlock is ScopeGate.Decision.Blocked) {
                return AuditedHttpOutcome.Blocked(dnsBlock.reason, usedHere)
            }

            // Never send POST bodies to redirect-only or checkout hosts.
            if (allowed.isRedirectOnly && method == "POST") {
                return AuditedHttpOutcome.Blocked("POST is blocked on follow-only host '${allowed.normalizedHost}'.", usedHere)
            }

            val reqKey = CacheKey(
                method = method,
                normalizedUrl = normalizeUrlForCache(currentUrl),
                relevantHeaders = canonicalRelevantHeaders(currentHeaders),
                bodyHash = if (method == "POST") spec.body.orEmpty().hashCode() else 0
            )

            val flightOutcome = fetchSingleFlight(
                key = reqKey,
                method = method,
                url = currentUrl,
                headers = LinkedHashMap(currentHeaders),
                body = if (method == "POST") spec.body else null,
                timeoutMs = spec.timeoutMs,
                maxBodyBytes = spec.maxBodyBytes,
                cancelFlag = cancelFlag
            )
            val entry: CachedHttpEntry
            when (flightOutcome) {
                is SingleFlightResult.BudgetExceeded -> {
                    usedHere += flightOutcome.requestsUsed
                    return AuditedHttpOutcome.BudgetExceeded(flightOutcome.reason, usedHere)
                }
                is SingleFlightResult.Failure -> {
                    usedHere += flightOutcome.requestsUsed
                    return AuditedHttpOutcome.Failure(flightOutcome.reason, usedHere)
                }
                is SingleFlightResult.Hit -> {
                    usedHere += flightOutcome.requestsUsed
                    entry = flightOutcome.entry
                    recordLedger(method, currentUrl, entry.statusCode, cached = flightOutcome.fromCache)
                }
            }

            for (meta in entry.cookies) {
                if (seenCookies.add(meta)) collectedCookies.add(meta)
            }
            val status = entry.statusCode
            val isRedirect = status in setOf(301, 302, 303, 307, 308)
            if (!spec.followRedirects || !isRedirect) {
                return AuditedHttpOutcome.Ok(
                    finalUrl = currentUrl,
                    statusCode = status,
                    headers = entry.safeHeaders,
                    body = entry.body,
                    cookies = collectedCookies.toList(),
                    requestsUsed = usedHere
                )
            }

            val location = entry.safeHeaders.entries
                .firstOrNull { it.key.equals("location", ignoreCase = true) }
                ?.value?.firstOrNull()?.trim().orEmpty()
            if (location.isEmpty()) {
                return AuditedHttpOutcome.Failure("HTTP $status redirect missing Location header.", usedHere)
            }
            if (hop >= maxHops) {
                return AuditedHttpOutcome.Failure(
                    "Exceeded maximum of $maxHops redirects (last HTTP $status).",
                    usedHere
                )
            }
            // Always recheck scope before following a redirect (including cached redirects!).
            val (nextUrl, redirectDecision) = scopeGate.checkRedirect(
                currentUrl = currentUrl,
                location = location,
                requireHttps = spec.requireHttps,
                allowApprovedRedirectHosts = true
            )
            if (nextUrl == null || redirectDecision is ScopeGate.Decision.Blocked) {
                val why = (redirectDecision as? ScopeGate.Decision.Blocked)?.reason ?: "Blocked redirect."
                return AuditedHttpOutcome.Blocked("Redirect blocked: $why", usedHere)
            }
            currentUrl = nextUrl
        }
        return AuditedHttpOutcome.Failure("No response received.", usedHere)
    }

    private fun fetchSingleFlight(
        key: CacheKey,
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int,
        maxBodyBytes: Int,
        cancelFlag: AtomicBoolean?
    ): SingleFlightResult {
        var existing: CompletableFuture<SingleFlightResult>?
        var created: CompletableFuture<SingleFlightResult>? = null
        synchronized(cacheLock) {
            val found = responseCache[key]
            existing = if (found != null && found.isDone) {
                val doneVal = runCatching { found.get() }.getOrNull()
                if (doneVal is SingleFlightResult.Hit && doneVal.entry.mayBeTruncated && maxBodyBytes > doneVal.entry.requestedMaxBodyBytes) {
                    responseCache.remove(key, found)
                    null
                } else {
                    found
                }
            } else {
                found
            }
            if (existing == null) {
                val fresh = CompletableFuture<SingleFlightResult>()
                created = fresh
                responseCache[key] = fresh
            }
        }

        val waitTarget = existing
        if (waitTarget != null) {
            val res = try {
                waitTarget.get()
            } catch (e: Exception) {
                return SingleFlightResult.Failure(formatError(e, timeoutMs), 0)
            }
            return when (res) {
                is SingleFlightResult.Hit -> {
                    if (res.entry.mayBeTruncated && maxBodyBytes > res.entry.requestedMaxBodyBytes) {
                        // Rare race: simultaneous larger request after smaller completed — fetch again.
                        return fetchSingleFlight(key, method, url, headers, body, timeoutMs, maxBodyBytes, cancelFlag)
                    }
                    SingleFlightResult.Hit(res.entry, fromCache = true, requestsUsed = 0)
                }
                else -> res
            }
        }

        val mine = created!!
        var usedHere = 0
        var response: RawHttpResponse? = null
        var lastFailure: String? = null
        var budgetError: String? = null

        for (attempt in 0..AuditConstants.MAX_RATE_LIMIT_RETRIES) {
            val pace = reserveBudgetAndPace(cancelFlag)
            if (pace is PaceResult.Denied) {
                if (pace.isBudgetOrEnvelope) budgetError = pace.reason else lastFailure = pace.reason
                break
            }
            usedHere++
            response = try {
                transport.execute(
                    method = method,
                    url = url,
                    headers = headers,
                    body = body,
                    timeoutMs = timeoutMs,
                    maxBodyBytes = maxBodyBytes
                )
            } catch (e: Exception) {
                lastFailure = formatError(e, timeoutMs)
                break
            }
            if (response.statusCode == 429 && attempt < AuditConstants.MAX_RATE_LIMIT_RETRIES) {
                val retryMs = parseRetryAfterMs(response.header("Retry-After"), clock.nowMs())
                    ?: (minIntervalMs * (attempt + 2))
                val clamped = retryMs.coerceIn(minIntervalMs, AuditConstants.MAX_RETRY_AFTER_MS)
                // Global 429 backoff shared across ALL parallel workers.
                registerGlobalBackoff(clamped)
                continue
            }
            break
        }

        if (budgetError != null) {
            val out = SingleFlightResult.BudgetExceeded(budgetError, usedHere)
            synchronized(cacheLock) { responseCache.remove(key, mine) }
            mine.complete(out)
            return out
        }
        if (response == null) {
            val out = SingleFlightResult.Failure(lastFailure ?: "Request failed.", usedHere)
            // Do NOT cache network failures/timeouts so retries can execute cleanly.
            synchronized(cacheLock) { responseCache.remove(key, mine) }
            mine.complete(out)
            return out
        }

        val rawSetCookies = response.headerValues("Set-Cookie")
        val cookies = parseSetCookieMetadata(rawSetCookies).distinct()
        val safeHeaders = response.headers.entries
            .filterNot { it.key.equals("set-cookie", ignoreCase = true) }
            .associate { it.key.lowercase(Locale.US) to it.value }
        val mayBeTruncated = maxBodyBytes >= 0 && response.body.toByteArray(Charsets.UTF_8).size >= maxBodyBytes && maxBodyBytes < AuditConstants.MAX_HTML_BYTES
        val entry = CachedHttpEntry(
            statusCode = response.statusCode,
            safeHeaders = safeHeaders,
            body = response.body,
            cookies = cookies,
            requestedMaxBodyBytes = maxBodyBytes,
            mayBeTruncated = mayBeTruncated
        )
        val result = SingleFlightResult.Hit(entry, fromCache = false, requestsUsed = usedHere)
        if (response.statusCode in 200..599) {
            mine.complete(result)
        } else {
            synchronized(cacheLock) { responseCache.remove(key, mine) }
            mine.complete(result)
        }
        return result
    }

    /**
     * Headers-only plain HTTP GET used strictly for checking HTTP->HTTPS redirect on the exact
     * ScopeGate-approved host. Enforces ScopeGate, DNS rebinding guard, rate limit, budget,
     * custom User-Agent, zero body read, and NO redirect following.
     */
    fun httpGetHeadersOnly(
        url: String,
        timeoutMs: Int = AuditConstants.REQUEST_TIMEOUT_MS,
        cancelFlag: AtomicBoolean? = null
    ): AuditedHttpOutcome {
        val trimmed = url.trim()
        val gateDecision = scopeGate.checkUrl(trimmed, requireHttps = false)
        if (gateDecision is ScopeGate.Decision.Blocked) {
            return AuditedHttpOutcome.Blocked(gateDecision.reason, 0)
        }
        val allowed = gateDecision as ScopeGate.Decision.Allowed
        if (allowed.scheme != "http") {
            return AuditedHttpOutcome.Blocked("Expected http:// URL for headers-only redirect check.", 0)
        }
        val dnsBlock = scopeGate.checkResolvedAddresses(allowed.normalizedHost, allowed.isExplicitPrivateIp)
        if (dnsBlock is ScopeGate.Decision.Blocked) {
            return AuditedHttpOutcome.Blocked(dnsBlock.reason, 0)
        }
        val path = runCatching {
            val u = URI(trimmed)
            val p = u.rawPath.orEmpty().ifEmpty { "/" }
            val q = u.rawQuery?.let { "?$it" }.orEmpty()
            p + q
        }.getOrDefault("/")
        val pace = reserveBudgetAndPace(cancelFlag)
        if (pace is PaceResult.Denied) {
            return if (pace.isBudgetOrEnvelope) {
                AuditedHttpOutcome.BudgetExceeded(pace.reason, 0)
            } else {
                AuditedHttpOutcome.Failure(pace.reason, 0)
            }
        }
        val response = try {
            transport.rawHttpGetHeadersOnly(
                host = allowed.normalizedHost,
                port = allowed.port,
                path = path,
                headers = mapOf("User-Agent" to userAgent),
                timeoutMs = timeoutMs
            )
        } catch (e: Exception) {
            return AuditedHttpOutcome.Failure(formatError(e, timeoutMs), 1)
        }
        recordLedger("GET", trimmed, response.statusCode, cached = false)
        val safeHeaders = response.headers.entries
            .filterNot { it.key.equals("set-cookie", ignoreCase = true) }
            .associate { it.key.lowercase(Locale.US) to it.value }
        return AuditedHttpOutcome.Ok(
            finalUrl = trimmed,
            statusCode = response.statusCode,
            headers = safeHeaders,
            body = "",
            cookies = emptyList(),
            requestsUsed = 1
        )
    }

    fun inspectTls(
        rawHost: String,
        port: Int = 443,
        timeoutMs: Int = AuditConstants.REQUEST_TIMEOUT_MS,
        cancelFlag: AtomicBoolean? = null
    ): AuditedTlsOutcome {
        val gateDecision = scopeGate.checkHost(rawHost, scheme = "https", port = port)
        if (gateDecision is ScopeGate.Decision.Blocked) {
            return AuditedTlsOutcome.Blocked(gateDecision.reason)
        }
        val allowed = gateDecision as ScopeGate.Decision.Allowed
        val dnsBlock = scopeGate.checkResolvedAddresses(allowed.normalizedHost, allowed.isExplicitPrivateIp)
        if (dnsBlock is ScopeGate.Decision.Blocked) {
            return AuditedTlsOutcome.Blocked(dnsBlock.reason)
        }
        val pace = reserveBudgetAndPace(cancelFlag)
        if (pace is PaceResult.Denied) {
            return if (pace.isBudgetOrEnvelope) {
                AuditedTlsOutcome.BudgetExceeded(pace.reason)
            } else {
                AuditedTlsOutcome.Failure(pace.reason)
            }
        }
        return try {
            val info = transport.inspectTls(allowed.normalizedHost, allowed.port, timeoutMs)
            recordLedger("TLS", "https://${allowed.normalizedHost}:${allowed.port}", 200, cached = false)
            AuditedTlsOutcome.Ok(info, requestsUsed = 1)
        } catch (e: Exception) {
            AuditedTlsOutcome.Failure(formatError(e, timeoutMs))
        }
    }

    private sealed class PaceResult {
        data object Granted : PaceResult()
        data class Denied(val reason: String, val isBudgetOrEnvelope: Boolean) : PaceResult()
    }

    private fun isCancelled(cancelFlag: AtomicBoolean?): Boolean =
        stopFlag.get() || (cancelFlag?.get() == true)

    private fun registerGlobalBackoff(waitMs: Long) {
        synchronized(rateLock) {
            val candidate = clock.nowMs() + waitMs
            if (candidate > backoffUntilMs) backoffUntilMs = candidate
        }
    }

    /**
     * Atomically checks stop flag, Night Envelope window/digest, and reserves request budget
     * BEFORE sending, while pacing all parallel workers through one rate limiter + 429 backoff.
     */
    private fun reserveBudgetAndPace(cancelFlag: AtomicBoolean?): PaceResult {
        var enteredWait = false
        try {
            while (true) {
                if (isCancelled(cancelFlag)) {
                    return PaceResult.Denied("Request cancelled.", isBudgetOrEnvelope = false)
                }
                val hardBlock = preRequestGuard?.invoke()
                if (hardBlock != null) {
                    return PaceResult.Denied(hardBlock, isBudgetOrEnvelope = true)
                }
                // Check window/budget before waiting on external pause (network/battery) so waits ALWAYS end at endTimeMs.
                synchronized(rateLock) {
                    val nowCheck = clock.nowMs()
                    if (nightEnvelope != null) {
                        val envCheck = NightEnvelopeValidator.validate(nightEnvelope, profile, nowCheck, totalRequestsSent)
                        if (envCheck is NightEnvelopeValidator.ValidationResult.Invalid) {
                            return PaceResult.Denied(envCheck.reason, isBudgetOrEnvelope = true)
                        }
                    }
                    if (totalRequestsSent >= maxBudget) {
                        return PaceResult.Denied("Request budget reached ($maxBudget max requests per run).", isBudgetOrEnvelope = true)
                    }
                }
                val pauseReason = waitReasonProvider?.invoke()
                if (pauseReason != null) {
                    if (!enteredWait) {
                        enteredWait = true
                        waitObserver?.invoke(true)
                    }
                    val poll = waitPollMs.coerceIn(50L, NightDutyConstants.NETWORK_RETRY_POLL_MS)
                    val capped = if (nightEnvelope != null) {
                        minOf(poll, (nightEnvelope.endTimeMs - clock.nowMs()).coerceAtLeast(0L))
                    } else poll
                    if (capped > 0L) clock.sleepMs(capped)
                    continue
                }
                val sleepNeeded: Long
                val reservedCount: Int
                synchronized(rateLock) {
                    val now = clock.nowMs()
                    if (nightEnvelope != null) {
                        val envCheck = NightEnvelopeValidator.validate(nightEnvelope, profile, now, totalRequestsSent)
                        if (envCheck is NightEnvelopeValidator.ValidationResult.Invalid) {
                            return PaceResult.Denied(envCheck.reason, isBudgetOrEnvelope = true)
                        }
                    }
                    if (totalRequestsSent >= maxBudget) {
                        return PaceResult.Denied("Request budget reached ($maxBudget max requests per run).", isBudgetOrEnvelope = true)
                    }
                    val nextRateMs = if (lastRequestAtMs >= 0L) lastRequestAtMs + minIntervalMs else now
                    val earliest = maxOf(nextRateMs, backoffUntilMs)
                    if (now < earliest) {
                        sleepNeeded = earliest - now
                        reservedCount = -1
                    } else {
                        lastRequestAtMs = now
                        totalRequestsSent++
                        reservedCount = totalRequestsSent
                        sleepNeeded = -1L
                    }
                }
                if (reservedCount > 0) {
                    // Persist reserved request count BEFORE sending so crashes count in-flight requests as used.
                    onRequestReserved?.invoke(reservedCount)
                    return PaceResult.Granted
                }
                if (!enteredWait) {
                    enteredWait = true
                    waitObserver?.invoke(true)
                }
                val cappedSleep = if (nightEnvelope != null) {
                    val leftToEnd = (nightEnvelope.endTimeMs - clock.nowMs()).coerceAtLeast(0L)
                    if (leftToEnd == 0L) {
                        return PaceResult.Denied("Night Envelope has expired (outside time window).", isBudgetOrEnvelope = true)
                    }
                    minOf(sleepNeeded, leftToEnd)
                } else {
                    sleepNeeded
                }
                clock.sleepMs(cappedSleep)
            }
        } finally {
            if (enteredWait) {
                waitObserver?.invoke(false)
            }
        }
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
        private val crossHostSensitiveHeaders = setOf(
            "authorization",
            "proxy-authorization",
            "cookie",
            "x-shopify-access-token",
            "x-api-key",
            "x-auth-token"
        )

        private val cacheRelevantHeaders = setOf(
            "origin",
            "accept",
            "authorization",
            "x-shopify-access-token",
            "content-type"
        )

        fun stripCrossHostSensitiveHeaders(headers: Map<String, String>): LinkedHashMap<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((k, v) in headers) {
                if (k.lowercase(Locale.US) !in crossHostSensitiveHeaders) {
                    out[k] = v
                }
            }
            return out
        }

        fun normalizeUrlForCache(rawUrl: String): String = runCatching {
            val uri = URI(rawUrl.trim())
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            val host = ScopeGate.normalizeHostname(uri.host.orEmpty()) ?: uri.host?.lowercase(Locale.US).orEmpty()
            val defaultPort = if (scheme == "https") 443 else 80
            val portSuffix = if (uri.port != -1 && uri.port != defaultPort) ":${uri.port}" else ""
            val path = uri.rawPath.orEmpty().ifEmpty { "/" }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            "$scheme://$host$portSuffix$path$query"
        }.getOrElse { rawUrl.trim() }

        private fun canonicalRelevantHeaders(headers: Map<String, String>): String =
            headers.entries
                .filter { it.key.lowercase(Locale.US) in cacheRelevantHeaders }
                .map { "${it.key.lowercase(Locale.US)}=${it.value.trim()}" }
                .sorted()
                .joinToString("&")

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

        /** Parses an HTTP status line + header block without touching any response body. */
        internal fun parseRawHttpHeadersOnly(rawHeaderBlock: String): RawHttpResponse {
            val lines = rawHeaderBlock.replace("\r\n", "\n").split('\n')
            val statusLine = lines.firstOrNull()?.trim().orEmpty()
            val statusCode = Regex("""^HTTP/\d(?:\.\d)?\s+(\d{3})\b""")
                .find(statusLine)?.groupValues?.get(1)?.toIntOrNull()
                ?: throw IOException("Invalid HTTP status line")
            val headers = LinkedHashMap<String, MutableList<String>>()
            for (line in lines.drop(1)) {
                if (line.isBlank()) break
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val key = line.substring(0, colon).trim().lowercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                if (key == "set-cookie") continue
                headers.getOrPut(key) { mutableListOf() }.add(value)
            }
            return RawHttpResponse(statusCode, headers, body = "")
        }
    }
}
