package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.ProgressState
import dev.welles.moviestick.data.db.ProgressEntity
import dev.welles.moviestick.data.progress.ProgressRules
import dev.welles.moviestick.data.stick.ItemMetadata
import dev.welles.moviestick.data.stick.StickContent
import dev.welles.moviestick.data.stick.StickItem
import dev.welles.moviestick.data.stick.StickTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressRulesTest {
    private val now = 1_800_000_000_000L

    private fun state(position: Long, played: Boolean, updatedAt: Long = now - 1000, marked: Boolean = false) =
        ProgressEntity("u", "i", position, played, updatedAt, marked, dirty = false, revision = 3)

    @Test
    fun onlyOpenedTitlesGetNoState() {
        assertNull(ProgressRules.watched(null, "u", "i", positionSeconds = 12, durationSeconds = 6000, now = now))
    }

    @Test
    fun aPositionIsStoredAndMarkedForSending() {
        val saved = ProgressRules.watched(null, "u", "i", 600, 6000, now)!!
        assertEquals(600, saved.positionSeconds)
        assertFalse(saved.played)
        assertTrue(saved.dirty)
        assertEquals(now, saved.updatedAt)
    }

    @Test
    fun ninetyPercentCountsAsWatchedWithPositionZero() {
        val saved = ProgressRules.watched(state(3000, false), "u", "i", 5400, 6000, now)!!
        assertTrue(saved.played)
        assertEquals(0, saved.positionSeconds)
        assertEquals(4, saved.revision)
    }

    @Test
    fun rewatchingKeepsWatchedAndGetsAPosition() {
        val saved = ProgressRules.watched(state(0, true), "u", "i", 900, 6000, now)!!
        assertTrue(saved.played)
        assertEquals(900, saved.positionSeconds)
    }

    @Test
    fun nothingChangesWithoutNews() {
        assertNull(ProgressRules.watched(state(0, true), "u", "i", 5900, 6000, now))
        assertNull(ProgressRules.watched(state(600, false), "u", "i", 600, 6000, now))
        // Rewatching only the first seconds of a watched title.
        assertNull(ProgressRules.watched(state(0, true), "u", "i", 10, 6000, now))
        // "Von vorn" by mistake and left after a few seconds: the saved position stays.
        assertNull(ProgressRules.watched(state(2530, false), "u", "i", 5, 6000, now))
    }

    @Test
    fun aChangeIsAlwaysNewerThanTheStateItReplaces() {
        // The state came from Jellyfin with its time; this device's clock is behind it.
        val saved = ProgressRules.watched(state(600, false, updatedAt = now + 60_000), "u", "i", 700, 6000, now)!!
        assertEquals(now + 60_001, saved.updatedAt)
    }

    @Test
    fun markingUnwatchedIsSentAsSuchUntilTheTitleIsFinished() {
        val marked = ProgressRules.marked(state(0, true), "u", "i", watched = false, now = now)!!
        assertFalse(marked.played)
        assertTrue(marked.markedUnwatched)
        val started = ProgressRules.watched(marked, "u", "i", 600, 6000, now + 1)!!
        assertTrue(started.markedUnwatched)
        val finished = ProgressRules.watched(started, "u", "i", 5800, 6000, now + 2)!!
        assertTrue(finished.played)
        assertFalse(finished.markedUnwatched)
    }

    @Test
    fun markingWatchedClearsThePosition() {
        val marked = ProgressRules.marked(state(600, false), "u", "i", watched = true, now = now)!!
        assertTrue(marked.played)
        assertEquals(0, marked.positionSeconds)
        assertNull(ProgressRules.marked(marked, "u", "i", watched = true, now = now + 1))
    }

    @Test
    fun theServersStateIsTakenWithItsTime() {
        val local = state(600, false).copy(dirty = true, markedUnwatched = true)
        val adopted = ProgressRules.adopted(local, ProgressState("i", 1200, true, "2026-12-22T10:00:00.123+00:00", "jellyfin"), "u")
        assertEquals(1200, adopted.positionSeconds)
        assertTrue(adopted.played)
        assertEquals(ProgressRules.parseTime("2026-12-22T10:00:00.123Z"), adopted.updatedAt)
        assertFalse(adopted.dirty)
        assertFalse(adopted.markedUnwatched)
        assertEquals(local.revision, adopted.revision)
        assertEquals(0, ProgressRules.adopted(null, ProgressState("i", 0, false, null, "jellyfin"), "u").updatedAt)
    }

    @Test
    fun timesKeepTheirMilliseconds() {
        val millis = 1_766_397_600_123L
        assertEquals(millis, ProgressRules.parseTime(ProgressRules.formatTime(millis)))
    }

    private fun movie(id: String) = StickTitle(StickItem(item = ItemMetadata(id, "movie", id, runtimeSeconds = 6000.0)), "v", null, "m", 1)
    private fun episode(id: String, season: Int, number: Int) = StickTitle(
        StickItem(item = ItemMetadata(id, "episode", id, runtimeSeconds = 2700.0, seriesId = "s", seasonNumber = season, episodeNumber = number)),
        "v", null, "m", 1,
    )

    private fun progress(id: String, position: Long, played: Boolean, at: Long) = id to ProgressEntity("u", id, position, played, at)

    @Test
    fun continueWatchingShowsStartedTitlesAndTheNextEpisode() {
        val content = StickContent(
            "stick",
            titles = listOf(movie("m1"), movie("m2"), movie("m3"), episode("e1", 1, 1), episode("e2", 1, 2), episode("e3", 2, 1)),
        )
        val progress = mapOf(
            progress("m1", 600, false, 10),
            progress("m2", 0, true, 30),
            progress("m3", 300, true, 5),
            progress("e1", 0, true, 20),
        )
        // m2 is finished; e1 was finished last in its series, so e2 comes next; a rewatched m3 has a position.
        assertEquals(listOf("e2", "m1", "m3"), ProgressRules.continueWatching(content, progress).map { it.id })
    }

    @Test
    fun aSeriesShowsOnlyItsLatestEpisode() {
        val content = StickContent("stick", titles = listOf(episode("e1", 1, 1), episode("e2", 1, 2), episode("e3", 1, 3)))
        val progress = mapOf(progress("e1", 100, false, 10), progress("e2", 0, true, 20), progress("e3", 0, true, 30))
        // The last episode is finished and there is no next one: nothing for this series.
        assertEquals(emptyList<String>(), ProgressRules.continueWatching(content, progress).map { it.id })
        val started = progress + progress("e2", 400, true, 40)
        assertEquals(listOf("e2"), ProgressRules.continueWatching(content, started).map { it.id })
    }

    @Test
    fun anEpisodeMarkedUnwatchedDoesNotHideTheSeries() {
        val content = StickContent("stick", titles = listOf(episode("e1", 1, 1), episode("e2", 1, 2), episode("e3", 1, 3)))
        val progress = mapOf(progress("e2", 900, false, 10), progress("e3", 0, false, 20))
        assertEquals(listOf("e2"), ProgressRules.continueWatching(content, progress).map { it.id })
    }

    @Test
    fun specialsAreNotPartOfTheChain() {
        val content = StickContent("stick", titles = listOf(episode("x1", 0, 1), episode("e1", 1, 1), episode("e2", 1, 2)))
        assertNull(ProgressRules.nextEpisode(content, content.titles[0]))
        assertEquals("e2", ProgressRules.nextEpisode(content, content.titles[1])?.id)
        // A watched special does not offer S01E01.
        assertEquals(emptyList<String>(), ProgressRules.continueWatching(content, mapOf(progress("x1", 0, true, 10))).map { it.id })
    }

    private val minute = 60_000L
    private val film = 100 * minute

    @Test
    fun aJumpIntoTheLastTenthIsNoWatched() {
        val jumped = ProgressRules.jumpedTo(50 * minute, 97 * minute, film, null)
        assertEquals(97 * minute, jumped)
        assertTrue(ProgressRules.holdBack(97 * minute + 5_000, film, jumped, ended = false))
        // Played on a minute from there, or the real end: watched.
        assertFalse(ProgressRules.holdBack(98 * minute + 1_000, film, jumped, ended = false))
        assertFalse(ProgressRules.holdBack(97 * minute + 5_000, film, jumped, ended = true))
    }

    @Test
    fun furtherJumpsCountFromTheNewPlaceAndAJumpBackEndsTheRule() {
        val jumped = ProgressRules.jumpedTo(50 * minute, 97 * minute, film, null)
        // Corrected by 10 s back, still in the last tenth: still held back.
        val corrected = ProgressRules.jumpedTo(97 * minute, 97 * minute - 10_000, film, jumped)
        assertEquals(97 * minute - 10_000, corrected)
        assertTrue(ProgressRules.holdBack(97 * minute, film, corrected, ended = false))
        assertNull(ProgressRules.jumpedTo(97 * minute, 40 * minute, film, corrected))
        // Playing into the last tenth and jumping within it: no rule.
        assertNull(ProgressRules.jumpedTo(92 * minute, 93 * minute, film, null))
        assertFalse(ProgressRules.holdBack(95 * minute, film, null, ended = false))
    }

    @Test
    fun aJumpStopsBeforeTheEnd() {
        assertEquals(film - 5_000, ProgressRules.seekTarget(film, 40 * minute, film))
        // Already closer to the end: it stays where it is.
        assertEquals(film - 2_000, ProgressRules.seekTarget(film + 8_000, film - 2_000, film))
        assertEquals(0, ProgressRules.seekTarget(-5_000, 3_000, film))
        assertEquals(12_000, ProgressRules.seekTarget(12_000, 2_000, null))
    }

    @Test
    fun theNextEpisodeCrossesSeasons() {
        val content = StickContent("stick", titles = listOf(episode("e3", 2, 1), episode("e1", 1, 1), episode("e2", 1, 2)))
        assertEquals("e3", ProgressRules.nextEpisode(content, content.titles[2])?.id)
        assertNull(ProgressRules.nextEpisode(content, content.titles[0]))
        assertNull(ProgressRules.nextEpisode(content, movie("m")))
    }

    @Test
    fun watchedOnStickLeavesTitlesBeingWatchedAgain() {
        val content = StickContent("stick", titles = listOf(movie("m1"), movie("m2"), movie("m3"), episode("e1", 1, 1)))
        val progress = mapOf(
            progress("m1", 0, true, 10),
            progress("m2", 300, true, 10),
            progress("m3", 300, false, 10),
            progress("e1", 0, true, 10),
        )
        assertEquals(listOf("e1", "m1"), ProgressRules.watchedOnStick(content, progress).map { it.id })
    }
}
