package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.download.DownloadStatus
import dev.welles.moviestick.data.download.Transfer
import dev.welles.moviestick.data.jobs.JobLines
import dev.welles.moviestick.data.jobs.JobLines.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobLinesTest {
    private fun job(id: String, state: String, progress: Double? = null) =
        JobInfo(id = id, itemId = "i$id", sourceItemId = "s$id", type = "movie", name = "Film $id", state = state, progress = progress)

    @Test
    fun theTransferComesFirstThenTheFileBeingMade() {
        val jobs = listOf(job("a", "queued"), job("b", "transcoding", 0.4), job("c", "ready"))
        assertEquals("b", JobLines.current(jobs, DownloadStatus())!!.job.id)
        val transferring = DownloadStatus(transfer = Transfer("c", "Film c", done = 50, total = 200, remaining = 1))
        val current = JobLines.current(jobs, transferring)!!
        assertEquals("c", current.job.id)
        assertEquals(Step.Transferring, current.step)
        assertEquals(0.25f, current.fraction!!, 0.001f)
        assertEquals("Wird auf den Stick übertragen · 25 %", current.text)
    }

    @Test
    fun withoutMovementTheNextReadyOrWaitingOneShows() {
        assertEquals("c", JobLines.current(listOf(job("a", "queued"), job("c", "ready")), DownloadStatus())!!.job.id)
        assertEquals("a", JobLines.current(listOf(job("x", "failed"), job("a", "queued")), DownloadStatus())!!.job.id)
        assertEquals("x", JobLines.current(listOf(job("x", "failed")), DownloadStatus())!!.job.id)
    }

    @Test
    fun nothingOpenMeansNothingCurrent() {
        assertNull(JobLines.current(listOf(job("d", "downloaded"), job("e", "cancelled")), DownloadStatus()))
        assertNull(JobLines.current(emptyList(), DownloadStatus()))
    }

    @Test
    fun aLocalTransferErrorWinsOverTheServerState() {
        val line = JobLines.line(job("c", "ready"), DownloadStatus(failed = mapOf("c" to "Stick voll")))
        assertEquals(Step.Failed, line.step)
        assertTrue(line.failed)
        assertEquals("Übertragung fehlgeschlagen: Stick voll", line.text)
    }

    @Test
    fun preparingShowsTheServersProgress() {
        val line = JobLines.line(job("b", "transcoding", 0.643), DownloadStatus())
        assertEquals(Step.Preparing, line.step)
        assertEquals("Wird auf dem Server vorbereitet · 64 %", line.text)
        assertEquals(0.643f, line.fraction!!, 0.001f)
    }

    @Test
    fun pendingCountsOnlyJobsThatStillMove() {
        val jobs = listOf(job("a", "queued"), job("b", "transcoding"), job("x", "failed"), job("d", "downloaded"), job("e", "cancelled"))
        assertEquals(2, JobLines.pending(jobs, DownloadStatus()))
        assertEquals(listOf("a", "b", "x"), JobLines.open(jobs).map { it.id })
    }

    @Test
    fun doneIsNewestFirstAndLimited() {
        val jobs = (1..5).map { job("$it", "downloaded") }
        assertEquals(listOf("5", "4", "3"), JobLines.done(jobs, limit = 3).map { it.id })
    }
}
