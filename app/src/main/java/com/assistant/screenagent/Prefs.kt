package com.assistant.screenagent

import android.content.Context

object Prefs {
    private const val PREF_NAME = "gemini_agent_prefs"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_MODEL = "model"
    private const val KEY_TTS_LANG = "tts_lang"
    private const val KEY_TTS_RATE = "tts_rate"
    private const val KEY_AUTO_SCROLL = "auto_scroll"
    private const val KEY_LAST_COMMAND = "last_command"
    private const val KEY_OVERLAY_VISIBLE = "overlay_visible"

    const val DEFAULT_MODEL = "gemini-3.8-flash"
    const val FALLBACK_MODEL = "gemini-3.5-flash-lite"

    const val LANG_AUTO = "auto"
    const val LANG_URDU = "ur"
    const val LANG_ENGLISH = "en"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getApiKey(context: Context): String {
        return prefs(context).getString(KEY_API_KEY, "")?.trim() ?: ""
    }

    fun getModel(context: Context): String {
        val model = prefs(context).getString(KEY_MODEL, DEFAULT_MODEL)?.trim() ?: DEFAULT_MODEL
        return model.ifEmpty { DEFAULT_MODEL }
    }

    fun save(context: Context, apiKey: String, model: String) {
        prefs(context).edit()
            .putString(KEY_API_KEY, apiKey.trim())
            .putString(KEY_MODEL, model.trim().ifEmpty { DEFAULT_MODEL })
            .apply()
    }

    fun getTtsLanguage(context: Context): String {
        return prefs(context).getString(KEY_TTS_LANG, LANG_AUTO) ?: LANG_AUTO
    }

    fun setTtsLanguage(context: Context, lang: String) {
        prefs(context).edit().putString(KEY_TTS_LANG, lang).apply()
    }

    fun getTtsRate(context: Context): Float {
        return prefs(context).getFloat(KEY_TTS_RATE, 1.0f).coerceIn(0.6f, 1.8f)
    }

    fun setTtsRate(context: Context, rate: Float) {
        prefs(context).edit().putFloat(KEY_TTS_RATE, rate.coerceIn(0.6f, 1.8f)).apply()
    }

    fun isAutoScrollEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_AUTO_SCROLL, true)
    }

    fun setAutoScrollEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SCROLL, enabled).apply()
    }

    fun getLastCommand(context: Context): String {
        return prefs(context).getString(KEY_LAST_COMMAND, "") ?: ""
    }

    fun setLastCommand(context: Context, command: String) {
        prefs(context).edit().putString(KEY_LAST_COMMAND, command.trim()).apply()
    }

    fun isOverlayVisible(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_OVERLAY_VISIBLE, true)
    }

    fun setOverlayVisible(context: Context, visible: Boolean) {
        prefs(context).edit().putBoolean(KEY_OVERLAY_VISIBLE, visible).apply()
    }
}
