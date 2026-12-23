package dev.welles.moviestick.data.jobs

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.api.ServerApi
import dev.welles.moviestick.data.download.DownloadRunner
import dev.welles.moviestick.data.download.DownloadScheduler
import dev.welles.moviestick.data.home.HomeMonitor
import dev.welles.moviestick.data.home.Place
import dev.welles.moviestick.data.session.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The device's jobs on the server (spec 4.3), for the "Aufträge" tab, its badge and the status bar, whichever screen
 *  shows. Asked while the app is in the foreground at home (the shell polls), kept while away. */
class JobsRepository(
    private val api: ServerApi,
    private val session: SessionStore,
    private val home: HomeMonitor,
    private val downloads: DownloadRunner,
    private val scheduler: DownloadScheduler,
    scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _jobs = MutableStateFlow<List<JobInfo>>(emptyList())
    val jobs: StateFlow<List<JobInfo>> = _jobs.asStateFlow()
    private val refreshing = Mutex()
    private var lastKick = 0L

    /** Whether the server is known to be this home's right now: the token only goes there. */
    val online: Boolean get() = home.place.value == Place.Home

    /** Asks the server for the jobs; a failure keeps the last list (shown again with the next poll). */
    suspend fun refresh() {
        if (!online || session.token == null) return
        // Polls and actions may meet: one request at a time, the later caller gets the fresh list.
        refreshing.withLock {
            val asked = owner()
            val jobs = try {
                api.jobs()
            } catch (e: ApiException) {
                return
            }
            // Logged out or switched meanwhile: the answer is the earlier account's.
            if (owner() != asked || session.token == null) return
            _jobs.value = jobs
            // Files got ready while no run waits for them (the next "later" run may be minutes away): start one, at
            // most once a minute.
            val now = clock()
            if (downloads.status.value.transfer == null && downloads.wouldTransfer(jobs) && now - lastKick > 60_000) {
                lastKick = now
                scheduler.now()
            }
        }
    }

    private fun owner() = session.account.value?.userId to session.serverUrlFlow.value

    /** Cancels on the server (and the transfer if it is this job's); throws the server's message. */
    suspend fun cancel(job: JobInfo) {
        downloads.cancel(job) { api.cancelJob(job.id) }
        refresh()
    }

    /** A failed transfer is tried again here; a file the server could not make is made again there. */
    suspend fun retry(job: JobInfo) {
        if (job.id in downloads.status.value.failed) return downloads.retry(job.id)
        api.retryJob(job.id)
        scheduler.now()
        refresh()
    }

    init {
        // Another account or server: its jobs are others.
        scope.launch {
            combine(session.account, session.serverUrlFlow) { account, url -> account?.userId to url }
                .distinctUntilChanged()
                .drop(1)
                .collect { _jobs.value = emptyList() }
        }
    }
}
