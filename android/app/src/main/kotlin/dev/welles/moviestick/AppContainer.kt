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

/** The app's long-lived objects, made once in [MovieStickApp] (no DI framework: few objects, all known here). */
class AppContainer(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val session = SessionStore(context).also { scope.launch(Dispatchers.IO) { it.load() } }
    val http = ServerApi.httpClient()
    val api = ServerApi(http, session)
    val home = HomeMonitor(scope, isServerReachable = { api.isReachable() })
    val database: AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, "movie-stick.db")
        .setDriver(BundledSQLiteDriver())
        .build()
    val stick = StickRepository(context, database.stickIndex(), scope)

    /** A logout still telling the old server; a new login waits for it, so the server does not delete the new one. */
    @Volatile
    var pendingLogout: kotlinx.coroutines.Job? = null
}
