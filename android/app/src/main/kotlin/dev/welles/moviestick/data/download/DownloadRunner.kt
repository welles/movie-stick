package dev.welles.moviestick.data.download

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.stick.StickNode
import dev.welles.moviestick.data.stick.StickState
import dev.welles.moviestick.data.stick.StickWriter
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

/** How a run ended. [WAITING]: files are still being made on the server and the caller keeps waiting for them (the
 *  worker in the foreground polls again soon). */
enum class RunResult { DONE, WAITING }

/** One download run (spec 6.3): reports titles missing on the stick, clears leftovers, then transfers the ready
 *  files one after another. Runs are never parallel; the scheduler starts them. */
class DownloadRunner(
    private val api: DownloadApi,
    private val session: DownloadSession,
    private val stick: DownloadStick,
    private val scheduler: DownloadTrigger,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    /** A run is going on (it may create folders on the stick at any moment). */
    val busy: Boolean get() = mutex.isLocked
    private val _status = MutableStateFlow(DownloadStatus())
    val status: StateFlow<DownloadStatus> = _status.asStateFlow()
    private val downloader = Downloader(api, session.deviceId)

    private val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** When [DownloadStatus.paused] was last set. */
    @Volatile
    private var pausedAt = 0L

    /** Whether the last job list had open jobs: only then is it worth looking for the server while away. Kept by
     *  the trigger across processes, so a first miss in a new process still knows. */
    private var openJobs: Boolean
        get() = scheduler.openJobs
        set(value) {
            scheduler.openJobs = value
        }

    /** Server misses in a row. */
    @Volatile
    private var misses = 0

    /** When the server last answered in this process (0: not yet). */
    @Volatile
    private var lastSeen = 0L

    /** Jobs that did not fit, with the free bytes then. */
    private val tooBig = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Episodes (stick and id) the server answered for in this process (Jellyfin may have no still): not asked for
     *  again. */
    private val stillsTried = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** After an error of the server or the stick during the stills: none asked for before this time. */
    private var stillsPausedUntil = 0L

    /** Cancels a job: [cancelAtServer] tells the server; a transfer of it stops, and its part file goes, also when
     *  it is not being transferred now (interrupted earlier). If [cancelAtServer] fails, nothing changes. */
    suspend fun cancel(job: JobInfo, cancelAtServer: suspend () -> Unit) {
        // Where its part file is, asked before the server may drop the file.
        val item = job.variantId?.takeIf { job.state == "ready" }?.let { variantId ->
            try {
                api.variantItem(variantId)
            } catch (e: ApiException) {
                null
            }
        }
        // Only once the server took it: a refused cancel must not cost the bytes already transferred.
        cancelAtServer()
        cancelled += job.id
        // A running transfer of it deletes its part itself.
        if (item == null || _status.value.transfer?.jobId == job.id) return
        withContext(Dispatchers.IO) {
            try {
                stick.openForWriting()?.let { (root, writer) -> downloader.discard(item, root, writer) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Stick gone: the leftovers rule removes the part once nothing is open.
            }
        }
    }

    /** Whether a run would transfer anything: a ready job not failed or cancelled here, and no recent pause that only
     *  an event ends (stick plugged in, space freed). Such pauses count for [BLOCKING_PAUSE], as the event (space
     *  freed on the stick by a computer, write protection off) may come unnoticed. */
    fun wouldTransfer(jobs: List<JobInfo>): Boolean {
        val status = _status.value
        if (status.paused in setOf(FULL, INSERT, NOT_WRITABLE, UNREADABLE) && clock() - pausedAt < BLOCKING_PAUSE) return false
        return jobs.any { it.state == "ready" && it.id !in status.failed && it.id !in cancelled }
    }

    /** "Erneut versuchen" for a transfer that failed here. */
    fun retry(jobId: String) {
        _status.update { it.copy(failed = it.failed - jobId) }
        scheduler.now()
    }

    /** [foreground] is called before each file (to show the notification). [keepWaiting] is asked when files are
     *  still being made: true if the caller polls again itself (then the run returns [RunResult.WAITING]), else a
     *  later run is scheduled. */
    suspend fun run(
        keepWaiting: suspend () -> Boolean = { false },
        foreground: suspend (Transfer) -> Unit = {},
    ): RunResult = mutex.withLock {
        try {
            runLocked(keepWaiting, foreground)
        } finally {
            _status.update { it.copy(transfer = null) }
        }
    }

    private suspend fun runLocked(keepWaiting: suspend () -> Boolean, foreground: suspend (Transfer) -> Unit): RunResult {
        // In a process WorkManager just started, the stored login may not be read yet.
        withContext(Dispatchers.IO) { session.load() }
        if (session.token == null) return RunResult.DONE
        if (!api.isReachable()) {
            pause(AWAY)
            // Coming home starts a run (home check); this only covers a missed one, and only with something to do.
            return missed(15.minutes, keepWaiting, onlyWithOpenJobs = true)
        }
        var jobs = try {
            fetchJobs()
        } catch (e: ApiException) {
            return if (e.needsLogin) RunResult.DONE else missed(1.minutes, keepWaiting)
        }
        // Titles that did not fit stay skipped while the free space has not grown (no attempt every poll); only
        // jobs still waiting for their transfer (not cancelled or gone meanwhile) keep the stick "full".
        tooBig.keys.retainAll(jobs.filter { it.state == "ready" && it.id !in cancelled }.map { it.id }.toSet())
        val free = stick.freeBytes()
        val stillFull = tooBig.filter { (_, freeThen) -> free != null && free <= freeThen }.keys
        tooBig.keys.retainAll(stillFull)
        // Reading the whole stick takes a while (every json over USB): only with something to transfer, without a
        // known stick, or every few minutes for the report and the leftovers, not on every poll while files are made.
        val transferable = jobs.any {
            it.state == "ready" && it.id !in cancelled && it.id !in _status.value.failed && it.id !in stillFull
        }
        val needScan = transferable || stick.state.value !is StickState.Ready || clock() - stick.lastRead >= SCAN_INTERVAL
        // Content read recently (by this run, or by the app, e.g. a new stick) and not since failed: good for the
        // report and the leftovers. A failed read shows the last known content.
        val scanned = if (needScan) stick.scan() else stick.lastRead > 0 && clock() - stick.lastRead < SCAN_INTERVAL
        // Never the cached content shown while the app still reads the stick (just plugged in).
        val fresh = scanned && (stick.state.value as? StickState.Ready)?.refreshing == false
        val ready = when (val state = stick.state.value) {
            is StickState.Ready -> state
            StickState.NotWritable -> return done(NOT_WRITABLE)
            StickState.Unreadable -> return done(UNREADABLE)
            // Plugging the stick in starts the next run.
            else -> return done(INSERT)
        }
        // Only fresh content tells what is missing; the last known one may lack newer titles.
        if (fresh) {
            report(jobs, ready)
            // Leftovers too: their age in a stale index may be days old.
            clean(jobs, ready)
        }

        val opened = try {
            stick.openForWriting()
        } catch (e: Exception) {
            null
        }
        if (opened == null) {
            // Files still to come: look again, the state may not change by itself (a failed read keeps the last).
            if (openJobs) scheduler.later(1.minutes)
            return done(NOT_WRITABLE)
        }
        val (root, writer) = opened
        pause(null)

        val skip = mutableSetOf<String>()
        val corrupt = mutableSetOf<String>()
        // Titles that did not fit stay skipped while the free space has not grown (no attempt every poll).
        skip += stillFull
        var full = stillFull.isNotEmpty()
        while (true) {
            var wrote = true
            val excluded = skip + _status.value.failed.keys + cancelled
            val next = DownloadPlan.next(jobs, excluded) ?: break
            val title = DownloadPlan.title(next)
            val transfer = Transfer(next.id, title, 0, next.bytes, jobs.count { it.state == "ready" && it.id !in excluded })
            _status.update { it.copy(transfer = transfer) }
            foreground(transfer)
            try {
                downloader.download(
                    next, root, writer,
                    onProgress = { done, total ->
                        // Bytes arrive: the server answers, so a Wi-Fi drop now is a gap, also in a long file.
                        seen()
                        _status.update { it.copy(transfer = transfer.copy(done = done, total = total)) }
                    },
                    freeBytes = { stick.freeBytes() },
                    isCancelled = { next.id in cancelled },
                    // A title written now is missing from what was read before.
                    onWriting = { stick.invalidate() },
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: ApiException) {
                when {
                    e.needsLogin -> return RunResult.DONE
                    e.code == "unreachable" -> {
                        pause(AWAY)
                        return missed(1.minutes, keepWaiting)
                    }
                    // Gone from the cache meanwhile: the server makes it again.
                    // The server makes it again, so the jobs are fetched again (it counts as queued then).
                    e.status == 404 || e.status == 409 -> {
                        skip += next.id
                        wrote = false
                    }
                    else -> fail(next.id, e.message).also { skip += next.id }
                }
            } catch (e: StickFullException) {
                // A smaller file further down may still fit. Nothing was written: no new scan.
                full = true
                skip += next.id
                stick.freeBytes()?.let { tooBig[next.id] = it }
                wrote = false
            } catch (e: DownloadCancelledException) {
                skip += next.id
            } catch (e: DownloadCorruptException) {
                // Once more from the start; twice broken is a real problem.
                if (!corrupt.add(next.id)) fail(next.id, "Die Datei kam beschädigt an.").also { skip += next.id }
            } catch (e: Exception) {
                log("Writing to the stick failed", e)
                // Stick still there and readable: a problem of this title (a name the stick refuses), not of the
                // stick, so the others go on.
                val present = try {
                    stick.openForWriting() != null
                } catch (other: Exception) {
                    false
                }
                if (!present) {
                    stick.refresh()
                    return done(INSERT)
                }
                skip += next.id
                // Full meanwhile (free space unknown before, or the margin too small): a pause, not a failure of
                // this title, so it goes on by itself once there is space.
                if (isNoSpace(e)) {
                    full = true
                    // Not tried again on every poll until the free space grows.
                    stick.freeBytes()?.let { tooBig[next.id] = it }
                } else {
                    fail(next.id, "Ließ sich nicht auf den Stick schreiben.")
                }
            }
            // The library shows a new title; nothing written, nothing to read again.
            if (wrote) stick.scan()
            jobs = try {
                fetchJobs()
            } catch (e: ApiException) {
                return if (e.needsLogin) RunResult.DONE else missed(1.minutes, keepWaiting)
            }
        }
        if (fresh) {
            // The last transfer is over: not shown as running while the stills come.
            _status.update { it.copy(transfer = null) }
            // Only an extra: never changes how the run ends (a stick pulled meanwhile shows with the next run).
            try {
                addStills(root, writer)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The stick could not be read: not again before the pause.
                stillsPausedUntil = clock() + STILLS_PAUSE
                log("Adding episode stills failed", e)
            }
        }
        pause(if (full) FULL else null)
        if (jobs.none { it.state == "queued" || it.state == "transcoding" }) return RunResult.DONE
        // Files still being made: look again soon. A caller polling itself needs no later run: WorkManager runs a
        // stopped worker again by itself (and a later run replacing the running worker would stop it).
        return if (keepWaiting()) {
            RunResult.WAITING
        } else {
            scheduler.later(30.seconds)
            RunResult.DONE
        }
    }

    private fun isNoSpace(e: Exception): Boolean {
        // The name is another title's: whatever the free space.
        if (generateSequence(e as Throwable) { it.cause }.take(5).any { it is ForeignVideoException }) return false
        val free = stick.freeBytes()
        if (free != null) return free < NO_SPACE_BELOW
        return generateSequence(e as Throwable) { it.cause }.take(5).any { cause ->
            val message = cause.message.orEmpty()
            message.contains("ENOSPC") || message.contains("No space", ignoreCase = true)
        }
    }

    private fun done(reason: String?): RunResult {
        pause(reason)
        return RunResult.DONE
    }

    private suspend fun fetchJobs(): List<JobInfo> = api.jobs().also { jobs ->
        openJobs = jobs.any { it.isOpen }
        seen()
    }

    private fun seen() {
        misses = 0
        lastSeen = clock()
    }

    /** The server did not answer. A caller waiting in the foreground keeps waiting through a short gap (Wi-Fi
     *  drop, server restart): a later run would start in the background, without the service. After
     *  [MAX_MISSES] in a row (left home) it gives up and a later run takes over. Only a gap: the server must have
     *  answered shortly before, else (a run on the road) the later run is scheduled right away. */
    private suspend fun missed(later: kotlin.time.Duration, keepWaiting: suspend () -> Boolean, onlyWithOpenJobs: Boolean = false): RunResult {
        misses++
        val gap = lastSeen > 0 && clock() - lastSeen < GAP_WINDOW
        if (gap && misses < MAX_MISSES && openJobs && keepWaiting()) return RunResult.WAITING
        if (!onlyWithOpenJobs || openJobs) scheduler.later(later)
        return RunResult.DONE
    }

    private suspend fun report(jobs: List<JobInfo>, ready: StickState.Ready) {
        // Against the stick in use (spec 6.2): after "Stick wechseln" the titles of the old one count as removed, so
        // they can be chosen again; still on the old stick, they show from there, and choosing one again only
        // confirms it if that stick is back.
        val removed = DownloadPlan.removedItems(jobs, ready.content).takeIf { it.isNotEmpty() } ?: return
        try {
            api.stickRemoved(removed)
        } catch (e: ApiException) {
            // Again with the next run.
        }
    }

    private suspend fun addStills(root: StickNode, writer: StickWriter) {
        val content = (stick.state.value as? StickState.Ready)?.content ?: return
        if (clock() < stillsPausedUntil) return
        val key = { id: String -> "${content.stickId}/$id" }
        // Only episodes in a season folder (an episode without series lies under the movies, with its poster).
        val missing = content.titles.filter { it.isEpisode && it.item.item.seriesId != null && it.posterUri == null && key(it.id) !in stillsTried }
            .associate { it.metadataUri to it.id }
        if (missing.isEmpty()) return
        val result = downloader.addStills(missing, root, writer, STILLS_PER_RUN)
        stillsTried += result.answered.map(key)
        if (result.failed) stillsPausedUntil = clock() + STILLS_PAUSE
        // Read again only when the stick changed: each read is a walk over every json.
        if (result.wrote) stick.scan()
    }

    private fun clean(jobs: List<JobInfo>, ready: StickState.Ready) {
        val leftovers = DownloadPlan.leftovers(ready.content.incomplete, session.deviceId, jobs, clock())
        if (leftovers.isEmpty()) return
        leftovers.forEach { stick.delete(it.uri) }
        stick.refresh()
    }

    private fun pause(reason: String?) {
        if (reason != null) pausedAt = clock()
        _status.update { it.copy(paused = reason) }
    }

    private fun log(message: String, e: Exception) {
        // android.util.Log is missing in unit tests.
        runCatching { android.util.Log.w("DownloadRunner", message, e) }
    }

    private fun fail(jobId: String, reason: String) = _status.update { it.copy(failed = it.failed + (jobId to reason)) }

    companion object {
        const val AWAY = "Wird zu Hause fortgesetzt"
        const val INSERT = "Stick einstecken, dann geht es weiter"
        const val NOT_WRITABLE = "Der Stick ist schreibgeschützt oder voll"
        const val UNREADABLE = "Der Stick lässt sich nicht lesen"
        const val FULL = "Auf dem Stick ist nicht genug Platz"
        /** How long a pause that only an event ends keeps the job list from starting runs. */
        const val BLOCKING_PAUSE = 5 * 60 * 1000L
        const val MAX_MISSES = 10
        /** How often a run without anything to transfer reads the stick (report, leftovers). */
        const val SCAN_INTERVAL = 10 * 60 * 1000L
        const val STILLS_PER_RUN = 40
        const val STILLS_PAUSE = 10 * 60 * 1000L
        /** How long after the server last answered a miss counts as a gap. */
        const val GAP_WINDOW = 10 * 60 * 1000L
        /** A write failing with less free than this counts as a full stick. */
        const val NO_SPACE_BELOW = 64L * 1024 * 1024
    }
}
