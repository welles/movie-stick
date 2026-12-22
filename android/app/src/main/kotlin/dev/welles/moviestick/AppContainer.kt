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

    /** A logout still telling the old server; a new login waits for it, so the server does not delete the new one. */
    @Volatile
    var pendingLogout: kotlinx.coroutines.Job? = null
}
