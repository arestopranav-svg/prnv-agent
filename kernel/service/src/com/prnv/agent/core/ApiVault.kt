package com.prnv.agent.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil

/**
 * Pure Kotlin Multi-Key API Vault, masking, redaction, migration, status calculation,
 * and bounded key-rotation policy for Update 5. Zero Android dependencies.
 */
enum class VaultProvider(
    val id: String,
    val displayName: String,
    val maxSlots: Int,
    val defaultModel: String
) {
    GEMINI("gemini", "Gemini", AgentConstants.VAULT_GEMINI_SLOTS, AgentConstants.DEFAULT_MODEL),
    GROQ("groq", "Groq", AgentConstants.VAULT_GROQ_SLOTS, AgentConstants.DEFAULT_GROQ_MODEL),
    OPENROUTER("openrouter", "OpenRouter", AgentConstants.VAULT_OPENROUTER_SLOTS, AgentConstants.DEFAULT_OPENROUTER_MODEL);

    companion object {
        fun fromId(id: String): VaultProvider? = entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

enum class SlotStatus {
    EMPTY,
    READY,
    COOLDOWN,
    INVALID,
    DISABLED
}

data class ApiKeySlot(
    val provider: VaultProvider,
    val index: Int,
    val apiKey: String = "",
    val model: String = provider.defaultModel,
    val enabled: Boolean = true,
    val cooldownUntilMs: Long = 0L,
    val invalid: Boolean = false,
    val visionUnsupported: Boolean = false
) {
    val label: String get() = "${provider.displayName} $index"
    val slotKey: String get() = "${provider.id}:$index"
    val hasKey: Boolean get() = apiKey.trim().isNotEmpty()
    val effectiveModel: String get() = model.trim().ifEmpty { provider.defaultModel }
    fun maskedKey(): String = ApiKeyRedactor.maskLastFour(apiKey)
}

data class SlotStatusInfo(
    val status: SlotStatus,
    val text: String,
    val remainingSeconds: Int = 0
)

data class SlotAttemptRecord(
    val provider: VaultProvider,
    val index: Int,
    val outcomeSummary: String,
    val cooldownRemainingSeconds: Int = 0
) {
    val label: String get() = "${provider.displayName} $index"
}

enum class VaultErrorAction {
    COOLDOWN_AND_NEXT,
    INVALID_AND_NEXT,
    SKIP_VISION_AND_NEXT,
    RETRY_TIMEOUT_ONCE_THEN_NEXT,
    NEXT_SLOT,
    STOP_IMMEDIATELY
}

object ApiKeyRedactor {
    // Covers Gemini (AIza...), Groq (gsk_...), OpenRouter (sk-or-v1-... / sk-or-...), generic sk-..., Bearer, and key headers/params.
    val secretKeyRegex = Regex(
        """(?:\bAIza[0-9A-Za-z_\-]{12,}|\bgsk_[0-9A-Za-z_\-]{12,}|\bsk-or-(?:v\d+-)?[0-9A-Za-z_\-]{12,}|\bsk-[0-9A-Za-z_\-]{12,}|\bBearer\s+[0-9A-Za-z._\-]{8,}|\bx-goog-api-key\s*[:=]\s*\S+|\bapi[_\-]?key\s*[:=]\s*\S+)""",
        RegexOption.IGNORE_CASE
    )

    fun redact(raw: String): String {
        if (raw.isEmpty()) return raw
        return secretKeyRegex.replace(raw, "[redacted]")
    }

    fun containsSecretKey(raw: String): Boolean = secretKeyRegex.containsMatchIn(raw)

    /** Displays only the last 4 characters when saved. Keys of 4 chars or fewer are fully masked. */
    fun maskLastFour(rawKey: String): String {
        val clean = rawKey.trim()
        if (clean.isEmpty()) return ""
        if (clean.length <= 4) return "••••"
        return "••••${clean.takeLast(4)}"
    }
}

object ApiVaultPolicy {
    private const val VAULT_SCHEMA_VERSION = 1

    private val visionUnsupportedHints = listOf(
        "does not support image",
        "does not support vision",
        "not support images",
        "not a vision model",
        "image input is not supported",
        "image_url",
        "multimodal",
        "modality",
        "vision is not supported",
        "images are not supported",
        "cannot process images",
        "unsupported content type"
    )

    private val invalidKeyHints = listOf(
        "api key",
        "api_key",
        "api_key_invalid",
        "invalid key",
        "invalid_api_key",
        "unauthenticated",
        "unauthorized",
        "permission denied",
        "forbidden",
        "credential",
        "authentication"
    )

    fun createEmptySlots(): List<ApiKeySlot> = buildList {
        for (provider in VaultProvider.entries) {
            for (i in 1..provider.maxSlots) {
                add(ApiKeySlot(provider = provider, index = i, model = provider.defaultModel))
            }
        }
    }

    fun normalizeSlots(existing: List<ApiKeySlot>): List<ApiKeySlot> {
        val byKey = existing.associateBy { it.slotKey }
        return createEmptySlots().map { template ->
            val found = byKey[template.slotKey]
            if (found == null) template
            else template.copy(
                apiKey = found.apiKey.trim(),
                model = found.model.trim().ifEmpty { template.provider.defaultModel },
                enabled = found.enabled,
                cooldownUntilMs = found.cooldownUntilMs.coerceAtLeast(0L),
                invalid = found.invalid,
                visionUnsupported = found.visionUnsupported
            )
        }
    }

    /** Migrates existing single Gemini, Groq, and OpenRouter keys/models into Slot 1 of each provider. */
    fun migrateFromLegacy(
        geminiKey: String,
        geminiModel: String,
        groqKey: String,
        groqModel: String,
        openRouterKey: String,
        openRouterModel: String
    ): List<ApiKeySlot> {
        var slots = createEmptySlots()
        if (geminiKey.trim().isNotEmpty() || geminiModel.trim().isNotEmpty()) {
            slots = updateSlot(
                slots,
                VaultProvider.GEMINI,
                index = 1,
                apiKey = geminiKey.trim(),
                model = geminiModel.trim().ifEmpty { VaultProvider.GEMINI.defaultModel },
                enabled = true
            )
        }
        if (groqKey.trim().isNotEmpty() || groqModel.trim().isNotEmpty()) {
            slots = updateSlot(
                slots,
                VaultProvider.GROQ,
                index = 1,
                apiKey = groqKey.trim(),
                model = groqModel.trim().ifEmpty { VaultProvider.GROQ.defaultModel },
                enabled = true
            )
        }
        if (openRouterKey.trim().isNotEmpty() || openRouterModel.trim().isNotEmpty()) {
            slots = updateSlot(
                slots,
                VaultProvider.OPENROUTER,
                index = 1,
                apiKey = openRouterKey.trim(),
                model = openRouterModel.trim().ifEmpty { VaultProvider.OPENROUTER.defaultModel },
                enabled = true
            )
        }
        return slots
    }

    fun updateSlot(
        slots: List<ApiKeySlot>,
        provider: VaultProvider,
        index: Int,
        apiKey: String? = null,
        model: String? = null,
        enabled: Boolean? = null
    ): List<ApiKeySlot> = normalizeSlots(slots).map { slot ->
        if (slot.provider != provider || slot.index != index) return@map slot
        val newKey = apiKey?.trim() ?: slot.apiKey
        val newModel = model?.trim()?.ifEmpty { provider.defaultModel } ?: slot.model
        val edited = (apiKey != null && newKey != slot.apiKey) || (model != null && newModel != slot.model)
        slot.copy(
            apiKey = newKey,
            model = newModel,
            enabled = enabled ?: slot.enabled,
            invalid = if (edited) false else slot.invalid,
            cooldownUntilMs = if (edited) 0L else slot.cooldownUntilMs,
            visionUnsupported = if (edited) false else slot.visionUnsupported
        )
    }

    fun clearSlot(slots: List<ApiKeySlot>, provider: VaultProvider, index: Int): List<ApiKeySlot> =
        normalizeSlots(slots).map { slot ->
            if (slot.provider != provider || slot.index != index) slot
            else slot.copy(
                apiKey = "",
                enabled = true,
                cooldownUntilMs = 0L,
                invalid = false,
                visionUnsupported = false
            )
        }

    fun markCooldown(
        slots: List<ApiKeySlot>,
        provider: VaultProvider,
        index: Int,
        cooldownUntilMs: Long
    ): List<ApiKeySlot> = normalizeSlots(slots).map { slot ->
        if (slot.provider != provider || slot.index != index) slot
        else slot.copy(cooldownUntilMs = maxOf(slot.cooldownUntilMs, cooldownUntilMs))
    }

    fun markInvalid(
        slots: List<ApiKeySlot>,
        provider: VaultProvider,
        index: Int
    ): List<ApiKeySlot> = normalizeSlots(slots).map { slot ->
        if (slot.provider != provider || slot.index != index) slot
        else slot.copy(invalid = true)
    }

    fun markVisionUnsupported(
        slots: List<ApiKeySlot>,
        provider: VaultProvider,
        index: Int
    ): List<ApiKeySlot> = normalizeSlots(slots).map { slot ->
        if (slot.provider != provider || slot.index != index) slot
        else slot.copy(visionUnsupported = true)
    }

    fun slotStatus(slot: ApiKeySlot, nowMs: Long): SlotStatusInfo {
        if (!slot.hasKey) return SlotStatusInfo(SlotStatus.EMPTY, "Empty")
        if (!slot.enabled) return SlotStatusInfo(SlotStatus.DISABLED, "Disabled")
        if (slot.invalid) return SlotStatusInfo(SlotStatus.INVALID, "Invalid")
        val remainingMs = slot.cooldownUntilMs - nowMs
        if (remainingMs > 0L) {
            val sec = ceil(remainingMs / 1000.0).toInt().coerceAtLeast(1)
            return SlotStatusInfo(SlotStatus.COOLDOWN, "Cooldown (${formatDuration(sec)})", sec)
        }
        return SlotStatusInfo(SlotStatus.READY, "Ready")
    }

    fun formatDuration(totalSeconds: Int): String {
        val s = totalSeconds.coerceAtLeast(0)
        val mins = s / 60
        val secs = s % 60
        return when {
            mins >= 60 -> {
                val hrs = mins / 60
                val remM = mins % 60
                if (remM > 0) "${hrs}h ${remM}m" else "${hrs}h"
            }
            mins > 0 -> if (secs > 0) "${mins}m ${secs}s" else "${mins}m"
            else -> "${secs}s"
        }
    }

    /**
     * Strict rotation order: all eligible Gemini slots (1..6), then Groq (1..3), then OpenRouter (1..3).
     * Automatically treats expired cooldowns as ready. Skips vision-unsupported slots when [requireVision] is true.
     */
    fun orderedCandidates(
        slots: List<ApiKeySlot>,
        nowMs: Long,
        requireVision: Boolean = false
    ): List<ApiKeySlot> = normalizeSlots(slots)
        .filter { slot ->
            slotStatus(slot, nowMs).status == SlotStatus.READY &&
                (!requireVision || !slot.visionUnsupported)
        }
        .sortedWith(compareBy<ApiKeySlot> { it.provider.ordinal }.thenBy { it.index })

    fun skippedVisionSlots(slots: List<ApiKeySlot>, nowMs: Long): List<ApiKeySlot> =
        normalizeSlots(slots)
            .filter { slotStatus(it, nowMs).status == SlotStatus.READY && it.visionUnsupported }
            .sortedWith(compareBy<ApiKeySlot> { it.provider.ordinal }.thenBy { it.index })

    fun hasAnyConfiguredKey(slots: List<ApiKeySlot>): Boolean =
        slots.any { it.hasKey && it.enabled && !it.invalid }

    fun readySummary(slots: List<ApiKeySlot>, nowMs: Long): String {
        val ready = orderedCandidates(slots, nowMs, requireVision = false)
        if (ready.isEmpty()) return "No ready keys"
        val preview = ready.take(2).joinToString(", ") { it.label }
        val extra = if (ready.size > 2) " +${ready.size - 2}" else ""
        return "${ready.size} ready · $preview$extra"
    }

    internal fun isVisionUnsupportedError(kind: GeminiClient.ErrorKind, message: String, hasImage: Boolean): Boolean {
        if (!hasImage) return false
        if (kind != GeminiClient.ErrorKind.BAD_REQUEST && kind != GeminiClient.ErrorKind.HTTP_ERROR) return false
        val lower = message.lowercase()
        return visionUnsupportedHints.any { lower.contains(it) }
    }

    internal fun classifyErrorForVault(
        kind: GeminiClient.ErrorKind,
        httpCode: Int,
        message: String,
        hasImage: Boolean
    ): VaultErrorAction {
        if (isVisionUnsupportedError(kind, message, hasImage)) {
            return VaultErrorAction.SKIP_VISION_AND_NEXT
        }
        return when (kind) {
            GeminiClient.ErrorKind.QUOTA_RATE_LIMIT,
            GeminiClient.ErrorKind.QUOTA_DAILY -> VaultErrorAction.COOLDOWN_AND_NEXT

            GeminiClient.ErrorKind.WRONG_KEY -> VaultErrorAction.INVALID_AND_NEXT

            GeminiClient.ErrorKind.BAD_REQUEST -> {
                val lower = message.lowercase()
                if (invalidKeyHints.any { lower.contains(it) }) VaultErrorAction.INVALID_AND_NEXT
                else VaultErrorAction.STOP_IMMEDIATELY
            }

            GeminiClient.ErrorKind.NO_KEY,
            GeminiClient.ErrorKind.NO_MODEL,
            GeminiClient.ErrorKind.MODEL_NOT_FOUND -> VaultErrorAction.INVALID_AND_NEXT

            GeminiClient.ErrorKind.TIMEOUT -> VaultErrorAction.RETRY_TIMEOUT_ONCE_THEN_NEXT
            GeminiClient.ErrorKind.TRANSIENT_HTTP -> VaultErrorAction.NEXT_SLOT
            GeminiClient.ErrorKind.NO_INTERNET -> VaultErrorAction.STOP_IMMEDIATELY
            GeminiClient.ErrorKind.PAYLOAD_TOO_LARGE,
            GeminiClient.ErrorKind.CONTENT_BLOCKED,
            GeminiClient.ErrorKind.BAD_RESPONSE -> VaultErrorAction.STOP_IMMEDIATELY
            GeminiClient.ErrorKind.HTTP_ERROR -> when {
                httpCode == 429 -> VaultErrorAction.COOLDOWN_AND_NEXT
                httpCode == 401 || httpCode == 403 -> VaultErrorAction.INVALID_AND_NEXT
                httpCode == 400 && invalidKeyHints.any { message.lowercase().contains(it) } -> VaultErrorAction.INVALID_AND_NEXT
                else -> VaultErrorAction.STOP_IMMEDIATELY
            }
        }
    }

    internal fun computeCooldownMs(error: GeminiClient.Outcome.Error): Long {
        val raw = when (error.kind) {
            GeminiClient.ErrorKind.QUOTA_DAILY -> AgentConstants.VAULT_COOLDOWN_DAILY_MS
            else -> (error.retryAfterMs?.takeIf { it > 0L } ?: AgentConstants.VAULT_COOLDOWN_RATE_LIMIT_MS)
        }
        return raw.coerceIn(1_000L, AgentConstants.VAULT_COOLDOWN_MAX_MS)
    }

    fun formatExhaustedReport(
        allSlots: List<ApiKeySlot>,
        attempts: List<SlotAttemptRecord>,
        nowMs: Long
    ): String {
        val sb = StringBuilder()
        sb.append("All API key slots exhausted.")
        if (attempts.isNotEmpty()) {
            sb.append(" Tried: ")
            sb.append(
                attempts.joinToString(", ") { a ->
                    if (a.cooldownRemainingSeconds > 0) {
                        "${a.label} (${a.outcomeSummary}, cooldown ${formatDuration(a.cooldownRemainingSeconds)})"
                    } else {
                        "${a.label} (${a.outcomeSummary})"
                    }
                }
            )
            sb.append('.')
        }
        val cooling = normalizeSlots(allSlots)
            .mapNotNull { slot ->
                val info = slotStatus(slot, nowMs)
                if (info.status == SlotStatus.COOLDOWN) "${slot.label} (${formatDuration(info.remainingSeconds)})" else null
            }
        if (cooling.isNotEmpty() && attempts.none { it.cooldownRemainingSeconds > 0 }) {
            sb.append(" Cooling down: ").append(cooling.joinToString(", ")).append('.')
        }
        return ApiKeyRedactor.redact(sb.toString())
    }

    fun encodeSlots(slots: List<ApiKeySlot>): String {
        val normalized = normalizeSlots(slots)
        val arr = JSONArray()
        for (slot in normalized) {
            arr.put(
                JSONObject()
                    .put("provider", slot.provider.id)
                    .put("index", slot.index)
                    .put("apiKey", slot.apiKey)
                    .put("model", slot.model)
                    .put("enabled", slot.enabled)
                    .put("cooldownUntilMs", slot.cooldownUntilMs)
                    .put("invalid", slot.invalid)
                    .put("visionUnsupported", slot.visionUnsupported)
            )
        }
        return JSONObject()
            .put("version", VAULT_SCHEMA_VERSION)
            .put("slots", arr)
            .toString()
    }

    fun decodeSlots(raw: String?): List<ApiKeySlot> {
        if (raw.isNullOrBlank()) return createEmptySlots()
        return try {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("slots") ?: return createEmptySlots()
            val parsed = mutableListOf<ApiKeySlot>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val provider = VaultProvider.fromId(obj.optString("provider")) ?: continue
                val index = obj.optInt("index", -1)
                if (index !in 1..provider.maxSlots) continue
                parsed.add(
                    ApiKeySlot(
                        provider = provider,
                        index = index,
                        apiKey = obj.optString("apiKey", ""),
                        model = obj.optString("model", provider.defaultModel),
                        enabled = obj.optBoolean("enabled", true),
                        cooldownUntilMs = obj.optLong("cooldownUntilMs", 0L),
                        invalid = obj.optBoolean("invalid", false),
                        visionUnsupported = obj.optBoolean("visionUnsupported", false)
                    )
                )
            }
            normalizeSlots(parsed)
        } catch (_: Exception) {
            createEmptySlots()
        }
    }

    /** Formats a single-slot connection test result for the API Keys page without leaking any key. */
    internal fun formatTestResult(outcome: GeminiClient.Outcome): Pair<Boolean, String> = when (outcome) {
        is GeminiClient.Outcome.Ok, is GeminiClient.Outcome.ReportOk -> true to "OK"
        is GeminiClient.Outcome.Error -> false to when (outcome.kind) {
            GeminiClient.ErrorKind.NO_KEY -> "Empty key"
            GeminiClient.ErrorKind.WRONG_KEY -> "Invalid key"
            GeminiClient.ErrorKind.MODEL_NOT_FOUND, GeminiClient.ErrorKind.NO_MODEL -> "Invalid model"
            GeminiClient.ErrorKind.QUOTA_RATE_LIMIT -> "Rate limit"
            GeminiClient.ErrorKind.QUOTA_DAILY -> "Daily limit"
            GeminiClient.ErrorKind.NO_INTERNET, GeminiClient.ErrorKind.TIMEOUT -> "Network error"
            GeminiClient.ErrorKind.BAD_REQUEST -> {
                if (invalidKeyHints.any { outcome.message.lowercase().contains(it) }) "Invalid key"
                else "Request error (HTTP ${outcome.httpCode})"
            }
            else -> "Error (HTTP ${outcome.httpCode})"
        }
    }
}

/**
 * Pure Kotlin rotation runner used by GeminiGate and pure JVM unit tests.
 * Handles strict slot order, 429 cooldowns, invalid key skipping, single timeout retry,
 * vision-unsupported skipping, and bounded total attempts per step.
 */
internal class ApiVaultRotator(
    initialSlots: List<ApiKeySlot> = ApiVaultPolicy.createEmptySlots(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onSlotUpdated: ((ApiKeySlot) -> Unit)? = null
) {
    private var slots: List<ApiKeySlot> = ApiVaultPolicy.normalizeSlots(initialSlots)

    @Volatile
    var activeSlotLabel: String = ""
        private set

    fun snapshotSlots(): List<ApiKeySlot> = slots

    fun syncSlots(next: List<ApiKeySlot>) {
        slots = ApiVaultPolicy.normalizeSlots(next)
    }

    suspend fun execute(
        hasImage: Boolean,
        maxTotalAttempts: Int = AgentConstants.VAULT_MAX_ATTEMPTS_PER_STEP,
        onStatus: (String) -> Unit = {},
        onLog: (String) -> Unit = {},
        invoke: suspend (ApiKeySlot) -> GeminiClient.Outcome
    ): GeminiClient.Outcome {
        val startNow = clockMs()
        if (hasImage) {
            ApiVaultPolicy.skippedVisionSlots(slots, startNow).forEach { skipped ->
                onLog("skip_vision slot=${skipped.label} reason=vision_unsupported")
            }
        }
        val candidates = ApiVaultPolicy.orderedCandidates(slots, startNow, requireVision = hasImage)
        if (candidates.isEmpty()) {
            val allWithKeys = slots.filter { it.hasKey && it.enabled }
            return if (allWithKeys.isEmpty()) {
                GeminiClient.Outcome.Error(GeminiClient.ErrorKind.NO_KEY, "No enabled API key configured.")
            } else {
                GeminiClient.Outcome.Error(
                    GeminiClient.ErrorKind.QUOTA_RATE_LIMIT,
                    ApiVaultPolicy.formatExhaustedReport(slots, emptyList(), startNow)
                )
            }
        }

        val attemptsLog = mutableListOf<SlotAttemptRecord>()
        var totalAttempts = 0
        var lastError: GeminiClient.Outcome.Error? = null

        for ((candIdx, candidate) in candidates.withIndex()) {
            var slot = slots.first { it.slotKey == candidate.slotKey }
            // Re-check status in case earlier slot logic touched state.
            if (ApiVaultPolicy.slotStatus(slot, clockMs()).status != SlotStatus.READY) continue
            if (hasImage && slot.visionUnsupported) continue

            var timeoutRetriesUsed = 0
            while (totalAttempts < maxTotalAttempts) {
                activeSlotLabel = slot.label
                totalAttempts++
                val outcome = invoke(slot)
                if (outcome !is GeminiClient.Outcome.Error) {
                    return outcome
                }
                lastError = outcome

                val action = ApiVaultPolicy.classifyErrorForVault(
                    kind = outcome.kind,
                    httpCode = outcome.httpCode,
                    message = outcome.message,
                    hasImage = hasImage
                )
                onLog("vault_error slot=${slot.label} kind=${outcome.kind} http=${outcome.httpCode} action=$action attempt=$totalAttempts/$maxTotalAttempts")

                when (action) {
                    VaultErrorAction.COOLDOWN_AND_NEXT -> {
                        val cooldownMs = ApiVaultPolicy.computeCooldownMs(outcome)
                        val until = clockMs() + cooldownMs
                        slots = ApiVaultPolicy.markCooldown(slots, slot.provider, slot.index, until)
                        val updated = slots.first { it.slotKey == slot.slotKey }
                        onSlotUpdated?.invoke(updated)
                        val sec = ceil(cooldownMs / 1000.0).toInt().coerceAtLeast(1)
                        attemptsLog.add(
                            SlotAttemptRecord(
                                slot.provider,
                                slot.index,
                                if (outcome.kind == GeminiClient.ErrorKind.QUOTA_DAILY) "Daily limit" else "Rate limit",
                                sec
                            )
                        )
                        val nextLabel = nextCandidateLabel(candidates, candIdx + 1, hasImage)
                        if (nextLabel != null) {
                            onStatus("${slot.label} limit reached. Switching to $nextLabel…")
                        }
                        break
                    }
                    VaultErrorAction.INVALID_AND_NEXT -> {
                        slots = ApiVaultPolicy.markInvalid(slots, slot.provider, slot.index)
                        val updated = slots.first { it.slotKey == slot.slotKey }
                        onSlotUpdated?.invoke(updated)
                        attemptsLog.add(SlotAttemptRecord(slot.provider, slot.index, "Invalid"))
                        val nextLabel = nextCandidateLabel(candidates, candIdx + 1, hasImage)
                        if (nextLabel != null) {
                            onStatus("${slot.label} invalid. Switching to $nextLabel…")
                        }
                        break
                    }
                    VaultErrorAction.SKIP_VISION_AND_NEXT -> {
                        slots = ApiVaultPolicy.markVisionUnsupported(slots, slot.provider, slot.index)
                        val updated = slots.first { it.slotKey == slot.slotKey }
                        onSlotUpdated?.invoke(updated)
                        attemptsLog.add(SlotAttemptRecord(slot.provider, slot.index, "No vision"))
                        onLog("skip_vision slot=${slot.label} reason=model_rejected_image")
                        val nextLabel = nextCandidateLabel(candidates, candIdx + 1, hasImage)
                        if (nextLabel != null) {
                            onStatus("${slot.label} has no vision. Switching to $nextLabel…")
                        }
                        break
                    }
                    VaultErrorAction.RETRY_TIMEOUT_ONCE_THEN_NEXT -> {
                        if (timeoutRetriesUsed < AgentConstants.VAULT_TIMEOUT_RETRIES_PER_SLOT &&
                            totalAttempts < maxTotalAttempts
                        ) {
                            timeoutRetriesUsed++
                            onStatus("${slot.label} timed out. Retrying once…")
                            continue
                        }
                        attemptsLog.add(SlotAttemptRecord(slot.provider, slot.index, "Timeout"))
                        val nextLabel = nextCandidateLabel(candidates, candIdx + 1, hasImage)
                        if (nextLabel != null) {
                            onStatus("${slot.label} timed out. Switching to $nextLabel…")
                        }
                        break
                    }
                    VaultErrorAction.NEXT_SLOT -> {
                        attemptsLog.add(SlotAttemptRecord(slot.provider, slot.index, "Server error"))
                        val nextLabel = nextCandidateLabel(candidates, candIdx + 1, hasImage)
                        if (nextLabel != null) {
                            onStatus("${slot.label} unavailable. Switching to $nextLabel…")
                        }
                        break
                    }
                    VaultErrorAction.STOP_IMMEDIATELY -> {
                        return GeminiClient.Outcome.Error(
                            kind = outcome.kind,
                            message = ApiKeyRedactor.redact(outcome.message),
                            httpCode = outcome.httpCode,
                            retryAfterMs = outcome.retryAfterMs,
                            isRetryable = outcome.isRetryable
                        )
                    }
                }
            }
            if (totalAttempts >= maxTotalAttempts) break
        }

        val exhaustedMsg = ApiVaultPolicy.formatExhaustedReport(slots, attemptsLog, clockMs())
        val fallbackKind = lastError?.kind ?: GeminiClient.ErrorKind.QUOTA_RATE_LIMIT
        return GeminiClient.Outcome.Error(
            kind = fallbackKind,
            message = exhaustedMsg,
            httpCode = lastError?.httpCode ?: 429,
            isRetryable = false
        )
    }

    private fun nextCandidateLabel(candidates: List<ApiKeySlot>, startIdx: Int, hasImage: Boolean): String? {
        val now = clockMs()
        for (i in startIdx until candidates.size) {
            val s = slots.firstOrNull { it.slotKey == candidates[i].slotKey } ?: continue
            if (ApiVaultPolicy.slotStatus(s, now).status == SlotStatus.READY && (!hasImage || !s.visionUnsupported)) {
                return s.label
            }
        }
        return null
    }
}
