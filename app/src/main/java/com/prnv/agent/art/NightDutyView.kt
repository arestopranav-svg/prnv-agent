package com.prnv.agent.art

import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.prnv.agent.R
import com.prnv.agent.ScopeAuditStorage
import com.prnv.agent.art.glass.GlassDialogHelper
import com.prnv.agent.core.audit.MorningQueueStatus
import com.prnv.agent.core.audit.NightDutyCodec
import com.prnv.agent.core.audit.NightDutyConstants
import com.prnv.agent.core.audit.NightDutyPlan
import com.prnv.agent.core.audit.NightDutyProgramStatus
import com.prnv.agent.core.audit.NightDutyQueueEntry
import com.prnv.agent.core.audit.NightEnvelope
import com.prnv.agent.core.audit.ProgramProfile
import com.prnv.agent.night.NightDutyService
import com.prnv.agent.night.NightDutyStorage
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Dedicated dark-glass Night Duty screen matching ScopeAuditView's existing theme.
 * Lets the user build an ordered program queue with per-program scope subsets and request budgets,
 * pick one start/end window, review exact block reasons and summary, start/stop Night Duty,
 * open battery optimization settings (optional), and inspect/export the Morning Report.
 */
internal class NightDutyView(
    context: Context,
    private val auditStorage: ScopeAuditStorage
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

    private val nightStorage = NightDutyStorage(context)

    private data class DraftQueueItem(
        val id: String,
        val profile: ProgramProfile,
        var scopeText: String,
        var budgetText: String
    )

    private val draftQueue = mutableListOf<DraftQueueItem>()
    private var startHour: Int
    private var startMin: Int
    private var endHour: Int
    private var endMin: Int

    private val queueContainer = LinearLayout(context).apply { orientation = VERTICAL }
    private val summaryBox = LinearLayout(context).apply { orientation = VERTICAL }
    private val statusText = TextView(context).apply {
        typeface = Typeface.SANS_SERIF
        textSize = 12.5f
        setTextColor(textSecondary)
        text = "Idle"
    }
    private val windowLabel = TextView(context).apply {
        typeface = Typeface.SANS_SERIF
        textSize = 13f
        setTextColor(textPrimary)
    }
    private val minBatteryInput = inputField(NightDutyConstants.DEFAULT_MIN_BATTERY_PERCENT.toString(), number = true)
    private val maxBossCallsInput = inputField(NightDutyConstants.DEFAULT_MAX_BOSS_API_CALLS.toString(), number = true)
    private val reportBox = LinearLayout(context).apply { orientation = VERTICAL }

    init {
        orientation = VERTICAL
        val cal = Calendar.getInstance()
        startHour = cal.get(Calendar.HOUR_OF_DAY)
        startMin = cal.get(Calendar.MINUTE)
        cal.add(Calendar.MINUTE, NightDutyConstants.DEFAULT_DURATION_MINUTES)
        endHour = cal.get(Calendar.HOUR_OF_DAY)
        endMin = cal.get(Calendar.MINUTE)

        buildUi()
        seedQueueFromSavedProfiles()
        refresh()
    }

    fun refresh() {
        val state = NightDutyService.latestStateFlow.value ?: nightStorage.loadState()
        statusText.text = if (state == null) {
            "Status: Idle (no active Night Duty)"
        } else {
            buildString {
                append("Status: ${state.status.name.replace('_', ' ')}")
                if (state.currentProgramName.isNotBlank()) append(" • ${state.currentProgramName}")
                if (state.statusReason.isNotBlank()) append("\n${state.statusReason}")
                if (state.bossApiUsage.totalCalls > 0) {
                    append("\nBoss API calls: ${state.bossApiUsage.totalCalls}/${state.bossApiUsage.maxCalls}")
                }
            }
        }
        updateWindowLabel()
        renderQueue()
        renderSummary()
        renderMorningReport()
    }

    private fun buildUi() {
        // Status + controls card
        addView(card().apply {
            addView(sectionTitle(context.getString(R.string.night_duty_title)))
            addView(mutedBody("Runs read-only HTTP/TLS checks only (no phone taps, no browser automation, no Shopify POST)."))
            addView(statusText, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
            addView(
                row().apply {
                    addView(
                        chipButton(context.getString(R.string.night_duty_start), doneGreen) { startNightDuty() },
                        LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                    )
                    addView(
                        chipButton(context.getString(R.string.night_duty_stop), errCoral) { stopNightDuty() },
                        LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
            )
            addView(
                chipButton(context.getString(R.string.night_duty_battery_guide), accentBlue) { openBatteryGuide() },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
            )
        }, cardLp())

        // Window & safety limits card
        addView(card().apply {
            addView(sectionTitle("Schedule & Limits"))
            addView(windowLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(6) })
            addView(
                row().apply {
                    addView(
                        chipButton("Start Time", accentBlue) { pickTime(isStart = true) },
                        LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                    )
                    addView(
                        chipButton("End Time", accentBlue) { pickTime(isStart = false) },
                        LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                    )
                    addView(
                        chipButton("+15m Test", warnAmber) { setQuickTestWindow() },
                        LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                }
            )
            addView(
                row().apply {
                    addView(labeled("Min battery % (default 20)", minBatteryInput), LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) })
                    addView(labeled("Boss API cap (max 60)", maxBossCallsInput), LayoutParams(0, WRAP_CONTENT, 1f))
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
            addView(mutedBody("Target request budget is separate from Boss API calls. Pauses below battery threshold unless charging."))
        }, cardLp())

        // Ordered Queue builder card
        addView(card().apply {
            addView(sectionTitle("Ordered Program Queue"))
            addView(mutedBody("Programs run one by one. Ineligible programs are blocked with reasons."))
            addView(queueContainer, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
            addView(
                row().apply {
                    addView(
                        chipButton("Add Saved Program", accentBlue) { showAddProgramDialog() },
                        LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                    )
                    addView(
                        chipButton("Refresh Summary", textPrimary) {
                            renderSummary()
                            toast("Summary updated.")
                        },
                        LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
        }, cardLp())

        // Summary box
        addView(summaryBox, cardLp())

        // Morning Report box
        addView(reportBox, cardLp())
    }

    private fun seedQueueFromSavedProfiles() {
        if (draftQueue.isNotEmpty()) return
        val existingPlan = nightStorage.loadPlan()
        if (existingPlan != null && existingPlan.entries.isNotEmpty()) {
            existingPlan.entries.forEach { e ->
                draftQueue.add(
                    DraftQueueItem(
                        id = e.id,
                        profile = e.profile,
                        scopeText = e.scopeSubset.joinToString("\n"),
                        budgetText = e.requestBudget.toString()
                    )
                )
            }
            return
        }
        auditStorage.loadSavedProfiles().forEach { p ->
            draftQueue.add(
                DraftQueueItem(
                    id = "prog_${UUID.randomUUID().toString().take(8)}",
                    profile = p,
                    scopeText = p.effectiveScopeEntries().joinToString("\n") { it.pattern },
                    budgetText = p.effectiveMaxRequests().toString()
                )
            )
        }
    }

    private fun showAddProgramDialog() {
        val profiles = auditStorage.loadSavedProfiles()
        if (profiles.isEmpty()) {
            toast("Save a Program Profile first on the Profile tab.")
            return
        }
        val names = profiles.map { "${it.programName.ifBlank { it.targetUrl }} (v${it.profileVersion})" }.toTypedArray()
        val dlg = AlertDialog.Builder(context, R.style.GlassOptionsDialog)
            .setTitle("Add Program to Queue")
            .setItems(names) { _, which ->
                val p = profiles[which]
                draftQueue.add(
                    DraftQueueItem(
                        id = "prog_${UUID.randomUUID().toString().take(8)}",
                        profile = p,
                        scopeText = p.effectiveScopeEntries().joinToString("\n") { it.pattern },
                        budgetText = p.effectiveMaxRequests().toString()
                    )
                )
                renderQueue()
                renderSummary()
            }
            .setNegativeButton("Cancel", null)
            .create()
        dlg.show()
        GlassDialogHelper.applyGlass(dlg, context)
    }

    private fun renderQueue() {
        queueContainer.removeAllViews()
        if (draftQueue.isEmpty()) {
            queueContainer.addView(mutedBody("No programs in queue. Tap 'Add Saved Program' to begin."))
            return
        }
        draftQueue.forEachIndexed { idx, item ->
            val entry = toQueueEntry(item, startMs = 1_000L, endMs = 2_000L)
            val blocks = entry.blockReasons()
            val itemBox = LinearLayout(context).apply {
                orientation = VERTICAL
                background = roundedBox(fieldFill, 14f, if (blocks.isEmpty()) borderColor else errCoral)
                setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))

                addView(TextView(context).apply {
                    text = "${idx + 1}. ${item.profile.programName.ifBlank { item.profile.targetUrl }} (v${item.profile.profileVersion})"
                    typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                    textSize = 13f
                    setTextColor(textPrimary)
                })
                if (blocks.isNotEmpty()) {
                    addView(TextView(context).apply {
                        text = "Blocked: ${blocks.joinToString(" ")}"
                        typeface = Typeface.SANS_SERIF
                        textSize = 11.5f
                        setTextColor(errCoral)
                        setPadding(0, context.dp(2), 0, context.dp(4))
                    })
                } else {
                    addView(mutedBody("Eligible • ${item.profile.targetUrl}"))
                }

                val scopeEdit = inputField("Subset domains (one per line)", multiLine = true).apply {
                    setText(item.scopeText)
                }
                val budgetEdit = inputField("Max req", number = true).apply {
                    setText(item.budgetText)
                }
                scopeEdit.setOnFocusChangeListener { _, hasFocus ->
                    if (!hasFocus) {
                        item.scopeText = scopeEdit.text.toString()
                        renderSummary()
                    }
                }
                budgetEdit.setOnFocusChangeListener { _, hasFocus ->
                    if (!hasFocus) {
                        item.budgetText = budgetEdit.text.toString()
                        renderSummary()
                    }
                }
                addView(labeled("Scope subset", scopeEdit))
                addView(labeled("Request budget", budgetEdit))

                addView(
                    row().apply {
                        addView(
                            chipButton("Up", textSecondary) {
                                if (idx > 0) {
                                    item.scopeText = scopeEdit.text.toString()
                                    item.budgetText = budgetEdit.text.toString()
                                    val tmp = draftQueue[idx - 1]
                                    draftQueue[idx - 1] = item
                                    draftQueue[idx] = tmp
                                    renderQueue()
                                    renderSummary()
                                }
                            },
                            LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(4) }
                        )
                        addView(
                            chipButton("Down", textSecondary) {
                                if (idx < draftQueue.lastIndex) {
                                    item.scopeText = scopeEdit.text.toString()
                                    item.budgetText = budgetEdit.text.toString()
                                    val tmp = draftQueue[idx + 1]
                                    draftQueue[idx + 1] = item
                                    draftQueue[idx] = tmp
                                    renderQueue()
                                    renderSummary()
                                }
                            },
                            LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(4) }
                        )
                        addView(
                            chipButton("Apply", accentBlue) {
                                item.scopeText = scopeEdit.text.toString()
                                item.budgetText = budgetEdit.text.toString()
                                renderQueue()
                                renderSummary()
                            },
                            LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(4) }
                        )
                        addView(
                            chipButton("Remove", errCoral) {
                                draftQueue.removeAt(idx)
                                renderQueue()
                                renderSummary()
                            },
                            LayoutParams(0, WRAP_CONTENT, 1f)
                        )
                    },
                    LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
                )
            }
            queueContainer.addView(itemBox, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(8) })
        }
    }

    private fun renderSummary() {
        summaryBox.removeAllViews()
        val (startMs, endMs) = computeWindowMillis()
        val entries = draftQueue.map { toQueueEntry(it, startMs, endMs) }
        val eligible = entries.filter { it.blockReasons().isEmpty() }
        val blocked = entries.filter { it.blockReasons().isNotEmpty() }
        val fmt = SimpleDateFormat("MMM dd HH:mm", Locale.US)

        summaryBox.addView(card().apply {
            addView(sectionTitle("Summary"))
            addView(mutedBody("Window: ${fmt.format(Date(startMs))} → ${fmt.format(Date(endMs))} (${((endMs - startMs) / 60_000L)} min)"))
            addView(mutedBody("Eligible: ${eligible.size} • Blocked: ${blocked.size}"))
            addView(mutedBody("Total target budget: ${eligible.sumOf { it.requestBudget }} req • Boss API cap: ${readBossCap()} calls"))
            addView(mutedBody("Battery pause below ${readMinBattery()}% unless charging. Time zone: ${TimeZone.getDefault().id}."))
            if (blocked.isNotEmpty()) {
                addView(fieldLabel("Blocked programs (will not run)"))
                blocked.forEach { b ->
                    addView(TextView(context).apply {
                        text = "• ${b.profile.programName.ifBlank { b.profile.targetUrl }}: ${b.blockReasons().joinToString(" ")}"
                        typeface = Typeface.SANS_SERIF
                        textSize = 11.5f
                        setTextColor(errCoral)
                    })
                }
            }
        })
    }

    private fun renderMorningReport() {
        reportBox.removeAllViews()
        val report = nightStorage.loadMorningReport()
        val cardView = card().apply {
            addView(sectionTitle("Morning Report"))
            if (report == null) {
                addView(mutedBody("No Night Duty report yet."))
                return@apply
            }
            val done = report.programs.count { it.status == NightDutyProgramStatus.DONE }
            val partial = report.programs.count { it.status == NightDutyProgramStatus.PARTIAL }
            val notRun = report.programs.count {
                it.status == NightDutyProgramStatus.NOT_RUN ||
                    it.status == NightDutyProgramStatus.SKIPPED ||
                    it.status == NightDutyProgramStatus.BLOCKED
            }
            addView(mutedBody("Status: ${report.status.name} • $done done, $partial partial, $notRun not run/skipped"))
            if (report.haltedReason.isNotBlank()) addView(mutedBody("Note: ${report.haltedReason}"))
            addView(mutedBody("Boss API calls: ${report.bossApiUsage.totalCalls}/${report.bossApiUsage.maxCalls}"))
            if (report.bossApiUsage.callsBySlot.isNotEmpty()) {
                val slotsText = report.bossApiUsage.callsBySlot.entries.joinToString(", ") { "${it.key}: ${it.value}" }
                addView(mutedBody("By slot: $slotsText"))
            }
            report.programs.forEach { p ->
                addView(TextView(context).apply {
                    text = "• ${p.programName.ifBlank { p.targetDomain }} [${p.status.name}] ${p.requestsUsed}/${p.requestBudget} req (${p.findings.size} findings)"
                    typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                    textSize = 12f
                    setTextColor(
                        when (p.status) {
                            NightDutyProgramStatus.DONE -> doneGreen
                            NightDutyProgramStatus.PARTIAL -> warnAmber
                            NightDutyProgramStatus.BLOCKED, NightDutyProgramStatus.SKIPPED -> errCoral
                            else -> textSecondary
                        }
                    )
                    setPadding(0, context.dp(4), 0, 0)
                })
                if (p.note.isNotBlank()) addView(mutedBody("  ${p.note}"))
                p.skippedModules.forEach { (m, r) -> addView(mutedBody("  Skipped $m: $r")) }
                if (p.heldMajorModules.isNotEmpty()) {
                    addView(mutedBody("  Held MAJOR: ${p.heldMajorModules.joinToString(", ")}"))
                }
            }
            val queue = auditStorage.loadMorningQueue()
            if (queue.isNotEmpty()) {
                addView(fieldLabel("Critical / Morning Queue (${queue.size})"))
                queue.take(10).forEach { q ->
                    addView(mutedBody("[${q.status.name} | ${q.tier.name}] ${q.module} on ${q.target} — ${q.reason}"))
                    if (q.status == MorningQueueStatus.PENDING) {
                        addView(row().apply {
                            addView(
                                chipButton("Approve (Recheck)", doneGreen) {
                                    val profile = auditStorage.loadSavedProfiles()
                                        .firstOrNull { it.programName == q.programName }
                                        ?: auditStorage.loadProfile()
                                    val updated = auditStorage.approveMorningQueueItem(q.id, profile)
                                    toast(updated?.resolutionNote ?: "Item not found.")
                                    renderMorningReport()
                                },
                                LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                            )
                            addView(
                                chipButton("Dismiss", errCoral) {
                                    auditStorage.dismissMorningQueueItem(q.id)
                                    renderMorningReport()
                                },
                                LayoutParams(0, WRAP_CONTENT, 1f)
                            )
                        })
                    }
                }
            }
            addView(
                row().apply {
                    addView(
                        chipButton("Share Text", accentBlue) {
                            shareText(NightDutyCodec.toPlainText(report), "text/plain")
                        },
                        LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                    )
                    addView(
                        chipButton("Share JSON", accentBlue) {
                            shareText(NightDutyCodec.encodeMorningReport(report), "application/json")
                        },
                        LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
            )
        }
        reportBox.addView(cardView)
    }

    private fun startNightDuty() {
        val (startMs, endMs) = computeWindowMillis()
        if (endMs <= startMs) {
            toast("End time must be after start time.")
            return
        }
        val entries = draftQueue.map { toQueueEntry(it, startMs, endMs) }
        val eligible = entries.filter { it.blockReasons().isEmpty() }
        if (eligible.isEmpty()) {
            toast("No eligible programs in queue. Fix blocked reasons first.")
            renderSummary()
            return
        }
        val plan = NightDutyPlan(
            dutyId = "duty_${UUID.randomUUID().toString().take(8)}",
            entries = entries,
            startTimeMs = startMs,
            endTimeMs = endMs,
            minBatteryPercent = readMinBattery(),
            maxBossApiCalls = readBossCap(),
            confirmedByUser = true,
            timezoneId = TimeZone.getDefault().id,
            createdAtMs = System.currentTimeMillis()
        )
        nightStorage.prepareFreshDuty(plan)
        runCatching {
            NightDutyService.start(context, resume = false)
            toast("Night Duty started.")
        }.onFailure { e ->
            toast("Could not start Night Duty: ${e.javaClass.simpleName}")
        }
        refresh()
    }

    private fun stopNightDuty() {
        NightDutyService.stop(context)
        toast("Night Duty stopped.")
        refresh()
    }

    private fun openBatteryGuide() {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            toast("Open Settings -> Apps -> OLENTU -> Battery -> Unrestricted.")
        }
    }

    private fun pickTime(isStart: Boolean) {
        val hour = if (isStart) startHour else endHour
        val min = if (isStart) startMin else endMin
        TimePickerDialog(context, { _, h, m ->
            if (isStart) {
                startHour = h
                startMin = m
            } else {
                endHour = h
                endMin = m
            }
            updateWindowLabel()
            renderSummary()
        }, hour, min, true).show()
    }

    private fun setQuickTestWindow() {
        val cal = Calendar.getInstance()
        startHour = cal.get(Calendar.HOUR_OF_DAY)
        startMin = cal.get(Calendar.MINUTE)
        cal.add(Calendar.MINUTE, 15)
        endHour = cal.get(Calendar.HOUR_OF_DAY)
        endMin = cal.get(Calendar.MINUTE)
        updateWindowLabel()
        renderSummary()
        toast("Set 15-minute test window.")
    }

    private fun updateWindowLabel() {
        val s = String.format(Locale.US, "%02d:%02d", startHour, startMin)
        val e = String.format(Locale.US, "%02d:%02d", endHour, endMin)
        windowLabel.text = "Window: $s → $e (wraps overnight if end <= start)"
    }

    private fun computeWindowMillis(): Pair<Long, Long> {
        val start = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, startHour)
            set(Calendar.MINUTE, startMin)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val end = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, endHour)
            set(Calendar.MINUTE, endMin)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (end.timeInMillis <= start.timeInMillis) {
            end.add(Calendar.DAY_OF_YEAR, 1)
        }
        return start.timeInMillis to end.timeInMillis
    }

    private fun toQueueEntry(item: DraftQueueItem, startMs: Long, endMs: Long): NightDutyQueueEntry {
        val subset = item.scopeText.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val budget = (item.budgetText.toIntOrNull() ?: item.profile.effectiveMaxRequests())
            .coerceAtMost(item.profile.effectiveMaxRequests())
        val env = NightEnvelope(
            id = "env_${item.id}",
            programName = item.profile.programName,
            profileDigest = item.profile.profileDigest(),
            allowedScopeSubset = subset,
            maxRequests = budget.coerceAtLeast(0),
            startTimeMs = startMs,
            endTimeMs = endMs,
            confirmedByUser = true,
            cancelled = false
        )
        return NightDutyQueueEntry(
            id = item.id,
            profile = item.profile,
            scopeSubset = subset,
            requestBudget = budget,
            envelope = env
        )
    }

    private fun readMinBattery(): Int =
        (minBatteryInput.text.toString().toIntOrNull() ?: NightDutyConstants.DEFAULT_MIN_BATTERY_PERCENT)
            .coerceIn(NightDutyConstants.MIN_BATTERY_LIMIT_PERCENT, NightDutyConstants.MAX_BATTERY_LIMIT_PERCENT)

    private fun readBossCap(): Int =
        (maxBossCallsInput.text.toString().toIntOrNull() ?: NightDutyConstants.DEFAULT_MAX_BOSS_API_CALLS)
            .coerceIn(0, NightDutyConstants.HARD_MAX_BOSS_API_CALLS)

    private fun shareText(content: String, mime: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_SUBJECT, "OLENTU Night Duty Morning Report")
            putExtra(Intent.EXTRA_TEXT, content)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Share Morning Report"))
        }.onFailure {
            toast("No app available to share report.")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    private fun row() = LinearLayout(context).apply { orientation = HORIZONTAL }
    private fun card() = LinearLayout(context).apply {
        orientation = VERTICAL
        background = roundedBox(bgCardFill, 20f, glassBorder)
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
    }
    private fun cardLp() = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) }
    private fun sectionTitle(str: String) = TextView(context).apply {
        text = str
        textSize = 14.5f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(textPrimary)
        setPadding(0, 0, 0, context.dp(4))
    }
    private fun fieldLabel(str: String) = TextView(context).apply {
        text = str
        typeface = Typeface.SANS_SERIF
        textSize = 11.5f
        setTextColor(textSecondary)
        setPadding(0, context.dp(6), 0, context.dp(2))
    }
    private fun mutedBody(str: String) = TextView(context).apply {
        text = str
        typeface = Typeface.SANS_SERIF
        textSize = 12f
        setTextColor(textSecondary)
        setPadding(0, context.dp(2), 0, context.dp(2))
    }
    private fun labeled(label: String, field: View) = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(fieldLabel(label))
        addView(field)
    }
    private fun inputField(hintText: String, multiLine: Boolean = false, number: Boolean = false) = EditText(context).apply {
        hint = hintText
        typeface = Typeface.SANS_SERIF
        setHintTextColor(0xFF686872.toInt())
        setTextColor(textPrimary)
        textSize = 13f
        background = roundedBox(fieldFill, 12f, borderColor)
        setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
        minimumHeight = context.dp(48)
        inputType = when {
            number -> InputType.TYPE_CLASS_NUMBER
            multiLine -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        if (multiLine) minLines = 2
    }
    private fun chipButton(label: String, color: Int, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 12f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(color)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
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
