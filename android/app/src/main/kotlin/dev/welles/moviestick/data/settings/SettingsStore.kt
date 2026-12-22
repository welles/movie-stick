package dev.welles.moviestick.data.settings

import android.content.Context
import dev.welles.moviestick.data.api.Meta
import dev.welles.moviestick.data.api.ServerApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Quality and languages of this device (spec 6.2), and the server's choices for them (from /api/meta, kept for
 *  showing the settings away from home). */
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _meta = MutableStateFlow(prefs.getString(KEY_META, null)?.let {
        runCatching { ServerApi.JsonFormat.decodeFromString<Meta>(it) }.getOrNull()
    })
    val meta: StateFlow<Meta?> = _meta.asStateFlow()

    private val _quality = MutableStateFlow(prefs.getString(KEY_QUALITY, null))
    /** The chosen quality key, or null for the server's default. */
    val quality: StateFlow<String?> = _quality.asStateFlow()

    private val _languages = MutableStateFlow(prefs.getString(KEY_LANGUAGES, null))
    val languages: StateFlow<String?> = _languages.asStateFlow()

    fun saveMeta(meta: Meta) {
        prefs.edit().putString(KEY_META, ServerApi.JsonFormat.encodeToString(Meta.serializer(), meta)).apply()
        _meta.value = meta
    }

    fun setQuality(key: String) {
        prefs.edit().putString(KEY_QUALITY, key).apply()
        _quality.value = key
    }

    fun setLanguages(key: String) {
        prefs.edit().putString(KEY_LANGUAGES, key).apply()
        _languages.value = key
    }

    /** What a new job uses: the chosen setting if the server still offers it, else its default. */
    fun effectiveQuality(): String = effective(_quality.value, _meta.value?.qualities?.map { it.key to it.default }, DEFAULT_QUALITY)
    fun effectiveLanguages(): String = effective(_languages.value, _meta.value?.languages?.map { it.key to it.default }, DEFAULT_LANGUAGES)

    private fun effective(chosen: String?, offered: List<Pair<String, Boolean>>?, fallback: String): String = when {
        offered.isNullOrEmpty() -> chosen ?: fallback
        chosen != null && offered.any { it.first == chosen } -> chosen
        else -> offered.firstOrNull { it.second }?.first ?: offered.first().first
    }

    private companion object {
        const val KEY_META = "meta"
        const val KEY_QUALITY = "quality"
        const val KEY_LANGUAGES = "languages"
        const val DEFAULT_QUALITY = "medium"
        const val DEFAULT_LANGUAGES = "de"
    }
}
