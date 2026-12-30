package com.prnv.agent.art

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.prnv.agent.R
import com.prnv.agent.ScopeAuditStorage
import com.prnv.agent.art.glass.GlassDialogHelper
import com.prnv.agent.bridge.BridgeTokenStorage
import com.prnv.agent.core.audit.ApprovalDecision
import com.prnv.agent.core.audit.ApprovalRequest
import com.prnv.agent.core.audit.BridgeBudgetTracker
import com.prnv.agent.core.audit.BridgeJobRequest
import com.prnv.agent.core.audit.BridgeJobType
import com.prnv.agent.core.audit.BridgePermissionTier
import com.prnv.agent.core.audit.BridgeSetupCommands
import com.prnv.agent.core.audit.CheckStatus
import com.prnv.agent.core.audit.LinuxBridgeClient
import com.prnv.agent.core.audit.LinuxBridgeConstants
import com.prnv.agent.core.audit.RunMode
import com.prnv.agent.core.audit.ScopeGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated dark-glass Linux Bridge setup & check screen matching ScopeAuditView/NightDutyView.
 * Runs under FLAG_SECURE while visible; token input is masked and cleared immediately after save.
 */
internal class LinuxBridgeView(
    context: Context,
    private val auditStorage: ScopeAuditStorage,
    private val uiScope: CoroutineScope
) : LinearLayout(context) {

    private val bgCardFill = 0xCC17171C.toInt()
    private val fieldFill = 0xFF121215.toInt()
    private val glassBorder = 0x26FFFFFF.toInt()
    private val borderColor = 0xFF2A2A30.toInt()
    private val textPrimary = 0xFFF5F5F7.toInt()
    private val textSecondary = 0xFF9C9CA6.toInt()
    private val accentBlue = 0xFF0A84FF.toInt()
    private val doneGreen = 0xFF30D158.toInt()
    private val warnAmber = 0xFFFF9F0A.toInt()
    private val errCoral = 0xFFFF453A.toInt()

    private val tokenStorage = BridgeTokenStorage(context)
    private var stopFlag = AtomicBoolean(false)
    private var running = false

    private val healthBadge = TextView(context).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        textSize = 13f
        setTextColor(warnAmber)
        text = "Status: Not checked yet"
    }
    private val tokenSummaryText = TextView(context).apply {
        typeface = Typeface.SANS_SERIF
        textSize = 12f
        setTextColor(textSecondary)
    }
    private val portInput = inputField(LinuxBridgeConstants.DEFAULT_PORT.toString(), number = true)
    private val tokenInput = inputField("Paste 32+ char bridge token (masked)", secret = true).apply {
        contentDescription = "Linux bridge token input"
    }
    private val startCmdText = TextView(context).apply {
        typeface = Typeface.MONOSPACE
        textSize = 11.5f
        setTextColor(textPrimary)
        background = roundedBox(fieldFill, 10f, borderColor)
        setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
        setTextIsSelectable(true)
    }
    private val jobResultText = TextView(context).apply {
        typeface = Typeface.SANS_SERIF
        textSize = 12f
        setTextColor(textSecondary)
        text = "No bridge check executed yet."
    }

    private val jobTypes = BridgeJobType.entries.toList()
    private val jobTypeSpinner = Spinner(context)
    private val checkNameSpinner = Spinner(context)
    private val methodSpinner = Spinner(context)
    private val maxReqInput = inputField("5", number = true)

    init {
        orientation = VERTICAL
        buildUi()
        refresh()
    }

    fun refresh() {
        portInput.setText(tokenStorage.loadPort().toString())
        tokenSummaryText.text = "Stored token: ${tokenStorage.maskedSummary()}"
        startCmdText.text = BridgeSetupCommands.startCommand(tokenStorage.loadPort())
        checkHealthAsync()
    }

    private fun buildUi() {
        // 1. Live Status & Auth card
        addView(cardContainer().apply {
            addView(sectionTitle(context.getString(R.string.bridge_title)))
            addView(mutedBody("Local loopback only (127.0.0.1). Bidirectional HMAC-SHA256 challenge-response; token is never sent over the wire or logged."))
            addView(healthBadge, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
            addView(
                actionButton(context.getString(R.string.bridge_check_health), accentBlue) { checkHealthAsync() },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
        }, cardLp())

        // 2. Token & Port card (masked, FLAG_SECURE while open)
        addView(cardContainer().apply {
            addView(sectionTitle("Authentication & Port"))
            addView(tokenSummaryText)
            addView(fieldLabel("Loopback port (1024–65535 on 127.0.0.1)"))
            addView(portInput)
            addView(fieldLabel("Bridge token (masked, Android Keystore AES-256-GCM)"))
            addView(tokenInput)
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(
                    actionButton(context.getString(R.string.bridge_save_token), doneGreen) { saveTokenAndPort() },
                    LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                )
                addView(
                    actionButton(context.getString(R.string.bridge_clear_token), errCoral) { clearToken() },
                    LayoutParams(0, WRAP_CONTENT, 1f)
                )
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
            addView(
                mutedBody(BridgeSetupCommands.LIMITATION_NOTE),
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
            )
        }, cardLp())

        // 3. Termux Debian One-Time Setup Commands
        addView(cardContainer().apply {
            addView(sectionTitle("Termux Debian Setup (One-Time)"))
            addView(mutedBody("Copy each command into Termux Debian. The token is entered with hidden input (chmod 600) and never appears in commands or shell history."))

            addView(commandRow("1. Install Python in Termux", BridgeSetupCommands.INSTALL))
            addView(commandRow("2. Set token (hidden input, chmod 600)", BridgeSetupCommands.SET_TOKEN_HIDDEN))

            addView(fieldLabel("3. Start bridge (after copying bridge/olentu_bridge.py to ~/olentu-bridge/)"))
            addView(startCmdText)
            addView(actionButton("Copy Start Command", accentBlue) {
                copyText("Start command", BridgeSetupCommands.startCommand(tokenStorage.loadPort()))
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })

            addView(commandRow("4. Stop bridge", BridgeSetupCommands.STOP))
        }, cardLp())

        // 4. Manual Bridge Job Runner (per-module approval required)
        addView(cardContainer().apply {
            addView(sectionTitle("Run Allowlisted Bridge Check"))
            addView(mutedBody("Runs against your saved authorized Program Profile with scope lock, shared budget, redaction, and explicit per-module approval."))

            addView(fieldLabel("Job type"))
            jobTypeSpinner.adapter = darkAdapter(jobTypes.map { it.wireName })
            jobTypeSpinner.minimumHeight = context.dp(48)
            addView(jobTypeSpinner)

            val checkLabel = fieldLabel("Fixed scope_audit_check name")
            checkNameSpinner.adapter = darkAdapter(LinuxBridgeConstants.FIXED_SCOPE_AUDIT_CHECKS)
            checkNameSpinner.minimumHeight = context.dp(48)
            addView(checkLabel)
            addView(checkNameSpinner)

            val methodLabel = fieldLabel("HTTP method (http_headers only)")
            methodSpinner.adapter = darkAdapter(listOf("GET", "HEAD"))
            methodSpinner.minimumHeight = context.dp(48)
            addView(methodLabel)
            addView(methodSpinner)

            addView(fieldLabel("Max target requests for this job (1–40)"))
            addView(maxReqInput)

            fun updateSpinners() {
                val jt = jobTypes.getOrNull(jobTypeSpinner.selectedItemPosition) ?: BridgeJobType.DNS_LOOKUP
                val isScopeCheck = jt == BridgeJobType.SCOPE_AUDIT_CHECK
                val isHeaders = jt == BridgeJobType.HTTP_HEADERS
                checkLabel.visibility = if (isScopeCheck) View.VISIBLE else View.GONE
                checkNameSpinner.visibility = if (isScopeCheck) View.VISIBLE else View.GONE
                methodLabel.visibility = if (isHeaders) View.VISIBLE else View.GONE
                methodSpinner.visibility = if (isHeaders) View.VISIBLE else View.GONE
            }
            jobTypeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updateSpinners()
                override fun onNothingSelected(parent: AdapterView<*>?) = updateSpinners()
            }
            updateSpinners()

            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(
                    actionButton(context.getString(R.string.bridge_run_job), accentBlue) { runBridgeCheck() },
                    LayoutParams(0, WRAP_CONTENT, 2f).apply { marginEnd = context.dp(6) }
                )
                addView(
                    actionButton(context.getString(R.string.bridge_stop_job), errCoral) {
                        stopFlag.set(true)
                        toast("Stop requested.")
                    },
                    LayoutParams(0, WRAP_CONTENT, 1f)
                )
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })

            addView(jobResultText, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        }, cardLp())
    }

    private fun commandRow(title: String, command: String): View = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(fieldLabel(title))
        addView(TextView(context).apply {
            text = command
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextColor(textPrimary)
            background = roundedBox(fieldFill, 10f, borderColor)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            setTextIsSelectable(true)
        })
        addView(actionButton("Copy", accentBlue) { copyText(title, command) },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
    }

    private fun saveTokenAndPort() {
        val portVal = portInput.text.toString().trim().toIntOrNull()
        if (portVal == null || portVal !in 1024..65535) {
            toast("Port must be between 1024 and 65535.")
            return
        }
        tokenStorage.savePort(portVal)
        startCmdText.text = BridgeSetupCommands.startCommand(portVal)

        val candidate = tokenInput.text.toString().trim()
        if (candidate.isNotEmpty()) {
            if (candidate.length < LinuxBridgeConstants.MIN_TOKEN_LENGTH) {
                toast("Bridge token must be at least 32 characters.")
                return
            }
            val saved = tokenStorage.saveToken(candidate)
            tokenInput.setText("") // Clear masked field immediately.
            if (!saved) {
                toast("Could not save token (Android Keystore unavailable).")
                return
            }
            toast("Bridge token saved in Android Keystore.")
        } else {
            toast("Port saved.")
        }
        tokenSummaryText.text = "Stored token: ${tokenStorage.maskedSummary()}"
        checkHealthAsync()
    }

    private fun clearToken() {
        tokenStorage.clearToken()
        tokenInput.setText("")
        tokenSummaryText.text = "Stored token: ${tokenStorage.maskedSummary()}"
        healthBadge.text = "Status: Offline (no token configured)"
        healthBadge.setTextColor(warnAmber)
        toast("Bridge token cleared.")
    }

    private fun checkHealthAsync() {
        healthBadge.text = "Status: Checking 127.0.0.1:${tokenStorage.loadPort()}…"
        healthBadge.setTextColor(textSecondary)
        val client = LinuxBridgeClient(
            port = tokenStorage.loadPort(),
            tokenProvider = { tokenStorage.loadToken() }
        )
        uiScope.launch {
            val status = withContext(Dispatchers.IO) { client.checkHealth() }
            if (status.online) {
                val verSuffix = if (status.version.isNotBlank()) " v${status.version}" else ""
                healthBadge.text = "Status: ONLINE$verSuffix — ${status.message}"
                healthBadge.setTextColor(doneGreen)
            } else {
                healthBadge.text = "Status: OFFLINE — ${status.message}"
                healthBadge.setTextColor(errCoral)
            }
        }
    }

    private fun runBridgeCheck() {
        if (running) {
            toast("A bridge check is already running.")
            return
        }
        val profile = auditStorage.loadProfile()
        val errors = profile.validationErrors()
        if (errors.isNotEmpty()) {
            jobResultText.text = "Profile invalid: ${errors.joinToString(" ")}"
            jobResultText.setTextColor(errCoral)
            return
        }
        val jt = jobTypes.getOrNull(jobTypeSpinner.selectedItemPosition) ?: BridgeJobType.DNS_LOOKUP
        val checkName = if (jt == BridgeJobType.SCOPE_AUDIT_CHECK) {
            LinuxBridgeConstants.FIXED_SCOPE_AUDIT_CHECKS.getOrNull(checkNameSpinner.selectedItemPosition).orEmpty()
        } else ""
        val method = if (jt == BridgeJobType.HTTP_HEADERS) {
            if (methodSpinner.selectedItemPosition == 1) "HEAD" else "GET"
        } else "GET"
        val maxReq = (maxReqInput.text.toString().trim().toIntOrNull() ?: 5).coerceIn(1, 40)

        val jobId = "br_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val req = BridgeJobRequest.fromProfile(
            jobId = jobId,
            jobType = jt,
            profile = profile,
            httpMethod = method,
            checkName = checkName,
            maxRequests = maxReq
        )
        val tier = BridgePermissionTier.classify(jt, checkName)
        val client = LinuxBridgeClient(
            port = tokenStorage.loadPort(),
            tokenProvider = { tokenStorage.loadToken() }
        )
        val gate = ScopeGate(profile)
        val budget = BridgeBudgetTracker(maxRequests = profile.effectiveMaxRequests())

        running = true
        stopFlag = AtomicBoolean(false)
        jobResultText.text = "Waiting for per-module approval (${req.effectiveModuleName()}, tier ${tier.name})…"
        jobResultText.setTextColor(textSecondary)

        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                client.executeJob(
                    request = req,
                    profile = profile,
                    scopeGate = gate,
                    budgetTracker = budget,
                    runMode = RunMode.MANUAL,
                    approvalPrompt = { approval -> promptApprovalBlocking(approval) },
                    stopFlag = stopFlag
                )
            }
            running = false
            val color = when (result.status) {
                CheckStatus.SAFE -> doneGreen
                CheckStatus.BASELINE -> accentBlue
                CheckStatus.SUSPICIOUS -> warnAmber
                CheckStatus.INCONCLUSIVE -> errCoral
            }
            jobResultText.setTextColor(color)
            jobResultText.text = buildString {
                appendLine("[${result.status.name}] ${req.effectiveModuleName()} (tier ${tier.name})")
                appendLine("Job ID: ${result.jobId} | ${result.durationMs}ms | Requests used: ${result.requestsUsed}")
                if (result.evidence.isNotBlank()) appendLine("Evidence: ${result.evidence}")
                if (result.error.isNotBlank()) append("Note/Error: ${result.error}")
            }.trim()
        }
    }

    private fun promptApprovalBlocking(req: ApprovalRequest): ApprovalDecision {
        val latch = CountDownLatch(1)
        val ref = AtomicReference(ApprovalDecision.REJECTED)
        val posted = post {
            val dlg = AlertDialog.Builder(context, R.style.GlassOptionsDialog)
                .setTitle("Approve Bridge Check (${req.tier.name})")
                .setMessage(
                    "Module: ${req.entry.module}\n" +
                        "Target: ${req.entry.target}\n" +
                        "Type: ${req.entry.requestTypes.joinToString(", ")}\n" +
                        "Max requests: ${req.entry.estimatedRequestCount}\n\n" +
                        "No request is sent unless you approve."
                )
                .setPositiveButton("Approve") { _, _ ->
                    ref.set(ApprovalDecision.APPROVED)
                    latch.countDown()
                }
                .setNegativeButton("Skip") { _, _ ->
                    ref.set(ApprovalDecision.REJECTED)
                    latch.countDown()
                }
                .setOnCancelListener {
                    ref.set(ApprovalDecision.REJECTED)
                    latch.countDown()
                }
                .create()
            dlg.show()
            GlassDialogHelper.applyGlass(dlg, context)
        }
        if (!posted) return ApprovalDecision.REJECTED
        return try {
            latch.await()
            ref.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ApprovalDecision.REJECTED
        }
    }

    private fun copyText(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("Copied $label.")
    }

    private fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    private fun darkAdapter(items: List<String>) = ArrayAdapter(
        context,
        android.R.layout.simple_spinner_item,
        items
    ).apply {
        setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    }

    private fun cardContainer() = LinearLayout(context).apply {
        orientation = VERTICAL
        background = roundedBox(bgCardFill, 20f, glassBorder)
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
    }

    private fun cardLp() = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        bottomMargin = context.dp(12)
    }

    private fun sectionTitle(s: String) = TextView(context).apply {
        text = s
        textSize = 14.5f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(textPrimary)
        setPadding(0, 0, 0, context.dp(4))
    }

    private fun fieldLabel(s: String) = TextView(context).apply {
        text = s
        typeface = Typeface.SANS_SERIF
        textSize = 11.5f
        setTextColor(textSecondary)
        setPadding(0, context.dp(8), 0, context.dp(2))
    }

    private fun mutedBody(s: String) = TextView(context).apply {
        text = s
        typeface = Typeface.SANS_SERIF
        textSize = 12f
        setTextColor(textSecondary)
        setPadding(0, context.dp(2), 0, context.dp(2))
    }

    private fun inputField(hintText: String, number: Boolean = false, secret: Boolean = false) = EditText(context).apply {
        hint = hintText
        typeface = Typeface.SANS_SERIF
        setHintTextColor(0xFF686872.toInt())
        setTextColor(textPrimary)
        textSize = 13f
        background = roundedBox(fieldFill, 12f, borderColor)
        setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        minimumHeight = context.dp(48)
        inputType = when {
            secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            number -> InputType.TYPE_CLASS_NUMBER
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
    }

    private fun actionButton(label: String, textColor: Int, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(textColor)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        setPadding(context.dp(10), 0, context.dp(10), 0)
        background = roundedBox(0xFF202026.toInt(), 16f, borderColor)
        isClickable = true
        isFocusable = true
        contentDescription = label
        setOnClickListener { onClick() }
    }

    private fun roundedBox(fill: Int, radiusDp: Float, strokeCol: Int = 0) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = context.dp(radiusDp.toInt()).toFloat()
        setColor(fill)
        if (strokeCol != 0) setStroke(context.dp(1).coerceAtLeast(1), strokeCol)
    }
}
