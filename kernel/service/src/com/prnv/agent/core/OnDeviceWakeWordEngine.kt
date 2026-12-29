package com.prnv.agent.core

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.prnv.agent.AgentConfig
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Zero-dependency offline wake-word engine behind WakeWordEngine:
 * 1. Strictly checks API 33+ SpeechRecognizer.isOnDeviceRecognitionAvailable(context).
 *    NEVER falls back to cloud recognition.
 * 2. Runs a lightweight AudioRecord PCM energy VAD gate (RAM only, discarded immediately,
 *    never written to disk or sent anywhere) and computes real VoiceSpectrum bands.
 * 3. Only when energy exceeds the configured sensitivity threshold does it release AudioRecord
 *    and launch one short on-device SpeechRecognizer check for "Anisha".
 */
internal class OnDeviceWakeWordEngine(
    private val context: Context,
    initialSensitivity: String
) : WakeWordEngine {
    private val main = Handler(Looper.getMainLooper())
    private val sampleRate = 16_000
    private val spectrum = VoiceSpectrum(sampleRate)

    @Volatile
    private var running = false

    @Volatile
    private var paused = false

    @Volatile
    private var checkingPhrase = false

    @Volatile
    private var sensitivity = initialSensitivity.lowercase(Locale.ROOT)

    @Volatile
    private var lastTriggerMs = 0L

    @Volatile
    private var backoffMs = AgentConstants.SPEECH_RETRY_BACKOFF_MIN_MS

    private var listener: WakeWordEngine.Listener? = null
    private var vadThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var phraseRecognizer: SpeechRecognizer? = null

    override fun isAvailable(): Boolean = runCatching {
        SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
    }.getOrDefault(false)

    override fun unavailableReason(): String =
        "On-device speech recognition is not installed or supported. Wake word is disabled (no cloud fallback)."

    override fun setSensitivity(sensitivity: String) {
        this.sensitivity = sensitivity.lowercase(Locale.ROOT)
    }

    override fun start(listener: WakeWordEngine.Listener) {
        if (!isAvailable()) {
            listener.onUnavailable(unavailableReason())
            return
        }
        this.listener = listener
        running = true
        paused = false
        listener.onStatusChanged("Listening offline")
        startVadLoopIfIdle()
    }

    override fun pause() {
        VoiceDebugLog.event("wake_pause", "wasPaused=$paused checkingPhrase=$checkingPhrase hadAudioRecord=${audioRecord != null} vadAlive=${vadThread?.isAlive == true} hadPhraseRec=${phraseRecognizer != null}")
        paused = true
        stopVadLoop()
        main.post { destroyPhraseRecognizer("pause_main_post") }
        VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.WAKE_WORD)
        listener?.onStatusChanged("Paused")
    }

    override fun resume() {
        if (!running) return
        VoiceDebugLog.event("wake_resume", "checkingPhrase=$checkingPhrase")
        paused = false
        if (!checkingPhrase) {
            listener?.onStatusChanged("Listening offline")
            startVadLoopIfIdle()
        }
    }

    override fun stop() {
        VoiceDebugLog.event("wake_stop", "hadAudioRecord=${audioRecord != null} vadAlive=${vadThread?.isAlive == true} hadPhraseRec=${phraseRecognizer != null}")
        running = false
        paused = false
        checkingPhrase = false
        stopVadLoop()
        main.post { destroyPhraseRecognizer("stop_main_post") }
        VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.WAKE_WORD)
        listener = null
    }

    private fun vadThreshold(): Float = when (sensitivity) {
        AgentConfig.SENSITIVITY_LOW -> AgentConstants.WAKE_VAD_LOW
        AgentConfig.SENSITIVITY_HIGH -> AgentConstants.WAKE_VAD_HIGH
        else -> AgentConstants.WAKE_VAD_MEDIUM
    }

    private fun minConfidence(): Float = when (sensitivity) {
        AgentConfig.SENSITIVITY_LOW -> 0.55f
        AgentConfig.SENSITIVITY_HIGH -> 0.2f
        else -> 0.35f
    }

    @SuppressLint("MissingPermission")
    private fun startVadLoopIfIdle() {
        if (!running || paused || checkingPhrase || vadThread?.isAlive == true) return
        vadThread = thread(start = true, isDaemon = true, name = "prnv-wake-vad") {
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                main.post { listener?.onUnavailable("Microphone audio format not supported.") }
                return@thread
            }
            val bufferSize = maxOf(minBuf, sampleRate / 10 * 2) // ~100 ms chunks
            val pcmBytes = ByteArray(bufferSize)

            while (running && !paused && !checkingPhrase) {
                if (VoiceStateMachine.isInPhoneCall() ||
                    VoiceStateMachine.isSpeechGuardActive() ||
                    !VoiceStateMachine.acquireMic(VoiceStateMachine.MicOwner.WAKE_WORD)
                ) {
                    sleepQuietly(350L)
                    continue
                }

                val recorder = try {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize
                    )
                } catch (e: RuntimeException) {
                    VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.WAKE_WORD)
                    Log.i(AgentConstants.LOG_TAG, "wake_vad_open_err: ${e.javaClass.simpleName}")
                    sleepQuietly(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(AgentConstants.SPEECH_RETRY_BACKOFF_MAX_MS)
                    continue
                }

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.WAKE_WORD)
                    sleepQuietly(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(AgentConstants.SPEECH_RETRY_BACKOFF_MAX_MS)
                    continue
                }

                audioRecord = recorder
                backoffMs = AgentConstants.SPEECH_RETRY_BACKOFF_MIN_MS
                var consecutiveLoudChunks = 0

                try {
                    recorder.startRecording()
                    VoiceDebugLog.event("wake_vad_started", "recState=${recorder.recordingState}")
                    while (running && !paused && !checkingPhrase &&
                        !VoiceStateMachine.isInPhoneCall() &&
                        !VoiceStateMachine.isSpeechGuardActive()
                    ) {
                        val read = recorder.read(pcmBytes, 0, pcmBytes.size)
                        if (read <= 1) {
                            sleepQuietly(40L)
                            continue
                        }
                        val rms = computeRms(pcmBytes, read)
                        listener?.onAudioLevel(rms)
                        val bands = spectrum.add(if (read == pcmBytes.size) pcmBytes else pcmBytes.copyOf(read))
                        if (bands != null) listener?.onSpectrumBands(bands)

                        val now = System.currentTimeMillis()
                        val cooledDown = now - lastTriggerMs >= AgentConstants.WAKE_COOLDOWN_MS
                        if (rms >= vadThreshold() && cooledDown) {
                            consecutiveLoudChunks++
                            if (consecutiveLoudChunks >= 2) {
                                // Release AudioRecord BEFORE opening on-device SpeechRecognizer.
                                VoiceDebugLog.event("wake_vad_trigger", "rms=${"%.3f".format(rms)} thresh=${vadThreshold()}")
                                break
                            }
                        } else {
                            consecutiveLoudChunks = 0
                        }
                    }
                } catch (e: RuntimeException) {
                    Log.i(AgentConstants.LOG_TAG, "wake_vad_read_err: ${e.javaClass.simpleName}")
                    VoiceDebugLog.event("wake_vad_read_err", e.javaClass.simpleName)
                } finally {
                    val stopOk = runCatching { recorder.stop() }.isSuccess
                    val releaseOk = runCatching { recorder.release() }.isSuccess
                    if (audioRecord === recorder) audioRecord = null
                    VoiceDebugLog.event("wake_vad_released", "stopOk=$stopOk releaseOk=$releaseOk consecutiveLoud=$consecutiveLoudChunks paused=$paused running=$running")
                    VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.WAKE_WORD)
                }

                if (consecutiveLoudChunks >= 2 && running && !paused && !checkingPhrase) {
                    checkingPhrase = true
                    main.post { runOnDevicePhraseCheck() }
                    return@thread
                }
            }
        }
    }

    private fun runOnDevicePhraseCheck() {
        if (!running || paused || VoiceStateMachine.isInPhoneCall() || VoiceStateMachine.isSpeechGuardActive()) {
            checkingPhrase = false
            startVadLoopIfIdle()
            return
        }
        if (!VoiceStateMachine.acquireMic(VoiceStateMachine.MicOwner.WAKE_WORD)) {
            checkingPhrase = false
            main.postDelayed({ startVadLoopIfIdle() }, 400L)
            return
        }
        destroyPhraseRecognizer("before_phrase_check")
        val rec = try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context.applicationContext)
        } catch (e: RuntimeException) {
            Log.i(AgentConstants.LOG_TAG, "wake_on_device_create_err: ${e.javaClass.simpleName}")
            VoiceDebugLog.event("wake_phrase_create_err", e.javaClass.simpleName)
            checkingPhrase = false
            VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.WAKE_WORD)
            listener?.onUnavailable(unavailableReason())
            return
        }
        phraseRecognizer = rec
        VoiceDebugLog.event("wake_phrase_start", "minConf=${minConfidence()}")

        val timeoutGuard = Runnable {
            if (checkingPhrase) {
                finishPhraseCheck(detectedConfidence = 0f, retryDelayMs = 200L)
            }
        }
        main.postDelayed(timeoutGuard, 3_200L)

        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) {
                listener?.onAudioLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                main.removeCallbacks(timeoutGuard)
                Log.i(AgentConstants.LOG_TAG, "wake_sr_err code=$error")
                VoiceDebugLog.event("wake_phrase_err", "code=$error name=${VoiceController.errorCodeName(error)}")
                val delayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                    backoffMs.also {
                        backoffMs = (backoffMs * 2).coerceAtMost(AgentConstants.SPEECH_RETRY_BACKOFF_MAX_MS)
                    }
                } else 250L
                finishPhraseCheck(detectedConfidence = 0f, retryDelayMs = delayMs)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val matched = partials.firstOrNull { matchesWakeWord(it) }
                if (matched != null) {
                    VoiceDebugLog.setWakeMatch("$matched (0.70)")
                    VoiceDebugLog.event("wake_phrase_partial_hit", "text=\"$matched\" conf=0.70")
                    main.removeCallbacks(timeoutGuard)
                    finishPhraseCheck(detectedConfidence = 0.7f, retryDelayMs = AgentConstants.WAKE_COOLDOWN_MS)
                }
            }

            override fun onResults(results: Bundle?) {
                main.removeCallbacks(timeoutGuard)
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                var bestConfidence = 0f
                var matchedText = ""
                for ((i, text) in matches.withIndex()) {
                    if (matchesWakeWord(text)) {
                        val score = scores?.getOrNull(i) ?: 0.7f
                        if (score > bestConfidence) {
                            bestConfidence = score
                            matchedText = text
                        }
                    }
                }
                val accepted = bestConfidence >= minConfidence()
                VoiceDebugLog.event("wake_phrase_results", "count=${matches.size} hit=\"$matchedText\" conf=$bestConfidence accepted=$accepted")
                if (accepted) VoiceDebugLog.setWakeMatch("$matchedText (${"%.2f".format(bestConfidence)})")
                finishPhraseCheck(
                    detectedConfidence = if (accepted) bestConfidence else 0f,
                    retryDelayMs = if (accepted) AgentConstants.WAKE_COOLDOWN_MS else 250L
                )
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
        }
        try {
            rec.startListening(intent)
        } catch (_: RuntimeException) {
            main.removeCallbacks(timeoutGuard)
            finishPhraseCheck(detectedConfidence = 0f, retryDelayMs = 600L)
        }
    }

    private fun finishPhraseCheck(detectedConfidence: Float, retryDelayMs: Long) {
        destroyPhraseRecognizer("finish_phrase_check")
        VoiceStateMachine.releaseMic(VoiceStateMachine.MicOwner.WAKE_WORD)
        checkingPhrase = false

        val now = System.currentTimeMillis()
        if (detectedConfidence > 0f && now - lastTriggerMs >= AgentConstants.WAKE_COOLDOWN_MS) {
            lastTriggerMs = now
            Log.i(AgentConstants.LOG_TAG, "wake_detected")
            VoiceDebugLog.event("wake_detected", "conf=$detectedConfidence")
            listener?.onWakeDetected(detectedConfidence)
            // Stay paused while live command session takes over; WakeWordService resumes it after session ends.
            return
        }
        if (running && !paused) {
            main.postDelayed({ startVadLoopIfIdle() }, retryDelayMs)
        }
    }

    private fun destroyPhraseRecognizer(caller: String = "unspecified") {
        val old = phraseRecognizer
        phraseRecognizer = null
        if (old != null) {
            val cancelOk = runCatching { old.cancel() }.isSuccess
            val destroyOk = runCatching { old.destroy() }.isSuccess
            VoiceDebugLog.event("wake_phrase_destroy", "caller=$caller cancelOk=$cancelOk destroyOk=$destroyOk")
        }
    }

    private fun stopVadLoop() {
        val hadRec = audioRecord != null
        val threadAliveBefore = vadThread?.isAlive == true
        var stopOk: Boolean? = null
        var releaseOk: Boolean? = null
        audioRecord?.let { rec ->
            stopOk = runCatching { rec.stop() }.isSuccess
            releaseOk = runCatching { rec.release() }.isSuccess
        }
        audioRecord = null
        vadThread?.interrupt()
        vadThread = null
        VoiceDebugLog.event("wake_vad_stop_call", "hadRec=$hadRec stopOk=$stopOk releaseOk=$releaseOk threadAliveBefore=$threadAliveBefore")
    }

    private fun computeRms(pcm: ByteArray, length: Int): Float {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < length) {
            val sample = ((pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)).toShort() / 32768.0
            sum += sample * sample
            count++
            i += 2
        }
        if (count == 0) return 0f
        return sqrt(sum / count).toFloat().coerceIn(0f, 1f)
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        private val wakeVariants = Regex(
            pattern = """\b(anisha|aneesha|anisa|anicha|anisha\.?|hey\s+anisha|ok\s+anisha)\b""",
            option = RegexOption.IGNORE_CASE
        )

        fun matchesWakeWord(raw: String): Boolean = wakeVariants.containsMatchIn(raw.trim())
    }
}
