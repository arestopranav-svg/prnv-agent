package com.prnv.agent.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Pure Kotlin task checklist, redaction, bounded session memory codec, resume checks,
 * and compact model context builder for Update 4. Zero Android dependencies.
 */
enum class StepStatus {
    PENDING,
    IN_PROGRESS,
    ATTEMPTING,
    DONE,
    FAILED,
    BLOCKED;

    fun isTerminalOrBlocked(): Boolean = this == DONE || this == BLOCKED
}

data class ChecklistStep(
    val id: String,
    val title: String,
    val status: StepStatus,
    val attempts: Int = 0,
    val note: String = "",
    val isSideEffect: Boolean = false,
    val isOriginalGoal: Boolean = false,
    val unverified: Boolean = false
)

internal data class LoopEntrySnapshot(
    val treeHash: Int,
    val signature: String,
    val isTap: Boolean,
    val nodeKey: String?,
    val tapX: Int,
    val tapY: Int,
    val safeDescription: String,
    val count: Int
)

internal data class LoopGuardSnapshot(
    val entries: List<LoopEntrySnapshot> = emptyList(),
    val totalBlocks: Int = 0,
    val stuckDescriptions: List<String> = emptyList()
)

internal data class SavedSession(
    val schemaVersion: Int = AgentConstants.SESSION_SCHEMA_VERSION,
    val id: String,
    val redactedGoal: String,
    val checklist: List<ChecklistStep>,
    val currentStepId: String?,
    val completedResults: List<String> = emptyList(),
    val usedSteps: Int = 0,
    val blockedElements: List<String> = emptyList(),
    val loopSnapshot: LoopGuardSnapshot = LoopGuardSnapshot(),
    val lastScreenPackage: String = "",
    val lastScreenSummary: String = "",
    val rejectedModelActions: Int = 0,
    val needsRedactedValuePrompt: Boolean = false,
    val savedAtMs: Long = 0L,
    val finished: Boolean = false
)

/** Public UI-facing read-only snapshot rendered by HomeView without exposing internal state. */
data class SessionChecklistUiState(
    val sessionId: String = "",
    val redactedGoal: String = "",
    val steps: List<ChecklistStep> = emptyList(),
    val currentStepId: String? = null,
    val usedSteps: Int = 0,
    val maxSteps: Int = AgentConstants.MAX_STEPS,
    val resumable: Boolean = false,
    val finished: Boolean = false,
    val needsRedactedValuePrompt: Boolean = false,
    val notice: String = ""
)

internal object SessionRedactor {
    private val emailRegex = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
    private val secretKeyRegex = Regex(
        """\b(?:AIza[0-9A-Za-z_\-]{12,}|sk-[0-9A-Za-z_\-]{12,}|gsk_[0-9A-Za-z_\-]{12,}|Bearer\s+[A-Za-z0-9._\-]{12,})\b""",
        RegexOption.IGNORE_CASE
    )
    private val keyValueSecretRegex = Regex(
        """\b(password|passwd|pwd|otp|pin|cvv|token|secret|api[_\s-]?key)\s*[:=]\s*\S+""",
        RegexOption.IGNORE_CASE
    )
    private val doubleQuotedRegex = Regex(""""([^"]{2,})"|“([^”]{2,})”""")
    private val singleQuotedRegex = Regex("""(?<!\w)'([^']{4,})'(?!\w)""")
    private val longDigitsRegex = Regex("""\b\d{4,}\b""")
    private val urlInTextRegex = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val whitespaceRegex = Regex("""\s+""")

    data class RedactedGoal(
        val text: String,
        val removedSensitiveOrUrlPath: Boolean
    )

    fun redactGoal(raw: String, maxChars: Int = AgentConstants.CHECKLIST_MAX_NOTE_CHARS * 2): RedactedGoal {
        if (raw.isBlank()) return RedactedGoal("", false)
        var removed = false

        var s = urlInTextRegex.replace(raw) { match ->
            val trimmed = UrlHelper.stripSurroundingUrlPunctuation(match.value)
            val suffix = match.value.removePrefix(trimmed)
            val safe = UrlHelper.safeUrlForLog(trimmed)
            if (safe != trimmed) removed = true
            safe + suffix
        }
        s = secretKeyRegex.replace(s) {
            removed = true
            "[redacted]"
        }
        s = keyValueSecretRegex.replace(s) { m ->
            removed = true
            "${m.groupValues[1]}=[redacted]"
        }
        s = emailRegex.replace(s) {
            removed = true
            "[email]"
        }
        s = doubleQuotedRegex.replace(s) {
            removed = true
            "[redacted]"
        }
        s = singleQuotedRegex.replace(s) {
            removed = true
            "[redacted]"
        }
        s = longDigitsRegex.replace(s) {
            removed = true
            "[num]"
        }
        s = s.replace(whitespaceRegex, " ").trim().take(maxChars)
        return RedactedGoal(s, removed)
    }

    fun redactText(raw: String, maxChars: Int = AgentConstants.CHECKLIST_MAX_NOTE_CHARS): String {
        if (raw.isBlank()) return ""
        return redactGoal(raw, maxChars).text
    }

    fun safeLogStep(stepId: String, title: String, status: StepStatus, note: String = ""): String {
        val safeTitle = redactText(title, maxChars = 48)
        val safeNote = if (note.isNotBlank()) " note=\"${redactText(note, maxChars = 48)}\"" else ""
        return "stepId=$stepId status=${status.name} title=\"$safeTitle\"$safeNote"
    }
}

