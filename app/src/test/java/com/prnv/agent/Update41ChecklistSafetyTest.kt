package com.prnv.agent

import com.prnv.agent.core.AgentConstants
import com.prnv.agent.core.AgentSafety
import com.prnv.agent.core.ChecklistEngine
import com.prnv.agent.core.ChecklistStep
import com.prnv.agent.core.StepStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Update41ChecklistSafetyTest {

    // 1. Duplicate intent merging (prompt examples: search icon vs search button on homepage, target profile).
    @Test
    fun duplicateSubSteps_mergeByNormalizedIntentInsteadOfDuplicating() {
        val initial = listOf(
            ChecklistStep("step_1", "Tap search icon", StepStatus.IN_PROGRESS, isOriginalGoal = true),
            ChecklistStep("step_2", "Tap on the target profile", StepStatus.PENDING)
        )
        val after = ChecklistEngine.applyModelSubSteps(
            initial,
            listOf(
                "Tap search button on homepage",
                "Click the search bar",
                "Tap target profile",
                "Read bio text"
            )
        )
        // Search and profile duplicates merge; only "Read bio text" is genuinely new.
        assertEquals(3, after.size)
        assertEquals("Tap search icon", after[0].title)
        assertEquals("Tap on the target profile", after[1].title)
        assertEquals("Read bio text", after[2].title)
        assertTrue(after[1].note.contains("Merged:"))
    }

    // 2. DONE step intent can never be re-added as a new step in the same task.
    @Test
    fun doneStepIntent_isNeverReAddedInSameTask() {
        val initial = listOf(
            ChecklistStep("step_1", "Tap search icon", StepStatus.DONE, note = "Verified"),
            ChecklistStep("step_2", "Open target profile", StepStatus.IN_PROGRESS)
        )
        val after = ChecklistEngine.applyModelSubSteps(
            initial,
            listOf(
                "Tap search button on homepage",
                "Search icon tap",
                "Click search",
                "Check follower count"
            )
        )
        assertEquals(3, after.size)
        assertEquals(StepStatus.DONE, after[0].status)
        assertEquals("Check follower count", after[2].title)
        assertFalse(after.drop(1).any { ChecklistEngine.isSameIntent(it.title, "Tap search icon") })
    }

    // 3. Step cap is strictly enforced; when reached, reuses/merges and never grows forever.
    @Test
    fun stepCap_neverExceedsChecklistMaxSteps() {
        val initial = (1..AgentConstants.CHECKLIST_MAX_STEPS).map { i ->
            ChecklistStep(
                id = "step_$i",
                title = "Unique action alpha$i",
                status = if (i == 1) StepStatus.IN_PROGRESS else StepStatus.PENDING
            )
        }
        val after = ChecklistEngine.applyModelSubSteps(
            initial,
            listOf("Completely new beta step", "Another new gamma step", "Third delta step")
        )
        assertEquals(AgentConstants.CHECKLIST_MAX_STEPS, after.size)
        assertTrue(after[0].note.contains("Includes:"))
    }

    // 4. Finish reconciliation marks duplicates and screen-satisfied steps DONE, leaving truly remaining incomplete.
    @Test
    fun finishReconciliation_marksDuplicatesAndScreenSatisfiedStepsDone_leavesTrulyRemainingAndBlocked() {
        val steps = listOf(
            ChecklistStep("step_1", "Tap search icon", StepStatus.DONE),
            ChecklistStep("step_2", "Tap search button on homepage", StepStatus.PENDING),
            ChecklistStep("step_3", "Check battery temperature", StepStatus.IN_PROGRESS),
            ChecklistStep("step_4", "Delete cached files", StepStatus.BLOCKED, unverified = true),
            ChecklistStep("step_5", "Send summary email", StepStatus.PENDING, isSideEffect = true)
        )
        val recon = ChecklistEngine.reconcileRemainingStepsForFinish(
            steps = steps,
            screenTexts = listOf("Battery status", "Temperature 32°C", "Good health"),
            findings = listOf("Battery temperature is 32°C"),
            goalText = "Check battery temperature",
            currentPackage = "com.android.settings"
        )
        assertFalse(recon.allSatisfied)
        assertTrue("step_2" in recon.markedDoneIds)
        assertTrue("step_3" in recon.markedDoneIds)
        assertEquals(StepStatus.DONE, recon.steps.first { it.id == "step_2" }.status)
        assertEquals("Matched completed step", recon.steps.first { it.id == "step_2" }.note)
        assertEquals(StepStatus.DONE, recon.steps.first { it.id == "step_3" }.status)
        assertEquals("Seen on screen", recon.steps.first { it.id == "step_3" }.note)
        // Blocked and unsatisfied side-effect steps MUST remain incomplete.
        assertEquals(StepStatus.BLOCKED, recon.steps.first { it.id == "step_4" }.status)
        assertEquals(StepStatus.PENDING, recon.steps.first { it.id == "step_5" }.status)
        assertEquals(listOf("step_4", "step_5"), recon.trulyRemaining.map { it.id })

        // Goal visibility helper detects when result is already on screen.
        assertTrue(
            ChecklistEngine.isGoalAlreadyVisibleOnScreen(
                goal = "Check battery temperature",
                screenTexts = listOf("Battery", "Temperature 32°C"),
                findings = emptyList()
            )
        )
    }

    // 5. Payment / free trial / subscription / checkout page detection triggers STOP_AND_BACK or STOP_ONLY.
    @Test
    fun paymentPageDetection_stopsAndBacksWhenUnexpected_andRespectsExplicitCommandAndSafePages() {
        // Strong free trial / subscription screen without user asking -> STOP_AND_BACK.
        val trial = AgentSafety.evaluatePaymentPage(
            screenPackage = "com.example.app",
            screenTexts = listOf("Start your free trial", "₹299/month after 7 days", "Subscribe"),
            userCommand = "Open app and check my saved notes"
        )
        assertTrue(trial.isPaymentPage)
        assertFalse(trial.userExplicitlyRequested)
        assertEquals(AgentSafety.PaymentPageAction.STOP_AND_BACK, trial.action)

        // Checkout page with payment processing warning -> STOP_ONLY (do not press back mid-payment).
        val processing = AgentSafety.evaluatePaymentPage(
            screenPackage = "com.example.shop",
            screenTexts = listOf("Order summary", "Processing payment, do not press back"),
            userCommand = "Browse headphones"
        )
        assertTrue(processing.isPaymentPage)
        assertEquals(AgentSafety.PaymentPageAction.STOP_ONLY, processing.action)

        // Payment app package without explicit payment command -> STOP_AND_BACK.
        val upiApp = AgentSafety.evaluatePaymentPage(
            screenPackage = "com.phonepe.app",
            screenTexts = listOf("Home"),
            userCommand = "Check weather today"
        )
        assertTrue(upiApp.isPaymentPage)
        assertEquals(AgentSafety.PaymentPageAction.STOP_AND_BACK, upiApp.action)

        // When user explicitly asked about subscribing -> page check returns ALLOW (existing hard-block tap rules still win).
        val explicit = AgentSafety.evaluatePaymentPage(
            screenPackage = "com.example.app",
            screenTexts = listOf("Start your free trial", "Monthly plan"),
            userCommand = "Open subscription page to buy monthly plan"
        )
        assertTrue(explicit.isPaymentPage)
        assertTrue(explicit.userExplicitlyRequested)
        assertEquals(AgentSafety.PaymentPageAction.ALLOW, explicit.action)

        // Ordinary screen mentioning harmless word "trial" once -> NOT a payment page.
        val normal = AgentSafety.evaluatePaymentPage(
            screenPackage = "com.android.chrome",
            screenTexts = listOf("News article about clinical trial results", "Read more"),
            userCommand = "Read top science news"
        )
        assertFalse(normal.isPaymentPage)
        assertEquals(AgentSafety.PaymentPageAction.ALLOW, normal.action)
    }
}
