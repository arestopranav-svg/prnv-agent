package com.prnv.agent.core

import android.view.accessibility.AccessibilityNodeInfo

/** Guards risky actions (send, delete, pay, install, purchase) and password/OTP inputs. */
internal object AgentSafety {
    private val riskyTerms = Regex(
        pattern = """\b(send|submit\s+order|delete|remove\s+permanently|erase|wipe|uninstall|pay|pay\s+now|checkout|purchase|buy\s+now|place\s+order|confirm\s+order|confirm\s+payment|confirm\s+purchase|transfer\s+money|send\s+money|install|update\s+app)\b""",
        option = RegexOption.IGNORE_CASE
    )

    private val otpTerms = Regex(
        pattern = """\b(otp|one[\s-]?time[\s-]?(pass|code|pin)|verification\s*code|verify\s*code|security\s*code|2fa|two[\s-]?factor|passcode|pin\s*code|cvv|cvc)\b""",
        option = RegexOption.IGNORE_CASE
    )

    private val packageInstallerIds = setOf(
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
        val hints = node.hintText
        val desc = node.contentDescription
        val id = node.viewIdResourceName
        return isSensitiveText(hints) || isSensitiveText(desc) || isSensitiveText(id)
    }

    fun checkAction(
        action: GeminiClient.Action,
        screenTextHint: String,
        currentPackage: String,
        targetNodeLabel: String?
    ): String? {
        when (action.type) {
            "ask" -> return action.reason.ifBlank { "Anisha needs your confirmation before continuing." }
            "done", "wait", "back", "home" -> return null
            "open_app" -> {
                val pkg = action.pkg.lowercase()
                if (pkg in packageInstallerIds && action.reason.contains("install", ignoreCase = true)) {
                    return "Confirm before opening installer: ${action.reason.ifBlank { action.pkg }}"
                }
                return null
            }
            "type" -> {
                if (otpTerms.containsMatchIn(action.reason) || otpTerms.containsMatchIn(targetNodeLabel.orEmpty())) {
                    return "Blocked typing into a password or OTP field."
                }
                return null
            }
            "tap" -> {
                val targetCheck = listOfNotNull(targetNodeLabel, action.reason).joinToString(" ")
                val match = riskyTerms.find(targetCheck)
                if (match != null) {
                    val detail = action.reason.ifBlank { targetNodeLabel.orEmpty() }
                    return "Confirm before '${match.value}'${if (detail.isNotBlank()) ": $detail" else ""}."
                }
                if (currentPackage in packageInstallerIds && screenTextHint.contains("install", ignoreCase = true)) {
                    val label = targetNodeLabel.orEmpty()
                    if (label.contains("install", ignoreCase = true) || label.contains("update", ignoreCase = true)) {
                        return "Confirm before installing: ${label.ifBlank { action.reason }}"
                    }
                }
                return null
            }
            "swipe" -> return null
            else -> return null
        }
    }
}