internal object ChecklistEngine {
    sealed class StepValidation {
        data class Allowed(val step: ChecklistStep) : StepValidation()
        data class Rejected(val reason: String, val safeDetail: String) : StepValidation()
    }

    sealed class ResumeFit {
        data object Fit : ResumeFit()
        data class NeedsUserValue(val message: String) : ResumeFit()
        data class ScreenChanged(val expectedPkg: String, val actualPkg: String, val message: String) : ResumeFit()
    }

    private val splitConnectorsRegex = Regex(
        """\s*(?:;|\n+|(?:\b(?:and\s+then|then|after\s+that|aur\s+phir|uske\s+baad)\b))\s*""",
        RegexOption.IGNORE_CASE
    )
    private val sideEffectActionRegex = Regex(
        """\b(send|post|submit|delete|remove|erase|wipe|confirm|pay|buy|subscribe|purchase|place\s+order|order\s+now|checkout|transfer|reply|publish|upload|uninstall|clear\s+data)\b""",
        RegexOption.IGNORE_CASE
    )
    private val safeStepIdRegex = Regex("""^step_\d{1,3}$""")
    private val nonWordRegex = Regex("""[^a-z0-9\s]""")
    private val spacesRegex = Regex("""\s+""")

    private val intentFillerWords = setOf(
        "the", "a", "an", "on", "in", "at", "to", "of", "for", "into", "from", "with", "by",
        "and", "then", "my", "your", "that", "this", "its", "homepage", "home", "page",
        "screen", "app", "application", "button", "btn", "icon", "field", "box", "bar",
        "tab", "option", "link", "item", "element", "target", "menu", "row", "card",
        "please", "karo", "kar", "now", "next", "first", "again", "step", "just", "view"
    )

    private val verbSynonyms = mapOf(
        "tap" to "tap", "click" to "tap", "press" to "tap", "hit" to "tap", "select" to "tap",
        "choose" to "tap", "pick" to "tap", "touch" to "tap",
        "search" to "search", "find" to "search", "lookup" to "search", "query" to "search",
        "type" to "type", "enter" to "type", "write" to "type", "input" to "type", "fill" to "type",
        "swipe" to "swipe", "scroll" to "swipe", "drag" to "swipe",
        "check" to "check", "verify" to "check", "confirm" to "check", "read" to "check",
        "see" to "check", "inspect" to "check", "look" to "check", "observe" to "check",
        "send" to "send", "reply" to "send", "submit" to "send", "post" to "send",
        "open" to "open", "launch" to "open", "visit" to "open", "navigate" to "open", "go" to "open"
    )

    data class NormalizedIntent(
        val verb: String,
        val tokens: Set<String>,
        val rawNormalized: String
    )

    data class FinishReconciliation(
        val steps: List<ChecklistStep>,
        val allSatisfied: Boolean,
        val markedDoneIds: List<String>,
        val trulyRemaining: List<ChecklistStep>
    )

    private val genericTapVerbs = setOf("tap", "click", "press", "hit", "touch")

    fun normalizeIntent(title: String): NormalizedIntent {
        val cleaned = SessionRedactor.redactText(title, AgentConstants.CHECKLIST_MAX_TITLE_CHARS)
            .lowercase()
            .replace(nonWordRegex, " ")
            .replace(spacesRegex, " ")
            .trim()
        if (cleaned.isEmpty()) return NormalizedIntent("", emptySet(), "")
        val rawWords = cleaned.split(" ").filter { it.isNotBlank() }
        val firstVerb = verbSynonyms[rawWords.firstOrNull().orEmpty()].orEmpty()
        val contentTokens = rawWords.mapIndexedNotNull { idx, w ->
            if (w in intentFillerWords) return@mapIndexedNotNull null
            val mapped = verbSynonyms[w] ?: w
            if (idx == 0 && mapped == firstVerb) return@mapIndexedNotNull null
            if (w in genericTapVerbs) return@mapIndexedNotNull null
            if (w.length < 2) null else mapped
        }.toSet()
        return NormalizedIntent(
            verb = firstVerb,
            tokens = contentTokens,
            rawNormalized = cleaned
        )
    }

    /**
     * Checks whether two step titles express the same intent so repeated proposals
     * like "Tap search icon", "Tap search button on homepage", and "Search icon tap"
     * merge instead of duplicating.
     */
    fun isSameIntent(a: String, b: String): Boolean {
        val ia = normalizeIntent(a)
        val ib = normalizeIntent(b)
        if (ia.rawNormalized.isEmpty() || ib.rawNormalized.isEmpty()) return false
        if (ia.rawNormalized == ib.rawNormalized) return true

        val verbsCompatible = ia.verb == ib.verb ||
            ia.verb.isEmpty() || ib.verb.isEmpty() ||
            (ia.verb in setOf("tap", "open") && ib.verb in setOf("tap", "open")) ||
            (ia.verb in setOf("tap", "search") && ib.verb in setOf("tap", "search") &&
                ("search" in ia.tokens || "search" in ib.tokens || ia.verb == "search" || ib.verb == "search"))

        if (!verbsCompatible) return false

        val ta = if (ia.verb == "search" && ia.tokens.isEmpty()) setOf("search") else ia.tokens
        val tb = if (ib.verb == "search" && ib.tokens.isEmpty()) setOf("search") else ib.tokens
        if (ta.isEmpty() && tb.isEmpty()) return ia.verb.isNotEmpty() && ia.verb == ib.verb
        if (ta.isEmpty() || tb.isEmpty()) return false

        val overlap = ta.intersect(tb)
        if (overlap.isEmpty()) return false
        if (ta == tb) return true
        // Subset match handles "Tap search" vs "Tap search button on homepage".
        if (overlap.size == minOf(ta.size, tb.size) && overlap.isNotEmpty()) return true
        val jaccard = overlap.size.toDouble() / (ta.union(tb).size.toDouble())
        return jaccard >= 0.5
    }

