package com.prnv.agent.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference

/**
 * OpenAI-compatible vision chat completions client for backup providers (Groq, OpenRouter).
 * Reuses GeminiClient's exact prompts, JSON action schema, report format, and Outcome types.
 * Never logs API keys, headers, prompts, screenshots, or raw error payloads with secrets.
 */
internal class OpenAiCompatClient(
    private val providerLabel: String,
    private val endpointUrl: String,
    private val sendTitleHeader: Boolean = false
) {
    fun nextTurn(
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
        connectionHolder: AtomicReference<HttpURLConnection?>? = null,
        onHttpRequestSent: (() -> Unit)? = null
    ): GeminiClient.Outcome {
        val prompt = GeminiClient.buildTurnPrompt(
            command = command,
            hasScreenshot = !screenshotBase64.isNullOrBlank(),
            treeSummary = treeSummary,
            previousActions = previousActions,
            findings = findings,
            step = step,
            maxSteps = maxSteps,
            sessionContext = sessionContext
        )
        return sendWithJsonFormatFallback(
            apiKey = apiKey,
            model = model,
            systemPrompt = GeminiClient.SYSTEM_PROMPT,
            userPrompt = prompt,
            screenshotBase64 = screenshotBase64,
            temperature = 0.1,
            connectionHolder = connectionHolder,
            onHttpRequestSent = onHttpRequestSent
        ) { jsonText -> GeminiClient.parseTurnJson(jsonText, providerLabel) }
    }

    fun rewriteReport(
        apiKey: String,
        model: String,
        command: String,
        draftReport: String,
        findings: List<String>,
        previousActions: List<String>,
        treeSummary: String,
        screenshotBase64: String?,
        connectionHolder: AtomicReference<HttpURLConnection?>? = null,
        onHttpRequestSent: (() -> Unit)? = null
    ): GeminiClient.Outcome {
        val prompt = GeminiClient.buildReportPrompt(
            command = command,
            draftReport = draftReport,
            findings = findings,
            previousActions = previousActions,
            treeSummary = treeSummary
        )
        return sendWithJsonFormatFallback(
            apiKey = apiKey,
            model = model,
            systemPrompt = GeminiClient.REPORT_SYSTEM_PROMPT,
            userPrompt = prompt,
            screenshotBase64 = screenshotBase64,
            temperature = 0.2,
            connectionHolder = connectionHolder,
            onHttpRequestSent = onHttpRequestSent
        ) { jsonText -> GeminiClient.parseReportJson(jsonText, providerLabel) }
    }

    /** Sends one tiny text-only ping to verify this key/model without starting an agent task or logging the key. */
    fun testConnection(
        apiKey: String,
        model: String,
        connectionHolder: AtomicReference<HttpURLConnection?>? = null
    ): GeminiClient.Outcome {
        val body = JSONObject()
            .put("model", model.trim())
            .put("max_tokens", AgentConstants.VAULT_TEST_MAX_TOKENS)
            .put("temperature", 0.0)
            .put(
                "messages",
                JSONArray().put(JSONObject().put("role", "user").put("content", "ping"))
            )
        return sendPost(apiKey, model, body, connectionHolder, null) { GeminiClient.Outcome.ReportOk("OK") }
    }

    private fun sendWithJsonFormatFallback(
        apiKey: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        temperature: Double,
        connectionHolder: AtomicReference<HttpURLConnection?>?,
        onHttpRequestSent: (() -> Unit)?,
        parser: (String) -> GeminiClient.Outcome
    ): GeminiClient.Outcome {
        val firstBody = buildChatBody(
            model = model.trim(),
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            screenshotBase64 = screenshotBase64,
            temperature = temperature,
            includeJsonFormat = true
        )
        val first = sendPost(apiKey, model, firstBody, connectionHolder, onHttpRequestSent, parser)
        if (first is GeminiClient.Outcome.Error &&
            first.kind == GeminiClient.ErrorKind.BAD_REQUEST &&
            first.message.contains("response_format", ignoreCase = true)
        ) {
            val fallbackBody = buildChatBody(
                model = model.trim(),
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                screenshotBase64 = screenshotBase64,
                temperature = temperature,
                includeJsonFormat = false
            )
            return sendPost(apiKey, model, fallbackBody, connectionHolder, onHttpRequestSent, parser)
        }
        return first
    }

    private fun buildChatBody(
        model: String,
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?,
        temperature: Double,
        includeJsonFormat: Boolean
    ): JSONObject {
        val userContent: Any = if (!screenshotBase64.isNullOrBlank()) {
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", userPrompt))
                .put(
                    JSONObject()
                        .put("type", "image_url")
                        .put(
                            "image_url",
                            JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64")
                        )
                )
        } else {
            userPrompt
        }

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userContent))

        return JSONObject()
            .put("model", model)
            .put("temperature", temperature)
            .put("messages", messages)
            .apply {
                if (includeJsonFormat) {
                    put("response_format", JSONObject().put("type", "json_object"))
                }
            }
    }

    private fun sendPost(
        apiKey: String,
        model: String,
        body: JSONObject,
        connectionHolder: AtomicReference<HttpURLConnection?>?,
        onHttpRequestSent: (() -> Unit)?,
        parser: (String) -> GeminiClient.Outcome
    ): GeminiClient.Outcome {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return GeminiClient.Outcome.Error(GeminiClient.ErrorKind.NO_KEY, "Missing $providerLabel API key.")
        }

        val cleanModel = model.trim()
        if (cleanModel.isEmpty() || !modelRegex.matches(cleanModel)) {
            return GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.NO_MODEL,
                "Invalid $providerLabel model name: \"$cleanModel\"."
            )
        }

        val connection = try {
            (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = AgentConstants.CONNECT_TIMEOUT_MS
                readTimeout = AgentConstants.READ_TIMEOUT_MS
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer $cleanKey")
                if (sendTitleHeader) {
                    setRequestProperty("X-Title", "OLENTU")
                }
            }
        } catch (e: IOException) {
            return GeminiClient.mapNetworkError(e, providerLabel)
        }

        connectionHolder?.set(connection)
        return try {
            onHttpRequestSent?.invoke()
            connection.outputStream.use { out ->
                out.write(body.toString().toByteArray(Charsets.UTF_8))
            }
            val code = connection.responseCode
            val retryAfterHeader = connection.getHeaderField("Retry-After")
            val raw = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()

            if (code !in 200..299) return mapHttpError(code, raw, retryAfterHeader)
            val (jsonText, err) = extractChoiceText(raw)
            if (err != null || jsonText == null) return err!!
            parser(jsonText)
        } catch (_: SocketTimeoutException) {
            GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.TIMEOUT,
                "$providerLabel request timed out. Check your connection and try again.",
                isRetryable = true
            )
        } catch (_: UnknownHostException) {
            GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.NO_INTERNET,
                "No internet connection (could not reach $providerLabel)."
            )
        } catch (_: ConnectException) {
            GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.NO_INTERNET,
                "Could not connect to $providerLabel. Check your network."
            )
        } catch (_: NoRouteToHostException) {
            GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.NO_INTERNET,
                "No internet route to $providerLabel."
            )
        } catch (e: IOException) {
            GeminiClient.mapNetworkError(e, providerLabel)
        } catch (_: JSONException) {
            GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.BAD_RESPONSE,
                "$providerLabel returned invalid JSON."
            )
        } finally {
            connectionHolder?.compareAndSet(connection, null)
            connection.disconnect()
        }
    }

    private fun extractChoiceText(raw: String): Pair<String?, GeminiClient.Outcome.Error?> {
        if (raw.isBlank()) {
            return null to GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.BAD_RESPONSE,
                "$providerLabel returned an empty response."
            )
        }
        val root = JSONObject(raw)
        val choices = root.optJSONArray("choices")
        if (choices == null || choices.length() == 0) {
            return null to GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.BAD_RESPONSE,
                "$providerLabel returned no action choices."
            )
        }
        val firstChoice = choices.optJSONObject(0)
        val finishReason = firstChoice?.optString("finish_reason").orEmpty()
        if (finishReason.equals("content_filter", ignoreCase = true)) {
            return null to GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.CONTENT_BLOCKED,
                "$providerLabel blocked the response (content_filter)."
            )
        }
        val message = firstChoice?.optJSONObject("message")
            ?: return null to GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.BAD_RESPONSE,
                "$providerLabel response had no message content."
            )
        val content = message.opt("content")
        val text = when (content) {
            is String -> content.trim()
            is JSONArray -> buildString {
                for (i in 0 until content.length()) {
                    val part = content.optJSONObject(i) ?: continue
                    val partText = part.optString("text").orEmpty()
                    if (partText.isNotEmpty()) append(partText)
                }
            }.trim()
            else -> ""
        }
        return if (text.isEmpty()) {
            null to GeminiClient.Outcome.Error(
                GeminiClient.ErrorKind.BAD_RESPONSE,
                "$providerLabel returned empty text."
            )
        } else {
            GeminiClient.stripCodeFence(text) to null
        }
    }

    private fun mapHttpError(code: Int, raw: String, retryAfterHeader: String?): GeminiClient.Outcome {
        val errorObj = runCatching { JSONObject(raw).optJSONObject("error") }.getOrNull()
        val apiMessage = sanitizeErrorMessage(errorObj?.optString("message").orEmpty())
        val apiType = errorObj?.optString("type").orEmpty()
        val apiCode = errorObj?.optString("code").orEmpty()

        val isModelUnavailable = code == 404 ||
            apiMessage.contains("model_not_found", ignoreCase = true) ||
            apiMessage.contains("does not exist", ignoreCase = true) ||
            apiMessage.contains("decommissioned", ignoreCase = true) ||
            apiMessage.contains("deprecated", ignoreCase = true) ||
            apiCode.equals("model_not_found", ignoreCase = true)

        if (isModelUnavailable) {
            return GeminiClient.Outcome.Error(
                kind = GeminiClient.ErrorKind.MODEL_NOT_FOUND,
                message = "$providerLabel model not available: ${apiMessage.ifBlank { "HTTP $code" }}",
                httpCode = code,
                isRetryable = false
            )
        }

        if (code == 401 || code == 403 ||
            apiMessage.contains("invalid api key", ignoreCase = true) ||
            apiMessage.contains("authentication", ignoreCase = true)
        ) {
            return GeminiClient.Outcome.Error(
                kind = GeminiClient.ErrorKind.WRONG_KEY,
                message = "$providerLabel rejected API key: ${apiMessage.ifBlank { "HTTP $code" }}",
                httpCode = code,
                isRetryable = false
            )
        }

        val isQuotaOrRateLimit = code == 429 ||
            apiType.contains("rate_limit", ignoreCase = true) ||
            apiType.contains("quota", ignoreCase = true) ||
            apiCode.contains("rate_limit", ignoreCase = true) ||
            apiCode.contains("insufficient_quota", ignoreCase = true) ||
            apiMessage.contains("quota", ignoreCase = true) ||
            apiMessage.contains("rate limit", ignoreCase = true)

        if (isQuotaOrRateLimit) {
            val isDaily = GeminiClient.isPerDayQuota(null, apiMessage) ||
                apiCode.contains("insufficient_quota", ignoreCase = true) ||
                apiMessage.contains("daily", ignoreCase = true) ||
                apiMessage.contains("per day", ignoreCase = true) ||
                apiMessage.contains("TPD", ignoreCase = false) ||
                apiMessage.contains("RPD", ignoreCase = false)
            if (isDaily) {
                return GeminiClient.Outcome.Error(
                    kind = GeminiClient.ErrorKind.QUOTA_DAILY,
                    message = "$providerLabel daily quota reached",
                    httpCode = code,
                    isRetryable = false
                )
            }
            val retryMs = GeminiClient.parseRetryDelayMs(retryAfterHeader, null, apiMessage)
            return GeminiClient.Outcome.Error(
                kind = GeminiClient.ErrorKind.QUOTA_RATE_LIMIT,
                message = "$providerLabel rate limit reached: ${apiMessage.ifBlank { "HTTP $code" }}",
                httpCode = code,
                retryAfterMs = retryMs,
                isRetryable = true
            )
        }

        if (code == 413) {
            return GeminiClient.Outcome.Error(
                kind = GeminiClient.ErrorKind.PAYLOAD_TOO_LARGE,
                message = "$providerLabel request payload too large: ${apiMessage.ifBlank { "HTTP 413" }}",
                httpCode = code,
                isRetryable = false
            )
        }

        if (code == 400) {
            return GeminiClient.Outcome.Error(
                kind = GeminiClient.ErrorKind.BAD_REQUEST,
                message = "$providerLabel invalid request: ${apiMessage.ifBlank { "HTTP 400" }}",
                httpCode = code,
                isRetryable = false
            )
        }

        if (code == 500 || code == 502 || code == 503) {
            return GeminiClient.Outcome.Error(
                kind = GeminiClient.ErrorKind.TRANSIENT_HTTP,
                message = "$providerLabel server busy: ${apiMessage.ifBlank { "HTTP $code" }}",
                httpCode = code,
                isRetryable = true
            )
        }

        return GeminiClient.Outcome.Error(
            kind = GeminiClient.ErrorKind.HTTP_ERROR,
            message = "$providerLabel HTTP $code error: ${apiMessage.ifBlank { "request failed" }}",
            httpCode = code,
            isRetryable = false
        )
    }

    /** Ensure error messages never accidentally echo back bearer tokens or long keys. */
    private fun sanitizeErrorMessage(raw: String): String =
        ApiKeyRedactor.redact(raw).trim()

    companion object {
        private val modelRegex = Regex("[A-Za-z0-9._/:+-]+")
    }
}
