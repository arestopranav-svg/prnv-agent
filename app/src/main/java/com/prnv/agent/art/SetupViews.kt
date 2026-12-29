package com.prnv.agent.art

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.media.AudioManager
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.CharacterStyle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.VideoView
import androidx.core.net.toUri
import com.prnv.agent.AccessGuide
import com.prnv.agent.AgentConfig
import com.prnv.agent.R
import com.prnv.agent.art.glass.GlassConfig
import com.prnv.agent.art.glass.GlassDrawables
import com.prnv.agent.art.glass.GlassPillButton
import com.prnv.agent.core.ChecklistStep
import com.prnv.agent.core.SessionChecklistUiState
import com.prnv.agent.core.StepStatus
import com.prnv.agent.core.VoiceBarsView
import com.prnv.agent.core.VoiceStateMachine
import kotlin.math.roundToInt

internal fun Context.dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
private val ink = 0xffe6e6e6.toInt()
private val muted = 0xffa1a1a6.toInt()
private val surface = 0xff16161a.toInt()
private val strokeColor = 0xff2e2e36.toInt()
private val accentBlue = 0xff459dff.toInt()
private val stopRed = 0xffb3261e.toInt()

// MainActivity already accounts for the system bars and display cutout.
private fun View.setPagePadding(top: Int = 0) {
    val side = context.dp(24)
    setPadding(side, top, side, context.dp(24))
}

private fun Context.label(words: CharSequence, size: Int = 15, color: Int = muted, weight: Int = 500) =
    TextView(this).apply {
        text = words
        textSize = size.toFloat()
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
    }

private fun Context.title(words: CharSequence) = label(words, 24, ink).apply {
    letterSpacing = -.008f
    isAccessibilityHeading = true
    minimumHeight = lineHeight
}

private fun Context.pill(words: String, primary: Boolean = true, bgColor: Int? = null, tap: () -> Unit) =
    object : Button(this) {
        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            val scale = if (pressed) .97f else 1f
            animate().scaleX(scale).scaleY(scale).alpha(if (pressed) .85f else 1f)
                .setInterpolator(if (pressed) null else OvershootInterpolator())
                .setDuration(if (pressed) 80 else 200).start()
        }
    }.apply {
        text = words
        isAllCaps = false
        textSize = 16f
        letterSpacing = 0f
        includeFontPadding = false
        gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        minimumHeight = dp(52)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        filterTouchesWhenObscured = true
        stateListAnimator = null
        setTextColor(if (primary && bgColor == null) Color.BLACK else Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(100).toFloat()
            setColor(bgColor ?: if (primary) Color.WHITE else 0xff262626.toInt())
        }
        setOnClickListener { tap() }
    }

private fun Context.supportsArt() =
    getSystemService(ActivityManager::class.java)!!.deviceConfigurationInfo.reqGlEsVersion >= 0x30000

private fun Context.still() = ImageView(this).apply {
    setImageResource(R.drawable.cursor)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

private fun Context.fieldBox(hintText: String, inputTypeFlags: Int, lines: Int = 1): EditText =
    EditText(this).apply {
        hint = hintText
        setHintTextColor(0xff72727a.toInt())
        setTextColor(Color.WHITE)
        textSize = 15f
        inputType = inputTypeFlags
        maxLines = lines
        minLines = if (lines > 1) 2 else 1
        gravity = if (lines > 1) Gravity.TOP or Gravity.START else Gravity.CENTER_VERTICAL or Gravity.START
        setPadding(dp(14), dp(12), dp(14), dp(12))
        minimumHeight = dp(48)
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(surface)
            setStroke(dp(1), strokeColor)
        }
    }

