package dev.streamdroplet.debug

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.streamdroplet.queue.Notifications

/** Debug-only hook so proof scripts can fire the notification's real Cancel PendingIntent, including stale ones. */
class CancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val jobId = intent.getStringExtra(Notifications.EXTRA_JOB_ID) ?: return
        val attempt = intent.getIntExtra(Notifications.EXTRA_ATTEMPT, -1)
        if (attempt < 0) return
        val requireExisting = intent.getBooleanExtra("require_existing", true)
        val flags = PendingIntent.FLAG_IMMUTABLE or if (requireExisting) PendingIntent.FLAG_NO_CREATE else PendingIntent.FLAG_UPDATE_CURRENT
        val pending = PendingIntent.getService(context, 0, Notifications.cancelIntent(context, jobId, attempt), flags)
        if (pending == null) {
            Log.i("StreamDroplet", "debug cancel missing pending intent job=$jobId attempt=$attempt")
            resultCode = 2
            return
        }
        pending.send()
        Log.i("StreamDroplet", "debug cancel fired job=$jobId attempt=$attempt")
        resultCode = 1
    }
}