    private fun extractEvidenceTokens(
        screenTexts: List<String>,
        findings: List<String>,
        currentPackage: String,
        reportText: String
    ): Set<String> {
        val combined = buildString {
            screenTexts.forEach { append(' ').append(it) }
            findings.forEach { append(' ').append(it) }
            if (currentPackage.isNotBlank()) append(' ').append(currentPackage.replace('.', ' '))
            if (reportText.isNotBlank()) append(' ').append(reportText)
        }.lowercase().replace(nonWordRegex, " ").replace(spacesRegex, " ").trim()
        if (combined.isEmpty()) return emptySet()
        return combined.split(" ")
            .filter { it.length >= 3 && it !in intentFillerWords && it !in verbSynonyms.keys }
            .toSet()
    }

    /**
     * Checks if visible screen text / findings already satisfy the goal so the agent finishes
     * immediately without unnecessary confirmation taps.
     */
    fun isGoalAlreadyVisibleOnScreen(
        goal: String,
        screenTexts: List<String>,
        findings: List<String>,
        currentPackage: String = ""
    ): Boolean {
        val goalIntent = normalizeIntent(goal)
        val required = goalIntent.tokens.filter { it.length >= 3 && it !in verbSynonyms.keys }.toSet()
        if (required.isEmpty()) return false
        val evidence = extractEvidenceTokens(screenTexts, findings, currentPackage, "")
        if (evidence.isEmpty()) return false
        val matched = required.intersect(evidence).size
        return matched.toDouble() / required.size.toDouble() >= 0.75
    }

    /**
     * Before reporting incomplete when the model calls "done", checks locally whether remaining
     * non-BLOCKED steps are duplicates of DONE steps or already satisfied by screen evidence.
     */
    fun reconcileRemainingStepsForFinish(
        steps: List<ChecklistStep>,
        screenTexts: List<String>,
        findings: List<String>,
        goalText: String = "",
        currentPackage: String = "",
        reportText: String = ""
    ): FinishReconciliation {
        if (steps.isEmpty()) return FinishReconciliation(steps, true, emptyList(), emptyList())
        val evidenceTokens = extractEvidenceTokens(screenTexts, findings, currentPackage, reportText)
        val goalVisible = goalText.isNotBlank() && isGoalAlreadyVisibleOnScreen(goalText, screenTexts, findings, currentPackage)
        val doneTitles = steps.filter { it.status == StepStatus.DONE }.map { it.title }.toMutableList()
        val markedDoneIds = mutableListOf<String>()

        val updated = steps.map { step ->
            if (step.status == StepStatus.DONE) return@map step
            // Never silently auto-complete hard-blocked or unverified side-effect steps.
            if (step.status == StepStatus.BLOCKED || step.unverified) return@map step

            val dupOfDone = doneTitles.any { isSameIntent(it, step.title) }
            if (dupOfDone) {
                markedDoneIds.add(step.id)
                return@map step.copy(status = StepStatus.DONE, note = "Matched completed step", unverified = false)
            }

            val stepIntent = normalizeIntent(step.title)
            val contentTokens = stepIntent.tokens.filter { it.length >= 3 && it !in verbSynonyms.keys }.toSet()
            val evidenceHitRatio = if (contentTokens.isNotEmpty() && evidenceTokens.isNotEmpty()) {
                contentTokens.intersect(evidenceTokens).size.toDouble() / contentTokens.size.toDouble()
            } else 0.0

            val isReadOrCheckStep = stepIntent.verb == "check" || stepIntent.verb == "search"
            val isSatisfiedByScreen = when {
                // Non-side-effect check/verify step whose target tokens are visible on screen or in findings.
                !step.isSideEffect && isReadOrCheckStep && contentTokens.isNotEmpty() && evidenceHitRatio >= 0.6 -> true
                // Original goal step or non-side-effect navigation/open step already clearly seen on screen.
                !step.isSideEffect && contentTokens.isNotEmpty() && evidenceHitRatio >= 0.8 -> true
                // Goal itself is visibly satisfied on screen and this non-side-effect step is the remaining goal wrapper.
                !step.isSideEffect && step.isOriginalGoal && goalVisible -> true
                else -> false
            }

            if (isSatisfiedByScreen) {
                markedDoneIds.add(step.id)
                doneTitles.add(step.title)
                step.copy(status = StepStatus.DONE, note = "Seen on screen", unverified = false)
            } else {
                step
            }
        }

        val trulyRemaining = updated.filter { it.status != StepStatus.DONE }
        return FinishReconciliation(
            steps = updated,
            allSatisfied = trulyRemaining.isEmpty(),
            markedDoneIds = markedDoneIds,
            trulyRemaining = trulyRemaining
        )
    }

