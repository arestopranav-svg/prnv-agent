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

    fun clearApiKey() {
        prefs.edit().remove(KEY_API_KEY).apply()
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        private const val PREFS_NAME = "agent_config"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model"
        private const val KEY_LAST_COMMAND = "last_command"
        private const val KEY_OVERLAY_EDGE_SIDE = "overlay_edge_side"
        private const val KEY_OVERLAY_Y_FRACTION = "overlay_y_fraction"
    }
}
