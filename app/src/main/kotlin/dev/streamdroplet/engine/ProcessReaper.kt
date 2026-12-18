package dev.streamdroplet.engine

import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Kills every process of this app whose command line names a work directory.
 * Destroying yt-dlp leaves its ffmpeg child running, and only the work path ties that child to the job.
 */
internal object ProcessReaper {
    private const val TIMEOUT_MS = 5_000L
    private const val POLL_MS = 50L

    /** Returns true when no matching process is left. */
    fun kill(workDir: File): Boolean {
        val paths = listOfNotNull(workDir.absolutePath, runCatching { workDir.canonicalPath }.getOrNull())
            .map { it.trimEnd('/') }
            .filter { it.isNotEmpty() }
            .distinct()
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        val killed = mutableSetOf<Int>()
        while (true) {
            val matches = matching(paths)
            if (matches.isEmpty()) {
                if (killed.isNotEmpty()) Log.i("StreamDroplet", "reaper killed=${killed.size}")
                return true
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                Log.w("StreamDroplet", "reaper gave up with ${matches.size} processes left")
                return false
            }
            matches.forEach { pid ->
                Process.killProcess(pid)
                killed += pid
            }
            SystemClock.sleep(POLL_MS)
        }
    }

    private fun matching(paths: List<String>): List<Int> {
        val self = Process.myPid()
        val uid = Process.myUid()
        val pids = File("/proc").list()?.mapNotNull { it.toIntOrNull() } ?: return emptyList()
        return pids.filter { pid -> pid != self && ownerOf(pid) == uid && commandLine(pid)?.let { line -> paths.any(line::contains) } == true }
    }

    private fun ownerOf(pid: Int): Int? = try {
        File("/proc/$pid/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("Uid:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
        }
    } catch (_: IOException) {
        // The process ended between the listing and the read.
        null
    }

    // Arguments are separated by NUL bytes. A zombie has an empty command line, so it never matches.
    private fun commandLine(pid: Int): String? = try {
        File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8).replace('\u0000', ' ')
    } catch (_: IOException) {
        null
    }
}
