package com.prnv.agent

import android.content.Context

/** App-private storage for the user's Gemini API key, model name, and last command. */
class AgentConfig(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "").orEmpty().trim()
        set(value) {
            prefs.edit().putString(KEY_API_KEY, value.trim()).apply()
        }

    var model: String
        get() = prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().trim().ifEmpty { DEFAULT_MODEL }
        set(value) {
            val cleaned = value.trim().ifEmpty { DEFAULT_MODEL }
            prefs.edit().putString(KEY_MODEL, cleaned).apply()
        }

    var groqApiKey: String
        get() = prefs.getString(KEY_GROQ_API_KEY, "").orEmpty().trim()
        set(value) {
            prefs.edit().putString(KEY_GROQ_API_KEY, value.trim()).apply()
        }

    var groqModel: String
        get() = prefs.getString(KEY_GROQ_MODEL, DEFAULT_GROQ_MODEL).orEmpty().trim().ifEmpty { DEFAULT_GROQ_MODEL }
        set(value) {
            val cleaned = value.trim().ifEmpty { DEFAULT_GROQ_MODEL }
            prefs.edit().putString(KEY_GROQ_MODEL, cleaned).apply()
        }

    var openRouterApiKey: String
        get() = prefs.getString(KEY_OPENROUTER_API_KEY, "").orEmpty().trim()
        set(value) {
            prefs.edit().putString(KEY_OPENROUTER_API_KEY, value.trim()).apply()
        }

    var openRouterModel: String
        get() = prefs.getString(KEY_OPENROUTER_MODEL, DEFAULT_OPENROUTER_MODEL).orEmpty().trim().ifEmpty { DEFAULT_OPENROUTER_MODEL }
        set(value) {
            val cleaned = value.trim().ifEmpty { DEFAULT_OPENROUTER_MODEL }
            prefs.edit().putString(KEY_OPENROUTER_MODEL, cleaned).apply()
        }

    fun hasAnyApiKey(): Boolean =
        apiKey.isNotEmpty() || groqApiKey.isNotEmpty() || openRouterApiKey.isNotEmpty()

    var lastCommand: String
        get() = prefs.getString(KEY_LAST_COMMAND, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_LAST_COMMAND, value).apply()
        }

    var overlayEdgeSide: Int
        get() = if (prefs.getInt(KEY_OVERLAY_EDGE_SIDE, 1) < 0) -1 else 1
        set(value) {
            prefs.edit().putInt(KEY_OVERLAY_EDGE_SIDE, if (value < 0) -1 else 1).apply()
        }

    var overlayYFraction: Float
        get() = prefs.getFloat(KEY_OVERLAY_Y_FRACTION, 0.45f).coerceIn(0.12f, 0.85f)
        set(value) {
            prefs.edit().putFloat(KEY_OVERLAY_Y_FRACTION, value.coerceIn(0.12f, 0.85f)).apply()
        }

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_WAKE_WORD_ENABLED, value).apply()
        }

    var listenScreenOff: Boolean
        get() = prefs.getBoolean(KEY_LISTEN_SCREEN_OFF, false)
        set(value) {
            prefs.edit().putBoolean(KEY_LISTEN_SCREEN_OFF, value).apply()
        }

    var startOnBoot: Boolean
        get() = prefs.getBoolean(KEY_START_ON_BOOT, false)
        set(value) {
            prefs.edit().putBoolean(KEY_START_ON_BOOT, value).apply()
        }

    var voiceQuestionsEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_QUESTIONS_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_VOICE_QUESTIONS_ENABLED, value).apply()
        }

    /** BCP-47 tag: en-IN (default), hi-IN, or as-IN. */
    var recognitionLanguage: String
        get() = prefs.getString(KEY_RECOGNITION_LANGUAGE, DEFAULT_LANG).orEmpty().ifBlank { DEFAULT_LANG }
        set(value) {
            val cleaned = value.trim().ifEmpty { DEFAULT_LANG }
            prefs.edit().putString(KEY_RECOGNITION_LANGUAGE, cleaned).apply()
        }

    var ttsVoiceName: String
        get() = prefs.getString(KEY_TTS_VOICE_NAME, "").orEmpty().trim()
        set(value) {
            prefs.edit().putString(KEY_TTS_VOICE_NAME, value.trim()).apply()
        }

    /** low, medium (default), or high. */
    var wakeSensitivity: String
        get() = prefs.getString(KEY_WAKE_SENSITIVITY, SENSITIVITY_MEDIUM).orEmpty().ifBlank { SENSITIVITY_MEDIUM }
        set(value) {
            val clean = value.lowercase().takeIf { it in setOf(SENSITIVITY_LOW, SENSITIVITY_MEDIUM, SENSITIVITY_HIGH) }
                ?: SENSITIVITY_MEDIUM
            prefs.edit().putString(KEY_WAKE_SENSITIVITY, clean).apply()
        }

    fun clearApiKey() {
        prefs.edit().remove(KEY_API_KEY).apply()
    }

    fun clearGroqApiKey() {
        prefs.edit().remove(KEY_GROQ_API_KEY).apply()
    }

    fun clearOpenRouterApiKey() {
        prefs.edit().remove(KEY_OPENROUTER_API_KEY).apply()
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        const val DEFAULT_GROQ_MODEL = "qwen/qwen3.8-27b"
        const val DEFAULT_OPENROUTER_MODEL = "nvidia/nemotron-3.5-super-vl:free"
        const val DEFAULT_LANG = "en-IN"
        const val LANG_HINDI = "hi-IN"
        const val LANG_ASSAMESE = "as-IN"
        const val SENSITIVITY_LOW = "low"
        const val SENSITIVITY_MEDIUM = "medium"
        const val SENSITIVITY_HIGH = "high"

        private const val PREFS_NAME = "agent_config"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val KEY_GROQ_MODEL = "groq_model"
        private const val KEY_OPENROUTER_API_KEY = "openrouter_api_key"
        private const val KEY_OPENROUTER_MODEL = "openrouter_model"
        private const val KEY_LAST_COMMAND = "last_command"
        private const val KEY_OVERLAY_EDGE_SIDE = "overlay_edge_side"
        private const val KEY_OVERLAY_Y_FRACTION = "overlay_y_fraction"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_LISTEN_SCREEN_OFF = "listen_screen_off"
        private const val KEY_START_ON_BOOT = "start_on_boot"
        private const val KEY_VOICE_QUESTIONS_ENABLED = "voice_questions_enabled"
        private const val KEY_RECOGNITION_LANGUAGE = "recognition_language"
        private const val KEY_TTS_VOICE_NAME = "tts_voice_name"
        private const val KEY_WAKE_SENSITIVITY = "wake_sensitivity"
    }
}
