package com.prnv.agent.night

import com.prnv.agent.ApiVaultStorage
import com.prnv.agent.core.AgentConstants
import com.prnv.agent.core.ApiKeySlot
import com.prnv.agent.core.GeminiClient
import com.prnv.agent.core.OpenAiCompatClient
import com.prnv.agent.core.VaultProvider
import com.prnv.agent.core.audit.BossLlmCaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Connects Update 8's strict API Boss to OLENTU's EXISTING API Vault & Gemini/Groq/OpenRouter clients.
 * Makes ZERO modifications to ApiVault, ApiVaultStorage, GeminiGate, GeminiClient, or OpenAiCompatClient.
 * Never logs or returns API keys.
 */
internal class NightDutyBossAdapter(
    private val vaultStorage: ApiVaultStorage
) : BossLlmCaller {
    private val geminiClient = GeminiClient()
    private val groqClient = OpenAiCompatClient(
        providerLabel = VaultProvider.GROQ.displayName,
        endpointUrl = AgentConstants.GROQ_CHAT_URL
    )
    private val openRouterClient = OpenAiCompatClient(
        providerLabel = VaultProvider.OPENROUTER.displayName,
        endpointUrl = AgentConstants.OPENROUTER_CHAT_URL,
        sendTitleHeader = true
    )

    override fun loadSlots(): List<ApiKeySlot> = vaultStorage.loadSlots()

    override fun onSlotUpdated(slot: ApiKeySlot) {
        vaultStorage.applyRuntimeSlotState(slot)
    }

    override suspend fun callSlot(
        slot: ApiKeySlot,
        systemPrompt: String,
        redactedActionPayload: String,
        timeoutMs: Long,
        stopFlag: AtomicBoolean
    ): GeminiClient.Outcome = withContext(Dispatchers.IO) {
        if (stopFlag.get()) {
            return@withContext GeminiClient.Outcome.Error(GeminiClient.ErrorKind.NO_INTERNET, "Stopped by user.")
        }
        val connHolder = AtomicReference<HttpURLConnection?>(null)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val future = exec.submit<GeminiClient.Outcome> {
                if (stopFlag.get()) {
                    return@submit GeminiClient.Outcome.Error(GeminiClient.ErrorKind.NO_INTERNET, "Stopped by user.")
                }
                when (slot.provider) {
                    VaultProvider.GEMINI -> geminiClient.rewriteReport(
                        apiKey = slot.apiKey,
                        model = slot.effectiveModel,
                        command = systemPrompt,
                        draftReport = redactedActionPayload,
                        findings = emptyList(),
                        previousActions = emptyList(),
                        treeSummary = "",
                        screenshotBase64 = null,
                        connectionHolder = connHolder
                    )
                    VaultProvider.GROQ -> groqClient.rewriteReport(
                        apiKey = slot.apiKey,
                        model = slot.effectiveModel,
                        command = systemPrompt,
                        draftReport = redactedActionPayload,
                        findings = emptyList(),
                        previousActions = emptyList(),
                        treeSummary = "",
                        screenshotBase64 = null,
                        connectionHolder = connHolder
                    )
                    VaultProvider.OPENROUTER -> openRouterClient.rewriteReport(
                        apiKey = slot.apiKey,
                        model = slot.effectiveModel,
                        command = systemPrompt,
                        draftReport = redactedActionPayload,
                        findings = emptyList(),
                        previousActions = emptyList(),
                        treeSummary = "",
                        screenshotBase64 = null,
                        connectionHolder = connHolder
                    )
                }
            }
            var waited = 0L
            while (waited < timeoutMs) {
                if (stopFlag.get()) {
                    runCatching { connHolder.get()?.disconnect() }
                    future.cancel(true)
                    return@withContext GeminiClient.Outcome.Error(GeminiClient.ErrorKind.NO_INTERNET, "Stopped by user.")
                }
                val slice = minOf(250L, timeoutMs - waited)
                try {
                    return@withContext future.get(slice, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    waited += slice
                }
            }
            runCatching { connHolder.get()?.disconnect() }
            future.cancel(true)
            GeminiClient.Outcome.Error(GeminiClient.ErrorKind.TIMEOUT, "${slot.label} timed out.")
        } catch (e: Exception) {
            runCatching { connHolder.get()?.disconnect() }
            GeminiClient.Outcome.Error(GeminiClient.ErrorKind.TIMEOUT, "${slot.label} error: ${e.javaClass.simpleName}")
        } finally {
            exec.shutdownNow()
        }
    }
}
