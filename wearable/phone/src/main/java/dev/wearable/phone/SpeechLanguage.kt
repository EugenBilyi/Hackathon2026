package dev.wearable.phone

import android.content.Context

/**
 * Spoken-language hint sent with each upload (`X-Speech-Language`). Whisper's own detection
 * confuses Slovak with Ukrainian for some speakers, so the user can pin the language.
 * The setting applies to sessions at upload time; `null` lets the server detect it.
 */
internal class SpeechLanguageStore(context: Context) {
    private val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun get(): String? = preferences.getString(KEY, null)?.takeIf { it in CODES }

    fun set(code: String?) {
        require(code == null || code in CODES)
        check(preferences.edit().apply { if (code == null) remove(KEY) else putString(KEY, code) }.commit())
    }

    companion object {
        private const val KEY = "speech_language"

        /** Order matches the language picker after the "Auto" entry. */
        val CODES = listOf("en", "uk", "ru", "sk")
    }
}
