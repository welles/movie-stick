package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.download.DownloadPlan
import dev.welles.moviestick.data.stick.IncompleteFile
import dev.welles.moviestick.data.stick.ItemMetadata
import dev.welles.moviestick.data.stick.StickContent
import dev.welles.moviestick.data.stick.StickItem
import dev.welles.moviestick.data.stick.StickTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadPlanTest {
    private val me = "11111111-2222-3333-4444-555555555555"
    private val other = "99999999-2222-3333-4444-555555555555"
    private val day = 24L * 60 * 60 * 1000
    private val now = 100 * day

    private fun job(id: String, item: String, state: String) = JobInfo(id, item, item, "movie", item, state = state)
    private fun title(id: String) = StickTitle(StickItem(item = ItemMetadata(id, "movie", id)), "v", null, "m", 1)

    @Test
    fun downloadedTitlesMissingOnTheStickAreReported() {
        val jobs = listOf(job("1", "a", "downloaded"), job("2", "b", "downloaded"), job("3", "c", "ready"))
        assertEquals(listOf("b"), DownloadPlan.removedItems(jobs, StickContent("s", titles = listOf(title("a")))))
    }

    @Test
    fun ownPartsStayWhileJobsWaitForeignOnesForAWeek() {
        val files = listOf(
            IncompleteFile("own", ".a.mkv.$me.part", me, now),
            IncompleteFile("own-old", ".f.mkv.$me.part", me, now - 8 * day),
            IncompleteFile("foreign-new", ".b.mkv.$other.part", other, now - 2 * day),
            IncompleteFile("foreign-old", ".c.mkv.$other.part", other, now - 8 * day),
            IncompleteFile("video-old", "d.mkv", null, now - 8 * day),
            IncompleteFile("unknown-age", "e.mkv", null, 0),
        )
        val waiting = listOf(job("1", "a", "transcoding"))
        // Videos without a readable json are never deleted automatically.
        assertEquals(listOf("foreign-old"), DownloadPlan.leftovers(files, me, waiting, now).map { it.uri })
        val done = listOf(job("1", "a", "downloaded"))
        // A recent own part may belong to another login on this device.
        assertEquals(listOf("own-old", "foreign-old"), DownloadPlan.leftovers(files, me, done, now).map { it.uri })
    }

    @Test
    fun nextIsTheFirstReadyNotSkipped() {
        val jobs = listOf(job("1", "a", "queued"), job("2", "b", "ready"), job("3", "c", "ready"))
        assertEquals("2", DownloadPlan.next(jobs, emptySet())?.id)
        assertEquals("3", DownloadPlan.next(jobs, setOf("2"))?.id)
        assertNull(DownloadPlan.next(jobs, setOf("2", "3")))
    }

    @Test
    fun titleNamesEpisodes() {
        val episode = JobInfo("1", "e", "s", "episode", "Folge", "Babylon Berlin", 1, 2, "ready")
        assertEquals("Babylon Berlin · Staffel 1, Folge 2", DownloadPlan.title(episode))
    }
}
