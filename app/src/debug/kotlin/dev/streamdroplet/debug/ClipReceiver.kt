package dev.streamdroplet.debug

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log

class ClipReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        if (intent.getBooleanExtra("clear", false)) {
            clipboard.clearPrimaryClip()
            Log.i("StreamDroplet", "clip cleared")
            return
        }
        val text = String(Base64.decode(intent.getStringExtra("b64") ?: return, Base64.DEFAULT), Charsets.UTF_8)
        clipboard.setPrimaryClip(ClipData.newPlainText("StreamDroplet", text))
        Log.i("StreamDroplet", "clip set chars=${text.length}")
    }
}
