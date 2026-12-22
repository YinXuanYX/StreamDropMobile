package dev.streamdroplet.queue

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.StatFs
import android.os.SystemClock
import android.system.Os
import android.util.Log
import dev.streamdroplet.data.JobEntity
import dev.streamdroplet.data.appSettings
import dev.streamdroplet.domain.Argv
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.EngineVersion
import dev.streamdroplet.domain.Failure
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.Failures
import dev.streamdroplet.domain.JobEvent
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.Jobs
import dev.streamdroplet.domain.Progress
import dev.streamdroplet.domain.ProgressAggregator
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.domain.SessionState
import dev.streamdroplet.domain.TransferProgress
import dev.streamdroplet.domain.savedFolderForPath
import dev.streamdroplet.engine.DownloadSpec
import dev.streamdroplet.engine.Engine
import dev.streamdroplet.engine.EngineUnavailableException
import dev.streamdroplet.engine.failureOf
import dev.streamdroplet.signin.SessionStore
import dev.streamdroplet.storage.PublishResult
import dev.streamdroplet.storage.Publisher
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class DownloadService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val engine by lazy { Engine.get(this) }
    private val repository by lazy { JobRepository.get(this) }
    private val publisher by lazy { Publisher(this, repository) }
    private val network by lazy { NetworkMonitor(this) }
    @Volatile private var runnerJob: Job? = null
    @Volatile private var active: ActiveDownload? = null
    // Main thread only. The runner waits for these before it stops the service, so a cancel is never cut short.
    private val cancels = mutableListOf<Job>()
    private var latestStartId = 0
    private var reconciled = false
    // The Wi-Fi only value of the pending kick, or null when none is pending.
    private var kickWifiOnly: Boolean? = null
    @Volatile private var wifiOnly = false
    // Whether the runner stopped the service because no job was left. Any other stop enqueues the kick.
    private var drained = false
    private val wifiOnlyChanges: Flow<Boolean> by lazy { appSettings.map { it.wifiOnly }.distinctUntilChanged() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        Notifications.ensureChannels(this)
        Notifications.clearPaused(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == Notifications.ACTION_CANCEL) {
            val jobId = intent.getStringExtra(Notifications.EXTRA_JOB_ID)
            val attempt = intent.getIntExtra(Notifications.EXTRA_ATTEMPT, -1)
            cancels += serviceScope.launch {
                try {
                    if (jobId != null && attempt >= 0) cancel(jobId, attempt)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w("StreamDroplet", "cancel failed: ${error.javaClass.name}")
                } finally {
                    cancels.remove(coroutineContext[Job])
                    // The runner stops the service itself once the queue is empty.
                    if (runnerJob?.isActive != true && cancels.isEmpty()) stopSelfResult(latestStartId)
                }
            }
            return START_STICKY
        }

        try {
            startForeground(
                Notifications.ACTIVE_NOTIFICATION_ID,
                Notifications.buildActive(this, active?.job, active?.progress, waitingCount = 0),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } catch (error: IllegalStateException) {
            // Android 12 and later refuse to promote a service it re-created after the process died. A tap can start it.
            Log.i("StreamDroplet", "service not promoted, posting tap to continue: ${error.javaClass.name}")
            Notifications.postPaused(this)
            drained = true
            stopSelf()
            return START_NOT_STICKY
        }
        val running = runnerJob?.isActive == true
        if (running) serviceScope.launch { postActive() } else runnerJob = serviceScope.launch { runQueue() }
        // Android re-creates the service after the process dies, and reconcile then returns the job to the queue.
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // The runner cannot stop a running engine by itself, so the process ends here and the job goes back to the queue.
        active?.interrupt(Interruption.TIMEOUT)
        runnerJob?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        isRunning = false
        if (!drained) QueueKickWorker.enqueue(this, wifiOnly)
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun runQueue() {
        try {
            if (!reconciled) {
                // A CANCELING job left by a dead process may still have an orphaned ffmpeg.
                repository.reconcileOnStart().forEach { withContext(Dispatchers.IO) { finishCancel(it) } }
                sweepWorkDirs()
                reconciled = true
            }
            var version: EngineVersion? = null
            while (true) {
                val observedStartId = latestStartId
                wifiOnly = wifiOnlyChanges.first()
                val allowed = network.current.allowsDownloads(wifiOnly)
                repository.applyNetwork(allowed)
                // Publishing does not need the engine or the network, so neither can hold back a finished download.
                val publishing = repository.nextPublishing()
                if (publishing == null && allowed && version == null) {
                    version = try {
                        engine.ready()
                    } catch (error: EngineUnavailableException) {
                        val detail = Failures.detail(error.message.orEmpty(), engine.appRoots())
                        repository.failNextOnStartup(detail)?.let { Notifications.postResult(this, it, folder = null) }
                        null
                    }
                }
                val job = publishing ?: if (allowed && version != null) repository.claimNext(version) else null
                if (job != null) {
                    kickWifiOnly = null
                    runJob(job)
                    continue
                }
                val inFlight = cancels.filter { it.isActive }
                val waiting = repository.waitingForNetworkCount()
                if (inFlight.isNotEmpty()) {
                    inFlight.joinAll()
                } else if (waiting > 0) {
                    awaitNetwork(waiting, wifiOnly)
                } else if (stopSelfResult(observedStartId)) {
                    drained = true
                    break
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("StreamDroplet", "download queue stopped: ${error.javaClass.name}")
            stopSelf()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * Stays in the foreground while jobs wait for a network, so they resume without a tap. The kick worker covers a
     * process that dies meanwhile. The timeout lets a cancel or a new job end the wait.
     */
    private suspend fun awaitNetwork(waiting: Int, wifiOnly: Boolean) {
        Notifications.updateActive(this, Notifications.buildWaiting(this, waiting, wifiOnly))
        if (kickWifiOnly != wifiOnly) {
            QueueKickWorker.enqueue(this, wifiOnly)
            kickWifiOnly = wifiOnly
        }
        // A change of the Wi-Fi only switch ends the wait as well.
        withTimeoutOrNull(NETWORK_WAIT_MS) {
            combine(network.states(), wifiOnlyChanges) { state, wifiOnly -> state.allowsDownloads(wifiOnly) }.first { it }
        }
    }

    /** Deletes work directories that no job will use again, such as one left by a death between commit and delete. */
    private suspend fun sweepWorkDirs() {
        val dirs = withContext(Dispatchers.IO) { getExternalFilesDir("work")?.listFiles()?.filter { it.isDirectory } }.orEmpty()
        for (dir in dirs) {
            if (!workDirOrphaned(repository.find(dir.name)?.stage)) continue
            if (withContext(Dispatchers.IO) { dir.deleteRecursively() }) Log.i("StreamDroplet", "swept work dir job=${dir.name}")
        }
    }

    private suspend fun postActive() {
        val waitingCount = repository.waitingCount()
        withContext(Dispatchers.Main) {
            val download = active ?: return@withContext
            if (runnerJob?.isActive != true) return@withContext
            Notifications.updateActive(
                this@DownloadService,
                Notifications.buildActive(this@DownloadService, download.job, download.progress, waitingCount)
            )
        }
    }

    private suspend fun cancel(jobId: String, attempt: Int) {
        when (val result = repository.cancel(jobId, attempt)) {
            is CancelResult.Canceled -> {
                // A queued job can hold .part files from an earlier attempt.
                withContext(Dispatchers.IO) { workDir(jobId).deleteRecursively() }
                postActive()
            }
            is CancelResult.Canceling -> {
                val download = active?.takeIf { it.job.jobId == jobId && it.job.attempt == attempt }
                if (download != null) {
                    download.cancel()
                } else {
                    // No runner owns this attempt, so its process, if any, outlived the app process that started it.
                    withContext(Dispatchers.IO) { finishCancel(result.job) }
                }
            }
            CancelResult.Ignored -> Unit
        }
    }

    /** Stops every process in the job's work directory, deletes the directory, then records CANCELED. */
    private suspend fun finishCancel(job: JobEntity) {
        val workDir = workDir(job.jobId)
        if (!engine.cancel(Engine.downloadProcessId(job.jobId, job.attempt), workDir)) return
        if (!workDir.deleteRecursively()) {
            Log.w("StreamDroplet", "Cancel cleanup deferred for job=${job.jobId}")
            return
        }
        repository.finishCancel(job.jobId, job.attempt)
    }

    private fun workDir(jobId: String): File = File(checkNotNull(getExternalFilesDir("work")), jobId)

    private suspend fun runJob(job: JobEntity) {
        val download = ActiveDownload(job)
        // Set on the main thread before any suspension, so a cancel that saw this attempt also finds its runner.
        active = download
        val watcher = serviceScope.launch { pauseWhenMetered(download) }
        try {
            withContext(Dispatchers.IO) { download.run() }
        } finally {
            watcher.cancel()
            active = null
            download.done.complete(Unit)
            DownloadProgress.clear(job.jobId)
            withContext(NonCancellable + Dispatchers.IO) {
                if (download.canceled) {
                    finishCancel(download.job)
                } else {
                    download.interruption?.let { download.move(it.event) }
                }
            }
        }
    }

    /** With Wi-Fi only on, a metered network stops the transfer and keeps its .part files. Converting needs no data. */
    private suspend fun pauseWhenMetered(download: ActiveDownload) {
        combine(network.states(), wifiOnlyChanges, download.stageFlow) { state, wifiOnly, stage ->
            Triple(state, wifiOnly, stage)
        }.first { (state, wifiOnly, stage) -> pausesForWifi(stage, wifiOnly, state) }
        Log.i("StreamDroplet", "metered network, pausing job=${download.job.jobId} attempt=${download.job.attempt}")
        download.interrupt(Interruption.WIFI_LOST)
    }

    private suspend fun ActiveDownload.run() {
        val signedIn = SessionStore.get(this@DownloadService).state.first() is SessionState.SignedIn
        try {
            val request = Requests.decode(job.requestJson)
            val isRecovery = job.stage == JobStage.PUBLISHING
            if (!isRecovery) {
                val current = repository.find(job.jobId)
                if (current == null || current.attempt != job.attempt || current.stage != job.stage) return
                if (canceled) return
                report(stageChanged = true)
                spaceShortfall(job, workDir)?.let { detail ->
                    fail(Failures.of(FailureKind.NO_SPACE, detail, signedIn))
                    return
                }
                runEngine(this, request, workDir)
                if (canceled || interruption != null) return
                publisher.requireOutput(workDir)
                if (!move(JobEvent.EXITED_OK)) return
                report(stageChanged = true)
            } else {
                report(stageChanged = true)
            }
            when (val result = publisher.publish(job, request, workDir, isRecovery)) {
                is PublishResult.Saved ->
                    Notifications.postResult(this@DownloadService, job, savedFolderForPath(result.file.relativePath), skippedCover)
                PublishResult.RequeuedMissingWork -> Unit
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // A destroyed engine exits with an error, and a cancel or a pause must not read as a failure.
            if (canceled || interruption != null) return
            fail(engine.failureOf(error, signedIn))
        }
    }

    private suspend fun ActiveDownload.fail(failure: Failure) {
        val event = Jobs.failureEvent(failure.kind, network.current.allowsDownloads(wifiOnly))
        if (event == JobEvent.NETWORK_FAILED) {
            repository.transition(job.jobId, job.attempt, job.stage, event)
            return
        }
        if (repository.fail(job.jobId, job.attempt, job.stage, failure.kind, failure.detail)) {
            Notifications.postResult(this@DownloadService, job, folder = null)
        }
    }

    /**
     * Describes the shortfall when the work volume lacks the expected size plus 10 percent, or 500 MB when the size is
     * unknown. Bytes an earlier attempt already kept in .part files count as written.
     */
    private fun spaceShortfall(job: JobEntity, workDir: File): String? {
        val expected = job.bytesTotal?.takeIf { it > 0 }?.let { it + it / 10 } ?: UNKNOWN_SIZE_BYTES
        val needed = (expected - maxOf(job.bytesDone ?: 0, allocatedBytes(File(workDir, "tmp/sd-fast")))).coerceAtLeast(0)
        val free = StatFs(checkNotNull(workDir.parentFile).path).availableBytes
        return if (free < needed) "Not enough free space: $free bytes free, $needed bytes needed" else null
    }

    /** The .part files are sparse, so their length says nothing about the space they already use. */
    private fun allocatedBytes(dir: File): Long = dir.listFiles().orEmpty().sumOf { file ->
        runCatching { Os.stat(file.path).st_blocks * 512L }.getOrDefault(0L)
    }

    private suspend fun runEngine(download: ActiveDownload, request: DownloadRequest, workDir: File) {
        val job = download.job
        val claimedAtUtc = Argv.formatUtc(job.updatedAt)
        val argv = Argv.download(request, engine.cacheDir().path, workDir.path, claimedAtUtc)
        val logFile = File(filesDir, "logs/${job.jobId}.log")
        val spec = DownloadSpec(
            job.sourceUrl, argv, download.processId, workDir, logFile,
            request, claimedAtUtc, job.title, job.uploader
        )
        val exit = engine.download(
            spec = spec,
            onFallback = { download.onFallback() }
        ) { line -> runBlocking { download.onLine(line) } }
        if (exit.canceled || download.canceled || download.interruption != null) return
        check(exit.exitCode == 0) { exit.stderr.ifBlank { "yt-dlp exited with ${exit.exitCode}" } }
    }

    private inner class ActiveDownload(job: JobEntity) {
        private val stateLock = Any()
        @Volatile var job: JobEntity = job
            private set
        val stageFlow = MutableStateFlow(job.stage)
        @Volatile var progress = TransferProgress(job.bytesDone, job.bytesTotal)
            private set
        @Volatile var skippedCover = false
            private set
        @Volatile var canceled = false
            private set
        @Volatile var interruption: Interruption? = null
            private set
        val processId = Engine.downloadProcessId(job.jobId, job.attempt)
        val workDir = workDir(job.jobId)
        val done = CompletableDeferred<Unit>()
        private val aggregator = ProgressAggregator(job.bytesTotal)
        private var lastUiAt = 0L
        private var lastNotifAt = 0L
        private var lastDbAt = 0L

        /** Called on the main thread after the row moved to CANCELING. Kills the engine until the runner returns. */
        suspend fun cancel() {
            synchronized(stateLock) {
                if (canceled) return
                canceled = true
                job = job.copy(stage = JobStage.CANCELING)
                stageFlow.value = JobStage.CANCELING
            }
            postActive()
            withContext(Dispatchers.IO) { stopEngine() }
        }

        /** Stops the engine and keeps the .part files. The runner then moves the job on by [Interruption.event]. */
        fun interrupt(reason: Interruption) {
            synchronized(stateLock) {
                if (canceled || interruption != null) return
                interruption = reason
            }
            // Not in serviceScope: onTimeout destroys the service while the engine may still run.
            cleanupScope.launch { stopEngine() }
        }

        private suspend fun stopEngine() {
            // The process may not be registered yet, so destroy it again until the engine call returns.
            while (!done.isCompleted) {
                engine.cancel(processId, workDir)
                withTimeoutOrNull(RETRY_KILL_MS) { done.await() }
            }
        }

        suspend fun move(event: JobEvent): Boolean {
            val current = synchronized(stateLock) {
                if (canceled) return false
                job
            }
            val stage = repository.transition(current.jobId, current.attempt, current.stage, event) ?: return false
            return synchronized(stateLock) {
                if (canceled) return@synchronized false
                job = current.copy(stage = stage)
                stageFlow.value = stage
                true
            }
        }

        suspend fun onFallback(): Boolean {
            if (synchronized(stateLock) { canceled || interruption != null }) return false
            val currentStage = synchronized(stateLock) { job.stage }
            if (currentStage == JobStage.DOWNLOADING || currentStage == JobStage.PROCESSING) {
                if (!move(JobEvent.FALLBACK_TRANSFER)) return false
            }
            if (synchronized(stateLock) { canceled || interruption != null }) return false
            progress = aggregator.reset()
            report(stageChanged = true)
            if (synchronized(stateLock) { canceled || interruption != null }) return false
            val currentWifiOnly = wifiOnlyChanges.first()
            wifiOnly = currentWifiOnly
            val (stopped, latestStage) = synchronized(stateLock) {
                (canceled || interruption != null) to job.stage
            }
            if (stopped) return false
            if (pausesForWifi(latestStage, currentWifiOnly, network.current)) {
                Log.i("StreamDroplet", "metered network before fallback, pausing job=${job.jobId} attempt=${job.attempt}")
                interrupt(Interruption.WIFI_LOST)
                return false
            }
            return true
        }

        suspend fun onLine(line: String) {
            if (canceled) return
            if (Jobs.skippedCover(line)) skippedCover = true
            val stageChanged = Jobs.stageEventForLine(line)?.let { move(it) } ?: false
            val parsed = Progress.parse(line)
            if (parsed != null) progress = aggregator.onLine(parsed)
            if (stageChanged || parsed != null) report(stageChanged)
        }

        suspend fun report(stageChanged: Boolean) {
            if (canceled) return
            val now = SystemClock.elapsedRealtime()
            if (stageChanged || now - lastUiAt >= UI_INTERVAL_MS) {
                DownloadProgress.update(job.jobId, progress)
                lastUiAt = now
            }
            if (stageChanged || now - lastNotifAt >= NOTIFICATION_INTERVAL_MS) {
                postActive()
                lastNotifAt = now
            }
            if (stageChanged || now - lastDbAt >= DB_INTERVAL_MS) {
                repository.updateProgress(job.jobId, job.attempt, progress.bytesDone, progress.bytesTotal)
                lastDbAt = now
            }
        }
    }

    companion object {
        private const val UI_INTERVAL_MS = 250L
        private const val NOTIFICATION_INTERVAL_MS = 1_000L
        private const val DB_INTERVAL_MS = 5_000L
        private const val RETRY_KILL_MS = 200L
        private const val UNKNOWN_SIZE_BYTES = 500L * 1024 * 1024
        private const val NETWORK_WAIT_MS = 15_000L

        @Volatile var isRunning = false
            private set

        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun start(context: Context) {
            context.startForegroundService(Intent(context, DownloadService::class.java))
        }

        /** Cancel from the Downloads tab. The app is in the foreground, so a plain start is allowed. */
        fun cancel(context: Context, jobId: String, attempt: Int) {
            try {
                context.startService(Notifications.cancelIntent(context, jobId, attempt))
            } catch (error: IllegalStateException) {
                Log.w("StreamDroplet", "cancel not delivered: ${error.javaClass.name}")
            }
        }
    }
}
