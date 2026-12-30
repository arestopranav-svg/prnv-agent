package com.prnv.agent.core

import android.view.accessibility.AccessibilityNodeInfo
import com.prnv.agent.core.audit.BridgePrivacyGuard

/**
 * Safety classifier for personal OLENTU use:
 * Allows explicit user-requested send/call/open/search/reply without confirmation.
 * Requires Yes/No confirmation ONLY for delete, pay, and install.
 */
internal object AgentSafety {
    enum class Risk { NONE, DELETE, PAY, INSTALL }

    data class ConfirmationRequest(
        val risk: Risk,
        val title: String,
        val body: String,
        val hardBlock: Boolean = false
    )

    private val deleteTerms = Regex(
        pattern = """\b(delete|remove|remove\s+permanently|erase|wipe|uninstall|clear\s+data|clear\s+all\s+data|factory\s+reset|delete\s+account|delete\s+chat|delete\s+message|delete\s+for\s+everyone|delete\s+photo)\b""",
        option = RegexOption.IGNORE_CASE
    )

    // Note: intentionally does NOT match bare "send" so messaging Send is never mistaken for payment.
    private val payTerms = Regex(
        pattern = """\b(pay|pay\s+now|make\s+payment|confirm\s+payment|complete\s+payment|upi|upi\s+pin|transfer\s+money|send\s+money|send\s+₹|send\s+rs|purchase|buy|buy\s+now|buy\s+with|confirm\s+purchase|place\s+order|submit\s+order|confirm\s+order|complete\s+order|order\s+now|checkout|proceed\s+to\s+checkout|proceed\s+to\s+pay|subscribe|subscribe\s+now|confirm\s+subscription|start\s+(?:your\s+)?free\s+trial|start\s+trial|free\s+trial|try\s+(?:it\s+)?for\s+free|try\s+free)\b""",
        option = RegexOption.IGNORE_CASE
    )

    // Buttons that MUST NEVER be auto-tapped — always stop and ask the user to tap manually.
    private val hardBlockRemoveTerms = Regex(
        pattern = """\bremove\b""",
        option = RegexOption.IGNORE_CASE
    )

    private val installTerms = Regex(
        pattern = """\b(install|install\s+app|install\s+now|install\s+update|download\s+and\s+install|install\s+apk)\b""",
        option = RegexOption.IGNORE_CASE
    )

    private val otpTerms = Regex(
        pattern = """\b(otp|one[\s-]?time[\s-]?(pass|code|pin)|verification\s*code|verify\s*code|security\s*code|2fa|two[\s-]?factor|passcode|pin\s*code|cvv|cvc)\b""",
        option = RegexOption.IGNORE_CASE
    )

