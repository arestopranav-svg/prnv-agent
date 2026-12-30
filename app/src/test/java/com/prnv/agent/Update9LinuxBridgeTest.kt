package com.prnv.agent

import com.prnv.agent.core.audit.ApprovalDecision
import com.prnv.agent.core.audit.AuditClock
import com.prnv.agent.core.audit.BridgeAuthCrypto
import com.prnv.agent.core.audit.BridgeBudgetTracker
import com.prnv.agent.core.audit.BridgeHttpTransport
import com.prnv.agent.core.audit.BridgeJobRequest
import com.prnv.agent.core.audit.BridgeJobType
import com.prnv.agent.core.audit.BridgePermissionTier
import com.prnv.agent.core.audit.BridgePrivacyGuard
import com.prnv.agent.core.audit.BridgeSetupCommands
import com.prnv.agent.core.audit.CheckStatus
import com.prnv.agent.core.audit.LinuxBridgeClient
import com.prnv.agent.core.audit.LinuxBridgeConstants
import com.prnv.agent.core.audit.MajorDecisionKind
import com.prnv.agent.core.audit.MajorDecisionResult
import com.prnv.agent.core.audit.MorningQueueItem
import com.prnv.agent.core.audit.NightEnvelope
import com.prnv.agent.core.audit.PermissionTier
import com.prnv.agent.core.audit.ProgramProfile
import com.prnv.agent.core.audit.RunMode
import com.prnv.agent.core.audit.ScopeGate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM unit tests for OLENTU Update 9 ("Linux Bridge").
 * Uses fake transports implementing real HMAC-SHA256 challenge-response — zero real sockets.
 */
class Update9LinuxBridgeTest {

    private val testToken = "a1b2c3d4e5f6g7h8i9j0k1l2m3n4o5p6q7r8s9t0"
    private val wrongToken = "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"

    private class FakeClock(startMs: Long = 1_760_000_000_000L) : AuditClock {
        val now = AtomicLong(startMs)
        override fun nowMs(): Long = now.get()
        override fun sleepMs(ms: Long) {
            if (ms > 0L) now.addAndGet(ms)
        }
    }

