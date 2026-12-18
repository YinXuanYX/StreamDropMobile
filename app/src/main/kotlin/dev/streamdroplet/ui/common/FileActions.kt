package dev.streamdroplet.ui.common

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri

internal object FileActions {
    fun openIntent(uri: Uri, mimeType: String): Intent =
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeType).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun shareIntent(uri: Uri, mimeType: String, title: String): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            // createChooser copies this URI and the flag, so the share sheet can read the file for its preview.
            clipData = ClipData.newRawUri(title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Returns false when the file could not be opened. */
    fun open(context: Context, uri: String, mimeType: String): Boolean = start(context, openIntent(Uri.parse(uri), mimeType))

    /** Returns false when the file could not be shared. */
    fun share(context: Context, uri: String, mimeType: String, title: String): Boolean =
        start(context, shareIntent(Uri.parse(uri), mimeType, title))

    private fun start(context: Context, intent: Intent): Boolean {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (error: ActivityNotFoundException) {
            false
        } catch (error: SecurityException) {
            // Android throws this when the file was deleted outside the app, because there is nothing left to grant access to.
            false
        }
    }
}
