package com.prnv.agent.art

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.prnv.agent.R
import com.prnv.agent.core.ApiKeySlot
import com.prnv.agent.core.ApiVaultPolicy
import com.prnv.agent.core.SlotStatus
import com.prnv.agent.core.VaultProvider

/**
 * Dedicated iOS soft dark API Keys vault page:
 * - Gemini (6 slots), Groq (3 slots), OpenRouter (3 slots)
 * - Each slot shows label, status (Ready / Cooldown / Invalid / Disabled / Empty), enable toggle,
 *   last-4 masked indicator when saved (never the full key), masked key input, model field,
 *   and Save / Test / Clear actions (all >= 48dp touch targets).
 */
internal class ApiKeysView(
    context: Context,
    private val onBack: () -> Unit,
    private val onSaveSlot: (provider: VaultProvider, index: Int, newApiKey: String?, model: String, enabled: Boolean) -> List<ApiKeySlot>,
    private val onClearSlot: (provider: VaultProvider, index: Int) -> List<ApiKeySlot>,
    private val onToggleSlot: (provider: VaultProvider, index: Int, enabled: Boolean) -> List<ApiKeySlot>,
    private val onTestSlot: (slot: ApiKeySlot, callback: (ok: Boolean, message: String) -> Unit) -> Unit
) : FrameLayout(context) {
    private val bgColor = 0xFF0A0A0D.toInt()
    private val cardFill = 0xCC17171C.toInt()
    private val fieldFill = 0xFF121215.toInt()
    private val glassTopFill = 0xD1141418.toInt()
    private val glassBorder = 0x26FFFFFF.toInt()
    private val borderColor = 0xFF2A2A30.toInt()
    private val textPrimary = 0xFFF5F5F7.toInt()
    private val textSecondary = 0xFF9C9CA6.toInt()
    private val textMuted = 0xFF767680.toInt()
    private val accentBlue = 0xFF0A84FF.toInt()
    private val doneGreen = 0xFF30D158.toInt()
    private val warnAmber = 0xFFFF9F0A.toInt()
    private val errCoral = 0xFFFF453A.toInt()

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshStatusLabels()
            handler.postDelayed(this, 1_000L)
        }
    }

    private val slotHolders = mutableMapOf<String, SlotHolder>()
    private var currentSlots: List<ApiKeySlot> = ApiVaultPolicy.createEmptySlots()
    private val summaryText = TextView(context).apply {
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private class SlotHolder(
        val statusBadge: TextView,
        val savedMaskLabel: TextView,
        val keyInput: EditText,
        val modelInput: EditText,
        val enableSwitch: Switch,
        val testButton: TextView,
        val testResultLabel: TextView,
        val clearButton: TextView,
        var testing: Boolean = false
    )

    private val scrollView = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
        clipToPadding = false
    }

    private val contentCol = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(16), context.dp(84), context.dp(16), context.dp(28))
    }

    private val topBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(8), context.dp(8), context.dp(14), context.dp(8))
        background = roundedBox(glassTopFill, 28f, glassBorder)
        elevation = context.dp(8).toFloat()

        val backBtn = TextView(context).apply {
            text = "‹"
            textSize = 26f
            typeface = Typeface.create(Typeface.SANS_SERIF, 400, false)
            setTextColor(accentBlue)
            gravity = Gravity.CENTER
            minimumWidth = context.dp(48)
            minimumHeight = context.dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.back)
            background = circleBox(0x16FFFFFF, 0)
            setOnClickListener { onBack() }
            attachPressScale(this)
        }
        addView(backBtn, LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply { marginEnd = context.dp(8) })
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    TextView(context).apply {
                        text = context.getString(R.string.api_keys_title)
                        textSize = 16.5f
                        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                        setTextColor(textPrimary)
                    },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
                )
                addView(summaryText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
    }

    init {
        setBackgroundColor(bgColor)
        contentCol.addView(
            TextView(context).apply {
                text = context.getString(R.string.api_keys_subtitle)
                textSize = 13f
                typeface = Typeface.SANS_SERIF
                setTextColor(textSecondary)
                setLineSpacing(context.dp(3).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(14) }
        )

        for (provider in VaultProvider.entries) {
            contentCol.addView(
                TextView(context).apply {
                    text = "${provider.displayName} (${provider.maxSlots} slots)"
                    textSize = 12.5f
                    typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                    setTextColor(textSecondary)
                    setPadding(context.dp(4), context.dp(10), context.dp(4), context.dp(6))
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
            for (i in 1..provider.maxSlots) {
                contentCol.addView(
                    buildSlotCard(provider, i),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) }
                )
            }
        }

        scrollView.addView(contentCol, MATCH_PARENT, WRAP_CONTENT)
        addView(scrollView, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(
            topBar,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply {
                leftMargin = context.dp(10)
                rightMargin = context.dp(10)
                topMargin = context.dp(6)
            }
        )
        topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val topPad = if (topBar.height > 0) topBar.height + context.dp(14) else context.dp(84)
            if (contentCol.paddingTop != topPad) {
                contentCol.setPadding(context.dp(16), topPad, context.dp(16), context.dp(28))
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startTicker()
    }

    override fun onDetachedFromWindow() {
        stopTicker()
        super.onDetachedFromWindow()
    }

    fun startTicker() {
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    fun stopTicker() {
        handler.removeCallbacks(ticker)
    }

    fun bindSlots(slots: List<ApiKeySlot>) {
        currentSlots = ApiVaultPolicy.normalizeSlots(slots)
        val now = System.currentTimeMillis()
        summaryText.text = ApiVaultPolicy.readySummary(currentSlots, now)
        for (slot in currentSlots) {
            val h = slotHolders[slot.slotKey] ?: continue
            h.enableSwitch.setOnCheckedChangeListener(null)
            h.enableSwitch.isChecked = slot.enabled
            h.enableSwitch.setOnCheckedChangeListener { _, checked ->
                val updated = onToggleSlot(slot.provider, slot.index, checked)
                bindSlots(updated)
            }
            if (h.modelInput.text.toString().isBlank() || !h.modelInput.hasFocus()) {
                if (h.modelInput.text.toString() != slot.effectiveModel) {
                    h.modelInput.setText(slot.effectiveModel)
                }
            }
            applySlotStatusVisuals(slot, h, now)
        }
    }

    private fun refreshStatusLabels() {
        val now = System.currentTimeMillis()
        summaryText.text = ApiVaultPolicy.readySummary(currentSlots, now)
        for (slot in currentSlots) {
            val h = slotHolders[slot.slotKey] ?: continue
            applySlotStatusVisuals(slot, h, now)
        }
    }

    private fun applySlotStatusVisuals(slot: ApiKeySlot, h: SlotHolder, nowMs: Long) {
        val info = ApiVaultPolicy.slotStatus(slot, nowMs)
        h.statusBadge.text = info.text
        when (info.status) {
            SlotStatus.READY -> {
                h.statusBadge.setTextColor(doneGreen)
                h.statusBadge.background = roundedBox(0x1E30D158, 12f, 0x5530D158)
            }
            SlotStatus.COOLDOWN -> {
                h.statusBadge.setTextColor(warnAmber)
                h.statusBadge.background = roundedBox(0x22FF9F0A, 12f, 0x55FF9F0A)
            }
            SlotStatus.INVALID -> {
                h.statusBadge.setTextColor(errCoral)
                h.statusBadge.background = roundedBox(0x22FF453A, 12f, 0x55FF453A)
            }
            SlotStatus.DISABLED, SlotStatus.EMPTY -> {
                h.statusBadge.setTextColor(textSecondary)
                h.statusBadge.background = roundedBox(0x1A9C9CA6, 12f, 0x339C9CA6)
            }
        }
        val mask = slot.maskedKey()
        if (mask.isNotEmpty()) {
            h.savedMaskLabel.text = buildString {
                append(context.getString(R.string.api_slot_saved_prefix, mask))
                if (slot.visionUnsupported) append(" · No vision")
            }
            h.savedMaskLabel.visibility = VISIBLE
            h.keyInput.hint = context.getString(R.string.api_slot_replace_hint)
            h.clearButton.isEnabled = true
            h.clearButton.alpha = 1f
        } else {
            h.savedMaskLabel.text = ""
            h.savedMaskLabel.visibility = GONE
            h.keyInput.hint = context.getString(R.string.api_slot_key_hint)
            h.clearButton.isEnabled = false
            h.clearButton.alpha = 0.45f
        }
        h.testButton.isEnabled = !h.testing && slot.hasKey
        h.testButton.alpha = if (h.testButton.isEnabled) 1f else 0.45f
    }

    private fun buildSlotCard(provider: VaultProvider, index: Int): LinearLayout {
        val statusBadge = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
            setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val savedMaskLabel = TextView(context).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(textSecondary)
            visibility = GONE
        }

        val keyInput = EditText(context).apply {
            hint = context.getString(R.string.api_slot_key_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 13.5f
            typeface = Typeface.SANS_SERIF
            setTextColor(textPrimary)
            setHintTextColor(textMuted)
            setSingleLine(true)
            minimumHeight = context.dp(48)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = roundedBox(fieldFill, 14f, borderColor)
        }

        val modelInput = EditText(context).apply {
            hint = provider.defaultModel
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            textSize = 13f
            typeface = Typeface.SANS_SERIF
            setTextColor(textPrimary)
            setHintTextColor(textMuted)
            setSingleLine(true)
            minimumHeight = context.dp(48)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = roundedBox(fieldFill, 14f, borderColor)
            setText(provider.defaultModel)
        }

        val enableSwitch = Switch(context).apply {
            contentDescription = "Enable ${provider.displayName} $index"
            minimumWidth = context.dp(48)
            minimumHeight = context.dp(48)
            isChecked = true
        }

        val testResultLabel = TextView(context).apply {
            textSize = 12f
            typeface = Typeface.SANS_SERIF
            setTextColor(textSecondary)
            visibility = GONE
        }

        val slotKey = "${provider.id}:$index"

        val saveBtn = chipButton(context.getString(R.string.api_slot_save), accentBlue) {
            val h = slotHolders[slotKey] ?: return@chipButton
            val enteredKey = h.keyInput.text.toString().trim()
            val newKeyOrNull = enteredKey.takeIf { it.isNotEmpty() }
            val modelVal = h.modelInput.text.toString().trim().ifEmpty { provider.defaultModel }
            val updated = onSaveSlot(provider, index, newKeyOrNull, modelVal, h.enableSwitch.isChecked)
            h.keyInput.setText("")
            h.keyInput.clearFocus()
            h.modelInput.clearFocus()
            h.testResultLabel.text = if (newKeyOrNull != null) {
                context.getString(R.string.api_slot_saved_feedback)
            } else {
                context.getString(R.string.api_slot_model_saved_feedback)
            }
            h.testResultLabel.setTextColor(doneGreen)
            h.testResultLabel.visibility = VISIBLE
            bindSlots(updated)
        }

        val testBtn = chipButton(context.getString(R.string.api_slot_test), textPrimary) {
            val h = slotHolders[slotKey] ?: return@chipButton
            if (h.testing) return@chipButton
            val slot = currentSlots.firstOrNull { it.slotKey == slotKey } ?: return@chipButton
            val enteredKey = h.keyInput.text.toString().trim()
            val slotToTest = slot.copy(
                apiKey = enteredKey.ifEmpty { slot.apiKey },
                model = h.modelInput.text.toString().trim().ifEmpty { provider.defaultModel }
            )
            if (!slotToTest.hasKey) {
                h.testResultLabel.text = "Empty key"
                h.testResultLabel.setTextColor(warnAmber)
                h.testResultLabel.visibility = VISIBLE
                return@chipButton
            }
            h.testing = true
            h.testButton.text = "Testing…"
            h.testButton.isEnabled = false
            h.testButton.alpha = 0.6f
            h.testResultLabel.visibility = GONE
            onTestSlot(slotToTest) { ok, msg ->
                h.testing = false
                h.testButton.text = context.getString(R.string.api_slot_test)
                h.testResultLabel.text = msg
                h.testResultLabel.setTextColor(if (ok) doneGreen else errCoral)
                h.testResultLabel.visibility = VISIBLE
                refreshStatusLabels()
            }
        }

        val clearBtn = chipButton(context.getString(R.string.api_slot_clear), errCoral) {
            val h = slotHolders[slotKey] ?: return@chipButton
            h.keyInput.setText("")
            val updated = onClearSlot(provider, index)
            h.testResultLabel.text = context.getString(R.string.api_slot_cleared_feedback)
            h.testResultLabel.setTextColor(textSecondary)
            h.testResultLabel.visibility = VISIBLE
            bindSlots(updated)
        }

        slotHolders[slotKey] = SlotHolder(
            statusBadge = statusBadge,
            savedMaskLabel = savedMaskLabel,
            keyInput = keyInput,
            modelInput = modelInput,
            enableSwitch = enableSwitch,
            testButton = testBtn,
            testResultLabel = testResultLabel,
            clearButton = clearBtn
        )

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(cardFill, 20f, glassBorder)
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))

            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        TextView(context).apply {
                            text = "${provider.displayName} $index"
                            textSize = 14.5f
                            typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                            setTextColor(textPrimary)
                        },
                        LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = context.dp(8) }
                    )
                    addView(statusBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
                    addView(enableSwitch, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
            addView(savedMaskLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
            addView(keyInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
            addView(modelInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(saveBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                    addView(testBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                    addView(clearBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
            addView(testResultLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
        }
    }

    private fun chipButton(label: String, textColor: Int, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(textColor)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        background = roundedBox(0xFF202026.toInt(), 16f, borderColor)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        attachPressScale(this)
    }

    private fun attachPressScale(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(150L).start()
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

    private fun circleBox(fill: Int, strokeCol: Int = 0) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        if (strokeCol != 0) setStroke(context.dp(1).coerceAtLeast(1), strokeCol)
    }
}
