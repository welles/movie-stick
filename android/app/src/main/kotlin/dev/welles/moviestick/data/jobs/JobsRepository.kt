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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the job list needs from the rest of the app (small, so the list can be tested without Android). */
interface JobsPorts {
    /** Whether the server is known to be this home's right now: the token only goes there. */
    val online: Boolean
    val loggedIn: Boolean
    /** Whose jobs they are (account and server): the current one, and its changes. */
    val owner: Any?
    val owners: Flow<Any?>
    suspend fun jobs(): List<JobInfo>
    suspend fun cancelAtServer(jobId: String)
    suspend fun retryAtServer(jobId: String)
    val transferring: Boolean
    fun wouldTransfer(jobs: List<JobInfo>): Boolean
    fun failedHere(jobId: String): Boolean
    suspend fun cancelHere(job: JobInfo, cancelAtServer: suspend () -> Unit)
    fun retryHere(jobId: String)
    fun runNow()
}

/** The device's jobs on the server (spec 4.3), for the "Aufträge" tab, its badge and the status bar, whichever screen
 *  shows. Asked while the app is in the foreground at home (the shell polls), kept while away. */
class JobsRepository(
    private val ports: JobsPorts,
    scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _jobs = MutableStateFlow<List<JobInfo>>(emptyList())
    val jobs: StateFlow<List<JobInfo>> = _jobs.asStateFlow()
    private val refreshing = Mutex()
    private var lastKick: Long? = null
    /** Whose jobs [jobs] holds (set under [refreshing]). */
    private var listOwner: Any? = null

    val online: Boolean get() = ports.online

    /** Asks the server for the jobs; a failure keeps the last list (shown again with the next poll). */
    suspend fun refresh() {
        if (!ports.online || !ports.loggedIn) return
        // Polls and actions may meet: one request at a time, the later caller gets the fresh list.
        refreshing.withLock {
            val asked = ports.owner
            val jobs = try {
                ports.jobs()
            } catch (e: ApiException) {
                return
            }
            // Logged out or switched meanwhile: the answer is the earlier account's.
            if (ports.owner != asked || !ports.loggedIn) return
            listOwner = asked
            _jobs.value = jobs
            // Files got ready while no run waits for them (the next "later" run may be minutes away): start one, at
            // most once a minute.
            val now = clock()
            if (!ports.transferring && ports.wouldTransfer(jobs) && lastKick.let { it == null || now - it >= KICK_INTERVAL }) {
                lastKick = now
                ports.runNow()
            }
        }
    }

    /** Cancels on the server (and the transfer if it is this job's); throws the server's message. */
    suspend fun cancel(job: JobInfo) {
        ports.cancelHere(job) { ports.cancelAtServer(job.id) }
        refresh()
    }

    /** Whether this job's transfer failed on this device (retried without the server). */
    fun failedHere(job: JobInfo): Boolean = ports.failedHere(job.id)

    /** A failed transfer is tried again here; a file the server could not make is made again there. */
    suspend fun retry(job: JobInfo) {
        if (failedHere(job)) return ports.retryHere(job.id)
        ports.retryAtServer(job.id)
        ports.runNow()
        refresh()
    }

    init {
        // Another account or server: its jobs are others.
        scope.launch {
            // Under the lock, and only if the list is not already the new owner's (fetched right after the change).
            ports.owners.distinctUntilChanged().drop(1).collect {
                refreshing.withLock { if (listOwner != ports.owner) _jobs.value = emptyList() }
            }
        }
    }

    companion object {
        const val KICK_INTERVAL = 60_000L
    }
}

/** The ports from the app's real parts. */
class AppJobsPorts(
    private val api: ServerApi,
    private val session: SessionStore,
    private val home: HomeMonitor,
    private val downloads: DownloadRunner,
    private val scheduler: DownloadScheduler,
) : JobsPorts {
    override val online: Boolean get() = home.place.value == Place.Home
    override val loggedIn: Boolean get() = session.token != null
    override val owner: Any? get() = session.account.value?.userId to session.serverUrlFlow.value
    override val owners: Flow<Any?> = combine(session.account, session.serverUrlFlow) { account, url -> account?.userId to url }
    override suspend fun jobs() = api.jobs()
    override suspend fun cancelAtServer(jobId: String) = api.cancelJob(jobId)
    override suspend fun retryAtServer(jobId: String) { api.retryJob(jobId) }
    override val transferring: Boolean get() = downloads.status.value.transfer != null
    override fun wouldTransfer(jobs: List<JobInfo>) = downloads.wouldTransfer(jobs)
    override fun failedHere(jobId: String) = jobId in downloads.status.value.failed
    override suspend fun cancelHere(job: JobInfo, cancelAtServer: suspend () -> Unit) = downloads.cancel(job, cancelAtServer)
    override fun retryHere(jobId: String) = downloads.retry(jobId)
    override fun runNow() = scheduler.now()
}
