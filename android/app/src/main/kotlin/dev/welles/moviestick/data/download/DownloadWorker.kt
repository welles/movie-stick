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

/** A download run in the background, with a notification while a file is transferred (spec 6.3). */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = coroutineScope {
        val runner = (applicationContext as MovieStickApp).container.downloads
        var showing = false
        val updates = launch {
            while (true) {
                delay(1_000)
                val transfer = runner.status.value.transfer
                if (showing && transfer != null) {
                    applicationContext.getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, notification(applicationContext, transfer))
                }
            }
        }
        try {
            runner.run { transfer ->
                try {
                    setForeground(foregroundInfo(applicationContext, transfer))
                    showing = true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    // Started in the background (Android 12+ forbids a foreground service then): runs without one,
                    // within WorkManager's time limit, and resumes in the next run.
                }
            }
        } finally {
            updates.cancel()
        }
        Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(applicationContext, Transfer("", "Movie Stick", 0, 0, 0))

    companion object {
        const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 1

        fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Übertragungen auf den Stick", NotificationManager.IMPORTANCE_LOW),
            )
        }

        private fun foregroundInfo(context: Context, transfer: Transfer) =
            ForegroundInfo(NOTIFICATION_ID, notification(context, transfer), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        private fun notification(context: Context, transfer: Transfer) = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (transfer.remaining > 1) "${transfer.remaining} Titel werden übertragen" else "Wird übertragen")
            .setContentText(transfer.title)
            .setProgress(100, if (transfer.total > 0) (transfer.done * 100 / transfer.total).toInt() else 0, transfer.total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .build()
    }
}
