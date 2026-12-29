package com.prnv.agent

import com.prnv.agent.core.GeminiClient
import com.prnv.agent.core.GeminiGate
import com.prnv.agent.core.audit.ScopeAuditAiGateway

/**
 * Thin adapter connecting the Scope-Audit Engine's advisory AI boundary to OLENTU's
 * EXISTING API Vault and GeminiGate rotation (Gemini 1..6 -> Groq 1..3 -> OpenRouter 1..3).
 *
 * Adds zero new API key fields and makes zero changes to ApiVault or GeminiGate internals.
 */
internal class ScopeAuditAiAdapter(
    private val vaultStorage: ApiVaultStorage,
    private val gate: GeminiGate
) : ScopeAuditAiGateway {
    override suspend fun reviewAdvisory(
        systemPrompt: String,
        redactedDataPayload: String
    ): Result<String> {
        val slots = vaultStorage.loadSlots()
        val providers = slots.map { GeminiGate.ProviderConfig.fromVaultSlot(it) }
        if (providers.none { it.apiKey.isNotBlank() && it.enabled }) {
            return Result.failure(IllegalStateException("No enabled API keys in the API Vault."))
        }
        val outcome = gate.rewriteReport(
            providers = providers,
            command = systemPrompt,
            draftReport = redactedDataPayload,
            findings = emptyList(),
            previousActions = emptyList(),
            treeSummary = "",
            screenshotBase64 = null,
            onSlotStateChanged = { updated -> vaultStorage.applyRuntimeSlotState(updated) },
            onStatus = {}
        )
        return when (outcome) {
            is GeminiClient.Outcome.ReportOk -> Result.success(outcome.report)
            is GeminiClient.Outcome.Ok -> Result.success(outcome.response.report)
            is GeminiClient.Outcome.Error -> Result.failure(IllegalStateException(outcome.message))
        }
    }
}
