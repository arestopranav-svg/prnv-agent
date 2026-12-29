package com.prnv.agent.core

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

/**
 * Single-flight gate for ALL AI provider calls (normal turns, retries, report rewrite, and slot tests).
 * Rotation order: all eligible Gemini slots (1..6) -> Groq (1..3) -> OpenRouter (1..3).
 * Enforces per-provider pacing, marks 429/quota slots Cooldown, marks invalid 400/401/403 slots Invalid,
 * skips vision-unsupported slots on image steps, retries timeouts once per slot, and stops bounded.
 * Never logs API keys.
 */
internal class GeminiGate(
    private val geminiClient: GeminiClient = GeminiClient(),
    private val groqClient: OpenAiCompatClient = OpenAiCompatClient(
        providerLabel = AiProvider.GROQ.displayName,
        endpointUrl = AgentConstants.GROQ_CHAT_URL
    ),
    private val openRouterClient: OpenAiCompatClient = OpenAiCompatClient(
        providerLabel = AiProvider.OPENROUTER.displayName,
        endpointUrl = AgentConstants.OPENROUTER_CHAT_URL,
        sendTitleHeader = true
    )
) {
    enum class AiProvider(val displayName: String, val vaultProvider: VaultProvider) {
        GEMINI("Gemini", VaultProvider.GEMINI),
        GROQ("Groq", VaultProvider.GROQ),
        OPENROUTER("OpenRouter", VaultProvider.OPENROUTER);

        companion object {
            fun fromVault(provider: VaultProvider): AiProvider =
                entries.first { it.vaultProvider == provider }
        }
    }

    data class ProviderConfig(
        val provider: AiProvider,
        val apiKey: String,
        val model: String,
        val slotIndex: Int = 1,
        val enabled: Boolean = true,
        val cooldownUntilMs: Long = 0L,
        val invalid: Boolean = false,
        val visionUnsupported: Boolean = false
    ) {
        fun toVaultSlot(): ApiKeySlot = ApiKeySlot(
            provider = provider.vaultProvider,
            index = slotIndex,
            apiKey = apiKey,
            model = model,
            enabled = enabled,
            cooldownUntilMs = cooldownUntilMs,
            invalid = invalid,
            visionUnsupported = visionUnsupported
        )

        companion object {
            fun fromVaultSlot(slot: ApiKeySlot): ProviderConfig = ProviderConfig(
                provider = AiProvider.fromVault(slot.provider),
                apiKey = slot.apiKey,
                model = slot.effectiveModel,
                slotIndex = slot.index,
                enabled = slot.enabled,
                cooldownUntilMs = slot.cooldownUntilMs,
                invalid = slot.invalid,
                visionUnsupported = slot.visionUnsupported
            )
        }
    }

    private class ProviderPace {
        val callTimestamps = ArrayDeque<Long>()
        var lastCallAtMs = 0L
    }

    private val mutex = Mutex()
    private val pacing = AiProvider.entries.associateWith { ProviderPace() }
    private val totalApiCalls = AtomicInteger(0)
    private val totalImagesSent = AtomicInteger(0)

    @Volatile
    private var activeProvider: AiProvider = AiProvider.GEMINI

    @Volatile
    private var activeSlotIndex: Int = 1

    fun resetSessionProvider(providers: List<ProviderConfig> = emptyList()) {
        val now = System.currentTimeMillis()
        val firstReady = ApiVaultPolicy.orderedCandidates(
            slots = providers.map { it.toVaultSlot() },
            nowMs = now,
            requireVision = false
        ).firstOrNull()
        if (firstReady != null) {
            activeProvider = AiProvider.fromVault(firstReady.provider)
            activeSlotIndex = firstReady.index
        } else {
            val first = providers.firstOrNull { it.apiKey.isNotBlank() }
            activeProvider = first?.provider ?: AiProvider.GEMINI
            activeSlotIndex = first?.slotIndex ?: 1
        }
    }

    fun resetTaskCounters() {
        totalApiCalls.set(0)
        totalImagesSent.set(0)
    }

    fun apiCallsCount(): Int = totalApiCalls.get()

    fun imagesSentCount(): Int = totalImagesSent.get()

    /** Safe UI label such as "Gemini 2" or "Groq 1". Never contains an API key. */
    fun activeProviderLabel(): String = "${activeProvider.displayName} $activeSlotIndex"

    /** Makes one tiny non-agent request directly against [slot] to check validity without affecting pacing/rotation state. */
    suspend fun testSlot(slot: ApiKeySlot): GeminiClient.Outcome = withContext(Dispatchers.IO) {
        val cleanKey = slot.apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext GeminiClient.Outcome.Error(GeminiClient.ErrorKind.NO_KEY, "Empty key")
        }
        val connHolder = AtomicReference<HttpURLConnection?>(null)
        val job = coroutineContext[Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { connHolder.get()?.disconnect() }
        }
        try {
            when (slot.provider) {
                VaultProvider.GEMINI -> geminiClient.testConnection(cleanKey, slot.effectiveModel, connHolder)
                VaultProvider.GROQ -> groqClient.testConnection(cleanKey, slot.effectiveModel, connHolder)
                VaultProvider.OPENROUTER -> openRouterClient.testConnection(cleanKey, slot.effectiveModel, connHolder)
            }
        } finally {
            handle?.dispose()
        }
    }

    suspend fun callTurn(
        providers: List<ProviderConfig>,
        command: String,
        screenshotBase64: String?,
        treeSummary: String,
        previousActions: List<String>,
        findings: List<String>,
        step: Int,
        maxSteps: Int,
        sessionContext: String = "",
        onSlotStateChanged: ((ApiKeySlot) -> Unit)? = null,
        onStatus: (String) -> Unit
    ): GeminiClient.Outcome = executeWithRotation(
        providers = providers,
        hasImage = !screenshotBase64.isNullOrBlank(),
        onSlotStateChanged = onSlotStateChanged,
        onStatus = onStatus
    ) { slot, connHolder, onHttpRequestSent ->
        when (slot.provider) {
            VaultProvider.GEMINI -> geminiClient.nextTurn(
                apiKey = slot.apiKey,
                model = slot.effectiveModel,
                command = command,
                screenshotBase64 = screenshotBase64,
                treeSummary = treeSummary,
                previousActions = previousActions,
                findings = findings,
                step = step,
                maxSteps = maxSteps,
                sessionContext = sessionContext,
                connectionHolder = connHolder,
                onHttpRequestSent = onHttpRequestSent
            )
            VaultProvider.GROQ -> groqClient.nextTurn(
                apiKey = slot.apiKey,
                model = slot.effectiveModel,
                command = command,
                screenshotBase64 = screenshotBase64,
                treeSummary = treeSummary,
                previousActions = previousActions,
                findings = findings,
                step = step,
                maxSteps = maxSteps,
                sessionContext = sessionContext,
                connectionHolder = connHolder,
                onHttpRequestSent = onHttpRequestSent
            )
            VaultProvider.OPENROUTER -> openRouterClient.nextTurn(
                apiKey = slot.apiKey,
                model = slot.effectiveModel,
                command = command,
                screenshotBase64 = screenshotBase64,
                treeSummary = treeSummary,
                previousActions = previousActions,
                findings = findings,
                step = step,
                maxSteps = maxSteps,
                sessionContext = sessionContext,
                connectionHolder = connHolder,
                onHttpRequestSent = onHttpRequestSent
            )
        }
    }

    suspend fun rewriteReport(
        providers: List<ProviderConfig>,
        command: String,
        draftReport: String,
        findings: List<String>,
        previousActions: List<String>,
        treeSummary: String,
        screenshotBase64: String?,
        onSlotStateChanged: ((ApiKeySlot) -> Unit)? = null,
        onStatus: (String) -> Unit
    ): GeminiClient.Outcome = executeWithRotation(
        providers = providers,
        hasImage = !screenshotBase64.isNullOrBlank(),
        onSlotStateChanged = onSlotStateChanged,
        onStatus = onStatus
    ) { slot, connHolder, onHttpRequestSent ->
        when (slot.provider) {
            VaultProvider.GEMINI -> geminiClient.rewriteReport(
                apiKey = slot.apiKey,
                model = slot.effectiveModel,
                command = command,
                draftReport = draftReport,
                findings = findings,
                previousActions = previousActions,
                treeSummary = treeSummary,
                screenshotBase64 = screenshotBase64,
                connectionHolder = connHolder,
                onHttpRequestSent = onHttpRequestSent
            )
            VaultProvider.GROQ -> groqClient.rewriteReport(
                apiKey = slot.apiKey,
                model = slot.effectiveModel,
                command = command,
                draftReport = draftReport,
                findings = findings,
                previousActions = previousActions,
                treeSummary = treeSummary,
                screenshotBase64 = screenshotBase64,
                connectionHolder = connHolder,
                onHttpRequestSent = onHttpRequestSent
            )
            VaultProvider.OPENROUTER -> openRouterClient.rewriteReport(
                apiKey = slot.apiKey,
                model = slot.effectiveModel,
                command = command,
                draftReport = draftReport,
                findings = findings,
                previousActions = previousActions,
                treeSummary = treeSummary,
                screenshotBase64 = screenshotBase64,
                connectionHolder = connHolder,
                onHttpRequestSent = onHttpRequestSent
            )
        }
    }

    private suspend fun executeWithRotation(
        providers: List<ProviderConfig>,
        hasImage: Boolean,
        onSlotStateChanged: ((ApiKeySlot) -> Unit)?,
        onStatus: (String) -> Unit,
        request: (ApiKeySlot, AtomicReference<HttpURLConnection?>, () -> Unit) -> GeminiClient.Outcome
    ): GeminiClient.Outcome = mutex.withLock {
        val rotator = ApiVaultRotator(
            initialSlots = providers.map { it.toVaultSlot() },
            onSlotUpdated = onSlotStateChanged
        )

        rotator.execute(
            hasImage = hasImage,
            maxTotalAttempts = AgentConstants.VAULT_MAX_ATTEMPTS_PER_STEP,
            onStatus = { status ->
                if (rotator.activeSlotLabel.isNotBlank()) {
                    onStatus(status)
                } else {
                    onStatus(status)
                }
            },
            onLog = { line ->
                Log.i(AgentConstants.LOG_TAG, line)
            }
        ) { slot ->
            val aiProvider = AiProvider.fromVault(slot.provider)
            activeProvider = aiProvider
            activeSlotIndex = slot.index
            waitForWindowAndGap(aiProvider, slot.label, onStatus)

            val connHolder = AtomicReference<HttpURLConnection?>(null)
            val job = coroutineContext[Job]
            val handle = job?.invokeOnCompletion { cause ->
                if (cause != null) {
                    runCatching { connHolder.get()?.disconnect() }
                }
            }
            try {
                recordCallStart(aiProvider)
                withContext(Dispatchers.IO) {
                    request(slot, connHolder) {
                        totalApiCalls.incrementAndGet()
                        if (hasImage) totalImagesSent.incrementAndGet()
                    }
                }
            } finally {
                handle?.dispose()
            }
        }
    }

    private suspend fun waitForWindowAndGap(provider: AiProvider, slotLabel: String, onStatus: (String) -> Unit) {
        val pace = pacing.getValue(provider)
        while (true) {
            val now = SystemClock.elapsedRealtime()
            pruneWindow(pace, now)
            val gapWait = if (pace.lastCallAtMs == 0L) 0L
            else (pace.lastCallAtMs + AgentConstants.MIN_CALL_GAP_MS) - now
            val windowWait = if (pace.callTimestamps.size >= AgentConstants.MAX_CALLS_PER_WINDOW) {
                val oldest = pace.callTimestamps.first()
                (oldest + AgentConstants.WINDOW_DURATION_MS) - now
            } else 0L
            val needed = maxOf(gapWait, windowWait)
            if (needed <= 0L) return

            val reason = if (windowWait >= gapWait && windowWait > 0L) {
                "Rate window ($slotLabel)"
            } else {
                "Pacing API ($slotLabel)"
            }
            Log.i(AgentConstants.LOG_TAG, "wait slot=$slotLabel ms=$needed")
            countdownDelay(needed) { remainingSec ->
                onStatus("$reason. Waiting ${remainingSec}s…")
            }
        }
    }

    private fun recordCallStart(provider: AiProvider) {
        val pace = pacing.getValue(provider)
        val now = SystemClock.elapsedRealtime()
        pruneWindow(pace, now)
        pace.lastCallAtMs = now
        pace.callTimestamps.addLast(now)
    }

    private fun pruneWindow(pace: ProviderPace, now: Long) {
        val cutoff = now - AgentConstants.WINDOW_DURATION_MS
        while (pace.callTimestamps.isNotEmpty() && pace.callTimestamps.first() <= cutoff) {
            pace.callTimestamps.removeFirst()
        }
    }

    companion object {
        suspend fun countdownDelay(totalMs: Long, onTick: (remainingSeconds: Int) -> Unit) {
            var remaining = totalMs.coerceAtLeast(0L)
            while (remaining > 0L) {
                val sec = ceil(remaining / 1000.0).toInt().coerceAtLeast(1)
                onTick(sec)
                val step = minOf(remaining, 1_000L)
                delay(step)
                remaining -= step
            }
        }
    }
}
