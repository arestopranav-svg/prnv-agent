package com.prnv.agent.core

/**
 * Pluggable offline wake-word detector interface.
 * Default implementation uses Android API 33+ on-device SpeechRecognizer gated by an AudioRecord VAD.
 * A dedicated KWS library (such as sherpa-onnx) can implement this later without changing callers.
 */
internal interface WakeWordEngine {
    interface Listener {
        fun onWakeDetected(confidence: Float)
        fun onAudioLevel(level: Float)
        fun onSpectrumBands(bands: DoubleArray)
        fun onStatusChanged(status: String)
        fun onUnavailable(reason: String)
    }

    fun isAvailable(): Boolean
    fun unavailableReason(): String
    fun setSensitivity(sensitivity: String)
    fun start(listener: Listener)
    fun pause()
    fun resume()
    fun stop()
}
