package com.prnv.agent

import com.prnv.agent.core.AgentConstants
import com.prnv.agent.core.AgentLoopGuard
import com.prnv.agent.core.ChecklistEngine
import com.prnv.agent.core.ChecklistStep
import com.prnv.agent.core.ContextSummaryBuilder
import com.prnv.agent.core.GeminiClient
import com.prnv.agent.core.SavedSession
import com.prnv.agent.core.SessionCodec
import com.prnv.agent.core.SessionRedactor
import com.prnv.agent.core.StepStatus
import com.prnv.agent.core.TapPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskChecklistAndMemoryTest {

    // 1. Checklist creation & single IN_PROGRESS rule (+ never overwrite original goal).
    @Test
    fun checklistCreation_singleStepFallbackAndMultiStepSplitAndSingleInProgress() {
        val single = ChecklistEngine.createInitialChecklist("Check battery status")
        assertEquals(1, single.size)
        assertEquals("step_1", single[0].id)
        assertEquals(StepStatus.IN_PROGRESS, single[0].status)
        assertTrue(single[0].isOriginalGoal)

        val multi = ChecklistEngine.createInitialChecklist("Open Chrome and then search weather and then read temperature")
        assertEquals(3, multi.size)
        assertEquals(listOf("step_1", "step_2", "step_3"), multi.map { it.id })
        assertEquals(1, multi.count { it.status == StepStatus.IN_PROGRESS })
        assertEquals(StepStatus.IN_PROGRESS, multi[0].status)
        assertEquals(StepStatus.PENDING, multi[1].status)
        assertEquals(StepStatus.PENDING, multi[2].status)

        val originalTitle = single[0].title
        val withSubSteps = ChecklistEngine.applyModelSubSteps(
            single,
            listOf("Open Settings", "Tap Battery", "Check battery status") // duplicate ignored
        )
        assertEquals(3, withSubSteps.size)
        assertEquals(originalTitle, withSubSteps[0].title)
        assertTrue(withSubSteps[0].isOriginalGoal)
        assertEquals(1, withSubSteps.count { it.status == StepStatus.IN_PROGRESS })

        val coerced = ChecklistEngine.enforceSingleInProgress(
            listOf(
                ChecklistStep("step_1", "First", StepStatus.IN_PROGRESS),
                ChecklistStep("step_2", "Second", StepStatus.IN_PROGRESS)
            ),
            preferredId = "step_2"
        )
        assertEquals(1, coerced.count { it.status == StepStatus.IN_PROGRESS })
        assertEquals(StepStatus.IN_PROGRESS, coerced[1].status)
    }

    // 2. DONE only after local verification evidence.
    @Test
    fun doneRequiresLocalVerificationEvidence_neverModelDoneAlone() {
        val base = listOf(
            ChecklistStep("step_1", "Tap Submit", StepStatus.IN_PROGRESS),
            ChecklistStep("step_2", "Open site", StepStatus.PENDING)
        )

        // Model saying "done" MUST NOT mark step DONE.
        val afterModelDone = ChecklistEngine.applyVerifiedActionResult(
            base, "step_1", actionType = "done", resultCode = "ok"
        )
        assertEquals(StepStatus.IN_PROGRESS, afterModelDone[0].status)
        assertFalse(ChecklistEngine.allDone(afterModelDone))

        // Tap UNCHANGED / LOADING / UNVERIFIABLE MUST NOT mark DONE.
        assertEquals(
            StepStatus.IN_PROGRESS,
            ChecklistEngine.applyVerifiedActionResult(base, "step_1", "tap", "tap_unverified", TapPolicy.VerifyResult.UNVERIFIABLE)[0].status
        )
        assertEquals(
            StepStatus.IN_PROGRESS,
            ChecklistEngine.applyVerifiedActionResult(base, "step_1", "tap", "tap_loading_timeout", TapPolicy.VerifyResult.LOADING)[0].status
        )
        assertEquals(
            StepStatus.FAILED,
            ChecklistEngine.applyVerifiedActionResult(base, "step_1", "tap", "tap_unchanged:failed", TapPolicy.VerifyResult.UNCHANGED)[0].status
        )

        // Tap CHANGED marks DONE and advances step_2 to IN_PROGRESS.
        val afterTapOk = ChecklistEngine.applyVerifiedActionResult(base, "step_1", "tap", "ok:node_click", TapPolicy.VerifyResult.CHANGED)
        assertEquals(StepStatus.DONE, afterTapOk[0].status)
        assertEquals(StepStatus.IN_PROGRESS, afterTapOk[1].status)

        // open_app without foreground match does NOT mark DONE.
        assertEquals(
            StepStatus.IN_PROGRESS,
            ChecklistEngine.applyVerifiedActionResult(afterTapOk, "step_2", "open_app", "ok:intent", appForegroundMatched = false)[1].status
        )
        // open_app with foreground match DOES mark DONE.
        val afterAppOk = ChecklistEngine.applyVerifiedActionResult(afterTapOk, "step_2", "open_app", "ok:intent", appForegroundMatched = true)
        assertEquals(StepStatus.DONE, afterAppOk[1].status)
        assertTrue(ChecklistEngine.allDone(afterAppOk))

        // swipe without tree change does NOT mark DONE.
        val swipeBase = listOf(ChecklistStep("step_1", "Scroll list", StepStatus.IN_PROGRESS))
        assertEquals(
            StepStatus.IN_PROGRESS,
            ChecklistEngine.applyVerifiedActionResult(swipeBase, "step_1", "swipe", "ok", swipeTreeChanged = false)[0].status
        )
        assertEquals(
            StepStatus.DONE,
            ChecklistEngine.applyVerifiedActionResult(swipeBase, "step_1", "swipe", "ok", swipeTreeChanged = true)[0].status
        )

        // terminal_type unconfirmed Enter does NOT mark DONE.
        val termBase = listOf(ChecklistStep("step_1", "Run ls", StepStatus.IN_PROGRESS))
        assertEquals(
            StepStatus.IN_PROGRESS,
            ChecklistEngine.applyVerifiedActionResult(termBase, "step_1", "terminal_type", "ok:terminal_paste (Enter key not confirmed)")[0].status
        )
        assertEquals(
            StepStatus.DONE,
            ChecklistEngine.applyVerifiedActionResult(termBase, "step_1", "terminal_type", "ok:terminal_paste")[0].status
        )
    }

    // 3. Resume does not repeat DONE or side-effect ATTEMPTING steps (crash safety) & restores loop/step state.
    @Test
    fun resume_preservesDoneMarksAttemptingUnverifiedAndRestoresLoopCounts() {
        val guard = AgentLoopGuard()
        val tap = GeminiClient.Action(type = "tap", x = 500, y = 500, stepId = "step_1")
        assertTrue(guard.checkAndRecord(111, tap, null, 500 to 500) is AgentLoopGuard.CheckResult.Allow)
        assertTrue(guard.checkAndRecord(111, tap, null, 500 to 500) is AgentLoopGuard.CheckResult.Allow)

        val saved = SavedSession(
            id = "sess_1",
            redactedGoal = "Open chat and send message",
            checklist = listOf(
                ChecklistStep("step_1", "Open chat", StepStatus.DONE, attempts = 1, note = "Verified"),
                ChecklistStep("step_2", "Send message", StepStatus.ATTEMPTING, attempts = 1, isSideEffect = true),
                ChecklistStep("step_3", "Read confirmation", StepStatus.PENDING)
            ),
            currentStepId = "step_2",
            usedSteps = 7,
            blockedElements = listOf("1|com.app|btn"),
            loopSnapshot = guard.exportSnapshot(),
            lastScreenPackage = "com.whatsapp",
            savedAtMs = 1000L
        )

        val resumed = ChecklistEngine.prepareForResume(saved)
        assertEquals(StepStatus.DONE, resumed.checklist[0].status)
        assertEquals(StepStatus.BLOCKED, resumed.checklist[1].status)
        assertTrue(resumed.checklist[1].unverified)
        assertEquals(StepStatus.IN_PROGRESS, resumed.checklist[2].status)
        assertEquals("step_3", resumed.currentStepId)
        assertEquals(7, resumed.usedSteps)

        // Screen fit checks.
        assertTrue(ChecklistEngine.checkResumeScreenFit(resumed, "com.whatsapp") is ChecklistEngine.ResumeFit.Fit)
        assertTrue(ChecklistEngine.checkResumeScreenFit(resumed, "com.android.chrome") is ChecklistEngine.ResumeFit.ScreenChanged)
        assertTrue(
            ChecklistEngine.checkResumeScreenFit(resumed.copy(needsRedactedValuePrompt = true), "com.whatsapp")
                is ChecklistEngine.ResumeFit.NeedsUserValue
        )

        // Loop counts survive round-trip so 3rd identical tap is immediately blocked.
        val decoded = SessionCodec.decodeStore(SessionCodec.encodeStore(listOf(resumed)))
        assertTrue(decoded is SessionCodec.DecodeResult.Ok)
        val restored = (decoded as SessionCodec.DecodeResult.Ok).sessions.first()
        val restoredGuard = AgentLoopGuard()
        restoredGuard.restoreSnapshot(restored.loopSnapshot)
        assertTrue(restoredGuard.checkAndRecord(111, tap, null, 500 to 500) is AgentLoopGuard.CheckResult.Block)
    }

    // 4. Reject missing/unknown/DONE/BLOCKED step_id & parser reads step_id + sub_steps.
    @Test
    fun stepIdValidation_rejectsMissingUnknownDoneAndBlocked_andParserReadsFields() {
        val steps = listOf(
            ChecklistStep("step_1", "Open app", StepStatus.DONE),
            ChecklistStep("step_2", "Send msg", StepStatus.BLOCKED, unverified = true),
            ChecklistStep("step_3", "Check reply", StepStatus.IN_PROGRESS)
        )
        assertTrue(ChecklistEngine.validateModelStepId(steps, "") is ChecklistEngine.StepValidation.Rejected)
        assertTrue(ChecklistEngine.validateModelStepId(steps, "step_99") is ChecklistEngine.StepValidation.Rejected)
        assertTrue(ChecklistEngine.validateModelStepId(steps, "bad_id") is ChecklistEngine.StepValidation.Rejected)
        assertTrue(ChecklistEngine.validateModelStepId(steps, "step_1") is ChecklistEngine.StepValidation.Rejected)
        assertTrue(ChecklistEngine.validateModelStepId(steps, "step_2") is ChecklistEngine.StepValidation.Rejected)
        assertTrue(ChecklistEngine.validateModelStepId(steps, "step_3") is ChecklistEngine.StepValidation.Allowed)

        val json = """
            {
              "actions": [{"action":"tap","index":2,"step_id":"step_3","reason":"open"}],
              "sub_steps": ["Scroll to latest"],
              "needs_screenshot": false,
              "findings": [],
              "report": ""
            }
        """.trimIndent()
        val parsed = GeminiClient.parseTurnJson(json, "Test")
        assertTrue(parsed is GeminiClient.Outcome.Ok)
        val resp = (parsed as GeminiClient.Outcome.Ok).response
        assertEquals("step_3", resp.actions[0].stepId)
        assertEquals(listOf("Scroll to latest"), resp.subSteps)

        val single = GeminiClient().parseSingleAction(JSONObject("""{"action":"open_url","url":"https://example.com","step_id":"step_3"}"""))
        assertNotNull(single)
        assertEquals("step_3", single!!.stepId)
        assertEquals("https://example.com", single.url)
    }

    // 5. Bounded storage: step limit, note truncation, session limit (oldest discarded first).
    @Test
    fun boundedStorage_enforcesStepLimitNoteTruncationAndMaxSavedSessions() {
        val manySteps = (1..25).map { idx ->
            ChecklistStep("step_$idx", "Step $idx " + "x".repeat(120), StepStatus.PENDING, note = "n".repeat(300))
        }
        val sessions = (1..6).map { idx ->
            SavedSession(
                id = "s_$idx",
                redactedGoal = "Goal $idx",
                checklist = manySteps,
                currentStepId = "step_1",
                savedAtMs = idx * 1_000L
            )
        }
        val encoded = SessionCodec.encodeStore(sessions)
        val decoded = SessionCodec.decodeStore(encoded) as SessionCodec.DecodeResult.Ok
        assertEquals(AgentConstants.SESSION_MAX_SAVED, decoded.sessions.size)
        // Oldest (s_1, s_2, s_3) discarded; newest (s_6, s_5, s_4) kept.
        assertEquals(listOf("s_6", "s_5", "s_4"), decoded.sessions.map { it.id })
        decoded.sessions.forEach { s ->
            assertEquals(AgentConstants.CHECKLIST_MAX_STEPS, s.checklist.size)
            s.checklist.forEach { st ->
                assertTrue(st.title.length <= AgentConstants.CHECKLIST_MAX_TITLE_CHARS)
                assertTrue(st.note.length <= AgentConstants.CHECKLIST_MAX_NOTE_CHARS)
            }
        }
    }

    // 6. URL redaction to domain, label truncation, redacted saved goal.
    @Test
    fun redactor_stripsUrlPathsEmailsSecretsDigitsAndQuotedContent() {
        val raw = """Open https://example.com/private/page?token=abc123&id=99 and send "hello secret" to user@example.com code 482910 password=mysecret"""
        val redacted = SessionRedactor.redactGoal(raw)
        assertTrue(redacted.removedSensitiveOrUrlPath)
        assertTrue(redacted.text.contains("https://example.com"))
        assertFalse(redacted.text.contains("/private/page"))
        assertFalse(redacted.text.contains("token=abc123"))
        assertFalse(redacted.text.contains("hello secret"))
        assertFalse(redacted.text.contains("user@example.com"))
        assertFalse(redacted.text.contains("482910"))
        assertFalse(redacted.text.contains("mysecret"))

        val truncated = SessionRedactor.safeLogStep("step_1", "a".repeat(200), StepStatus.IN_PROGRESS)
        assertTrue(truncated.contains("stepId=step_1"))
        assertTrue(truncated.length < 120)
    }

    // 7. Corrupt or old-version saved data discarded safely.
    @Test
    fun codec_discardsCorruptOrOldVersionSafely() {
        assertTrue(SessionCodec.decodeStore("") is SessionCodec.DecodeResult.Empty)
        assertTrue(SessionCodec.decodeStore("{not valid json") is SessionCodec.DecodeResult.Discarded)
        assertTrue(
            SessionCodec.decodeStore("""{"schemaVersion":99,"sessions":[]}""")
                is SessionCodec.DecodeResult.Discarded
        )
        assertTrue(
            SessionCodec.decodeStore("""{"schemaVersion":0,"sessions":[]}""")
                is SessionCodec.DecodeResult.Discarded
        )
        assertTrue(
            SessionCodec.decodeStore("""{"schemaVersion":${AgentConstants.SESSION_SCHEMA_VERSION},"sessions":[{"id":"bad"}]}""")
                is SessionCodec.DecodeResult.Discarded
        )
    }

    // 8. Compact context summary stays under limit and includes goal, statuses, blocked items.
    @Test
    fun contextSummary_includesGoalStatusesBlockedAndRespectsSizeCap() {
        val steps = (1..12).map { i ->
            when (i) {
                1 -> ChecklistStep("step_1", "Open browser", StepStatus.DONE, note = "ok")
                2 -> ChecklistStep("step_2", "Submit form", StepStatus.BLOCKED, unverified = true, note = "check manually")
                3 -> ChecklistStep("step_3", "Read result " + "z".repeat(60), StepStatus.IN_PROGRESS)
                else -> ChecklistStep("step_$i", "Extra step $i " + "w".repeat(60), StepStatus.PENDING)
            }
        }
        val session = SavedSession(
            id = "ctx_1",
            redactedGoal = "Open https://example.com and check status",
            checklist = steps,
            currentStepId = "step_3",
            completedResults = listOf("step_1: Open browser"),
            usedSteps = 5,
            blockedElements = listOf("1|pkg|el1", "2|pkg|el2")
        )
        val summary = ContextSummaryBuilder.build(session)
        assertTrue(summary.length <= AgentConstants.SESSION_CONTEXT_MAX_CHARS)
        assertTrue(summary.contains("Open https://example.com"))
        assertTrue(summary.contains("step_1"))
        assertTrue(summary.contains("DONE"))
        assertTrue(summary.contains("step_2"))
        assertTrue(summary.contains("BLOCKED_UNVERIFIED"))
        assertTrue(summary.contains("Current step_id: step_3"))
        assertTrue(summary.contains("Blocked:"))
    }
}