    fun createInitialChecklist(rawCommand: String): List<ChecklistStep> {
        val redacted = SessionRedactor.redactGoal(rawCommand, maxChars = 400).text
        if (redacted.isBlank()) return emptyList()

        val rawParts = splitReliably(redacted)
            .map { it.trim().trimEnd('.', ',', ';').take(AgentConstants.CHECKLIST_MAX_TITLE_CHARS) }
            .filter { it.length >= 3 }
            .take(AgentConstants.CHECKLIST_MAX_STEPS)

        val titles = if (rawParts.size >= 2) rawParts else listOf(redacted.take(AgentConstants.CHECKLIST_MAX_TITLE_CHARS))
        return titles.mapIndexed { idx, title ->
            ChecklistStep(
                id = "step_${idx + 1}",
                title = title,
                status = if (idx == 0) StepStatus.IN_PROGRESS else StepStatus.PENDING,
                attempts = 0,
                note = "",
                isSideEffect = sideEffectActionRegex.containsMatchIn(title),
                isOriginalGoal = true
            )
        }
    }

    private fun splitReliably(redactedText: String): List<String> {
        // Only split on explicit sequential connectors when the command doesn't look ambiguous.
        if (!splitConnectorsRegex.containsMatchIn(redactedText)) return listOf(redactedText)
        val parts = redactedText.split(splitConnectorsRegex).map { it.trim() }.filter { it.isNotEmpty() }
        // Guard against bad fragments (e.g. a 1-2 char stub after splitting).
        if (parts.size < 2 || parts.any { it.length < 3 }) return listOf(redactedText)
        return parts
    }

    fun isSideEffectAction(
        actionType: String,
        label: String = "",
        desc: String = "",
        viewId: String = "",
        isToggleable: Boolean = false
    ): Boolean {
        if (actionType == "send") return true
        if (TapPolicy.isSideEffectTarget(label, desc, viewId, actionType, isToggleable)) return true
        return sideEffectActionRegex.containsMatchIn(label) || sideEffectActionRegex.containsMatchIn(desc)
    }

    fun enforceSingleInProgress(
        steps: List<ChecklistStep>,
        preferredId: String? = null
    ): List<ChecklistStep> {
        if (steps.isEmpty()) return steps
        val activeIdx = when {
            preferredId != null -> steps.indexOfFirst {
                it.id == preferredId && (it.status == StepStatus.IN_PROGRESS || it.status == StepStatus.PENDING || it.status == StepStatus.ATTEMPTING)
            }
            else -> -1
        }.let { found ->
            if (found >= 0) found
            else steps.indexOfFirst { it.status == StepStatus.ATTEMPTING }
                .takeIf { it >= 0 }
                ?: steps.indexOfFirst { it.status == StepStatus.IN_PROGRESS }
        }
        return steps.mapIndexed { idx, step ->
            when {
                idx == activeIdx && step.status == StepStatus.PENDING -> step.copy(status = StepStatus.IN_PROGRESS)
                idx != activeIdx && step.status == StepStatus.IN_PROGRESS -> step.copy(status = StepStatus.PENDING)
                else -> step
            }
        }
    }

    fun currentActiveStep(steps: List<ChecklistStep>): ChecklistStep? =
        steps.firstOrNull { it.status == StepStatus.ATTEMPTING }
            ?: steps.firstOrNull { it.status == StepStatus.IN_PROGRESS }
            ?: steps.firstOrNull { it.status == StepStatus.PENDING }

    /**
     * Adds model-proposed sub-steps without EVER deleting or rewriting original goal steps,
     * duplicating normalized intents, re-adding DONE intents, or exceeding [maxSteps].
     */
    fun applyModelSubSteps(
        steps: List<ChecklistStep>,
        proposedTitles: List<String>,
        maxSteps: Int = AgentConstants.CHECKLIST_MAX_STEPS
    ): List<ChecklistStep> {
        if (proposedTitles.isEmpty()) return enforceSingleInProgress(steps)
        val result = steps.toMutableList()
        var nextNum = result.maxOfOrNull {
            it.id.removePrefix("step_").toIntOrNull() ?: 0
        } ?: 0

        for (raw in proposedTitles) {
            val clean = SessionRedactor.redactText(raw, AgentConstants.CHECKLIST_MAX_TITLE_CHARS)
            if (clean.length < 3) continue

            // Never re-add any intent that matches a DONE step in this same task.
            val matchesDone = result.any { it.status == StepStatus.DONE && isSameIntent(it.title, clean) }
            if (matchesDone) continue

            // Merge/reuse if an existing non-DONE step already expresses the same intent.
            val existingIdx = result.indexOfFirst { it.status != StepStatus.DONE && isSameIntent(it.title, clean) }
            if (existingIdx >= 0) {
                val existing = result[existingIdx]
                if (!existing.isOriginalGoal && existing.note.isBlank() &&
                    clean.lowercase().trim() != existing.title.lowercase().trim()
                ) {
                    result[existingIdx] = existing.copy(
                        note = SessionRedactor.redactText("Merged: $clean", AgentConstants.CHECKLIST_MAX_NOTE_CHARS)
                    )
                }
                continue
            }

            // Cap reached: reuse/merge into active non-DONE step instead of growing forever.
            if (result.size >= maxSteps) {
                val reuseIdx = result.indexOfFirst { it.status == StepStatus.IN_PROGRESS || it.status == StepStatus.PENDING }
                if (reuseIdx >= 0 && !result[reuseIdx].isOriginalGoal) {
                    val existing = result[reuseIdx]
                    if (existing.note.isBlank()) {
                        result[reuseIdx] = existing.copy(
                            note = SessionRedactor.redactText("Includes: $clean", AgentConstants.CHECKLIST_MAX_NOTE_CHARS)
                        )
                    }
                }
                continue
            }

            nextNum++
            result.add(
                ChecklistStep(
                    id = "step_$nextNum",
                    title = clean,
                    status = StepStatus.PENDING,
                    attempts = 0,
                    note = "",
                    isSideEffect = sideEffectActionRegex.containsMatchIn(clean),
                    isOriginalGoal = false
                )
            )
        }
        return enforceSingleInProgress(result)
    }