/** Keep the pouch, floor and landing point fixed while Anisha's introduction fades in. */
internal class WelcomeView(context: Context, opened: Boolean, private val next: () -> Unit) :
    LinearLayout(context), SkyView.Listener {
    private fun introLine(text: CharSequence) = context.title(text).apply {
        visibility = INVISIBLE
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private val glow = object : CharacterStyle() {
        var light = 1f

        override fun updateDrawState(paint: TextPaint) {
            val blue = SetupTokens.COLOR_TEAR_DOT
            fun tint(channel: Int) = (channel + (255 - channel) * .38f * light).toInt()
            paint.color = Color.rgb(tint(Color.red(blue)), tint(Color.green(blue)), tint(Color.blue(blue)))
            val shadow = Color.argb((145 * light).toInt(), Color.red(blue), Color.green(blue), Color.blue(blue))
            paint.setShadowLayer(.16f * paint.textSize, 0f, 0f, shadow)
        }
    }
    private val greeting = introLine(context.getString(R.string.greeting))
    private val description = introLine(
        SpannableStringBuilder()
            .append(context.getString(R.string.welcome_desc_prefix))
            .append(context.getString(R.string.welcome_desc_highlight), glow, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    )
    private val pulse = ValueAnimator.ofFloat(1f, 0f).apply {
        duration = 1600L
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            glow.light = it.animatedValue as Float
            description.invalidate()
        }
    }
    private val copy = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(20), 0, context.dp(20), 0)
        addView(greeting, MATCH_PARENT, WRAP_CONTENT)
        addView(description, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(24) })
    }
    private val words = ScrollView(context).apply {
        visibility = INVISIBLE
        addView(copy)
    }
    private val hint = context.label(context.getString(R.string.welcome_hint)).apply {
        minimumHeight = context.dp(48)
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
    }
    private val action = context.pill(context.getString(R.string.next), tap = next).apply { visibility = INVISIBLE }
    private val still = context.still()
    private var art: SkyView? = null
    private var ready = false
    var unwrapped = opened
        private set

    private val stage = object : FrameLayout(context) {
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            val gap = minOf(height / 10, context.dp(37))
            val y = maxOf(
                height / 4 + gap,
                minOf((this@WelcomeView.height - greeting.lineHeight) / 2, height - copy.height - gap)
            )
            words.layout(0, y, width, minOf(height - context.dp(10), y + copy.height))
            val size = minOf(context.dp(179), width / 2, y - gap)
            val bottom = y - gap
            art?.position(bottom - size * .5f, size.toFloat())
            val x = (width - size) / 2
            still.layout(x, bottom - size, x + size, bottom)
        }
    }

    init {
        orientation = VERTICAL
        addView(stage, LayoutParams(MATCH_PARENT, context.dp(180), 1f))
        val foot = FrameLayout(context)
        foot.setPagePadding()
        foot.addView(hint, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        foot.addView(action, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        addView(foot, MATCH_PARENT, WRAP_CONTENT)
        stage.addView(words, MATCH_PARENT, MATCH_PARENT)
        if (context.supportsArt()) {
            val surface = SkyView(context, SkyView.Scene.WELCOME, this)
            art = surface
            stage.addView(surface, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            hint.setOnClickListener { surface.performClick() }
            if (opened) surface.rest()
        } else failed()
        for (target in listOf(stage, copy)) {
            target.setOnClickListener { if (ready) next() else art?.advanceIntro() }
            target.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    override fun failed() {
        art?.let(stage::removeView)
        art = null
        stage.addView(still, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        unwrapped = true
        reveal(UnwrapMotion.READ)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) startGlow() else pulse.cancel()
    }

    private fun startGlow() {
        if (description.isShown && !pulse.isStarted && ValueAnimator.areAnimatorsEnabled()) pulse.start()
    }

    override fun progress(motion: UnwrapMotion) {
        if (!unwrapped) {
            unwrapped = true
            hint.animate().alpha(0f).setDuration(210).start()
        }
        if (motion.introTime() >= 0) reveal(motion.introTime())
    }

    private fun reveal(ms: Float) {
        fun fade(v: View, cue: Float) {
            v.alpha = UnwrapMotion.ease(cue, cue + SetupTokens.REVEAL_MS, ms)
            if (v.alpha > 0) v.visibility = VISIBLE
        }
        hint.visibility = INVISIBLE
        words.visibility = VISIBLE
        fade(greeting, UnwrapMotion.HI)
        fade(description, UnwrapMotion.DESCRIPTION)
        startGlow()
        fade(action, UnwrapMotion.BUTTON)
        ready = ms >= UnwrapMotion.BUTTON
    }

    override fun onDetachedFromWindow() {
        pulse.cancel()
        super.onDetachedFromWindow()
    }
}

private fun Context.illustration(scene: SkyView.Scene) = FrameLayout(this).apply {
    fun fallback() {
        removeAllViews()
        if (scene == SkyView.Scene.HOME) setBackgroundResource(R.drawable.widget_button)
        val size = dp(if (scene == SkyView.Scene.HOME) 64 else 150)
        val gravity = Gravity.CENTER
        addView(still(), FrameLayout.LayoutParams(size, size, gravity))
    }
    if (supportsArt()) {
        addView(
            SkyView(
                context,
                scene,
                object : SkyView.Listener {
                    override fun progress(motion: UnwrapMotion) {}
                    override fun failed() = fallback()
                }
            ),
            MATCH_PARENT,
            MATCH_PARENT
        )
    } else fallback()
}

private fun Context.glassFieldBox(hintText: String, inputTypeFlags: Int, lines: Int = 1): EditText =
    EditText(this).apply {
        hint = hintText
        setHintTextColor(GlassConfig.TEXT_HINT)
        setTextColor(GlassConfig.TEXT_PRIMARY)
        highlightColor = 0x55F4A8D0
        textSize = 15f
        inputType = inputTypeFlags
        maxLines = lines
        minLines = if (lines > 1) 2 else 1
        gravity = if (lines > 1) Gravity.TOP or Gravity.START else Gravity.CENTER_VERTICAL or Gravity.START
        setPadding(dp(14), dp(12), dp(14), dp(12))
        minimumHeight = dp(48)
        background = GlassDrawables.fieldBackground(this@glassFieldBox)
        textCursorDrawable = GradientDrawable().apply {
            setSize(dp(2).coerceAtLeast(2), dp(18))
            setColor(GlassConfig.ACCENT_PINK)
        }
    }

private fun Switch.applyGlassSwitch(context: Context) {
    setTextColor(GlassConfig.TEXT_PRIMARY)
    trackDrawable = GlassDrawables.switchTrack(context)
    thumbDrawable = GlassDrawables.switchThumb(context)
    trackTintList = null
    thumbTintList = null
    splitTrack = false
    switchPadding = context.dp(10)
    minimumHeight = context.dp(48)
}

/** Accessibility enable and restricted-settings help screen. */
internal class SetupView(
    context: Context,
    back: () -> Unit,
    private val primary: () -> Unit,
    skip: () -> Unit
) : LinearLayout(context) {
    private val heading = context.title("").apply { setTextColor(GlassConfig.TEXT_PRIMARY) }
    private val detail = context.label("", color = GlassConfig.TEXT_SECONDARY).apply { accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE }
    private val action = GlassPillButton(
        context = context,
        label = "",
        tintColor = GlassConfig.PILL_START_TINT,
        tintAlpha = GlassConfig.PILL_START_ALPHA,
        onTap = primary
    )
    private val later = GlassPillButton(
        context = context,
        label = context.getString(R.string.skip_for_now),
        tintColor = Color.WHITE,
        tintAlpha = GlassConfig.PILL_SECONDARY_ALPHA,
        onTap = skip
    )
    private val center: FrameLayout

    init {
        orientation = VERTICAL
        setPagePadding(top = context.dp(4))
        addView(
            ImageButton(context).apply {
                setImageResource(R.drawable.back)
                contentDescription = context.getString(R.string.back)
                background = null
                setOnClickListener { back() }
            },
            LayoutParams(context.dp(48), context.dp(48)).apply { marginStart = -context.dp(12) }
        )
        addView(heading, MATCH_PARENT, WRAP_CONTENT)
        center = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                if (getChildAt(0) is VideoView || getChildAt(0) is GalaxyGuideView) return
                val side = minOf(context.dp(344), measuredWidth, measuredHeight)
                val exact = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
                getChildAt(0).measure(exact, exact)
            }
        }
        center.addView(
            context.illustration(SkyView.Scene.ACCESS),
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER)
        )
        addView(center, LayoutParams(MATCH_PARENT, context.dp(180), 1f))
        addView(detail, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(20) })
        addView(action, MATCH_PARENT, WRAP_CONTENT)
        addView(later, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
    }

    fun showAccessHelp(
        retrying: Boolean,
        appInfo: () -> Unit,
        guide: () -> Unit,
        profile: AccessGuide = AccessGuide.ANDROID
    ) {
        detail.setTextColor(GlassConfig.TEXT_PRIMARY)
        detail.textSize = 17f
        val galaxy = profile != AccessGuide.ANDROID
        val artwork = center.getChildAt(0)
        val controls = context.getString(R.string.controls_name)
        if (retrying || galaxy) {
            later.setGlassTint(Color.WHITE, 0.05f, GlassConfig.TEXT_SECONDARY)
            later.textSize = 15f
        }
        if (retrying) {
            if (artwork is VideoView || artwork is GalaxyGuideView) {
                center.removeAllViews()
                center.addView(
                    context.illustration(SkyView.Scene.ACCESS),
                    FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER)
                )
            }
            val retry = if (galaxy) context.getString(R.string.galaxy_retry, controls)
            else TextUtils.expandTemplate(context.getText(R.string.retry_help), controls)
            show(
                context.getString(R.string.retry_title),
                retry,
                context.getString(R.string.open_accessibility),
                canSkip = true
            )
            action.setOnClickListener { primary() }
            later.setText(R.string.still_blocked)
            later.setOnClickListener { guide() }
        } else if (galaxy) {
            if (artwork !is GalaxyGuideView) {
                center.removeAllViews()
                center.addView(GalaxyGuideView(context, profile), MATCH_PARENT, MATCH_PARENT)
            }
            show(
                context.getString(R.string.access_help_title),
                context.getString(R.string.galaxy_help, controls),
                context.getString(R.string.open_app_info),
                canSkip = true
            )
            action.setOnClickListener { appInfo() }
            later.setText(R.string.open_accessibility)
            later.setOnClickListener { primary() }
        } else {
            if (artwork !is VideoView) addGuideVideo()
            show(
                context.getString(R.string.access_help_title),
                context.getText(R.string.access_help),
                context.getString(R.string.open_app_info)
            )
            action.setOnClickListener { appInfo() }
        }
    }

    private fun addGuideVideo() {
        center.removeAllViews()
        center.addView(
            object : VideoView(context) {
                override fun onVisibilityAggregated(isVisible: Boolean) {
                    super.onVisibilityAggregated(isVisible)
                    if (isVisible) start() else pause()
                }
            }.apply {
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, context.dp(20).toFloat())
                    }
                }
                clipToOutline = true
                setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)
                setOnPreparedListener { it.isLooping = true }
                setOnErrorListener { _, _, _ ->
                    visibility = GONE
                    true
                }
                setVideoURI("android.resource://${context.packageName}/${R.raw.allow_restricted_settings}".toUri())
            },
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER)
        )
    }

    fun show(title: String, body: CharSequence, button: String, canSkip: Boolean = false) {
        heading.text = title
        detail.text = body
        action.text = button
        action.isEnabled = true
        action.alpha = 1f
        later.visibility = if (canSkip) VISIBLE else GONE
    }
}

