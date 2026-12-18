package dev.streamdroplet

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import dev.streamdroplet.queue.DownloadService
import dev.streamdroplet.queue.JobRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class StreamDropletApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) = resumeQueue()
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /**
     * Continues work that a force stop, a dead process, or a refused restart left behind. A visible activity may start
     * a foreground service, and the service reconciles the jobs before it claims one.
     */
    private fun resumeQueue() {
        if (DownloadService.isRunning) return
        scope.launch {
            if (DownloadService.isRunning || !JobRepository.get(this@StreamDropletApp).hasUnfinished()) return@launch
            try {
                DownloadService.start(this@StreamDropletApp)
                Log.i("StreamDroplet", "app start resumed the queue")
            } catch (error: IllegalStateException) {
                Log.w("StreamDroplet", "queue not resumed: ${error.javaClass.name}")
            }
        }
    }
}
