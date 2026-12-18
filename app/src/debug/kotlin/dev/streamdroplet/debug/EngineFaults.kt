package dev.streamdroplet.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import android.util.Log
import dev.streamdroplet.domain.EngineVersion
import dev.streamdroplet.domain.Sha256
import dev.streamdroplet.engine.EngineFaultHook
import dev.streamdroplet.engine.UpdateFault

/** Debug-only faults for the next engine update or rollback, armed by proof scripts. Each one fires once. */
internal enum class EngineFaults(val key: String) : UpdateFault {
    /** The downloaded engine's digest no longer matches SHA2-256SUMS. */
    HASH_MISMATCH("hash_mismatch") {
        override fun downloaded(digest: Sha256): Sha256 =
            checkNotNull(Sha256.parse(digest.value.map { if (it == '0') '1' else '0' }.joinToString("")))
    },

    /** The probe after the swap reports a version other than the release tag. */
    BAD_PROBE("bad_probe") {
        override fun probedAfterSwap(version: EngineVersion?): EngineVersion? = null
    },

    /** The process dies right after the candidate replaces the live file, before the journal says SWAPPED. */
    KILL_MID_SWAP("kill_mid_swap") {
        override fun renamed() {
            Log.i("StreamDroplet", "debug engine fault kill_mid_swap firing")
            Process.killProcess(Process.myPid())
        }
    };

    companion object {
        fun of(key: String?): EngineFaults? = entries.firstOrNull { it.key == key }
    }
}

/** `adb shell am broadcast -n dev.streamdroplet/.debug.EngineFaultReceiver -a dev.streamdroplet.debug.ENGINE_FAULT --es fault bad_probe` */
class EngineFaultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra("fault")
        val fault = EngineFaults.of(key)
        if (fault == null && key != "none") {
            Log.i("StreamDroplet", "debug engine fault unknown=$key")
            resultCode = 2
            return
        }
        EngineFaultHook.armed = fault
        Log.i("StreamDroplet", "debug engine fault armed=${fault?.key ?: "none"}")
        resultCode = 1
    }
}