/**
 * Update 4 Session screen: clean near-black chat layout with slim top bar, scrollable hero
 * session area (command bubble, progress text, vertical checklist timeline, inline resume/discard
 * banner, report), quiet status line above a pinned bottom pill composer, and collapsed Settings.
 */
internal class HomeView(
    context: Context,
    private val onStart: (
        command: String,
        apiKey: String,
        model: String,
        groqApiKey: String,
        groqModel: String,
        openRouterApiKey: String,
        openRouterModel: String
    ) -> Unit,
    private val onStop: () -> Unit,
    private val onMicTap: () -> Unit,
    private val onSaveConfig: (
        command: String,
        apiKey: String,
        model: String,
        groqApiKey: String,
        groqModel: String,
        openRouterApiKey: String,
        openRouterModel: String
    ) -> Unit,
    private val onOpenAccessibility: () -> Unit,
    private val onSubmitAnswer: (String) -> Unit,
    private val onWakeToggle: (Boolean) -> Unit,
    private val onScreenOffToggle: (Boolean) -> Unit,
    private val onBootToggle: (Boolean) -> Unit,
    private val onVoiceQuestionsToggle: (Boolean) -> Unit,
    private val onLanguageSelected: (String) -> Unit,
    private val onSensitivitySelected: (String) -> Unit,
    private val onPickTtsVoice: () -> Unit,
    private val onTestTts: () -> Unit,
    private val onResumeSession: () -> Unit,
    private val onDiscardSession: () -> Unit,
    private val onClearSession: () -> Unit,
    options: (View) -> Unit
) : LinearLayout(context) {
    private val bgColor = 0xFF0D0D0F.toInt()
    private val surfaceColor = 0xFF17171A.toInt()
    private val composerFill = 0xFF1B1B1F.toInt()
    private val userBubbleColor = 0xFF232327.toInt()
    private val borderColor = 0xFF2A2A2E.toInt()
    private val subtleBorder = 0xFF323238.toInt()
    private val textPrimary = 0xFFF5F5F7.toInt()
    private val textSecondary = 0xFF9A9AA2.toInt()
    private val textMuted = 0xFF74747C.toInt()
    private val accentProgress = 0xFF4DA3FF.toInt()
    private val doneGreen = 0xFF34C759.toInt()
    private val warnAmber = 0xFFFF9F0A.toInt()
    private val errCoral = 0xFFFF6961.toInt()

    private var suppressWatchers = false
    private var suppressToggles = false
    private var settingsExpanded = false
    private var lastRenderedStepsSignature = ""
    private var lastActiveGoal = ""

    private fun roundedBox(fill: Int, radiusDp: Float, strokeCol: Int = 0, strokeDp: Float = 1f) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(radiusDp.toInt()).toFloat()
            setColor(fill)
            if (strokeCol != 0) setStroke(context.dp(strokeDp.toInt()).coerceAtLeast(1), strokeCol)
        }

    private fun circleBox(fill: Int, strokeCol: Int = 0, strokeDp: Float = 1f) =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (strokeCol != 0) setStroke(context.dp(strokeDp.toInt()).coerceAtLeast(1), strokeCol)
        }

    private fun darkField(hint: String, inputType: Int, lines: Int = 1) = EditText(context).apply {
        this.hint = hint
        this.inputType = inputType
        textSize = 14f
        typeface = Typeface.SANS_SERIF
        setTextColor(textPrimary)
        setHintTextColor(textMuted)
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        minimumHeight = context.dp(48)
        background = roundedBox(0xFF121215.toInt(), 14f, borderColor)
        gravity = if (lines > 1) Gravity.TOP or Gravity.START else Gravity.CENTER_VERTICAL
        setSingleLine(lines == 1)
        if (lines > 1) {
            minLines = 2
            maxLines = lines
        }
    }

    private fun darkChipButton(label: String, onTap: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        typeface = Typeface.create(Typeface.SANS_SERIF, 500, false)
        setTextColor(textPrimary)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
        background = roundedBox(0xFF202024.toInt(), 20f, borderColor)
        isClickable = true
        isFocusable = true
        setOnClickListener { onTap() }
    }

    private fun highlightDarkChip(btn: TextView, selected: Boolean) {
        if (selected) {
            btn.background = roundedBox(0xFF2B2B32.toInt(), 20f, accentProgress)
            btn.setTextColor(textPrimary)
        } else {
            btn.background = roundedBox(0xFF1A1A1E.toInt(), 20f, borderColor)
            btn.setTextColor(textSecondary)
        }
    }

    private val topStatusSubtitle = TextView(context).apply {
        text = context.getString(R.string.status_ready_short)
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val menu = ImageButton(context).apply {
        setImageResource(R.drawable.more)
        setColorFilter(textPrimary)
        background = circleBox(0xFF17171A.toInt(), borderColor)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = context.dp(12)
        setPadding(pad, pad, pad, pad)
        contentDescription = context.getString(R.string.more_options)
        filterTouchesWhenObscured = true
        setOnClickListener { options(it) }
    }

    private val accessBanner = TextView(context).apply {
        textSize = 13f
        typeface = Typeface.SANS_SERIF
        setTextColor(errCoral)
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(48)
        setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        background = roundedBox(0xFF1E1415.toInt(), 16f, 0xFF5A2A2D.toInt())
        setOnClickListener { onOpenAccessibility() }
        visibility = GONE
    }

    private val noticeBanner = TextView(context).apply {
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(warnAmber)
        setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        background = roundedBox(0xFF1C1914.toInt(), 14f, 0xFF4F3E1E.toInt())
        visibility = GONE
    }

    private val resumeGoalText = TextView(context).apply {
        textSize = 13f
        typeface = Typeface.SANS_SERIF
        setTextColor(textPrimary)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private val resumeMetaText = TextView(context).apply {
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
    }

    private val resumeBtn = TextView(context).apply {
        text = context.getString(R.string.resume_session)
        textSize = 13f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(accentProgress)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        minimumWidth = context.dp(72)
        setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(4))
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.resume_session)
        setOnClickListener { onResumeSession() }
    }

    private val discardBtn = TextView(context).apply {
        text = context.getString(R.string.discard_session)
        textSize = 13f
        typeface = Typeface.create(Typeface.SANS_SERIF, 500, false)
        setTextColor(textSecondary)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        minimumWidth = context.dp(68)
        setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.discard_session)
        setOnClickListener { onDiscardSession() }
    }

    private val resumeBanner = LinearLayout(context).apply {
        orientation = VERTICAL
        background = roundedBox(surfaceColor, 18f, subtleBorder)
        setPadding(context.dp(14), context.dp(12), context.dp(10), context.dp(4))
        addView(resumeGoalText, MATCH_PARENT, WRAP_CONTENT)
        addView(resumeMetaText, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                addView(discardBtn, WRAP_CONTENT, WRAP_CONTENT)
                addView(resumeBtn, WRAP_CONTENT, WRAP_CONTENT)
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) }
        )
        visibility = GONE
    }

    private val emptyState = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setPadding(context.dp(20), context.dp(56), context.dp(20), context.dp(32))
        addView(
            TextView(context).apply {
                text = context.getString(R.string.empty_session_title)
                textSize = 22f
                typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                setTextColor(textPrimary)
                gravity = Gravity.CENTER
            },
            MATCH_PARENT,
            WRAP_CONTENT
        )
        addView(
            TextView(context).apply {
                text = context.getString(R.string.empty_session_subtitle)
                textSize = 14f
                typeface = Typeface.SANS_SERIF
                setTextColor(textSecondary)
                gravity = Gravity.CENTER
                setLineSpacing(context.dp(3).toFloat(), 1f)
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )
    }

    private val userBubbleText = TextView(context).apply {
        textSize = 15f
        typeface = Typeface.SANS_SERIF
        setTextColor(textPrimary)
        setTextIsSelectable(true)
        setLineSpacing(context.dp(3).toFloat(), 1f)
        setPadding(context.dp(16), context.dp(11), context.dp(16), context.dp(11))
        background = roundedBox(userBubbleColor, 24f, borderColor)
    }

    private val userBubbleContainer = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.END
        addView(View(context), LayoutParams(0, 0, 0.14f))
        addView(userBubbleText, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        visibility = GONE
    }

    private val agentProgressText = TextView(context).apply {
        textSize = 14f
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
        setTextIsSelectable(true)
        setLineSpacing(context.dp(3).toFloat(), 1f)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = GONE
    }

    private val checklistHeaderTitle = TextView(context).apply {
        text = context.getString(R.string.checklist_title)
        textSize = 12f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(textSecondary)
    }

    private val clearChecklistBtn = TextView(context).apply {
        text = context.getString(R.string.clear_session)
        textSize = 12f
        typeface = Typeface.create(Typeface.SANS_SERIF, 500, false)
        setTextColor(textSecondary)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        minimumWidth = context.dp(48)
        setPadding(context.dp(8), context.dp(4), context.dp(4), context.dp(4))
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.clear_session_menu)
        setOnClickListener { onClearSession() }
    }

    private val checklistList = LinearLayout(context).apply {
        orientation = VERTICAL
    }

    private val checklistSection = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(checklistHeaderTitle, LayoutParams(0, WRAP_CONTENT, 1f))
                addView(clearChecklistBtn, WRAP_CONTENT, WRAP_CONTENT)
            },
            MATCH_PARENT,
            WRAP_CONTENT
        )
        addView(checklistList, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        visibility = GONE
    }

    private val reportLabel = TextView(context).apply {
        text = context.getString(R.string.report_label)
        textSize = 12f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(textSecondary)
        visibility = GONE
    }

    private val reportView = TextView(context).apply {
        textSize = 14f
        typeface = Typeface.SANS_SERIF
        setTextColor(textPrimary)
        maxLines = Int.MAX_VALUE
        ellipsize = null
        setTextIsSelectable(true)
        setLineSpacing(context.dp(4).toFloat(), 1f)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = GONE
    }

    private val voiceBars = VoiceBarsView(context).apply {
        setBarColor(accentProgress)
    }

    private val voiceStateText = TextView(context).apply {
        textSize = 12f
        setTextColor(accentProgress)
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
    }

    private val transcriptView = TextView(context).apply {
        textSize = 14f
        typeface = Typeface.SANS_SERIF
        setTextColor(textPrimary)
        setLineSpacing(context.dp(2).toFloat(), 1f)
    }

    private val queueView = TextView(context).apply {
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(warnAmber)
        visibility = GONE
    }

    private val voiceCard = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        background = roundedBox(surfaceColor, 16f, borderColor)
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(voiceStateText, LayoutParams(0, WRAP_CONTENT, 1f))
                addView(voiceBars, LayoutParams(context.dp(44), context.dp(18)))
            },
            MATCH_PARENT,
            WRAP_CONTENT
        )
        addView(transcriptView, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        addView(queueView, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        visibility = GONE
    }

    private val questionText = TextView(context).apply {
        textSize = 14f
        typeface = Typeface.SANS_SERIF
        setTextColor(textPrimary)
        setLineSpacing(context.dp(2).toFloat(), 1f)
    }

    private val answerField = darkField(
        context.getString(R.string.answer_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
        lines = 1
    )

    private val questionCard = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        background = roundedBox(0xFF191714.toInt(), 18f, 0xFF5A431B.toInt())
        addView(questionText, MATCH_PARENT, WRAP_CONTENT)
        addView(answerField, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(
                    darkChipButton(context.getString(R.string.send_answer)) {
                        val txt = answerField.text.toString().trim()
                        if (txt.isNotEmpty()) {
                            answerField.setText("")
                            onSubmitAnswer(txt)
                        }
                    },
                    LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) }
                )
                addView(
                    darkChipButton(context.getString(R.string.mic_button)) { onMicTap() },
                    LayoutParams(0, WRAP_CONTENT, 1f)
                )
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )
        visibility = GONE
    }

    // Preserved controls inside collapsed Settings panel (same handlers, stored keys, defaults, masked API key).
    private val apiKeyField = darkField(
        context.getString(R.string.api_key_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        lines = 1
    )
    private val modelField = darkField(
        context.getString(R.string.model_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        lines = 1
    )
    private val groqApiKeyField = darkField(
        context.getString(R.string.groq_api_key_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        lines = 1
    )
    private val groqModelField = darkField(
        AgentConfig.DEFAULT_GROQ_MODEL,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        lines = 1
    )
    private val openRouterApiKeyField = darkField(
        context.getString(R.string.openrouter_api_key_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        lines = 1
    )
    private val openRouterModelField = darkField(
        AgentConfig.DEFAULT_OPENROUTER_MODEL,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        lines = 1
    )
    private val wakeSwitch = Switch(context).apply {
        text = context.getString(R.string.setting_wake_word)
        setTextColor(textPrimary)
        typeface = Typeface.SANS_SERIF
        minimumHeight = context.dp(48)
        setOnCheckedChangeListener { _, checked -> if (!suppressToggles) onWakeToggle(checked) }
    }
    private val screenOffSwitch = Switch(context).apply {
        text = context.getString(R.string.setting_screen_off)
        setTextColor(textPrimary)
        typeface = Typeface.SANS_SERIF
        minimumHeight = context.dp(48)
        setOnCheckedChangeListener { _, checked -> if (!suppressToggles) onScreenOffToggle(checked) }
    }
    private val bootSwitch = Switch(context).apply {
        text = context.getString(R.string.setting_start_on_boot)
        setTextColor(textPrimary)
        typeface = Typeface.SANS_SERIF
        minimumHeight = context.dp(48)
        setOnCheckedChangeListener { _, checked -> if (!suppressToggles) onBootToggle(checked) }
    }
    private val voiceQuestionsSwitch = Switch(context).apply {
        text = context.getString(R.string.setting_voice_questions)
        setTextColor(textPrimary)
        typeface = Typeface.SANS_SERIF
        minimumHeight = context.dp(48)
        setOnCheckedChangeListener { _, checked -> if (!suppressToggles) onVoiceQuestionsToggle(checked) }
    }
    private val wakeStatusLabel = TextView(context).apply {
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
    }
    private val langEnBtn = darkChipButton("English IN") { onLanguageSelected(AgentConfig.DEFAULT_LANG) }
    private val langHiBtn = darkChipButton("Hindi") { onLanguageSelected(AgentConfig.LANG_HINDI) }
    private val langAsBtn = darkChipButton("Assamese") { onLanguageSelected(AgentConfig.LANG_ASSAMESE) }
    private val sensLowBtn = darkChipButton("Low") { onSensitivitySelected(AgentConfig.SENSITIVITY_LOW) }
    private val sensMedBtn = darkChipButton("Medium") { onSensitivitySelected(AgentConfig.SENSITIVITY_MEDIUM) }
    private val sensHighBtn = darkChipButton("High") { onSensitivitySelected(AgentConfig.SENSITIVITY_HIGH) }
    private val ttsVoiceLabel = TextView(context).apply {
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(textSecondary)
    }
    private val widgetOffer = TextView(context).apply {
        setText(R.string.add_widget)
        textSize = 13f
        typeface = Typeface.SANS_SERIF
        setTextColor(accentProgress)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        visibility = GONE
    }

    private val settingsPanel = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(16))
        background = roundedBox(surfaceColor, 20f, borderColor)
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    TextView(context).apply {
                        text = context.getString(R.string.settings_panel_title)
                        textSize = 14f
                        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                        setTextColor(textPrimary)
                    },
                    LayoutParams(0, WRAP_CONTENT, 1f)
                )
                addView(
                    TextView(context).apply {
                        text = context.getString(R.string.settings_done)
                        textSize = 13f
                        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                        setTextColor(accentProgress)
                        gravity = Gravity.CENTER
                        minimumHeight = context.dp(48)
                        minimumWidth = context.dp(56)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { setSettingsExpanded(false) }
                    },
                    WRAP_CONTENT,
                    WRAP_CONTENT
                )
            },
            MATCH_PARENT,
            WRAP_CONTENT
        )
        addView(sectionHeader(R.string.provider_settings_title), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(sectionHeader(R.string.api_key_label), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(apiKeyField, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
        addView(sectionHeader(R.string.model_label), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(modelField, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
        addView(sectionHeader(R.string.groq_api_key_label), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        addView(groqApiKeyField, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
        addView(sectionHeader(R.string.groq_model_label), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(groqModelField, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
        addView(sectionHeader(R.string.openrouter_api_key_label), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        addView(openRouterApiKeyField, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
        addView(sectionHeader(R.string.openrouter_model_label), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(openRouterModelField, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
        addView(
            TextView(context).apply {
                text = context.getString(R.string.sharing_notice)
                textSize = 12f
                typeface = Typeface.SANS_SERIF
                setTextColor(textSecondary)
                setLineSpacing(context.dp(2).toFloat(), 1f)
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )
        addView(
            View(context).apply { setBackgroundColor(borderColor) },
            LayoutParams(MATCH_PARENT, context.dp(1).coerceAtLeast(1)).apply { topMargin = context.dp(14); bottomMargin = context.dp(10) }
        )
        addView(sectionHeader(R.string.voice_settings_title), MATCH_PARENT, WRAP_CONTENT)
        addView(wakeSwitch, MATCH_PARENT, WRAP_CONTENT)
        addView(screenOffSwitch, MATCH_PARENT, WRAP_CONTENT)
        addView(bootSwitch, MATCH_PARENT, WRAP_CONTENT)
        addView(voiceQuestionsSwitch, MATCH_PARENT, WRAP_CONTENT)
        addView(wakeStatusLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        addView(sectionHeader(R.string.setting_language), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(langEnBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                addView(langHiBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                addView(langAsBtn, LayoutParams(0, WRAP_CONTENT, 1f))
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )
        addView(sectionHeader(R.string.setting_sensitivity), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(sensLowBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                addView(sensMedBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                addView(sensHighBtn, LayoutParams(0, WRAP_CONTENT, 1f))
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )
        addView(ttsVoiceLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(
                    darkChipButton(context.getString(R.string.setting_tts_voice)) { onPickTtsVoice() },
                    LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                )
                addView(
                    darkChipButton(context.getString(R.string.test_voice)) { onTestTts() },
                    LayoutParams(0, WRAP_CONTENT, 1f)
                )
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )
        addView(
            darkChipButton(context.getString(R.string.clear_session_menu)) { onClearSession() },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
        )
        addView(
            TextView(context).apply {
                text = context.getString(R.string.battery_tip)
                textSize = 11f
                typeface = Typeface.SANS_SERIF
                setTextColor(textSecondary)
                setLineSpacing(context.dp(2).toFloat(), 1f)
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
        )
        addView(widgetOffer, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
        visibility = GONE
    }

    // Bottom composer widgets.
    private val statusLine = TextView(context).apply {
        textSize = 12f
        typeface = Typeface.SANS_SERIF
        setTextColor(textMuted)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_HORIZONTAL
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private val commandField = EditText(context).apply {
        hint = context.getString(R.string.composer_hint)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        textSize = 15f
        typeface = Typeface.SANS_SERIF
        setTextColor(textPrimary)
        setHintTextColor(textMuted)
        background = null
        minLines = 1
        maxLines = 4
        minimumHeight = context.dp(48)
        setPadding(context.dp(12), context.dp(10), context.dp(6), context.dp(10))
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }

    private val micButtonInner = TextView(context).apply {
        text = "Mic"
        textSize = 11f
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        setTextColor(textPrimary)
        gravity = Gravity.CENTER
        background = circleBox(0xFF28282E.toInt(), subtleBorder)
    }

    private val micButton = FrameLayout(context).apply {
        minimumWidth = context.dp(48)
        minimumHeight = context.dp(48)
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.mic_button)
        addView(micButtonInner, FrameLayout.LayoutParams(context.dp(36), context.dp(36), Gravity.CENTER))
        setOnClickListener { onMicTap() }
    }

    private val startButtonInner = TextView(context).apply {
        text = "↑"
        textSize = 18f
        typeface = Typeface.create(Typeface.SANS_SERIF, 700, false)
        setTextColor(bgColor)
        gravity = Gravity.CENTER
        background = circleBox(textPrimary)
    }

    private val startButton = FrameLayout(context).apply {
        minimumWidth = context.dp(48)
        minimumHeight = context.dp(48)
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.start_session_desc)
        addView(startButtonInner, FrameLayout.LayoutParams(context.dp(36), context.dp(36), Gravity.CENTER))
        setOnClickListener {
            onStart(
                commandField.text.toString(),
                apiKeyField.text.toString(),
                modelField.text.toString(),
                groqApiKeyField.text.toString(),
                groqModelField.text.toString(),
                openRouterApiKeyField.text.toString(),
                openRouterModelField.text.toString()
            )
        }
    }

    private val stopButtonInner = TextView(context).apply {
        text = "■"
        textSize = 13f
        setTextColor(errCoral)
        gravity = Gravity.CENTER
        background = circleBox(0xFF2A1617.toInt(), errCoral)
    }

    private val stopButton = FrameLayout(context).apply {
        minimumWidth = context.dp(48)
        minimumHeight = context.dp(48)
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.stop_session)
        addView(stopButtonInner, FrameLayout.LayoutParams(context.dp(36), context.dp(36), Gravity.CENTER))
        setOnClickListener { onStop() }
        visibility = GONE
    }

    private val sessionScroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
    }

    private val sessionContent = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(16))
        addView(accessBanner, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(10) })
        addView(noticeBanner, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(10) })
        addView(resumeBanner, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(14) })
        addView(settingsPanel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(14) })
        addView(voiceCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })
        addView(questionCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })
        addView(emptyState, MATCH_PARENT, WRAP_CONTENT)
        addView(userBubbleContainer, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(14) })
        addView(agentProgressText, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })
        addView(checklistSection, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(16) })
        addView(reportLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(4) })
        addView(reportView, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(bgColor)

        // Slim top bar.
        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(8), context.dp(12), context.dp(8))
            addView(
                context.still(),
                LayoutParams(context.dp(28), context.dp(28)).apply { marginEnd = context.dp(10) }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(
                        TextView(context).apply {
                            text = context.getString(R.string.app_name)
                            textSize = 16f
                            setTextColor(textPrimary)
                            typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
                            isAccessibilityHeading = true
                        },
                        WRAP_CONTENT,
                        WRAP_CONTENT
                    )
                    addView(topStatusSubtitle, WRAP_CONTENT, WRAP_CONTENT)
                },
                LayoutParams(0, WRAP_CONTENT, 1f)
            )
            addView(menu, LayoutParams(context.dp(48), context.dp(48)))
        }
        addView(topBar, MATCH_PARENT, WRAP_CONTENT)
        addView(View(context).apply { setBackgroundColor(0xFF1C1C20.toInt()) }, MATCH_PARENT, context.dp(1).coerceAtLeast(1))

        // Hero scrollable session area.
        sessionScroll.addView(sessionContent, MATCH_PARENT, WRAP_CONTENT)
        addView(sessionScroll, LayoutParams(MATCH_PARENT, 0, 1f))

        // Pinned bottom composer area.
        val composerPill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(context.dp(8), context.dp(4), context.dp(4), context.dp(4))
            background = roundedBox(composerFill, 26f, subtleBorder)
            addView(commandField, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(micButton, LayoutParams(context.dp(48), context.dp(48)))
            addView(startButton, LayoutParams(context.dp(48), context.dp(48)))
            addView(stopButton, LayoutParams(context.dp(48), context.dp(48)))
        }
        val composerDock = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(10))
            addView(
                statusLine,
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(6) }
            )
            addView(composerPill, MATCH_PARENT, WRAP_CONTENT)
        }
        addView(composerDock, MATCH_PARENT, WRAP_CONTENT)

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressWatchers) {
                    onSaveConfig(
                        commandField.text.toString(),
                        apiKeyField.text.toString(),
                        modelField.text.toString(),
                        groqApiKeyField.text.toString(),
                        groqModelField.text.toString(),
                        openRouterApiKeyField.text.toString(),
                        openRouterModelField.text.toString()
                    )
                }
            }
        }
        commandField.addTextChangedListener(watcher)
        apiKeyField.addTextChangedListener(watcher)
        modelField.addTextChangedListener(watcher)
        groqApiKeyField.addTextChangedListener(watcher)
        groqModelField.addTextChangedListener(watcher)
        openRouterApiKeyField.addTextChangedListener(watcher)
        openRouterModelField.addTextChangedListener(watcher)
    }

    private fun sectionHeader(resId: Int) = TextView(context).apply {
        text = context.getString(resId)
        textSize = 12f
        setTextColor(textSecondary)
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
    }

    fun isSettingsExpanded(): Boolean = settingsExpanded

    fun setSettingsExpanded(expanded: Boolean) {
        settingsExpanded = expanded
        settingsPanel.visibility = if (expanded) VISIBLE else GONE
        if (expanded) sessionScroll.post { sessionScroll.smoothScrollTo(0, 0) }
    }

    fun setInitialValues(
        command: String,
        apiKey: String,
        model: String,
        groqApiKey: String,
        groqModel: String,
        openRouterApiKey: String,
        openRouterModel: String
    ) {
        suppressWatchers = true
        commandField.setText(command)
        apiKeyField.setText(apiKey)
        modelField.setText(model)
        groqApiKeyField.setText(groqApiKey)
        groqModelField.setText(groqModel)
        openRouterApiKeyField.setText(openRouterApiKey)
        openRouterModelField.setText(openRouterModel)
        suppressWatchers = false
    }

    fun clearCommandAfterStart() {
        lastActiveGoal = commandField.text.toString().trim()
    }

    fun show(
        live: Boolean,
        pending: Boolean,
        controlsEnabled: Boolean,
        message: String,
        finalReport: String = "",
        voiceSnap: VoiceStateMachine.UiSnapshot = VoiceStateMachine.UiSnapshot(),
        checklistState: SessionChecklistUiState = SessionChecklistUiState(),
        config: AgentConfig? = null,
        addWidget: (() -> Unit)? = null
    ) {
        val busy = live || pending
        startButton.visibility = if (busy) GONE else VISIBLE
        startButton.isEnabled = !busy
        stopButton.visibility = if (busy) VISIBLE else GONE
        stopButton.isEnabled = busy
        micButton.isEnabled = true
        commandField.isEnabled = !busy
        apiKeyField.isEnabled = !busy
        modelField.isEnabled = !busy
        groqApiKeyField.isEnabled = !busy
        groqModelField.isEnabled = !busy
        openRouterApiKeyField.isEnabled = !busy
        openRouterModelField.isEnabled = !busy

        topStatusSubtitle.text = when {
            busy -> context.getString(R.string.status_running_short)
            checklistState.resumable -> context.getString(R.string.status_paused_short)
            else -> context.getString(R.string.status_ready_short)
        }

        if (!controlsEnabled) {
            accessBanner.text = "${context.getString(R.string.error_access_off)} Tap to enable."
            accessBanner.visibility = VISIBLE
        } else {
            accessBanner.visibility = GONE
        }

        if (checklistState.notice.isNotBlank()) {
            noticeBanner.text = checklistState.notice
            noticeBanner.visibility = VISIBLE
        } else {
            noticeBanner.visibility = GONE
        }

        // Slim inline resume banner (never auto-resumes, never blocks).
        if (!busy && checklistState.resumable && checklistState.steps.isNotEmpty()) {
            val doneCount = checklistState.steps.count { it.status == StepStatus.DONE }
            resumeGoalText.text = checklistState.redactedGoal.ifBlank { "Saved task" }
            val meta = buildString {
                append("Paused at step ${checklistState.usedSteps}/${checklistState.maxSteps} · $doneCount/${checklistState.steps.size} done")
                if (checklistState.needsRedactedValuePrompt) {
                    append("\n${context.getString(R.string.resume_redacted_warning)}")
                }
            }
            resumeMetaText.text = meta
            resumeBanner.visibility = VISIBLE
        } else {
            resumeBanner.visibility = GONE
        }

        // Voice card (only when active/transcript/queued).
        val showVoiceCard = voiceSnap.state != VoiceStateMachine.State.IDLE ||
            voiceSnap.liveTranscript.isNotBlank() ||
            voiceSnap.queue.isNotEmpty()
        voiceCard.visibility = if (showVoiceCard) VISIBLE else GONE
        voiceStateText.text = when (voiceSnap.state) {
            VoiceStateMachine.State.IDLE -> "Idle"
            VoiceStateMachine.State.WAKE_LISTENING -> "Wake word listening (offline)"
            VoiceStateMachine.State.LISTENING_COMMAND -> "Listening…"
            VoiceStateMachine.State.TASK_RUNNING -> "Working…"
            VoiceStateMachine.State.ASKING -> "Asking…"
            VoiceStateMachine.State.CONFIRMING -> "Confirming…"
            VoiceStateMachine.State.SPEAKING -> "Speaking…"
        }
        voiceBars.setScalarLevel(voiceSnap.rmsLevel)
        transcriptView.text = voiceSnap.liveTranscript.ifBlank {
            if (voiceSnap.state == VoiceStateMachine.State.LISTENING_COMMAND) "Speak now…" else ""
        }
        transcriptView.visibility = if (transcriptView.text.isNotBlank()) VISIBLE else GONE
        if (voiceSnap.queue.isNotEmpty()) {
            queueView.text = "${context.getString(R.string.queue_label, voiceSnap.queue.size)} ${voiceSnap.queue.joinToString(" | ")}"
            queueView.visibility = VISIBLE
        } else {
            queueView.visibility = GONE
        }

        val pq = voiceSnap.pendingQuestion
        if (pq != null) {
            questionText.text = pq.question
            questionCard.visibility = VISIBLE
        } else {
            questionCard.visibility = GONE
        }

        // Hero session content: user bubble, progress text, checklist timeline, report.
        val bubbleGoal = checklistState.redactedGoal.ifBlank {
            if (busy || finalReport.isNotBlank()) lastActiveGoal else ""
        }
        val hasSessionContent = bubbleGoal.isNotBlank() ||
            checklistState.steps.isNotEmpty() ||
            finalReport.isNotBlank() ||
            busy

        emptyState.visibility = if (!hasSessionContent && !settingsExpanded) VISIBLE else GONE

        if (bubbleGoal.isNotBlank()) {
            userBubbleText.text = bubbleGoal
            userBubbleContainer.visibility = VISIBLE
        } else {
            userBubbleContainer.visibility = GONE
        }

        val cleanMsg = message.trim()
        statusLine.text = cleanMsg.ifBlank { context.getString(R.string.status_idle) }
        if (busy && cleanMsg.isNotBlank()) {
            agentProgressText.text = cleanMsg
            agentProgressText.visibility = VISIBLE
        } else {
            agentProgressText.visibility = GONE
        }

        // Render vertical checklist timeline cleanly (rebuild only when contents change).
        if (checklistState.steps.isNotEmpty()) {
            val doneCount = checklistState.steps.count { it.status == StepStatus.DONE }
            checklistHeaderTitle.text = "${context.getString(R.string.checklist_title)} · $doneCount/${checklistState.steps.size} done"
            clearChecklistBtn.visibility = if (busy) GONE else VISIBLE
            val sig = checklistState.steps.joinToString("|") {
                "${it.id}:${it.status.name}:${it.attempts}:${it.title}:${it.note}:${it.unverified}"
            }
            if (sig != lastRenderedStepsSignature) {
                lastRenderedStepsSignature = sig
                renderChecklistTimeline(checklistState.steps)
            }
            checklistSection.visibility = VISIBLE
        } else {
            lastRenderedStepsSignature = ""
            checklistList.removeAllViews()
            checklistSection.visibility = GONE
        }

        if (finalReport.isNotBlank()) {
            reportLabel.visibility = VISIBLE
            reportView.text = finalReport
            reportView.visibility = VISIBLE
        } else {
            reportLabel.visibility = GONE
            reportView.text = ""
            reportView.visibility = GONE
        }

        if (config != null) {
            suppressToggles = true
            wakeSwitch.isChecked = config.wakeWordEnabled
            screenOffSwitch.isChecked = config.listenScreenOff
            bootSwitch.isChecked = config.startOnBoot
            voiceQuestionsSwitch.isChecked = config.voiceQuestionsEnabled
            highlightDarkChip(langEnBtn, config.recognitionLanguage == AgentConfig.DEFAULT_LANG)
            highlightDarkChip(langHiBtn, config.recognitionLanguage == AgentConfig.LANG_HINDI)
            highlightDarkChip(langAsBtn, config.recognitionLanguage == AgentConfig.LANG_ASSAMESE)
            highlightDarkChip(sensLowBtn, config.wakeSensitivity == AgentConfig.SENSITIVITY_LOW)
            highlightDarkChip(sensMedBtn, config.wakeSensitivity == AgentConfig.SENSITIVITY_MEDIUM)
            highlightDarkChip(sensHighBtn, config.wakeSensitivity == AgentConfig.SENSITIVITY_HIGH)
            ttsVoiceLabel.text = "TTS voice: ${config.ttsVoiceName.ifBlank { "Auto (English female preferred)" }}"
            wakeStatusLabel.text = if (voiceSnap.wakeStatus.isNotBlank()) {
                "Wake status: ${voiceSnap.wakeStatus}"
            } else {
                "Wake status: ${if (config.wakeWordEnabled) "Active" else "Off"}"
            }
            suppressToggles = false
        }

        if (addWidget != null && !busy) {
            widgetOffer.visibility = VISIBLE
            widgetOffer.setOnClickListener { addWidget() }
        } else {
            widgetOffer.visibility = GONE
            widgetOffer.setOnClickListener(null)
        }
    }

    private fun renderChecklistTimeline(steps: List<ChecklistStep>) {
        checklistList.removeAllViews()
        steps.forEachIndexed { idx, step ->
            val isLast = idx == steps.lastIndex
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.TOP
            }

            // Left timeline gutter: status dot + vertical connector line.
            val gutter = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val dot = TextView(context).apply {
                textSize = 11f
                gravity = Gravity.CENTER
                typeface = Typeface.create(Typeface.SANS_SERIF, 700, false)
                when (step.status) {
                    StepStatus.DONE -> {
                        text = "✓"
                        setTextColor(doneGreen)
                        background = circleBox(0xFF14231A.toInt(), doneGreen)
                    }
                    StepStatus.IN_PROGRESS, StepStatus.ATTEMPTING -> {
                        text = "●"
                        textSize = 9f
                        setTextColor(accentProgress)
                        background = circleBox(0xFF132030.toInt(), accentProgress)
                    }
                    StepStatus.FAILED -> {
                        text = "!"
                        setTextColor(errCoral)
                        background = circleBox(0xFF281515.toInt(), errCoral)
                    }
                    StepStatus.BLOCKED -> {
                        text = "!"
                        setTextColor(warnAmber)
                        background = circleBox(0xFF261E11.toInt(), warnAmber)
                    }
                    StepStatus.PENDING -> {
                        text = ""
                        background = circleBox(Color.TRANSPARENT, 0xFF4A4A52.toInt())
                    }
                }
            }
            gutter.addView(dot, LayoutParams(context.dp(20), context.dp(20)).apply { topMargin = context.dp(2) })
            if (!isLast) {
                gutter.addView(
                    View(context).apply { setBackgroundColor(borderColor) },
                    LayoutParams(context.dp(1).coerceAtLeast(1), 0, 1f).apply { topMargin = context.dp(4); bottomMargin = context.dp(2) }
                )
            }
            row.addView(gutter, LayoutParams(context.dp(24), MATCH_PARENT).apply { marginEnd = context.dp(10) })

            // Right step content: title + short note directly on background (no heavy card).
            val body = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(0, 0, 0, if (isLast) context.dp(4) else context.dp(14))
                addView(
                    TextView(context).apply {
                        text = step.title
                        textSize = 14f
                        typeface = Typeface.create(
                            Typeface.SANS_SERIF,
                            if (step.status == StepStatus.IN_PROGRESS || step.status == StepStatus.ATTEMPTING) 600 else 400,
                            false
                        )
                        setTextColor(
                            when (step.status) {
                                StepStatus.PENDING -> textSecondary
                                StepStatus.FAILED -> errCoral
                                StepStatus.BLOCKED -> warnAmber
                                else -> textPrimary
                            }
                        )
                    },
                    MATCH_PARENT,
                    WRAP_CONTENT
                )
                val detailText = buildString {
                    if (step.unverified) append(context.getString(R.string.unverified_step_note))
                    else if (step.note.isNotBlank()) append(step.note)
                    if (step.attempts > 1) {
                        if (isNotEmpty()) append(" · ")
                        append("${step.attempts} tries")
                    }
                }
                if (detailText.isNotBlank()) {
                    addView(
                        TextView(context).apply {
                            text = detailText
                            textSize = 12f
                            typeface = Typeface.SANS_SERIF
                            setTextColor(if (step.unverified) warnAmber else textMuted)
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) }
                    )
                }
            }
            row.addView(body, LayoutParams(0, WRAP_CONTENT, 1f))
            checklistList.addView(row, MATCH_PARENT, WRAP_CONTENT)
        }
    }
}
