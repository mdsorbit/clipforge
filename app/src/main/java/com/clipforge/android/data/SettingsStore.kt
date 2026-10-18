package com.clipforge.android.data

import android.content.Context

/**
 * App settings backed by private SharedPreferences.
 *
 * Currently holds the optional Gemini API key the user pastes themselves
 * (used for AI virality scoring). The key never leaves the device except
 * in the user's own scoring requests to Google's API.
 */
object SettingsStore {
    private const val PREFS = "clipforge_prefs"
    private const val KEY_GEMINI = "gemini_api_key"

    fun getGeminiKey(context: Context): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI, null)
            ?.trim()
            ?.ifEmpty { null }
    }

    fun setGeminiKey(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GEMINI, key.trim())
            .apply()
    }

    /** Delete the saved key (the "Remove" option). */
    fun clearGeminiKey(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_GEMINI)
            .apply()
    }

    /** True when a key is currently saved on the device. */
    fun hasGeminiKey(context: Context): Boolean = getGeminiKey(context) != null
}
