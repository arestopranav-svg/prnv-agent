package com.prnv.agent

import com.prnv.agent.core.GeminiClient
import com.prnv.agent.core.GeminiGate
import com.prnv.agent.core.ScreenshotPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotPolicyTest {

    @Test
    fun normalReadableTree_sendsNoImage() {
        val decision = ScreenshotPolicy.decideScreenshot(
            ScreenshotPolicy.ScreenshotInput(
                treeHash = 101,
                isSparse = false,
                inTerminal = false,
                terminalReadable = true,
                modelRequestedScreenshot = false,
                forceScreenshotNext = false,
                imagedTreeHashes = emptySet()
            )
        )
        assertFalse(decision.shouldCapture)
        assertEquals(ScreenshotPolicy.ScreenshotReason.NONE, decision.reason)
    }

    @Test
    fun sparseTree_sendsOneImage() {
        val decision = ScreenshotPolicy.decideScreenshot(
            ScreenshotPolicy.ScreenshotInput(
                treeHash = 202,
                isSparse = true,
                inTerminal = false,
                terminalReadable = false,
                modelRequestedScreenshot = false,
                forceScreenshotNext = false,
                imagedTreeHashes = emptySet()
            )
        )
        assertTrue(decision.shouldCapture)
        assertEquals(ScreenshotPolicy.ScreenshotReason.SPARSE_TREE, decision.reason)
    }

    @Test
    fun modelRequestedScreenshot_sendsOneImage() {
        val decision = ScreenshotPolicy.decideScreenshot(
            ScreenshotPolicy.ScreenshotInput(
                treeHash = 303,
                isSparse = false,
                inTerminal = false,
                terminalReadable = true,
                modelRequestedScreenshot = true,
                forceScreenshotNext = false,
                imagedTreeHashes = emptySet()
            )
        )
        assertTrue(decision.shouldCapture)
        assertEquals(ScreenshotPolicy.ScreenshotReason.MODEL_REQUESTED, decision.reason)
    }

    @Test
    fun unchangedScreenOnly_waitsLocallyWithNoImageAndNoCall() {
        val shot = ScreenshotPolicy.decideScreenshot(
            ScreenshotPolicy.ScreenshotInput(
                treeHash = 404,
                isSparse = false,
                inTerminal = false,
                terminalReadable = true,
                modelRequestedScreenshot = false,
                forceScreenshotNext = false,
                imagedTreeHashes = emptySet()
            )
        )
        assertFalse(shot.shouldCapture)

        val action = ScreenshotPolicy.decideUnchangedScreen(
            ScreenshotPolicy.UnchangedScreenInput(
                treeUnchanged = true,
                hadActionLastStep = true,
                lastActionWasWait = false,
                hasLoopDirective = false,
                hasUserReply = false,
                needsScreenshotAllowed = false,
                localWaitCount = 0,
                maxLocalWaits = 2,
                alreadyNotifiedUnchangedHash = null,
                currentTreeHash = 404
            )
        )
        assertEquals(ScreenshotPolicy.UnchangedScreenAction.WAIT_LOCALLY_FIRST, action)

        // After bounded local waits expire, allow 1 text-only call.
        val afterWaits = ScreenshotPolicy.decideUnchangedScreen(
            ScreenshotPolicy.UnchangedScreenInput(
                treeUnchanged = true,
                hadActionLastStep = true,
                lastActionWasWait = false,
                hasLoopDirective = false,
                hasUserReply = false,
                needsScreenshotAllowed = false,
                localWaitCount = 2,
                maxLocalWaits = 2,
                alreadyNotifiedUnchangedHash = null,
                currentTreeHash = 404
            )
        )
        assertEquals(ScreenshotPolicy.UnchangedScreenAction.CALL_AI_NO_EFFECT, afterWaits)

        // Waiting/loading screens are also bounded and cannot loop forever.
        val afterWaitLoop = ScreenshotPolicy.decideUnchangedScreen(
            ScreenshotPolicy.UnchangedScreenInput(
                treeUnchanged = true,
                hadActionLastStep = false,
                lastActionWasWait = true,
                hasLoopDirective = false,
                hasUserReply = false,
                needsScreenshotAllowed = false,
                localWaitCount = 2,
                maxLocalWaits = 2,
                alreadyNotifiedUnchangedHash = 404,
                currentTreeHash = 404
            )
        )
        assertEquals(ScreenshotPolicy.UnchangedScreenAction.STOP_STUCK, afterWaitLoop)
    }

    @Test
    fun unchangedScreenWithLoopDirective_allowsOneTextOnlyCallThenStops() {
        val first = ScreenshotPolicy.decideUnchangedScreen(
            ScreenshotPolicy.UnchangedScreenInput(
                treeUnchanged = true,
                hadActionLastStep = true,
                lastActionWasWait = false,
                hasLoopDirective = true,
                hasUserReply = false,
                needsScreenshotAllowed = false,
                localWaitCount = 0,
                maxLocalWaits = 2,
                alreadyNotifiedUnchangedHash = null,
                currentTreeHash = 505
            )
        )
        assertEquals(ScreenshotPolicy.UnchangedScreenAction.CALL_AI_NO_EFFECT, first)

        val second = ScreenshotPolicy.decideUnchangedScreen(
            ScreenshotPolicy.UnchangedScreenInput(
                treeUnchanged = true,
                hadActionLastStep = true,
                lastActionWasWait = false,
                hasLoopDirective = true,
                hasUserReply = false,
                needsScreenshotAllowed = false,
                localWaitCount = 0,
                maxLocalWaits = 2,
                alreadyNotifiedUnchangedHash = 505,
                currentTreeHash = 505
            )
        )
        assertEquals(ScreenshotPolicy.UnchangedScreenAction.STOP_STUCK, second)
    }

    @Test
    fun repeatedScreenshotRequestOnAlreadyImagedScreen_isSuppressed() {
        val decision = ScreenshotPolicy.decideScreenshot(
            ScreenshotPolicy.ScreenshotInput(
                treeHash = 606,
                isSparse = false,
                inTerminal = false,
                terminalReadable = true,
                modelRequestedScreenshot = true,
                forceScreenshotNext = false,
                imagedTreeHashes = setOf(606)
            )
        )
        assertFalse(decision.shouldCapture)
        assertTrue(decision.suppressedDuplicate)
    }

    @Test
    fun terminalReadability_controlsImageAttachment() {
        val readable = ScreenshotPolicy.isTerminalOutputReadable(
            nodeTexts = listOf("ESC", "CTRL", "$ ls -la", "README.md  build.gradle.kts"),
            isSparse = false
        )
        assertTrue(readable)
        val noShot = ScreenshotPolicy.decideScreenshot(
            ScreenshotPolicy.ScreenshotInput(
                treeHash = 701,
                isSparse = false,
                inTerminal = true,
                terminalReadable = readable,
                modelRequestedScreenshot = false,
                forceScreenshotNext = false,
                imagedTreeHashes = emptySet()
            )
        )
        assertFalse(noShot.shouldCapture)

        val toolbarOnly = ScreenshotPolicy.isTerminalOutputReadable(
            nodeTexts = listOf("ESC", "TAB", "CTRL", "ALT", "HOME", "END"),
            isSparse = false
        )
        assertFalse(toolbarOnly)
        val shot = ScreenshotPolicy.decideScreenshot(
            ScreenshotPolicy.ScreenshotInput(
                treeHash = 702,
                isSparse = false,
                inTerminal = true,
                terminalReadable = toolbarOnly,
                modelRequestedScreenshot = false,
                forceScreenshotNext = false,
                imagedTreeHashes = emptySet()
            )
        )
        assertTrue(shot.shouldCapture)
        assertEquals(ScreenshotPolicy.ScreenshotReason.TERMINAL_UNREADABLE, shot.reason)
    }

    @Test
    fun reportWithSufficientFindingsOrStaleScreenshot_sendsNoImage() {
        assertFalse(
            ScreenshotPolicy.shouldAttachImageForReport(
                findings = listOf("Total is 42"),
                treeIsSparse = false,
                lastScreenshot = "base64data",
                lastScreenshotTreeHash = 808,
                currentTreeHash = 808
            )
        )
        // Stale screenshot (hash mismatch) must never be attached.
        assertFalse(
            ScreenshotPolicy.shouldAttachImageForReport(
                findings = emptyList(),
                treeIsSparse = true,
                lastScreenshot = "base64data",
                lastScreenshotTreeHash = 807,
                currentTreeHash = 808
            )
        )
        // Matching screenshot when sparse and no findings may be reused.
        assertTrue(
            ScreenshotPolicy.shouldAttachImageForReport(
                findings = emptyList(),
                treeIsSparse = true,
                lastScreenshot = "base64data",
                lastScreenshotTreeHash = 808,
                currentTreeHash = 808
            )
        )
    }

    @Test
    fun fallbackDecision_matchesEachErrorClass() {
        assertEquals(
            ScreenshotPolicy.FallbackAction.RETRY_OR_FALLBACK,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.QUOTA_RATE_LIMIT), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.STOP_NO_FALLBACK,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.BAD_REQUEST), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.STOP_NO_FALLBACK,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.PAYLOAD_TOO_LARGE), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.STOP_NO_FALLBACK,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.CONTENT_BLOCKED), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.STOP_NO_FALLBACK,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.BAD_RESPONSE), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.STOP_NO_FALLBACK,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.NO_INTERNET), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.FALLBACK_ONCE_WITH_IMAGE,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.TIMEOUT), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.STOP_NO_FALLBACK,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.TIMEOUT), true, 1)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.FALLBACK_ONCE_WITH_IMAGE,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.TRANSIENT_HTTP), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.FALLBACK_ONCE_WITH_IMAGE,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.WRONG_KEY), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.FALLBACK_ONCE_WITH_IMAGE,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.MODEL_NOT_FOUND), true, 0)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.STOP_NO_FALLBACK,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.WRONG_KEY), true, 1)
        )
        assertEquals(
            ScreenshotPolicy.FallbackAction.RETRY_OR_FALLBACK,
            ScreenshotPolicy.decideFallback(ScreenshotPolicy.categorizeError(GeminiClient.ErrorKind.WRONG_KEY), false, 1)
        )
    }

    @Test
    fun gateCounters_resetBetweenTasks() {
        val gate = GeminiGate()
        gate.resetTaskCounters()
        assertEquals(0, gate.apiCallsCount())
        assertEquals(0, gate.imagesSentCount())
    }
}
