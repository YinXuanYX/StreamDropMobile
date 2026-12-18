package dev.streamdroplet.queue

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import dev.streamdroplet.MainActivity
import dev.streamdroplet.R
import dev.streamdroplet.data.JobEntity
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.Jobs
import dev.streamdroplet.domain.Progress
import dev.streamdroplet.domain.SavedFolder
import dev.streamdroplet.domain.TransferProgress

internal object Notifications {
    const val ACTIVE_NOTIFICATION_ID = 1
    private const val PAUSED_NOTIFICATION_ID = 2
    const val ACTION_CANCEL = "dev.streamdroplet.action.CANCEL"
    const val EXTRA_JOB_ID = "job_id"
    const val EXTRA_ATTEMPT = "attempt"
    const val EXTRA_OPEN_TAB = "open_tab"
    const val TAB_DOWNLOADS = "downloads"

    private const val CHANNEL_DOWNLOADS = "downloads"
    private const val CHANNEL_RESULTS = "results"
    private const val PREFS = "streamdroplet_prefs"
    private const val ASKED_NOTIFICATIONS = "asked_notifications"
    private const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    fun ensureChannels(context: Context) {
        val channels = listOf(CHANNEL_DOWNLOADS to R.string.notif_channel_downloads, CHANNEL_RESULTS to R.string.notif_channel_results)
            .map { (id, name) ->
                NotificationChannel(id, context.getString(name), NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                }
            }
        manager(context).createNotificationChannels(channels)
    }

    fun buildActive(context: Context, job: JobEntity?, progress: TransferProgress?, waitingCount: Int): Notification {
        val transfer = progress.takeIf { job?.stage == JobStage.DOWNLOADING }
        val status = when (job?.stage) {
            JobStage.DOWNLOADING -> transfer?.let(Progress::formatMetrics) ?: context.getString(R.string.stage_downloading)
            JobStage.PROCESSING -> context.getString(R.string.stage_processing)
            JobStage.PUBLISHING -> context.getString(R.string.stage_publishing)
            JobStage.CANCELING -> context.getString(R.string.stage_canceling)
            else -> context.getString(R.string.stage_fetching)
        }
        val waiting = if (waitingCount > 0) context.getString(R.string.notif_waiting, waitingCount) else null
        val percent = transfer?.percent
        val builder = Notification.Builder(context, CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(job?.title ?: context.getString(R.string.stage_fetching))
            .setContentText(listOfNotNull(status, waiting).joinToString(" · "))
            .setContentIntent(openDownloads(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(
                Notification.Builder(context, CHANNEL_DOWNLOADS)
                    .setSmallIcon(R.drawable.ic_download)
                    .setContentTitle(context.getString(R.string.notif_public_title))
                    .build()
            )
        if (percent != null) builder.setProgress(100, percent, false) else builder.setProgress(0, 0, true)
        // Saving cannot be canceled, and a job that is already canceling needs no second button.
        if (job != null && job.stage in Jobs.cancelable) {
            builder.addAction(
                Notification.Action.Builder(null as Icon?, context.getString(R.string.notif_action_cancel), cancel(context, job)).build()
            )
        }
        return builder.build()
    }

    fun updateActive(context: Context, notification: Notification) = manager(context).notify(ACTIVE_NOTIFICATION_ID, notification)

    /** The service notification while every remaining job waits for a network, or for Wi-Fi with Wi-Fi only on. */
    fun buildWaiting(context: Context, waitingCount: Int, wifiOnly: Boolean): Notification =
        Notification.Builder(context, CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(context.getString(if (wifiOnly) R.string.stage_waiting_for_wifi else R.string.stage_waiting_for_network))
            .setContentText(context.getString(R.string.notif_waiting, waitingCount))
            .setContentIntent(openDownloads(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()

    /**
     * Android refused to start the service from the background. The tap opens Downloads, and an app in the foreground
     * may start the service, which StreamDropletApp does whenever an activity starts with work left.
     */
    fun postPaused(context: Context) {
        val notification = Notification.Builder(context, CHANNEL_RESULTS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(context.getString(R.string.notif_paused))
            .setContentIntent(openDownloads(context))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        manager(context).notify(PAUSED_NOTIFICATION_ID, notification)
    }

    fun clearPaused(context: Context) = manager(context).cancel(PAUSED_NOTIFICATION_ID)

    /** Says where the file was saved, or that the download failed when [folder] is null. */
    fun postResult(context: Context, job: JobEntity, folder: SavedFolder?, skippedCover: Boolean = false) {
        val text = when (folder) {
            SavedFolder.MOVIES -> R.string.notif_saved_movies
            SavedFolder.MUSIC -> R.string.notif_saved_music
            SavedFolder.DOWNLOADS -> R.string.notif_saved_downloads
            null -> R.string.notif_failed
        }
        val notification = Notification.Builder(context, CHANNEL_RESULTS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(job.title ?: Uri.parse(job.sourceUrl).host ?: context.getString(R.string.app_name))
            .setContentText(context.getString(if (skippedCover) R.string.notif_saved_without_cover else text))
            .setContentIntent(openDownloads(context))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        manager(context).notify(1000 + (job.jobId.hashCode() and 0x7fffffff) % 100_000, notification)
    }

    fun needsNotificationPrompt(context: Context): Boolean = Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
        !prefs(context).getBoolean(ASKED_NOTIFICATIONS, false)

    fun markNotificationPrompted(context: Context) = prefs(context).edit().putBoolean(ASKED_NOTIFICATIONS, true).apply()

    private fun openDownloads(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).putExtra(EXTRA_OPEN_TAB, TAB_DOWNLOADS),
        PENDING_INTENT_FLAGS
    )

    // Extras do not tell two PendingIntents apart. The identifier keeps an old notification from canceling a newer job.
    private fun cancel(context: Context, job: JobEntity): PendingIntent =
        PendingIntent.getService(context, 0, cancelIntent(context, job.jobId, job.attempt), PENDING_INTENT_FLAGS)

    /** The intent behind the notification's Cancel, and behind Cancel in the Downloads tab. */
    fun cancelIntent(context: Context, jobId: String, attempt: Int): Intent =
        Intent(context, DownloadService::class.java)
            .setAction(ACTION_CANCEL)
            .setIdentifier("$jobId#$attempt")
            .putExtra(EXTRA_JOB_ID, jobId)
            .putExtra(EXTRA_ATTEMPT, attempt)

    private fun manager(context: Context): NotificationManager = context.getSystemService(NotificationManager::class.java)

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