    fun validateModelStepId(steps: List<ChecklistStep>, rawStepId: String): StepValidation {
        val cleanId = rawStepId.trim()
        if (cleanId.isEmpty()) {
            return StepValidation.Rejected("missing_step_id", "Model omitted step_id")
        }
        if (!safeStepIdRegex.matches(cleanId)) {
            return StepValidation.Rejected("invalid_step_id", "Unknown step_id format")
        }
        val target = steps.firstOrNull { it.id == cleanId }
            ?: return StepValidation.Rejected("unknown_step_id", "Unknown step_id=$cleanId")
        if (target.status == StepStatus.DONE) {
            return StepValidation.Rejected("step_already_done", "Refused action for DONE $cleanId")
        }
        if (target.status == StepStatus.BLOCKED) {
            return StepValidation.Rejected("step_blocked", "Refused action for BLOCKED $cleanId")
        }
        return StepValidation.Allowed(target)
    }

    fun markAttempting(
        steps: List<ChecklistStep>,
        stepId: String,
        sideEffect: Boolean
    ): List<ChecklistStep> {
        val updated = steps.map { step ->
            if (step.id == stepId) {
                step.copy(
                    status = StepStatus.ATTEMPTING,
                    attempts = step.attempts + 1,
                    isSideEffect = step.isSideEffect || sideEffect,
                    note = if (sideEffect) "Attempting side-effect action" else "Working…"
                )
            } else if (step.status == StepStatus.IN_PROGRESS) {
                step.copy(status = StepStatus.PENDING)
            } else {
                step
            }
        }
        return enforceSingleInProgress(updated, preferredId = stepId)
    }

    /**
     * Marks a step DONE ONLY with concrete local verification evidence.
     * Never marks DONE solely because the model returned action="done".
     */
    fun applyVerifiedActionResult(
        steps: List<ChecklistStep>,
        stepId: String,
        actionType: String,
        resultCode: String,
        verifyResult: TapPolicy.VerifyResult? = null,
        appForegroundMatched: Boolean = false,
        swipeTreeChanged: Boolean = false,
        note: String = ""
    ): List<ChecklistStep> {
        if (actionType == "done" || actionType == "ask" || actionType == "ask_user") {
            return enforceSingleInProgress(steps)
        }
        val safeNote = SessionRedactor.redactText(note.ifBlank { resultCode }, AgentConstants.CHECKLIST_MAX_NOTE_CHARS)
        val hasVerifiedEvidence = when (actionType) {
            "tap" -> verifyResult == TapPolicy.VerifyResult.CHANGED
            "open_url" -> resultCode.startsWith("ok:")
            "open_app" -> (resultCode == "ok:icon_tap" || resultCode == "ok:intent") && appForegroundMatched
            "type" -> resultCode == "ok"
            "terminal_type" -> resultCode == "ok:terminal_paste"
            "swipe" -> resultCode == "ok" && swipeTreeChanged
            "send" -> resultCode.startsWith("ok:")
            else -> false
        }

        val isBlocked = resultCode.startsWith("safety_blocked") ||
            resultCode == "sensitive_blocked" ||
            resultCode.startsWith("tap_blocked") ||
            resultCode.startsWith("open_url_rejected")
        val isUnverifiedSideEffect = resultCode.startsWith("send_unconfirmed") ||
            resultCode.startsWith("tap_unverified:side_effect")
        val isFailed = resultCode.startsWith("tap_unchanged") ||
            resultCode.startsWith("tap_failed") ||
            resultCode.startsWith("open_url_failed") ||
            resultCode.startsWith("open_app_failed") ||
            resultCode.startsWith("type_failed") ||
            resultCode.startsWith("terminal_failed") ||
            resultCode.startsWith("swipe_failed")

        val updated = steps.map { step ->
            if (step.id != stepId) return@map step
            when {
                hasVerifiedEvidence -> step.copy(
                    status = StepStatus.DONE,
                    note = safeNote.ifBlank { "Verified" },
                    unverified = false
                )
                isBlocked -> step.copy(
                    status = StepStatus.BLOCKED,
                    note = safeNote
                )
                isUnverifiedSideEffect -> step.copy(
                    status = StepStatus.BLOCKED,
                    unverified = true,
                    note = "Unverified side effect — check manually"
                )
                isFailed -> step.copy(
                    status = StepStatus.FAILED,
                    note = safeNote
                )
                else -> step.copy(
                    status = StepStatus.IN_PROGRESS,
                    note = safeNote
                )
            }
        }

        val currentFinished = updated.firstOrNull { it.id == stepId }?.status?.let {
            it == StepStatus.DONE || it == StepStatus.BLOCKED
        } == true
        val nextId = if (currentFinished) {
            updated.firstOrNull { it.status == StepStatus.PENDING }?.id
        } else {
            stepId
        }
        return enforceSingleInProgress(updated, preferredId = nextId)
    }

