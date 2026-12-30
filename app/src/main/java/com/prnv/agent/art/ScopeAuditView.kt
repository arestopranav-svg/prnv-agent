package com.prnv.agent.art

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.prnv.agent.R
import com.prnv.agent.ScopeAuditStorage
import com.prnv.agent.art.glass.GlassDialogHelper
import com.prnv.agent.core.audit.ApprovalDecision
import com.prnv.agent.core.audit.ApprovalRequest
import com.prnv.agent.core.audit.AuditConstants
import com.prnv.agent.core.audit.AuditReport
import com.prnv.agent.core.audit.AuditReportCodec
import com.prnv.agent.core.audit.AuditResumeState
import com.prnv.agent.core.audit.CheckStatus
import com.prnv.agent.core.audit.CheckpointCodec
import com.prnv.agent.core.audit.ExecutionPlan
import com.prnv.agent.core.audit.MorningQueueStatus
import com.prnv.agent.core.audit.NightEnvelope
import com.prnv.agent.core.audit.NightEnvelopeValidator
import com.prnv.agent.core.audit.ProgramProfile
import com.prnv.agent.core.audit.RunMode
import com.prnv.agent.core.audit.ScopeAuditAiGateway
import com.prnv.agent.core.audit.ScopeAuditAiPipeline
import com.prnv.agent.core.audit.ScopeAuditRunner
import com.prnv.agent.core.audit.ScopeEntry
import com.prnv.agent.core.audit.ShopifyAuditEngine
import com.prnv.agent.core.audit.ShopifyTestCredentials
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated dark-glass Scope-Audit Engine screen matching ApiKeysView aesthetics.
 * Sections:
 *  - Profile (program, username, scope, exclusions, rules, reward, rate limit, budget, auth checkbox,
 *             Shopify Mode toggle OFF by default + separate encrypted test-store credentials)
 *  - Plan & Run (classify, checklist preview, per-module approval dialog where cancel=reject,
 *                resume with re-approval, advisory AI review, limitations notice)
 *  - Reports (in-app viewer, user-tap JSON/text share, delete)
 */
