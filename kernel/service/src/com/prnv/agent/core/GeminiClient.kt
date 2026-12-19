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

/** Direct Gemini REST client using HttpURLConnection and org.json. Never logs the API key. */
internal class GeminiClient {
    data class Action(
        val type: String,
        val x: Int = 0,
        val y: Int = 0,
        val x2: Int = 0,
        val y2: Int = 0,
        val text: String = "",
        val pkg: String = "",
        val reason: String = ""
    ) {
        fun summary(): String = when (type) {
            "tap" -> "tap($x,$y)${reasonSuffix()}"
            "swipe" -> "swipe($x,$y->$x2,$y2)${reasonSuffix()}"
            "type" -> "type(${text.length} chars)${reasonSuffix()}"
            "open_app" -> "open_app($pkg)${reasonSuffix()}"
            else -> "$type${reasonSuffix()}"
        }

        private fun reasonSuffix() = if (reason.isNotBlank()) " [$reason]" else ""
    }

    sealed class Outcome {
        data class Ok(val action: Action) : Outcome()
        data class Error(val kind: ErrorKind, val message: String) : Outcome()
    }

    enum class ErrorKind {
        NO_KEY,
        WRONG_KEY,
        NO_MODEL,
        MODEL_NOT_FOUND,
        NO_INTERNET,
        QUOTA,
        BAD_RESPONSE,
        HTTP_ERROR
    }

    fun nextAction(
        apiKey: String,
        model: String,
        command: String,
        screenshotBase64: String,
        treeSummary: String,
        previousActions: List<String>,
        step: Int,
        maxSteps: Int
    ): Outcome {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return Outcome.Error(ErrorKind.NO_KEY, "Missing Gemini API key.")

        val cleanModel = model.trim()
        if (cleanModel.isEmpty() || !modelRegex.matches(cleanModel)) {
            return Outcome.Error(ErrorKind.NO_MODEL, "Invalid model name: \"$cleanModel\".")
        }

        val endpoint = "$BASE_URL/$cleanModel:generateContent"
        val body = buildRequestBody(command, screenshotBase64, treeSummary, previousActions, step, maxSteps)

        val connection = try {
            (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", cleanKey)
            }
        } catch (e: IOException) {
            return mapNetworkError(e)
        }

        return try {
            connection.outputStream.use { out ->
                out.write(body.toString().toByteArray(Charsets.UTF_8))
            }
            val code = connection.responseCode
            val raw = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()

            if (code !in 200..299) return mapHttpError(code, raw)
            parseActionResponse(raw)
        } catch (e: SocketTimeoutException) {
            Outcome.Error(ErrorKind.NO_INTERNET, "Gemini request timed out. Check your connection and try again.")
        } catch (e: UnknownHostException) {
            Outcome.Error(ErrorKind.NO_INTERNET, "No internet connection (could not reach Gemini).")
        } catch (e: ConnectException) {
            Outcome.Error(ErrorKind.NO_INTERNET, "Could not connect to Gemini. Check your network.")
        } catch (e: NoRouteToHostException) {
            Outcome.Error(ErrorKind.NO_INTERNET, "No internet route to Gemini.")
        } catch (e: IOException) {
            mapNetworkError(e)
        } catch (e: JSONException) {
            Outcome.Error(ErrorKind.BAD_RESPONSE, "Gemini returned invalid JSON.")
        } finally {
            connection.disconnect()
        }
    }

