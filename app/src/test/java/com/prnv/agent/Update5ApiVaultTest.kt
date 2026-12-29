package com.prnv.agent

import com.prnv.agent.core.AgentConstants
import com.prnv.agent.core.ApiKeyRedactor
import com.prnv.agent.core.ApiKeySlot
import com.prnv.agent.core.ApiVaultPolicy
import com.prnv.agent.core.ApiVaultRotator
import com.prnv.agent.core.GeminiClient
import com.prnv.agent.core.SlotStatus
import com.prnv.agent.core.VaultProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Update5ApiVaultTest {

    // Synthetic fake test keys only (never real keys).
    private fun fakeGem(tag: String) = "AIzaTestFakeGeminiKey0000$tag"
    private fun fakeGroq(tag: String) = "gsk_TestFakeGroqKey000000$tag"
    private fun fakeOr(tag: String) = "sk-or-v1-TestFakeOpenRouter0$tag"

    private fun okOutcome() = GeminiClient.Outcome.Ok(
        GeminiClient.TurnResponse(
            actions = emptyList(),
            needsScreenshot = false,
            findings = emptyList(),
            report = "ok"
        )
    )

    @Test
    fun rotationOrder_geminiThenGroqThenOpenRouter_skipsEmptyAndDisabled() {
        var slots = ApiVaultPolicy.createEmptySlots()
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.OPENROUTER, 1, apiKey = fakeOr("1111"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GROQ, 2, apiKey = fakeGroq("2222"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 3, apiKey = fakeGem("3333"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 1, apiKey = fakeGem("1111"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 2, apiKey = fakeGem("2222"), enabled = false)
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GROQ, 1, apiKey = fakeGroq("1111"))

        val ordered = ApiVaultPolicy.orderedCandidates(slots, nowMs = 1_000L, requireVision = false)
        assertEquals(
            listOf("Gemini 1", "Gemini 3", "Groq 1", "Groq 2", "OpenRouter 1"),
            ordered.map { it.label }
        )
    }

    @Test
    fun rateLimit429_marksSlotCooldownAndJumpsImmediatelyToNextSlotSameStep() = runBlocking {
        var now = 10_000L
        var slots = ApiVaultPolicy.createEmptySlots()
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 1, apiKey = fakeGem("AAAA"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 2, apiKey = fakeGem("BBBB"))

        val called = mutableListOf<String>()
        val updatedEvents = mutableListOf<ApiKeySlot>()
        val rotator = ApiVaultRotator(
            initialSlots = slots,
            clockMs = { now },
            onSlotUpdated = { updatedEvents.add(it) }
        )

        val outcome = rotator.execute(hasImage = true) { slot ->
            called.add(slot.label)
            if (slot.label == "Gemini 1") {
                GeminiClient.Outcome.Error(
                    kind = GeminiClient.ErrorKind.QUOTA_RATE_LIMIT,
                    message = "Rate limit exceeded",
                    httpCode = 429,
                    retryAfterMs = 90_000L
                )
            } else {
                okOutcome()
            }
        }

        assertTrue(outcome is GeminiClient.Outcome.Ok)
        assertEquals(listOf("Gemini 1", "Gemini 2"), called)
        assertEquals("Gemini 2", rotator.activeSlotLabel)
        assertEquals(1, updatedEvents.size)
        val g1Status = ApiVaultPolicy.slotStatus(rotator.snapshotSlots().first { it.label == "Gemini 1" }, now)
        assertEquals(SlotStatus.COOLDOWN, g1Status.status)
        assertEquals(90, g1Status.remainingSeconds)
    }

    @Test
    fun invalidKey400_401_403_marksInvalidAndSkipsUntilEdited() = runBlocking {
        val now = 20_000L
        var slots = ApiVaultPolicy.createEmptySlots()
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 1, apiKey = fakeGem("BAD1"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 2, apiKey = fakeGem("BAD2"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 3, apiKey = fakeGem("BAD3"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GROQ, 1, apiKey = fakeGroq("GOOD"))

        val rotator = ApiVaultRotator(initialSlots = slots, clockMs = { now })
        val calledFirst = mutableListOf<String>()
        val first = rotator.execute(hasImage = false) { slot ->
            calledFirst.add(slot.label)
            when (slot.label) {
                "Gemini 1" -> GeminiClient.Outcome.Error(GeminiClient.ErrorKind.BAD_REQUEST, "API_KEY_INVALID", httpCode = 400)
                "Gemini 2" -> GeminiClient.Outcome.Error(GeminiClient.ErrorKind.WRONG_KEY, "Unauthorized", httpCode = 401)
                "Gemini 3" -> GeminiClient.Outcome.Error(GeminiClient.ErrorKind.WRONG_KEY, "Forbidden", httpCode = 403)
                else -> okOutcome()
            }
        }
        assertTrue(first is GeminiClient.Outcome.Ok)
        assertEquals(listOf("Gemini 1", "Gemini 2", "Gemini 3", "Groq 1"), calledFirst)

        // Subsequent call skips all Invalid slots until edited.
        val calledSecond = mutableListOf<String>()
        rotator.execute(hasImage = false) { slot ->
            calledSecond.add(slot.label)
            okOutcome()
        }
        assertEquals(listOf("Groq 1"), calledSecond)

        // Editing Gemini 1 clears Invalid flag so it re-enters rotation.
        val edited = ApiVaultPolicy.updateSlot(rotator.snapshotSlots(), VaultProvider.GEMINI, 1, apiKey = fakeGem("NEW1"))
        assertEquals(SlotStatus.READY, ApiVaultPolicy.slotStatus(edited.first { it.label == "Gemini 1" }, now).status)
    }

    @Test
    fun cooldownExpiry_restoresSlotToReadyAutomatically() {
        val start = 100_000L
        var slots = ApiVaultPolicy.createEmptySlots()
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 1, apiKey = fakeGem("COOL"))
        slots = ApiVaultPolicy.markCooldown(slots, VaultProvider.GEMINI, 1, cooldownUntilMs = start + 60_000L)

        val during = ApiVaultPolicy.slotStatus(slots.first { it.label == "Gemini 1" }, nowMs = start + 15_000L)
        assertEquals(SlotStatus.COOLDOWN, during.status)
        assertEquals(45, during.remainingSeconds)
        assertTrue(ApiVaultPolicy.orderedCandidates(slots, nowMs = start + 15_000L).isEmpty())

        val after = ApiVaultPolicy.slotStatus(slots.first { it.label == "Gemini 1" }, nowMs = start + 60_001L)
        assertEquals(SlotStatus.READY, after.status)
        assertEquals(listOf("Gemini 1"), ApiVaultPolicy.orderedCandidates(slots, nowMs = start + 60_001L).map { it.label })
    }

    @Test
    fun timeoutRetriesSameSlotOnce_thenMovesToNextSlot() = runBlocking {
        var slots = ApiVaultPolicy.createEmptySlots()
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 1, apiKey = fakeGem("TMO1"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GROQ, 1, apiKey = fakeGroq("OK01"))

        val called = mutableListOf<String>()
        val rotator = ApiVaultRotator(initialSlots = slots, clockMs = { 5_000L })
        val outcome = rotator.execute(hasImage = false) { slot ->
            called.add(slot.label)
            if (slot.label == "Gemini 1") {
                GeminiClient.Outcome.Error(GeminiClient.ErrorKind.TIMEOUT, "timeout", isRetryable = true)
            } else {
                okOutcome()
            }
        }
        assertTrue(outcome is GeminiClient.Outcome.Ok)
        assertEquals(listOf("Gemini 1", "Gemini 1", "Groq 1"), called)
    }

    @Test
    fun allExhausted_stopsBoundedAndNeverIncludesKeyValues() = runBlocking {
        val secret1 = fakeGem("9876")
        val secret2 = fakeGroq("5432")
        var slots = ApiVaultPolicy.createEmptySlots()
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 1, apiKey = secret1)
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GROQ, 1, apiKey = secret2)

        var attempts = 0
        val rotator = ApiVaultRotator(initialSlots = slots, clockMs = { 1_000L })
        val outcome = rotator.execute(
            hasImage = false,
            maxTotalAttempts = AgentConstants.VAULT_MAX_ATTEMPTS_PER_STEP
        ) { slot ->
            attempts++
            GeminiClient.Outcome.Error(
                kind = GeminiClient.ErrorKind.QUOTA_RATE_LIMIT,
                message = "429 leaked key $secret1 $secret2",
                httpCode = 429,
                retryAfterMs = 120_000L
            )
        }

        assertTrue(outcome is GeminiClient.Outcome.Error)
        assertEquals(2, attempts)
        val msg = (outcome as GeminiClient.Outcome.Error).message
        assertTrue(msg.contains("All API key slots exhausted."))
        assertTrue(msg.contains("Gemini 1"))
        assertTrue(msg.contains("Groq 1"))
        assertTrue(msg.contains("2m"))
        assertFalse(msg.contains(secret1))
        assertFalse(msg.contains(secret2))
    }

    @Test
    fun visionUnsupportedSlot_isSkippedForImagesOnly() = runBlocking {
        val logs = mutableListOf<String>()
        var slots = ApiVaultPolicy.createEmptySlots()
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.GEMINI, 1, apiKey = fakeGem("NOV1"))
        slots = ApiVaultPolicy.updateSlot(slots, VaultProvider.OPENROUTER, 1, apiKey = fakeOr("VIS1"))

        val rotator = ApiVaultRotator(initialSlots = slots, clockMs = { 1_000L })
        val callsWithImage = mutableListOf<String>()
        val outcome = rotator.execute(hasImage = true, onLog = { logs.add(it) }) { slot ->
            callsWithImage.add(slot.label)
            if (slot.label == "Gemini 1") {
                GeminiClient.Outcome.Error(
                    GeminiClient.ErrorKind.BAD_REQUEST,
                    "This model does not support image input",
                    httpCode = 400
                )
            } else {
                okOutcome()
            }
        }
        assertTrue(outcome is GeminiClient.Outcome.Ok)
        assertEquals(listOf("Gemini 1", "OpenRouter 1"), callsWithImage)
        assertTrue(logs.any { it.contains("skip_vision") && it.contains("Gemini 1") })

        // Text-only turn can still use Gemini 1.
        val callsTextOnly = mutableListOf<String>()
        rotator.execute(hasImage = false) { slot ->
            callsTextOnly.add(slot.label)
            okOutcome()
        }
        assertEquals(listOf("Gemini 1"), callsTextOnly)
    }

    @Test
    fun legacyMigration_movesSingleKeysToSlot1_andClearRemovesImmediately() {
        val gKey = fakeGem("1234")
        val qKey = fakeGroq("5678")
        val oKey = fakeOr("9012")
        val migrated = ApiVaultPolicy.migrateFromLegacy(
            geminiKey = gKey,
            geminiModel = "gemini-custom",
            groqKey = qKey,
            groqModel = "groq-custom",
            openRouterKey = oKey,
            openRouterModel = "or-custom"
        )
        assertEquals(12, migrated.size)
        assertEquals(gKey, migrated.first { it.label == "Gemini 1" }.apiKey)
        assertEquals("gemini-custom", migrated.first { it.label == "Gemini 1" }.model)
        assertEquals(qKey, migrated.first { it.label == "Groq 1" }.apiKey)
        assertEquals("groq-custom", migrated.first { it.label == "Groq 1" }.model)
        assertEquals(oKey, migrated.first { it.label == "OpenRouter 1" }.apiKey)
        assertEquals("or-custom", migrated.first { it.label == "OpenRouter 1" }.model)

        // Round-trip encode/decode preserves slots.
        val decoded = ApiVaultPolicy.decodeSlots(ApiVaultPolicy.encodeSlots(migrated))
        assertEquals(listOf("Gemini 1", "Groq 1", "OpenRouter 1"), ApiVaultPolicy.orderedCandidates(decoded, 0L).map { it.label })

        // Clearing one slot removes only that slot and rotation skips it immediately.
        val afterClear = ApiVaultPolicy.clearSlot(decoded, VaultProvider.GEMINI, 1)
        assertEquals(SlotStatus.EMPTY, ApiVaultPolicy.slotStatus(afterClear.first { it.label == "Gemini 1" }, 0L).status)
        assertEquals(listOf("Groq 1", "OpenRouter 1"), ApiVaultPolicy.orderedCandidates(afterClear, 0L).map { it.label })
    }

    @Test
    fun maskedDisplay_showsLast4Only_andRedactionCoversAllProviders() {
        val gemKey = fakeGem("4F9A")
        val groqKey = fakeGroq("8B2C")
        val orKey = fakeOr("7D1E")
        val genericSk = "sk-TestGenericSecret00003C4D"

        assertEquals("••••4F9A", ApiKeyRedactor.maskLastFour(gemKey))
        assertEquals("••••8B2C", ApiKeyRedactor.maskLastFour(groqKey))
        assertEquals("••••7D1E", ApiKeyRedactor.maskLastFour(orKey))
        assertEquals("••••", ApiKeyRedactor.maskLastFour("abcd"))
        assertEquals("", ApiKeyRedactor.maskLastFour("   "))

        val raw = "Failed auth gem=$gemKey groq=$groqKey or=$orKey sk=$genericSk header=Bearer tok_1234567890"
        val redacted = ApiKeyRedactor.redact(raw)
        assertFalse(redacted.contains(gemKey))
        assertFalse(redacted.contains(groqKey))
        assertFalse(redacted.contains(orKey))
        assertFalse(redacted.contains(genericSk))
        assertFalse(redacted.contains("tok_1234567890"))
        assertFalse(ApiKeyRedactor.containsSecretKey(redacted))
    }
}
