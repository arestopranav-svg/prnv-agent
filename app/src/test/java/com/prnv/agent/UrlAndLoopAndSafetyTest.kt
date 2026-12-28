package com.prnv.agent

import com.prnv.agent.core.AgentLoopGuard
import com.prnv.agent.core.AgentSafety
import com.prnv.agent.core.GeminiClient
import com.prnv.agent.core.UrlHelper
import com.prnv.agent.core.VoiceDebugLog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlAndLoopAndSafetyTest {

    @Test
    fun validateHttpUrl_acceptsOnlyHttpAndHttps() {
        assertTrue(UrlHelper.validateHttpUrl("https://www.audible.in/search?keywords=test12345").valid)
        assertTrue(UrlHelper.validateHttpUrl("http://example.com/path?a=1&b=hello%20world#top").valid)
        assertTrue(UrlHelper.validateHttpUrl("HTTPS://Example.COM/MixedCase?K=V").valid)

        assertFalse(UrlHelper.validateHttpUrl("javascript:alert(1)").valid)
        assertFalse(UrlHelper.validateHttpUrl("file:///etc/passwd").valid)
        assertFalse(UrlHelper.validateHttpUrl("content://com.android.contacts/data").valid)
        assertFalse(UrlHelper.validateHttpUrl("intent://scan/#Intent;scheme=zxing;end").valid)
        assertFalse(UrlHelper.validateHttpUrl("data:text/html,<h1>hi</h1>").valid)
        assertFalse(UrlHelper.validateHttpUrl("tel:+911234567890").valid)
        assertFalse(UrlHelper.validateHttpUrl("https://").valid)
        assertFalse(UrlHelper.validateHttpUrl("https://example.com/\nline").valid)
        assertFalse(UrlHelper.validateHttpUrl("https://example.com/has space").valid)
    }

    @Test
    fun safeUrlForLog_andRedact_neverExposeQueryOrPath() {
        val secretUrl = "https://user:pass@private.example.com:8443/reset?token=SECRET123&a=1#frag"
        assertEquals("https://private.example.com", UrlHelper.safeUrlForLog(secretUrl))
        assertEquals("invalid_scheme:javascript", UrlHelper.safeUrlForLog("javascript:alert(1)"))

        val redacted = VoiceDebugLog.redact("fast_path kind=null cmd=\"open $secretUrl\"")
        assertFalse(redacted.contains("SECRET123"))
        assertFalse(redacted.contains("user:pass"))
        assertFalse(redacted.contains("/reset"))
        assertTrue(redacted.contains("https://private.example.com"))
    }

    @Test
    fun detectPreLoopUrl_handlesIntentAndPreservesExactUrl() {
        val complex = "https://www.audible.in/search?keywords=test%20book&ref=abc&sort=price#results"

        assertEquals(
            UrlHelper.PreLoopUrlIntent.OpenAndFinish(complex),
            UrlHelper.detectPreLoopUrl(complex)
        )
        assertEquals(
            UrlHelper.PreLoopUrlIntent.OpenAndFinish(complex),
            UrlHelper.detectPreLoopUrl("open \"$complex\".")
        )
        assertEquals(
            UrlHelper.PreLoopUrlIntent.OpenAndFinish(complex),
            UrlHelper.detectPreLoopUrl("visit $complex!")
        )
        assertEquals(
            UrlHelper.PreLoopUrlIntent.OpenAndFinish(complex),
            UrlHelper.detectPreLoopUrl("go to $complex")
        )
        assertEquals(
            UrlHelper.PreLoopUrlIntent.OpenAndFinish(complex),
            UrlHelper.detectPreLoopUrl("$complex kholo")
        )
        // Balanced parens inside Wikipedia URL kept intact; outer wrapper stripped.
        val wiki = "https://en.wikipedia.org/wiki/Foo_(bar)"
        assertEquals(
            UrlHelper.PreLoopUrlIntent.OpenAndFinish(wiki),
            UrlHelper.detectPreLoopUrl("open ($wiki)")
        )
        // Query words like copy/send inside URL must NOT block auto-open.
        val tricky = "https://example.com/search?keywords=send+copy+not+buy"
        assertEquals(
            UrlHelper.PreLoopUrlIntent.OpenAndFinish(tricky),
            UrlHelper.detectPreLoopUrl("open $tricky")
        )
        // Open + further instructions.
        assertEquals(
            UrlHelper.PreLoopUrlIntent.OpenAndContinue(complex),
            UrlHelper.detectPreLoopUrl("open $complex and read the first title")
        )

        // Non-open or negative intents must go to model.
        assertNull(UrlHelper.detectPreLoopUrl("send $complex to Rahul"))
        assertNull(UrlHelper.detectPreLoopUrl("copy $complex"))
        assertNull(UrlHelper.detectPreLoopUrl("what is $complex?"))
        assertNull(UrlHelper.detectPreLoopUrl("don't open $complex"))
        assertNull(UrlHelper.detectPreLoopUrl("mat kholo $complex"))
        assertNull(UrlHelper.detectPreLoopUrl("open $complex and $wiki"))
    }

    @Test
    fun parseSingleAction_preservesOpenUrlIntact() {
        val exact = "https://www.audible.in/search?keywords=Hello%20World&page=2&sort=a=b#top"
        val json = JSONObject().put("action", "open_url").put("url", exact).put("reason", "open search")
        val action = GeminiClient().parseSingleAction(json)
        assertNotNull(action)
        assertEquals("open_url", action!!.type)
        assertEquals(exact, action.url)
        assertFalse(action.summary().contains("Hello%20World"))
        assertTrue(action.summary().contains("https://www.audible.in"))
    }

    @Test
    fun loopGuard_allowsTwoBlocksThirdAndStopsAfterThreeBlocks() {
        val guard = AgentLoopGuard()
        val tapA = GeminiClient.Action(type = "tap", x = 500, y = 600)
        val tapANear = GeminiClient.Action(type = "tap", x = 510, y = 592) // within 24px
        val tapB = GeminiClient.Action(type = "tap", x = 100, y = 100)

        // A-B-A-B on same treeHash -> A runs twice, B runs twice, 3rd A blocked.
        assertTrue(guard.checkAndRecord(42, tapA, null, 500 to 600) is AgentLoopGuard.CheckResult.Allow)
        assertTrue(guard.checkAndRecord(42, tapB, null, 100 to 100) is AgentLoopGuard.CheckResult.Allow)
        assertTrue(guard.checkAndRecord(42, tapANear, null, 510 to 592) is AgentLoopGuard.CheckResult.Allow)
        assertTrue(guard.checkAndRecord(42, tapB, null, 100 to 100) is AgentLoopGuard.CheckResult.Allow)

        val block1 = guard.checkAndRecord(42, tapA, null, 500 to 600)
        assertTrue(block1 is AgentLoopGuard.CheckResult.Block)
        assertFalse((block1 as AgentLoopGuard.CheckResult.Block).shouldStop)

        val block2 = guard.checkAndRecord(42, tapB, null, 100 to 100)
        assertTrue(block2 is AgentLoopGuard.CheckResult.Block)
        assertFalse((block2 as AgentLoopGuard.CheckResult.Block).shouldStop)

        // wait is NOT exempt.
        val waitAction = GeminiClient.Action(type = "wait", waitSeconds = 2)
        assertTrue(guard.checkAndRecord(42, waitAction, null, null) is AgentLoopGuard.CheckResult.Allow)
        assertTrue(guard.checkAndRecord(42, waitAction, null, null) is AgentLoopGuard.CheckResult.Allow)
        val block3 = guard.checkAndRecord(42, waitAction, null, null)
        assertTrue(block3 is AgentLoopGuard.CheckResult.Block)
        assertTrue((block3 as AgentLoopGuard.CheckResult.Block).shouldStop)

        // done, ask, ask_user are exempt even after blocks.
        assertTrue(guard.checkAndRecord(42, GeminiClient.Action("done"), null, null) is AgentLoopGuard.CheckResult.Allow)
        assertTrue(guard.checkAndRecord(42, GeminiClient.Action("ask"), null, null) is AgentLoopGuard.CheckResult.Allow)
        assertTrue(guard.checkAndRecord(42, GeminiClient.Action("ask_user"), null, null) is AgentLoopGuard.CheckResult.Allow)

        // Different treeHash resets per-screen matching.
        assertTrue(guard.checkAndRecord(99, tapA, null, 500 to 600) is AgentLoopGuard.CheckResult.Allow)
    }

    @Test
    fun safety_hardBlocksPaymentTrialBuyRemoveAndAllowsMessagingSend() {
        val labels = listOf("Buy", "Buy now", "Start free trial", "Remove", "Pay", "Pay now", "Subscribe", "Place order")
        for (label in labels) {
            val tap = GeminiClient.Action(type = "tap", x = 500, y = 500)
            val res = AgentSafety.classifyAction(tap, "com.audible.application", label, null)
            assertNotNull("Expected block for $label", res)
            assertTrue("Expected hardBlock for $label", res!!.hardBlock)
        }

        // Send action targeting a Pay button must also be hard-blocked.
        val badSend = GeminiClient.Action(type = "send", x = 500, y = 500)
        val badSendRes = AgentSafety.classifyAction(badSend, "com.example.shop", "Pay now", null)
        assertNotNull(badSendRes)
        assertTrue(badSendRes!!.hardBlock)

        // Normal messaging Send must remain allowed.
        val msgSend = GeminiClient.Action(type = "send")
        assertNull(AgentSafety.classifyAction(msgSend, "com.whatsapp", "Send", "Send message"))
    }
}
