package dev.streamdroplet.queue

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters

/**
 * Restarts the download service once a usable network is back, for jobs left by a service that stopped. WorkManager
 * keeps the work across process death and reboots.
 */
internal class QueueKickWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (DownloadService.isRunning || !JobRepository.get(applicationContext).hasUnfinished()) return Result.success()
        try {
            DownloadService.start(applicationContext)
            Log.i("StreamDroplet", "queue kick started the service")
        } catch (error: IllegalStateException) {
            // Android refuses a foreground service started from the background. A tap on this notification may start one.
            if (Build.VERSION.SDK_INT < 31 || error !is ForegroundServiceStartNotAllowedException) throw error
            Log.i("StreamDroplet", "queue kick refused, posting tap to continue")
            Notifications.postPaused(applicationContext)
        }
        return Result.success()
    }

    companion object {
        private const val NAME = "queue-kick"

        /** Wi-Fi only waits for an unmetered network, which matches the service's NET_CAPABILITY_NOT_METERED check. */
        fun networkType(wifiOnly: Boolean): NetworkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED

        fun enqueue(context: Context, wifiOnly: Boolean) {
            val request = OneTimeWorkRequestBuilder<QueueKickWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType(wifiOnly)).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
            Log.i("StreamDroplet", "queue kick enqueued wifiOnly=$wifiOnly")
        }
    }
}
