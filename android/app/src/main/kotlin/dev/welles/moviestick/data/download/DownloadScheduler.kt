package dev.welles.moviestick.data.download

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** Starts download runs through WorkManager: they go on in the background and after the app was closed. */
class DownloadScheduler(context: Context) : DownloadTrigger {
    private val work by lazy { WorkManager.getInstance(context) }
    private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)

    override var openJobs: Boolean
        get() = prefs.getBoolean(KEY_OPEN_JOBS, false)
        set(value) {
            if (value != openJobs) prefs.edit().putBoolean(KEY_OPEN_JOBS, value).apply()
        }

    /** A run now, after the one running (new jobs, back at home, stick plugged in). */
    override fun now() {
        // A waiting worker runs again within 30 s: no queue of runs behind it.
        if (DownloadWorker.waiting.get()) {
            DownloadWorker.kicked.set(true)
            // Still waiting: it runs again by itself. Ended meanwhile (and saw no kick): a run of its own.
            if (DownloadWorker.waiting.get()) return
        }
        work.enqueueUniqueWork(NOW, ExistingWorkPolicy.APPEND_OR_REPLACE, request(Duration.ZERO))
    }

    /** A run later (files still being made, server not reachable); replaces an earlier "later". */
    override fun later(delay: Duration) {
        work.enqueueUniqueWork(LATER, ExistingWorkPolicy.REPLACE, request(delay))
    }

    // No network constraint: CONNECTED needs a network with validated internet, and the home server is reachable
    // without (internet down, LAN only). The run checks the server itself and comes back later.
    private fun request(delay: Duration) = OneTimeWorkRequestBuilder<DownloadWorker>()
        .setInitialDelay(delay.toJavaDuration())
        .build()

    private companion object {
        const val NOW = "downloads"
        const val LATER = "downloads-later"
        const val KEY_OPEN_JOBS = "open_jobs"
    }
}