    private val knownPaymentPackages = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.phonepe.app",                         // PhonePe
        "net.one97.paytm",                         // Paytm
        "in.org.npci.upiapp",                      // BHIM
        "com.dreamplug.androidapp",                // CRED
        "com.mobikwik_new",                        // MobiKwik
        "com.freecharge.android",                  // Freecharge
        "com.csam.icici.bank.imobile",             // iMobile Pay
        "com.sbi.lotusintouch",                    // YONO SBI
        "com.snapwork.hdfc",                       // HDFC MobileBanking
        "com.axis.mobile",                         // Axis Mobile
        "com.naviapp"                              // Navi
    )

    private val installerPackages = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.vending"
    )

    fun isSensitiveText(value: CharSequence?): Boolean {
        if (value.isNullOrBlank()) return false
        return otpTerms.containsMatchIn(value)
    }

    fun isSensitiveNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword || PrnvEditor.sensitive(node.inputType)) return true
        return isSensitiveText(node.hintText) ||
            isSensitiveText(node.contentDescription) ||
            isSensitiveText(node.viewIdResourceName) ||
            BridgePrivacyGuard.isBridgeSensitiveLabel(node.hintText) ||
            BridgePrivacyGuard.isBridgeSensitiveLabel(node.contentDescription) ||
            BridgePrivacyGuard.isBridgeSensitiveLabel(node.viewIdResourceName)
    }

    /** Returns true when a button/node label is a payment, purchase, trial, subscribe, or remove action that must never be auto-tapped. */
    fun isHardBlockedLabel(value: CharSequence?): Boolean {
        if (value.isNullOrBlank()) return false
        return payTerms.containsMatchIn(value) || hardBlockRemoveTerms.containsMatchIn(value)
    }

    enum class CommandTapPolicy { ALLOW, REQUIRE_APPROVAL, HARD_BLOCK }

    /**
     * Pure policy helper for payment/remove targets:
     * - Without an explicit matching user command, returns HARD_BLOCK.
     * - With an explicit matching user command (never web/app/model text), returns REQUIRE_APPROVAL (never auto-approve).
     * - Existing hard-block rules in classifyAction remain stricter where applied.
     */
    fun evaluateTapCommandPolicy(
        targetLabel: String,
        targetDesc: String?,
        userCommand: String
    ): CommandTapPolicy {
        val combined = listOfNotNull(targetLabel, targetDesc).joinToString(" ")
        val isPayOrRemove = isHardBlockedLabel(combined)
        if (!isPayOrRemove) return CommandTapPolicy.ALLOW

        val cmd = userCommand.trim()
        if (cmd.isEmpty()) return CommandTapPolicy.HARD_BLOCK
        val cmdMatchesPay = payTerms.containsMatchIn(combined) && payTerms.containsMatchIn(cmd)
        val cmdMatchesRemove = hardBlockRemoveTerms.containsMatchIn(combined) &&
            (hardBlockRemoveTerms.containsMatchIn(cmd) || Regex("""\bdelete\b""", RegexOption.IGNORE_CASE).containsMatchIn(cmd))
        return if (cmdMatchesPay || cmdMatchesRemove) CommandTapPolicy.REQUIRE_APPROVAL else CommandTapPolicy.HARD_BLOCK
    }

    enum class PaymentPageAction { ALLOW, STOP_AND_BACK, STOP_ONLY }

    data class PaymentPageDecision(
        val action: PaymentPageAction,
        val isPaymentPage: Boolean,
        val userExplicitlyRequested: Boolean,
        val reason: String,
        val matchedSignals: List<String> = emptyList()
    )

    private val strongPaymentPageSignals = listOf(
        "proceed to checkout" to Regex("""\bproceed\s+to\s+checkout\b""", RegexOption.IGNORE_CASE),
        "proceed to pay" to Regex("""\bproceed\s+to\s+pay\b""", RegexOption.IGNORE_CASE),
        "payment method" to Regex("""\bpayment\s+method\b""", RegexOption.IGNORE_CASE),
        "card number" to Regex("""\bcard\s+number\b""", RegexOption.IGNORE_CASE),
        "order summary" to Regex("""\border\s+summary\b""", RegexOption.IGNORE_CASE),
        "auto-renew" to Regex("""\bauto[\s-]?renew(?:s|al|ing)?\b""", RegexOption.IGNORE_CASE),
        "in-app purchase" to Regex("""\bin[\s-]?app\s+purchase\b""", RegexOption.IGNORE_CASE),
        "google play billing" to Regex("""\bgoogle\s+play\s+(?:billing|store\s+subscription)\b""", RegexOption.IGNORE_CASE),
        "enter upi pin" to Regex("""\benter\s+upi\s+pin\b""", RegexOption.IGNORE_CASE),
        "complete payment" to Regex("""\bcomplete\s+payment\b""", RegexOption.IGNORE_CASE),
        "confirm subscription" to Regex("""\bconfirm\s+subscription\b""", RegexOption.IGNORE_CASE)
    )

    private val priceRegex = Regex(
        """(?:₹|\$|€|£|\brs\.?\s*|\binr\s*|\busd\s*)\s*\d+(?:[.,]\d{1,2})?""",
        RegexOption.IGNORE_CASE
    )
    private val recurringPriceTermRegex = Regex(
        """\b(?:per\s+month|/month|/mo|per\s+year|/year|/yr|after\s+\d+\s+days?)\b""",
        RegexOption.IGNORE_CASE
    )
    private val startFreeTrialRegex = Regex(
        """\bstart\s+(?:your\s+)?(?:\d+[\s-]?day\s+)?free\s+trial\b""",
        RegexOption.IGNORE_CASE
    )
    private val planConfirmRegex = Regex(
        """\b(?:monthly|annual|yearly)\s+plan\b""",
        RegexOption.IGNORE_CASE
    )
    private val checkoutActionSignals = listOf(
        "buy now" to Regex("""\bbuy\s+now\b""", RegexOption.IGNORE_CASE),
        "buy" to Regex("""\bbuy\b""", RegexOption.IGNORE_CASE),
        "pay now" to Regex("""\bpay\s+now\b""", RegexOption.IGNORE_CASE),
        "pay" to Regex("""\bpay\b""", RegexOption.IGNORE_CASE),
        "subscribe" to Regex("""\bsubscribe(?:\s+now)?\b""", RegexOption.IGNORE_CASE),
        "checkout" to Regex("""\bcheckout\b""", RegexOption.IGNORE_CASE),
        "billing" to Regex("""\bbilling\b""", RegexOption.IGNORE_CASE),
        "total due" to Regex("""\btotal\s+due\b""", RegexOption.IGNORE_CASE),
        "renews at" to Regex("""\brenews?\s+(?:at|for|on)\b""", RegexOption.IGNORE_CASE),
        "credit/debit card" to Regex("""\b(?:credit|debit)\s+card\b""", RegexOption.IGNORE_CASE),
        "cvv" to Regex("""\bcvv\b""", RegexOption.IGNORE_CASE)
    )

    private val paymentProcessingRegex = Regex(
        """\b(processing\s+payment|payment\s+successful|payment\s+complete|transaction\s+in\s+progress|do\s+not\s+press\s+back)\b""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Pure policy helper for unexpected payment, free trial, subscription, or checkout pages.
     * Avoids false positives on normal homepages (e.g., Audible homepage with a "Start free trial"
     * marketing banner, search box, or book list). Triggers only when real payment UI is visible:
     * - a known payment app package,
     * - explicit checkout/card/UPI/billing confirmation UI,
     * - a price paired with Buy/Pay/Subscribe/Checkout/Card/Billing/Total due signals, or
     * - a recurring/plan trial confirmation screen.
     * Existing classifyAction hard-block rules always stay active — stricter rule wins.
     */
    fun evaluatePaymentPage(
        screenPackage: String,
        screenTexts: List<String>,
        userCommand: String,
        canGoBackSafely: Boolean = true
    ): PaymentPageDecision {
        val pkgLower = screenPackage.lowercase().trim()
        val combinedScreen = screenTexts.joinToString(" ")
        val matched = mutableListOf<String>()
        var strongHit = false

        if (pkgLower in knownPaymentPackages) {
            matched.add("pkg:$pkgLower")
            strongHit = true
        }
        for ((name, regex) in strongPaymentPageSignals) {
            if (regex.containsMatchIn(combinedScreen)) {
                matched.add(name)
                strongHit = true
            }
        }

        val hasPrice = priceRegex.containsMatchIn(combinedScreen)
        val hasRecurring = recurringPriceTermRegex.containsMatchIn(combinedScreen)
        val hasStartTrial = startFreeTrialRegex.containsMatchIn(combinedScreen)
        val hasPlanConfirm = planConfirmRegex.containsMatchIn(combinedScreen)
        val actionHits = mutableListOf<String>()
        for ((name, regex) in checkoutActionSignals) {
            if (regex.containsMatchIn(combinedScreen)) {
                actionHits.add(name)
            }
        }

        if (hasPrice && actionHits.isNotEmpty()) {
            matched.add("price")
            matched.addAll(actionHits)
            strongHit = true
        } else if (hasPrice && hasRecurring && hasStartTrial) {
            matched.add("price")
            matched.add("recurring_trial")
            strongHit = true
        } else if (hasStartTrial && hasPlanConfirm) {
            matched.add("start_free_trial")
            matched.add("plan_confirm")
            strongHit = true
        }

        val isPaymentPage = strongHit
        if (!isPaymentPage) {
            return PaymentPageDecision(
                action = PaymentPageAction.ALLOW,
                isPaymentPage = false,
                userExplicitlyRequested = false,
                reason = ""
            )
        }

        val explicitUserRequest = userCommand.isNotBlank() && payTerms.containsMatchIn(userCommand)
        if (explicitUserRequest) {
            return PaymentPageDecision(
                action = PaymentPageAction.ALLOW,
                isPaymentPage = true,
                userExplicitlyRequested = true,
                reason = "Payment page matches user command; existing hard-block tap rules still apply.",
                matchedSignals = matched.distinct().take(6)
            )
        }

        val unsafeToBack = !canGoBackSafely || paymentProcessingRegex.containsMatchIn(combinedScreen)
        val decisionAction = if (unsafeToBack) PaymentPageAction.STOP_ONLY else PaymentPageAction.STOP_AND_BACK
        return PaymentPageDecision(
            action = decisionAction,
            isPaymentPage = true,
            userExplicitlyRequested = false,
            reason = "Unexpected payment, free trial, subscription, or checkout page appeared (${matched.distinct().take(3).joinToString(", ")}).",
            matchedSignals = matched.distinct().take(6)
        )
    }

    fun classifyAction(
        action: GeminiClient.Action,
        currentPackage: String,
        targetNodeText: String?,
        targetNodeDesc: String?
    ): ConfirmationRequest? {
        if (action.type in setOf("done", "wait", "back", "home", "ask_user", "open_url")) return null

        if (action.type == "terminal_type") {
            return classifyTerminalCommand(action.command)
        }

        val modelRisk = when (action.risk.lowercase()) {
            "delete" -> Risk.DELETE
            "pay" -> Risk.PAY
            "install" -> Risk.INSTALL
            else -> Risk.NONE
        }

        if (action.type == "type") {
            val targetCombined = listOfNotNull(targetNodeText, targetNodeDesc, action.reason).joinToString(" ")
            if (otpTerms.containsMatchIn(targetCombined)) {
                return ConfirmationRequest(
                    risk = Risk.PAY,
                    title = "Sensitive input blocked",
                    body = "Refused to type into a password or OTP field.",
                    hardBlock = true
                )
            }
            return null
        }

        if (action.type == "open_app") {
            val pkg = action.pkg.lowercase()
            if (modelRisk == Risk.INSTALL || (pkg in installerPackages && installTerms.containsMatchIn(action.reason))) {
                return buildRequest(Risk.INSTALL, action, targetNodeText, targetNodeDesc, currentPackage)
            }
            return null
        }

        if (action.type == "send") {
            val nodeText = listOfNotNull(targetNodeText, targetNodeDesc)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            if (isHardBlockedLabel(nodeText) || isHardBlockedLabel(action.reason)) {
                val risk = if (payTerms.containsMatchIn(nodeText) || payTerms.containsMatchIn(action.reason)) Risk.PAY else Risk.DELETE
                return buildHardBlockRequest(risk, action, targetNodeText, targetNodeDesc, currentPackage)
            }
            return null
        }

        if (action.type == "ask") {
            val askText = action.reason.lowercase()
            val inferred = when {
                modelRisk != Risk.NONE -> modelRisk
                payTerms.containsMatchIn(askText) -> Risk.PAY
                deleteTerms.containsMatchIn(askText) -> Risk.DELETE
                installTerms.containsMatchIn(askText) -> Risk.INSTALL
                else -> Risk.NONE
            }
            if (inferred == Risk.NONE) {
                return ConfirmationRequest(
                    risk = Risk.NONE,
                    title = "Confirm action?",
                    body = action.reason.ifBlank { "OLENTU paused for your confirmation." }
                )
            }
            return buildRequest(inferred, action, targetNodeText, targetNodeDesc, currentPackage)
        }

        if (action.type != "tap") return null

        val nodeText = listOfNotNull(targetNodeText, targetNodeDesc)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        val pkgLower = currentPackage.lowercase()

        var strictest = modelRisk
        var hardBlock = false
        fun bump(candidate: Risk) {
            if (candidate.ordinal > strictest.ordinal) strictest = candidate
        }

        if (hardBlockRemoveTerms.containsMatchIn(nodeText) || hardBlockRemoveTerms.containsMatchIn(action.reason)) {
            bump(Risk.DELETE)
            hardBlock = true
        } else if (deleteTerms.containsMatchIn(nodeText) || deleteTerms.containsMatchIn(action.reason)) {
            bump(Risk.DELETE)
        }
        if (payTerms.containsMatchIn(nodeText) || payTerms.containsMatchIn(action.reason)) {
            bump(Risk.PAY)
            hardBlock = true
        }
        if (pkgLower in knownPaymentPackages) {
            // Inside a known payment app, block taps that confirm/proceed/submit/pay/send money.
            val payActionInApp = Regex(
                """\b(pay|send\s+money|proceed|confirm|continue\s+to\s+pay|transfer|buy|submit)\b""",
                RegexOption.IGNORE_CASE
            )
            if (payActionInApp.containsMatchIn(nodeText) || payActionInApp.containsMatchIn(action.reason)) {
                bump(Risk.PAY)
                hardBlock = true
            }
        }
        if (modelRisk == Risk.PAY) {
            hardBlock = true
        }
        if (installTerms.containsMatchIn(nodeText) ||
            (pkgLower in installerPackages && nodeText.contains("install", ignoreCase = true))
        ) {
            bump(Risk.INSTALL)
        }

        return when {
            hardBlock -> buildHardBlockRequest(strictest, action, targetNodeText, targetNodeDesc, currentPackage)
            strictest == Risk.NONE -> null
            else -> buildRequest(strictest, action, targetNodeText, targetNodeDesc, currentPackage)
        }
    }

    private fun buildHardBlockRequest(
        risk: Risk,
        action: GeminiClient.Action,
        targetNodeText: String?,
        targetNodeDesc: String?,
        currentPackage: String
    ): ConfirmationRequest {
        val target = listOfNotNull(targetNodeText, targetNodeDesc)
            .firstOrNull { it.isNotBlank() }
            ?.take(80)
            .orEmpty()
        val label = when {
            target.isNotBlank() -> "\"$target\""
            action.reason.isNotBlank() -> "\"${action.reason.take(80)}\""
            else -> "this ${if (risk == Risk.PAY) "payment" else "destructive"} button"
        }
        val body = buildString {
            append("Blocked $label for your safety. Please tap it manually if you want to proceed.")
            if (currentPackage.isNotBlank()) append("\nApp: $currentPackage")
        }
        return ConfirmationRequest(
            risk = risk,
            title = "Action blocked — manual tap required",
            body = body,
            hardBlock = true
        )
    }

    private fun buildRequest(
        risk: Risk,
        action: GeminiClient.Action,
        targetNodeText: String?,
        targetNodeDesc: String?,
        currentPackage: String
    ): ConfirmationRequest {
        val title = when (risk) {
            Risk.DELETE -> "Confirm delete?"
            Risk.PAY -> "Confirm payment?"
            Risk.INSTALL -> "Confirm install?"
            Risk.NONE -> "Confirm action?"
        }
        val target = listOfNotNull(targetNodeText, targetNodeDesc)
            .firstOrNull { it.isNotBlank() }
            ?.take(80)
            .orEmpty()
        val detail = buildString {
            if (action.reason.isNotBlank()) append(action.reason)
            if (target.isNotBlank() && !contains(target, ignoreCase = true)) {
                if (isNotEmpty()) append("\n")
                append("Button: \"$target\"")
            }
            if (currentPackage.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append("App: $currentPackage")
            }
        }.ifBlank { "Action: ${action.type}" }
        return ConfirmationRequest(risk, title, detail)
    }

    /**
     * Checks an exact shell command before pasting into Termux.
     * Splits on ; && || | and subshell boundaries and requires confirmation ONLY for dangerous operations.
     */
    fun classifyTerminalCommand(rawCommand: String): ConfirmationRequest? {
        val command = rawCommand.trim()
        if (command.isEmpty()) return null
        if (BridgePrivacyGuard.isTokenSensitiveCommand(command)) {
            return ConfirmationRequest(
                risk = Risk.DELETE,
                title = "Bridge token blocked",
                body = "Refused to run a terminal command that references the Linux Bridge token or script.",
                hardBlock = true
            )
        }

        val forkBomb = Regex(""":\s*\(\s*\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:""")
        if (forkBomb.containsMatchIn(command)) {
            return ConfirmationRequest(Risk.DELETE, "Confirm terminal command?", "Dangerous command (fork bomb):\n$command")
        }

        val redirectDev = Regex(""">{1,2}\s*/dev/(?:sd|hd|nvme|mmcblk|vd|block|loop|zero|mem|kmem)[^\s]*""", RegexOption.IGNORE_CASE)
        if (redirectDev.containsMatchIn(command)) {
            return ConfirmationRequest(Risk.DELETE, "Confirm terminal command?", "Writes to /dev block device:\n$command")
        }

        val segments = splitShellSegments(command)
        val rmRecursiveForce = Regex("""\brm\b[^;\n]*\s-(?:[a-zA-Z]*r[a-zA-Z]*f|[a-zA-Z]*f[a-zA-Z]*r)\b""")
        val systemDanger = Regex("""(^|\s)(mkfs(?:\.[a-z0-9]+)?|dd|shutdown|reboot|poweroff|halt)\b""")
        val deleteCmd = Regex("""(^|\s)(rm|rmdir|shred|truncate)\b""")
        val findDelete = Regex("""\bfind\b.*\s-delete\b""")

        for (seg in segments) {
            val s = seg.trim()
            if (s.isEmpty()) continue
            if (rmRecursiveForce.containsMatchIn(s)) {
                return ConfirmationRequest(Risk.DELETE, "Confirm terminal command?", "Recursive force delete:\n$command")
            }
            if (systemDanger.containsMatchIn(s)) {
                return ConfirmationRequest(Risk.DELETE, "Confirm terminal command?", "System/disk command:\n$command")
            }
            if (findDelete.containsMatchIn(s)) {
                if (targetsOutsideTermuxHome(s)) {
                    return ConfirmationRequest(Risk.DELETE, "Confirm terminal command?", "Deletes files outside Termux home:\n$command")
                }
            }
            if (deleteCmd.containsMatchIn(s)) {
                if (targetsOutsideTermuxHome(s)) {
                    return ConfirmationRequest(Risk.DELETE, "Confirm terminal command?", "Deletes/truncates outside Termux home:\n$command")
                }
            }
        }
        return null
    }

    private fun splitShellSegments(command: String): List<String> {
        val result = mutableListOf<String>()
        val normalized = command
            .replace("$(", "\n")
            .replace("`", "\n")
            .replace("(", "\n")
            .replace(")", "\n")
        for (part in normalized.split(Regex("""&&|\|\||[;|\n]"""))) {
            val trimmed = part.trim()
            if (trimmed.isNotEmpty()) result.add(trimmed)
        }
        return result
    }

    private fun targetsOutsideTermuxHome(segment: String): Boolean {
        val tokens = segment.split(Regex("""\s+"""))
            .drop(1) // command name
            .filter { it.isNotBlank() && !it.startsWith("-") }
        if (tokens.isEmpty()) return false
        for (tok in tokens) {
            val unquoted = tok.trim('"', '\'')
            if (unquoted.startsWith("/")) {
                val home = AgentConstants.TERMUX_HOME_PATH
                if (unquoted != home && !unquoted.startsWith("$home/")) return true
            }
            if (unquoted.startsWith("..") || unquoted.contains("/../") || unquoted.endsWith("/..")) {
                return true
            }
            if (unquoted.startsWith("$") &&
                !unquoted.startsWith("\$HOME") &&
                !unquoted.startsWith("\${HOME}")
            ) {
                return true
            }
        }
        return false
    }
}