    fun markStepBlocked(steps: List<ChecklistStep>, stepId: String, reason: String, unverified: Boolean = false): List<ChecklistStep> {
        val safeReason = SessionRedactor.redactText(reason, AgentConstants.CHECKLIST_MAX_NOTE_CHARS)
        val updated = steps.map {
            if (it.id == stepId) it.copy(status = StepStatus.BLOCKED, note = safeReason, unverified = unverified)
            else it
        }
        val nextPending = updated.firstOrNull { it.status == StepStatus.PENDING }?.id
        return enforceSingleInProgress(updated, preferredId = nextPending)
    }

    fun markStepFailed(steps: List<ChecklistStep>, stepId: String, reason: String): List<ChecklistStep> {
        val safeReason = SessionRedactor.redactText(reason, AgentConstants.CHECKLIST_MAX_NOTE_CHARS)
        val updated = steps.map {
            if (it.id == stepId) it.copy(status = StepStatus.FAILED, note = safeReason)
            else it
        }
        return enforceSingleInProgress(updated)
    }

    fun allDone(steps: List<ChecklistStep>): Boolean =
        steps.isNotEmpty() && steps.all { it.status == StepStatus.DONE }

    fun remainingSummary(steps: List<ChecklistStep>): String {
        val remaining = steps.filter { it.status != StepStatus.DONE }
        if (remaining.isEmpty()) return "None"
        return remaining.joinToString("; ") { "${it.id} (${it.status.name}): ${it.title}" }
            .take(260)
    }

    /**
     * Crash-safe resume transform:
     * - Any step left in ATTEMPTING (app died before verification) becomes BLOCKED + unverified
     *   so a side-effect action is never repeated.
     * - DONE steps stay DONE and are never re-run.
     * - Promotes the next PENDING step to IN_PROGRESS.
     */
    fun prepareForResume(session: SavedSession): SavedSession {
        val recovered = session.checklist.map { step ->
            if (step.status == StepStatus.ATTEMPTING) {
                step.copy(
                    status = StepStatus.BLOCKED,
                    unverified = true,
                    note = "Unverified after restart — please check manually"
                )
            } else {
                step
            }
        }
        val nextActive = recovered.firstOrNull { it.status == StepStatus.IN_PROGRESS }?.id
            ?: recovered.firstOrNull { it.status == StepStatus.PENDING }?.id
        val normalized = enforceSingleInProgress(recovered, preferredId = nextActive)
        return session.copy(
            checklist = normalized,
            currentStepId = normalized.firstOrNull { it.status == StepStatus.IN_PROGRESS }?.id,
            finished = false
        )
    }

    fun checkResumeScreenFit(session: SavedSession, currentPackage: String): ResumeFit {
        if (session.needsRedactedValuePrompt) {
            return ResumeFit.NeedsUserValue(
                "This saved task had a removed URL path, number, or private text. Please enter the missing value before continuing."
            )
        }
        val expected = session.lastScreenPackage.trim()
        val actual = currentPackage.trim()
        if (expected.isNotBlank() && actual.isNotBlank() &&
            actual != AgentConstants.OWN_PACKAGE &&
            !expected.equals(actual, ignoreCase = true)
        ) {
            return ResumeFit.ScreenChanged(
                expectedPkg = expected,
                actualPkg = actual,
                message = "Current app ($actual) differs from where the task paused ($expected). Return to $expected or confirm before acting."
            )
        }
        return ResumeFit.Fit
    }

    fun newSessionId(): String = UUID.randomUUID().toString().take(12)
}

internal object ContextSummaryBuilder {
    fun build(
        session: SavedSession,
        maxChars: Int = AgentConstants.SESSION_CONTEXT_MAX_CHARS
    ): String {
        val goal = SessionRedactor.redactText(session.redactedGoal, 160)
        val activeId = session.currentStepId
            ?: ChecklistEngine.currentActiveStep(session.checklist)?.id
            ?: "none"
        val lastResult = session.completedResults.lastOrNull()
            ?.let { SessionRedactor.redactText(it, 100) }
            .orEmpty()
        val blockedItems = buildList {
            session.checklist.filter { it.status == StepStatus.BLOCKED || it.status == StepStatus.FAILED }.forEach {
                val tag = if (it.unverified) "UNVERIFIED" else it.status.name
                add("${it.id}:$tag(${SessionRedactor.redactText(it.note.ifBlank { it.title }, 48)})")
            }
            if (session.blockedElements.isNotEmpty()) {
                add("taps=${session.blockedElements.size}")
            }
        }

        val sb = StringBuilder()
        sb.appendLine("TASK CHECKLIST (step ${session.usedSteps}/${AgentConstants.MAX_STEPS}):")
        sb.appendLine("Goal: $goal")
        sb.appendLine("Current step_id: $activeId")
        for (step in session.checklist.take(AgentConstants.CHECKLIST_MAX_STEPS)) {
            val statusLabel = if (step.unverified) "BLOCKED_UNVERIFIED" else step.status.name
            val noteSuffix = if (step.note.isNotBlank()) " — ${SessionRedactor.redactText(step.note, 48)}" else ""
            val line = "- [${step.id}] $statusLabel: ${SessionRedactor.redactText(step.title, 60)}$noteSuffix"
            if (sb.length + line.length + 1 >= maxChars - 140) break
            sb.appendLine(line)
        }
        if (lastResult.isNotBlank()) {
            val line = "Last result: $lastResult"
            if (sb.length + line.length + 1 < maxChars - 60) sb.appendLine(line)
        }
        if (blockedItems.isNotEmpty()) {
            val line = "Blocked: ${blockedItems.joinToString(", ")}"
            if (sb.length + line.length + 1 <= maxChars) sb.append(line)
            else {
                val remain = (maxChars - sb.length).coerceAtLeast(0)
                if (remain > 12) sb.append(line.take(remain))
            }
        }
        return sb.toString().trim().take(maxChars)
    }
}

