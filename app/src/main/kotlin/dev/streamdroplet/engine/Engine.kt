package dev.streamdroplet.engine

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import dev.streamdroplet.domain.Analysis
import dev.streamdroplet.domain.Argv
import dev.streamdroplet.domain.CollectionInfo
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.EngineVersion
import dev.streamdroplet.domain.Failures
import dev.streamdroplet.domain.MediaInfoParser
import dev.streamdroplet.signin.SessionStore
import java.io.BufferedInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal data class DownloadSpec(
    val url: String,
    val argv: List<String>,
    val processId: String,
    val workDir: File,
    val logFile: File,
    val request: DownloadRequest? = null,
    val claimedAtUtc: String? = null,
    val title: String? = null,
    val uploader: String? = null
)

internal data class EngineExit(val exitCode: Int, val stdout: String, val stderr: String, val canceled: Boolean = false)

internal enum class EngineWork { IDLE, CHECKING, SWITCHING, WAITING }

internal data class EngineState(
    val version: EngineVersion? = null,
    val previous: EngineVersion? = null,
    val work: EngineWork = EngineWork.IDLE,
    val result: EngineCheck? = null,
    val unavailable: Boolean = false,
)

internal fun readVersionFromZip(zipFile: File): EngineVersion? = try {
    BufferedInputStream(zipFile.inputStream()).use { input ->
        input.mark(128)
        val header = ByteArray(128)
        val count = input.read(header)
        val offset = (0..(count - 4)).firstOrNull { i ->
            header[i] == 0x50.toByte() && header[i + 1] == 0x4b.toByte() &&
                header[i + 2] == 0x03.toByte() && header[i + 3] == 0x04.toByte()
        } ?: return@use null
        input.reset()
        var skipped = 0
        while (skipped < offset) {
            val step = input.skip((offset - skipped).toLong()).toInt()
            if (step <= 0) return@use null
            skipped += step
        }
        val pattern = Regex("""^\s*__version__\s*=\s*(['"])([^'"]+)\1\s*(?:#.*)?$""")
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == "yt_dlp/version.py") {
                    return@use zip.bufferedReader().useLines { lines ->
                        lines.firstNotNullOfOrNull { line ->
                            pattern.matchEntire(line)?.groupValues?.get(2)?.let(EngineVersion::parse)
                        }
                    }
                }
                entry = zip.nextEntry
            }
            null
        }
    }
} catch (_: java.io.IOException) {
    null
}

internal suspend fun runCancellableUnderReadLock(
    lock: EngineLock,
    activeJobs: ConcurrentHashMap<String, Job>,
    processId: String,
    block: suspend () -> Unit
) {
    val child = SupervisorJob(coroutineContext.job)
    activeJobs[processId] = child
    try {
        if (child.isCancelled) throw CancellationException("Fast download canceled")
        lock.read { runBlocking(child) { block() } }
    } catch (error: Exception) {
        if (error !is CancellationException && child.isCancelled) {
            throw CancellationException("Fast download canceled")
        }
        throw error
    } finally {
        activeJobs.remove(processId, child)
        child.complete()
    }
}

