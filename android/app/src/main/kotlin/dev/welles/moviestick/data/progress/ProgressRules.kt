package dev.welles.moviestick.data.progress

import dev.welles.moviestick.data.api.ProgressState
import dev.welles.moviestick.data.db.ProgressEntity
import dev.welles.moviestick.data.stick.StickContent
import dev.welles.moviestick.data.stick.StickTitle
import java.time.Instant
import java.time.OffsetDateTime

/** The rules for position and "watched" (spec 3.5), without storage, so they can be tested alone. */
object ProgressRules {
    /** From here on a title counts as watched, as in Jellyfin. */
    const val WATCHED_FRACTION = 0.9

    /** Less is "only opened": no state of its own (spec 3.5), and a rewatch stays at the start. */
    const val MIN_POSITION_SECONDS = 30L

    /** Older times come from a reset clock; the server ignores them, so they are not sent. */
    const val EARLIEST_MILLIS = 1_577_836_800_000L // 2020-01-01T00:00:00Z

    private val jellyfinId = Regex("[0-9a-f]{32}")

    fun isJellyfinId(id: String) = jellyfinId.matches(id)

    /** The state after watching up to [positionSeconds], or null if nothing changes (or a title was only opened). */
    fun watched(
        old: ProgressEntity?,
        accountId: String,
        itemId: String,
        positionSeconds: Long,
        durationSeconds: Long,
        now: Long,
    ): ProgressEntity? {
        val finished = durationSeconds > 0 && positionSeconds >= durationSeconds * WATCHED_FRACTION
        val position = if (finished || positionSeconds < MIN_POSITION_SECONDS) 0 else positionSeconds
        val played = finished || old?.played == true
        // Finishing a title ends an "unwatched" mark: it counts as watched again.
        val marked = !finished && old?.markedUnwatched == true
        // Only opened (also "Von vorn" left after a few seconds): the state stays as it was.
        if (!finished && position == 0L && (old == null || old.positionSeconds > 0)) return null
        return change(old, accountId, itemId, position, played, marked, now)
    }

    /** "Als gesehen/ungesehen markieren": position 0; unwatched only this way (spec 3.5). */
    fun marked(old: ProgressEntity?, accountId: String, itemId: String, watched: Boolean, now: Long): ProgressEntity? =
        change(old, accountId, itemId, position = 0, played = watched, marked = !watched, now = now)

    private fun change(
        old: ProgressEntity?,
        accountId: String,
        itemId: String,
        position: Long,
        played: Boolean,
        marked: Boolean,
        now: Long,
    ): ProgressEntity? {
        if (old != null && old.positionSeconds == position && old.played == played && old.markedUnwatched == marked) return null
        return ProgressEntity(
            accountId = accountId,
            itemId = itemId,
            positionSeconds = position,
            played = played,
            // Always after the state it replaces: one taken from Jellyfin has Jellyfin's time, and a device clock
            // behind it must not make the change lose against it.
            updatedAt = maxOf(now, (old?.updatedAt ?: 0) + 1),
            markedUnwatched = marked,
            dirty = true,
            revision = (old?.revision ?: 0) + 1,
        )
    }

    /** The server's answer as the state here: what holds now, with Jellyfin's time (0 without one), synced. */
    fun adopted(local: ProgressEntity?, state: ProgressState, accountId: String) = ProgressEntity(
        accountId = accountId,
        itemId = state.itemId,
        positionSeconds = state.positionSeconds.coerceAtLeast(0),
        played = state.played,
        updatedAt = state.updatedAt?.let(::parseTime) ?: 0,
        markedUnwatched = false,
        dirty = false,
        revision = local?.revision ?: 0,
    )

    fun formatTime(millis: Long): String = Instant.ofEpochMilli(millis).toString()

    fun parseTime(value: String): Long? = runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()

    /** A title that has a position to resume from. */
    fun inProgress(progress: ProgressEntity?) = progress != null && progress.positionSeconds > 0

    /** "Weiterschauen" (spec 3.3): started titles on the stick, newest first; per series only its latest episode,
     *  or, when that was finished, the next one on the stick. */
    fun continueWatching(content: StickContent, progress: Map<String, ProgressEntity>, limit: Int = 20): List<StickTitle> {
        val rows = mutableListOf<Pair<StickTitle, Long>>()
        content.movies.forEach { movie ->
            progress[movie.id]?.takeIf(::inProgress)?.let { rows += movie to it.updatedAt }
        }
        content.titles.mapNotNull { it.item.item.seriesId }.distinct().forEach { seriesId ->
            val episodes = content.episodes(seriesId)
            // Only episodes started or watched: one just marked unwatched says nothing about where the series stands.
            val latest = episodes.withIndex()
                .mapNotNull { (index, episode) -> progress[episode.id]?.let { Triple(index, episode, it) } }
                .filter { (_, _, state) -> inProgress(state) || state.played }
                .maxByOrNull { it.third.updatedAt } ?: return@forEach
            val (index, episode, state) = latest
            when {
                inProgress(state) -> rows += episode to state.updatedAt
                state.played -> episodes.drop(index + 1).firstOrNull()
                    ?.takeIf { next -> progress[next.id].let { it == null || !it.played || inProgress(it) } }
                    ?.let { rows += it to state.updatedAt }
            }
        }
        return rows.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    /** The episode after [title] on the stick, for "Nächste Folge". */
    fun nextEpisode(content: StickContent, title: StickTitle): StickTitle? {
        val seriesId = title.item.item.seriesId ?: return null
        val episodes = content.episodes(seriesId)
        val index = episodes.indexOfFirst { it.id == title.id }
        return if (index < 0) null else episodes.getOrNull(index + 1)
    }
}