    /**
     * In-memory fake bridge implementing the exact bidirectional HMAC-SHA256 protocol
     * from `bridge/olentu_bridge.py` with nonce replay protection.
     */
    private class FakeBridgeTransport(
        private val serverToken: String,
        private val clock: FakeClock,
        private val tamperServerProof: Boolean = false,
        private val tamperResponseSig: Boolean = false,
        private val jobHandler: (JSONObject) -> Pair<Int, String> = { req ->
            val jobId = req.optString("jobId", "")
            200 to JSONObject()
                .put("jobId", jobId)
                .put("status", "BASELINE")
                .put("evidence", "DNS resolved 93.184.216.34")
                .put("error", "")
                .put("durationMs", 12L)
                .put("requestsUsed", 1)
                .toString()
        },
        private val onCall: ((String, ByteArray, Map<String, String>) -> BridgeHttpTransport.Response?)? = null
    ) : BridgeHttpTransport {
        val calledPaths = CopyOnWriteArrayList<String>()
        val cancelJobIds = CopyOnWriteArrayList<String>()
        val issuedChallenges = HashMap<String, Triple<String, Long, Long>>() // serverNonce -> (clientNonce, ts, exp)
        val usedServerNonces = HashSet<String>()
        val nonceCounter = AtomicInteger(0)

        override fun postJson(
            port: Int,
            path: String,
            bodyBytes: ByteArray,
            headers: Map<String, String>,
            timeoutMs: Int,
            stopFlag: AtomicBoolean?
        ): BridgeHttpTransport.Response {
            calledPaths.add(path)
            onCall?.invoke(path, bodyBytes, headers)?.let { return it }

            if (path == "/v1/challenge") {
                val req = JSONObject(String(bodyBytes, StandardCharsets.UTF_8))
                val clientNonce = req.getString("clientNonce")
                val ts = req.getLong("timestampMs")
                val exp = ts + 30_000L
                val serverNonce = "srv_${nonceCounter.incrementAndGet()}_deadbeef"
                issuedChallenges[serverNonce] = Triple(clientNonce, ts, exp)
                val proof = if (tamperServerProof) {
                    "0".repeat(64)
                } else {
                    BridgeAuthCrypto.hmacSha256Hex(
                        serverToken,
                        BridgeAuthCrypto.challengeProofMessage(clientNonce, serverNonce, ts, exp)
                    )
                }
                val respBytes = JSONObject()
                    .put("serverNonce", serverNonce)
                    .put("expiresAtMs", exp)
                    .put("serverProof", proof)
                    .toString()
                    .toByteArray(StandardCharsets.UTF_8)
                return BridgeHttpTransport.Response(200, mapOf("content-type" to "application/json"), respBytes)
            }

            val cNonce = headers["X-Olentu-Client-Nonce"].orEmpty()
            val sNonce = headers["X-Olentu-Server-Nonce"].orEmpty()
            val sig = headers["X-Olentu-Signature"].orEmpty()
            val challenge = issuedChallenges[sNonce]
            if (challenge == null || challenge.first != cNonce || sNonce in usedServerNonces || challenge.third <= clock.nowMs()) {
                return BridgeHttpTransport.Response(
                    401,
                    emptyMap(),
                    """{"error":"Invalid or replayed challenge nonce."}""".toByteArray(StandardCharsets.UTF_8)
                )
            }
            val expectedSig = BridgeAuthCrypto.hmacSha256Hex(
                serverToken,
                BridgeAuthCrypto.requestSigMessage(cNonce, sNonce, path, bodyBytes)
            )
            if (!BridgeAuthCrypto.constantTimeEquals(expectedSig, sig)) {
                return BridgeHttpTransport.Response(
                    401,
                    emptyMap(),
                    """{"error":"Invalid HMAC signature."}""".toByteArray(StandardCharsets.UTF_8)
                )
            }
            usedServerNonces.add(sNonce)

            val (code, respBodyStr) = when (path) {
                "/v1/health" -> 200 to """{"ok":true,"version":"1.0"}"""
                "/v1/cancel" -> {
                    val obj = JSONObject(String(bodyBytes, StandardCharsets.UTF_8))
                    cancelJobIds.add(obj.optString("jobId"))
                    200 to """{"ok":true,"cancelled":true}"""
                }
                "/v1/job" -> jobHandler(JSONObject(String(bodyBytes, StandardCharsets.UTF_8)))
                else -> 404 to """{"error":"Not found"}"""
            }
            val respBytes = respBodyStr.toByteArray(StandardCharsets.UTF_8)
            val respSig = if (tamperResponseSig) {
                "f".repeat(64)
            } else {
                BridgeAuthCrypto.hmacSha256Hex(
                    serverToken,
                    BridgeAuthCrypto.responseSigMessage(cNonce, sNonce, path, respBytes)
                )
            }
            return BridgeHttpTransport.Response(
                code,
                mapOf(
                    "content-type" to "application/json",
                    "X-Olentu-Response-Signature" to respSig
                ),
                respBytes
            )
        }
    }

    private fun sampleProfile(
        targetUrl: String = "https://example.com",
        inScope: List<String> = listOf("example.com"),
        excluded: List<String> = listOf("admin.example.com"),
        maxReq: Int = 10
    ): ProgramProfile = ProgramProfile(
        programName = "DemoProgram",
        platformUsername = "tester",
        targetUrl = targetUrl,
        inScopeDomains = inScope,
        excludedDomains = excluded,
        automationRulesText = "Passive automated security checks allowed.",
        authorizedByUser = true,
        maxRequestsPerRun = maxReq,
        minRequestIntervalMs = 500L
    )

    private fun publicDnsGate(profile: ProgramProfile): ScopeGate =
        ScopeGate(profile, dnsResolver = { listOf(InetAddress.getByName("93.184.216.34")) })

    private fun makeRequest(
        profile: ProgramProfile,
        clock: FakeClock,
        jobId: String = "job_0001",
        jobType: BridgeJobType = BridgeJobType.DNS_LOOKUP,
        checkName: String = "",
        httpMethod: String = "GET",
        maxRequests: Int = 1,
        targetOverride: String? = null,
        extraFields: Map<String, String> = emptyMap(),
        ttlMs: Long = 20_000L
    ): BridgeJobRequest = BridgeJobRequest.fromProfile(
        jobId = jobId,
        jobType = jobType,
        profile = profile,
        httpMethod = httpMethod,
        checkName = checkName,
        maxRequests = maxRequests,
        ttlMs = ttlMs,
        nowMs = clock.nowMs()
    ).copy(
        target = targetOverride ?: profile.targetUrl,
        extraFields = extraFields
    )

