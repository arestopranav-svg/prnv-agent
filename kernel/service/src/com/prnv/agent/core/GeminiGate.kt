package com.prnv.agent.core

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job
import kotlin.math.ceil

/**
 * Single-flight gate for ALL AI provider calls (normal turns, retries, and report rewrite).
 * Order: Gemini -> Groq -> OpenRouter (skips providers with no saved key).
 * Enforces per-provider pacing windows (Gemini: 14 calls / 60s + 4.5s gap), switches
 * automatically mid-task on 429/quota/rate-limit errors, and retries when no backup remains.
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
    enum class AiProvider(val displayName: String) {
        GEMINI("Gemini"),
        GROQ("Groq"),
        OPENROUTER("OpenRouter")
    }

    data class ProviderConfig(
        val provider: AiProvider,
        val apiKey: String,
        val model: String
    )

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

    fun resetSessionProvider(providers: List<ProviderConfig> = emptyList()) {
        activeProvider = providers.firstOrNull { it.apiKey.isNotBlank() }?.provider ?: AiProvider.GEMINI
    }

    fun resetTaskCounters() {
        totalApiCalls.set(0)
        totalImagesSent.set(0)
    }

    fun apiCallsCount(): Int = totalApiCalls.get()

    fun imagesSentCount(): Int = totalImagesSent.get()

    fun activeProviderLabel(): String = activeProvider.displayName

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
        onStatus: (String) -> Unit
    ): GeminiClient.Outcome = executeWithFallback(
        providers = providers,
        hasImage = !screenshotBase64.isNullOrBlank(),
        onStatus = onStatus
    ) { cfg, connHolder, onHttpRequestSent ->
        when (cfg.provider) {
            AiProvider.GEMINI -> geminiClient.nextTurn(
                apiKey = cfg.apiKey,
                model = cfg.model,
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
            AiProvider.GROQ -> groqClient.nextTurn(
                apiKey = cfg.apiKey,
                model = cfg.model,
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
            AiProvider.OPENROUTER -> openRouterClient.nextTurn(
                apiKey = cfg.apiKey,
                model = cfg.model,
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
        onStatus: (String) -> Unit
    ): GeminiClient.Outcome = executeWithFallback(
        providers = providers,
        hasImage = !screenshotBase64.isNullOrBlank(),
        onStatus = onStatus
    ) { cfg, connHolder, onHttpRequestSent ->
        when (cfg.provider) {
            AiProvider.GEMINI -> geminiClient.rewriteReport(
                apiKey = cfg.apiKey,
                model = cfg.model,
                command = command,
                draftReport = draftReport,
                findings = findings,
                previousActions = previousActions,
                treeSummary = treeSummary,
                screenshotBase64 = screenshotBase64,
                connectionHolder = connHolder,
                onHttpRequestSent = onHttpRequestSent
            )
            AiProvider.GROQ -> groqClient.rewriteReport(
                apiKey = cfg.apiKey,
                model = cfg.model,
                command = command,
                draftReport = draftReport,
                findings = findings,
                previousActions = previousActions,
                treeSummary = treeSummary,
                screenshotBase64 = screenshotBase64,
                connectionHolder = connHolder,
                onHttpRequestSent = onHttpRequestSent
            )
            AiProvider.OPENROUTER -> openRouterClient.rewriteReport(
                apiKey = cfg.apiKey,
                model = cfg.model,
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

    private suspend fun executeWithFallback(
        providers: List<ProviderConfig>,
        hasImage: Boolean,
        onStatus: (String) -> Unit,
        request: (ProviderConfig, AtomicReference<HttpURLConnection?>, () -> Unit) -> GeminiClient.Outcome
    ): GeminiClient.Outcome = mutex.withLock {
        val ordered = providers
            .filter { it.apiKey.isNotBlank() }
            .sortedBy { it.provider.ordinal }

        if (ordered.isEmpty()) {
            return@withLock GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.NO_KEY,
                "Missing API key."
            )
        }

        val startIdx = ordered.indexOfFirst { it.provider.ordinal >= activeProvider.ordinal }
            .let { if (it >= 0) it else 0 }

        var idx = startIdx
        var fallbacksUsed = 0
        while (idx < ordered.size) {
            val current = ordered[idx]
            activeProvider = current.provider
            val hasBackup = idx < ordered.lastIndex

            var attempt = 0
            while (true) {
                waitForWindowAndGap(current.provider, onStatus)

                val connHolder = AtomicReference<HttpURLConnection?>(null)
                val job = coroutineContext[Job]
                val handle = job?.invokeOnCompletion { cause ->
                    if (cause != null) {
                        runCatching { connHolder.get()?.disconnect() }
                    }
                }

                val outcome = try {
                    recordCallStart(current.provider)
                    withContext(Dispatchers.IO) {
                        request(current, connHolder) {
                            totalApiCalls.incrementAndGet()
                            if (hasImage) totalImagesSent.incrementAndGet()
                        }
                    }
                } finally {
                    handle?.dispose()
                }

                if (outcome !is GeminiClient.Outcome.Error) return@withLock outcome

                Log.i(
                    AgentConstants.LOG_TAG,
                    "API error provider=${current.provider.displayName} kind=${outcome.kind} http=${outcome.httpCode} attempt=$attempt hasImage=$hasImage fallbacks=$fallbacksUsed"
                )

                val category = ScreenshotPolicy.categorizeError(outcome.kind)
                val fallbackAction = ScreenshotPolicy.decideFallback(category, hasImage, fallbacksUsed)

                when (fallbackAction) {
                    ScreenshotPolicy.FallbackAction.STOP_NO_FALLBACK -> {
                        return@withLock outcome
                    }
                    ScreenshotPolicy.FallbackAction.FALLBACK_ONCE_WITH_IMAGE -> {
                        if (hasBackup) {
                            val next = ordered[idx + 1]
                            activeProvider = next.provider
                            fallbacksUsed++
                            Log.i(
                                AgentConstants.LOG_TAG,
                                "provider_switch from=${current.provider.displayName} to=${next.provider.displayName} reason=$category fallbacks=$fallbacksUsed"
                            )
                            onStatus("${current.provider.displayName} unavailable (${outcome.kind}). Switching to ${next.provider.displayName}…")
                            idx++
                            break
                        }
                        if (category == ScreenshotPolicy.ErrorCategory.TIMEOUT_OR_SERVER && outcome.isRetryable && fallbacksUsed < 1) {
                            fallbacksUsed++
                        } else {
                            return@withLock outcome
                        }
                    }
                    ScreenshotPolicy.FallbackAction.RETRY_OR_FALLBACK -> {
                        if (hasBackup) {
                            val next = ordered[idx + 1]
                            activeProvider = next.provider
                            val switchReason = if (category == ScreenshotPolicy.ErrorCategory.INVALID_KEY_OR_MODEL) {
                                "invalid_key_or_model"
                            } else {
                                "quota_or_rate_limit"
                            }
                            Log.i(
                                AgentConstants.LOG_TAG,
                                "provider_switch from=${current.provider.displayName} to=${next.provider.displayName} reason=$switchReason"
                            )
                            val switchMsg = if (category == ScreenshotPolicy.ErrorCategory.INVALID_KEY_OR_MODEL) {
                                "${current.provider.displayName} unavailable. Switching to ${next.provider.displayName}…"
                            } else {
                                "${current.provider.displayName} limit reached. Switching to ${next.provider.displayName}…"
                            }
                            onStatus(switchMsg)
                            idx++
                            break
                        }
                        if (outcome.kind == GeminiClient.ErrorKind.QUOTA_DAILY || !outcome.isRetryable) {
                            return@withLock outcome
                        }
                    }
                }

                if (!outcome.isRetryable || attempt >= AgentConstants.MAX_API_RETRIES) {
                    return@withLock outcome
                }

                attempt++
                val waitMs = when (outcome.kind) {
                    GeminiClient.ErrorKind.QUOTA_RATE_LIMIT -> {
                        val base = outcome.retryAfterMs
                            ?: AgentConstants.BACKOFF_429_MS.getOrElse(attempt - 1) { 60_000L }
                        base + AgentConstants.RETRY_MARGIN_MS
                    }
                    GeminiClient.ErrorKind.TIMEOUT,
                    GeminiClient.ErrorKind.TRANSIENT_HTTP -> {
                        AgentConstants.BACKOFF_TRANSIENT_MS.getOrElse(attempt - 1) { 10_000L }
                    }
                    else -> return@withLock outcome
                }

                val label = when (outcome.kind) {
                    GeminiClient.ErrorKind.QUOTA_RATE_LIMIT -> "Rate limit (${current.provider.displayName})"
                    GeminiClient.ErrorKind.TIMEOUT -> "Request timed out (${current.provider.displayName})"
                    else -> "Server busy ${current.provider.displayName} (${outcome.httpCode})"
                }
                Log.i(
                    AgentConstants.LOG_TAG,
                    "wait provider=${current.provider.displayName} ms=$waitMs retry=$attempt/${AgentConstants.MAX_API_RETRIES}"
                )
                countdownDelay(waitMs) { remainingSec ->
                    onStatus("$label. Waiting ${remainingSec}s (retry $attempt/${AgentConstants.MAX_API_RETRIES})")
                }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        GeminiClient.Outcome.Error(GeminiClient.ErrorKind.HTTP_ERROR, "Unexpected retry exit.")
    }

    private suspend fun waitForWindowAndGap(provider: AiProvider, onStatus: (String) -> Unit) {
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
                "Rate window (${provider.displayName})"
            } else {
                "Pacing API (${provider.displayName})"
            }
            Log.i(AgentConstants.LOG_TAG, "wait provider=${provider.displayName} ms=$needed")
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
