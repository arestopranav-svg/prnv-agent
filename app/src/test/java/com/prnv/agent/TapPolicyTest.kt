package com.prnv.agent

import com.prnv.agent.core.AgentLoopGuard
import com.prnv.agent.core.AgentSafety
import com.prnv.agent.core.GeminiClient
import com.prnv.agent.core.TapPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TapPolicyTest {

    private val screen = TapPolicy.Box(0, 0, 1080, 2400)

    private fun node(
        index: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        cls: String = "Button",
        bounds: TapPolicy.Box = TapPolicy.Box(100, 200, 300, 280),
        clickable: Boolean = true,
        enabled: Boolean = true,
        visible: Boolean = true,
        checked: Boolean = false,
        selected: Boolean = false,
        focused: Boolean = false,
        expanded: Boolean = false,
        isProgress: Boolean = false
    ) = TapPolicy.NodeInfo(
        index = index,
        text = text,
        desc = desc,
        viewId = viewId,
        className = cls,
        bounds = bounds,
        clickable = clickable,
        enabled = enabled,
        visible = visible,
        checked = checked,
        selected = selected,
        focused = focused,
        expanded = expanded,
        isProgress = isProgress
    )

    @Test
    fun t01_screenChanged_successNoRetry() {
        val before = TapPolicy.VerifySnapshot(
            pkg = "com.android.chrome",
            windowId = 1,
            urlBarHash = 111,
            nodes = listOf(node(0, "Menu", bounds = TapPolicy.Box(20, 100, 120, 160)))
        )
        val after = TapPolicy.VerifySnapshot(
            pkg = "com.android.chrome",
            windowId = 1,
            urlBarHash = 222,
            nodes = listOf(node(0, "Article Title", cls = "TextView", bounds = TapPolicy.Box(20, 200, 900, 260)))
        )
        val result = TapPolicy.classifyTapEffect(before, after)
        assertEquals(TapPolicy.VerifyResult.CHANGED, result)
        assertFalse(TapPolicy.decideRetry(result, isSideEffect = false, retryCount = 0))

        // Target state toggle (checked/selected/expanded) also counts as real change.
        val targetBefore = node(0, "Option", checked = false)
        val targetAfter = node(0, "Option", checked = true)
        assertEquals(
            TapPolicy.VerifyResult.CHANGED,
            TapPolicy.classifyTapEffect(before, before.copy(nodes = listOf(targetAfter)), targetBefore, targetAfter)
        )
    }

    @Test
    fun t01b_noiseOnly_clockOrAdOrAnimation_countsAsUnchanged() {
        val before = TapPolicy.VerifySnapshot(
            pkg = "com.android.chrome",
            windowId = 1,
            urlBarHash = 111,
            nodes = listOf(
                node(0, "12:34 PM", viewId = "clock", cls = "TextView", bounds = TapPolicy.Box(10, 10, 150, 40)),
                node(1, "Sponsored", viewId = "ad_banner", cls = "TextView", bounds = TapPolicy.Box(0, 2000, 1080, 2100)),
                node(2, "Open", cls = "Button", bounds = TapPolicy.Box(100, 300, 300, 380))
            )
        )
        val after = TapPolicy.VerifySnapshot(
            pkg = "com.android.chrome",
            windowId = 1,
            urlBarHash = 111,
            nodes = listOf(
                node(0, "12:35 PM", viewId = "clock", cls = "TextView", bounds = TapPolicy.Box(10, 10, 150, 40)),
                node(1, "Ad", viewId = "ad_view", cls = "TextView", bounds = TapPolicy.Box(0, 2010, 1080, 2110)),
                node(2, "Open", cls = "Button", bounds = TapPolicy.Box(102, 302, 302, 382))
            )
        )
        assertEquals(TapPolicy.VerifyResult.UNCHANGED, TapPolicy.classifyTapEffect(before, after))
    }

    @Test
    fun t02_unchanged_exactlyOneRetryAtDifferentUncoveredPoint() {
        assertTrue(TapPolicy.decideRetry(TapPolicy.VerifyResult.UNCHANGED, isSideEffect = false, retryCount = 0))
        assertFalse(TapPolicy.decideRetry(TapPolicy.VerifyResult.UNCHANGED, isSideEffect = false, retryCount = 1))

        val bounds = TapPolicy.Box(200, 400, 400, 520)
        val obstacle = TapPolicy.Box(280, 440, 320, 480) // covers center (300, 460)
        val first = TapPolicy.pickTapPoint(bounds, screen, obstacles = listOf(obstacle), avoidPoint = null)
        assertNotNull(first)
        assertTrue(bounds.contains(first!!.x, first.y))
        assertFalse(obstacle.contains(first.x, first.y))

        val retry = TapPolicy.pickTapPoint(bounds, screen, obstacles = listOf(obstacle), avoidPoint = first)
        assertNotNull(retry)
        assertTrue(bounds.contains(retry!!.x, retry.y))
        assertFalse(obstacle.contains(retry.x, retry.y))
        assertNotEquals(first, retry)
    }

    @Test
    fun t03_stillUnchanged_failedBlockedNoThirdTapAndAbortsBatch() {
        assertFalse(TapPolicy.decideRetry(TapPolicy.VerifyResult.UNCHANGED, isSideEffect = false, retryCount = 1))
        assertTrue(TapPolicy.shouldAbortBatchAfterTap("tap_unchanged:failed_after_retry", TapPolicy.VerifyResult.UNCHANGED))
        assertTrue(TapPolicy.shouldAbortBatchAfterTap("target_unverified:ambiguous_target", TapPolicy.VerifyResult.UNVERIFIABLE))

        // Attempt 1 + retry on same screen count as 2 executions in Update 1 loop guard -> 3rd is blocked.
        val guard = AgentLoopGuard()
        val action = GeminiClient.Action(type = "tap", index = 3, x = 250, y = 450)
        assertTrue(guard.checkAndRecord(77, action, null, 250 to 450) is AgentLoopGuard.CheckResult.Allow)
        assertTrue(guard.checkAndRecord(77, action, null, 260 to 460) is AgentLoopGuard.CheckResult.Allow)
        assertTrue(guard.checkAndRecord(77, action, null, 255 to 455) is AgentLoopGuard.CheckResult.Block)
    }

    @Test
    fun t04_loadingThenChanged_successNoRetry() {
        val before = TapPolicy.VerifySnapshot(
            pkg = "com.android.chrome",
            windowId = 1,
            urlBarHash = 10,
            nodes = listOf(node(0, "Search"))
        )
        val loading = TapPolicy.VerifySnapshot(
            pkg = "com.android.chrome",
            windowId = 1,
            urlBarHash = 10,
            nodes = listOf(
                node(0, "Stop generating", cls = "Button", clickable = true),
                node(1, "Thinking...", cls = "TextView", isProgress = true)
            )
        )
        val settled = TapPolicy.VerifySnapshot(
            pkg = "com.android.chrome",
            windowId = 1,
            urlBarHash = 20,
            nodes = listOf(node(0, "Here is the answer.", cls = "TextView"))
        )
        assertEquals(TapPolicy.VerifyResult.LOADING, TapPolicy.classifyTapEffect(before, loading))
        assertFalse(TapPolicy.decideRetry(TapPolicy.VerifyResult.LOADING, isSideEffect = false, retryCount = 0))
        assertEquals(TapPolicy.VerifyResult.CHANGED, TapPolicy.classifyTapEffect(before, settled))
    }

    @Test
    fun t05_loadingTimeout_noRetryAndAbortsBatch() {
        assertFalse(TapPolicy.decideRetry(TapPolicy.VerifyResult.LOADING, isSideEffect = false, retryCount = 0))
        assertTrue(TapPolicy.shouldAbortBatchAfterTap("tap_loading_timeout:node_click", TapPolicy.VerifyResult.LOADING))
        assertFalse(TapPolicy.decideRetry(TapPolicy.VerifyResult.UNVERIFIABLE, isSideEffect = false, retryCount = 0))
        assertTrue(TapPolicy.shouldAbortBatchAfterTap("tap_unverified:node_click", TapPolicy.VerifyResult.UNVERIFIABLE))
    }

    @Test
    fun t06_sideEffectTarget_neverRetried() {
        val sideEffectLabels = listOf("Send", "Post", "Submit", "Delete", "Remove", "Confirm", "Add to cart", "Buy now", "Pay", "Toggle")
        for (lbl in sideEffectLabels) {
            assertTrue("Expected side effect for $lbl", TapPolicy.isSideEffectTarget(lbl))
            assertFalse("Must not retry $lbl", TapPolicy.decideRetry(TapPolicy.VerifyResult.UNCHANGED, isSideEffect = true, retryCount = 0))
        }
        assertTrue(TapPolicy.isSideEffectTarget("Save", actionType = "send"))
        assertTrue(TapPolicy.isSideEffectTarget("Notifications", isToggleable = true))
        assertFalse(TapPolicy.isSideEffectTarget("Settings"))
    }

    @Test
    fun t07_paymentAndRemove_blockedWithoutCommandAndRequireApprovalWithCommand() {
        val riskyLabels = listOf("Buy", "Start free trial", "Remove", "Pay now", "Subscribe")
        for (lbl in riskyLabels) {
            // Without user command -> HARD_BLOCK (screen/model text never counts).
            assertEquals(
                AgentSafety.CommandTapPolicy.HARD_BLOCK,
                AgentSafety.evaluateTapCommandPolicy(lbl, null, "open my profile")
            )
            // Existing classifyAction remains strictly hardBlock.
            val res = AgentSafety.classifyAction(GeminiClient.Action("tap", x = 500, y = 500), "com.example.shop", lbl, null)
            assertNotNull(res)
            assertTrue(res!!.hardBlock)
        }

        // Explicit matching user command -> still REQUIRE_APPROVAL (never auto-approve).
        assertEquals(
            AgentSafety.CommandTapPolicy.REQUIRE_APPROVAL,
            AgentSafety.evaluateTapCommandPolicy("Buy now", null, "buy now this item")
        )
        assertEquals(
            AgentSafety.CommandTapPolicy.REQUIRE_APPROVAL,
            AgentSafety.evaluateTapCommandPolicy("Remove", null, "remove the item from cart")
        )
        assertEquals(
            AgentSafety.CommandTapPolicy.REQUIRE_APPROVAL,
            AgentSafety.evaluateTapCommandPolicy("Pay now", null, "pay now Rs 100")
        )
    }

    @Test
    fun t08_wrongMissingOrAmbiguousTarget_rejected() {
        val expected = node(2, "Profile", cls = "Button", bounds = TapPolicy.Box(100, 100, 220, 160))

        // Missing node
        assertTrue(
            TapPolicy.validateTargetBeforeTap(expected, emptyList(), actionIndex = 2) is TapPolicy.TargetValidation.Rejected
        )
        // Disabled node
        assertTrue(
            TapPolicy.validateTargetBeforeTap(
                expected,
                listOf(expected.copy(enabled = false)),
                actionIndex = 2
            ) is TapPolicy.TargetValidation.Rejected
        )
        // Invisible node
        assertTrue(
            TapPolicy.validateTargetBeforeTap(
                expected,
                listOf(expected.copy(visible = false)),
                actionIndex = 2
            ) is TapPolicy.TargetValidation.Rejected
        )
        // Label mismatch
        assertTrue(
            TapPolicy.validateTargetBeforeTap(
                expected,
                listOf(expected.copy(text = "Delete")),
                actionIndex = 2
            ) is TapPolicy.TargetValidation.Rejected
        )
        // Ambiguous duplicate buttons equally close to expected bounds
        val dupA = node(2, "Open", bounds = TapPolicy.Box(100, 100, 200, 160))
        val dupB = node(3, "Open", bounds = TapPolicy.Box(100, 160, 200, 220))
        val expMid = node(2, "Open", bounds = TapPolicy.Box(100, 130, 200, 190))
        assertTrue(
            TapPolicy.validateTargetBeforeTap(expMid, listOf(dupA, dupB), actionIndex = 2) is TapPolicy.TargetValidation.Rejected
        )
        // Small icon missing from Chrome desktop WebView tree -> refused, never blind tap
        val missingWeb = TapPolicy.validateTargetBeforeTap(
            expected = null,
            liveNodes = emptyList(),
            actionIndex = -1,
            fallbackCoord = TapPolicy.Pt(500, 500),
            hasWebView = true
        )
        assertTrue(missingWeb is TapPolicy.TargetValidation.Rejected)
        assertEquals("missing_from_tree", (missingWeb as TapPolicy.TargetValidation.Rejected).reason)
    }

    @Test
    fun t09_coordinateCenterAndScreenshotScaling_includingOffsetsAndPartialOffScreen() {
        // Resized 1024px tall screenshot on 1080x2400 display (scale=1024/2400 -> 461x1024).
        val frame = TapPolicy.ScreenFrame(
            left = 0, top = 0, right = 1080, bottom = 2400,
            screenshotWidth = 461, screenshotHeight = 1024, density = 2.75f
        )
        val center = TapPolicy.screenshotNormToScreenPx(500, 500, frame)
        assertTrue(center.x in 530..550)
        assertTrue(center.y in 1190..1210)

        // Multi-window frame offset (right pane starting at x=540, y=100).
        val splitFrame = TapPolicy.ScreenFrame(
            left = 540, top = 100, right = 1080, bottom = 2200,
            screenshotWidth = 256, screenshotHeight = 1024, density = 2.75f
        )
        val splitPt = TapPolicy.screenshotNormToScreenPx(0, 0, splitFrame)
        assertTrue(splitPt.x >= 540)
        assertTrue(splitPt.y >= 100)
        val splitEnd = TapPolicy.screenshotNormToScreenPx(1000, 1000, splitFrame)
        assertTrue(splitEnd.x < 1080)
        assertTrue(splitEnd.y < 2200)

        // Partly off-screen element -> taps exact center of VISIBLE slice only.
        val partlyOff = TapPolicy.Box(-40, 2300, 120, 2500)
        val vis = TapPolicy.visibleIntersection(partlyOff, screen)
        assertNotNull(vis)
        assertEquals(TapPolicy.Box(0, 2300, 120, 2400), vis)
        val pt = TapPolicy.pickTapPoint(partlyOff, screen)
        assertEquals(TapPolicy.Pt(60, 2350), pt)

        // Completely off-screen element -> null (must scroll into view first).
        val offScreen = TapPolicy.Box(100, 2500, 300, 2600)
        assertNull(TapPolicy.visibleIntersection(offScreen, screen))
        assertTrue(TapPolicy.isMostlyOffScreen(offScreen, screen))
    }

    @Test
    fun t10_smallElementThreshold_boundedZoom_andSafeLogRedaction() {
        val density = 3.0f
        // 48x48 px at 3x density = 16x16 dp (< 28dp threshold).
        val tinyIcon = TapPolicy.Box(100, 100, 148, 148)
        assertTrue(TapPolicy.isSmallElement(tinyIcon, density, minTargetDp = 28f))

        // 120x120 px at 3x density = 40x40 dp (>= 28dp threshold).
        val normalBtn = TapPolicy.Box(100, 100, 220, 220)
        assertFalse(TapPolicy.isSmallElement(normalBtn, density, minTargetDp = 28f))

        // Bounded zoom attempts.
        assertTrue(TapPolicy.canAttemptZoom(0, maxAttempts = 2, supportsZoom = true))
        assertTrue(TapPolicy.canAttemptZoom(1, maxAttempts = 2, supportsZoom = true))
        assertFalse(TapPolicy.canAttemptZoom(2, maxAttempts = 2, supportsZoom = true))
        assertFalse(TapPolicy.canAttemptZoom(0, maxAttempts = 2, supportsZoom = false))

        // Pinch gesture stays safely inside window bounds.
        val pinch = TapPolicy.buildPinchZoomOut(TapPolicy.Box(0, 100, 1080, 2200))
        assertNotNull(pinch)
        val (s1, s2) = pinch!!
        assertTrue(s1.second.x < s1.first.x)
        assertTrue(s2.second.x > s2.first.x)
        assertTrue(s1.second.x > 0 && s2.second.x < 1080)

        // Log redaction strips URL path/query, emails, and long digits/OTPs.
        val redacted = TapPolicy.redactLabelForLog("Open https://www.audible.in/search?keywords=secret user@example.com OTP 482910", 80)
        assertFalse(redacted.contains("secret"))
        assertFalse(redacted.contains("user@example.com"))
        assertFalse(redacted.contains("482910"))
        assertTrue(redacted.contains("https://www.audible.in"))
    }
}