internal object SessionCodec {
    sealed class DecodeResult {
        data class Ok(val sessions: List<SavedSession>) : DecodeResult()
        data object Empty : DecodeResult()
        data class Discarded(val reason: String) : DecodeResult()
    }

    fun boundSessions(sessions: List<SavedSession>): List<SavedSession> =
        sessions
            .sortedByDescending { it.savedAtMs }
            .take(AgentConstants.SESSION_MAX_SAVED)
            .map { sanitizeSession(it) }

    fun sanitizeSession(session: SavedSession): SavedSession {
        val boundedSteps = session.checklist
            .take(AgentConstants.CHECKLIST_MAX_STEPS)
            .mapIndexed { idx, step ->
                val cleanId = step.id.trim().ifBlank { "step_${idx + 1}" }.take(16)
                step.copy(
                    id = cleanId,
                    title = SessionRedactor.redactText(step.title, AgentConstants.CHECKLIST_MAX_TITLE_CHARS),
                    note = SessionRedactor.redactText(step.note, AgentConstants.CHECKLIST_MAX_NOTE_CHARS),
                    attempts = step.attempts.coerceIn(0, 999)
                )
            }
        val normalizedSteps = ChecklistEngine.enforceSingleInProgress(boundedSteps)
        return session.copy(
            schemaVersion = AgentConstants.SESSION_SCHEMA_VERSION,
            redactedGoal = SessionRedactor.redactText(session.redactedGoal, 400),
            checklist = normalizedSteps,
            currentStepId = normalizedSteps.firstOrNull { it.status == StepStatus.IN_PROGRESS }?.id
                ?: normalizedSteps.firstOrNull { it.status == StepStatus.PENDING }?.id,
            completedResults = session.completedResults
                .map { SessionRedactor.redactText(it, AgentConstants.CHECKLIST_MAX_NOTE_CHARS) }
                .filter { it.isNotBlank() }
                .takeLast(AgentConstants.CHECKLIST_MAX_STEPS),
            usedSteps = session.usedSteps.coerceIn(0, AgentConstants.MAX_STEPS),
            blockedElements = session.blockedElements
                .map { it.take(120) }
                .distinct()
                .takeLast(AgentConstants.SESSION_MAX_BLOCKED_KEYS),
            loopSnapshot = session.loopSnapshot.copy(
                entries = session.loopSnapshot.entries.takeLast(AgentConstants.SESSION_MAX_LOOP_ENTRIES),
                totalBlocks = session.loopSnapshot.totalBlocks.coerceIn(0, 99),
                stuckDescriptions = session.loopSnapshot.stuckDescriptions
                    .map { SessionRedactor.redactText(it, 64) }
                    .distinct()
                    .takeLast(10)
            ),
            lastScreenPackage = session.lastScreenPackage.trim().take(120),
            lastScreenSummary = SessionRedactor.redactText(
                session.lastScreenSummary,
                AgentConstants.SESSION_SCREEN_SUMMARY_MAX_CHARS
            ),
            rejectedModelActions = session.rejectedModelActions.coerceIn(0, AgentConstants.CHECKLIST_MAX_REJECTED_ACTIONS + 5)
        )
    }

    fun encodeStore(sessions: List<SavedSession>): String {
        val bounded = boundSessions(sessions)
        val root = JSONObject()
            .put("schemaVersion", AgentConstants.SESSION_SCHEMA_VERSION)
            .put("sessions", JSONArray().apply {
                bounded.forEach { put(encodeSession(it)) }
            })
        return root.toString()
    }

