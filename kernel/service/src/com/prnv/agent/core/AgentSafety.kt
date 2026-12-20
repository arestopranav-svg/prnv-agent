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
        if (action.type in setOf("done", "wait", "back", "home", "send", "ask_user")) return null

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

    /**
     * Checks an exact shell command before pasting into Termux.
     * Splits on ; && || | and subshell boundaries and requires confirmation ONLY for dangerous operations.
     */
    fun classifyTerminalCommand(rawCommand: String): ConfirmationRequest? {
        val command = rawCommand.trim()
        if (command.isEmpty()) return null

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
