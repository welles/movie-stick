package dev.welles.moviestick

import android.content.Context
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.welles.moviestick.data.api.ServerApi
import dev.welles.moviestick.data.db.AppDatabase
import dev.welles.moviestick.data.home.HomeMonitor
import dev.welles.moviestick.data.session.SessionStore
import dev.welles.moviestick.data.stick.StickRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.welles.moviestick.data.download.DownloadRunner
import dev.welles.moviestick.data.download.DownloadScheduler
import dev.welles.moviestick.data.home.Place
import dev.welles.moviestick.data.settings.SettingsStore
import dev.welles.moviestick.data.stick.StickState

/** The app's long-lived objects, made once in [MovieStickApp] (no DI framework: few objects, all known here). */
class AppContainer(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val session = SessionStore(context).also { scope.launch(Dispatchers.IO) { it.load() } }
    val http = ServerApi.httpClient()
    // Only the login that was sent is cleared, not one made meanwhile.
    val api = ServerApi(http, session) { token -> if (session.token == token) session.clearLogin() }
    val home = HomeMonitor(scope, isServerReachable = { api.isReachable() })
    val database: AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, "movie-stick.db")
        .setDriver(BundledSQLiteDriver())
        .build()
    val stick = StickRepository(context, database.stickIndex(), scope)
    val settings = SettingsStore(context)
    val scheduler = DownloadScheduler(context)
    val downloads = DownloadRunner(api, session, stick, scheduler)
    val progress = dev.welles.moviestick.data.progress.ProgressRepository(database.progress(), api)
    val jobs = dev.welles.moviestick.data.jobs.JobsRepository(
        dev.welles.moviestick.data.jobs.AppJobsPorts(api, session, home, downloads, scheduler), scope,
    )
    val trackChoices = dev.welles.moviestick.data.progress.TrackChoices(context)
    /** Players started and not stopped (a quick double tap may start two): a loaded update then waits instead of
     *  ending the film. */
    val playersVisible = java.util.concurrent.atomic.AtomicInteger()
    /** Deletions running on the stick. */
    private val deletions = java.util.concurrent.atomic.AtomicInteger()
    val updater = dev.welles.moviestick.data.update.AppUpdater(
        context,
        baseUrl = { session.baseUrl },
        versionCode = BuildConfig.VERSION_CODE,
        // Only release builds update themselves (spec 3.6).
        enabled = !BuildConfig.DEBUG,
        transferring = { downloads.status.value.transfer != null },
        playing = { playersVisible.get() > 0 },
        busy = { downloads.busy || dev.welles.moviestick.data.download.DownloadWorker.waiting.get() || deletions.get() > 0 },
    )
    /** Progress sync requests: one runs at a time, and requests meanwhile make one more run afterwards. */
    private val progressRequests = kotlinx.coroutines.channels.Channel<Boolean>(kotlinx.coroutines.channels.Channel.CONFLATED)

    init {
        // At home, logged in and with a stick: fetch the settings' choices and start the downloads (again). Keyed
        // by the stick's id, not its content, so a scan by a download run does not start another run.
        scope.launch {
            combine(
                home.place,
                session.account,
                stick.state.map { (it as? StickState.Ready)?.content?.stickId }.distinctUntilChanged(),
            ) { place, account, stickId -> Triple(place == Place.Home, account?.userId, stickId) }
                .distinctUntilChanged()
                .collect { (atHome, userId, stickId) ->
                    if (!atHome || userId == null) return@collect
                    // The place may be stale (it stays Home in the background): the token only goes to this server.
                    launch { runCatching { if (api.isReachable()) settings.saveMeta(api.meta()) } }
                    if (stickId != null) scheduler.now()
                }
        }
    }

    init {
        // Coming home, and every return to the foreground at home (the place starts as unknown then, see
        // HomeMonitor.start): look for an app update (spec 3.6).
        scope.launch {
            home.place.collect { if (it == Place.Home) updater.checkIfDue() }
        }
    }

    init {
        // At home and logged in: progress goes to Jellyfin and comes back, also for titles new on the stick.
        scope.launch {
            combine(
                home.place,
                session.account,
                stick.state.map { (it as? StickState.Ready)?.content?.titles?.map { t -> t.id }?.toSet() }.distinctUntilChanged(),
            ) { place, account, ids -> Triple(place == Place.Home, account?.userId, ids) }
                .distinctUntilChanged()
                .collect { (atHome, userId, _) -> if (atHome && userId != null) syncProgress() }
        }
    }

    init {
        scope.launch {
            var retry: kotlinx.coroutines.Job? = null
            // Failed attempts in a row: retries stop after a few (a lasting error), the next trigger starts anew.
            var failures = 0
            fun retryLater() {
                if (++failures > PROGRESS_RETRIES) return
                retry = scope.launch {
                    kotlinx.coroutines.delay(PROGRESS_RETRY_MILLIS)
                    progressRequests.trySend(RETRY)
                }
            }
            for (request in progressRequests) {
                retry?.cancel()
                if (request != RETRY) failures = 0
                val userId = session.account.value?.userId ?: continue
                if (home.place.value != Place.Home) continue
                // The place may be stale: the token only goes to this server.
                val ids = (stick.state.value as? StickState.Ready)?.content?.titles?.map { it.id }.orEmpty()
                if (!api.isReachable()) {
                    // Perhaps only a hiccup: the place is checked again (away, it stays away until home again, which
                    // starts a sync), and while it says home, once more later. Another login starts one itself.
                    home.check()
                    retryLater()
                    continue
                }
                val current = { session.account.value?.userId == userId }
                if (progress.sync(userId, ids, current)) {
                    failures = 0
                } else if (current()) {
                    // At home, but the server was busy or timed out: again later, not only on the next trigger.
                    retryLater()
                }
            }
        }
    }

    /** Deletes titles from the stick (spec 3.4); at home the server hears of it right away (a download run reports
     *  titles missing from the stick), away with the next run at home. Returns how many were deleted. */
    suspend fun deleteFromStick(ids: Set<String>): Int {
        deletions.incrementAndGet()
        val deleted = try {
            // No tidying of folders while a download run may be about to write into one.
            stick.deleteTitles(ids, tidy = { !downloads.busy })
        } finally {
            deletions.decrementAndGet()
        }
        if (deleted > 0 && home.place.value == Place.Home) scheduler.now()
        return deleted
    }

    /** Syncs the progress if the app is at home (after playback, on coming home, new titles on the stick). */
    fun syncProgress() {
        progressRequests.trySend(!RETRY)
    }

    private companion object {
        const val PROGRESS_RETRY_MILLIS = 2 * 60_000L
        const val PROGRESS_RETRIES = 5
        /** A request from a retry, not from a new trigger. */
        const val RETRY = true
    }

    /** A logout still telling the old server; a new login waits for it, so the server does not delete the new one. */
    @Volatile
    var pendingLogout: kotlinx.coroutines.Job? = null
}
