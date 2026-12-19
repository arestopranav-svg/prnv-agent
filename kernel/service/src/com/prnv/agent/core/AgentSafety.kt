package com.prnv.agent.core

import android.view.accessibility.AccessibilityNodeInfo

/**
 * Safety classifier for personal PRNV Agent use:
 * Allows explicit user-requested send/call/open/search/reply without confirmation.
 * Requires Yes/No confirmation ONLY for delete, pay, and install.
 */
internal object AgentSafety {
    enum class Risk { NONE, DELETE, PAY, INSTALL }

    data class ConfirmationRequest(
        val risk: Risk,
        val title: String,
        val body: String
    )

    private val deleteTerms = Regex(
        pattern = """\b(delete|remove\s+permanently|erase|wipe|uninstall|clear\s+data|clear\s+all\s+data|factory\s+reset|delete\s+account|delete\s+chat|delete\s+message|delete\s+for\s+everyone|delete\s+photo)\b""",
        option = RegexOption.IGNORE_CASE
    )

    // Note: intentionally does NOT match bare "send" so messaging Send is never mistaken for payment.
    private val payTerms = Regex(
        pattern = """\b(pay|pay\s+now|make\s+payment|confirm\s+payment|complete\s+payment|upi|upi\s+pin|transfer\s+money|send\s+money|send\s+₹|send\s+rs|purchase|buy\s+now|confirm\s+purchase|place\s+order|submit\s+order|confirm\s+order|checkout|proceed\s+to\s+pay)\b""",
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
            isSensitiveText(node.viewIdResourceName)
    }

    fun classifyAction(
        action: GeminiClient.Action,
        currentPackage: String,
        targetNodeText: String?,
        targetNodeDesc: String?
    ): ConfirmationRequest? {
        if (action.type in setOf("done", "wait", "back", "home", "send")) return null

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
                    body = "Refused to type into a password or OTP field."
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
                    body = action.reason.ifBlank { "Anisha paused for your confirmation." }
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
        fun bump(candidate: Risk) {
            if (candidate.ordinal > strictest.ordinal) strictest = candidate
        }

        if (deleteTerms.containsMatchIn(nodeText) || deleteTerms.containsMatchIn(action.reason)) {
            bump(Risk.DELETE)
        }
        if (payTerms.containsMatchIn(nodeText) || payTerms.containsMatchIn(action.reason)) {
            bump(Risk.PAY)
        }
        if (pkgLower in knownPaymentPackages) {
            // Inside a known payment app, guard taps that confirm/proceed/submit/pay/send money.
            val payActionInApp = Regex(
                """\b(pay|send\s+money|proceed|confirm|continue\s+to\s+pay|transfer|buy|submit)\b""",
                RegexOption.IGNORE_CASE
            )
            if (payActionInApp.containsMatchIn(nodeText) || payActionInApp.containsMatchIn(action.reason)) {
                bump(Risk.PAY)
            }
        }
        if (installTerms.containsMatchIn(nodeText) ||
            (pkgLower in installerPackages && nodeText.contains("install", ignoreCase = true))
        ) {
            bump(Risk.INSTALL)
        }

        return if (strictest == Risk.NONE) null
        else buildRequest(strictest, action, targetNodeText, targetNodeDesc, currentPackage)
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
}
