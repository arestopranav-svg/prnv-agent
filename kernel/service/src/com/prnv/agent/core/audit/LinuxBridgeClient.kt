package com.prnv.agent.core.audit

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Low-level loopback HTTP transport boundary so unit tests inject a fake bridge with zero sockets. */
interface BridgeHttpTransport {
    data class Response(
        val statusCode: Int,
        val headers: Map<String, String>,
        val bodyBytes: ByteArray
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    fun postJson(
        port: Int,
        path: String,
        bodyBytes: ByteArray,
        headers: Map<String, String>,
        timeoutMs: Int,
        stopFlag: AtomicBoolean? = null
    ): Response
}

/**
 * Real loopback-only HTTP transport strictly locked to `http://127.0.0.1:<port>/v1/...`.
 * Refuses any non-loopback host or non-/v1/ path, disables redirects, bounds body size,
 * and disconnects immediately on cancel/timeout.
 */
class LoopbackBridgeTransport : BridgeHttpTransport {
    override fun postJson(
        port: Int,
        path: String,
        bodyBytes: ByteArray,
        headers: Map<String, String>,
        timeoutMs: Int,
        stopFlag: AtomicBoolean?
    ): BridgeHttpTransport.Response {
        require(port in 1024..65535) { "Invalid loopback port." }
        require(path in ALLOWED_PATHS) { "Blocked bridge endpoint path." }
        require(bodyBytes.size <= LinuxBridgeConstants.MAX_REQUEST_BYTES) { "Bridge request body too large." }
        if (stopFlag?.get() == true) throw IOException("Cancelled before connecting.")

        val url = URL("http://${LinuxBridgeConstants.BRIDGE_HOST}:$port$path")
        val conn = (url.openConnection() as HttpURLConnection)
        try {
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.connectTimeout = timeoutMs.coerceIn(500, LinuxBridgeConstants.MAX_JOB_TIMEOUT_MS.toInt())
            conn.readTimeout = timeoutMs.coerceIn(500, LinuxBridgeConstants.MAX_JOB_TIMEOUT_MS.toInt())
            conn.useCaches = false
            conn.doOutput = true
            conn.setRequestProperty("Host", "${LinuxBridgeConstants.BRIDGE_HOST}:$port")
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Connection", "close")
            conn.setRequestProperty("Content-Length", bodyBytes.size.toString())
            headers.forEach { (k, v) ->
                if (!k.equals("Host", ignoreCase = true) && !k.equals("Origin", ignoreCase = true)) {
                    conn.setRequestProperty(k, v)
                }
            }
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            val hdrs = LinkedHashMap<String, String>()
            conn.headerFields.forEach { (k, v) ->
                if (k != null && !v.isNullOrEmpty()) hdrs[k.lowercase(Locale.US)] = v.first()
            }
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val out = ByteArrayOutputStream()
            stream?.use { inp ->
                val buf = ByteArray(1024)
                while (out.size() < LinuxBridgeConstants.MAX_RESPONSE_BYTES + 1) {
                    if (stopFlag?.get() == true) throw IOException("Cancelled while reading.")
                    val n = inp.read(buf, 0, minOf(buf.size, LinuxBridgeConstants.MAX_RESPONSE_BYTES + 1 - out.size()))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            if (out.size() > LinuxBridgeConstants.MAX_RESPONSE_BYTES) {
                throw IOException("Bridge response exceeded maximum size.")
            }
            return BridgeHttpTransport.Response(code, hdrs, out.toByteArray())
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private val ALLOWED_PATHS = setOf("/v1/challenge", "/v1/health", "/v1/job", "/v1/cancel")
    }
}

/** Shared atomic budget counter so bridge jobs and engine requests share one hard cap. */
class BridgeBudgetTracker(
    private val maxRequests: Int,
    initialUsed: Int = 0
) {
    private val used = AtomicInteger(initialUsed.coerceAtLeast(0))

    fun usedCount(): Int = used.get()
    fun remaining(): Int = (maxRequests - used.get()).coerceAtLeast(0)

    fun reserve(count: Int): Boolean {
        if (count <= 0) return false
        while (true) {
            val cur = used.get()
            if (cur + count > maxRequests) return false
            if (used.compareAndSet(cur, cur + count)) return true
        }
    }

    /** Refunds unused portion ONLY when the bridge returned a verified signed response with exact count. */
    fun reconcileVerifiedUsage(reserved: Int, actualUsed: Int) {
        val refund = (reserved - actualUsed).coerceAtLeast(0)
        if (refund > 0) {
            used.updateAndGet { (it - refund).coerceAtLeast(0) }
        }
    }
}

/**
 * Authenticated, scope-locked client for OLENTU's Termux Debian loopback bridge.
 *
 * Guarantees:
 * - Never sends the shared token on the wire (bidirectional HMAC-SHA256 challenge-response).
 * - Rejects impostor servers (verifies challenge `serverProof` BEFORE sending job AND
 *   verifies `X-Olentu-Response-Signature` BEFORE trusting any response).
 * - Enforces allowlist, scope gate, DNS rebinding guard, Night Envelope, code-only tier,
 *   rate limit, and budget BEFORE sending.
 * - Redacts tokens (including the bridge token itself), secrets, cookies, and emails before returning.
 * - Any offline/timeout/bad-JSON/auth/bridge error returns [CheckStatus.INCONCLUSIVE] — never SAFE.
 */
class LinuxBridgeClient(
    private val port: Int = LinuxBridgeConstants.DEFAULT_PORT,
    private val tokenProvider: () -> String?,
    private val transport: BridgeHttpTransport = LoopbackBridgeTransport(),
    private val clock: AuditClock = SystemAuditClock,
    private val nonceGenerator: () -> String = { BridgeAuthCrypto.randomNonceHex(16) }
) {
    private data class SignedCallResult(
        val ok: Boolean,
        val statusCode: Int = 0,
        val bodyText: String = "",
        val error: String = "",
        val authFailed: Boolean = false,
        val mayHaveSent: Boolean = false
    )

    private fun redactSafe(raw: String, token: String?, maxChars: Int = AuditConstants.MAX_EVIDENCE_CHARS): String {
        val secrets = if (!token.isNullOrBlank()) listOf(token) else emptyList()
        return ScopeAuditRedactor.redact(raw, extraSecrets = secrets, maxChars = maxChars)
    }

    fun checkHealth(
        timeoutMs: Int = LinuxBridgeConstants.DEFAULT_TIMEOUT_MS,
        stopFlag: AtomicBoolean? = null
    ): BridgeHealthStatus {
        val now = clock.nowMs()
        val token = tokenProvider()?.trim().orEmpty()
        if (token.length < LinuxBridgeConstants.MIN_TOKEN_LENGTH) {
            return BridgeHealthStatus(false, "Bridge token not configured (minimum 32 chars).", checkedAtMs = now)
        }
        val payloadBytes = """{"ping":"ok"}""".toByteArray(StandardCharsets.UTF_8)
        val res = performSignedCall("/v1/health", payloadBytes, token, timeoutMs, stopFlag)
        if (!res.ok) {
            return BridgeHealthStatus(false, redactSafe(res.error, token, 180), checkedAtMs = clock.nowMs())
        }
        val parsed = runCatching { JSONObject(res.bodyText) }.getOrNull()
            ?: return BridgeHealthStatus(false, "Bridge returned invalid health JSON.", checkedAtMs = clock.nowMs())
        if (!parsed.optBoolean("ok", false)) {
            return BridgeHealthStatus(false, "Bridge health reported not ready.", checkedAtMs = clock.nowMs())
        }
        val ver = redactSafe(parsed.optString("version", ""), token, 32)
        return BridgeHealthStatus(true, "Linux bridge online (HMAC verified).", version = ver, checkedAtMs = clock.nowMs())
    }

    fun cancelJobBestEffort(
        jobId: String,
        timeoutMs: Int = 2_000,
        stopFlag: AtomicBoolean? = null
    ): Boolean {
        val token = tokenProvider()?.trim().orEmpty()
        if (token.length < LinuxBridgeConstants.MIN_TOKEN_LENGTH) return false
        val body = JSONObject().put("jobId", jobId).toString().toByteArray(StandardCharsets.UTF_8)
        return performSignedCall("/v1/cancel", body, token, timeoutMs, stopFlag).ok
    }

    /**
     * Full policy-guarded bridge job execution for both Manual runs and Night Duty.
     * - Manual mode: ALWAYS requires explicit user approval per module.
     * - Night Duty: NORMAL runs inside envelope, MAJOR requires Boss approval (with post-reply recheck),
     *   CRITICAL/unknown are queued to Morning Queue and NEVER sent.
     */
    fun executeJob(
        request: BridgeJobRequest,
        profile: ProgramProfile,
        scopeGate: ScopeGate,
        budgetTracker: BridgeBudgetTracker,
        runMode: RunMode = RunMode.MANUAL,
        nightEnvelope: NightEnvelope? = null,
        approvalPrompt: ((ApprovalRequest) -> ApprovalDecision?)? = null,
        majorEvaluator: ((PlanEntry, ProgramProfile) -> MajorDecisionResult)? = null,
        onMorningQueueAdd: ((MorningQueueItem) -> Unit)? = null,
        stopFlag: AtomicBoolean = AtomicBoolean(false),
        timeoutMs: Int = LinuxBridgeConstants.MAX_JOB_TIMEOUT_MS.toInt(),
        rateLimitCheck: (() -> Long)? = null
    ): BridgeJobResult {
        val startedMs = clock.nowMs()
        val token = tokenProvider()?.trim().orEmpty()

        fun fail(reason: String, used: Int = 0): BridgeJobResult = BridgeJobResult(
            jobId = request.jobId,
            status = CheckStatus.INCONCLUSIVE,
            evidence = "",
            error = redactSafe(reason, token, 240),
            durationMs = (clock.nowMs() - startedMs).coerceAtLeast(0L),
            requestsUsed = used
        )

        if (stopFlag.get()) return fail("Stopped by user.")
        if (token.length < LinuxBridgeConstants.MIN_TOKEN_LENGTH) {
            return fail("Bridge token not configured (minimum 32 chars).")
        }

        // 1. Strict allowlist & typed schema validation.
        val valErrors = request.validationErrors()
        if (valErrors.isNotEmpty()) {
            return fail("Job rejected by allowlist: ${valErrors.joinToString(" ")}")
        }
        if (request.expiresAtMs <= clock.nowMs()) {
            return fail("Bridge job has already expired.")
        }

        // 2. Scope lock & DNS rebinding check before sending.
        val reqHttps = request.jobType != BridgeJobType.DNS_LOOKUP &&
            !(request.jobType == BridgeJobType.SCOPE_AUDIT_CHECK && request.checkName == "https_redirect")
        val gateDecision = scopeGate.checkUrl(request.target, requireHttps = reqHttps)
        if (gateDecision is ScopeGate.Decision.Blocked) {
            return fail("Blocked by scope gate: ${gateDecision.reason}")
        }
        val allowed = gateDecision as ScopeGate.Decision.Allowed
        val dnsBlock = scopeGate.checkResolvedAddresses(allowed.normalizedHost, allowed.isExplicitPrivateIp)
        if (dnsBlock is ScopeGate.Decision.Blocked) {
            return fail("Blocked by DNS rebinding guard: ${dnsBlock.reason}")
        }

        // 3. Night Envelope validation before tier/boss/send.
        if (runMode == RunMode.NIGHT_ENVELOPE) {
            val envCheck = NightEnvelopeValidator.validate(nightEnvelope, profile, clock.nowMs(), budgetTracker.usedCount())
            if (envCheck is NightEnvelopeValidator.ValidationResult.Invalid) {
                return fail("Night Envelope blocked: ${envCheck.reason}")
            }
        }

        // 4. Code-only permission tiering & approval flow.
        val tier = BridgePermissionTier.classify(request.jobType, request.checkName)
        val planEntry = PlanEntry(
            id = request.jobId,
            module = "bridge:${request.effectiveModuleName()}",
            kind = AuditModuleKind.WEB_CHECK,
            target = allowed.normalizedHost,
            requestTypes = listOf("${request.httpMethod} via Linux Bridge"),
            estimatedRequestCount = request.maxRequests,
            risky = tier != PermissionTier.NORMAL,
            reason = "Read-only Termux Debian bridge check",
            tier = tier
        )
        if (runMode == RunMode.MANUAL) {
            val dec = approvalPrompt?.invoke(ApprovalRequest(planEntry, 1, 1, profile.profileDigest(), tier))
            if (dec != ApprovalDecision.APPROVED) {
                return fail("Declined by user (manual approval required for each module).")
            }
        } else {
            when (tier) {
                PermissionTier.NORMAL -> Unit // Allowed inside validated Night Envelope.
                PermissionTier.MAJOR -> {
                    val eval = majorEvaluator?.invoke(planEntry, profile)
                        ?: MajorDecisionResult(MajorDecisionKind.DENY_FINAL, "No Boss configured for MAJOR bridge job.")
                    when (eval.kind) {
                        MajorDecisionKind.APPROVE -> {
                            // Recheck stop, scope, envelope, expiry, and budget AFTER boss reply.
                            if (stopFlag.get()) return fail("Stopped by user.")
                            val reScope = scopeGate.checkUrl(request.target, requireHttps = reqHttps)
                            if (reScope is ScopeGate.Decision.Blocked) {
                                return fail("Scope recheck blocked after boss approval: ${reScope.reason}")
                            }
                            val reEnv = NightEnvelopeValidator.validate(nightEnvelope, profile, clock.nowMs(), budgetTracker.usedCount())
                            if (reEnv is NightEnvelopeValidator.ValidationResult.Invalid) {
                                return fail("Night Envelope blocked after boss approval: ${reEnv.reason}")
                            }
                        }
                        MajorDecisionKind.DENY_FINAL -> {
                            val why = "Queued for morning review (MAJOR bridge job denied by boss: ${eval.reason})."
                            onMorningQueueAdd?.invoke(
                                MorningQueueItem(
                                    id = "mq_${request.jobId.take(12)}",
                                    programName = profile.programName,
                                    profileDigest = profile.profileDigest(),
                                    module = planEntry.module,
                                    target = allowed.normalizedHost,
                                    tier = tier,
                                    reason = redactSafe(why, token, 240),
                                    createdAtMs = clock.nowMs()
                                )
                            )
                            return fail(why)
                        }
                        MajorDecisionKind.UNAVAILABLE -> {
                            return fail("Held MAJOR bridge job (Boss unavailable: ${eval.reason}).")
                        }
                    }
                }
                PermissionTier.CRITICAL -> {
                    val why = "Queued for morning review (CRITICAL/unknown bridge job is never sent at night)."
                    onMorningQueueAdd?.invoke(
                        MorningQueueItem(
                            id = "mq_${request.jobId.take(12)}",
                            programName = profile.programName,
                            profileDigest = profile.profileDigest(),
                            module = planEntry.module,
                            target = allowed.normalizedHost,
                            tier = tier,
                            reason = redactSafe(why, token, 240),
                            createdAtMs = clock.nowMs()
                        )
                    )
                    return fail(why)
                }
            }
        }

        // 5. Rate-limit spacing & atomic budget reservation before sending.
        val waitMs = rateLimitCheck?.invoke() ?: 0L
        if (waitMs > 0L) {
            if (stopFlag.get()) return fail("Stopped by user.")
            clock.sleepMs(waitMs.coerceAtMost(AuditConstants.MAX_RATE_LIMIT_MS))
        }
        if (stopFlag.get()) return fail("Stopped by user.")
        if (request.expiresAtMs <= clock.nowMs()) {
            return fail("Bridge job expired while waiting for rate limit.")
        }
        val reserveCount = if (request.jobType == BridgeJobType.DNS_LOOKUP) 1 else request.maxRequests
        if (!budgetTracker.reserve(reserveCount)) {
            return fail("Shared request budget reached (cannot reserve $reserveCount request(s); ${budgetTracker.remaining()} left).")
        }

        // 6. Execute signed job request.
        val bodyBytes = request.toCanonicalJson().toString().toByteArray(StandardCharsets.UTF_8)
        val call = performSignedCall("/v1/job", bodyBytes, token, timeoutMs, stopFlag)
        if (!call.ok) {
            if (call.mayHaveSent && (stopFlag.get() || call.error.contains("timed out", ignoreCase = true))) {
                cancelJobBestEffort(request.jobId, timeoutMs = 1_500)
            }
            // If request may have been sent, KEEP reserved budget (do NOT refund or auto-rerun!).
            val counted = if (call.mayHaveSent) reserveCount else {
                budgetTracker.reconcileVerifiedUsage(reserveCount, 0)
                0
            }
            return fail(call.error, used = counted)
        }

        // 7. Strict JSON response parsing & redaction (treat bridge output as untrusted data).
        val parsed = runCatching { JSONObject(call.bodyText) }.getOrNull()
        if (parsed == null) {
            // Signed response was corrupt/non-JSON — keep reserved budget and mark INCONCLUSIVE.
            return fail("Bridge returned invalid JSON result.", used = reserveCount)
        }
        if (parsed.has("error") && !parsed.has("status")) {
            val errMsg = parsed.optString("error", "Bridge rejected job.")
            budgetTracker.reconcileVerifiedUsage(reserveCount, 0)
            return fail("Bridge error: $errMsg", used = 0)
        }
        val replyJobId = parsed.optString("jobId", "")
        if (replyJobId != request.jobId) {
            return fail("Bridge jobId mismatch in response.", used = reserveCount)
        }
        val rawStatus = parsed.optString("status", "").trim().uppercase(Locale.US)
        val status = runCatching { CheckStatus.valueOf(rawStatus) }.getOrNull()
            ?: return fail("Bridge returned unknown status '$rawStatus'.", used = reserveCount)
        val reportedUsed = parsed.optInt("requestsUsed", reserveCount).coerceIn(0, reserveCount)
        budgetTracker.reconcileVerifiedUsage(reserveCount, reportedUsed)
        val safeEvidence = redactSafe(parsed.optString("evidence", ""), token, AuditConstants.MAX_EVIDENCE_CHARS)
        val safeError = redactSafe(parsed.optString("error", ""), token, 240)
        val duration = parsed.optLong("durationMs", (clock.nowMs() - startedMs).coerceAtLeast(0L)).coerceAtLeast(0L)
        return BridgeJobResult(
            jobId = replyJobId,
            status = status,
            evidence = safeEvidence,
            error = safeError,
            durationMs = duration,
            requestsUsed = reportedUsed
        )
    }

    private fun performSignedCall(
        path: String,
        bodyBytes: ByteArray,
        token: String,
        timeoutMs: Int,
        stopFlag: AtomicBoolean?
    ): SignedCallResult {
        if (stopFlag?.get() == true) {
            return SignedCallResult(false, error = "Stopped by user.")
        }
        // Step 1: Challenge
        val clientNonce = nonceGenerator()
        val ts = clock.nowMs()
        val chBody = JSONObject()
            .put("clientNonce", clientNonce)
            .put("timestampMs", ts)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        val chResp = try {
            transport.postJson(
                port = port,
                path = "/v1/challenge",
                bodyBytes = chBody,
                headers = emptyMap(),
                timeoutMs = timeoutMs,
                stopFlag = stopFlag
            )
        } catch (e: SocketTimeoutException) {
            return SignedCallResult(false, error = "Bridge challenge timed out.")
        } catch (e: Exception) {
            return SignedCallResult(false, error = "Bridge offline or unreachable (${e.javaClass.simpleName}).")
        }

        if (chResp.statusCode != 200) {
            return SignedCallResult(
                false,
                statusCode = chResp.statusCode,
                error = "Bridge challenge rejected (HTTP ${chResp.statusCode}).",
                authFailed = chResp.statusCode == 401
            )
        }
        val chJson = runCatching { JSONObject(String(chResp.bodyBytes, StandardCharsets.UTF_8)) }.getOrNull()
            ?: return SignedCallResult(false, error = "Bridge returned invalid challenge JSON.")
        val serverNonce = chJson.optString("serverNonce", "")
        val expiresAtMs = chJson.optLong("expiresAtMs", 0L)
        val serverProof = chJson.optString("serverProof", "")
        if (serverNonce.isEmpty() || expiresAtMs <= clock.nowMs() || serverProof.isEmpty()) {
            return SignedCallResult(false, error = "Bridge challenge missing fields or expired.", authFailed = true)
        }
        val expectedProof = BridgeAuthCrypto.hmacSha256Hex(
            token,
            BridgeAuthCrypto.challengeProofMessage(clientNonce, serverNonce, ts, expiresAtMs)
        )
        // Reject impostor servers BEFORE sending any job or signing payload!
        if (!BridgeAuthCrypto.constantTimeEquals(expectedProof, serverProof)) {
            return SignedCallResult(
                false,
                error = "Impostor server rejected (challenge HMAC mismatch).",
                authFailed = true
            )
        }

        // Step 2: Signed request
        if (stopFlag?.get() == true) {
            return SignedCallResult(false, error = "Stopped by user.")
        }
        val sig = BridgeAuthCrypto.hmacSha256Hex(
            token,
            BridgeAuthCrypto.requestSigMessage(clientNonce, serverNonce, path, bodyBytes)
        )
        val reqResp = try {
            transport.postJson(
                port = port,
                path = path,
                bodyBytes = bodyBytes,
                headers = mapOf(
                    "X-Olentu-Client-Nonce" to clientNonce,
                    "X-Olentu-Server-Nonce" to serverNonce,
                    "X-Olentu-Signature" to sig
                ),
                timeoutMs = timeoutMs,
                stopFlag = stopFlag
            )
        } catch (e: SocketTimeoutException) {
            return SignedCallResult(false, error = "Bridge request timed out.", mayHaveSent = path == "/v1/job")
        } catch (e: Exception) {
            return SignedCallResult(
                false,
                error = "Bridge connection failed (${e.javaClass.simpleName}).",
                mayHaveSent = path == "/v1/job"
            )
        }

        if (reqResp.statusCode == 401) {
            return SignedCallResult(
                false,
                statusCode = 401,
                error = "Bridge authentication failed (wrong token or replay rejected).",
                authFailed = true
            )
        }

        // Step 3: Verify server HMAC signature over the ENTIRE response body!
        val actualRespSig = reqResp.header("X-Olentu-Response-Signature").orEmpty()
        val expectedRespSig = BridgeAuthCrypto.hmacSha256Hex(
            token,
            BridgeAuthCrypto.responseSigMessage(clientNonce, serverNonce, path, reqResp.bodyBytes)
        )
        if (!BridgeAuthCrypto.constantTimeEquals(expectedRespSig, actualRespSig)) {
            return SignedCallResult(
                false,
                statusCode = reqResp.statusCode,
                error = "Impostor or tampered bridge response rejected (HMAC mismatch).",
                authFailed = true,
                mayHaveSent = path == "/v1/job"
            )
        }

        val text = String(reqResp.bodyBytes, StandardCharsets.UTF_8)
        if (reqResp.statusCode !in 200..299) {
            val errObj = runCatching { JSONObject(text) }.getOrNull()?.optString("error").orEmpty()
            return SignedCallResult(
                false,
                statusCode = reqResp.statusCode,
                error = errObj.ifEmpty { "Bridge HTTP ${reqResp.statusCode}." }
            )
        }
        return SignedCallResult(true, statusCode = reqResp.statusCode, bodyText = text)
    }
}