    private fun buildRequestBody(
        command: String,
        screenshotBase64: String,
        treeSummary: String,
        previousActions: List<String>,
        step: Int,
        maxSteps: Int
    ): JSONObject {
        val history = if (previousActions.isEmpty()) "None"
        else previousActions.mapIndexed { idx, entry -> "${idx + 1}. $entry" }.joinToString("\n")

        val prompt = buildString {
            appendLine("User command: $command")
            appendLine("Step: $step of $maxSteps")
            appendLine("Previous actions:")
            appendLine(history)
            appendLine()
            appendLine("Visible UI tree summary (bounds are real screen pixels; use 0-1000 relative coordinates for actions):")
            appendLine(treeSummary)
            appendLine()
            appendLine("Return ONLY one JSON object for the single next action.")
        }

        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", screenshotBase64)
                )
            )

        return JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT)))
            )
            .put(
                "contents",
                JSONArray().put(JSONObject().put("role", "user").put("parts", parts))
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.1)
                    .put("responseMimeType", "application/json")
            )
    }

    private fun parseActionResponse(raw: String): Outcome {
        if (raw.isBlank()) return Outcome.Error(ErrorKind.BAD_RESPONSE, "Gemini returned an empty response.")
        val root = JSONObject(raw)
        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            val detail = if (blockReason.isNotBlank()) "Gemini blocked the request ($blockReason)."
            else "Gemini returned no action candidates."
            return Outcome.Error(ErrorKind.BAD_RESPONSE, detail)
        }
        val first = candidates.getJSONObject(0)
        val contentParts = first.optJSONObject("content")?.optJSONArray("parts")
            ?: return Outcome.Error(ErrorKind.BAD_RESPONSE, "Gemini response had no content parts.")
        val text = buildString {
            for (i in 0 until contentParts.length()) {
                val partText = contentParts.optJSONObject(i)?.optString("text").orEmpty()
                if (partText.isNotEmpty()) append(partText)
            }
        }.trim()
        if (text.isEmpty()) return Outcome.Error(ErrorKind.BAD_RESPONSE, "Gemini returned empty text.")

        val jsonText = stripCodeFence(text)
        val obj = try {
            JSONObject(jsonText)
        } catch (_: JSONException) {
            return Outcome.Error(ErrorKind.BAD_RESPONSE, "Gemini did not return valid action JSON.")
        }

        val action = obj.optString("action").trim().lowercase()
        if (action !in ALLOWED_ACTIONS) {
            return Outcome.Error(ErrorKind.BAD_RESPONSE, "Gemini returned unknown action: \"$action\".")
        }

        val parsed = Action(
            type = action,
            x = obj.optInt("x", 0).coerceIn(0, 1000),
            y = obj.optInt("y", 0).coerceIn(0, 1000),
            x2 = obj.optInt("x2", 0).coerceIn(0, 1000),
            y2 = obj.optInt("y2", 0).coerceIn(0, 1000),
            text = obj.optString("text", ""),
            pkg = obj.optString("package", "").trim(),
            reason = obj.optString("reason", "").trim()
        )
        return Outcome.Ok(parsed)
    }

    private fun stripCodeFence(value: String): String {
        val trimmed = value.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        val closing = trimmed.lastIndexOf("```")
        return if (firstNewline >= 0 && closing > firstNewline) {
            trimmed.substring(firstNewline + 1, closing).trim()
        } else trimmed
    }

    private fun mapHttpError(code: Int, raw: String): Outcome {
        val apiMessage = runCatching {
            JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")
        val apiStatus = runCatching {
            JSONObject(raw).optJSONObject("error")?.optString("status").orEmpty()
        }.getOrDefault("")

        val isBadKey = code == 401 || code == 403 ||
            apiMessage.contains("API key", ignoreCase = true) ||
            apiMessage.contains("API_KEY_INVALID", ignoreCase = true) ||
            apiStatus.equals("UNAUTHENTICATED", ignoreCase = true)

        return when {
            isBadKey -> Outcome.Error(
                ErrorKind.WRONG_KEY,
                apiMessage.ifBlank { "Invalid or unauthorized Gemini API key (HTTP $code)." }
            )
            code == 429 -> Outcome.Error(
                ErrorKind.QUOTA,
                apiMessage.ifBlank { "Gemini quota or rate limit exceeded (HTTP 429)." }
            )
            code == 404 -> Outcome.Error(
                ErrorKind.MODEL_NOT_FOUND,
                apiMessage.ifBlank { "Gemini model not found (HTTP 404)." }
            )
            else -> Outcome.Error(
                ErrorKind.HTTP_ERROR,
                apiMessage.ifBlank { "Gemini HTTP $code error." }
            )
        }
    }

    private fun mapNetworkError(e: IOException): Outcome {
        val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        return Outcome.Error(ErrorKind.NO_INTERNET, "Network error talking to Gemini: $detail")
    }

    companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 35_000
        private val modelRegex = Regex("[A-Za-z0-9._-]+")
        private val ALLOWED_ACTIONS = setOf(
            "tap", "swipe", "type", "back", "home", "open_app", "wait", "done", "ask"
        )

        private const val SYSTEM_PROMPT = """You are Anisha, an Android phone automation agent.
You receive the user's command, a screenshot of the current screen, a compact accessibility tree summary, and previous actions.
Respond with ONLY one JSON object, no markdown, matching this exact schema:
{"action":"tap|swipe|type|back|home|open_app|wait|done|ask","x":0,"y":0,"x2":0,"y2":0,"text":"","package":"","reason":""}
Rules:
- Coordinates x, y, x2, y2 are integers from 0 to 1000 relative to the screenshot (0,0 top-left; 1000,1000 bottom-right).
- Choose exactly ONE next action.
- Use "type" only when the target text input is already focused or right after tapping it.
- Use "open_app" with the Android package name (e.g. com.android.settings) to open apps directly when known.
- Use "done" when the user's command is fully completed.
- Use "ask" IMMEDIATELY before sending any message/email/post, deleting anything, paying, buying, confirming a purchase/order, transferring money, or installing/uninstalling an app.
- NEVER type passwords, PINs, CVVs, or OTP/verification codes. Use "ask" instead.
- Keep "reason" short and honest."""
    }
}
