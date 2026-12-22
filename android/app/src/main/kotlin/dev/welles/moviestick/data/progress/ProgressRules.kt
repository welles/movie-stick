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

    // Jumps in the player: a jump into the last tenth (by mistake, to look at the credits) is no "watched" until the
    // title played on a minute from there or reached its end; a jump never reaches the end by itself.

    /** Played this long after a jump into the last tenth, the title counts as watched again. */
    const val SETTLE_MILLIS = 60_000L

    /** A jump stops this far before the end (or where playback already is). */
    const val END_MARGIN_MILLIS = 5_000L

    fun seekTarget(targetMillis: Long, currentMillis: Long, durationMillis: Long?): Long =
        (if (durationMillis == null) targetMillis else minOf(targetMillis, maxOf(durationMillis - END_MARGIN_MILLIS, currentMillis)))
            .coerceAtLeast(0)

    /** Where the last jump into the last tenth landed after a jump from [currentMillis] to [targetMillis]: a jump into
     *  it arms the rule, a jump within it after that counts from the new place, a jump before it ends it. */
    fun jumpedTo(currentMillis: Long, targetMillis: Long, durationMillis: Long, previous: Long?): Long? {
        val limit = durationMillis * WATCHED_FRACTION
        return when {
            targetMillis < limit -> null
            currentMillis < limit || previous != null -> targetMillis
            else -> null
        }
    }

    /** True if a save at [positionMillis] must wait: it would count as watched only because of a jump. */
    fun holdBack(positionMillis: Long, durationMillis: Long, jumpedTo: Long?, ended: Boolean): Boolean =
        !ended && jumpedTo != null && positionMillis - jumpedTo < SETTLE_MILLIS && positionMillis >= durationMillis * WATCHED_FRACTION

    fun formatTime(millis: Long): String = Instant.ofEpochMilli(millis).toString()

    fun parseTime(value: String): Long? = runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()

    /** A title that has a position to resume from. */
    fun inProgress(progress: ProgressEntity?) = progress != null && progress.positionSeconds > 0

    /** "Gesehene löschen" (spec 3.4): watched titles on the stick, not one being watched again (it has a position). */
    fun watchedOnStick(content: StickContent, progress: Map<String, ProgressEntity>): List<StickTitle> =
        content.titles.filter { progress[it.id]?.played == true && !inProgress(progress[it.id]) }
            .sortedWith(compareBy({ it.item.item.seriesName ?: it.item.item.name }, { it.item.item.seasonNumber ?: 0 }, { it.item.item.episodeNumber ?: 0 }))

    /** "Weiterschauen" (spec 3.3): started titles on the stick, newest first; per series only its latest episode,
     *  or, when that was finished, the next one on the stick. */
    fun continueWatching(content: StickContent, progress: Map<String, ProgressEntity>, limit: Int = 20): List<StickTitle> {
        val rows = mutableListOf<Pair<StickTitle, Long>>()
        content.movies.forEach { movie ->
            progress[movie.id]?.takeIf(::inProgress)?.let { rows += movie to it.updatedAt }
        }
        content.titles.mapNotNull { it.item.item.seriesId }.distinct().forEach { seriesId ->
            val episodes = chain(content, seriesId)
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

    /** The episodes that follow each other: without specials (season 0), unless a series has nothing else. */
    private fun chain(content: StickContent, seriesId: String): List<StickTitle> {
        val all = content.episodes(seriesId)
        return all.filter { (it.item.item.seasonNumber ?: 0) != 0 }.ifEmpty { all }
    }

    /** The episode after [title] on the stick, for "Nächste Folge". */
    fun nextEpisode(content: StickContent, title: StickTitle): StickTitle? {
        val seriesId = title.item.item.seriesId ?: return null
        val episodes = chain(content, seriesId)
        val index = episodes.indexOfFirst { it.id == title.id }
        return if (index < 0) null else episodes.getOrNull(index + 1)
    }
}