    private fun makeNightEnvelope(profile: ProgramProfile, clock: FakeClock, maxRequests: Int = 10): NightEnvelope =
        NightEnvelope(
            id = "env_1",
            programName = profile.programName,
            profileDigest = profile.profileDigest(),
            allowedScopeSubset = profile.inScopeDomains,
            maxRequests = maxRequests,
            startTimeMs = clock.nowMs() - 60_000L,
            endTimeMs = clock.nowMs() + 3_600_000L,
            confirmedByUser = true
        )

    @Test
    fun healthCheck_onlineHmacVerified() {
        val clock = FakeClock()
        val fake = FakeBridgeTransport(testToken, clock)
        val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = fake, clock = clock)

        val status = client.checkHealth()
        assertTrue(status.online)
        assertEquals("1.0", status.version)
        assertTrue(status.message.contains("HMAC verified"))
        assertEquals(listOf("/v1/challenge", "/v1/health"), fake.calledPaths)
    }

    @Test
    fun offlineBridge_returnsInconclusiveAndRefundsBudget() {
        val clock = FakeClock()
        val offline = FakeBridgeTransport(
            testToken,
            clock,
            onCall = { _, _, _ -> throw IOException("Connection refused") }
        )
        val profile = sampleProfile()
        val budget = BridgeBudgetTracker(10)
        val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = offline, clock = clock)

        assertFalse(client.checkHealth().online)

        val res = client.executeJob(
            request = makeRequest(profile, clock, jobType = BridgeJobType.HTTP_HEADERS, maxRequests = 2),
            profile = profile,
            scopeGate = publicDnsGate(profile),
            budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        assertEquals(CheckStatus.INCONCLUSIVE, res.status)
        assertEquals(0, res.requestsUsed)
        assertEquals(0, budget.usedCount())
    }

    @Test
    fun timeoutDuringJob_keepsBudgetAndSendsBestEffortCancel() {
        val clock = FakeClock()
        val fake = FakeBridgeTransport(
            testToken,
            clock,
            onCall = { path, _, _ ->
                if (path == "/v1/job") throw SocketTimeoutException("Read timed out")
                null
            }
        )
        val profile = sampleProfile()
        val budget = BridgeBudgetTracker(10)
        val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = fake, clock = clock)

        val res = client.executeJob(
            request = makeRequest(profile, clock, jobId = "job_timeout_1", jobType = BridgeJobType.HTTP_HEADERS, maxRequests = 3),
            profile = profile,
            scopeGate = publicDnsGate(profile),
            budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        assertEquals(CheckStatus.INCONCLUSIVE, res.status)
        assertEquals(3, res.requestsUsed)
        assertEquals(3, budget.usedCount())
        assertTrue(fake.cancelJobIds.contains("job_timeout_1"))
    }

    @Test
    fun wrongToken_rejectedAsInconclusive() {
        val clock = FakeClock()
        val fake = FakeBridgeTransport(testToken, clock)
        val client = LinuxBridgeClient(tokenProvider = { wrongToken }, transport = fake, clock = clock)

        val health = client.checkHealth()
        assertFalse(health.online)
        assertTrue(health.message.contains("Impostor") || health.message.contains("HMAC"))

        val profile = sampleProfile()
        val budget = BridgeBudgetTracker(10)
        val res = client.executeJob(
            request = makeRequest(profile, clock),
            profile = profile,
            scopeGate = publicDnsGate(profile),
            budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        assertEquals(CheckStatus.INCONCLUSIVE, res.status)
        assertFalse(fake.calledPaths.contains("/v1/job"))
        assertEquals(0, budget.usedCount())
    }

    @Test
    fun impostorServerProofAndTamperedResponseSignature_rejected() {
        val clock = FakeClock()
        val badProof = FakeBridgeTransport(testToken, clock, tamperServerProof = true)
        val client1 = LinuxBridgeClient(tokenProvider = { testToken }, transport = badProof, clock = clock)
        val profile = sampleProfile()
        val r1 = client1.executeJob(
            request = makeRequest(profile, clock),
            profile = profile,
            scopeGate = publicDnsGate(profile),
            budgetTracker = BridgeBudgetTracker(5),
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        assertEquals(CheckStatus.INCONCLUSIVE, r1.status)
        assertTrue(r1.error.contains("Impostor"))
        assertFalse(badProof.calledPaths.contains("/v1/job"))

        val badRespSig = FakeBridgeTransport(testToken, clock, tamperResponseSig = true)
        val client2 = LinuxBridgeClient(tokenProvider = { testToken }, transport = badRespSig, clock = clock)
        val budget2 = BridgeBudgetTracker(5)
        val r2 = client2.executeJob(
            request = makeRequest(profile, clock, jobType = BridgeJobType.HTTP_HEADERS, maxRequests = 2),
            profile = profile,
            scopeGate = publicDnsGate(profile),
            budgetTracker = budget2,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        assertEquals(CheckStatus.INCONCLUSIVE, r2.status)
        assertTrue(r2.error.contains("HMAC mismatch"))
        // Response was received after /v1/job may have executed — keep reserved budget.
        assertEquals(2, budget2.usedCount())
    }

    @Test
    fun replayAttack_serverRejects401AndClientFailsClosed() {
        val clock = FakeClock()
        val fake = FakeBridgeTransport(testToken, clock)
        val fixedNonce = { "same_client_nonce_0001" }
        val client = LinuxBridgeClient(
            tokenProvider = { testToken },
            transport = fake,
            clock = clock,
            nonceGenerator = fixedNonce
        )
        assertTrue(client.checkHealth().online)

        // Simulate a replay by forcing HTTP 401 on /v1/job from the bridge.
        val replay401 = FakeBridgeTransport(
            testToken,
            clock,
            onCall = { path, _, _ ->
                if (path == "/v1/job") {
                    BridgeHttpTransport.Response(
                        401,
                        emptyMap(),
                        """{"error":"Replay rejected"}""".toByteArray(StandardCharsets.UTF_8)
                    )
                } else null
            }
        )
        val replayClient = LinuxBridgeClient(tokenProvider = { testToken }, transport = replay401, clock = clock)
        val profile = sampleProfile()
        val res = replayClient.executeJob(
            request = makeRequest(profile, clock),
            profile = profile,
            scopeGate = publicDnsGate(profile),
            budgetTracker = BridgeBudgetTracker(5),
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        assertEquals(CheckStatus.INCONCLUSIVE, res.status)
        assertTrue(res.error.contains("replay") || res.error.contains("authentication"))
    }

    @Test
    fun allowlist_rejectsExtraFieldDisallowedMethodAndUnknownCheck() {
        val clock = FakeClock()
        val fake = FakeBridgeTransport(testToken, clock)
        val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = fake, clock = clock)
        val profile = sampleProfile()
        val gate = publicDnsGate(profile)
        val budget = BridgeBudgetTracker(10)

        val extraField = client.executeJob(
            request = makeRequest(profile, clock, extraFields = mapOf("shell" to "id")),
            profile = profile, scopeGate = gate, budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        val postMethod = client.executeJob(
            request = makeRequest(profile, clock, jobType = BridgeJobType.HTTP_HEADERS, httpMethod = "POST"),
            profile = profile, scopeGate = gate, budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        val unknownCheck = client.executeJob(
            request = makeRequest(profile, clock, jobType = BridgeJobType.SCOPE_AUDIT_CHECK, checkName = "sqli_dump"),
            profile = profile, scopeGate = gate, budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )

        assertEquals(CheckStatus.INCONCLUSIVE, extraField.status)
        assertEquals(CheckStatus.INCONCLUSIVE, postMethod.status)
        assertEquals(CheckStatus.INCONCLUSIVE, unknownCheck.status)
        assertTrue(fake.calledPaths.isEmpty())
    }

    @Test
    fun scopeGateAndDnsRebinding_blockBeforeTouchingBridge() {
        val clock = FakeClock()
        val fake = FakeBridgeTransport(testToken, clock)
        val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = fake, clock = clock)
        val profile = sampleProfile()
        val publicGate = publicDnsGate(profile)
        val rebindGate = ScopeGate(profile, dnsResolver = { listOf(InetAddress.getByName("127.0.0.1")) })
        val budget = BridgeBudgetTracker(10)

        val excluded = client.executeJob(
            request = makeRequest(profile, clock, targetOverride = "https://admin.example.com"),
            profile = profile, scopeGate = publicGate, budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        val outOfScope = client.executeJob(
            request = makeRequest(profile, clock, targetOverride = "https://evil.org"),
            profile = profile, scopeGate = publicGate, budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        val lookalike = client.executeJob(
            request = makeRequest(profile, clock, targetOverride = "https://evilexample.com"),
            profile = profile, scopeGate = publicGate, budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        val rebound = client.executeJob(
            request = makeRequest(profile, clock, targetOverride = "https://example.com"),
            profile = profile, scopeGate = rebindGate, budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )

        listOf(excluded, outOfScope, lookalike, rebound).forEach {
            assertEquals(CheckStatus.INCONCLUSIVE, it.status)
        }
        assertTrue(fake.calledPaths.isEmpty())
    }

    @Test
    fun sharedBudgetTracker_capsAndReconcilesVerifiedUsage() {
        val clock = FakeClock()
        val fake = FakeBridgeTransport(
            testToken,
            clock,
            jobHandler = { req ->
                200 to JSONObject()
                    .put("jobId", req.getString("jobId"))
                    .put("status", "BASELINE")
                    .put("evidence", "ok")
                    .put("requestsUsed", 1)
                    .toString()
            }
        )
        val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = fake, clock = clock)
        val profile = sampleProfile()
        val budget = BridgeBudgetTracker(maxRequests = 4, initialUsed = 1)

        // Reserve 3 (remaining 3), bridge reports actual 1 -> refunds 2 -> used becomes 2.
        val ok = client.executeJob(
            request = makeRequest(profile, clock, jobType = BridgeJobType.HTTP_HEADERS, maxRequests = 3),
            profile = profile,
            scopeGate = publicDnsGate(profile),
            budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        assertEquals(CheckStatus.BASELINE, ok.status)
        assertEquals(1, ok.requestsUsed)
        assertEquals(2, budget.usedCount())

        // Asking for 3 when only 2 remain is rejected before hitting the bridge.
        fake.calledPaths.clear()
        val over = client.executeJob(
            request = makeRequest(profile, clock, jobId = "job_over_1", jobType = BridgeJobType.HTTP_HEADERS, maxRequests = 3),
            profile = profile,
            scopeGate = publicDnsGate(profile),
            budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        assertEquals(CheckStatus.INCONCLUSIVE, over.status)
        assertTrue(over.error.contains("budget"))
        assertTrue(fake.calledPaths.isEmpty())
    }

    @Test
    fun nightDuty_majorBossApproveAndRecheckAndDenyQueuesToMorning() {
        val clock = FakeClock()
        val fake = FakeBridgeTransport(testToken, clock)
        val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = fake, clock = clock)
        val profile = sampleProfile()
        val env = makeNightEnvelope(profile, clock)
        val gate = publicDnsGate(profile)
        val queue = mutableListOf<MorningQueueItem>()

        // Approve MAJOR check (exposed_files)
        val approved = client.executeJob(
            request = makeRequest(profile, clock, jobId = "job_maj_ok", jobType = BridgeJobType.SCOPE_AUDIT_CHECK, checkName = "exposed_files", maxRequests = 2),
            profile = profile,
            scopeGate = gate,
            budgetTracker = BridgeBudgetTracker(10),
            runMode = RunMode.NIGHT_ENVELOPE,
            nightEnvelope = env,
            majorEvaluator = { _, _ -> MajorDecisionResult(MajorDecisionKind.APPROVE, "Within passive envelope") },
            onMorningQueueAdd = { queue.add(it) }
        )
        assertEquals(CheckStatus.BASELINE, approved.status)
        assertTrue(queue.isEmpty())

        // Recheck blocks if envelope expires while waiting for Boss reply
        fake.calledPaths.clear()
        val expiredDuringBoss = client.executeJob(
            request = makeRequest(profile, clock, jobId = "job_maj_exp", jobType = BridgeJobType.SCOPE_AUDIT_CHECK, checkName = "exposed_files", maxRequests = 2),
            profile = profile,
            scopeGate = gate,
            budgetTracker = BridgeBudgetTracker(10),
            runMode = RunMode.NIGHT_ENVELOPE,
            nightEnvelope = env,
            majorEvaluator = { _, _ ->
                clock.now.set(env.endTimeMs + 5_000L)
                MajorDecisionResult(MajorDecisionKind.APPROVE, "Approved late")
            },
            onMorningQueueAdd = { queue.add(it) }
        )
        assertEquals(CheckStatus.INCONCLUSIVE, expiredDuringBoss.status)
        assertTrue(expiredDuringBoss.error.contains("after boss approval"))
        assertTrue(fake.calledPaths.isEmpty())

        // Reset clock and verify DENY_FINAL queues to morning queue without calling bridge
        clock.now.set(env.startTimeMs + 10_000L)
        val denied = client.executeJob(
            request = makeRequest(profile, clock, jobId = "job_maj_deny", jobType = BridgeJobType.SCOPE_AUDIT_CHECK, checkName = "exposed_files", maxRequests = 2),
            profile = profile,
            scopeGate = gate,
            budgetTracker = BridgeBudgetTracker(10),
            runMode = RunMode.NIGHT_ENVELOPE,
            nightEnvelope = env,
            majorEvaluator = { _, _ -> MajorDecisionResult(MajorDecisionKind.DENY_FINAL, "Wait for daytime") },
            onMorningQueueAdd = { queue.add(it) }
        )
        assertEquals(CheckStatus.INCONCLUSIVE, denied.status)
        assertEquals(1, queue.size)
        assertEquals(PermissionTier.MAJOR, queue.first().tier)
        assertTrue(fake.calledPaths.isEmpty())
    }

    @Test
    fun criticalAndUnknownJobs_alwaysCriticalAndNeverSentAtNight() {
        assertEquals(PermissionTier.CRITICAL, BridgePermissionTier.classifyRaw("shell_exec"))
        assertEquals(PermissionTier.CRITICAL, BridgePermissionTier.classify(BridgeJobType.SCOPE_AUDIT_CHECK, "unknown_probe"))
        assertEquals(PermissionTier.NORMAL, BridgePermissionTier.classify(BridgeJobType.DNS_LOOKUP))
        assertEquals(PermissionTier.NORMAL, BridgePermissionTier.classify(BridgeJobType.TLS_CERTIFICATE))
        assertEquals(PermissionTier.NORMAL, BridgePermissionTier.classify(BridgeJobType.HTTP_HEADERS))

        // Verify all 8 fixed checks are allowed and nothing else.
        assertEquals(8, LinuxBridgeConstants.FIXED_SCOPE_AUDIT_CHECKS.size)
        assertFalse(LinuxBridgeConstants.isAllowedCheck("shopify_graphql"))
    }

    @Test
    fun badJsonUnknownStatusAndJobIdMismatch_returnInconclusiveNeverSafe() {
        val clock = FakeClock()
        val profile = sampleProfile()
        val gate = publicDnsGate(profile)

        val badCases = listOf(
            "not json at all",
            """{"jobId":"job_0001","status":"MADE_UP_STATUS","evidence":"ok"}""",
            """{"jobId":"other_job","status":"SAFE","evidence":"ok"}"""
        )
        for (body in badCases) {
            val fake = FakeBridgeTransport(testToken, clock, jobHandler = { 200 to body })
            val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = fake, clock = clock)
            val budget = BridgeBudgetTracker(5)
            val res = client.executeJob(
                request = makeRequest(profile, clock, jobId = "job_0001", jobType = BridgeJobType.HTTP_HEADERS, maxRequests = 2),
                profile = profile,
                scopeGate = gate,
                budgetTracker = budget,
                approvalPrompt = { ApprovalDecision.APPROVED }
            )
            assertEquals(CheckStatus.INCONCLUSIVE, res.status)
            assertEquals(2, budget.usedCount())
        }
    }

    @Test
    fun redaction_stripsBridgeTokenSecretsCookiesBearerEmailsAndQueryTokens() {
        val clock = FakeClock()
        val dirtyEvidence = "Token=$testToken Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.aaa.bbb " +
            "Set-Cookie: session=abc123secret user@example.com https://example.com/?api_key=sk_live_987654"
        val fake = FakeBridgeTransport(
            testToken,
            clock,
            jobHandler = { req ->
                200 to JSONObject()
                    .put("jobId", req.getString("jobId"))
                    .put("status", "INFO")
                    .put("evidence", dirtyEvidence)
                    .put("error", "leak=$testToken")
                    .put("requestsUsed", 1)
                    .toString()
            }
        )
        val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = fake, clock = clock)
        val profile = sampleProfile()
        val res = client.executeJob(
            request = makeRequest(profile, clock, jobType = BridgeJobType.HTTP_HEADERS, maxRequests = 1),
            profile = profile,
            scopeGate = publicDnsGate(profile),
            budgetTracker = BridgeBudgetTracker(5),
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        assertFalse(res.evidence.contains(testToken))
        assertFalse(res.error.contains(testToken))
        assertFalse(res.evidence.contains("abc123secret"))
        assertFalse(res.evidence.contains("user@example.com"))
        assertFalse(res.evidence.contains("sk_live_987654"))
    }

    @Test
    fun privacyGuardAndSetupCommands_blockTokenAccessAndHaveNoHardcodedSecret() {
        assertTrue(BridgePrivacyGuard.isTokenSensitiveCommand("cat ~/olentu-bridge/.token"))
        assertTrue(BridgePrivacyGuard.isTokenSensitiveCommand("python3 olentu_bridge.py --token-file /tmp/t"))
        assertTrue(BridgePrivacyGuard.isTokenSensitiveCommand("echo \$OLENTU_BRIDGE_TOKEN"))
        assertTrue(BridgePrivacyGuard.isTokenSensitiveCommand("cat /data/data/com.prnv.agent/shared_prefs/linux_bridge.xml"))
        assertFalse(BridgePrivacyGuard.isTokenSensitiveCommand("ls -la ~/notes"))
        assertFalse(BridgePrivacyGuard.isTokenSensitiveCommand("uname -a"))
        assertTrue(BridgePrivacyGuard.isBridgeSensitiveLabel("Linux Bridge Token"))
        assertFalse(BridgePrivacyGuard.isBridgeSensitiveLabel("Run DNS Lookup"))

        val allSetup = listOf(
            BridgeSetupCommands.INSTALL,
            BridgeSetupCommands.SET_TOKEN_HIDDEN,
            BridgeSetupCommands.startCommand(8787),
            BridgeSetupCommands.STOP
        ).joinToString("\n")
        assertTrue(allSetup.contains("chmod 600"))
        assertTrue(allSetup.contains("127.0.0.1"))
        assertFalse(allSetup.contains(testToken))
    }

    @Test
    fun skipAndContinue_failedJobLeavesSubsequentJobRunnable() {
        val clock = FakeClock()
        val callNum = AtomicInteger(0)
        val fake = FakeBridgeTransport(
            testToken,
            clock,
            jobHandler = { req ->
                if (callNum.incrementAndGet() == 1) {
                    500 to """{"error":"transient error"}"""
                } else {
                    200 to JSONObject()
                        .put("jobId", req.getString("jobId"))
                        .put("status", "BASELINE")
                        .put("evidence", "TLS 1.3 valid")
                        .put("requestsUsed", 1)
                        .toString()
                }
            }
        )
        val client = LinuxBridgeClient(tokenProvider = { testToken }, transport = fake, clock = clock)
        val profile = sampleProfile()
        val gate = publicDnsGate(profile)
        val budget = BridgeBudgetTracker(10)

        val first = client.executeJob(
            request = makeRequest(profile, clock, jobId = "job_seq_1", jobType = BridgeJobType.HTTP_HEADERS, maxRequests = 1),
            profile = profile, scopeGate = gate, budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )
        val second = client.executeJob(
            request = makeRequest(profile, clock, jobId = "job_seq_2", jobType = BridgeJobType.TLS_CERTIFICATE, maxRequests = 1),
            profile = profile, scopeGate = gate, budgetTracker = budget,
            approvalPrompt = { ApprovalDecision.APPROVED }
        )

        assertEquals(CheckStatus.INCONCLUSIVE, first.status)
        assertEquals(CheckStatus.BASELINE, second.status)
    }
}
