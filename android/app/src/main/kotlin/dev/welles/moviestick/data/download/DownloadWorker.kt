package dev.welles.moviestick.data.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dev.welles.moviestick.MovieStickApp
import dev.welles.moviestick.R
import dev.welles.moviestick.ui.MainActivity
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A download run in the background, with a notification while it transfers or waits (spec 6.3).
 *
 *  A run started while the app is visible (choosing, opening the app) becomes a foreground service. While files are
 *  still being made it stays one and polls, so the transfer later goes on with the screen off; Android forbids
 *  starting a foreground service in the background, and plain background work stops after about ten minutes. A run
 *  started in the background tries too, and without the service transfers within that limit and resumes later. */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = coroutineScope {
        // Another worker waits in the foreground and runs again soon itself (this is a run for a new choice or a
        // later run): nothing to do here.
        if (waiting.get()) return@coroutineScope Result.success()
        val runner = (applicationContext as MovieStickApp).container.downloads
        var showing = false
        var waitingHere = false
        val started = System.currentTimeMillis()

        suspend fun enterForeground(transfer: Transfer?): Boolean {
            if (showing) return true
            try {
                setForeground(foregroundInfo(applicationContext, transfer))
                showing = true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                // Started in the background (Android 12+ forbids a foreground service then).
            }
            return showing
        }

        val updates = launch {
            while (true) {
                delay(1_000)
                if (showing) {
                    applicationContext.getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, notification(applicationContext, runner.status.value.transfer))
                }
            }
        }
        try {
            while (true) {
                kicked.set(false)
                val result = runner.run(
                    // Waiting is capped: Android 15 allows data sync services 6 hours a day.
                    keepWaiting = { System.currentTimeMillis() - started < MAX_WAIT && enterForeground(null) },
                    foreground = { transfer -> enterForeground(transfer) },
                )
                if (result != RunResult.WAITING) break
                // Another worker that queued for the run meanwhile may wait already: one is enough.
                if (!waitingHere && !waiting.compareAndSet(false, true)) break
                waitingHere = true
                delay(POLL)
            }
        } finally {
            if (waitingHere) {
                waiting.set(false)
                // Asked for during the last run: a run of its own, so nothing asked for is lost.
                if (kicked.getAndSet(false)) (applicationContext as MovieStickApp).container.scheduler.now()
            }
            updates.cancel()
        }
        Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(applicationContext, null)

    companion object {
        const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 1
        private const val POLL = 30_000L
        /** A worker waits in the foreground and runs again soon by itself. */
        internal val waiting = java.util.concurrent.atomic.AtomicBoolean(false)
        /** A run was asked for while it waited: it runs once more before it ends. */
        internal val kicked = java.util.concurrent.atomic.AtomicBoolean(false)
        private const val MAX_WAIT = 4 * 60 * 60 * 1000L

        fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Übertragungen auf den Stick", NotificationManager.IMPORTANCE_LOW),
            )
        }

        private fun foregroundInfo(context: Context, transfer: Transfer?) =
            ForegroundInfo(NOTIFICATION_ID, notification(context, transfer), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        /** The transfer's progress, or without one the wait for the server. */
        private fun notification(context: Context, transfer: Transfer?) = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                when {
                    transfer == null -> "Wartet auf den Server"
                    transfer.remaining > 1 -> "${transfer.remaining} Titel werden übertragen"
                    else -> "Wird übertragen"
                },
            )
            .setContentText(transfer?.title ?: "Die Titel werden für den Stick vorbereitet")
            .setProgress(
                100,
                if (transfer != null && transfer.total > 0) (transfer.done * 100 / transfer.total).toInt() else 0,
                transfer == null || transfer.total <= 0,
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .build()
    }
}
