package com.prnv.agent.core

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.prnv.agent.R
import com.prnv.agent.art.glass.GlassConfig
import com.prnv.agent.art.glass.GlassDrawables
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Compact 38dp draggable edge-snapped overlay bubble with expandable status/Stop panel
 * and plain-word Yes/No confirmation card (60s auto-No).
 */
internal class AgentEdgeControls(
    private val ax: PrnvWindows,
    initialEdgeSide: Int,
    initialYFraction: Float,
    private val onStopRequested: () -> Unit,
    private val onPositionSaved: (edgeSide: Int, yFraction: Float) -> Unit,
    private val onMicRequested: () -> Unit = {}
) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private val density = ax.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).roundToInt()

    private val bubbleSizePx = dp(AgentConstants.EDGE_BUBBLE_DP)
    private val touchSlop = ViewConfiguration.get(ax).scaledTouchSlop
    private var edgeSide = if (initialEdgeSide < 0) -1 else 1
    private var yFraction = initialYFraction.coerceIn(0.12f, 0.85f)
    private var expanded = false
    private var hiddenForCapture = false
    private var activeConfirmCallback: ((Boolean) -> Unit)? = null
    private var statusText = "Working…"
    private var closed = false

    private val params = WindowManager.LayoutParams(
        WRAP_CONTENT,
        WRAP_CONTENT,
        TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        title = "PRNV Agent controls"
    }

    private val root = FrameLayout(ax)

    private val bubbleIcon = ImageView(ax).apply {
        setImageResource(R.drawable.cursor)
        val pad = dp(8)
        setPadding(pad, pad, pad, pad)
        contentDescription = ax.getString(R.string.app_name)
    }

    private val statusDot = View(ax).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(GlassConfig.ACCENT_BLUE)
            setStroke(dp(1), 0xFF0C0E16.toInt())
        }
    }

    private val collapsedBubble = FrameLayout(ax).apply {
        background = GlassDrawables.overlayOval(ax, GlassConfig.OVERLAY_FILL, 0x66FFFFFF)
        alpha = IDLE_ALPHA
        addView(bubbleIcon, FrameLayout.LayoutParams(bubbleSizePx, bubbleSizePx))
        addView(
            statusDot,
            FrameLayout.LayoutParams(dp(9), dp(9), Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(4), dp(4), 0)
            }
        )
    }

    private val panelStatus = TextView(ax).apply {
        textSize = 12f
        setTextColor(GlassConfig.TEXT_PRIMARY)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        text = statusText
    }

    private val voiceBars = VoiceBarsView(ax).apply {
        setBarColor(GlassConfig.VOICE_BAR_COLOR)
    }

    private val panelTranscript = TextView(ax).apply {
        textSize = 12f
        setTextColor(GlassConfig.ACCENT_BLUE)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.START
        visibility = View.GONE
    }

    private val panelQueue = TextView(ax).apply {
        textSize = 11f
        setTextColor(GlassConfig.STATUS_WARNING)
        maxLines = 2
        visibility = View.GONE
    }

    private val micButton = actionButton(
        ax.getString(R.string.mic_button),
        GlassConfig.PILL_MIC_TINT,
        GlassConfig.PILL_MIC_ALPHA
    ) {
        onMicRequested()
    }

    private val stopButton = actionButton(
        ax.getString(R.string.stop_agent),
        GlassConfig.PILL_STOP_TINT,
        GlassConfig.PILL_STOP_ALPHA
    ) {
        onStopRequested()
    }

    private val collapseButton = actionButton(
        "Hide",
        Color.WHITE,
        GlassConfig.PILL_CONFIRM_NO_ALPHA
    ) {
        expanded = false
        renderMode()
    }

    private val expandedPanel = LinearLayout(ax).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GlassDrawables.overlayPanel(
            ax,
            GlassConfig.RADIUS_OVERLAY_PANEL_DP,
            GlassConfig.OVERLAY_FILL,
            GlassConfig.OVERLAY_BORDER_COLOR
        )
        addView(
            LinearLayout(ax).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    TextView(ax).apply {
                        text = ax.getString(R.string.app_name)
                        textSize = 12f
                        typeface = Typeface.create(Typeface.DEFAULT, 700, false)
                        setTextColor(GlassConfig.ACCENT_BLUE)
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                )
                addView(voiceBars, LinearLayout.LayoutParams(dp(34), dp(16)))
            },
            LinearLayout.LayoutParams(dp(210), WRAP_CONTENT)
        )
        addView(
            panelStatus,
            LinearLayout.LayoutParams(dp(210), WRAP_CONTENT).apply { topMargin = dp(4) }
        )
        addView(
            panelTranscript,
            LinearLayout.LayoutParams(dp(210), WRAP_CONTENT).apply { topMargin = dp(4) }
        )
        addView(
            panelQueue,
            LinearLayout.LayoutParams(dp(210), WRAP_CONTENT).apply { topMargin = dp(4) }
        )
        addView(
            LinearLayout(ax).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(micButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
                addView(stopButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
                addView(collapseButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            },
            LinearLayout.LayoutParams(dp(210), WRAP_CONTENT).apply { topMargin = dp(8) }
        )
    }

    private val confirmTitle = TextView(ax).apply {
        textSize = 15f
        typeface = Typeface.create(Typeface.DEFAULT, 700, false)
        setTextColor(GlassConfig.TEXT_PRIMARY)
    }

    private val confirmBody = TextView(ax).apply {
        textSize = 13f
        setTextColor(GlassConfig.TEXT_PRIMARY)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private val confirmCountdown = TextView(ax).apply {
        textSize = 12f
        setTextColor(GlassConfig.TEXT_SECONDARY)
    }

    private val confirmCard = LinearLayout(ax).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GlassDrawables.overlayPanel(
            ax,
            GlassConfig.RADIUS_OVERLAY_CONFIRM_DP,
            GlassConfig.OVERLAY_CONFIRM_FILL,
            GlassConfig.OVERLAY_CONFIRM_BORDER_COLOR
        )
        addView(confirmTitle, LinearLayout.LayoutParams(dp(264), WRAP_CONTENT))
        addView(
            confirmBody,
            LinearLayout.LayoutParams(dp(264), WRAP_CONTENT).apply { topMargin = dp(6) }
        )
        addView(
            confirmCountdown,
            LinearLayout.LayoutParams(dp(264), WRAP_CONTENT).apply { topMargin = dp(6) }
        )
        addView(
            LinearLayout(ax).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(
                    actionButton("Yes", GlassConfig.PILL_CONFIRM_YES_TINT, GlassConfig.PILL_CONFIRM_YES_ALPHA) {
                        answerConfirm(true)
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
                )
                addView(
                    actionButton("No", Color.WHITE, GlassConfig.PILL_CONFIRM_NO_ALPHA) {
                        answerConfirm(false)
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
                )
                addView(
                    actionButton(
                        ax.getString(R.string.stop_agent),
                        GlassConfig.PILL_STOP_TINT,
                        GlassConfig.PILL_STOP_ALPHA
                    ) {
                        answerConfirm(false)
                        onStopRequested()
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                )
            },
            LinearLayout.LayoutParams(dp(264), WRAP_CONTENT).apply { topMargin = dp(10) }
        )
    }

    init {
        attachDragAndTap()
        root.addView(collapsedBubble, FrameLayout.LayoutParams(bubbleSizePx, bubbleSizePx))
        root.addView(expandedPanel, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        root.addView(confirmCard, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        applyPosition()
        renderMode()
        wm.addView(root, params)
    }

    private fun actionButton(label: String, tintColor: Int, tintAlpha: Float, onClick: () -> Unit): Button =
        object : Button(ax) {
            override fun setPressed(pressed: Boolean) {
                super.setPressed(pressed)
                val s = if (pressed) GlassConfig.PRESS_SCALE else 1f
                scaleX = s
                scaleY = s
            }
        }.apply {
            text = label
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            setTextColor(GlassConfig.TEXT_PRIMARY)
            minimumHeight = dp(38)
            minHeight = dp(38)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            stateListAnimator = null
            foreground = null
            background = GlassDrawables.overlayPillButton(ax, tintColor, tintAlpha)
            setOnClickListener { onClick() }
        }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragAndTap() {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragged = false

        collapsedBubble.setOnTouchListener { _, event ->
            val bounds = wm.maximumWindowMetrics.bounds
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    collapsedBubble.alpha = 1f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragged && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragged = true
                    }
                    if (dragged) {
                        params.x = (startX + dx).roundToInt()
                            .coerceIn(-bubbleSizePx / 2, bounds.width() - bubbleSizePx / 2)
                        params.y = (startY + dy).roundToInt()
                            .coerceIn(dp(24), (bounds.height() - bubbleSizePx - dp(24)).coerceAtLeast(dp(24)))
                        safeUpdateLayout()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragged) {
                        val centerX = params.x + bubbleSizePx / 2
                        edgeSide = if (centerX < bounds.width() / 2) -1 else 1
                        val usableH = (bounds.height() - bubbleSizePx).coerceAtLeast(1)
                        yFraction = (params.y.toFloat() / usableH).coerceIn(0.12f, 0.85f)
                        onPositionSaved(edgeSide, yFraction)
                        applyPosition()
                        collapsedBubble.alpha = IDLE_ALPHA
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        expanded = true
                        renderMode()
                    }
                    true
                }
                else -> false
            }
        }
    }

    fun setStatus(text: String, dotColor: Int = GlassConfig.ACCENT_BLUE) {
        if (closed) return
        statusText = text
        panelStatus.text = text
        (statusDot.background as? GradientDrawable)?.setColor(dotColor)
    }

    fun setLiveVoice(transcript: String, rmsLevel: Float, queueCount: Int) {
        if (closed) return
        voiceBars.setScalarLevel(rmsLevel)
        if (transcript.isNotBlank()) {
            panelTranscript.text = transcript
            panelTranscript.visibility = View.VISIBLE
        } else {
            panelTranscript.visibility = View.GONE
        }
        if (queueCount > 0) {
            panelQueue.text = "Queued: $queueCount/${AgentConstants.MAX_COMMAND_QUEUE}"
            panelQueue.visibility = View.VISIBLE
        } else {
            panelQueue.visibility = View.GONE
        }
    }

    fun answerConfirmationExternally(approved: Boolean) {
        answerConfirm(approved)
    }

    fun setHiddenForCapture(hidden: Boolean) {
        if (closed || hiddenForCapture == hidden) return
        hiddenForCapture = hidden
        root.animate().cancel()
        collapsedBubble.animate().cancel()
        if (hidden) {
            root.visibility = View.GONE
            params.alpha = 0f
            params.flags = params.flags or FLAG_NOT_TOUCHABLE
        } else {
            panelStatus.text = statusText
            root.visibility = View.VISIBLE
            params.alpha = 1f
            params.flags = params.flags and FLAG_NOT_TOUCHABLE.inv()
        }
        safeUpdateLayout()
    }

    suspend fun requestConfirmation(
        title: String,
        body: String,
        timeoutMs: Long = AgentConstants.CONFIRM_TIMEOUT_MS,
        onCountdownUpdate: (String) -> Unit
    ): Boolean {
        if (closed) return false
        setHiddenForCapture(false)
        setStatus(title, 0xffffb74d.toInt())
        confirmTitle.text = title
        confirmBody.text = body
        confirmCountdown.text = "Auto-No in ${timeoutMs / 1000}s"
        renderConfirm(true)

        return try {
            val result = suspendCancellableCoroutine<Boolean> { cont ->
                activeConfirmCallback = { answer ->
                    if (cont.isActive) cont.resume(answer)
                }
                cont.invokeOnCancellation {
                    activeConfirmCallback = null
                }
                val ticker = object : Runnable {
                    var remainingMs = timeoutMs
                    override fun run() {
                        if (!cont.isActive || closed) return
                        if (remainingMs <= 0L) {
                            answerConfirm(false)
                            return
                        }
                        val sec = (remainingMs / 1000L).coerceAtLeast(1L)
                        val line = "Auto-No in ${sec}s"
                        confirmCountdown.text = line
                        onCountdownUpdate(line)
                        remainingMs -= 1_000L
                        root.postDelayed(this, 1_000L)
                    }
                }
                root.post(ticker)
            }
            result
        } finally {
            activeConfirmCallback = null
            renderConfirm(false)
        }
    }

    private fun answerConfirm(answer: Boolean) {
        val cb = activeConfirmCallback ?: return
        activeConfirmCallback = null
        cb(answer)
    }

    private fun renderConfirm(showing: Boolean) {
        if (closed) return
        confirmCard.visibility = if (showing) View.VISIBLE else View.GONE
        collapsedBubble.visibility = if (!showing && !expanded) View.VISIBLE else View.GONE
        expandedPanel.visibility = if (!showing && expanded) View.VISIBLE else View.GONE
        applyPosition(showingConfirm = showing)
    }

    private fun renderMode() {
        if (closed) return
        val showingConfirm = activeConfirmCallback != null
        confirmCard.visibility = if (showingConfirm) View.VISIBLE else View.GONE
        collapsedBubble.visibility = if (!showingConfirm && !expanded) View.VISIBLE else View.GONE
        collapsedBubble.alpha = IDLE_ALPHA
        expandedPanel.visibility = if (!showingConfirm && expanded) View.VISIBLE else View.GONE
        panelStatus.text = statusText
        applyPosition(showingConfirm = showingConfirm)
    }

    private fun applyPosition(showingConfirm: Boolean = false) {
        val bounds = wm.maximumWindowMetrics.bounds
        val screenW = bounds.width()
        val screenH = bounds.height()
        when {
            showingConfirm -> {
                val cardW = dp(292)
                params.x = ((screenW - cardW) / 2).coerceAtLeast(dp(8))
                params.y = (screenH / 4).coerceAtLeast(dp(64))
            }
            expanded -> {
                val panelW = dp(234)
                params.x = if (edgeSide < 0) dp(8) else (screenW - panelW - dp(8)).coerceAtLeast(dp(8))
                val usableH = (screenH - dp(150)).coerceAtLeast(1)
                params.y = (usableH * yFraction).roundToInt().coerceIn(dp(48), usableH)
            }
            else -> {
                // Snap half-tucked into the nearest edge.
                params.x = if (edgeSide < 0) -bubbleSizePx / 2 else screenW - bubbleSizePx / 2
                val usableH = (screenH - bubbleSizePx).coerceAtLeast(1)
                params.y = (usableH * yFraction).roundToInt().coerceIn(dp(48), usableH - dp(24))
            }
        }
        safeUpdateLayout()
    }

    private fun safeUpdateLayout() {
        if (!closed && root.parent != null) {
            runCatching { wm.updateViewLayout(root, params) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        activeConfirmCallback?.invoke(false)
        activeConfirmCallback = null
        if (root.parent != null) {
            runCatching { wm.removeViewImmediate(root) }
        }
    }

    private companion object {
        const val IDLE_ALPHA = 0.65f
    }
}
