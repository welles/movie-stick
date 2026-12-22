package dev.welles.moviestick.data.download

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.api.ServerApi
import dev.welles.moviestick.data.session.SessionStore
import dev.welles.moviestick.data.stick.StickRepository
import dev.welles.moviestick.data.stick.StickState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The file being transferred. */
data class Transfer(val jobId: String, val title: String, val done: Long, val total: Long, val remaining: Int)

/** What the downloads do, for the job list and the notification. [paused] says why nothing moves (German);
 *  [failed] holds jobs whose transfer failed on this device, with the reason. */
data class DownloadStatus(
    val transfer: Transfer? = null,
    val paused: String? = null,
    val failed: Map<String, String> = emptyMap(),
)

/** One download run (spec 6.3): reports titles missing on the stick, clears leftovers, then transfers the ready
 *  files one after another. Runs are never parallel; the scheduler starts them. */
class DownloadRunner(
    private val api: ServerApi,
    private val session: SessionStore,
    private val stick: StickRepository,
    private val scheduler: DownloadScheduler,
) {
    private val mutex = Mutex()
    private val _status = MutableStateFlow(DownloadStatus())
    val status: StateFlow<DownloadStatus> = _status.asStateFlow()
    private val downloader = Downloader(api, session.deviceId)

    private val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The job was cancelled: a transfer of it stops and its part file goes. */
    fun cancel(jobId: String) {
        cancelled += jobId
    }

    /** The server did not take the cancel: the job is transferred again. */
    fun cancelFailed(jobId: String) {
        cancelled -= jobId
    }

    /** Whether a run would transfer anything: a ready job not failed or cancelled here, and no pause that only an
     *  event ends (stick plugged in, space freed). */
    fun wouldTransfer(jobs: List<JobInfo>): Boolean {
        val status = _status.value
        if (status.paused in setOf(FULL, INSERT, NOT_WRITABLE, UNREADABLE)) return false
        return jobs.any { it.state == "ready" && it.id !in status.failed && it.id !in cancelled }
    }

    /** "Erneut versuchen" for a transfer that failed here. */
    fun retry(jobId: String) {
        _status.update { it.copy(failed = it.failed - jobId) }
        scheduler.now()
    }

    /** [foreground] is called before each file (to show the notification). */
    suspend fun run(foreground: suspend (Transfer) -> Unit) = mutex.withLock {
        try {
            runLocked(foreground)
        } finally {
            _status.update { it.copy(transfer = null) }
        }
    }

    private suspend fun runLocked(foreground: suspend (Transfer) -> Unit) {
        // In a process WorkManager just started, the stored login may not be read yet.
        withContext(Dispatchers.IO) { session.load() }
        if (session.token == null) return
        if (!api.isReachable()) {
            pause(AWAY)
            scheduler.later(15.minutes)
            return
        }
        stick.scan()
        val ready = when (val state = stick.state.value) {
            is StickState.Ready -> state
            StickState.NotWritable -> return pause(NOT_WRITABLE)
            StickState.Unreadable -> return pause(UNREADABLE)
            // Plugging the stick in starts the next run.
            else -> return pause(INSERT)
        }
        var jobs = jobsOrLater() ?: return
        report(jobs, ready)
        clean(jobs, ready)

        val (root, writer) = try {
            stick.openForWriting()
        } catch (e: Exception) {
            null
        } ?: return pause(if (jobs.any { it.state == "ready" }) NOT_WRITABLE else null)
        pause(null)

        val skip = mutableSetOf<String>()
        val corrupt = mutableSetOf<String>()
        var full = false
        while (true) {
            val next = DownloadPlan.next(jobs, skip + _status.value.failed.keys + cancelled) ?: break
            val title = DownloadPlan.title(next)
            val transfer = Transfer(next.id, title, 0, next.bytes, jobs.count { it.state == "ready" && it.id !in skip })
            _status.update { it.copy(transfer = transfer) }
            foreground(transfer)
            try {
                downloader.download(
                    next, root, writer,
                    onProgress = { done, total -> _status.update { it.copy(transfer = transfer.copy(done = done, total = total)) } },
                    freeBytes = { stick.freeBytes() },
                    isCancelled = { next.id in cancelled },
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: ApiException) {
                when {
                    e.needsLogin -> return
                    e.code == "unreachable" -> {
                        pause(AWAY)
                        scheduler.later(1.minutes)
                        return
                    }
                    // Gone from the cache meanwhile: the server makes it again.
                    e.status == 404 || e.status == 409 -> skip += next.id
                    else -> fail(next.id, e.message).also { skip += next.id }
                }
            } catch (e: StickFullException) {
                // A smaller file further down may still fit.
                full = true
                skip += next.id
            } catch (e: DownloadCancelledException) {
                skip += next.id
            } catch (e: DownloadCorruptException) {
                // Once more from the start; twice broken is a real problem.
                if (!corrupt.add(next.id)) fail(next.id, "Die Datei kam beschädigt an.").also { skip += next.id }
            } catch (e: Exception) {
                android.util.Log.w("DownloadRunner", "Writing to the stick failed", e)
                // Stick still there and readable: a problem of this title (a name the stick refuses), not of the
                // stick, so the others go on.
                val present = try {
                    stick.openForWriting() != null
                } catch (other: Exception) {
                    false
                }
                if (!present) {
                    stick.refresh()
                    return pause(INSERT)
                }
                fail(next.id, "Ließ sich nicht auf den Stick schreiben.")
                skip += next.id
            }
            stick.scan()
            jobs = jobsOrLater() ?: return
        }
        pause(if (full) FULL else null)
        // Files still being made: look again soon.
        if (jobs.any { it.state == "queued" || it.state == "transcoding" }) scheduler.later(30.seconds)
    }

    private suspend fun jobsOrLater(): List<JobInfo>? = try {
        api.jobs()
    } catch (e: ApiException) {
        if (!e.needsLogin) scheduler.later(1.minutes)
        null
    }

    private suspend fun report(jobs: List<JobInfo>, ready: StickState.Ready) {
        val removed = DownloadPlan.removedItems(jobs, ready.content).takeIf { it.isNotEmpty() } ?: return
        try {
            api.stickRemoved(removed)
        } catch (e: ApiException) {
            // Again with the next run.
        }
    }

    private fun clean(jobs: List<JobInfo>, ready: StickState.Ready) {
        val leftovers = DownloadPlan.leftovers(ready.content.incomplete, session.deviceId, jobs, System.currentTimeMillis())
        if (leftovers.isEmpty()) return
        leftovers.forEach { stick.delete(it.uri) }
        stick.refresh()
    }

    private fun pause(reason: String?) = _status.update { it.copy(paused = reason) }

    private fun fail(jobId: String, reason: String) = _status.update { it.copy(failed = it.failed + (jobId to reason)) }

    companion object {
        const val AWAY = "Wird zu Hause fortgesetzt"
        const val INSERT = "Stick einstecken, dann geht es weiter"
        const val NOT_WRITABLE = "Der Stick ist schreibgeschützt oder voll"
        const val UNREADABLE = "Der Stick lässt sich nicht lesen"
        const val FULL = "Auf dem Stick ist nicht genug Platz"
    }
}
