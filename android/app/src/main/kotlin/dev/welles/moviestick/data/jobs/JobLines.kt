package dev.welles.moviestick.data.jobs

import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.download.DownloadStatus

/** How the jobs read on screen: one line per job, what happens right now, and which are open or done. Pure, so the
 *  "Aufträge" tab, its badge and the status bar always agree. */
object JobLines {
    /** Where a job stands on its way to the stick. */
    enum class Step { Waiting, Preparing, Prepared, Transferring, Failed, OnStick }

    data class Line(
        val job: JobInfo,
        val step: Step,
        /** "Wird vorbereitet · 64 %" and the like (German). */
        val text: String,
        /** 0..1 while something moves, else null. */
        val fraction: Float?,
        val failed: Boolean,
    )

    /** "Stolz und Vorurteil · Staffel 1, Folge 4", or the movie's name. */
    fun title(job: JobInfo): String =
        if (job.seriesName != null && job.episodeNumber != null)
            "${job.seriesName} · " + (job.seasonNumber?.let { "Staffel $it, " } ?: "") + "Folge ${job.episodeNumber}"
        else job.name

    private val OPEN = setOf("queued", "transcoding", "ready", "failed")

    /** Waiting, being made, ready or failed: not cancelled, not yet on the stick (known states only). */
    fun open(jobs: List<JobInfo>): List<JobInfo> = jobs.filter { it.state in OPEN }

    /** The newest titles that reached the stick, newest first. */
    fun done(jobs: List<JobInfo>, limit: Int = 30): List<JobInfo> = jobs.filter { it.state == "downloaded" }.takeLast(limit).reversed()

    fun line(job: JobInfo, status: DownloadStatus): Line {
        val transfer = status.transfer?.takeIf { it.jobId == job.id }
        val localError = status.failed[job.id]
        return when {
            transfer != null -> {
                val f = fraction(transfer.done, transfer.total)
                Line(job, Step.Transferring, "Wird auf den Stick übertragen · ${percent(f)} %", f, false)
            }
            localError != null -> Line(job, Step.Failed, "Übertragung fehlgeschlagen: $localError", null, true)
            job.state == "queued" -> Line(job, Step.Waiting, "Wartet", null, false)
            job.state == "transcoding" -> {
                val f = (job.progress ?: 0.0).toFloat().coerceIn(0f, 1f)
                Line(job, Step.Preparing, "Wird auf dem Server vorbereitet · ${percent(f)} %", f, false)
            }
            job.state == "ready" -> Line(job, Step.Prepared, "Vorbereitet, wartet auf die Übertragung", null, false)
            job.state == "failed" -> Line(job, Step.Failed, "Konnte nicht vorbereitet werden", null, true)
            else -> Line(job, Step.OnStick, "Auf dem Stick", null, false)
        }
    }

    /** What happens right now: the transfer, else the file being made, else the next one that waits. Null when
     *  nothing is open. */
    fun current(jobs: List<JobInfo>, status: DownloadStatus): Line? {
        val open = open(jobs).map { line(it, status) }
        return open.firstOrNull { it.step == Step.Transferring }
            ?: open.firstOrNull { it.step == Step.Preparing }
            ?: open.firstOrNull { it.step == Step.Prepared }
            ?: open.firstOrNull { it.step == Step.Waiting }
            ?: open.firstOrNull()
    }

    /** Open jobs that still move (failed ones wait for the user). */
    fun pending(jobs: List<JobInfo>, status: DownloadStatus): Int =
        open(jobs).count { line(it, status).step != Step.Failed }

    private fun fraction(done: Long, total: Long): Float = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
    private fun percent(fraction: Float): Int = (fraction * 100).toInt()
}