internal class ScopeAuditView(
    context: Context,
    private val storage: ScopeAuditStorage,
    private val aiGateway: ScopeAuditAiGateway,
    private val uiScope: CoroutineScope,
    private val onChecklistUpdate: (com.prnv.agent.core.SessionChecklistUiState) -> Unit,
    private val onBack: () -> Unit,
    private val onBridgeSecureChanged: (Boolean) -> Unit = {}
) : LinearLayout(context) {

    private val bgColor = 0xFF0A0A0D.toInt()
    private val cardFill = 0xCC17171C.toInt()
    private val fieldFill = 0xFF121215.toInt()
    private val glassTopFill = 0xD1141418.toInt()
    private val glassBorder = 0x26FFFFFF.toInt()
    private val borderColor = 0xFF2A2A30.toInt()
    private val textPrimary = 0xFFF5F5F7.toInt()
    private val textSecondary = 0xFF9C9CA6.toInt()
    private val accentBlue = 0xFF0A84FF.toInt()
    private val doneGreen = 0xFF30D158.toInt()
    private val warnAmber = 0xFFFF9F0A.toInt()
    private val errCoral = 0xFFFF453A.toInt()

    private val runner = ScopeAuditRunner()
    private var running = false
    private var activeStopFlag = AtomicBoolean(false)
    private var activeTab = Tab.PROFILE
    private var latestPlan: ExecutionPlan? = null
    private var latestReport: AuditReport? = null
    private val apexFlagsByPattern = LinkedHashMap<String, Boolean>()

    private enum class Tab { PROFILE, RUN, REPORTS, NIGHT, BRIDGE }

    // Profile fields
    private val programInput = inputField(context.getString(R.string.audit_program_hint))
    private val usernameInput = inputField(context.getString(R.string.audit_username_hint))
    private val targetInput = inputField(context.getString(R.string.audit_target_hint))
    private val inScopeInput = inputField(context.getString(R.string.audit_in_scope_hint), multiLine = true)
    private val apexSwitchesBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val excludedInput = inputField(context.getString(R.string.audit_excluded_hint), multiLine = true)
    private val redirectHostsInput = inputField("sso.example.org\ncdn.example.net", multiLine = true)
    private val checkoutHostsInput = inputField("checkout.shopify.com\nshop.app", multiLine = true)
    private val portsInput = inputField("80, 443")
    private val rulesInput = inputField(context.getString(R.string.audit_rules_hint), multiLine = true)
    private val rewardInput = inputField(context.getString(R.string.audit_reward_hint))
    private val rateMsInput = inputField("1000", number = true)
    private val maxReqInput = inputField("40", number = true)
    private val parallelWorkersInput = inputField("3", number = true)
    private val allowPrivateCheck = CheckBox(context).apply {
        text = context.getString(R.string.audit_allow_private)
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
        textSize = 12.5f
        minimumHeight = context.dp(48)
    }
    private val authorizedCheck = CheckBox(context).apply {
        text = context.getString(R.string.audit_auth_confirm)
        typeface = Typeface.SANS_SERIF
        setTextColor(textPrimary)
        textSize = 13f
        minimumHeight = context.dp(48)
    }

    // Shopify Mode (OFF by default; separate Keystore key)
    private val shopifySwitch = Switch(context).apply {
        contentDescription = context.getString(R.string.audit_shopify_toggle)
        minimumWidth = context.dp(48)
        minimumHeight = context.dp(48)
        isChecked = false
    }
    private val shopifyCredsContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val shopAInput = inputField("my-test-store.myshopify.com")
    private val shopAClientIdInput = inputField("Client ID (Keystore encrypted)", secret = true)
    private val shopAClientSecretInput = inputField("Client secret (Keystore encrypted)", secret = true)
    private val shopBEnabledCheck = CheckBox(context).apply {
        text = context.getString(R.string.audit_shopify_store_b_enable)
        setTextColor(textSecondary)
        textSize = 12.5f
        minimumHeight = context.dp(48)
    }
    private val shopBInput = inputField("my-second-test-store.myshopify.com")
    private val shopApiVersionInput = inputField(AuditConstants.DEFAULT_SHOPIFY_API_VERSION)
    private val shopExpectedScopesInput = inputField("read_products, read_orders")
    private val shopOwnConfirmCheck = CheckBox(context).apply {
        text = context.getString(R.string.audit_shopify_own_confirm)
        setTextColor(warnAmber)
        textSize = 12.5f
        minimumHeight = context.dp(48)
    }

    private val subtitleView = TextView(context).apply {
        text = context.getString(R.string.audit_subtitle)
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val scrollView = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
    }

    private val bodyContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(32))
    }

    private val profileSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val runSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val reportsSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val nightDutyView = NightDutyView(context, storage)
    private val linuxBridgeView = LinuxBridgeView(context, storage, uiScope)
    private val planBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val envelopeStatusLabel = TextView(context).apply {
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
        text = "No Night Envelope configured."
    }
    private val envelopeScopeInput = inputField("Subset of in-scope domains (one per line)", multiLine = true)
    private val envelopeBudgetInput = inputField("20", number = true)
    private val envelopeDurationMinInput = inputField("60", number = true)
    private val morningQueueBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val reportsListBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val statusLabel = TextView(context).apply {
        textSize = 12.5f
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
        text = context.getString(R.string.audit_status_idle)
    }

    private lateinit var tabProfileBtn: TextView
    private lateinit var tabRunBtn: TextView
    private lateinit var tabReportsBtn: TextView
    private lateinit var tabNightBtn: TextView
    private lateinit var tabBridgeBtn: TextView

    private val topBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(8), context.dp(8), context.dp(14), context.dp(8))
        background = roundedBox(glassTopFill, 28f, glassBorder)
        elevation = context.dp(8).toFloat()

        val backBtn = TextView(context).apply {
            text = "‹"
            textSize = 26f
            setTextColor(accentBlue)
            gravity = Gravity.CENTER
            minimumWidth = context.dp(48)
            minimumHeight = context.dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.back)
            background = circleBox(0x16FFFFFF)
            setOnClickListener { onBack() }
            attachPressScale(this)
        }
        addView(backBtn, LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply { marginEnd = context.dp(8) })
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = context.getString(R.string.scope_audit_title)
                    textSize = 16.5f
                    typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                    setTextColor(textPrimary)
                })
                addView(subtitleView)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(bgColor)
        buildProfileSection()
        buildRunSection()
        buildReportsSection()
        buildTabs()

        addView(
            topBar,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                setMargins(context.dp(14), context.dp(10), context.dp(14), context.dp(6))
            }
        )
        bodyContainer.addView(profileSection)
        bodyContainer.addView(runSection)
        bodyContainer.addView(reportsSection)
        bodyContainer.addView(nightDutyView)
        bodyContainer.addView(linuxBridgeView)
        scrollView.addView(bodyContainer, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(scrollView, LayoutParams(MATCH_PARENT, 0, 1f))

        loadFromStorage()
        selectTab(Tab.PROFILE)
    }

    override fun onDetachedFromWindow() {
        com.prnv.agent.core.audit.BridgePrivacyGuard.setBridgeSetupVisible(false)
        onBridgeSecureChanged(false)
        super.onDetachedFromWindow()
    }

    private fun buildTabs() {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, context.dp(12))
        }
        tabProfileBtn = chipButton(context.getString(R.string.audit_tab_profile), textPrimary) { selectTab(Tab.PROFILE) }
        tabRunBtn = chipButton(context.getString(R.string.audit_tab_run), textPrimary) { selectTab(Tab.RUN) }
        tabReportsBtn = chipButton(context.getString(R.string.audit_tab_reports), textPrimary) {
            refreshReportsList()
            selectTab(Tab.REPORTS)
        }
        tabNightBtn = chipButton(context.getString(R.string.audit_tab_night), textPrimary) {
            nightDutyView.refresh()
            selectTab(Tab.NIGHT)
        }
        tabBridgeBtn = chipButton(context.getString(R.string.audit_tab_bridge), textPrimary) {
            linuxBridgeView.refresh()
            selectTab(Tab.BRIDGE)
        }
        listOf(tabProfileBtn, tabRunBtn, tabReportsBtn, tabNightBtn, tabBridgeBtn).forEachIndexed { idx, btn ->
            btn.setPadding(context.dp(12), 0, context.dp(12), 0)
            bar.addView(btn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (idx < 4) marginEnd = context.dp(6)
            })
        }
        val strip = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(bar, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        bodyContainer.addView(strip, 0)
    }

    private fun selectTab(tab: Tab) {
        activeTab = tab
        profileSection.visibility = if (tab == Tab.PROFILE) View.VISIBLE else View.GONE
        runSection.visibility = if (tab == Tab.RUN) View.VISIBLE else View.GONE
        reportsSection.visibility = if (tab == Tab.REPORTS) View.VISIBLE else View.GONE
        nightDutyView.visibility = if (tab == Tab.NIGHT) View.VISIBLE else View.GONE
        linuxBridgeView.visibility = if (tab == Tab.BRIDGE) View.VISIBLE else View.GONE

        val bridgeVisible = tab == Tab.BRIDGE
        com.prnv.agent.core.audit.BridgePrivacyGuard.setBridgeSetupVisible(bridgeVisible)
        onBridgeSecureChanged(bridgeVisible)

        fun styleTab(btn: TextView, selected: Boolean) {
            btn.background = roundedBox(if (selected) 0x330A84FF else 0xFF202026.toInt(), 16f, if (selected) accentBlue else borderColor)
            btn.setTextColor(if (selected) accentBlue else textSecondary)
        }
        styleTab(tabProfileBtn, tab == Tab.PROFILE)
        styleTab(tabRunBtn, tab == Tab.RUN)
        styleTab(tabReportsBtn, tab == Tab.REPORTS)
        styleTab(tabNightBtn, tab == Tab.NIGHT)
        styleTab(tabBridgeBtn, tab == Tab.BRIDGE)
    }

    private fun buildProfileSection() {
        val card = cardContainer().apply {
            addView(sectionTitle(context.getString(R.string.audit_section_program)))
            addView(fieldLabel("Program name"))
            addView(programInput)
            addView(fieldLabel("Platform username (User-Agent)"))
            addView(usernameInput)
            addView(fieldLabel("Target URL or domain"))
            addView(targetInput)
            addView(fieldLabel("In-scope domains (one per line)"))
            addView(inScopeInput)
            addView(fieldLabel("Wildcard apex switches (on = include root domain)"))
            addView(apexSwitchesBox)
            addView(fieldLabel("Excluded domains (always win, one per line)"))
            addView(excludedInput)
            addView(fieldLabel("Approved redirect hosts (exact host, follow-only, one per line)"))
            addView(redirectHostsInput)
            addView(fieldLabel("Shopify checkout hosts (exact host, Shopify mode ON only)"))
            addView(checkoutHostsInput)
            addView(fieldLabel("Allowed ports (comma-separated)"))
            addView(portsInput)
            addView(allowPrivateCheck)
            addView(fieldLabel("Automation rules text"))
            addView(rulesInput)
            addView(fieldLabel("Reward info text"))
            addView(rewardInput)
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(labeledColumn("Rate limit (ms)", rateMsInput), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                    addView(labeledColumn("Max req/run", maxReqInput), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                    addView(labeledColumn("Parallel (1-4)", parallelWorkersInput), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
            addView(authorizedCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        }
        profileSection.addView(card, cardLayoutParams())

        val shopifyCard = cardContainer().apply {
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(sectionTitle(context.getString(R.string.audit_shopify_title)), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(shopifySwitch)
                }
            )
            addView(mutedBody(context.getString(R.string.audit_shopify_warning)))

            shopifyCredsContainer.addView(fieldLabel("Store A domain (<handle>.myshopify.com)"))
            shopifyCredsContainer.addView(shopAInput)
            shopifyCredsContainer.addView(fieldLabel("Store A Client ID (separate Keystore key)"))
            shopifyCredsContainer.addView(shopAClientIdInput)
            shopifyCredsContainer.addView(fieldLabel("Store A Client Secret (separate Keystore key)"))
            shopifyCredsContainer.addView(shopAClientSecretInput)
            shopifyCredsContainer.addView(shopBEnabledCheck)
            shopifyCredsContainer.addView(fieldLabel("Store B domain (optional, own store only)"))
            shopifyCredsContainer.addView(shopBInput)
            shopifyCredsContainer.addView(fieldLabel("API version"))
            shopifyCredsContainer.addView(shopApiVersionInput)
            shopifyCredsContainer.addView(fieldLabel("Expected scopes (comma-separated)"))
            shopifyCredsContainer.addView(shopExpectedScopesInput)
            shopifyCredsContainer.addView(shopOwnConfirmCheck)
            shopifyCredsContainer.addView(
                chipButton(context.getString(R.string.audit_clear_shopify_creds), errCoral) {
                    storage.clearShopifyCredentials()
                    shopAClientIdInput.setText("")
                    shopAClientSecretInput.setText("")
                    shopOwnConfirmCheck.isChecked = false
                    toast("Encrypted Shopify test credentials cleared.")
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
            addView(shopifyCredsContainer)
            shopifySwitch.setOnCheckedChangeListener { _, checked ->
                shopifyCredsContainer.visibility = if (checked) View.VISIBLE else View.GONE
            }
            shopifyCredsContainer.visibility = View.GONE
        }
        profileSection.addView(shopifyCard, cardLayoutParams())

        profileSection.addView(
            chipButton(context.getString(R.string.audit_save_profile), doneGreen) {
                saveCurrentProfile()
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
        )

        profileSection.addView(
            cardContainer().apply {
                addView(sectionTitle("Scope Limits & Omitted Tests"))
                addView(mutedBody(AuditConstants.CHROME_LIMITATION_NOTICE))
                addView(mutedBody("\nOmitted mutating Shopify tests:\n" + ShopifyAuditEngine.omittedMutatingTests.joinToString("\n") { "• $it" }))
            },
            cardLayoutParams()
        )
    }

    private fun buildRunSection() {
        val controlsCard = cardContainer().apply {
            addView(sectionTitle("Classify, Plan & Execute"))
            addView(statusLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(8) })
            addView(
                chipButton(context.getString(R.string.audit_build_plan), accentBlue) { buildAndRenderPlan() },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(8) }
            )
            addView(
                chipButton(context.getString(R.string.audit_run_approved), doneGreen) { startRun(resumeState = null) },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(8) }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(
                        chipButton(context.getString(R.string.audit_resume_run), warnAmber) {
                            when (val res = storage.loadCheckpointResult()) {
                                is CheckpointCodec.DecodeResult.Missing -> toast("No paused audit checkpoint to resume.")
                                is CheckpointCodec.DecodeResult.Corrupt -> {
                                    statusLabel.text = res.message
                                    toast(res.message)
                                }
                                is CheckpointCodec.DecodeResult.Ok -> startRun(resumeState = res.state)
                            }
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                    )
                    addView(
                        chipButton("Stop Run", errCoral) {
                            activeStopFlag.set(true)
                            statusLabel.text = "Stopping run…"
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(8) }
            )
            addView(
                chipButton(context.getString(R.string.audit_ai_advisory), accentBlue) { runAdvisoryReview() }
            )
        }
        runSection.addView(controlsCard, cardLayoutParams())

        val envelopeCard = cardContainer().apply {
            addView(sectionTitle("Night Envelope (Base Only — No Scheduler)"))
            addView(mutedBody("Binds strictly to the saved profile version. Any profile edit cancels it. NORMAL checks only; MAJOR uses default-deny Boss; CRITICAL always queues."))
            addView(envelopeStatusLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
            addView(fieldLabel("Scope subset (must be inside profile scope)"))
            addView(envelopeScopeInput)
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(labeledColumn("Budget (max req)", envelopeBudgetInput), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) })
                    addView(labeledColumn("Window (minutes)", envelopeDurationMinInput), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(
                        chipButton("Confirm Envelope", doneGreen) { confirmNightEnvelope() },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                    )
                    addView(
                        chipButton("Cancel Envelope", errCoral) {
                            storage.cancelNightEnvelope()
                            refreshEnvelopeStatus()
                            toast("Night Envelope cancelled.")
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
        }
        runSection.addView(envelopeCard, cardLayoutParams())
        runSection.addView(morningQueueBox, cardLayoutParams())
        runSection.addView(planBox, cardLayoutParams())
    }

    private fun buildReportsSection() {
        reportsSection.addView(
            cardContainer().apply {
                addView(sectionTitle("Saved Audit Reports (max ${AuditConstants.MAX_SAVED_REPORTS})"))
                addView(mutedBody("All secrets, cookies, tokens, emails, and PII are redacted before saving, AI review, or export. Reports are exported only when you tap Share."))
            },
            cardLayoutParams()
        )
        reportsSection.addView(reportsListBox, cardLayoutParams())
    }

    private fun loadFromStorage() {
        val p = storage.loadProfile()
        apexFlagsByPattern.clear()
        p.effectiveScopeEntries().forEach { apexFlagsByPattern[it.pattern.lowercase(Locale.US)] = it.includeApex }
        programInput.setText(p.programName)
        usernameInput.setText(p.platformUsername)
        targetInput.setText(p.targetUrl)
        inScopeInput.setText(p.effectiveScopeEntries().joinToString("\n") { it.pattern })
        rebuildApexSwitches()
        excludedInput.setText(p.excludedDomains.joinToString("\n"))
        redirectHostsInput.setText(p.redirectApprovedHosts.joinToString("\n"))
        checkoutHostsInput.setText(p.shopifyCheckoutHosts.joinToString("\n"))
        portsInput.setText(p.allowedPorts.joinToString(", "))
        rulesInput.setText(p.automationRulesText)
        rewardInput.setText(p.rewardInfoText)
        rateMsInput.setText(p.effectiveIntervalMs().toString())
        maxReqInput.setText(p.effectiveMaxRequests().toString())
        parallelWorkersInput.setText(p.effectiveMaxParallelChecks().toString())
        allowPrivateCheck.isChecked = p.allowListedPrivateTargets
        authorizedCheck.isChecked = p.authorizedByUser
        shopifySwitch.isChecked = p.shopifyModeEnabled
        shopifyCredsContainer.visibility = if (p.shopifyModeEnabled) View.VISIBLE else View.GONE

        val sc = storage.loadShopifyCredentials()
        shopAInput.setText(sc.storeADomain)
        shopBEnabledCheck.isChecked = sc.storeBEnabled
        shopBInput.setText(sc.storeBDomain)
        shopApiVersionInput.setText(sc.apiVersion)
        shopExpectedScopesInput.setText(sc.expectedScopes.joinToString(", "))
        shopOwnConfirmCheck.isChecked = sc.ownTestStoreConfirmed
        if (sc.storeAClientId.isNotBlank()) shopAClientIdInput.hint = "Saved (encrypted) — enter to replace"
        if (sc.storeAClientSecret.isNotBlank()) shopAClientSecretInput.hint = "Saved (encrypted) — enter to replace"

        val cpResult = storage.loadCheckpointResult()
        if (cpResult is CheckpointCodec.DecodeResult.Corrupt) {
            statusLabel.text = cpResult.message
        }
        refreshEnvelopeStatus()
        refreshMorningQueue()
        latestReport = storage.listReports().firstOrNull()
        refreshReportsList()
    }

    private fun rebuildApexSwitches() {
        apexSwitchesBox.removeAllViews()
        val wildcards = inScopeInput.text.toString().lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("*.") }
            .distinct()
            .toList()
        if (wildcards.isEmpty()) {
            apexSwitchesBox.addView(mutedBody("No wildcard entries yet (add e.g. *.example.com)."))
            return
        }
        wildcards.forEach { pat ->
            val key = pat.lowercase(Locale.US)
            val checked = apexFlagsByPattern[key] ?: true
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(mutedBody("$pat — include apex"), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(Switch(context).apply {
                    isChecked = checked
                    contentDescription = "Include apex domain for $pat"
                    minimumWidth = context.dp(48)
                    minimumHeight = context.dp(48)
                    setOnCheckedChangeListener { _, isOn -> apexFlagsByPattern[key] = isOn }
                })
            }
            apexSwitchesBox.addView(row)
        }
    }

    private fun readProfileFromForm(): ProgramProfile {
        val ports = portsInput.text.toString()
            .split(',', ' ', ';')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..65535 }
            .ifEmpty { listOf(80, 443) }
        val inScopeLines = inScopeInput.text.toString().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val entries = inScopeLines.map { line ->
            val includeApex = if (line.startsWith("*.")) apexFlagsByPattern[line.lowercase(Locale.US)] ?: true else true
            ScopeEntry(line, includeApex)
        }
        return ProgramProfile(
            programName = programInput.text.toString().trim(),
            platformUsername = usernameInput.text.toString().trim(),
            targetUrl = targetInput.text.toString().trim(),
            inScopeDomains = inScopeLines,
            excludedDomains = excludedInput.text.toString().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList(),
            allowedPorts = ports,
            allowListedPrivateTargets = allowPrivateCheck.isChecked,
            automationRulesText = rulesInput.text.toString().trim(),
            rewardInfoText = rewardInput.text.toString().trim(),
            minRequestIntervalMs = rateMsInput.text.toString().trim().toLongOrNull() ?: AuditConstants.DEFAULT_RATE_LIMIT_MS,
            maxRequestsPerRun = maxReqInput.text.toString().trim().toIntOrNull() ?: AuditConstants.DEFAULT_MAX_REQUESTS_PER_RUN,
            authorizedByUser = authorizedCheck.isChecked,
            shopifyModeEnabled = shopifySwitch.isChecked,
            scopeEntries = entries,
            redirectApprovedHosts = redirectHostsInput.text.toString().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList(),
            shopifyCheckoutHosts = checkoutHostsInput.text.toString().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList(),
            profileVersion = storage.loadProfile().profileVersion,
            maxParallelChecks = (parallelWorkersInput.text.toString().trim().toIntOrNull() ?: AuditConstants.DEFAULT_MAX_PARALLEL_CHECKS)
                .coerceIn(1, AuditConstants.MAX_PARALLEL_CHECKS)
        )
    }

    private fun confirmNightEnvelope() {
        val profile = storage.loadProfile()
        val errors = profile.validationErrors()
        if (errors.isNotEmpty()) {
            toast("Save a valid profile first: ${errors.first()}")
            return
        }
        val subset = envelopeScopeInput.text.toString().lineSequence()
            .map { it.trim() }.filter { it.isNotEmpty() }.toList()
            .ifEmpty { profile.effectiveScopeEntries().map { it.pattern } }
        val budget = (envelopeBudgetInput.text.toString().trim().toIntOrNull() ?: 20)
            .coerceIn(1, profile.effectiveMaxRequests())
        val durationMin = (envelopeDurationMinInput.text.toString().trim().toLongOrNull() ?: 60L).coerceIn(1L, 720L)
        val now = System.currentTimeMillis()
        val env = NightEnvelope(
            id = "env_${UUID.randomUUID().toString().take(8)}",
            programName = profile.programName,
            profileDigest = profile.profileDigest(),
            allowedScopeSubset = subset,
            maxRequests = budget,
            startTimeMs = now,
            endTimeMs = now + durationMin * 60_000L,
            confirmedByUser = true,
            cancelled = false
        )
        when (val check = NightEnvelopeValidator.validate(env, profile, now, 0)) {
            is NightEnvelopeValidator.ValidationResult.Invalid -> {
                envelopeStatusLabel.text = "Rejected: ${check.reason}"
                toast(check.reason)
            }
            is NightEnvelopeValidator.ValidationResult.Valid -> {
                storage.saveNightEnvelope(check.envelope)
                refreshEnvelopeStatus()
                toast("Night Envelope confirmed (no scheduling started).")
            }
        }
    }

    private fun refreshEnvelopeStatus() {
        val env = storage.loadNightEnvelope()
        val profile = storage.loadProfile()
        envelopeStatusLabel.text = if (env == null) {
            "No Night Envelope configured."
        } else {
            val res = NightEnvelopeValidator.validate(env, profile, System.currentTimeMillis(), 0)
            when (res) {
                is NightEnvelopeValidator.ValidationResult.Valid ->
                    "Active envelope (${env.id}) • max ${res.envelope.maxRequests} req • profile v${profile.profileVersion}"
                is NightEnvelopeValidator.ValidationResult.Invalid ->
                    "Inactive envelope: ${res.reason}"
            }
        }
    }

    private fun refreshMorningQueue() {
        morningQueueBox.removeAllViews()
        val items = storage.loadMorningQueue()
        val card = cardContainer().apply {
            addView(sectionTitle("Morning Queue (${items.size})"))
            if (items.isEmpty()) {
                addView(mutedBody("No queued MAJOR or CRITICAL items."))
            } else {
                items.take(10).forEach { item ->
                    addView(mutedBody("[${item.status.name} | ${item.tier.name}] ${item.module} on ${item.target} — ${item.reason}"))
                    if (item.status == MorningQueueStatus.PENDING) {
                        addView(
                            LinearLayout(context).apply {
                                orientation = LinearLayout.HORIZONTAL
                                addView(
                                    chipButton("Approve (Recheck Scope)", doneGreen) {
                                        val updated = storage.approveMorningQueueItem(item.id, storage.loadProfile())
                                        toast(updated?.resolutionNote ?: "Item not found.")
                                        refreshMorningQueue()
                                    },
                                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                                )
                                addView(
                                    chipButton("Dismiss", errCoral) {
                                        storage.dismissMorningQueueItem(item.id)
                                        refreshMorningQueue()
                                    },
                                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                                )
                            },
                            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(6) }
                        )
                    }
                }
            }
        }
        morningQueueBox.addView(card)
    }

    private fun readShopifyCredsFromForm(): ShopifyTestCredentials {
        val existing = storage.loadShopifyCredentials()
        val idInput = shopAClientIdInput.text.toString().trim()
        val secretInput = shopAClientSecretInput.text.toString().trim()
        return ShopifyTestCredentials(
            storeADomain = shopAInput.text.toString().trim(),
            storeAClientId = idInput.ifEmpty { existing.storeAClientId },
            storeAClientSecret = secretInput.ifEmpty { existing.storeAClientSecret },
            storeBEnabled = shopBEnabledCheck.isChecked,
            storeBDomain = shopBInput.text.toString().trim(),
            apiVersion = shopApiVersionInput.text.toString().trim().ifEmpty { AuditConstants.DEFAULT_SHOPIFY_API_VERSION },
            expectedScopes = shopExpectedScopesInput.text.toString().split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() },
            ownTestStoreConfirmed = shopOwnConfirmCheck.isChecked
        )
    }

    private fun saveCurrentProfile() {
        val profile = readProfileFromForm()
        val okProfile = storage.saveProfile(profile)
        rebuildApexSwitches()
        refreshEnvelopeStatus()
        var okCreds = true
        if (profile.shopifyModeEnabled) {
            val creds = readShopifyCredsFromForm()
            okCreds = storage.saveShopifyCredentials(creds)
            if (okCreds) {
                shopAClientIdInput.setText("")
                shopAClientSecretInput.setText("")
                if (creds.storeAClientId.isNotBlank()) shopAClientIdInput.hint = "Saved (encrypted) — enter to replace"
                if (creds.storeAClientSecret.isNotBlank()) shopAClientSecretInput.hint = "Saved (encrypted) — enter to replace"
            }
        }
        val errors = profile.validationErrors()
        when {
            !okProfile -> toast("Could not save profile.")
            !okCreds -> toast("Could not encrypt Shopify credentials with Keystore.")
            errors.isNotEmpty() -> toast("Saved (incomplete): ${errors.first()}")
            else -> toast("Program profile saved.")
        }
    }

    private fun buildAndRenderPlan(): ExecutionPlan {
        val profile = readProfileFromForm()
        storage.saveProfile(profile)
        val creds = if (profile.shopifyModeEnabled) storage.loadShopifyCredentials() else null
        val plan = runner.plan(profile, shopifyCredsPresent = creds?.hasStoreACreds() == true)
        latestPlan = plan
        renderPlan(plan)
        onChecklistUpdate(runner.toChecklistState(plan))
        statusLabel.text = "Plan ready: ${plan.classification.decision} (digest ${plan.planDigest.take(8)})"
        return plan
    }

    private fun renderPlan(plan: ExecutionPlan) {
        planBox.removeAllViews()
        val card = cardContainer().apply {
            addView(sectionTitle("Execution Plan"))
            addView(mutedBody("Decision: ${plan.classification.decision}"))
            addView(mutedBody("Scope: ${plan.classification.scope} | Automation: ${plan.classification.automation} | Reward: ${plan.classification.reward}"))
            addView(mutedBody("Target: ${plan.targetHostname.ifEmpty { "invalid" }} (${plan.targetType.name})"))
            addView(mutedBody("Plan hash: ${plan.planDigest.take(12)}"))
            addView(mutedBody("Reason: ${plan.reason}"))
            if (plan.entries.isNotEmpty()) {
                addView(fieldLabel("Checklist Steps (${plan.entries.size})"))
                plan.entries.forEachIndexed { idx, entry ->
                    val line = "${idx + 1}. [${entry.tier.name}] ${entry.module} — ${entry.requestTypes.joinToString(", ").ifEmpty { "manual" }} (~${entry.estimatedRequestCount} req)"
                    addView(mutedBody(line))
                }
            }
        }
        planBox.addView(card)
    }

    private fun startRun(resumeState: AuditResumeState?) {
        if (running) return toast("Audit already running.")
        val profile = readProfileFromForm()
        val errors = profile.validationErrors()
        if (errors.isNotEmpty()) {
            statusLabel.text = "Blocked: ${errors.joinToString(" ")}"
            toast(errors.first())
            return
        }
        val creds = if (profile.shopifyModeEnabled) readShopifyCredsFromForm() else null
        if (profile.shopifyModeEnabled && creds != null) {
            storage.saveShopifyCredentials(creds)
        }
        storage.saveProfile(profile)
        val savedProfile = storage.loadProfile()
        running = true
        activeStopFlag = AtomicBoolean(false)
        statusLabel.text = if (resumeState != null) "Resuming audit (rechecking scope & approval)…" else "Starting audit (per-module approval required)…"

        uiScope.launch {
            try {
                val secrets = creds?.secretValues().orEmpty()
                val result = withContext(Dispatchers.IO) {
                    runner.execute(
                        profile = savedProfile,
                        shopifyCreds = creds,
                        resumeFrom = resumeState,
                        approvalPrompt = { req -> promptApprovalBlocking(req) },
                        onProgress = { state -> onChecklistUpdate(state) },
                        registerNavigationLock = true,
                        runMode = RunMode.MANUAL,
                        stopFlag = activeStopFlag,
                        onCheckpoint = { cp -> storage.saveResumeState(cp, secrets) },
                        onMorningQueueAdd = { item -> storage.addMorningQueueItem(item) }
                    )
                }
                latestPlan = result.plan
                latestReport = result.report
                storage.saveReport(result.report, secrets)
                storage.saveResumeState(result.resumeState, secrets)
                refreshMorningQueue()
                renderPlan(result.plan)
                statusLabel.text = "Done: ${result.report.findings.size} finding(s), ${result.report.totalRequestsSent} req sent." +
                    if (result.report.haltedReason.isNotBlank()) " ${result.report.haltedReason}" else ""
                refreshReportsList()
                selectTab(Tab.REPORTS)
            } catch (e: Exception) {
                statusLabel.text = "Audit stopped: ${e.javaClass.simpleName}"
            } finally {
                running = false
            }
        }
    }

    private fun promptApprovalBlocking(req: ApprovalRequest): ApprovalDecision {
        val result = AtomicReference(ApprovalDecision.REJECTED)
        val latch = CountDownLatch(1)
        val posted = post {
            val msg = buildString {
                appendLine("Target: ${req.entry.target}")
                appendLine("Check: ${req.entry.module} [Tier: ${req.tier.name}]")
                appendLine("Requests: ${req.entry.requestTypes.joinToString(", ").ifEmpty { "none" }} (~${req.entry.estimatedRequestCount})")
                appendLine("Risky check: ${if (req.entry.risky) "Yes (extra caution)" else "No"}")
                appendLine("Plan hash: ${req.planDigest.take(12)}")
                appendLine()
                appendLine(req.entry.reason)
                appendLine()
                append("Approval applies ONLY to this run. Dismiss or Reject = No.")
            }
            val dlg = AlertDialog.Builder(context, R.style.GlassOptionsDialog)
                .setTitle("Approve module ${req.index}/${req.total}?")
                .setMessage(msg)
                .setPositiveButton("Approve") { _, _ ->
                    result.set(ApprovalDecision.APPROVED)
                    latch.countDown()
                }
                .setNegativeButton("Reject") { _, _ ->
                    result.set(ApprovalDecision.REJECTED)
                    latch.countDown()
                }
                .setOnCancelListener {
                    result.set(ApprovalDecision.REJECTED)
                    latch.countDown()
                }
                .create()
            dlg.show()
            GlassDialogHelper.applyGlass(dlg, context)
        }
        if (!posted) return ApprovalDecision.REJECTED
        return try {
            latch.await()
            result.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ApprovalDecision.REJECTED
        }
    }

    private fun runAdvisoryReview() {
        val report = latestReport ?: storage.listReports().firstOrNull()
        if (report == null) {
            toast("Run an audit first to review redacted findings.")
            return
        }
        statusLabel.text = "Requesting advisory AI review (read-only, redacted)…"
        uiScope.launch {
            val notes = withContext(Dispatchers.IO) {
                ScopeAuditAiPipeline.requestAdvisoryNotes(aiGateway, report)
            }
            if (notes.isNotEmpty()) {
                val updated = report.copy(advisoryNotes = (report.advisoryNotes + notes).distinct())
                latestReport = updated
                storage.saveReport(updated)
                refreshReportsList()
                statusLabel.text = "Advisory note added (findings & scope unchanged)."
            } else {
                statusLabel.text = "No advisory note returned."
            }
        }
    }

    private fun refreshReportsList() {
        reportsListBox.removeAllViews()
        val reports = storage.listReports()
        if (reports.isEmpty()) {
            reportsListBox.addView(cardContainer().apply {
                addView(mutedBody("No saved audit reports yet."))
            })
            return
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        reports.forEachIndexed { idx, report ->
            val previousSameTarget = reports.drop(idx + 1).firstOrNull {
                it.targetDomain.equals(report.targetDomain, ignoreCase = true)
            }
            val diff = previousSameTarget?.let { AuditReportCodec.diffReports(it, report) }
            val score = if (report.severityScore > 0) report.severityScore else AuditReportCodec.computeSeverityScore(report.findings)
            val card = cardContainer().apply {
                addView(sectionTitle("${report.programName.ifEmpty { report.targetDomain }} (${report.findings.size} findings)"))
                addView(mutedBody("${report.targetDomain} • ${fmt.format(Date(report.createdAtMs))} • ${report.totalRequestsSent} req • Score $score"))
                addView(mutedBody(report.decision))
                if (diff != null) {
                    addView(mutedBody("Diff vs previous: +${diff.newFindings.size} new, ${diff.resolvedFindings.size} resolved, ${diff.unchangedFindings.size} unchanged"))
                }
                if (report.haltedReason.isNotBlank()) addView(mutedBody("Note: ${report.haltedReason}"))
                report.findings.take(20).forEach { f ->
                    val color = when (f.status) {
                        CheckStatus.SAFE -> doneGreen
                        CheckStatus.BASELINE -> textSecondary
                        CheckStatus.SUSPICIOUS -> warnAmber
                        CheckStatus.INCONCLUSIVE -> errCoral
                    }
                    addView(TextView(context).apply {
                        text = "[${f.status.name} | ${f.severity.name} | ${f.confidence.name}] ${f.checkName}: ${f.evidence}"
                        typeface = Typeface.SANS_SERIF
                        textSize = 11.5f
                        setTextColor(color)
                        setPadding(0, context.dp(4), 0, 0)
                    })
                    if (f.falsePositiveNote.isNotBlank()) {
                        addView(TextView(context).apply {
                            text = "Note: ${f.falsePositiveNote}"
                            typeface = Typeface.SANS_SERIF
                            textSize = 10.5f
                            setTextColor(textSecondary)
                            setPadding(context.dp(8), 0, 0, context.dp(2))
                        })
                    }
                }
                if (report.advisoryNotes.isNotEmpty()) {
                    addView(fieldLabel("Advisory AI Notes"))
                    report.advisoryNotes.forEach { addView(mutedBody("• $it")) }
                }
                addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(
                            chipButton("Share Text", accentBlue) { shareReport(AuditReportCodec.toPlainText(report), "text/plain", report.targetDomain) },
                            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                        )
                        addView(
                            chipButton("Share JSON", accentBlue) { shareReport(AuditReportCodec.toJson(report).toString(2), "application/json", report.targetDomain) },
                            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                        )
                    },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
                )
                addView(
                    LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(
                            chipButton("Share H1 Draft", doneGreen) {
                                shareReport(AuditReportCodec.toHackerOneDraft(report, diff), "text/markdown", report.targetDomain)
                            },
                            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                        )
                        addView(
                            chipButton("Delete", errCoral) {
                                storage.deleteReport(report.reportId)
                                refreshReportsList()
                            },
                            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                        )
                    },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
                )
            }
            reportsListBox.addView(card, cardLayoutParams())
        }
    }

    private fun shareReport(content: String, mimeType: String, target: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_SUBJECT, "OLENTU Scope-Audit Report: $target")
            putExtra(Intent.EXTRA_TEXT, content)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Export Scope-Audit Report"))
        }.onFailure {
            toast("No app available to share report.")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    private fun cardContainer() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBox(cardFill, 20f, glassBorder)
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
    }

    private fun cardLayoutParams() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        bottomMargin = context.dp(12)
    }

    private fun sectionTitle(textStr: String) = TextView(context).apply {
        text = textStr
        textSize = 14.5f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(textPrimary)
        setPadding(0, 0, 0, context.dp(4))
    }

    private fun fieldLabel(textStr: String) = TextView(context).apply {
        text = textStr
        typeface = Typeface.SANS_SERIF
        textSize = 11.5f
        setTextColor(textSecondary)
        setPadding(0, context.dp(8), 0, context.dp(2))
    }

    private fun mutedBody(textStr: String) = TextView(context).apply {
        text = textStr
        typeface = Typeface.SANS_SERIF
        textSize = 12f
        setTextColor(textSecondary)
        setPadding(0, context.dp(2), 0, context.dp(2))
    }

    private fun labeledColumn(label: String, field: View) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(fieldLabel(label))
        addView(field)
    }

    private fun inputField(
        hintText: String,
        multiLine: Boolean = false,
        number: Boolean = false,
        secret: Boolean = false
    ) = EditText(context).apply {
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
            multiLine -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        if (multiLine) minLines = 2
    }

    private fun chipButton(label: String, textColor: Int, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(textColor)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        background = roundedBox(0xFF202026.toInt(), 16f, borderColor)
        isClickable = true
        isFocusable = true
        contentDescription = label
        setOnClickListener { onClick() }
        attachPressScale(this)
    }

    private fun attachPressScale(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(80L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
            }
            false
        }
    }

    private fun roundedBox(fill: Int, radiusDp: Float, strokeCol: Int = 0) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = context.dp(radiusDp.toInt()).toFloat()
        setColor(fill)
        if (strokeCol != 0) setStroke(context.dp(1).coerceAtLeast(1), strokeCol)
    }

    private fun circleBox(fill: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
    }
}