internal class Engine private constructor(private val context: Context) {
    private val lock = EngineLock()
    private val host = object : EngineHost {
        override fun start() = readVersionBlocking()
        override fun probe() = probeVersion()
        override fun <T> exclusive(onWait: () -> Unit, action: () -> T): T = updateExclusive(onWait, action)
    }
    private val updater by lazy { EngineUpdater(context.noBackupFilesDir, host) }
    private val sessions by lazy { SessionStore.get(context) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val firstRunMarker = File(context.noBackupFilesDir, "engine/first-run-update")
    private val mutableState = MutableStateFlow(EngineState())
    private val activeFastJobs = ConcurrentHashMap<String, Job>()
    private var running: Deferred<EngineCheck>? = null
    @Volatile private var initialized = false
    @Volatile private var firstRunSettled = false
    @Volatile private var cachedVersion: EngineVersion? = null
    @Volatile private var cachedSessionRevision = -1L
    internal val extractionCache = ExtractionCache(File(context.cacheDir, "extractions"))
    internal val fastYoutube = FastYouTubeExtractor(cacheDir())
    private val fastDownloader by lazy { FastDownloader(ffmpegBinary(), ffmpegLibPath()) }

    val isInitialized: Boolean get() = initialized && firstRunSettled

    val state: StateFlow<EngineState> = mutableState.asStateFlow()

    suspend fun ready(): EngineVersion {
        val version = withContext(Dispatchers.IO) { start() }
        if (firstRunSettled) return version

        if (!withContext(Dispatchers.IO) { firstRunMarker.exists() }) {
            val result = checkForUpdate().await()
            if (result is EngineCheck.Updated || result is EngineCheck.UpToDate) withContext(Dispatchers.IO) {
                firstRunMarker.parentFile?.mkdirs()
                firstRunMarker.createNewFile()
            }
            Log.i("StreamDroplet", "engine first-run check result=${result.javaClass.simpleName} version=${result.version?.value}")
        }
        firstRunSettled = true
        return mutableState.value.version ?: version
    }

    suspend fun analyze(url: String): Analysis = analyzePage(url, window = null)

    private suspend fun analyzePage(url: String, window: IntRange?): Analysis {
        val startedAt = SystemClock.elapsedRealtime()
        try {
            val sessionRevision = currentSessionRevision()
            if (window == null) {
                val key = cacheKey(url, sessionRevision)
                val cached = withContext(Dispatchers.IO) {
                    fastYoutube.extract(url)?.copy(sourceKey = key)?.also {
                        warmUpAsync()
                        extractionCache.put(it)
                    }
                }
                if (cached != null) {
                    Log.i("StreamDroplet", "analysis ok ms=${SystemClock.elapsedRealtime() - startedAt} type=item")
                    return Analysis.Item(cached.info)
                }
            }

            val version = ready()
            val (json, stderr, usedCookies) = sessions.withAttemptCookies { cookies ->
                val args = if (window == null) Argv.analysis(cacheDir().path, cookies?.path)
                    else Argv.loadMore(cacheDir().path, window, cookies?.path)
                val request = YoutubeDLRequest(url).addCommands(args)
                val (out, err) = execute(request, "analysis-${UUID.randomUUID()}", debugCopy = cookies == null)
                Triple(out, err, cookies != null)
            }
            val analysis = withContext(Dispatchers.Default) { MediaInfoParser.parse(json, firstIndex = window?.first ?: 1) }
            if (analysis is Analysis.Item && analysis.info.formats.isEmpty()) {
                throw NoFormatsException(Failures.noFormatsOutput(stderr, analysis.info.liveStatus))
            }
            if (analysis is Analysis.Item && window == null) withContext(Dispatchers.IO) {
                val key = cacheKey(url, sessionRevision)
                val now = System.currentTimeMillis()
                val (streams, expiry) = parseYtDlpDirectStreams(json, now)
                lock.read {
                    if (cachedVersion == version && cachedSessionRevision == sessionRevision) synchronized(extractionCache) {
                        val file = if (usedCookies) null else extractionCache.saveInfoJson(key, json)
                        extractionCache.put(CachedExtraction(key, url, version, now, expiry, analysis.info, streams, file))
                    }
                }
            }
            val type = if (analysis is Analysis.Item) "item" else "collection"
            Log.i("StreamDroplet", "analysis ok ms=${SystemClock.elapsedRealtime() - startedAt} type=$type")
            return analysis
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.i("StreamDroplet", "analysis failed: ${error.javaClass.name}")
            throw error
        }
    }

    suspend fun loadMore(url: String, window: IntRange): CollectionInfo {
        val analysis = analyzePage(url, window)
        val page = checkNotNull(analysis as? Analysis.Collection) { "Load more returned a single item" }.info
        Log.i("StreamDroplet", "load more window=${window.first}:${window.last} entries=${page.entries.size}")
        return page
    }

    fun cacheDir(): File = File(context.noBackupFilesDir, "ytdlp-cache")

    private fun ffmpegBinary() = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so").path

    private fun ffmpegLibPath(): String {
        val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
        return listOf("ffmpeg", "python").joinToString(":") { File(packages, "$it/usr/lib").path }
    }

    private fun liveYtDlpFile() = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")

    private fun warmUpAsync() {
        if (initialized && firstRunSettled) return
        scope.launch { val _ = runCatching { ready() } }
    }

    private suspend fun currentSessionRevision(): Long {
        val revision = sessions.state.first().revision
        if (cachedSessionRevision != revision) {
            synchronized(extractionCache) {
                if (cachedSessionRevision != revision) {
                    if (cachedSessionRevision != -1L) extractionCache.clear()
                    cachedSessionRevision = revision
                }
            }
        }
        return revision
    }

    private fun cacheKey(url: String, sessionRevision: Long): String = "${extractionSourceKey(url)}|rev=$sessionRevision"

    fun appRoots(): List<String> = listOfNotNull(
        context.getExternalFilesDir(null),
        context.dataDir,
        File("/data/user/0/${context.packageName}"),
        File("/data/data/${context.packageName}"),
        File("/sdcard/Android/data/${context.packageName}/files")
    ).flatMap { listOf(it.path, it.canonicalPath) }.distinct()

    suspend fun download(
        spec: DownloadSpec,
        onFallback: (suspend () -> Boolean)? = null,
        onLine: (String) -> Unit
    ): EngineExit = withContext(Dispatchers.IO) {
        val version = start()
        val sessionRevision = currentSessionRevision()
        sessions.withAttemptCookies { cookies ->
            val argv = cookies?.let { Argv.cookies(it.path) + spec.argv } ?: spec.argv
            runDownload(spec, argv, version, sessionRevision, onFallback, onLine)
        }
    }

    private suspend fun runDownload(
        spec: DownloadSpec,
        argv: List<String>,
        version: EngineVersion,
        sessionRevision: Long,
        onFallback: (suspend () -> Boolean)?,
        onLine: (String) -> Unit
    ): EngineExit = withContext(Dispatchers.IO) {
        val key = cacheKey(spec.url, sessionRevision)
        File(spec.workDir, "tmp").mkdirs()
        spec.logFile.parentFile?.mkdirs()
        val roots = appRoots()
        spec.logFile.bufferedWriter().use { log ->
            var lastFlush = 0L
            fun writeLog(text: String) {
                log.appendLine(text)
                val now = SystemClock.elapsedRealtime()
                if (!text.startsWith("[sd] downloading ") || now - lastFlush >= 500) {
                    log.flush()
                    lastFlush = now
                }
            }

            suspend fun attempt(request: YoutubeDLRequest): EngineExit {
                ensureActive()
                File(spec.workDir, "outputs.txt").delete()
                File(spec.workDir, "playlist-index.txt").delete()
                val stdout = StringBuilder()
                var lineError: Exception? = null
                return try {
                    val response = runInterruptible {
                        lock.read {
                            YoutubeDL.getInstance().execute(request, spec.processId, false) { _, _, line ->
                                // The library calls this on its own reader thread. A throw there crashes the app or stalls yt-dlp.
                                try {
                                    stdout.appendLine(line)
                                    if (lineError == null) {
                                        writeLog(Argv.redact(line, roots))
                                        onLine(line)
                                    }
                                } catch (error: Exception) {
                                    lineError = error
                                }
                            }
                        }
                    }
                    lineError?.let { throw it }
                    EngineExit(response.exitCode, response.out, response.err)
                } catch (error: YoutubeDL.CanceledException) {
                    EngineExit(-1, stdout.toString(), "", canceled = true)
                } catch (error: YoutubeDLException) {
                    val stderr = error.message.orEmpty()
                    if (stderr.isNotBlank()) writeLog("--- stderr ---\n" + Argv.redact(stderr.trimEnd(), roots))
                    EngineExit(1, stdout.toString(), stderr)
                }
            }

            writeLog(Argv.formatArgvLogLine(argv + spec.url, roots))
            val request = spec.request
            var cached = extractionCache.get(key, version)
            if (request != null) {
                val stdout = StringBuilder()
                var fastSucceeded = false
                try {
                    runCancellableUnderReadLock(lock, activeFastJobs, spec.processId) {
                        var entry = cached
                        if (entry == null && extractYoutubeVideoId(spec.url) != null) {
                            entry = fastYoutube.extract(spec.url)?.copy(sourceKey = key)?.also {
                                synchronized(extractionCache) {
                                    if (cachedSessionRevision == sessionRevision) extractionCache.put(it)
                                }
                            }
                        }
                        if (entry != null) {
                            cached = entry
                            suspend fun resolvePlanOrProbe(current: CachedExtraction): FastPlan? {
                                resolveFastPlan(request, current)?.let { return it }
                                val probed = fastDownloader.resolveUnknownLengths(request, current)
                                if (probed === current) return null
                                cached = probed
                                synchronized(extractionCache) {
                                    if (extractionCache.get(key) === current) extractionCache.put(probed)
                                }
                                return resolveFastPlan(request, probed)
                            }

                            val plan = resolvePlanOrProbe(entry)
                            if (plan != null) {
                                val onForbiddenRefresh: (suspend () -> FastPlan?)? =
                                    if (entry.engineVersion == null && extractYoutubeVideoId(spec.url) != null) {
                                        {
                                            val refreshed = fastYoutube.extract(spec.url, refreshVisitor = true)
                                                ?.copy(sourceKey = key)
                                            if (refreshed != null) {
                                                cached = refreshed
                                                synchronized(extractionCache) {
                                                    if (cachedSessionRevision == sessionRevision) extractionCache.put(refreshed)
                                                }
                                                resolvePlanOrProbe(refreshed)
                                            } else {
                                                null
                                            }
                                        }
                                    } else null
                                fastDownloader.download(plan, spec, onForbiddenRefresh = onForbiddenRefresh) { line ->
                                    stdout.appendLine(line)
                                    writeLog(Argv.redact(line, roots))
                                    onLine(line)
                                }
                                fastSucceeded = true
                            }
                        }
                    }
                    if (fastSucceeded) return@use EngineExit(0, stdout.toString(), "")
                } catch (error: CancellationException) {
                    if (coroutineContext.isActive) return@use EngineExit(-1, stdout.toString(), "", canceled = true)
                    throw error
                } catch (error: Exception) {
                    ensureActive()
                    val reason = if (error is FastFallbackException) "${error.javaClass.simpleName}(${error.message})" else error.javaClass.simpleName
                    Log.i("StreamDroplet", "fast download fallback: $reason")
                    synchronized(extractionCache) {
                        if (extractionCache.get(key) === cached) extractionCache.invalidate(key)
                    }
                    // After an outage the job can wait for a network, and its next attempt resumes these bytes.
                    if (error !is TransferInterruptedException) File(spec.workDir, "tmp/sd-fast").deleteRecursively()
                    File(spec.workDir, "outputs.txt").delete()
                    File(spec.workDir, "playlist-index.txt").delete()
                    if (onFallback != null && !onFallback()) {
                        return@use EngineExit(-1, stdout.toString(), "", canceled = true)
                    }
                }
            }
            val file = cached?.infoJsonFile
            if (file != null && file.isFile) {
                val args = argv.dropLast(1) + listOf("--load-info-json", file.path)
                val exit = attempt(YoutubeDLRequest(emptyList()).addCommands(args))
                if (exit.exitCode == 0 || exit.canceled) return@use exit
                ensureActive()
                synchronized(extractionCache) {
                    if (extractionCache.get(key) === cached) extractionCache.invalidate(key)
                }
                if (onFallback != null && !onFallback()) {
                    return@use EngineExit(-1, exit.stdout, "", canceled = true)
                }
            }
            attempt(YoutubeDLRequest(spec.url).addCommands(argv))
        }
    }

    fun checkForUpdate(): Deferred<EngineCheck> = transaction(EngineWork.CHECKING) { updater.check(it) }

    fun usePrevious(): Deferred<EngineCheck> = transaction(EngineWork.SWITCHING) { updater.rollback(it) }

    private fun transaction(work: EngineWork, run: (onWait: () -> Unit) -> EngineCheck): Deferred<EngineCheck> = synchronized(this) {
        running?.takeIf { it.isActive }?.let { return it }
        mutableState.update { it.copy(work = work, result = null) }
        scope.async {
            val result = try {
                run { mutableState.update { it.copy(work = EngineWork.WAITING) } }
            } catch (error: Exception) {
                Log.w("StreamDroplet", "Engine update failed (${error.javaClass.simpleName})")
                EngineCheck.EngineUnavailable
            }
            val previous = runCatching { updater.previousVersion() }.getOrNull()
            mutableState.update {
                it.copy(
                    version = result.version ?: it.version,
                    previous = previous,
                    work = EngineWork.IDLE,
                    result = result,
                    unavailable = result is EngineCheck.EngineUnavailable,
                )
            }
            Log.i("StreamDroplet", "engine transaction result=${result.javaClass.simpleName} version=${result.version?.value}")
            result
        }.also { running = it }
    }

    fun cancel(processId: String, workDir: File): Boolean {
        val fastCanceled = activeFastJobs.remove(processId)?.let { it.cancel(); true } ?: false
        val destroyed = initialized && YoutubeDL.getInstance().destroyProcessById(processId)
        val clear = ProcessReaper.kill(workDir)
        if (destroyed || fastCanceled) Log.i("StreamDroplet", "engine destroyed process=$processId clear=$clear")
        return clear
    }

    private fun start(): EngineVersion = try {
        readVersionBlocking()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        mutableState.update { it.copy(unavailable = true) }
        throw EngineUnavailableException(error)
    }

    internal fun readVersionBlocking(): EngineVersion {
        lock.read { if (initialized) cachedVersion?.let { return it } }

        return lock.write {
            if (initialized) cachedVersion?.let { return@write it }

            val startedAt = SystemClock.elapsedRealtime()
            YoutubeDL.getInstance().init(context)
            FFmpeg.getInstance().init(context)
            updater.recover()
            val version = readVersionFromZip(liveYtDlpFile()) ?: probeVersion()
            cachedVersion = version
            initialized = true
            val previous = updater.previousVersion()
            mutableState.update { it.copy(version = version, previous = previous, unavailable = false) }
            val initMs = SystemClock.elapsedRealtime() - startedAt
            Log.i("StreamDroplet", "engine version=${version.value} previous=${previous?.value} initMs=$initMs")
            version
        }
    }

    private fun <T> updateExclusive(onWait: () -> Unit, action: () -> T): T = lock.write(onWait) {
        try {
            action()
        } catch (error: Exception) {
            initialized = false
            throw error
        } finally {
            cachedVersion = null
            extractionCache.clear()
        }
    }

    private suspend fun execute(request: YoutubeDLRequest, processId: String, debugCopy: Boolean): Pair<String, String> = suspendCancellableCoroutine { continuation ->
        val finished = AtomicBoolean()
        continuation.invokeOnCancellation {
            Dispatchers.IO.asExecutor().execute {
                while (!finished.get() && !YoutubeDL.getInstance().destroyProcessById(processId)) Thread.sleep(50)
            }
        }
        Dispatchers.IO.asExecutor().execute {
            val result = runCatching {
                lock.read {
                    if (!continuation.isActive) throw CancellationException("Analysis canceled before start")
                    val response = YoutubeDL.getInstance().execute(request, processId, null)
                    response.out to response.err.orEmpty()
                }.also { if (debugCopy) saveDebugCopy(it.first) }
            }
            finished.set(true)
            continuation.resumeWith(result)
        }
    }

    private fun saveDebugCopy(json: String) = saveDebugFile("last-analysis.json", json)

    private fun saveDebugFile(name: String, text: String) {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        File(context.cacheDir, "debug/$name").apply { parentFile?.mkdirs() }.writeText(text)
    }

    internal fun probeVersion(): EngineVersion {
        val request = YoutubeDLRequest(emptyList()).addOption("--version")
        val output = YoutubeDL.getInstance().execute(request).out.trim()
        return checkNotNull(EngineVersion.parse(output)) { "yt-dlp returned an invalid version" }
    }

    companion object {
        @Volatile private var instance: Engine? = null

        fun downloadProcessId(jobId: String, attempt: Int): String = "job-$jobId#$attempt"

        fun get(context: Context): Engine = instance ?: synchronized(this) {
            instance ?: Engine(context.applicationContext).also { instance = it }
        }
    }
}
