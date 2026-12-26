package com.sara.assistant.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class SaraPreferences(context: Context) {

    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val encryptedPrefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "sara_secure_prefs",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    private val uiPrefs: SharedPreferences =
        context.getSharedPreferences("sara_ui_prefs", Context.MODE_PRIVATE)

    // Strictly ONLY Gemini and ElevenLabs API keys (no other provider keys)
    var geminiApiKey: String
        get() = encryptedPrefs.getString(KEY_GEMINI_API, "") ?: ""
        set(value) = encryptedPrefs.edit().putString(KEY_GEMINI_API, value.trim()).apply()

    var elevenLabsApiKey: String
        get() = encryptedPrefs.getString(KEY_ELEVENLABS_API, "") ?: ""
        set(value) = encryptedPrefs.edit().putString(KEY_ELEVENLABS_API, value.trim()).apply()

    // Gender & Voices
    var gender: String
        get() = uiPrefs.getString(KEY_GENDER, GENDER_FEMALE) ?: GENDER_FEMALE
        set(value) = uiPrefs.edit().putString(KEY_GENDER, value).apply()

    var voiceIdFemale: String
        get() = uiPrefs.getString(KEY_VOICE_FEMALE, DEFAULT_FEMALE_VOICE_ID) ?: DEFAULT_FEMALE_VOICE_ID
        set(value) = uiPrefs.edit().putString(KEY_VOICE_FEMALE, value).apply()

    var voiceIdMale: String
        get() = uiPrefs.getString(KEY_VOICE_MALE, DEFAULT_MALE_VOICE_ID) ?: DEFAULT_MALE_VOICE_ID
        set(value) = uiPrefs.edit().putString(KEY_VOICE_MALE, value).apply()

    val activeVoiceId: String
        get() = if (gender == GENDER_MALE) voiceIdMale else voiceIdFemale

    // Theme & Toggles
    var isDarkTheme: Boolean
        get() = uiPrefs.getBoolean(KEY_DARK_THEME, true)
        set(value) = uiPrefs.edit().putBoolean(KEY_DARK_THEME, value).apply()

    var wakeWordEnabled: Boolean
        get() = uiPrefs.getBoolean(KEY_WAKE_WORD, true)
        set(value) = uiPrefs.edit().putBoolean(KEY_WAKE_WORD, value).apply()

    var autoTuneEnabled: Boolean
        get() = uiPrefs.getBoolean(KEY_AUTO_TUNE, true)
        set(value) = uiPrefs.edit().putBoolean(KEY_AUTO_TUNE, value).apply()

    var assistantName: String
        get() = uiPrefs.getString(KEY_ASSISTANT_NAME, "Sara") ?: "Sara"
        set(value) = uiPrefs.edit().putString(KEY_ASSISTANT_NAME, value).apply()

    fun maskKey(key: String): String {
        if (key.isBlank()) return "Not set"
        if (key.length <= 8) return "••••••••"
        return "${key.take(4)}••••••${key.takeLast(4)}"
    }

    companion object {
        private const val KEY_GEMINI_API = "gemini_api_key"
        private const val KEY_ELEVENLABS_API = "elevenlabs_api_key"
        private const val KEY_GENDER = "gender"
        private const val KEY_VOICE_FEMALE = "voice_id_female"
        private const val KEY_VOICE_MALE = "voice_id_male"
        private const val KEY_DARK_THEME = "dark_theme"
        private const val KEY_WAKE_WORD = "wake_word_enabled"
        private const val KEY_AUTO_TUNE = "auto_tune_enabled"
        private const val KEY_ASSISTANT_NAME = "assistant_name"

        const val GENDER_FEMALE = "female"
        const val GENDER_MALE = "male"

        // Standard ElevenLabs public premade voice IDs (warm/bright female & calm male)
        const val DEFAULT_FEMALE_VOICE_ID = "21m00Tcm4TlvDq8ikWAM" // Rachel (warm/expressive)
        const val DEFAULT_MALE_VOICE_ID = "pNInz6obpgDQGcFmaJgB"   // Adam (calm/clear)
    }
}
