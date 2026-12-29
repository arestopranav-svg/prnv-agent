package com.prnv.agent.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.prnv.agent.AgentConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Android built-in TextToSpeech helper for "speak only when needed" replies.
 * Uses transient ducking audio focus, pauses microphone ownership while speaking,
 * and enforces a 500 ms post-speech guard so Anisha never hears herself.
 */
internal class AgentSpeaker(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var tts: TextToSpeech? = null
    private var ready = false
    private var initializing = false
    private val pendingReadyCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var focusRequest: AudioFocusRequest? = null
    private var activeCompletion: ((Boolean) -> Unit)? = null
    private var activeUtteranceId: String? = null
    private var restoreState: VoiceStateMachine.State = VoiceStateMachine.State.IDLE

    private fun ensureInitialized(onReady: (Boolean) -> Unit) {
        if (ready && tts != null) {
            onReady(true)
            return
        }
        synchronized(pendingReadyCallbacks) {
            pendingReadyCallbacks.add(onReady)
            if (initializing) return
            initializing = true
        }
        main.post {
            try {
                tts = TextToSpeech(context.applicationContext) { status ->
                    val ok = status == TextToSpeech.SUCCESS
                    ready = ok
                    initializing = false
                    if (ok) {
                        configureVoice(AgentConfig(context).ttsVoiceName)
                        tts?.setSpeechRate(0.98f)
                        tts?.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                    } else {
                        Log.i(AgentConstants.LOG_TAG, "tts_init_failed status=$status")
                    }
                    val callbacks = synchronized(pendingReadyCallbacks) {
                        pendingReadyCallbacks.toList().also { pendingReadyCallbacks.clear() }
                    }
                    callbacks.forEach { it(ok) }
                }
            } catch (e: RuntimeException) {
                initializing = false
                ready = false
                Log.w(AgentConstants.LOG_TAG, "tts_create_error: ${e.javaClass.simpleName}")
                val callbacks = synchronized(pendingReadyCallbacks) {
                    pendingReadyCallbacks.toList().also { pendingReadyCallbacks.clear() }
                }
                callbacks.forEach { it(false) }
            }
        }
    }

    fun listEnglishVoices(callback: (List<Voice>) -> Unit) {
        ensureInitialized { ok ->
            if (!ok) {
                callback(emptyList())
                return@ensureInitialized
            }
            val voices = runCatching {
                tts?.voices
                    ?.filter { it.locale.language.equals("en", ignoreCase = true) && !it.isNetworkConnectionRequired }
                    ?.sortedWith(compareBy<Voice>({ !it.locale.country.equals("IN", ignoreCase = true) }, { it.name }))
                    .orEmpty()
            }.getOrDefault(emptyList())
            callback(voices)
        }
    }

    fun configureVoice(preferredName: String) {
        val engine = tts ?: return
        val voices = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
        val english = voices.filter { it.locale.language.equals("en", ignoreCase = true) }
        val chosen = preferredName.takeIf { it.isNotBlank() }?.let { pref ->
            english.firstOrNull { it.name == pref }
        } ?: pickLikelyFemaleEnglishVoice(english)

        if (chosen != null) {
            runCatching { engine.voice = chosen }
        } else {
            runCatching { engine.language = Locale("en", "IN") }
        }
    }

    /** Android TTS exposes no standard gender flag, so prefer known female-sounding voice identifiers. */
    private fun pickLikelyFemaleEnglishVoice(voices: List<Voice>): Voice? {
        if (voices.isEmpty()) return null
        val offline = voices.filter { !it.isNetworkConnectionRequired }.ifEmpty { voices }
        val femaleHints = listOf(
            "en-in-x-end", "en-in-x-ene", "en-in-x-ena",
            "female", "sfg", "tpf", "iom", "iob", "rjs", "samantha", "karen", "moira"
        )
        for (hint in femaleHints) {
            offline.firstOrNull { it.name.contains(hint, ignoreCase = true) }?.let { return it }
        }
        return offline.firstOrNull { it.locale.country.equals("IN", ignoreCase = true) } ?: offline.first()
    }

    /** Speaks text and waits until completion + 500 ms guard. Returns false if TTS is unavailable. */
    suspend fun speakAndWait(text: String, preferredVoiceName: String = ""): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val currentState = VoiceStateMachine.currentState()
        if (currentState != VoiceStateMachine.State.SPEAKING) {
            restoreState = currentState
        }
        val utteranceId = UUID.randomUUID().toString()
        activeUtteranceId = utteranceId
        VoiceStateMachine.setTtsActive(true)
        requestDuckFocus()

        VoiceDebugLog.markTtsStart()
        VoiceDebugLog.event("tts_speak_start", "len=${clean.length} restore=$restoreState")
        var spoke = false
        try {
            spoke = suspendCancellableCoroutine<Boolean> { cont ->
                ensureInitialized { ok ->
                    VoiceDebugLog.event("tts_ready", "ok=$ok contActive=${cont.isActive}")
                    if (!cont.isActive) return@ensureInitialized
                    val engine = tts
                    if (!ok || engine == null) {
                        cont.resume(false)
                        return@ensureInitialized
                    }
                    if (preferredVoiceName.isNotBlank()) configureVoice(preferredVoiceName)
                    activeCompletion = { finished ->
                        if (cont.isActive) cont.resume(finished)
                    }
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {
                            if (id == utteranceId && activeUtteranceId == utteranceId) {
                                VoiceDebugLog.event("tts_on_start")
                                VoiceStateMachine.transitionTo(VoiceStateMachine.State.SPEAKING)
                            }
                        }

                        override fun onDone(id: String?) {
                            if (id == utteranceId && cont.isActive) {
                                VoiceDebugLog.event("tts_on_done")
                                activeCompletion = null
                                cont.resume(true)
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            if (id == utteranceId && cont.isActive) {
                                VoiceDebugLog.event("tts_on_error", "code=legacy")
                                activeCompletion = null
                                cont.resume(false)
                            }
                        }

                        override fun onError(id: String?, errorCode: Int) {
                            if (id == utteranceId && cont.isActive) {
                                VoiceDebugLog.event("tts_on_error", "code=$errorCode")
                                activeCompletion = null
                                cont.resume(false)
                            }
                        }
                    })
                    cont.invokeOnCancellation {
                        if (activeUtteranceId == utteranceId) {
                            activeCompletion = null
                        }
                        runCatching { engine.stop() }
                    }
                    val queued = runCatching {
                        engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                    }.getOrDefault(TextToSpeech.ERROR)
                    if (queued != TextToSpeech.SUCCESS && cont.isActive) {
                        VoiceDebugLog.event("tts_queue_fail", "result=$queued")
                        activeCompletion = null
                        cont.resume(false)
                    }
                }
            }
        } finally {
            abandonDuckFocus()
            if (activeUtteranceId == utteranceId) {
                activeUtteranceId = null
                activeCompletion = null
                VoiceStateMachine.setTtsActive(false)
                if (spoke) {
                    VoiceStateMachine.markSpeechFinished()
                }
                VoiceStateMachine.restoreFromSpeaking(restoreState)
                VoiceDebugLog.event(
                    "tts_finally",
                    "spoke=$spoke ttsActive=${VoiceStateMachine.isTtsActive()} guardUntilMs=${VoiceStateMachine.currentGuardUntilMs()} guardRemainMs=${VoiceStateMachine.ttsGuardRemainingMs()}"
                )
            }
        }
        if (spoke) {
            delay(AgentConstants.TTS_POST_SPEECH_GUARD_MS)
            VoiceDebugLog.markTtsDone()
            VoiceDebugLog.event("tts_guard_delay_done", "guardRemainMs=${VoiceStateMachine.ttsGuardRemainingMs()}")
        } else {
            VoiceDebugLog.markTtsDone()
        }
        return spoke
    }

    fun stopImmediately() {
        VoiceDebugLog.event("tts_stop_immediately", "hadCompletion=${activeCompletion != null}")
        val cb = activeCompletion
        activeCompletion = null
        activeUtteranceId = null
        cb?.invoke(false)
        main.post { runCatching { tts?.stop() } }
        abandonDuckFocus()
        VoiceStateMachine.setTtsActive(false)
        VoiceStateMachine.restoreFromSpeaking(restoreState)
    }

    fun release() {
        stopImmediately()
        main.post {
            runCatching { tts?.shutdown() }
            tts = null
            ready = false
        }
    }

    private fun requestDuckFocus() {
        val am = audioManager ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        focusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }

    private fun abandonDuckFocus() {
        val req = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager?.abandonAudioFocusRequest(req) }
    }
}