    fun decodeStore(raw: String?): DecodeResult {
        if (raw.isNullOrBlank()) return DecodeResult.Empty
        return try {
            val root = JSONObject(raw)
            val version = root.optInt("schemaVersion", -1)
            if (version != AgentConstants.SESSION_SCHEMA_VERSION) {
                return DecodeResult.Discarded("Incompatible saved session version ($version).")
            }
            val arr = root.optJSONArray("sessions")
                ?: return DecodeResult.Discarded("Saved session file was malformed.")
            val parsed = mutableListOf<SavedSession>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: return DecodeResult.Discarded("Corrupt session entry.")
                parsed.add(decodeSession(obj))
            }
            DecodeResult.Ok(boundSessions(parsed))
        } catch (_: Exception) {
            DecodeResult.Discarded("Saved session data was corrupt and was discarded.")
        }
    }

    private fun encodeSession(s: SavedSession): JSONObject = JSONObject()
        .put("schemaVersion", AgentConstants.SESSION_SCHEMA_VERSION)
        .put("id", s.id)
        .put("redactedGoal", s.redactedGoal)
        .put("currentStepId", s.currentStepId ?: JSONObject.NULL)
        .put("usedSteps", s.usedSteps)
        .put("lastScreenPackage", s.lastScreenPackage)
        .put("lastScreenSummary", s.lastScreenSummary)
        .put("rejectedModelActions", s.rejectedModelActions)
        .put("needsRedactedValuePrompt", s.needsRedactedValuePrompt)
        .put("savedAtMs", s.savedAtMs)
        .put("finished", s.finished)
        .put("checklist", JSONArray().apply {
            s.checklist.forEach { st ->
                put(
                    JSONObject()
                        .put("id", st.id)
                        .put("title", st.title)
                        .put("status", st.status.name)
                        .put("attempts", st.attempts)
                        .put("note", st.note)
                        .put("isSideEffect", st.isSideEffect)
                        .put("isOriginalGoal", st.isOriginalGoal)
                        .put("unverified", st.unverified)
                )
            }
        })
        .put("completedResults", JSONArray().apply { s.completedResults.forEach { put(it) } })
        .put("blockedElements", JSONArray().apply { s.blockedElements.forEach { put(it) } })
        .put(
            "loopSnapshot",
            JSONObject()
                .put("totalBlocks", s.loopSnapshot.totalBlocks)
                .put("stuckDescriptions", JSONArray().apply { s.loopSnapshot.stuckDescriptions.forEach { put(it) } })
                .put("entries", JSONArray().apply {
                    s.loopSnapshot.entries.forEach { e ->
                        put(
                            JSONObject()
                                .put("treeHash", e.treeHash)
                                .put("signature", e.signature)
                                .put("isTap", e.isTap)
                                .put("nodeKey", e.nodeKey ?: JSONObject.NULL)
                                .put("tapX", e.tapX)
                                .put("tapY", e.tapY)
                                .put("safeDescription", e.safeDescription)
                                .put("count", e.count)
                        )
                    }
                })
        )

    private fun decodeSession(obj: JSONObject): SavedSession {
        val version = obj.optInt("schemaVersion", -1)
        require(version == AgentConstants.SESSION_SCHEMA_VERSION) { "version mismatch" }
        val id = obj.getString("id")
        val goal = obj.getString("redactedGoal")
        val currentStepId = if (obj.isNull("currentStepId")) null else obj.optString("currentStepId").ifBlank { null }
        val checklistArr = obj.getJSONArray("checklist")
        val steps = mutableListOf<ChecklistStep>()
        for (i in 0 until checklistArr.length()) {
            val st = checklistArr.getJSONObject(i)
            val status = StepStatus.valueOf(st.getString("status"))
            steps.add(
                ChecklistStep(
                    id = st.getString("id"),
                    title = st.getString("title"),
                    status = status,
                    attempts = st.optInt("attempts", 0),
                    note = st.optString("note", ""),
                    isSideEffect = st.optBoolean("isSideEffect", false),
                    isOriginalGoal = st.optBoolean("isOriginalGoal", false),
                    unverified = st.optBoolean("unverified", false)
                )
            )
        }
        val completed = mutableListOf<String>()
        obj.optJSONArray("completedResults")?.let { arr ->
            for (i in 0 until arr.length()) completed.add(arr.optString(i))
        }
        val blocked = mutableListOf<String>()
        obj.optJSONArray("blockedElements")?.let { arr ->
            for (i in 0 until arr.length()) blocked.add(arr.optString(i))
        }
        val loopObj = obj.optJSONObject("loopSnapshot")
        val loopEntries = mutableListOf<LoopEntrySnapshot>()
        val stuck = mutableListOf<String>()
        if (loopObj != null) {
            loopObj.optJSONArray("stuckDescriptions")?.let { arr ->
                for (i in 0 until arr.length()) stuck.add(arr.optString(i))
            }
            loopObj.optJSONArray("entries")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONObject(i)
                    loopEntries.add(
                        LoopEntrySnapshot(
                            treeHash = e.getInt("treeHash"),
                            signature = e.getString("signature"),
                            isTap = e.optBoolean("isTap", false),
                            nodeKey = if (e.isNull("nodeKey")) null else e.optString("nodeKey").ifBlank { null },
                            tapX = e.optInt("tapX", 0),
                            tapY = e.optInt("tapY", 0),
                            safeDescription = e.optString("safeDescription", ""),
                            count = e.optInt("count", 1)
                        )
                    )
                }
            }
        }
        return SavedSession(
            schemaVersion = version,
            id = id,
            redactedGoal = goal,
            checklist = steps,
            currentStepId = currentStepId,
            completedResults = completed,
            usedSteps = obj.optInt("usedSteps", 0),
            blockedElements = blocked,
            loopSnapshot = LoopGuardSnapshot(
                entries = loopEntries,
                totalBlocks = loopObj?.optInt("totalBlocks", 0) ?: 0,
                stuckDescriptions = stuck
            ),
            lastScreenPackage = obj.optString("lastScreenPackage", ""),
            lastScreenSummary = obj.optString("lastScreenSummary", ""),
            rejectedModelActions = obj.optInt("rejectedModelActions", 0),
            needsRedactedValuePrompt = obj.optBoolean("needsRedactedValuePrompt", false),
            savedAtMs = obj.optLong("savedAtMs", 0L),
            finished = obj.optBoolean("finished", false)
        )
    }
}
