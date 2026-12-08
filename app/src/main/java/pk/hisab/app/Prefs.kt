package pk.hisab.app

import android.content.Context

object Prefs {
    const val DEFAULT_NAME = "اشفاق میمن"

    private fun p(c: Context) = c.getSharedPreferences("hisab", Context.MODE_PRIVATE)

    fun apiKey(c: Context): String = p(c).getString("key", "") ?: ""
    fun elevenKey(c: Context): String = p(c).getString("eleven_key", "") ?: ""
    fun name(c: Context): String = (p(c).getString("name", DEFAULT_NAME) ?: DEFAULT_NAME).ifBlank { DEFAULT_NAME }
    fun lastOpened(c: Context): Long = p(c).getLong("last_opened", 0L)

    fun setLastOpened(c: Context, time: Long) {
        p(c).edit().putLong("last_opened", time).apply()
    }

    fun save(c: Context, key: String, name: String, elevenKey: String) {
        p(c).edit().putString("key", key.trim()).putString("name", name.trim())
            .putString("eleven_key", elevenKey.trim()).apply()
    }
}
