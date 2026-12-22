package dev.welles.moviestick.data.progress

import android.content.Context

/** An audio track someone chose, recognised by language and title (both from the file). */
data class AudioChoice(val language: String?, val label: String?)

/** The chosen audio track per title, for series per series (spec 6.4). Kept on this device. */
class TrackChoices(context: Context) {
    private val prefs = context.getSharedPreferences("tracks", Context.MODE_PRIVATE)

    fun audio(key: String): AudioChoice? {
        if (!prefs.contains("$key.set")) return null
        return AudioChoice(prefs.getString("$key.language", null), prefs.getString("$key.label", null))
    }

    fun setAudio(key: String, choice: AudioChoice) {
        prefs.edit()
            .putBoolean("$key.set", true)
            .putString("$key.language", choice.language)
            .putString("$key.label", choice.label)
            .apply()
    }
}
