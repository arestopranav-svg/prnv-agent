package com.prnv.agent.core

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job
import kotlin.math.ceil

/**
 * Single-flight gate for ALL Gemini API calls (normal turns, retries, and report rewrite).
 * Enforces minimum gap, 14 calls / 60s sliding window, 429/500/503 retries, and cancellable waits.
 */
internal class GeminiGate(
    private val client: GeminiClient = GeminiClient()
) {
    private val mutex = Mutex()
    private val callTimestamps = ArrayDeque<Long>()
    private var lastCallAtMs = 0L

    suspend fun callTurn(
        apiKey: String,
        model: String,
        command: String,
        screenshotBase64: String?,
        treeSummary: String,
        previousActions: List<String>,
        findings: List<String>,
        step: Int,
        maxSteps: Int,
        sessionContext: String = "",
        onStatus: (String) -> Unit
    ): GeminiClient.Outcome = executeWithRetries(onStatus) { connHolder ->
        client.nextTurn(
            apiKey = apiKey,
            model = model,
            command = command,
            screenshotBase64 = screenshotBase64,
            treeSummary = treeSummary,
            previousActions = previousActions,
            findings = findings,
            step = step,
            maxSteps = maxSteps,
            sessionContext = sessionContext,
            connectionHolder = connHolder
        )
    }

    suspend fun rewriteReport(
        apiKey: String,
        model: String,
        command: String,
        draftReport: String,
        findings: List<String>,
        previousActions: List<String>,
        treeSummary: String,
        screenshotBase64: String?,
        onStatus: (String) -> Unit
    ): GeminiClient.Outcome = executeWithRetries(onStatus) { connHolder ->
        client.rewriteReport(
            apiKey = apiKey,
            model = model,
            command = command,
            draftReport = draftReport,
            findings = findings,
            previousActions = previousActions,
            treeSummary = treeSummary,
            screenshotBase64 = screenshotBase64,
            connectionHolder = connHolder
        )
    }

    private suspend fun executeWithRetries(
        onStatus: (String) -> Unit,
        request: (AtomicReference<HttpURLConnection?>) -> GeminiClient.Outcome
    ): GeminiClient.Outcome = mutex.withLock {
        var attempt = 0
        while (true) {
            waitForWindowAndGap(onStatus)

            val connHolder = AtomicReference<HttpURLConnection?>(null)
            val job = coroutineContext[Job]
            val handle = job?.invokeOnCompletion { cause ->
                if (cause != null) {
                    runCatching { connHolder.get()?.disconnect() }
                }
            }

            val outcome = try {
                recordCallStart()
                withContext(Dispatchers.IO) {
                    request(connHolder)
                }
            } finally {
                handle?.dispose()
            }

            if (outcome !is GeminiClient.Outcome.Error) return@withLock outcome

            Log.i(
                AgentConstants.LOG_TAG,
                "API error kind=${outcome.kind} http=${outcome.httpCode} attempt=$attempt"
            )

            if (outcome.kind == GeminiClient.ErrorKind.QUOTA_DAILY) {
                return@withLock outcome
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
                GeminiClient.ErrorKind.TRANSIENT_HTTP -> {
                    AgentConstants.BACKOFF_TRANSIENT_MS.getOrElse(attempt - 1) { 10_000L }
                }
                else -> return@withLock outcome
            }

            val label = if (outcome.kind == GeminiClient.ErrorKind.QUOTA_RATE_LIMIT) {
                "Rate limit"
            } else {
                "Server busy (${outcome.httpCode})"
            }
            Log.i(AgentConstants.LOG_TAG, "wait reason=$label ms=$waitMs retry=$attempt/${AgentConstants.MAX_API_RETRIES}")
            countdownDelay(waitMs) { remainingSec ->
                onStatus("$label. Waiting ${remainingSec}s (retry $attempt/${AgentConstants.MAX_API_RETRIES})")
            }
        }
        @Suppress("UNREACHABLE_CODE")
        GeminiClient.Outcome.Error(GeminiClient.ErrorKind.HTTP_ERROR, "Unexpected retry exit.")
    }

    private suspend fun waitForWindowAndGap(onStatus: (String) -> Unit) {
        while (true) {
            val now = SystemClock.elapsedRealtime()
            pruneWindow(now)
            val gapWait = if (lastCallAtMs == 0L) 0L
            else (lastCallAtMs + AgentConstants.MIN_CALL_GAP_MS) - now
            val windowWait = if (callTimestamps.size >= AgentConstants.MAX_CALLS_PER_WINDOW) {
                val oldest = callTimestamps.first()
                (oldest + AgentConstants.WINDOW_DURATION_MS) - now
            } else 0L
            val needed = maxOf(gapWait, windowWait)
            if (needed <= 0L) return

            val reason = if (windowWait >= gapWait && windowWait > 0L) {
                "Rate window (14/min)"
            } else {
                "Pacing API"
            }
            Log.i(AgentConstants.LOG_TAG, "wait reason=$reason ms=$needed")
            countdownDelay(needed) { remainingSec ->
                onStatus("$reason. Waiting ${remainingSec}s…")
            }
        }
    }

    private fun recordCallStart() {
        val now = SystemClock.elapsedRealtime()
        pruneWindow(now)
        lastCallAtMs = now
        callTimestamps.addLast(now)
    }

    private fun pruneWindow(now: Long) {
        val cutoff = now - AgentConstants.WINDOW_DURATION_MS
        while (callTimestamps.isNotEmpty() && callTimestamps.first() <= cutoff) {
            callTimestamps.removeFirst()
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
