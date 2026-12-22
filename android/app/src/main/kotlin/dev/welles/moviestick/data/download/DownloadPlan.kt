package dev.welles.moviestick.data.download

import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.stick.IncompleteFile
import dev.welles.moviestick.data.stick.StickContent

/** Decisions of a download run that need no Android (spec 5). */
object DownloadPlan {
    const val FOREIGN_PART_DAYS = 7L

    /** Titles the device loaded that are no longer on the stick (deleted, maybe by another device): reported to
     *  the server, so they can be chosen again. */
    fun removedItems(jobs: List<JobInfo>, content: StickContent): List<String> {
        val onStick = content.titles.map { it.id }.toSet()
        return jobs.filter { it.state == "downloaded" && it.itemId !in onStick }.map { it.itemId }.distinct()
    }

    /** Unfinished downloads to delete, after [FOREIGN_PART_DAYS] days: own part files once nothing waits for them
     *  any more (another login on this device may still resume them; a cancel deletes its part at once), those of
     *  other devices in any case (the other device may still resume them). Videos without a readable json are
     *  never deleted here: the json may only be damaged or newer than this app, and the video is the valuable part. */
    fun leftovers(incomplete: List<IncompleteFile>, deviceId: String, jobs: List<JobInfo>, nowMillis: Long): List<IncompleteFile> {
        val waiting = jobs.any { it.isOpen }
        val cutoff = nowMillis - FOREIGN_PART_DAYS * 24 * 60 * 60 * 1000
        return incomplete.filter { file ->
            if (!file.name.endsWith(".part")) false
            // Own ones wait as long when nothing is open: they may belong to another login on this device.
            else if (file.ownerDeviceId == deviceId) !waiting && file.lastModified in 1..<cutoff
            else file.lastModified in 1..<cutoff
        }
    }

    /** The next job to transfer: in the server's order, not one that failed in this run. */
    fun next(jobs: List<JobInfo>, skip: Set<String>): JobInfo? = jobs.firstOrNull { it.state == "ready" && it.id !in skip }

    /** "Babylon Berlin – S01E02" or the movie's name. */
    fun title(job: JobInfo): String =
        if (job.seriesName != null && job.seasonNumber != null && job.episodeNumber != null)
            "%s – S%02dE%02d".format(java.util.Locale.ROOT, job.seriesName, job.seasonNumber, job.episodeNumber)
        else job.name
}
