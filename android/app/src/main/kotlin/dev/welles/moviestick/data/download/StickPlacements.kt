package dev.welles.moviestick.data.download

import android.content.Context

/** Onto which stick (by its id) this device put each downloaded job, so only titles missing from that stick count
 *  as removed, not those on another stick after "Stick wechseln". */
interface Placements {
    fun stickOf(jobId: String): String?
    fun put(jobId: String, stickId: String)
    /** Forgets jobs the server no longer lists. */
    fun retain(jobIds: Set<String>)
}

class StickPlacements(context: Context) : Placements {
    private val prefs = context.getSharedPreferences("placements", Context.MODE_PRIVATE)

    override fun stickOf(jobId: String): String? = prefs.getString(jobId, null)

    override fun put(jobId: String, stickId: String) = prefs.edit().putString(jobId, stickId).apply()

    override fun retain(jobIds: Set<String>) {
        val gone = prefs.all.keys - jobIds
        if (gone.isNotEmpty()) prefs.edit().apply { gone.forEach { remove(it) } }.apply()
    }
}
