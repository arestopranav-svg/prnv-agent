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
import com.prnv.agent.core.VoiceBarsView
import com.prnv.agent.core.VoiceDebugLog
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

/** Command, API key, model name, Start/Stop controls, and live status line. */
internal class HomeView(
    context: Context,
    private val onStart: (command: String, apiKey: String, model: String) -> Unit,
    private val onStop: () -> Unit,
    private val onMicTap: () -> Unit,
    private val onSaveConfig: (command: String, apiKey: String, model: String) -> Unit,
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
    private val onCopyLog: () -> Unit,
    private val onClearLog: () -> Unit,
    options: (View) -> Unit
) : LinearLayout(context) {
    private var suppressWatchers = false
    private var suppressToggles = false

    private val menu = ImageButton(context).apply {
        setImageResource(R.drawable.more)
        setBackgroundResource(R.drawable.glass_more_background)
        contentDescription = context.getString(R.string.more_options)
        filterTouchesWhenObscured = true
        setOnClickListener { options(it) }
    }

    private val accessBanner = TextView(context).apply {
        textSize = 14f
        setTextColor(GlassConfig.STATUS_ERROR)
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(48)
        setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        background = GlassDrawables.card(
            context = context,
            cornerRadiusDp = GlassConfig.RADIUS_BANNER_DP,
            tintColor = GlassConfig.ERROR_TINT,
            tintAlpha = 0.42f,
            accentBorderColor = GlassConfig.STATUS_ERROR,
            drawShadow = false
        )
        setOnClickListener { onOpenAccessibility() }
        visibility = GONE
    }

    private val commandField = context.glassFieldBox(
        context.getString(R.string.command_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
        lines = 4
    )

    private val apiKeyField = context.glassFieldBox(
        context.getString(R.string.api_key_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        lines = 1
    )

    private val modelField = context.glassFieldBox(
        context.getString(R.string.model_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        lines = 1
    )

    private val startButton = GlassPillButton(
        context = context,
        label = context.getString(R.string.start_agent),
        tintColor = GlassConfig.PILL_START_TINT,
        tintAlpha = GlassConfig.PILL_START_ALPHA
    ) {
        onStart(
            commandField.text.toString(),
            apiKeyField.text.toString(),
            modelField.text.toString()
        )
    }.apply {
        contentDescription = context.getString(R.string.start_session_desc)
    }

    private val micButton = GlassPillButton(
        context = context,
        label = context.getString(R.string.mic_button),
        tintColor = GlassConfig.PILL_MIC_TINT,
        tintAlpha = GlassConfig.PILL_MIC_ALPHA
    ) { onMicTap() }.apply {
        contentDescription = context.getString(R.string.mic_button)
    }

    private val stopButton = GlassPillButton(
        context = context,
        label = context.getString(R.string.stop_agent),
        tintColor = GlassConfig.PILL_STOP_TINT,
        tintAlpha = GlassConfig.PILL_STOP_ALPHA
    ) { onStop() }.apply {
        contentDescription = context.getString(R.string.stop_session)
    }

    private val voiceBars = VoiceBarsView(context).apply {
        setBarColor(GlassConfig.VOICE_BAR_COLOR)
    }

    private val voiceStateText = TextView(context).apply {
        textSize = 13f
        setTextColor(GlassConfig.ACCENT_BLUE)
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    }

    private val transcriptView = TextView(context).apply {
        textSize = 14f
        setTextColor(GlassConfig.TEXT_PRIMARY)
        setLineSpacing(context.dp(2).toFloat(), 1f)
    }

    private val queueView = TextView(context).apply {
        textSize = 12f
        setTextColor(GlassConfig.STATUS_WARNING)
        visibility = GONE
    }

    private val voiceCard = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(15), context.dp(11), context.dp(15), context.dp(11))
        background = GlassDrawables.card(
            context = context,
            cornerRadiusDp = GlassConfig.RADIUS_CARD_DP,
            tintColor = GlassConfig.VOICE_TINT,
            tintAlpha = 0.24f
        )
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(voiceStateText, LayoutParams(0, WRAP_CONTENT, 1f))
                addView(voiceBars, LayoutParams(context.dp(46), context.dp(20)))
            },
            MATCH_PARENT,
            WRAP_CONTENT
        )
        addView(
            transcriptView,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )
        addView(
            queueView,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )
        visibility = GONE
    }

    private val questionText = TextView(context).apply {
        textSize = 14f
        setTextColor(GlassConfig.TEXT_PRIMARY)
        setLineSpacing(context.dp(2).toFloat(), 1f)
    }

    private val answerField = context.glassFieldBox(
        context.getString(R.string.answer_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
        lines = 1
    )

    private val questionCard = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(15), context.dp(13), context.dp(15), context.dp(13))
        background = GlassDrawables.card(
            context = context,
            cornerRadiusDp = GlassConfig.RADIUS_CARD_DP,
            tintColor = GlassConfig.WARNING_TINT,
            tintAlpha = 0.26f,
            accentBorderColor = GlassConfig.STATUS_WARNING
        )
        addView(questionText, MATCH_PARENT, WRAP_CONTENT)
        addView(
            answerField,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )
        addView(
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(
                    GlassPillButton(
                        context = context,
                        label = context.getString(R.string.send_answer),
                        tintColor = GlassConfig.PILL_START_TINT,
                        tintAlpha = GlassConfig.PILL_START_ALPHA
                    ) {
                        val txt = answerField.text.toString().trim()
                        if (txt.isNotEmpty()) {
                            answerField.setText("")
                            onSubmitAnswer(txt)
                        }
                    },
                    LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) }
                )
                addView(
                    GlassPillButton(
                        context = context,
                        label = context.getString(R.string.mic_button),
                        tintColor = GlassConfig.PILL_MIC_TINT,
                        tintAlpha = GlassConfig.PILL_MIC_ALPHA
                    ) {
                        onMicTap()
                    },
                    LayoutParams(0, WRAP_CONTENT, 1f)
                )
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )
        visibility = GONE
    }

    private val wakeSwitch = Switch(context).apply {
        text = context.getString(R.string.setting_wake_word)
        applyGlassSwitch(context)
        setOnCheckedChangeListener { _, checked -> if (!suppressToggles) onWakeToggle(checked) }
    }
    private val screenOffSwitch = Switch(context).apply {
        text = context.getString(R.string.setting_screen_off)
        applyGlassSwitch(context)
        setOnCheckedChangeListener { _, checked -> if (!suppressToggles) onScreenOffToggle(checked) }
    }
    private val bootSwitch = Switch(context).apply {
        text = context.getString(R.string.setting_start_on_boot)
        applyGlassSwitch(context)
        setOnCheckedChangeListener { _, checked -> if (!suppressToggles) onBootToggle(checked) }
    }
    private val voiceQuestionsSwitch = Switch(context).apply {
        text = context.getString(R.string.setting_voice_questions)
        applyGlassSwitch(context)
        setOnCheckedChangeListener { _, checked -> if (!suppressToggles) onVoiceQuestionsToggle(checked) }
    }
    private val wakeStatusLabel = TextView(context).apply {
        textSize = 12f
        setTextColor(GlassConfig.TEXT_SECONDARY)
        setLineSpacing(context.dp(2).toFloat(), 1f)
    }
    private val langEnBtn = chipButton("English IN") { onLanguageSelected(AgentConfig.DEFAULT_LANG) }
    private val langHiBtn = chipButton("Hindi") { onLanguageSelected(AgentConfig.LANG_HINDI) }
    private val langAsBtn = chipButton("Assamese") { onLanguageSelected(AgentConfig.LANG_ASSAMESE) }
    private val sensLowBtn = chipButton("Low") { onSensitivitySelected(AgentConfig.SENSITIVITY_LOW) }
    private val sensMedBtn = chipButton("Medium") { onSensitivitySelected(AgentConfig.SENSITIVITY_MEDIUM) }
    private val sensHighBtn = chipButton("High") { onSensitivitySelected(AgentConfig.SENSITIVITY_HIGH) }
    private val ttsVoiceLabel = TextView(context).apply {
        textSize = 12f
        setTextColor(GlassConfig.TEXT_SECONDARY)
    }
    private val debugFieldsView = TextView(context).apply {
        textSize = 11f
        typeface = Typeface.MONOSPACE
        setTextColor(GlassConfig.TEXT_PRIMARY)
        setTextIsSelectable(true)
        setLineSpacing(context.dp(2).toFloat(), 1f)
    }
    private val debugLogView = TextView(context).apply {
        textSize = 10f
        typeface = Typeface.MONOSPACE
        setTextColor(GlassConfig.TEXT_SECONDARY)
        setTextIsSelectable(true)
        setLineSpacing(context.dp(1).toFloat(), 1f)
    }
    private val copyLogBtn = chipButton(context.getString(R.string.debug_copy_log)) { onCopyLog() }
    private val clearLogBtn = chipButton(context.getString(R.string.debug_clear_log)) { onClearLog() }

    private fun chipButton(label: String, onTap: () -> Unit): GlassPillButton =
        GlassPillButton(
            context = context,
            label = label,
            tintColor = Color.WHITE,
            tintAlpha = GlassConfig.PILL_CHIP_UNSELECTED_ALPHA,
            cornerRadiusDp = GlassConfig.RADIUS_PILL_DP,
            onTap = onTap
        ).apply {
            textSize = 12f
            minimumHeight = context.dp(48)
            setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
        }

    private fun highlightChip(btn: GlassPillButton, selected: Boolean) {
        if (selected) {
            btn.setGlassTint(GlassConfig.PILL_CHIP_SELECTED_TINT, GlassConfig.PILL_CHIP_SELECTED_ALPHA, GlassConfig.TEXT_PRIMARY)
        } else {
            btn.setGlassTint(Color.WHITE, GlassConfig.PILL_CHIP_UNSELECTED_ALPHA, GlassConfig.TEXT_PRIMARY)
        }
    }

    private val statusLine = TextView(context).apply {
        textSize = 14f
        setTextColor(GlassConfig.TEXT_PRIMARY)
        maxLines = Int.MAX_VALUE
        ellipsize = null
        setTextIsSelectable(true)
        setLineSpacing(context.dp(2).toFloat(), 1f)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(context.dp(15), context.dp(13), context.dp(15), context.dp(13))
        background = GlassDrawables.card(
            context = context,
            cornerRadiusDp = GlassConfig.RADIUS_FIELD_DP,
            drawShadow = false
        )
    }

    private val reportLabel = sectionLabel(R.string.report_label).apply {
        visibility = GONE
    }

    private val reportView = TextView(context).apply {
        textSize = 14f
        setTextColor(GlassConfig.TEXT_PRIMARY)
        maxLines = Int.MAX_VALUE
        ellipsize = null
        setTextIsSelectable(true)
        setLineSpacing(context.dp(3).toFloat(), 1f)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(context.dp(15), context.dp(13), context.dp(15), context.dp(13))
        background = GlassDrawables.card(
            context = context,
            cornerRadiusDp = GlassConfig.RADIUS_CARD_DP,
            tintColor = GlassConfig.BLOB_BLUE,
            tintAlpha = 0.14f,
            accentBorderColor = GlassConfig.ACCENT_BLUE
        )
        visibility = GONE
    }

    private val widgetOffer = TextView(context).apply {
        setText(R.string.add_widget)
        textSize = 14f
        setTextColor(GlassConfig.ACCENT_BLUE)
        gravity = Gravity.CENTER
        minimumHeight = context.dp(48)
        visibility = GONE
    }

    init {
        orientation = VERTICAL
        setPagePadding(top = context.dp(12))

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                context.still(),
                LayoutParams(context.dp(36), context.dp(36)).apply { marginEnd = context.dp(10) }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(
                        TextView(context).apply {
                            text = context.getString(R.string.app_name)
                            textSize = 20f
                            setTextColor(GlassConfig.TEXT_PRIMARY)
                            typeface = Typeface.create(Typeface.DEFAULT, 700, false)
                            isAccessibilityHeading = true
                        },
                        WRAP_CONTENT,
                        WRAP_CONTENT
                    )
                    addView(
                        TextView(context).apply {
                            text = context.getString(R.string.voice_greeting)
                            textSize = 13f
                            setTextColor(GlassConfig.TEXT_SECONDARY)
                        },
                        WRAP_CONTENT,
                        WRAP_CONTENT
                    )
                },
                LayoutParams(0, WRAP_CONTENT, 1f)
            )
            addView(menu, LayoutParams(context.dp(48), context.dp(48)))
        }
        addView(header, MATCH_PARENT, WRAP_CONTENT)

        addView(
            accessBanner,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) }
        )

        addView(
            sectionLabel(R.string.command_label),
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) }
        )
        addView(
            commandField,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )

        // API key and model name side by side.
        val configRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(
                LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(sectionLabel(R.string.api_key_label), MATCH_PARENT, WRAP_CONTENT)
                    addView(
                        apiKeyField,
                        LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
                    )
                },
                LayoutParams(0, WRAP_CONTENT, 1.35f).apply { marginEnd = context.dp(10) }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(sectionLabel(R.string.model_label), MATCH_PARENT, WRAP_CONTENT)
                    addView(
                        modelField,
                        LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
                    )
                },
                LayoutParams(0, WRAP_CONTENT, 1f)
            )
        }
        addView(
            configRow,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) }
        )

        addView(
            TextView(context).apply {
                text = context.getString(R.string.sharing_notice)
                textSize = 12f
                setTextColor(GlassConfig.TEXT_SECONDARY)
                setLineSpacing(context.dp(2).toFloat(), 1f)
            },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
        )

        val buttonsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(
                startButton,
                LayoutParams(0, WRAP_CONTENT, 1.1f).apply { marginEnd = context.dp(8) }
            )
            addView(
                micButton,
                LayoutParams(0, WRAP_CONTENT, 0.9f).apply { marginEnd = context.dp(8) }
            )
            addView(
                stopButton,
                LayoutParams(0, WRAP_CONTENT, 0.9f)
            )
        }
        addView(
            buttonsRow,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) }
        )

        addView(
            voiceCard,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) }
        )

        addView(
            questionCard,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) }
        )

        addView(
            statusLine,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) }
        )

        addView(
            reportLabel,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) }
        )

        addView(
            reportView,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
        )

        val settingsCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(15), context.dp(13), context.dp(15), context.dp(13))
            background = GlassDrawables.card(
                context = context,
                cornerRadiusDp = GlassConfig.RADIUS_CARD_DP
            )
            addView(sectionLabel(R.string.voice_settings_title), MATCH_PARENT, WRAP_CONTENT)
            addView(wakeSwitch, MATCH_PARENT, WRAP_CONTENT)
            addView(screenOffSwitch, MATCH_PARENT, WRAP_CONTENT)
            addView(bootSwitch, MATCH_PARENT, WRAP_CONTENT)
            addView(voiceQuestionsSwitch, MATCH_PARENT, WRAP_CONTENT)
            addView(
                wakeStatusLabel,
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) }
            )
            addView(
                sectionLabel(R.string.setting_language),
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    addView(langEnBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                    addView(langHiBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                    addView(langAsBtn, LayoutParams(0, WRAP_CONTENT, 1f))
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
            )
            addView(
                sectionLabel(R.string.setting_sensitivity),
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    addView(sensLowBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                    addView(sensMedBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                    addView(sensHighBtn, LayoutParams(0, WRAP_CONTENT, 1f))
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
            )
            addView(
                ttsVoiceLabel,
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    addView(
                        chipButton(context.getString(R.string.setting_tts_voice)) { onPickTtsVoice() },
                        LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
                    )
                    addView(
                        chipButton(context.getString(R.string.test_voice)) { onTestTts() },
                        LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
            )
            addView(
                TextView(context).apply {
                    text = context.getString(R.string.battery_tip)
                    textSize = 11f
                    setTextColor(GlassConfig.TEXT_SECONDARY)
                    setLineSpacing(context.dp(2).toFloat(), 1f)
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) }
            )
        }
        addView(
            settingsCard,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) }
        )

        val debugCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(15), context.dp(13), context.dp(15), context.dp(13))
            background = GlassDrawables.card(
                context = context,
                cornerRadiusDp = GlassConfig.RADIUS_CARD_DP,
                tintColor = GlassConfig.BLOB_BLUE,
                tintAlpha = 0.10f
            )
            addView(sectionLabel(R.string.debug_panel_title), MATCH_PARENT, WRAP_CONTENT)
            addView(
                debugFieldsView,
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    addView(copyLogBtn, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
                    addView(clearLogBtn, LayoutParams(0, WRAP_CONTENT, 1f))
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
            addView(
                debugLogView,
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
            )
        }
        addView(
            debugCard,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) }
        )

        addView(
            widgetOffer,
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) }
        )

        addView(
            View(context),
            LayoutParams(MATCH_PARENT, 0, 1f)
        )

        addView(
            context.label(context.getString(R.string.home_credit), size = 13, color = GlassConfig.TEXT_SECONDARY).apply {
                setPadding(0, context.dp(12), 0, 0)
            },
            MATCH_PARENT,
            WRAP_CONTENT
        )

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressWatchers) {
                    onSaveConfig(
                        commandField.text.toString(),
                        apiKeyField.text.toString(),
                        modelField.text.toString()
                    )
                }
            }
        }
        commandField.addTextChangedListener(watcher)
        apiKeyField.addTextChangedListener(watcher)
        modelField.addTextChangedListener(watcher)
    }

    private fun sectionLabel(resId: Int) = TextView(context).apply {
        text = context.getString(resId)
        textSize = 13f
        setTextColor(GlassConfig.TEXT_SECONDARY)
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    }

    fun setInitialValues(command: String, apiKey: String, model: String) {
        suppressWatchers = true
        commandField.setText(command)
        apiKeyField.setText(apiKey)
        modelField.setText(model)
        suppressWatchers = false
    }

    fun show(
        live: Boolean,
        pending: Boolean,
        controlsEnabled: Boolean,
        message: String,
        finalReport: String = "",
        voiceSnap: VoiceStateMachine.UiSnapshot = VoiceStateMachine.UiSnapshot(),
        debugSnap: VoiceDebugLog.DebugSnapshot = VoiceDebugLog.DebugSnapshot(),
        config: AgentConfig? = null,
        addWidget: (() -> Unit)? = null
    ) {
        val busy = live || pending
        startButton.isEnabled = !busy
        startButton.alpha = if (busy) 0.45f else 1f
        stopButton.isEnabled = busy
        stopButton.alpha = if (busy) 1f else 0.45f
        micButton.isEnabled = true
        micButton.alpha = 1f
        commandField.isEnabled = !busy
        apiKeyField.isEnabled = !busy
        modelField.isEnabled = !busy

        if (!controlsEnabled) {
            accessBanner.text = "${context.getString(R.string.error_access_off)} Tap to enable."
            accessBanner.visibility = VISIBLE
        } else {
            accessBanner.visibility = GONE
        }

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

        statusLine.text = message.ifBlank { context.getString(R.string.status_idle) }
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
            highlightChip(langEnBtn, config.recognitionLanguage == AgentConfig.DEFAULT_LANG)
            highlightChip(langHiBtn, config.recognitionLanguage == AgentConfig.LANG_HINDI)
            highlightChip(langAsBtn, config.recognitionLanguage == AgentConfig.LANG_ASSAMESE)
            highlightChip(sensLowBtn, config.wakeSensitivity == AgentConfig.SENSITIVITY_LOW)
            highlightChip(sensMedBtn, config.wakeSensitivity == AgentConfig.SENSITIVITY_MEDIUM)
            highlightChip(sensHighBtn, config.wakeSensitivity == AgentConfig.SENSITIVITY_HIGH)
            ttsVoiceLabel.text = "TTS voice: ${config.ttsVoiceName.ifBlank { "Auto (English female preferred)" }}"
            wakeStatusLabel.text = if (voiceSnap.wakeStatus.isNotBlank()) {
                "Wake status: ${voiceSnap.wakeStatus}"
            } else {
                "Wake status: ${if (config.wakeWordEnabled) "Active" else "Off"}"
            }
            suppressToggles = false
        }

        debugFieldsView.text = buildString {
            appendLine("session: ${debugSnap.sessionLabel}  lines: ${debugSnap.totalLines}")
            appendLine("state: ${debugSnap.state}  mic: ${debugSnap.micOwner}")
            appendLine("wake: ${debugSnap.wakeMatch}")
            appendLine("partial: ${debugSnap.partialTranscript}")
            appendLine("final: ${debugSnap.finalTranscript}")
            appendLine("parser: ${debugSnap.parserResult}")
            appendLine("action: ${debugSnap.actionResult}")
            appendLine("error: ${debugSnap.lastError}")
            append("times: ${debugSnap.stageTimes}")
        }
        debugLogView.text = debugSnap.recentLog.ifBlank { "(no voice events logged yet)" }

        if (addWidget != null && !busy) {
            widgetOffer.visibility = VISIBLE
            widgetOffer.setOnClickListener { addWidget() }
        } else {
            widgetOffer.visibility = GONE
            widgetOffer.setOnClickListener(null)
        }
    }
}
