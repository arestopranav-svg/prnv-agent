package com.prnv.agent.core

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

/**
 * Main-thread SpeechRecognizer controller for live command sessions, stop words,
 * ask_user replies, and yes/no voice confirmations. Never writes transcripts or audio to disk.
 */
internal class VoiceController(private val context: Context) {
    enum class StopWord { STOP, SLEEP }
    enum class YesNo { YES, NO, UNCLEAR }

    interface Callback {
        fun onPartialTranscript(text: String)
        fun onFinalTranscript(text: String, confidence: Float)
        fun onRmsLevel(normalized: Float)
        fun onUnclearSpeech(reason: String)
        fun onFatalError(reason: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var activeCallback: Callback? = null
    private var retryBackoffMs = AgentConstants.SPEECH_RETRY_BACKOFF_MIN_MS
    private var lastPartialText = ""

    fun isAvailable(): Boolean = runCatching {
        SpeechRecognizer.isRecognitionAvailable(context)
    }.getOrDefault(false)

    fun startListening(languageTag: String, callback: Callback) {
        VoiceDebugLog.event("sr_start_post", "lang=$languageTag")
        main.post {
            if (!VoiceStateMachine.acquireMic(VoiceStateMachine.MicOwner.COMMAND_RECOGNIZER)) {
                VoiceDebugLog.setLastError("acquireMic=false (Microphone busy)")
                VoiceDebugLog.event("sr_abort_mic_busy", "ttsActive=${VoiceStateMachine.isTtsActive()} guardRemainMs=${VoiceStateMachine.ttsGuardRemainingMs()}")
                callback.onUnclearSpeech("Microphone busy")
                return@post
            }
            if (!isAvailable()) {
                VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.COMMAND_RECOGNIZER)
                VoiceDebugLog.setLastError("SpeechRecognizer.isRecognitionAvailable=false")
                VoiceDebugLog.event("sr_unavailable")
                callback.onFatalError("Speech recognition is not available on this phone.")
                return@post
            }
            destroyRecognizerInternal("before_start")
            activeCallback = callback
            lastPartialText = ""
            listening = true

            val rec = try {
                SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            } catch (e: RuntimeException) {
                listening = false
                VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.COMMAND_RECOGNIZER)
                VoiceDebugLog.setLastError("createSpeechRecognizer threw ${e.javaClass.simpleName}")
                VoiceDebugLog.event("sr_create_err", e.javaClass.simpleName)
                callback.onFatalError("Could not start speech recognizer.")
                return@post
            }
            recognizer = rec
            VoiceDebugLog.markListenStart()
            VoiceDebugLog.event("sr_created", "lang=$languageTag preferOffline=true")
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    retryBackoffMs = AgentConstants.SPEECH_RETRY_BACKOFF_MIN_MS
                    VoiceStateMachine.setRmsLevel(0.05f)
                    VoiceDebugLog.event("sr_ready")
                }

                override fun onBeginningOfSpeech() {
                    VoiceDebugLog.event("sr_begin_speech")
                }

                override fun onRmsChanged(rmsdB: Float) {
                    // Android typically emits ~-2 dB (quiet) to ~10+ dB (loud).
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    VoiceStateMachine.setRmsLevel(norm)
                    activeCallback?.onRmsLevel(norm)
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    VoiceDebugLog.event("sr_end_speech", "lastPartial=\"$lastPartialText\"")
                }

                override fun onError(error: Int) {
                    if (!listening) {
                        VoiceDebugLog.event("sr_error_ignored_not_listening", "code=$error name=${errorCodeName(error)}")
                        return
                    }
                    val cb = activeCallback
                    listening = false
                    VoiceStateMachine.setRmsLevel(0f)
                    destroyRecognizerInternal("onError_$error")
                    VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.COMMAND_RECOGNIZER)

