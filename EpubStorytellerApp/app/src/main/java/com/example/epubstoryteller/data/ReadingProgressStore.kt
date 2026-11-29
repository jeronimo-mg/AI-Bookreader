package com.example.epubstoryteller.data

import android.content.Context
import android.content.SharedPreferences

class ReadingProgressStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("epub_storyteller_prefs", Context.MODE_PRIVATE)

    fun saveBookPosition(bookId: String, paragraphIndex: Int) {
        prefs.edit()
            .putInt("pos_$bookId", paragraphIndex)
            .putLong("updated_$bookId", System.currentTimeMillis())
            .putString("last_opened_book_id", bookId)
            .apply()
    }

    fun getSavedBookPosition(bookId: String): Int {
        return prefs.getInt("pos_$bookId", 0).coerceAtLeast(0)
    }

    fun hasSavedPosition(bookId: String): Boolean {
        return prefs.contains("pos_$bookId")
    }

    fun saveApiKey(apiKey: String) {
        prefs.edit().putString("gemini_api_key", apiKey.trim()).apply()
    }

    fun getApiKey(): String {
        return prefs.getString("gemini_api_key", "") ?: ""
    }

    fun saveVoiceName(voiceName: String) {
        prefs.edit().putString("storyteller_voice_name", voiceName.trim()).apply()
    }

    fun getVoiceName(): String {
        return prefs.getString("storyteller_voice_name", "Sulafat") ?: "Sulafat"
    }

    fun saveLastBookFileName(fileName: String) {
        prefs.edit().putString("last_user_epub_filename", fileName).apply()
    }

    fun getLastBookFileName(): String? {
        return prefs.getString("last_user_epub_filename", null)
    }

    fun saveImageProvider(provider: String) {
        prefs.edit().putString("img_provider", provider).apply()
    }

    fun getImageProvider(): String {
        return prefs.getString("img_provider", "auto") ?: "auto"
    }

    fun saveImageStyle(style: String) {
        prefs.edit().putString("img_style", style).apply()
    }

    fun getImageStyle(): String {
        return prefs.getString(
            "img_style",
            "classical oil painting book illustration, atmospheric lighting, detailed"
        ) ?: "classical oil painting book illustration, atmospheric lighting, detailed"
    }

    fun saveImageAutoMode(enabled: Boolean) {
        prefs.edit().putBoolean("img_auto_mode", enabled).apply()
    }

    fun getImageAutoMode(): Boolean {
        return prefs.getBoolean("img_auto_mode", false)
    }

    fun saveImageAutoInterval(interval: Int) {
        prefs.edit().putInt("img_auto_interval", interval).apply()
    }

    fun getImageAutoInterval(): Int {
        return prefs.getInt("img_auto_interval", -1)
    }

    fun savePollinationsApiKey(key: String) {
        prefs.edit().putString("pollinations_api_key", key.trim()).apply()
    }

    fun getPollinationsApiKey(): String {
        return prefs.getString("pollinations_api_key", "") ?: ""
    }

    fun saveCloudflareAccountId(accountId: String) {
        prefs.edit().putString("cf_account_id", accountId.trim()).apply()
    }

    fun getCloudflareAccountId(): String {
        return prefs.getString("cf_account_id", "") ?: ""
    }

    fun saveCloudflareApiToken(apiToken: String) {
        prefs.edit().putString("cf_api_token", apiToken.trim()).apply()
    }

    fun getCloudflareApiToken(): String {
        return prefs.getString("cf_api_token", "") ?: ""
    }

    fun saveSoundtrackEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("soundtrack_enabled", enabled).apply()
    }

    fun getSoundtrackEnabled(): Boolean {
        return prefs.getBoolean("soundtrack_enabled", false)
    }

    fun saveSoundtrackVolume(volume: Float) {
        prefs.edit().putFloat("soundtrack_volume", volume.coerceIn(0f, 1f)).apply()
    }

    fun getSoundtrackVolume(): Float {
        return prefs.getFloat("soundtrack_volume", 0.22f).coerceIn(0f, 1f)
    }
}