                    val name = errorCodeName(error)
                    Log.i(AgentConstants.LOG_TAG, "sr_error code=$error")
                    VoiceDebugLog.event("sr_error", "code=$error name=$name savedPartial=\"$lastPartialText\" savedPartialLen=${lastPartialText.length}")
                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            VoiceDebugLog.setLastError("sr_error $name ($error): Microphone permission denied.")
                            cb?.onFatalError("Microphone permission denied.")
                        }
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                            VoiceDebugLog.setLastError("sr_error $name ($error): Selected speech language is not available offline.")
                            cb?.onFatalError("Selected speech language is not available offline.")
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            retryBackoffMs = (retryBackoffMs * 2).coerceAtMost(AgentConstants.SPEECH_RETRY_BACKOFF_MAX_MS)
                            VoiceDebugLog.setLastError("sr_error $name ($error): Speech recognizer busy")
                            cb?.onUnclearSpeech("Speech recognizer busy")
                        }
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            val partial = lastPartialText.trim()
                            lastPartialText = ""
                            if (partial.isNotEmpty()) {
                                VoiceDebugLog.event("sr_error_salvaged_partial", "code=$error text=\"$partial\"")
                                VoiceDebugLog.setFinal(partial)
                                cb?.onFinalTranscript(partial, -1f)
                            } else {
                                VoiceDebugLog.setLastError("sr_error $name ($error): No speech matched")
                                cb?.onUnclearSpeech("No speech matched")
                            }
                        }
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                            VoiceDebugLog.setLastError("sr_error $name ($error): Network error during speech recognition")
                            cb?.onUnclearSpeech("Network error during speech recognition")
                        }
                        else -> {
                            VoiceDebugLog.setLastError("sr_error $name ($error): Speech error ($error)")
                            cb?.onUnclearSpeech("Speech error ($error)")
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (!listening) {
                        VoiceDebugLog.event("sr_results_ignored_not_listening")
                        return
                    }
                    val cb = activeCallback
                    listening = false
                    VoiceStateMachine.setRmsLevel(0f)
                    destroyRecognizerInternal("onResults")
                    VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.COMMAND_RECOGNIZER)

                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                    val fallbackPartial = lastPartialText
                    val (topText, topConfidence) = pickBestTranscript(matches, scores, fallbackPartial)
                    lastPartialText = ""

                    val scoresSummary = scores?.joinToString(",") { "%.2f".format(it) } ?: "null"
                    VoiceDebugLog.event(
                        "sr_results",
                        "count=${matches.size} picked=\"$topText\" conf=$topConfidence scores=[$scoresSummary] fallbackPartial=\"$fallbackPartial\""
                    )
                    if (topText.isEmpty()) {
                        VoiceDebugLog.setLastError("sr_results: Empty transcript")
                        cb?.onUnclearSpeech("Empty transcript")
                    } else {
                        VoiceDebugLog.setFinal(topText)
                        cb?.onFinalTranscript(topText, topConfidence)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!listening) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotEmpty()) {
                        lastPartialText = partial
                        VoiceDebugLog.markFirstPartial()
                        VoiceDebugLog.setPartial(partial)
                        VoiceDebugLog.event("sr_partial", "text=\"$partial\" len=${partial.length}")
                        activeCallback?.onPartialTranscript(partial)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    AgentConstants.SPEECH_SILENCE_HINT_MS
                )
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    AgentConstants.SPEECH_SILENCE_HINT_MS
                )
            }
            try {
                rec.startListening(intent)
                VoiceDebugLog.event("sr_listening_started")
            } catch (e: RuntimeException) {
                listening = false
                destroyRecognizerInternal("startListening_throw")
                VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.COMMAND_RECOGNIZER)
                VoiceDebugLog.setLastError("startListening threw ${e.javaClass.simpleName}")
                VoiceDebugLog.event("sr_start_throw", e.javaClass.simpleName)
                callback.onUnclearSpeech("Could not start listening")
            }
        }
    }

    fun currentBackoffMs(): Long = retryBackoffMs

    fun stopListening() {
        main.post {
            val wasListening = listening
            listening = false
            activeCallback = null
            lastPartialText = ""
            VoiceStateMachine.setRmsLevel(0f)
            destroyRecognizerInternal("stopListening")
            VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.COMMAND_RECOGNIZER)
            if (wasListening) VoiceDebugLog.event("sr_stop_listening")
        }
    }

    private fun destroyRecognizerInternal(caller: String = "unspecified") {
        val old = recognizer
        recognizer = null
        if (old != null) {
            val cancelOk = runCatching { old.cancel() }.isSuccess
            val destroyOk = runCatching { old.destroy() }.isSuccess
            VoiceDebugLog.event("sr_destroyed", "caller=$caller cancelOk=$cancelOk destroyOk=$destroyOk")
        }
    }

    companion object {
        fun errorCodeName(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
            SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
            SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
            SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
            SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
            SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS"
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "ERROR_SERVER_DISCONNECTED"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED"
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE"
            SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "ERROR_CANNOT_CHECK_SUPPORT"
            else -> "ERROR_UNKNOWN_$code"
        }

        private val fillers = setOf("anisha", "please", "karo", "kar", "now", "hey", "ok", "okay")
        private val stopTokens = setOf("stop", "ruk", "ruko", "bas")
        private val sleepTokens = setOf("sleep")

        private val yesWords = setOf(
            "yes", "yeah", "yep", "confirm", "do it", "haan", "ha", "hanji", "hoi", "hoy"
        )
        private val noWords = setOf(
            "no", "nah", "nahi", "cancel", "mat karo", "na", "nohoi", "nohoy"
        )

        /**
         * Matches whole-utterance stop words only (max 3 words, optionally with "anisha"/"please"/"karo"),
         * so normal commands like "stop the music" are never accidentally caught.
         */
        fun classifyStopWord(rawTranscript: String): StopWord? {
            val tokens = normalizeTokens(rawTranscript)
            if (tokens.isEmpty() || tokens.size > 3) return null
            val core = tokens.filterNot { it in fillers }
            if (core.size != 1) return null
            return when (core.first()) {
                in sleepTokens -> StopWord.SLEEP
                in stopTokens -> StopWord.STOP
                else -> null
            }
        }

        /** Strips a leading "Anisha" wake word from a spoken command without altering the rest. */
        fun stripLeadingWakeWord(rawTranscript: String): String {
            val trimmed = rawTranscript.trim()
            val regex = Regex("""^(?:hey\s+)?anisha[\s,.:;-]+""", RegexOption.IGNORE_CASE)
            val stripped = regex.replaceFirst(trimmed, "").trim()
            return if (stripped.equals("anisha", ignoreCase = true)) "" else stripped
        }

        fun classifyYesNo(rawTranscript: String): YesNo {
            val clean = rawTranscript.trim()
                .lowercase(Locale.ROOT)
                .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (clean.isEmpty()) return YesNo.UNCLEAR
            if (yesWords.any { clean == it || clean.startsWith("$it ") || clean.endsWith(" $it") }) {
                return YesNo.YES
            }
            if (noWords.any { clean == it || clean.startsWith("$it ") || clean.endsWith(" $it") }) {
                return YesNo.NO
            }
            return YesNo.UNCLEAR
        }

        /**
         * Selects the best non-blank transcript. Confidence is used ONLY to choose among
         * multiple non-blank alternatives; missing, 0f, or -1f confidence never rejects text.
         */
        internal fun pickBestTranscript(
            matches: List<String>,
            scores: FloatArray?,
            fallbackPartial: String
        ): Pair<String, Float> {
            val candidates = matches.mapIndexedNotNull { index, raw ->
                val text = raw.trim()
                if (text.isEmpty()) null else index to text
            }
            if (candidates.isEmpty()) {
                return fallbackPartial.trim() to -1f
            }
            if (candidates.size > 1 && scores != null) {
                var bestText = candidates.first().second
                var bestScore = Float.NEGATIVE_INFINITY
                var foundValidScore = false
                for ((index, text) in candidates) {
                    val score = scores.getOrNull(index) ?: continue
                    if (score.isFinite() && score >= 0f && (!foundValidScore || score > bestScore)) {
                        bestScore = score
                        bestText = text
                        foundValidScore = true
                    }
                }
                if (foundValidScore) return bestText to bestScore
            }
            val (firstIndex, firstText) = candidates.first()
            val rawScore = scores?.getOrNull(firstIndex) ?: -1f
            return firstText to rawScore
        }

        private fun normalizeTokens(raw: String): List<String> = raw
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() }
    }
}
