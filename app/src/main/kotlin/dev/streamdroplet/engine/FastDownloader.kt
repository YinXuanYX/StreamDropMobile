package dev.streamdroplet.engine

import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.FormatSelector
import dev.streamdroplet.domain.MediaInfo
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.StreamPick
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.codecName
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

internal class FastFallbackException(message: String, val httpStatus: Int? = null) : Exception(message)

/** The network or server stayed unusable for the whole retry window. The bytes on disk are still good for a resume. */
internal class TransferInterruptedException(cause: IOException) : IOException(cause.message, cause)

private class RepresentationMismatchException(val formatId: String) : Exception("Representation mismatch for stream $formatId")

private class UnverifiableRepresentationException(val formatId: String) : Exception("Unverifiable representation for stream $formatId")

private class StorageWriteException(val ioCause: IOException) : Exception(ioCause.message, ioCause)

private fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
    a.scheme.equals(b.scheme, ignoreCase = true) &&
        a.host.equals(b.host, ignoreCase = true) &&
        a.port == b.port

private val safeCrossOriginHeaders = setOf(
    "range", "accept-encoding", "accept", "accept-language", "user-agent"
)

private val transportHeaders = setOf(
    "host", "connection", "content-length", "transfer-encoding"
)

/**
 * Names the file behind a URL. Signatures and expiry change on every extraction, so only the path counts. YouTube serves
 * every file from one path on interchangeable hosts and names the file in the query, so [origin] is null there.
 */
private data class ResourceId(val origin: String?, val key: String)

private val youtubeIdentityParams = listOf("itag", "lmt", "clen")

private fun resourceIdOf(url: HttpUrl): ResourceId {
    if (url.host.endsWith(".googlevideo.com") && youtubeIdentityParams.all { url.queryParameter(it) != null }) {
        val identity = (youtubeIdentityParams + "xtags").joinToString("&") { "$it=${url.queryParameter(it).orEmpty()}" }
        return ResourceId(origin = null, key = sha256Hex("googlevideo.com${url.encodedPath}?$identity"))
    }
    return ResourceId(sha256Hex("${url.scheme}://${url.host}:${url.port}"), sha256Hex(url.encodedPath))
}

private fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private fun parseStrongEtag(header: String?): String? {
    val trimmed = header?.trim()?.takeIf { it.isNotEmpty() && '\r' !in it && '\n' !in it } ?: return null
    if (trimmed.startsWith("W/", ignoreCase = true)) return null
    return trimmed
}

private fun parseLastModified(header: String?): String? =
    header?.trim()?.takeIf { it.isNotEmpty() && '\r' !in it && '\n' !in it }

internal fun parseRetryAfterMs(header: String?, nowMs: Long = System.currentTimeMillis(), maxMs: Long = 15_000L): Long? {
    val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    value.toLongOrNull()?.let { seconds ->
        return if (seconds <= 0L) 0L else minOf(maxMs, seconds.coerceAtMost(Long.MAX_VALUE / 1000L) * 1000L)
    }
    return try {
        val targetMs = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        (targetMs - nowMs).coerceIn(0L, maxMs)
    } catch (_: DateTimeParseException) {
        null
    }
}

private fun atomicWriteText(target: File, content: String) {
    val parent = target.parentFile
    if (parent != null && !parent.exists()) parent.mkdirs()
    val tmp = File(parent, "${target.name}.tmp")
    var moved = false
    try {
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        moved = true
    } finally {
        if (!moved) tmp.delete()
    }
}

internal sealed interface FastPlan {
    val info: MediaInfo

    data class Video(
        val output: OutputChoice.Video,
        val video: DirectStream,
        val audio: DirectStream?,
        val encodeAudioToAac: Boolean,
        override val info: MediaInfo
    ) : FastPlan

    data class Audio(
        val output: OutputChoice.Audio,
        val audio: DirectStream,
        val coverUrl: String?,
        override val info: MediaInfo
    ) : FastPlan
}

internal fun planChunks(totalBytes: Long, maxChunkBytes: Long = 4L shl 20): List<LongRange> {
    if (totalBytes <= 0) return emptyList()
    if (totalBytes <= 1_572_864L) return listOf(0L until totalBytes)
    require(maxChunkBytes > 0)
    val chunkSize = if (totalBytes <= maxChunkBytes) {
        (totalBytes - 1) / 2 + 1
    } else {
        minOf(maxChunkBytes, maxOf(1L shl 20, (totalBytes - 1) / 6 + 1))
    }
    val count = (totalBytes - 1) / chunkSize + 1
    require(count <= Int.MAX_VALUE)
    return object : AbstractList<LongRange>() {
        override val size = count.toInt()
        override fun get(index: Int): LongRange {
            if (index !in indices) throw IndexOutOfBoundsException()
            val start = index * chunkSize
            return start until (start + minOf(chunkSize, totalBytes - start))
        }
    }
}

internal fun planInitialSegments(totalBytes: Long): List<LongRange> =
    if (totalBytes <= 16L shl 20) planChunks(totalBytes, 4L shl 20)
    else planChunks(totalBytes, 8L shl 20)

internal data class ContentRange(val start: Long, val end: Long, val total: Long)

private val rangePattern = Regex("""bytes ([0-9]+)-([0-9]+)/([0-9]+)""")

internal fun parseContentRange(header: String?): ContentRange? {
    val fields = rangePattern.matchEntire(header ?: return null)?.groupValues ?: return null
    val start = fields[1].toLongOrNull() ?: return null
    val end = fields[2].toLongOrNull() ?: return null
    val total = fields[3].toLongOrNull() ?: return null
    return ContentRange(start, end, total).takeIf { start <= end && end < total }
}

internal fun sanitizeOutputFilename(
    title: String?,
    fallbackId: String,
    ext: String,
    defaultStem: String = "video"
): String {
    fun clean(value: String) = value.filterNot { it.isISOControl() }
        .replace(Regex("""[/\\:*?"<>|]"""), "_").replace(Regex("""\s+"""), " ").trim('.', ' ')

    val stem = clean(title.orEmpty()).ifBlank { clean(fallbackId) }.ifBlank { defaultStem }
    val suffix = ".$ext"
    val bytes = stem.toByteArray()
    var end = minOf(bytes.size, 150 - suffix.toByteArray().size)
    while (end < bytes.size && (bytes[end].toInt() and 0xc0) == 0x80) end--
    return String(bytes, 0, end, Charsets.UTF_8).trimEnd('.', ' ') + suffix
}

private val mp4VideoCodecs = setOf("H.264", "HEVC", "VP9", "AV1")
private val safeFormatId = Regex("[A-Za-z0-9._+-]{1,180}")

private fun resolveVideoPick(request: DownloadRequest, cached: CachedExtraction): StreamPick? {
    val output = request.output as? OutputChoice.Video ?: return null
    if (request.embedCover && output.container.holdsCover) return null
    return request.streams ?: run {
        val options = FormatSelector.options(cached.info).video[output.container].orEmpty()
        val quality = output.quality
        val selected = options.find { it.quality == quality }
            ?: options.filter { (it.quality.tier ?: Int.MAX_VALUE) < (quality.tier ?: Int.MAX_VALUE) }
                .maxByOrNull { it.quality.tier ?: 0 }
            ?: FormatSelector.defaultQuality(options)?.let { default -> options.find { it.quality == default } }
        selected?.pick
    }
}

private fun isFastStreamBaseEligible(stream: DirectStream): Boolean =
    stream.isDirectHttp && stream.url.toHttpUrlOrNull() != null && safeFormatId.matches(stream.formatId)

private fun isAacCodec(codec: String?): Boolean =
    codec != null && (codec.startsWith("mp4a", ignoreCase = true) || codec.startsWith("aac", ignoreCase = true))

private fun isMp3Codec(codec: String?): Boolean =
    codec != null && (codec.equals("mp3", ignoreCase = true) || codec.startsWith("mp3.", ignoreCase = true))

private fun isValidAudioOutput(output: OutputChoice.Audio): Boolean {
    val bitrate = output.bitrateKbps
    return when (output.format) {
        AudioFormat.MP3 -> bitrate != null && bitrate > 0
        AudioFormat.M4A -> bitrate == null || bitrate > 0
        AudioFormat.OPUS, AudioFormat.FLAC, AudioFormat.WAV -> bitrate == null
    }
}

private data class AudioCandidate(
    val output: OutputChoice.Audio,
    val audio: DirectStream,
    val coverUrl: String?
)

private fun resolveAudioCandidate(request: DownloadRequest, cached: CachedExtraction): AudioCandidate? {
    val output = request.output as? OutputChoice.Audio ?: return null
    if (!isValidAudioOutput(output)) return null
    val coverUrl = if (request.embedCover && output.format.holdsCover) {
        if (output.format == AudioFormat.OPUS) return null
        cached.info.thumbnailUrl?.takeIf { it.toHttpUrlOrNull() != null } ?: return null
    } else {
        null
    }
    val explicitPick = request.streams
    val audioId = if (explicitPick != null) {
        explicitPick.audioId ?: return null
    } else {
        val options = FormatSelector.options(cached.info).audio[output.format].orEmpty()
        (options.find { it.bitrateKbps == output.bitrateKbps }
            ?: options.firstOrNull { it.bitrateKbps != null }
            ?: options.firstOrNull())?.sourceId ?: return null
    }
    val audio = cached.streamsById[audioId] ?: return null
    if (!isFastStreamBaseEligible(audio)) return null
    if (output.format == AudioFormat.M4A && output.bitrateKbps == null && !isAacCodec(audio.acodec)) {
        return null
    }
    return AudioCandidate(output, audio, coverUrl)
}

private fun isContainerCompatible(
    output: OutputChoice.Video,
    pick: StreamPick,
    video: DirectStream,
    audio: DirectStream?
): Boolean = when (output.container) {
    VideoContainer.MP4 -> {
        if (codecName(video.vcodec) !in mp4VideoCodecs) {
            false
        } else {
            val codec = if (audio != null) audio.acodec else video.acodec
            if (audio != null || codec != null) {
                isAacCodec(codec) || (pick.encodeAudioToAac && audio != null)
            } else {
                true
            }
        }
    }
    VideoContainer.MKV -> true
    VideoContainer.WEBM -> video.ext == "webm" && (audio == null || audio.ext == "webm")
}

internal fun resolveFastPlan(request: DownloadRequest, cached: CachedExtraction): FastPlan? =
    when (val output = request.output) {
        is OutputChoice.Video -> {
            val pick = resolveVideoPick(request, cached) ?: return null
            fun resolve(id: String) = cached.streamsById[id]?.takeIf {
                isFastStreamBaseEligible(it) && (it.contentLength ?: 0) > 0
            }
            val video = resolve(pick.videoId ?: return null) ?: return null
            val audio = pick.audioId?.let { resolve(it) ?: return null }
            if (audio?.formatId.equals(video.formatId, ignoreCase = true)) return null
            if (!isContainerCompatible(output, pick, video, audio)) return null
            FastPlan.Video(output, video, audio, pick.encodeAudioToAac && audio != null, cached.info)
        }
        is OutputChoice.Audio -> {
            val candidate = resolveAudioCandidate(request, cached) ?: return null
            if ((candidate.audio.contentLength ?: 0L) <= 0L) return null
            FastPlan.Audio(candidate.output, candidate.audio, candidate.coverUrl, cached.info)
        }
    }

internal fun buildFfmpegAudioArgs(
    ffmpegPath: String,
    audioFile: File,
    coverFile: File?,
    outputFile: File,
    format: AudioFormat,
    bitrateKbps: Int?,
    sourceAcodec: String?,
    embedMetadata: Boolean,
    title: String?,
    uploader: String?,
    webpageUrl: String?
): List<String> = buildList {
    addAll(listOf(ffmpegPath, "-y", "-hide_banner", "-loglevel", "error", "-nostdin", "-i", audioFile.path))
    if (coverFile != null) addAll(listOf("-i", coverFile.path))
    addAll(listOf("-map", "0:a:0"))
    if (coverFile != null) addAll(listOf("-map", "1:v:0"))
    when (format) {
        AudioFormat.M4A -> {
            if (bitrateKbps == null) {
                addAll(listOf("-c:a", "copy"))
            } else {
                addAll(listOf("-c:a", "aac", "-b:a", "${bitrateKbps}k"))
            }
        }
        AudioFormat.MP3 -> {
            if (isMp3Codec(sourceAcodec)) {
                addAll(listOf("-c:a", "copy", "-id3v2_version", "3"))
            } else {
                val kbps = requireNotNull(bitrateKbps) { "MP3 requires bitrateKbps" }
                addAll(listOf("-c:a", "libmp3lame", "-b:a", "${kbps}k", "-id3v2_version", "3"))
            }
        }
        AudioFormat.FLAC -> addAll(listOf("-c:a", "flac"))
        AudioFormat.WAV -> addAll(listOf("-c:a", "pcm_s16le"))
        AudioFormat.OPUS -> {
            if (sourceAcodec.equals("opus", ignoreCase = true)) {
                addAll(listOf("-c:a", "copy"))
            } else {
                addAll(listOf("-c:a", "libopus"))
            }
        }
    }
    if (coverFile != null) {
        addAll(listOf("-c:v", "mjpeg", "-disposition:v:0", "attached_pic"))
    }
    fun metadata(key: String, value: String?) {
        if (!value.isNullOrBlank()) {
            addAll(listOf("-metadata", "$key=$value"))
            if (format == AudioFormat.OPUS) {
                addAll(listOf("-metadata:s:a:0", "$key=$value"))
            }
        }
    }
    if (embedMetadata) {
        metadata("title", title)
        metadata("artist", uploader)
        metadata("comment", webpageUrl)
    }
    add(outputFile.path)
}

internal fun buildFfmpegMuxArgs(
    ffmpegPath: String,
    videoFile: File,
    audioFile: File?,
    outputFile: File,
    container: VideoContainer,
    encodeAudioToAac: Boolean,
    hasAudio: Boolean,
    embedMetadata: Boolean,
    title: String?,
    uploader: String?,
    webpageUrl: String?,
    claimedAtUtc: String?
): List<String> = buildList {
    addAll(listOf(ffmpegPath, "-y", "-hide_banner", "-loglevel", "error", "-nostdin", "-i", videoFile.path))
    if (audioFile != null) {
        addAll(listOf("-i", audioFile.path, "-map", "0:v:0", "-map", "1:a:0"))
    } else {
        addAll(listOf("-map", "0"))
    }
    addAll(listOf("-c:v", "copy"))
    if (hasAudio) {
        if (encodeAudioToAac) addAll(listOf("-c:a", "aac", "-b:a", "192k"))
        else addAll(listOf("-c:a", "copy"))
    }
    fun metadata(key: String, value: String?) {
        if (!value.isNullOrBlank()) addAll(listOf("-metadata", "$key=$value"))
    }
    if (embedMetadata) {
        metadata("title", title)
        metadata("artist", uploader)
        metadata("comment", webpageUrl)
    }
    if (container == VideoContainer.MP4) metadata("creation_time", claimedAtUtc)
    add(outputFile.path)
}

private val LongRange.byteCount: Long get() = last - first + 1

private class StreamProgress(val stream: DirectStream) {
    val total = requireNotNull(stream.contentLength)
    val done = AtomicLong()
    @Volatile var resumed = 0L
    var finished = false
    val started = System.nanoTime()
}

private class Reporter(
    private val streams: List<StreamProgress>,
    private val emitLine: (String) -> Unit
) {
    private val undelivered = ConcurrentLinkedQueue<Pair<StreamProgress, Boolean>>()
    private val events = Channel<Pair<StreamProgress, Boolean>>(Channel.UNLIMITED) { undelivered.add(it) }

    fun notify(progress: StreamProgress) {
        val _ = events.trySend(progress to false)
    }

    fun finish(progress: StreamProgress) {
        val _ = events.trySend(progress to true)
    }

    fun close() {
        val _ = events.close()
    }

    suspend fun run() {
        while (true) {
            val pending = undelivered.poll()
            if (pending != null) {
                emit(pending.first, pending.second)
                continue
            }
            val result = withTimeoutOrNull(200) { events.receiveCatching() }
            if (result == null) {
                for (stream in streams) emit(stream, finish = false)
            } else {
                val (progress, finish) = result.getOrNull() ?: break
                emit(progress, finish)
            }
        }
        while (true) {
            val pending = undelivered.poll() ?: break
            emit(pending.first, pending.second)
        }
    }

    private fun emit(progress: StreamProgress, finish: Boolean): Unit = with(progress) {
        val bytes = done.get()
        if (finished || bytes == 0L) return
        val elapsed = (System.nanoTime() - started).coerceAtLeast(1_000_000)
        val speed = ((bytes - resumed) * 1e9 / elapsed).toLong()
        val eta = if (speed > 0) (total - bytes) / speed else 0L
        val id = stream.formatId
        if (finish) {
            finished = true
            emitLine("[sd] finished $total $total NA $speed NA $id")
        } else {
            emitLine("[sd] downloading $bytes $total NA $speed $eta $id")
        }
    }
}

internal class FastDownloader(
    private val ffmpegPath: String,
    private val ffmpegLibPath: String,
    private val client: OkHttpClient = defaultClient,
    private val maxWorkers: Int = MAX_WORKERS,
    private val retryWindowMs: Long = RETRY_WINDOW_MS,
    private val openSidecar: (File) -> OutputStream = { FileOutputStream(it, true) }
) {
    init {
        require(maxWorkers in 1..MAX_WORKERS) { "maxWorkers must be in 1..$MAX_WORKERS" }
    }

    suspend fun download(
        plan: FastPlan,
        spec: DownloadSpec,
        onForbiddenRefresh: (suspend () -> FastPlan?)? = null,
        emitLine: (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        val fastDir = File(spec.workDir, "tmp/sd-fast")
        var staged = stagedOutputFile(fastDir, plan)
        try {
            when (plan) {
                is FastPlan.Video -> {
                    var activePlan: FastPlan.Video = plan
                    val (video, audio) = retryingForbidden(
                        refresh = onForbiddenRefresh?.let { { (it() as? FastPlan.Video)?.also { fresh -> activePlan = fresh } != null } }
                    ) { refreshed ->
                        transfer(activePlan, fastDir, verifyIdentityOnResume = refreshed, emitLine = emitLine)
                    }
                    val container = activePlan.output.container
                    val title = activePlan.info.title ?: spec.title
                    val output = File(spec.workDir, sanitizeOutputFilename(title, activePlan.info.id, container.ext))
                    staged = stagedOutputFile(fastDir, activePlan)
                    emitLine("[sdpp] Merger started")
                    val args = buildFfmpegMuxArgs(
                        ffmpegPath, video, audio, staged, container, activePlan.encodeAudioToAac,
                        audio != null || activePlan.video.acodec != null, spec.request?.embedMetadata == true,
                        title, activePlan.info.uploader ?: spec.uploader, activePlan.info.webpageUrl ?: spec.url, spec.claimedAtUtc
                    )
                    if (mux(args) != 0 || !staged.isFile || staged.length() == 0L || !moveStagedOutput(staged, output)) {
                        throw FastFallbackException("Mux failed")
                    }
                    fastDir.deleteRecursively()
                    emitLine("[sdpp] Merger finished")
                    File(spec.workDir, "outputs.txt").writeText(output.canonicalPath + "\n")
                    File(spec.workDir, "playlist-index.txt").writeText("NA\n")
                }
                is FastPlan.Audio -> {
                    var activePlan: FastPlan.Audio = plan
                    val (audio, cover) = retryingForbidden(
                        refresh = onForbiddenRefresh?.let { { (it() as? FastPlan.Audio)?.also { fresh -> activePlan = fresh } != null } }
                    ) { refreshed ->
                        transfer(activePlan, fastDir, verifyIdentityOnResume = refreshed, emitLine = emitLine)
                    }
                    val format = activePlan.output.format
                    val title = activePlan.info.title ?: spec.title
                    val output = File(
                        spec.workDir,
                        sanitizeOutputFilename(title, activePlan.info.id, format.ext, defaultStem = "audio")
                    )
                    staged = stagedOutputFile(fastDir, activePlan)
                    emitLine("[sdpp] ExtractAudio started")
                    val args = buildFfmpegAudioArgs(
                        ffmpegPath, audio, cover, staged, format, activePlan.output.bitrateKbps,
                        activePlan.audio.acodec, spec.request?.embedMetadata == true,
                        title, activePlan.info.uploader ?: spec.uploader, activePlan.info.webpageUrl ?: spec.url
                    )
                    if (mux(args) != 0 || !staged.isFile || staged.length() == 0L || !moveStagedOutput(staged, output)) {
                        throw FastFallbackException("ExtractAudio failed")
                    }
                    fastDir.deleteRecursively()
                    emitLine("[sdpp] ExtractAudio finished")
                    File(spec.workDir, "outputs.txt").writeText(output.canonicalPath + "\n")
                    File(spec.workDir, "playlist-index.txt").writeText("NA\n")
                }
            }
        } catch (error: CancellationException) {
            discardUnfinishedMux(staged)
            throw error
        } catch (error: TransferInterruptedException) {
            discardUnfinishedMux(staged)
            throw error
        } catch (error: Exception) {
            discardFastState(fastDir)
            throw error
        }
    }

    /** YouTube refuses about a third of new visitor tokens partway into a file, so one fresh token is often not enough. */
    private suspend fun <T> retryingForbidden(
        refresh: (suspend () -> Boolean)?,
        transfer: suspend (refreshed: Boolean) -> T
    ): T {
        var refreshes = 0
        while (true) {
            try {
                return transfer(refreshes > 0)
            } catch (error: FastFallbackException) {
                if (error.httpStatus != 403 || refresh == null || refreshes == MAX_FORBIDDEN_REFRESHES) throw error
                if (!refresh()) throw TransferInterruptedException(IOException("HTTP 403 and no fresh URL", error))
                refreshes++
            }
        }
    }

    private fun stagedOutputFile(fastDir: File, plan: FastPlan): File = when (plan) {
        is FastPlan.Video -> File(fastDir, "mux.${plan.output.container.ext}")
        is FastPlan.Audio -> File(fastDir, "audio.${plan.output.format.ext}")
    }

    private fun moveStagedOutput(staged: File, output: File): Boolean = try {
        Files.move(staged.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (_: IOException) {
        staged.renameTo(output)
    }

    internal suspend fun probeContentLength(stream: DirectStream): DirectStream? {
        if (!stream.isDirectHttp) return null
        val originalUrl = stream.url.toHttpUrlOrNull() ?: return null
        val request = buildRangeRequest(stream, originalUrl, originalUrl, 0L, 0L)
        val call = clientForStream(stream).newCall(request)
        return try {
            withContext(Dispatchers.IO) {
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            continuation.resumeWith(Result.failure(e))
                        }

                        override fun onResponse(call: Call, response: Response) {
                            continuation.resumeWith(runCatching {
                                response.use { res ->
                                    if (res.code != 206) {
                                        call.cancel()
                                        return@use null
                                    }
                                    val range = parseContentRange(res.header("Content-Range"))
                                    if (range == null || range.start != 0L || range.end != 0L || range.total <= 0L) {
                                        call.cancel()
                                        return@use null
                                    }
                                    if (!res.header("Content-Encoding", "identity").equals("identity", ignoreCase = true)) {
                                        call.cancel()
                                        return@use null
                                    }
                                    val body = res.body
                                    if (body != null && body.contentLength() in 0L..1L) {
                                        val _ = runCatching { body.bytes() }
                                    } else {
                                        call.cancel()
                                    }
                                    val finalUrl = res.request.url
                                    val resolvedUrl = if (sameOrigin(originalUrl, finalUrl)) {
                                        finalUrl.toString()
                                    } else {
                                        stream.url
                                    }
                                    stream.copy(contentLength = range.total, url = resolvedUrl)
                                }
                            })
                        }
                    })
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            null
        }
    }

    internal suspend fun resolveUnknownLengths(
        request: DownloadRequest,
        cached: CachedExtraction
    ): CachedExtraction {
        val toProbe = when (val output = request.output) {
            is OutputChoice.Video -> {
                val pick = resolveVideoPick(request, cached) ?: return cached
                val video = pick.videoId?.let(cached.streamsById::get) ?: return cached
                val audio = pick.audioId?.let { cached.streamsById[it] ?: return cached }
                if (!isFastStreamBaseEligible(video) || (audio != null && !isFastStreamBaseEligible(audio))) return cached
                if (video.contentLength != null && video.contentLength <= 0L) return cached
                if (audio != null && audio.contentLength != null && audio.contentLength <= 0L) return cached
                if (audio?.formatId.equals(video.formatId, ignoreCase = true)) return cached
                if (!isContainerCompatible(output, pick, video, audio)) return cached
                listOfNotNull(
                    video.takeIf { it.isDirectHttp && it.contentLength == null },
                    audio?.takeIf { it.isDirectHttp && it.contentLength == null }
                )
            }
            is OutputChoice.Audio -> {
                val candidate = resolveAudioCandidate(request, cached) ?: return cached
                if (candidate.audio.contentLength != null) return cached
                listOf(candidate.audio)
            }
        }
        if (toProbe.isEmpty()) return cached

        val probed = if (toProbe.size == 1) {
            listOfNotNull(probeContentLength(toProbe[0]))
        } else {
            coroutineScope {
                toProbe.map { stream -> async { probeContentLength(stream) } }.awaitAll().filterNotNull()
            }
        }
        if (probed.isEmpty()) return cached
        val updated = HashMap(cached.streamsById)
        for (stream in probed) updated[stream.formatId] = stream
        return cached.copy(streamsById = updated)
    }

    private fun discardUnfinishedMux(stagedMuxOutput: File) {
        stagedMuxOutput.delete()
    }

    private fun discardFastState(fastDir: File) {
        fastDir.deleteRecursively()
    }

    private suspend fun mux(args: List<String>): Int {
        currentCoroutineContext().ensureActive()
        val builder = ProcessBuilder(args).redirectErrorStream(true)
        val env = builder.environment()
        env["LD_LIBRARY_PATH"] = listOfNotNull(ffmpegLibPath, env["LD_LIBRARY_PATH"]?.takeIf { it.isNotBlank() })
            .joinToString(":")
        val process = builder.start()
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { process.destroyForcibly() }
            continuation.resumeWith(runCatching {
                discardProcessOutput(process, continuation.context)
                process.waitFor()
            }.onFailure { process.destroyForcibly() })
        }
    }

    private fun discardProcessOutput(process: Process, context: kotlin.coroutines.CoroutineContext) {
        process.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (input.read(buffer) != -1) context.ensureActive()
        }
    }

    internal suspend fun transfer(
        plan: FastPlan.Video,
        fastDir: File,
        verifyIdentityOnResume: Boolean = false,
        emitLine: (String) -> Unit
    ): Pair<File, File?> {
        val files = transferStreams(listOfNotNull(plan.video, plan.audio), fastDir, verifyIdentityOnResume, emitLine)
        return files[0] to files.getOrNull(1)
    }

    internal suspend fun transfer(
        plan: FastPlan.Audio,
        fastDir: File,
        verifyIdentityOnResume: Boolean = false,
        emitLine: (String) -> Unit
    ): Pair<File, File?> =
        coroutineScope {
            fastDir.mkdirs()
            val coverJob = plan.coverUrl?.let { url ->
                async(Dispatchers.IO) { coverFile(url, File(fastDir, "cover.img")) }
            }
            val audioFile = transferStreams(listOf(plan.audio), fastDir, verifyIdentityOnResume, emitLine).single()
            val coverFile = coverJob?.await()
            audioFile to coverFile
        }

    private suspend fun transferStreams(
        directStreams: List<DirectStream>,
        fastDir: File,
        verifyIdentityOnResume: Boolean,
        emitLine: (String) -> Unit
    ): List<File> {
        val resetIds = HashSet<String>()
        val singleResponseIds = HashSet<String>()
        while (true) {
            try {
                return transferStreamsOnce(
                    directStreams, fastDir, verifyIdentityOnResume, resetIds, singleResponseIds, emitLine
                )
            } catch (unverifiable: UnverifiableRepresentationException) {
                if (!singleResponseIds.add(unverifiable.formatId)) {
                    throw FastFallbackException("Unverifiable representation for stream ${unverifiable.formatId}")
                }
                deleteStreamFiles(fastDir, unverifiable.formatId)
            } catch (mismatch: RepresentationMismatchException) {
                if (!resetIds.add(mismatch.formatId)) {
                    throw FastFallbackException("Representation changed for stream ${mismatch.formatId}")
                }
                deleteStreamFiles(fastDir, mismatch.formatId)
            } catch (storage: StorageWriteException) {
                throw storage.ioCause
            }
        }
    }

    private suspend fun transferStreamsOnce(
        directStreams: List<DirectStream>,
        fastDir: File,
        verifyIdentityOnResume: Boolean,
        forceResetIds: Set<String>,
        singleResponseIds: Set<String>,
        emitLine: (String) -> Unit
    ): List<File> = coroutineScope {
        fastDir.mkdirs()
        val progresses = directStreams.map(::StreamProgress)
        val reporter = Reporter(progresses, emitLine)
        val reporting = launch(Dispatchers.IO) { reporter.run() }
        val streams = ArrayList<StreamContext>(directStreams.size)
        try {
            for (progress in progresses) {
                val forceReset = progress.stream.formatId in forceResetIds
                val singleResponse = progress.stream.formatId in singleResponseIds
                streams.add(openStreamContext(progress, fastDir, reporter, forceReset, singleResponse))
            }

            for (stream in streams) {
                // A complete stream sends no range request that would check its identity against a new URL.
                if (stream.pendingSource.totalGroups == 0 && (verifyIdentityOnResume || stream.resumedFromOtherUrl)) {
                    revalidateCompletedStream(stream)
                }
            }

            runUnifiedTransfer(streams, reporter)

            reporter.close()
            reporting.join()
            streams.map { it.partFile }
        } finally {
            for (stream in streams) stream.closeQuietly()
            reporter.close()
            if (!reporting.isCompleted) reporting.cancel()
        }
    }

    private fun deleteStreamFiles(fastDir: File, formatId: String) {
        File(fastDir, "stream-$formatId.part").delete()
        File(fastDir, "stream-$formatId.chunks").delete()
        File(fastDir, "stream-$formatId.chunks.tmp").delete()
        File(fastDir, "stream-$formatId.meta").delete()
        File(fastDir, "stream-$formatId.meta.tmp").delete()
    }

    /** A network fault on the small cover must not cost the audio already on disk, so it retries and never discards state. */
    private suspend fun coverFile(coverUrl: String, dest: File): File {
        if (dest.isFile && dest.length() > 0L) return dest
        val startedNs = System.nanoTime()
        var attempt = 0
        while (true) {
            try {
                return downloadCover(coverUrl, dest)
            } catch (error: IOException) {
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                if (elapsedMs >= minOf(retryWindowMs, COVER_RETRY_WINDOW_MS)) throw TransferInterruptedException(error)
                delay(computeBackoffMs(attempt++, retryAfterMs = null))
            }
        }
    }

    private suspend fun downloadCover(coverUrl: String, dest: File): File {
        val httpUrl = coverUrl.toHttpUrlOrNull() ?: throw FastFallbackException("Cover download failed")
        val request = Request.Builder().url(httpUrl).build()
        val call = client.newCall(request)
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        return try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                continuation.resumeWith(runCatching {
                    val response = call.execute()
                    response.use { res ->
                        if (!res.isSuccessful) throw FastFallbackException("Cover download failed")
                        val body = res.body ?: throw FastFallbackException("Cover download failed")
                        val declaredLength = body.contentLength()
                        if (declaredLength == 0L || declaredLength > MAX_COVER_BYTES) {
                            call.cancel()
                            throw FastFallbackException("Cover download failed")
                        }
                        dest.parentFile?.mkdirs()
                        var totalRead = 0L
                        var moved = false
                        val buffer = ByteArray(16 * 1024)
                        val source = body.source()
                        try {
                            FileOutputStream(tmp).use { out ->
                                while (true) {
                                    continuation.context.ensureActive()
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    if (count > 0) {
                                        totalRead += count
                                        if (totalRead > MAX_COVER_BYTES) {
                                            call.cancel()
                                            throw FastFallbackException("Cover download failed")
                                        }
                                        out.write(buffer, 0, count)
                                    }
                                }
                            }
                            if (totalRead == 0L) throw FastFallbackException("Cover download failed")
                            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                            moved = true
                            dest
                        } finally {
                            if (!moved) tmp.delete()
                        }
                    }
                })
            }
        } catch (error: CancellationException) {
            tmp.delete()
            throw error
        } catch (error: FastFallbackException) {
            tmp.delete()
            throw error
        } catch (error: IOException) {
            tmp.delete()
            currentCoroutineContext().ensureActive()
            throw error
        }
    }

    private fun openStreamContext(
        progress: StreamProgress,
        fastDir: File,
        reporter: Reporter,
        forceReset: Boolean,
        singleResponseMode: Boolean
    ): StreamContext {
        val id = progress.stream.formatId
        val total = progress.total
        val currentUrlHash = sha256Hex(progress.stream.url)
        val initialChunks = if (singleResponseMode) listOf(0L until total) else planInitialSegments(total)
        val part = File(fastDir, "stream-$id.part")
        val sidecar = File(fastDir, "stream-$id.chunks")
        val metaFile = File(fastDir, "stream-$id.meta")
        val expectedHeader = "v1 $total ${initialChunks.size}"

        if (forceReset || singleResponseMode) deleteStreamFiles(fastDir, id)
        val partMatches = !forceReset && !singleResponseMode && part.isFile && part.length() == total
        var meta = if (partMatches) readStreamMeta(metaFile, total) else null
        var completed = if (singleResponseMode) {
            atomicWriteText(sidecar, "$expectedHeader\n")
            emptyList()
        } else {
            readCompletedIntervals(sidecar, total, initialChunks, partMatches)
        }

        var initialValidator: ValidatorState? = null
        if (completed.isNotEmpty()) {
            if (meta == null || (meta.strongEtag == null && meta.lastModified == null)) {
                deleteStreamFiles(fastDir, id)
                atomicWriteText(sidecar, "$expectedHeader\n")
                completed = emptyList()
                meta = null
            } else {
                initialValidator = ValidatorState(
                    meta.strongEtag, meta.lastModified, meta.resource, persisted = true, resumed = true
                )
            }
        } else {
            metaFile.delete()
            File(fastDir, "stream-$id.meta.tmp").delete()
            meta = null
        }

        progress.resumed = completed.sumOf { it.byteCount }
        progress.done.set(progress.resumed)
        if (progress.resumed > 0) reporter.notify(progress)

        val streamClient = clientForStream(progress.stream)
        val originalUrl = requireNotNull(progress.stream.url.toHttpUrlOrNull()) {
            "Invalid stream URL"
        }
        val raf = RandomAccessFile(part, "rw")
        var sidecarOut: OutputStream? = null
        try {
            raf.setLength(total)
            sidecarOut = openSidecar(sidecar)
            val stream = StreamContext(
                progress = progress,
                partFile = part,
                metaFile = metaFile,
                raf = raf,
                channel = raf.channel,
                sidecarOut = sidecarOut,
                streamClient = streamClient,
                originalUrl = originalUrl,
                initialChunks = initialChunks,
                completed = completed,
                initialValidator = initialValidator,
                resumedFromOtherUrl = meta != null && meta.urlHash != currentUrlHash,
                initialSingleResponseMode = singleResponseMode
            )
            stream.uncommittedGroups = stream.pendingSource.totalGroups
            stream.durableRemainingGroups = stream.uncommittedGroups
            return stream
        } catch (error: Exception) {
            val _ = runCatching { sidecarOut?.close() }
            val _ = runCatching { raf.close() }
            throw error
        }
    }

    private suspend fun revalidateCompletedStream(stream: StreamContext) {
        var retryAttempt = 0
        val startedNs = System.nanoTime()
        fun windowSpent() = System.nanoTime() - startedNs >= retryWindowMs * 1_000_000L
        while (true) {
            currentCoroutineContext().ensureActive()
            val request = buildRangeRequest(stream.progress.stream, stream.originalUrl, stream.originalUrl, 0L, 0L)
            val call = stream.streamClient.newCall(request)
            val retryDelayMs: Long? = try {
                suspendCancellableCoroutine<Long?> { continuation ->
                    continuation.invokeOnCancellation { call.cancel() }
                    continuation.resumeWith(runCatching {
                        call.execute().use { res ->
                            when (res.code) {
                                206 -> {
                                    val range = parseContentRange(res.header("Content-Range"))
                                    if (range == null || range.start != 0L || range.end != 0L || range.total != stream.progress.total) {
                                        throw RepresentationMismatchException(stream.progress.stream.formatId)
                                    }
                                    if (!res.header("Content-Encoding", "identity").equals("identity", true)) {
                                        throw RepresentationMismatchException(stream.progress.stream.formatId)
                                    }
                                }
                                200 -> {
                                    if (stream.progress.total != 1L) {
                                        throw RepresentationMismatchException(stream.progress.stream.formatId)
                                    }
                                    if (!res.header("Content-Encoding", "identity").equals("identity", true)) {
                                        throw RepresentationMismatchException(stream.progress.stream.formatId)
                                    }
                                }
                                429, 503, in 500..599 -> {
                                    val retryAfterMs = parseRetryAfterMs(res.header("Retry-After"), maxMs = MAX_RETRY_AFTER_MS)
                                    call.cancel()
                                    if (windowSpent()) throw TransferInterruptedException(IOException("HTTP ${res.code}"))
                                    return@runCatching computeBackoffMs(retryAttempt, retryAfterMs)
                                }
                                403 -> throw FastFallbackException("HTTP 403", 403)
                                else -> throw RepresentationMismatchException(stream.progress.stream.formatId)
                            }
                            val body = res.body
                            if (body != null && body.contentLength() > 1L) {
                                call.cancel()
                                throw RepresentationMismatchException(stream.progress.stream.formatId)
                            }
                            stream.validateAndRecordValidator(
                                parseStrongEtag(res.header("ETag")),
                                parseLastModified(res.header("Last-Modified")),
                                resourceIdOf(res.request.url)
                            )
                            call.cancel()
                            null
                        }
                    })
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: FastFallbackException) {
                throw error
            } catch (error: StorageWriteException) {
                throw error
            } catch (error: RepresentationMismatchException) {
                throw error
            } catch (error: IOException) {
                if (error is TransferInterruptedException) throw error
                currentCoroutineContext().ensureActive()
                if (windowSpent()) throw TransferInterruptedException(error)
                computeBackoffMs(retryAttempt, retryAfterMs = null)
            }
            if (retryDelayMs == null) return
            retryAttempt++
            delay(retryDelayMs)
        }
    }

    private fun readStreamMeta(metaFile: File, expectedTotal: Long): StreamMeta? {
        if (!metaFile.isFile) return null
        val lines = try {
            metaFile.readLines(Charsets.UTF_8)
        } catch (_: IOException) {
            return null
        }
        if (lines.firstOrNull() != "v3") return null
        var total: Long? = null
        var urlHash: String? = null
        var origin: String? = null
        var resourceKey: String? = null
        var etag: String? = null
        var lastModified: String? = null
        for (line in lines.drop(1)) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq)
            val value = line.substring(eq + 1)
            when (key) {
                "total" -> total = value.toLongOrNull()
                "urlHash" -> urlHash = value.takeIf { it.isNotEmpty() }
                "origin" -> origin = value.takeIf { it.isNotEmpty() }
                "resource" -> resourceKey = value.takeIf { it.isNotEmpty() }
                "etag" -> etag = parseStrongEtag(value)
                "lastModified" -> lastModified = parseLastModified(value)
            }
        }
        if (total != expectedTotal || urlHash == null || resourceKey == null) return null
        return StreamMeta(urlHash, ResourceId(origin, resourceKey), etag, lastModified)
    }

    private suspend fun runUnifiedTransfer(streams: List<StreamContext>, reporter: Reporter) = coroutineScope {
        val scheduler = TransferScheduler(streams, reporter, maxWorkers)
        for (stream in streams) {
            if (stream.uncommittedGroups == 0 && stream.markFinishedOnce()) {
                reporter.finish(stream.progress)
            }
        }
        val initialWorkers = scheduler.initialWorkerCount()
        if (initialWorkers == 0) return@coroutineScope

        val workersScope = this
        fun spawnWorkers(count: Int) {
            repeat(count) {
                workersScope.launch(Dispatchers.IO) {
                    runWorker(scheduler, reporter)
                }
            }
        }

        scheduler.reserveWorkers(initialWorkers)
        spawnWorkers(initialWorkers)

        val monitor = launch(Dispatchers.IO) {
            while (!scheduler.isAllComplete()) {
                delay(scheduler.nextSampleDelayMs())
                scheduler.flushAgedCheckpoints()
                val toSpawn = scheduler.sampleAndAdjustConcurrency()
                if (toSpawn > 0) spawnWorkers(toSpawn)
            }
        }
        try {
            scheduler.awaitCompletion()
        } catch (error: Throwable) {
            if (error !is StorageWriteException && error !is RepresentationMismatchException) {
                scheduler.flushPendingOnExitQuietly()
            }
            throw error
        } finally {
            monitor.cancel()
        }
    }

    private suspend fun runWorker(scheduler: TransferScheduler, reporter: Reporter) {
        val ioBuffer = ByteArray(IO_BUFFER_SIZE)
        val ioByteBuffer = ByteBuffer.wrap(ioBuffer)
        var active = true
        try {
            while (true) {
                when (val work = scheduler.nextTask()) {
                    WorkItem.Done -> {
                        active = false
                        return
                    }
                    is WorkItem.Execute -> {
                        val yielded = try {
                            executeAttempt(work.attempt, scheduler, reporter, ioBuffer, ioByteBuffer)
                        } finally {
                            scheduler.finishBusy()
                        }
                        if (yielded) {
                            active = false
                            return
                        }
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            scheduler.fail(error)
            throw error
        } finally {
            if (active) scheduler.onWorkerAborted()
        }
    }

    private suspend fun executeAttempt(
        attempt: SpanAttempt,
        scheduler: TransferScheduler,
        reporter: Reporter,
        ioBuffer: ByteArray,
        ioByteBuffer: ByteBuffer
    ): Boolean {
        val group = attempt.group
        val stream = group.stream
        var retriedUnpinned = false
        if (attempt.requestStart > 0L) attempt.confirmedRange = true

        while (true) {
            currentCoroutineContext().ensureActive()
            if (attempt.cancelledByScheduler || group.completed) return false

            val curEnd = group.end
            val reqStart = if (stream.singleResponseMode) {
                attempt.confirmedRange = false
                attempt.nextOffset = 0L
                0L
            } else if (attempt.confirmedRange || group.reportedUpTo > 0L) {
                maxOf(attempt.nextOffset, group.reportedUpTo)
            } else {
                attempt.requestStart
            }
            if (!stream.singleResponseMode && reqStart > curEnd) {
                attempt.nextOffset = reqStart
                if (scheduler.completeAttemptIfWinner(attempt, reporter)) return false
                continue
            }
            attempt.nextOffset = reqStart

            val waitBeforeMs = scheduler.retryDelayMs(group)
            if (waitBeforeMs > 0L) {
                sleepUntil(attempt, waitBeforeMs)
                continue
            }

            val requestUrl = stream.activeUrl
            val request = buildRangeRequest(stream.progress.stream, requestUrl, stream.originalUrl, reqStart, curEnd)
            val call = stream.streamClient.newCall(request)
            if (!attempt.attachCall(call)) return false

            val outcome = try {
                executeHttpAttempt(call, attempt, requestUrl, reqStart, curEnd, scheduler, ioBuffer, ioByteBuffer)
            } catch (error: IOException) {
                if (attempt.cancelledByScheduler || group.completed) return false
                currentCoroutineContext().ensureActive()
                if (attempt.noteFailure()) retriedUnpinned = false
                if (requestUrl != stream.originalUrl) {
                    stream.unpin(requestUrl)
                    if (!retriedUnpinned) {
                        retriedUnpinned = true
                        continue
                    }
                }
                scheduler.onConnectionError()
                if (attempt.isHedge && attempt.retryAttempt >= HEDGE_MAX_RETRIES) {
                    if (scheduler.abandonHedgeIfNotSole(attempt, retryAfterMs = null)) return false
                }
                if (attempt.failingForMs() >= retryWindowMs) throw TransferInterruptedException(error)
                sleepBackoff(attempt, retryAfterMs = null)
                continue
            } finally {
                attempt.detachCall(call)
            }

            when (outcome) {
                HttpOutcome.Completed -> {
                    if (scheduler.completeAttemptIfWinner(attempt, reporter)) return false
                }
                HttpOutcome.CancelledByScheduler -> return false
                is HttpOutcome.UnpinAndRetry -> {
                    if (attempt.noteFailure()) retriedUnpinned = false
                    if (!retriedUnpinned && requestUrl != stream.originalUrl) {
                        stream.unpin(requestUrl)
                        retriedUnpinned = true
                        continue
                    }
                    throw FastFallbackException("HTTP ${outcome.status}", outcome.status)
                }
                is HttpOutcome.RateLimited -> {
                    scheduler.onRateLimit(stream, group, outcome.retryAfterMs)
                    if (attempt.cancelledByScheduler || group.completed) return false
                    attempt.noteFailure()
                    if (scheduler.tryYieldOnRateLimit(attempt, outcome.retryAfterMs)) return true
                    if (attempt.isHedge && attempt.retryAttempt >= HEDGE_MAX_RETRIES) {
                        if (scheduler.abandonHedgeIfNotSole(attempt, outcome.retryAfterMs)) return false
                    }
                    if (attempt.failingForMs() >= retryWindowMs) {
                        throw TransferInterruptedException(IOException("HTTP ${outcome.status}"))
                    }
                    sleepBackoff(attempt, outcome.retryAfterMs)
                }
                is HttpOutcome.TransientServerError -> {
                    scheduler.onConnectionError(stream, group, outcome.retryAfterMs)
                    if (attempt.cancelledByScheduler || group.completed) return false
                    attempt.noteFailure()
                    if (attempt.isHedge && attempt.retryAttempt >= HEDGE_MAX_RETRIES) {
                        if (scheduler.abandonHedgeIfNotSole(attempt, outcome.retryAfterMs)) return false
                    }
                    if (attempt.failingForMs() >= retryWindowMs) {
                        throw TransferInterruptedException(IOException("HTTP ${outcome.status}"))
                    }
                    sleepBackoff(attempt, outcome.retryAfterMs)
                }
            }
        }
    }

    private suspend fun sleepUntil(attempt: SpanAttempt, delayMs: Long) {
        if (delayMs <= 0L) return
        attempt.inBackoff = true
        try {
            withTimeoutOrNull(delayMs) { attempt.cancelSignal.await() }
        } finally {
            attempt.inBackoff = false
            attempt.lastProgressNs = System.nanoTime()
        }
    }

    private fun computeBackoffMs(attemptIndex: Int, retryAfterMs: Long?): Long {
        val base = minOf(MAX_BACKOFF_MS, INITIAL_BACKOFF_MS shl minOf(attemptIndex, 6))
        val half = maxOf(1L, base / 2L)
        val jittered = half + ThreadLocalRandom.current().nextLong(half + 1L)
        return if (retryAfterMs != null) {
            minOf(MAX_RETRY_AFTER_MS, maxOf(retryAfterMs, jittered))
        } else {
            minOf(MAX_BACKOFF_MS, jittered)
        }
    }

    private suspend fun sleepBackoff(attempt: SpanAttempt, retryAfterMs: Long?) {
        sleepUntil(attempt, computeBackoffMs(attempt.retryAttempt++, retryAfterMs))
    }

    private fun clientForStream(stream: DirectStream): OkHttpClient {
        val needsCookieJar = stream.cookies.isNotEmpty()
        val headersToStripOnCrossOrigin = buildSet {
            add("authorization")
            add("proxy-authorization")
            add("cookie")
            for (key in stream.headers.keys) {
                val lower = key.lowercase()
                if (lower !in safeCrossOriginHeaders && lower !in transportHeaders) {
                    add(lower)
                }
            }
            // The raw header is never sent beside a cookie jar, and the jar only adds cookies scoped to each hop's host.
            if (needsCookieJar) remove("cookie")
        }
        val needsCrossOriginFilter = stream.headers.keys.any { it.lowercase() in headersToStripOnCrossOrigin }
        if (!needsCookieJar && !needsCrossOriginFilter) return client
        val originalUrl = stream.url.toHttpUrlOrNull()
        return client.newBuilder().apply {
            if (needsCookieJar) {
                cookieJar(object : CookieJar {
                    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
                    override fun loadForRequest(url: HttpUrl): List<Cookie> =
                        stream.cookies.filter { it.matches(url) }
                })
            }
            if (needsCrossOriginFilter && originalUrl != null) {
                addNetworkInterceptor { chain ->
                    val req = chain.request()
                    if (sameOrigin(originalUrl, req.url)) {
                        chain.proceed(req)
                    } else {
                        val cleaned = req.newBuilder()
                        for (name in req.headers.names()) {
                            if (name.lowercase() in headersToStripOnCrossOrigin) {
                                cleaned.removeHeader(name)
                            }
                        }
                        chain.proceed(cleaned.build())
                    }
                }
            }
        }.build()
    }

    private fun buildRangeRequest(
        stream: DirectStream,
        url: HttpUrl,
        originalUrl: HttpUrl,
        start: Long,
        end: Long
    ): Request {
        val hasScopedCookies = stream.cookies.isNotEmpty()
        val crossOrigin = !sameOrigin(originalUrl, url)
        return Request.Builder().url(url).apply {
            for ((name, value) in stream.headers) {
                if (
                    name.equals("Range", true) ||
                    name.equals("Accept-Encoding", true) ||
                    (hasScopedCookies && name.equals("Cookie", true)) ||
                    (crossOrigin && name.lowercase() !in safeCrossOriginHeaders)
                ) continue
                header(name, value)
            }
            header("Range", "bytes=$start-$end")
            header("Accept-Encoding", "identity")
        }.build()
    }

    private suspend fun executeHttpAttempt(
        call: Call,
        attempt: SpanAttempt,
        requestUrl: HttpUrl,
        reqStart: Long,
        reqEnd: Long,
        scheduler: TransferScheduler,
        ioBuffer: ByteArray,
        ioByteBuffer: ByteBuffer
    ): HttpOutcome {
        val group = attempt.group
        val stream = group.stream
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching {
                val response = call.execute()
                var earlyClose = false
                try {
                    val code = response.code
                    when (code) {
                        206 -> {
                            val expected = ContentRange(reqStart, reqEnd, stream.progress.total)
                            if (parseContentRange(response.header("Content-Range")) != expected) {
                                throw FastFallbackException("Invalid Content-Range")
                            }
                            if (!response.header("Content-Encoding", "identity").equals("identity", true)) {
                                throw FastFallbackException("Encoded range")
                            }
                            val declaredLength = response.body?.contentLength() ?: -1L
                            if (declaredLength >= 0L && declaredLength != reqEnd - reqStart + 1L) {
                                throw FastFallbackException("Content-Length mismatch")
                            }
                            try {
                                stream.validateAndRecordValidator(
                                    parseStrongEtag(response.header("ETag")),
                                    parseLastModified(response.header("Last-Modified")),
                                    resourceIdOf(response.request.url)
                                )
                            } catch (error: Exception) {
                                earlyClose = true
                                call.cancel()
                                throw error
                            }
                            attempt.confirmedRange = true
                            val finalUrl = response.request.url
                            if (finalUrl != requestUrl && sameOrigin(stream.originalUrl, finalUrl)) {
                                stream.activeUrl = finalUrl
                            }
                        }
                        200 -> {
                            if (reqStart != 0L || reqEnd != stream.progress.total - 1L) {
                                throw FastFallbackException("Server ignored Range")
                            }
                            if (!response.header("Content-Encoding", "identity").equals("identity", true)) {
                                throw FastFallbackException("Encoded range")
                            }
                            val declaredLength = response.body?.contentLength() ?: -1L
                            if (declaredLength >= 0L && declaredLength != stream.progress.total) {
                                throw FastFallbackException("Content-Length mismatch")
                            }
                            try {
                                stream.validateAndRecordValidator(
                                    parseStrongEtag(response.header("ETag")),
                                    parseLastModified(response.header("Last-Modified")),
                                    resourceIdOf(response.request.url)
                                )
                            } catch (error: Exception) {
                                earlyClose = true
                                call.cancel()
                                throw error
                            }
                        }
                        429, 503 -> return@runCatching HttpOutcome.RateLimited(
                            code,
                            parseRetryAfterMs(response.header("Retry-After"), maxMs = MAX_RETRY_AFTER_MS)
                        )
                        in 500..599 -> return@runCatching HttpOutcome.TransientServerError(
                            code,
                            parseRetryAfterMs(response.header("Retry-After"), maxMs = MAX_RETRY_AFTER_MS)
                        )
                        403, 404, 410 -> return@runCatching HttpOutcome.UnpinAndRetry(code)
                        else -> throw FastFallbackException("HTTP $code", code)
                    }

                    val source = requireNotNull(response.body).source()
                    attempt.currentRequestEnd = reqEnd
                    var writeOffset = reqStart
                    var buffered = 0
                    var lastFlushNs = System.nanoTime()
                    var truncatedEarly = false
                    var cancelledEarly = false

                    fun flushBuffer(limitEnd: Long, holdLastByte: Boolean): Boolean {
                        if (buffered == 0) return writeOffset > limitEnd
                        val allowed = minOf(buffered.toLong(), (limitEnd - writeOffset + 1L).coerceAtLeast(0L)).toInt()
                        if (allowed > 0) {
                            ioByteBuffer.limit(allowed)
                            ioByteBuffer.position(0)
                            try {
                                while (ioByteBuffer.hasRemaining()) {
                                    stream.channel.write(ioByteBuffer, writeOffset + ioByteBuffer.position())
                                }
                            } catch (io: IOException) {
                                throw StorageWriteException(io)
                            }
                            writeOffset += allowed
                            val reportableOffset = if (holdLastByte && writeOffset > limitEnd) limitEnd else writeOffset
                            scheduler.recordProgress(attempt, reportableOffset)
                        }
                        buffered = 0
                        lastFlushNs = System.nanoTime()
                        return writeOffset > limitEnd
                    }

                    while (true) {
                        continuation.context.ensureActive()
                        if (attempt.cancelledByScheduler || group.completed) {
                            cancelledEarly = true
                            earlyClose = true
                            call.cancel()
                            break
                        }
                        val curEnd = group.end
                        val remaining = curEnd - (writeOffset + buffered) + 1L
                        if (remaining <= 0L) {
                            val shrunk = curEnd < reqEnd
                            flushBuffer(curEnd, holdLastByte = !shrunk)
                            if (shrunk) {
                                truncatedEarly = true
                                attempt.stoppingEarly = true
                                earlyClose = true
                                call.cancel()
                            }
                            break
                        }
                        val maxRead = minOf((ioBuffer.size - buffered).toLong(), remaining).toInt()
                        val count = try {
                            source.read(ioBuffer, buffered, maxRead)
                        } catch (error: IOException) {
                            if (!attempt.cancelledByScheduler && !group.completed) flushBuffer(group.end, holdLastByte = true)
                            throw error
                        }
                        if (count < 0) {
                            val latestEnd = group.end
                            val shrunk = latestEnd < reqEnd
                            flushBuffer(latestEnd, holdLastByte = !shrunk)
                            if (writeOffset > latestEnd) {
                                if (shrunk) {
                                    truncatedEarly = true
                                    attempt.stoppingEarly = true
                                }
                                break
                            }
                            throw IOException("Incomplete range")
                        }
                        if (count > 0) {
                            scheduler.recordNetworkBytes(count.toLong())
                            buffered += count
                            val latestEnd = group.end
                            val nowNs = System.nanoTime()
                            val hitEnd = writeOffset + buffered > latestEnd
                            if (buffered >= IO_BUFFER_SIZE || hitEnd ||
                                (buffered >= FLUSH_MIN_BYTES && nowNs - lastFlushNs >= FLUSH_INTERVAL_NS)
                            ) {
                                val shrunk = latestEnd < reqEnd
                                if (flushBuffer(latestEnd, holdLastByte = !shrunk)) {
                                    if (shrunk) {
                                        truncatedEarly = true
                                        attempt.stoppingEarly = true
                                        earlyClose = true
                                        call.cancel()
                                    }
                                    break
                                }
                            }
                        }
                    }

                    if (cancelledEarly) return@runCatching HttpOutcome.CancelledByScheduler
                    if (!truncatedEarly) {
                        val finalEnd = group.end
                        if (writeOffset <= finalEnd) throw IOException("Incomplete range")
                        if (finalEnd == reqEnd && !source.exhausted()) {
                            throw FastFallbackException("Oversized range")
                        }
                        scheduler.recordProgress(attempt, writeOffset)
                    }
                    HttpOutcome.Completed
                } finally {
                    if (earlyClose) {
                        val _ = runCatching { response.close() }
                    } else {
                        response.close()
                    }
                }
            })
        }
    }

    private fun readCompletedIntervals(
        sidecar: File,
        total: Long,
        initialChunks: List<LongRange>,
        partMatches: Boolean
    ): List<LongRange> {
        val expectedHeader = "v1 $total ${initialChunks.size}"
        if (partMatches && sidecar.isFile) {
            val text = sidecar.readText()
            val firstNewline = text.indexOf('\n')
            if (firstNewline > 0) {
                val headerLine = text.substring(0, firstNewline)
                val indexChunks = resolveHeaderChunks(headerLine, total, initialChunks)
                if (indexChunks != null) {
                    val complete = truncateUnterminatedTrailingLine(sidecar, text)
                    val parsed = complete.lineSequence()
                        .drop(1)
                        .mapNotNull { parseSidecarInterval(it, total, indexChunks) }
                        .toList()
                    val merged = mergeIntervals(parsed)
                    if (headerLine != expectedHeader) {
                        rewriteSidecar(sidecar, expectedHeader, initialChunks, merged)
                    }
                    return merged
                }
            }
        }
        atomicWriteText(sidecar, "$expectedHeader\n")
        return emptyList()
    }

    private fun resolveHeaderChunks(
        headerLine: String,
        total: Long,
        initialChunks: List<LongRange>
    ): List<LongRange>? {
        if (headerLine == "v1 $total ${initialChunks.size}") return initialChunks
        if (total > 16L shl 20) {
            val legacy = planChunks(total, 4L shl 20)
            if (headerLine == "v1 $total ${legacy.size}") return legacy
        }
        return null
    }

    private fun rewriteSidecar(
        sidecar: File,
        header: String,
        initialChunks: List<LongRange>,
        merged: List<LongRange>
    ) {
        val byRange = HashMap<LongRange, Int>(initialChunks.size)
        for (i in initialChunks.indices) byRange[initialChunks[i]] = i
        val text = buildString {
            append(header).append('\n')
            for (interval in merged) {
                val index = byRange[interval]
                if (index != null) append(index).append('\n')
                else append(interval.first).append('-').append(interval.last).append('\n')
            }
        }
        atomicWriteText(sidecar, text)
    }

    private fun parseSidecarInterval(line: String, total: Long, indexChunks: List<LongRange>): LongRange? {
        val dash = line.indexOf('-')
        if (dash < 0) {
            val index = line.toIntOrNull() ?: return null
            return indexChunks.getOrNull(index)
        }
        val start = line.substring(0, dash).toLongOrNull() ?: return null
        val end = line.substring(dash + 1).toLongOrNull() ?: return null
        if (start < 0L || start > end || end >= total) return null
        return start..end
    }

    private fun truncateUnterminatedTrailingLine(sidecar: File, text: String): String {
        val complete = text.substring(0, text.lastIndexOf('\n') + 1)
        if (complete.length != text.length) atomicWriteText(sidecar, complete)
        return complete
    }

    private sealed interface HttpOutcome {
        data object Completed : HttpOutcome
        data object CancelledByScheduler : HttpOutcome
        data class UnpinAndRetry(val status: Int) : HttpOutcome
        data class RateLimited(val status: Int, val retryAfterMs: Long?) : HttpOutcome
        data class TransientServerError(val status: Int, val retryAfterMs: Long?) : HttpOutcome
    }

    private sealed interface WorkItem {
        data object Done : WorkItem
        data class Execute(val attempt: SpanAttempt) : WorkItem
    }

    private data class StreamMeta(
        val urlHash: String,
        val resource: ResourceId,
        val strongEtag: String?,
        val lastModified: String?
    )

    private data class ValidatorState(
        val strongEtag: String?,
        val lastModified: String?,
        val resource: ResourceId,
        val persisted: Boolean,
        val resumed: Boolean = false
    )

    private class PendingChunkSource(
        private val stream: StreamContext,
        private val initialChunks: List<LongRange>,
        private val completed: List<LongRange>
    ) {
        private val gaps = ArrayDeque<RangeGroup>()
        private var nextChunkIndex = 0
        private var completedIndex = 0
        val totalGroups: Int = countTotalGroups()

        private fun countTotalGroups(): Int {
            if (completed.isEmpty()) return initialChunks.size
            var count = 0
            var ci = 0
            for (chunk in initialChunks) {
                while (ci < completed.size && completed[ci].last < chunk.first) ci++
                if (ci >= completed.size || completed[ci].first > chunk.last) {
                    count++
                } else {
                    count += subtractIntervalsFrom(chunk, completed, ci).size
                }
            }
            return count
        }

        fun hasMore(): Boolean = gaps.isNotEmpty() || nextChunkIndex < initialChunks.size

        fun pollNext(): RangeGroup? {
            gaps.pollFirst()?.let { return it }
            while (nextChunkIndex < initialChunks.size) {
                val index = nextChunkIndex++
                val chunk = initialChunks[index]
                while (completedIndex < completed.size && completed[completedIndex].last < chunk.first) {
                    completedIndex++
                }
                if (completedIndex >= completed.size || completed[completedIndex].first > chunk.last) {
                    return RangeGroup(stream, chunk.first, chunk.last, originalChunkIndex = index)
                }
                val chunkGaps = subtractIntervalsFrom(chunk, completed, completedIndex)
                if (chunkGaps.size == 1 && chunkGaps[0] == chunk) {
                    return RangeGroup(stream, chunk.first, chunk.last, originalChunkIndex = index)
                }
                for (gap in chunkGaps) {
                    gaps.addLast(RangeGroup(stream, gap.first, gap.last, originalChunkIndex = null))
                }
                gaps.pollFirst()?.let { return it }
            }
            return null
        }
    }

    private class StreamContext(
        val progress: StreamProgress,
        val partFile: File,
        val metaFile: File,
        val raf: RandomAccessFile,
        val channel: FileChannel,
        val sidecarOut: OutputStream,
        val streamClient: OkHttpClient,
        val originalUrl: HttpUrl,
        initialChunks: List<LongRange>,
        completed: List<LongRange>,
        initialValidator: ValidatorState?,
        val resumedFromOtherUrl: Boolean,
        initialSingleResponseMode: Boolean
    ) {
        val sidecarLock = Any()
        @Volatile var activeUrl: HttpUrl = originalUrl
        @Volatile var singleResponseMode: Boolean = initialSingleResponseMode
        private val singleChunkInitial: Boolean = initialChunks.size == 1
        val pendingSource = PendingChunkSource(this, initialChunks, completed)
        var uncommittedGroups: Int = 0
        var durableRemainingGroups: Int = 0
        val pendingCommits = ArrayList<CommitRecord>()
        var pendingCommitBytes: Long = 0L
        var lastCheckpointNs: Long = System.nanoTime()
        var notBeforeNs: Long = 0L
        @Volatile private var validator: ValidatorState? = initialValidator
        private val urlHash: String = sha256Hex(progress.stream.url)
        private val finishNotified = AtomicBoolean(false)

        fun hasConfirmedValidator(): Boolean = validator?.let {
            it.persisted && (it.strongEtag != null || it.lastModified != null)
        } == true

        private fun validatorMatches(
            state: ValidatorState,
            respStrongEtag: String?,
            respLastModified: String?,
            respResource: ResourceId
        ): Boolean {
            if (state.resource.key != respResource.key) return false
            if (state.resource.origin != respResource.origin) {
                // A weak or lone validator can collide between unrelated servers, so a mirror has to match on both.
                return state.strongEtag != null && state.lastModified != null &&
                    respStrongEtag == state.strongEtag && respLastModified == state.lastModified
            }
            return when {
                state.strongEtag != null ->
                    respStrongEtag == state.strongEtag &&
                        (state.lastModified == null || respLastModified == state.lastModified)
                state.lastModified != null ->
                    respStrongEtag == null && respLastModified == state.lastModified
                else -> false
            }
        }

        /** Within one transfer, a URL that names several files needs one uninterrupted response. A stale resume just restarts. */
        private fun mismatch(state: ValidatorState, respResource: ResourceId): Exception =
            if (!state.resumed && state.resource != respResource) {
                UnverifiableRepresentationException(progress.stream.formatId)
            } else {
                RepresentationMismatchException(progress.stream.formatId)
            }

        fun validateAndRecordValidator(
            respStrongEtag: String?,
            respLastModified: String?,
            respResource: ResourceId
        ) {
            if (singleResponseMode) return
            val hasValidator = respStrongEtag != null || respLastModified != null
            val fast = validator
            if (fast != null && fast.persisted) {
                if (!validatorMatches(fast, respStrongEtag, respLastModified, respResource)) throw mismatch(fast, respResource)
                return
            }
            synchronized(sidecarLock) {
                if (singleResponseMode) return
                val current = validator
                if (current == null && !hasValidator) {
                    if (!singleChunkInitial) {
                        throw UnverifiableRepresentationException(progress.stream.formatId)
                    }
                    singleResponseMode = true
                    metaFile.delete()
                    File(metaFile.parentFile, "${metaFile.name}.tmp").delete()
                    return
                }
                val stateToPersist = if (current == null) {
                    val created = ValidatorState(respStrongEtag, respLastModified, respResource, persisted = false)
                    validator = created
                    created
                } else {
                    if (!validatorMatches(current, respStrongEtag, respLastModified, respResource)) {
                        throw mismatch(current, respResource)
                    }
                    if (current.persisted) return
                    current
                }
                val text = buildString {
                    append("v3\n")
                    append("total=").append(progress.total).append('\n')
                    append("urlHash=").append(urlHash).append('\n')
                    if (stateToPersist.resource.origin != null) append("origin=").append(stateToPersist.resource.origin).append('\n')
                    append("resource=").append(stateToPersist.resource.key).append('\n')
                    if (stateToPersist.strongEtag != null) append("etag=").append(stateToPersist.strongEtag).append('\n')
                    if (stateToPersist.lastModified != null) append("lastModified=").append(stateToPersist.lastModified).append('\n')
                }
                try {
                    atomicWriteText(metaFile, text)
                    validator = stateToPersist.copy(persisted = true)
                } catch (io: IOException) {
                    throw StorageWriteException(io)
                }
            }
        }

        fun unpin(failedUrl: HttpUrl) {
            synchronized(this) {
                if (activeUrl == failedUrl) activeUrl = originalUrl
            }
        }

        fun markFinishedOnce(): Boolean = finishNotified.compareAndSet(false, true)

        fun closeQuietly() {
            val _ = runCatching { sidecarOut.close() }
            val _ = runCatching { raf.close() }
        }
    }

    private class RangeGroup(
        val stream: StreamContext,
        val start: Long,
        @Volatile var end: Long,
        var originalChunkIndex: Int?,
        val initialEnd: Long = end,
        val parentGroup: RangeGroup? = null,
        val parentOriginalChunkIndex: Int? = null
    ) {
        @Volatile var reportedUpTo: Long = start
        var savedUpTo: Long = start
        @Volatile var completed: Boolean = false
        var hedged: Boolean = false
        var notBeforeNs: Long = 0L
        val attempts = ArrayList<SpanAttempt>(2)
    }

    private class SpanAttempt(
        val group: RangeGroup,
        val requestStart: Long,
        @Volatile var isHedge: Boolean
    ) {
        @Volatile var nextOffset: Long = requestStart
        @Volatile var currentRequestEnd: Long = -1L
        val startedNs: Long = System.nanoTime()
        @Volatile var lastProgressNs: Long = startedNs
        @Volatile var cancelledByScheduler: Boolean = false
        @Volatile var stoppingEarly: Boolean = false
        @Volatile var inBackoff: Boolean = false
        var confirmedRange: Boolean = false
        var retryAttempt: Int = 0
        private var failingSinceNs: Long = 0L
        private var failureOffset: Long = 0L
        val cancelSignal = CompletableDeferred<Unit>()
        private var activeCall: Call? = null

        /** Starts a new failure streak, and returns true, when the range has gained real bytes since the last one began. */
        fun noteFailure(): Boolean {
            val offset = group.reportedUpTo
            if (failingSinceNs != 0L && offset - failureOffset < RETRY_RESET_BYTES) return false
            failingSinceNs = System.nanoTime()
            failureOffset = offset
            retryAttempt = 0
            return true
        }

        fun failingForMs(): Long = (System.nanoTime() - failingSinceNs) / 1_000_000L

        fun attachCall(call: Call): Boolean = synchronized(this) {
            if (cancelledByScheduler) {
                call.cancel()
                return false
            }
            activeCall = call
            true
        }

        fun detachCall(call: Call) {
            synchronized(this) {
                if (activeCall === call) activeCall = null
            }
        }

        fun cancelFromScheduler() {
            val toCancel: Call?
            synchronized(this) {
                cancelledByScheduler = true
                toCancel = activeCall
                activeCall = null
            }
            cancelSignal.complete(Unit)
            toCancel?.cancel()
        }
    }

    private enum class ScalePhase { WARMUP, PROBING, SETTLED }

    private data class CommitRecord(
        val stream: StreamContext,
        val start: Long,
        val end: Long,
        val chunkIndex: Int?
    )

    private class TransferScheduler(
        private val streams: List<StreamContext>,
        private val reporter: Reporter,
        private val maxWorkers: Int
    ) {
        private val lock = Any()
        private val totalInitialGroups = streams.sumOf { it.uncommittedGroups }
        private val pendingQueue = ArrayDeque<RangeGroup>(minOf(maxWorkers * 2, totalInitialGroups.coerceAtLeast(1)))
        private val activeGroups = ArrayList<RangeGroup>(maxWorkers)
        private val allDone = CompletableDeferred<Unit>()
        private var waiterSignal = CompletableDeferred<Unit>()
        private var nextStreamIndex = 0
        private var failed = false

        private val totalTransferTarget: Long = streams.sumOf { it.progress.total - it.progress.resumed }
        private val totalTransferBytes = AtomicLong()
        private val observedNetworkBytes = LongAdder()
        private val firstByteNs = AtomicLong(0L)

        private val desiredInitial = if (streams.size > 1) INITIAL_WORKERS_WITH_AUDIO else INITIAL_WORKERS_VIDEO_ONLY
        private val initialTarget = minOf(minOf(desiredInitial, maxWorkers), totalInitialGroups)
        private var targetWorkers = initialTarget
        private var activeWorkers = 0
        private var busyWorkers = 0
        private var rateLimitCap = maxWorkers
        private var phase = ScalePhase.WARMUP
        private var lastSampleBytes = 0L
        private var lastSampleNs = 0L
        private var priorTarget = targetWorkers
        private var priorLevelRate = 0.0
        private var bestRate = 0.0
        private var errorsInWindow = 0
        private var lastRateLimitDropNs = 0L
        private var warmupSettled = false

        init {
            seedInitialQueue()
        }

        private fun seedInitialQueue() {
            if (streams.size == 1) {
                repeat(initialTarget) {
                    streams[0].pendingSource.pollNext()?.let(pendingQueue::addLast)
                }
                return
            }
            val videoQuota = minOf(INITIAL_WORKERS_VIDEO_ONLY, maxWorkers)
            val audioQuota = (initialTarget - videoQuota).coerceAtLeast(0)
            var vi = 0
            var ai = 0
            while (vi < videoQuota || ai < audioQuota) {
                if (vi < videoQuota) {
                    streams[0].pendingSource.pollNext()?.let(pendingQueue::addLast)
                    vi++
                }
                if (ai < audioQuota) {
                    streams[1].pendingSource.pollNext()?.let(pendingQueue::addLast)
                    ai++
                }
            }
        }

        private fun groupNotBeforeNsLocked(group: RangeGroup): Long =
            maxOf(group.notBeforeNs, group.stream.notBeforeNs)

        private fun applyRetryAfterLocked(stream: StreamContext, group: RangeGroup, retryAfterMs: Long?) {
            if (retryAfterMs != null && retryAfterMs > 0L) {
                val deadline = System.nanoTime() + retryAfterMs * 1_000_000L
                if (deadline > group.notBeforeNs) group.notBeforeNs = deadline
                if (deadline > stream.notBeforeNs) stream.notBeforeNs = deadline
            }
        }

        fun retryDelayMs(group: RangeGroup): Long = synchronized(lock) {
            val remainingNs = groupNotBeforeNsLocked(group) - System.nanoTime()
            if (remainingNs <= 0L) 0L else (remainingNs + 999_999L) / 1_000_000L
        }

        private fun pollPendingLocked(nowNs: Long): RangeGroup? {
            if (pendingQueue.isNotEmpty()) {
                val iter = pendingQueue.iterator()
                while (iter.hasNext()) {
                    val candidate = iter.next()
                    if (groupNotBeforeNsLocked(candidate) <= nowNs) {
                        iter.remove()
                        return candidate
                    }
                }
            }
            if (streams.size == 1) {
                return if (streams[0].notBeforeNs <= nowNs) streams[0].pendingSource.pollNext() else null
            }
            for (offset in streams.indices) {
                val idx = (nextStreamIndex + offset) % streams.size
                if (streams[idx].notBeforeNs > nowNs) continue
                val next = streams[idx].pendingSource.pollNext()
                if (next != null) {
                    nextStreamIndex = (idx + 1) % streams.size
                    return next
                }
            }
            return null
        }

        fun initialWorkerCount(): Int = synchronized(lock) { targetWorkers }

        fun reserveWorkers(count: Int) {
            synchronized(lock) { activeWorkers += count }
        }

        fun isAllComplete(): Boolean = synchronized(lock) { failed || isAllCompleteLocked() }

        fun nextSampleDelayMs(): Long = synchronized(lock) {
            if (warmupSettled) SAMPLE_INTERVAL_MS else WARMUP_POLL_INTERVAL_MS
        }

        suspend fun awaitCompletion() {
            allDone.await()
        }

        fun fail(error: Throwable) {
            synchronized(lock) {
                if (!failed) {
                    failed = true
                    allDone.completeExceptionally(error)
                    signalWaitersLocked()
                }
            }
        }

        fun onWorkerAborted() {
            synchronized(lock) {
                if (activeWorkers > 0) activeWorkers--
                signalWaitersLocked()
            }
        }

        fun recordNetworkBytes(count: Long) {
            if (firstByteNs.get() == 0L) {
                firstByteNs.compareAndSet(0L, System.nanoTime())
            }
            observedNetworkBytes.add(count)
        }

        fun recordProgress(attempt: SpanAttempt, newOffset: Long) {
            val group = attempt.group
            val nowNs = System.nanoTime()
            var notifyStream: StreamProgress? = null
            synchronized(lock) {
                attempt.nextOffset = newOffset
                attempt.lastProgressNs = nowNs
                val effectiveEnd = minOf(newOffset, group.end + 1L)
                val delta = effectiveEnd - group.reportedUpTo
                if (delta > 0L) {
                    group.reportedUpTo = effectiveEnd
                    val prev = group.stream.progress.done.getAndAdd(delta)
                    if (prev == 0L) notifyStream = group.stream.progress
                    totalTransferBytes.addAndGet(delta)
                }
            }
            notifyStream?.let(reporter::notify)
        }

        fun finishBusy() {
            synchronized(lock) {
                busyWorkers = (busyWorkers - 1).coerceAtLeast(0)
            }
        }

        /** Returns true when this attempt is finished; false if group.end grew (unbisect) and the attempt must continue. */
        fun completeAttemptIfWinner(attempt: SpanAttempt, reporter: Reporter): Boolean {
            val group = attempt.group
            val record: CommitRecord
            var losers: List<SpanAttempt> = emptyList()
            val shouldFlush: Boolean
            synchronized(lock) {
                if (group.completed) return true
                if (attempt.nextOffset <= group.end) return false
                group.completed = true
                activeGroups.remove(group)
                record = CommitRecord(group.stream, group.start, group.end, group.originalChunkIndex)
                if (group.attempts.size > 1) {
                    losers = group.attempts.filter { it !== attempt }
                }
                val stream = group.stream
                stream.uncommittedGroups--
                stream.pendingCommits.add(record)
                stream.pendingCommitBytes += (record.end - record.start + 1L)
                val ageNs = System.nanoTime() - stream.lastCheckpointNs
                shouldFlush = stream.uncommittedGroups == 0 ||
                    stream.pendingCommitBytes >= CHECKPOINT_MAX_BYTES ||
                    ageNs >= CHECKPOINT_INTERVAL_NS
            }
            for (loser in losers) loser.cancelFromScheduler()
            if (shouldFlush) {
                flushStreamCommits(record.stream)
            }
            return true
        }

        fun flushAgedCheckpoints() {
            val nowNs = System.nanoTime()
            val due = synchronized(lock) {
                if (failed) return
                streams.filter {
                    val ageNs = nowNs - it.lastCheckpointNs
                    (it.pendingCommits.isNotEmpty() && ageNs >= CHECKPOINT_INTERVAL_NS) ||
                        (ageNs >= PARTIAL_CHECKPOINT_INTERVAL_NS && unsavedPartialsLocked(it).isNotEmpty())
                }
            }
            for (stream in due) flushStreamCommits(stream)
        }

        fun flushPendingOnExitQuietly() {
            for (stream in streams) {
                val _ = runCatching { flushStreamCommits(stream, notifyCompletion = false) }
            }
        }

        /** Unfinished ranges with enough new bytes on disk that a resume should not fetch them again. */
        private fun unsavedPartialsLocked(stream: StreamContext): List<RangeGroup> {
            if (stream.singleResponseMode || !stream.hasConfirmedValidator()) return emptyList()
            return (activeGroups + pendingQueue).filter {
                it.stream === stream && it.reportedUpTo - it.savedUpTo >= PARTIAL_CHECKPOINT_MIN_BYTES
            }
        }

        private fun flushStreamCommits(stream: StreamContext, notifyCompletion: Boolean = true) {
            val batch: List<CommitRecord>
            val partials = ArrayList<LongRange>()
            synchronized(stream.sidecarLock) {
                batch = synchronized(lock) {
                    for (group in unsavedPartialsLocked(stream)) {
                        partials.add(group.start until group.reportedUpTo)
                        group.savedUpTo = group.reportedUpTo
                    }
                    if (stream.pendingCommits.isEmpty() && partials.isEmpty()) return
                    val copy = ArrayList(stream.pendingCommits)
                    stream.pendingCommits.clear()
                    stream.pendingCommitBytes = 0L
                    stream.lastCheckpointNs = System.nanoTime()
                    copy
                }
                val payload = buildString {
                    for (rec in batch) {
                        if (rec.chunkIndex != null) append(rec.chunkIndex).append('\n')
                        else append(rec.start).append('-').append(rec.end).append('\n')
                    }
                    for (range in partials) append(range.first).append('-').append(range.last).append('\n')
                }
                try {
                    stream.channel.force(false)
                    stream.sidecarOut.write(payload.toByteArray(Charsets.US_ASCII))
                    stream.sidecarOut.flush()
                    (stream.sidecarOut as? FileOutputStream)?.fd?.sync()
                } catch (io: IOException) {
                    if (notifyCompletion) {
                        val storage = StorageWriteException(io)
                        fail(storage)
                        throw storage
                    }
                    throw io
                }
            }
            if (!notifyCompletion) return
            val streamFinished = synchronized(lock) {
                stream.durableRemainingGroups -= batch.size
                stream.durableRemainingGroups == 0 && stream.markFinishedOnce()
            }
            if (streamFinished) reporter.finish(stream.progress)
            synchronized(lock) {
                if (isAllCompleteLocked()) allDone.complete(Unit)
                signalWaitersLocked()
            }
        }

        fun onRateLimit(stream: StreamContext, group: RangeGroup, retryAfterMs: Long?) {
            synchronized(lock) {
                errorsInWindow++
                applyRetryAfterLocked(stream, group, retryAfterMs)
                val nowNs = System.nanoTime()
                if (nowNs - lastRateLimitDropNs >= RATE_LIMIT_COOLDOWN_NS || targetWorkers > rateLimitCap) {
                    val reduced = maxOf(MIN_WORKERS, activeWorkers - 2)
                    rateLimitCap = minOf(rateLimitCap, reduced)
                    targetWorkers = minOf(targetWorkers, rateLimitCap)
                    phase = ScalePhase.SETTLED
                    lastRateLimitDropNs = nowNs
                    signalWaitersLocked()
                }
            }
        }

        fun onConnectionError(stream: StreamContext? = null, group: RangeGroup? = null, retryAfterMs: Long? = null) {
            synchronized(lock) {
                errorsInWindow++
                if (stream != null && group != null) applyRetryAfterLocked(stream, group, retryAfterMs)
            }
        }

        fun tryYieldOnRateLimit(attempt: SpanAttempt, retryAfterMs: Long?): Boolean = synchronized(lock) {
            if (activeWorkers <= targetWorkers || activeWorkers <= 1) return false
            applyRetryAfterLocked(attempt.group.stream, attempt.group, retryAfterMs)
            retireAttemptLocked(attempt.group, attempt, allowUnbisect = true)
            activeWorkers--
            signalWaitersLocked()
            true
        }

        fun abandonHedgeIfNotSole(attempt: SpanAttempt, retryAfterMs: Long?): Boolean = synchronized(lock) {
            val group = attempt.group
            if (group.completed) return true
            applyRetryAfterLocked(group.stream, group, retryAfterMs)
            if (group.attempts.size > 1) {
                retireAttemptLocked(group, attempt, allowUnbisect = false)
                signalWaitersLocked()
                true
            } else {
                attempt.isHedge = false
                group.hedged = false
                false
            }
        }

        private fun retireAttemptLocked(group: RangeGroup, attempt: SpanAttempt, allowUnbisect: Boolean) {
            group.attempts.remove(attempt)
            if (group.completed) return
            if (group.attempts.isNotEmpty()) {
                if (group.attempts.size == 1) {
                    group.attempts[0].isHedge = false
                    group.hedged = false
                } else {
                    group.hedged = group.attempts.any { it.isHedge }
                }
                return
            }
            group.hedged = false
            val parent = group.parentGroup
            val parentPrimary = parent?.attempts?.firstOrNull()
            val canUnbisect = allowUnbisect &&
                parent != null &&
                parentPrimary != null &&
                !parent.hedged &&
                parent.attempts.size == 1 &&
                group.reportedUpTo == group.start &&
                !parent.completed &&
                parent in activeGroups &&
                parent.end == group.start - 1L &&
                !parentPrimary.cancelledByScheduler &&
                !parentPrimary.stoppingEarly &&
                parentPrimary.currentRequestEnd >= group.end &&
                parent.end - parentPrimary.nextOffset >= IO_BUFFER_SIZE
            if (canUnbisect) {
                parent.end = group.end
                if (group.parentOriginalChunkIndex != null && parent.end == parent.initialEnd) {
                    parent.originalChunkIndex = group.parentOriginalChunkIndex
                }
                activeGroups.remove(group)
                group.stream.uncommittedGroups--
                group.stream.durableRemainingGroups--
            } else {
                activeGroups.remove(group)
                pendingQueue.addFirst(group)
            }
        }

        fun sampleAndAdjustConcurrency(): Int = synchronized(lock) {
            if (failed || isAllCompleteLocked()) return 0
            val started = firstByteNs.get()
            if (started == 0L) return 0
            val nowNs = System.nanoTime()
            if (!warmupSettled) {
                if (nowNs - started < WARMUP_SETTLE_NS) return 0
                warmupSettled = true
                lastSampleBytes = observedNetworkBytes.sum()
                lastSampleNs = nowNs
                errorsInWindow = 0
                return 0
            }
            val elapsedNs = nowNs - lastSampleNs
            if (elapsedNs < MIN_SAMPLE_ELAPSED_NS) return 0
            val netBytesNow = observedNetworkBytes.sum()
            val deltaBytes = netBytesNow - lastSampleBytes
            lastSampleBytes = netBytesNow
            lastSampleNs = nowNs

            val hadErrors = errorsInWindow > 0
            errorsInWindow = 0

            val remainingBytes = (totalTransferTarget - maxOf(totalTransferBytes.get(), netBytesNow)).coerceAtLeast(0L)
            if (remainingBytes < SCALE_MIN_REMAINING_BYTES) return 0

            val rate = deltaBytes * 1e9 / elapsedNs
            if (rate <= 0.0) return 0
            val estRemainingSec = remainingBytes / rate

            when (phase) {
                ScalePhase.WARMUP -> {
                    if (hadErrors || estRemainingSec < MIN_SCALE_ETA_SEC) {
                        phase = ScalePhase.SETTLED
                        return 0
                    }
                    priorTarget = targetWorkers
                    priorLevelRate = rate
                    bestRate = maxOf(bestRate, rate)
                    if (targetWorkers < rateLimitCap && hasScalableWorkLocked()) {
                        targetWorkers = minOf(rateLimitCap, targetWorkers + 2)
                        phase = ScalePhase.PROBING
                    } else {
                        phase = ScalePhase.SETTLED
                    }
                }
                ScalePhase.PROBING -> {
                    if (hadErrors) {
                        phase = ScalePhase.SETTLED
                        return 0
                    }
                    if (rate > bestRate) bestRate = rate
                    val workerRatio = if (priorTarget > 0) targetWorkers.toDouble() / priorTarget else 1.0
                    val gain = if (priorLevelRate > 0.0) rate / priorLevelRate - 1.0 else 0.0
                    val efficiency = if (workerRatio > 1.0) gain / (workerRatio - 1.0) else 0.0

                    if (efficiency >= PROBE_EFFICIENCY_MIN && gain >= PROBE_GAIN_MIN) {
                        val step = if (efficiency >= FAST_RAMP_EFFICIENCY && targetWorkers < 12) 4 else 2
                        priorTarget = targetWorkers
                        priorLevelRate = rate
                        if (estRemainingSec >= MIN_SCALE_ETA_SEC && targetWorkers < rateLimitCap && hasScalableWorkLocked()) {
                            targetWorkers = minOf(rateLimitCap, targetWorkers + step)
                        } else {
                            phase = ScalePhase.SETTLED
                        }
                    } else if (rate < priorLevelRate * PROBE_REVERT_RATIO && targetWorkers > initialTarget) {
                        targetWorkers = maxOf(initialTarget, priorTarget)
                        phase = ScalePhase.SETTLED
                        signalWaitersLocked()
                    } else {
                        phase = ScalePhase.SETTLED
                    }
                }
                ScalePhase.SETTLED -> {
                    if (rate > bestRate) bestRate = rate
                }
            }

            val toSpawn = (targetWorkers - activeWorkers).coerceAtLeast(0)
            if (toSpawn > 0) activeWorkers += toSpawn
            toSpawn
        }

        suspend fun nextTask(): WorkItem {
            while (true) {
                currentCoroutineContext().ensureActive()
                var signal: CompletableDeferred<Unit>? = null
                var waitMs = 0L
                synchronized(lock) {
                    if (failed || isAllCompleteLocked()) {
                        activeWorkers--
                        return WorkItem.Done
                    }
                    if (activeWorkers > targetWorkers && activeWorkers > 1) {
                        activeWorkers--
                        return WorkItem.Done
                    }
                    val nowNs = System.nanoTime()
                    val pending = pollPendingLocked(nowNs)
                    if (pending != null) {
                        activeGroups.add(pending)
                        busyWorkers++
                        return WorkItem.Execute(startAttemptLocked(pending, pending.reportedUpTo, isHedge = false))
                    }
                    val stalledTail = tryHedgeLocked(nowNs, onlyStalledSmall = true)
                    if (stalledTail != null) {
                        busyWorkers++
                        return WorkItem.Execute(stalledTail)
                    }
                    val bisected = tryBisectLocked(nowNs)
                    if (bisected != null) {
                        busyWorkers++
                        return WorkItem.Execute(bisected)
                    }
                    val hedged = tryHedgeLocked(nowNs, onlyStalledSmall = false)
                    if (hedged != null) {
                        busyWorkers++
                        return WorkItem.Execute(hedged)
                    }
                    signal = waiterSignal
                    waitMs = nextHedgeDelayMsLocked(nowNs)
                }
                withTimeoutOrNull(waitMs) { signal!!.await() }
            }
        }

        private fun startAttemptLocked(group: RangeGroup, reqStart: Long, isHedge: Boolean): SpanAttempt {
            val attempt = SpanAttempt(group, reqStart, isHedge)
            group.attempts.add(attempt)
            return attempt
        }

        private fun tryBisectLocked(nowNs: Long): SpanAttempt? {
            var bestGroup: RangeGroup? = null
            var bestRemaining = BISECT_MIN_REMAINING - 1L
            var bestBase = 0L

            for (group in activeGroups) {
                if (group.completed || group.hedged || group.stream.singleResponseMode || !group.stream.hasConfirmedValidator()) continue
                if (groupNotBeforeNsLocked(group) > nowNs) continue
                val primary = group.attempts.firstOrNull() ?: continue
                val base = maxOf(group.reportedUpTo, group.attempts.maxOfOrNull { it.nextOffset } ?: group.start)
                val remaining = group.end - base + 1L
                if (remaining < BISECT_MIN_REMAINING) continue
                val elapsedNs = (nowNs - primary.startedNs).coerceAtLeast(1L)
                if (elapsedNs < BISECT_MIN_AGE_NS) continue
                val attemptBytes = (primary.nextOffset - primary.requestStart).coerceAtLeast(0L)
                if (attemptBytes > 0L) {
                    val rate = attemptBytes * 1e9 / elapsedNs
                    if (rate > 1.0 && remaining / rate < BISECT_MIN_ETA_SEC) continue
                }
                if (remaining > bestRemaining) {
                    bestRemaining = remaining
                    bestGroup = group
                    bestBase = base
                }
            }
            val target = bestGroup ?: return null
            val rawMid = bestBase + bestRemaining / 2L
            val alignedDown = rawMid and -BISECT_ALIGNMENT
            val alignedUp = (rawMid + BISECT_ALIGNMENT - 1L) and -BISECT_ALIGNMENT
            val mid = when {
                alignedDown - bestBase >= BISECT_MIN_HALF && target.end - alignedDown + 1L >= BISECT_MIN_HALF -> alignedDown
                alignedUp - bestBase >= BISECT_MIN_HALF && target.end - alignedUp + 1L >= BISECT_MIN_HALF -> alignedUp
                else -> return null
            }
            val stolenEnd = target.end
            val savedChunkIndex = target.originalChunkIndex
            target.end = mid - 1L
            target.originalChunkIndex = null

            val stolenGroup = RangeGroup(
                stream = target.stream,
                start = mid,
                end = stolenEnd,
                originalChunkIndex = null,
                parentGroup = target,
                parentOriginalChunkIndex = savedChunkIndex
            )
            target.stream.uncommittedGroups++
            target.stream.durableRemainingGroups++
            activeGroups.add(stolenGroup)
            return startAttemptLocked(stolenGroup, mid, isHedge = false)
        }

        private fun tryHedgeLocked(nowNs: Long, onlyStalledSmall: Boolean): SpanAttempt? {
            var candidate: RangeGroup? = null
            var worstScore = -1.0

            for (group in activeGroups) {
                if (group.completed || group.hedged || group.stream.singleResponseMode || !group.stream.hasConfirmedValidator()) continue
                if (groupNotBeforeNsLocked(group) > nowNs) continue
                val primary = group.attempts.firstOrNull() ?: continue
                if (primary.inBackoff) continue
                val hedgeStart = group.reportedUpTo
                val remaining = group.end - hedgeStart + 1L
                if (remaining <= 0L) continue

                val idleNs = nowNs - primary.lastProgressNs
                val stalled = idleNs >= STALL_HEDGE_NS
                if (onlyStalledSmall) {
                    if (!stalled || remaining >= BISECT_MIN_REMAINING) continue
                    val score = idleNs.toDouble()
                    if (score > worstScore) {
                        worstScore = score
                        candidate = group
                    }
                    continue
                }

                if (stalled) {
                    val score = 1e15 + idleNs.toDouble()
                    if (score > worstScore) {
                        worstScore = score
                        candidate = group
                    }
                    continue
                }

                val elapsedNs = nowNs - primary.startedNs
                if (elapsedNs < SLOW_HEDGE_MIN_AGE_NS) continue
                val attemptBytes = (primary.nextOffset - primary.requestStart).coerceAtLeast(0L)
                if (attemptBytes <= 0L) continue

                val attemptRate = attemptBytes * 1e9 / elapsedNs
                val estRemainingSec = if (attemptRate > 1.0) remaining / attemptRate else Double.POSITIVE_INFINITY
                val streamDownloaded = (group.stream.progress.done.get() - group.stream.progress.resumed).coerceAtLeast(0L)
                val streamElapsedNs = (nowNs - group.stream.progress.started).coerceAtLeast(1_000_000L)
                val streamRate = streamDownloaded * 1e9 / streamElapsedNs

                val isSlowPeer = streamRate > 0.0 &&
                    attemptRate < streamRate * SLOW_PEER_RATE_RATIO &&
                    estRemainingSec >= SLOW_PEER_MIN_ETA_SEC
                val isLongTail = estRemainingSec >= LONG_TAIL_ETA_SEC

                if (isSlowPeer || isLongTail) {
                    val score = estRemainingSec.coerceAtMost(1e12)
                    if (score > worstScore) {
                        worstScore = score
                        candidate = group
                    }
                }
            }

            val target = candidate ?: return null
            target.hedged = true
            return startAttemptLocked(target, target.reportedUpTo, isHedge = true)
        }

        private fun nextHedgeDelayMsLocked(nowNs: Long): Long {
            var soonestNs = Long.MAX_VALUE
            for (group in pendingQueue) {
                val waitNs = groupNotBeforeNsLocked(group) - nowNs
                if (waitNs > 0L) soonestNs = minOf(soonestNs, waitNs)
            }
            for (stream in streams) {
                if (stream.pendingSource.hasMore()) {
                    val waitNs = stream.notBeforeNs - nowNs
                    if (waitNs > 0L) soonestNs = minOf(soonestNs, waitNs)
                }
            }
            for (group in activeGroups) {
                if (group.completed || group.hedged) continue
                val retryWaitNs = groupNotBeforeNsLocked(group) - nowNs
                if (retryWaitNs > 0L) {
                    soonestNs = minOf(soonestNs, retryWaitNs)
                    continue
                }
                val primary = group.attempts.firstOrNull() ?: continue
                if (primary.inBackoff) {
                    soonestNs = minOf(soonestNs, 250_000_000L)
                    continue
                }
                val base = maxOf(group.reportedUpTo, group.attempts.maxOfOrNull { it.nextOffset } ?: group.start)
                val remaining = group.end - base + 1L
                if (remaining >= BISECT_MIN_REMAINING) {
                    val untilBisect = (BISECT_MIN_AGE_NS - (nowNs - primary.startedNs)).coerceAtLeast(50_000_000L)
                    soonestNs = minOf(soonestNs, untilBisect)
                }
                val untilStall = (STALL_HEDGE_NS - (nowNs - primary.lastProgressNs)).coerceAtLeast(50_000_000L)
                val untilSlow = (SLOW_HEDGE_MIN_AGE_NS - (nowNs - primary.startedNs)).coerceAtLeast(50_000_000L)
                soonestNs = minOf(soonestNs, untilStall, untilSlow)
            }
            if (soonestNs == Long.MAX_VALUE) return 5_000L
            return ((soonestNs + 999_999L) / 1_000_000L).coerceIn(50L, 1_000L)
        }

        private fun hasScalableWorkLocked(): Boolean {
            if (pendingQueue.isNotEmpty() || streams.any { it.pendingSource.hasMore() }) return true
            for (group in activeGroups) {
                if (group.completed || group.hedged) continue
                val base = maxOf(group.reportedUpTo, group.attempts.maxOfOrNull { it.nextOffset } ?: group.start)
                if (group.end - base + 1L >= BISECT_MIN_REMAINING) return true
            }
            return false
        }

        private fun isAllCompleteLocked(): Boolean = streams.all { it.durableRemainingGroups == 0 }

        private fun signalWaitersLocked() {
            val current = waiterSignal
            waiterSignal = CompletableDeferred()
            current.complete(Unit)
        }
    }

    private companion object {
        const val IO_BUFFER_SIZE = 256 * 1024
        const val FLUSH_MIN_BYTES = 16 * 1024
        const val FLUSH_INTERVAL_NS = 250_000_000L
        const val CHECKPOINT_MAX_BYTES = 64L shl 20
        const val CHECKPOINT_INTERVAL_NS = 500_000_000L
        const val PARTIAL_CHECKPOINT_INTERVAL_NS = 2_000_000_000L
        const val PARTIAL_CHECKPOINT_MIN_BYTES = 256L * 1024

        const val INITIAL_WORKERS_VIDEO_ONLY = 6
        const val INITIAL_WORKERS_WITH_AUDIO = 8
        const val MIN_WORKERS = 1
        const val MAX_WORKERS = 16

        const val BISECT_MIN_REMAINING = 1L shl 20
        const val BISECT_MIN_HALF = 512L shl 10
        const val BISECT_ALIGNMENT = 4096L
        const val BISECT_MIN_AGE_NS = 250_000_000L
        const val BISECT_MIN_ETA_SEC = 0.35

        const val STALL_HEDGE_NS = 1_500_000_000L
        const val SLOW_HEDGE_MIN_AGE_NS = 1_000_000_000L
        const val SLOW_PEER_RATE_RATIO = 0.25
        const val SLOW_PEER_MIN_ETA_SEC = 0.25
        const val LONG_TAIL_ETA_SEC = 1.5

        const val SAMPLE_INTERVAL_MS = 250L
        const val WARMUP_POLL_INTERVAL_MS = 125L
        const val WARMUP_SETTLE_NS = 120_000_000L
        const val MIN_SAMPLE_ELAPSED_NS = 180_000_000L
        const val SCALE_MIN_REMAINING_BYTES = 2L shl 20
        const val MIN_SCALE_ETA_SEC = 0.90
        const val PROBE_EFFICIENCY_MIN = 0.25
        const val PROBE_GAIN_MIN = 0.06
        const val FAST_RAMP_EFFICIENCY = 0.60
        const val PROBE_REVERT_RATIO = 0.90
        const val RATE_LIMIT_COOLDOWN_NS = 500_000_000L

        const val RETRY_WINDOW_MS = 600_000L
        const val RETRY_RESET_BYTES = 64L * 1024
        const val COVER_RETRY_WINDOW_MS = 60_000L
        const val HEDGE_MAX_RETRIES = 3
        const val MAX_FORBIDDEN_REFRESHES = 4
        const val INITIAL_BACKOFF_MS = 250L
        const val MAX_BACKOFF_MS = 10_000L
        const val MAX_RETRY_AFTER_MS = 15_000L
        const val MAX_COVER_BYTES = 10L shl 20

        val defaultClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(32, 2, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 32
            })
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        fun mergeIntervals(intervals: List<LongRange>): List<LongRange> {
            if (intervals.isEmpty()) return emptyList()
            val sorted = intervals.sortedBy { it.first }
            val merged = ArrayList<LongRange>(sorted.size)
            var curStart = sorted[0].first
            var curEnd = sorted[0].last
            for (i in 1 until sorted.size) {
                val next = sorted[i]
                if (next.first - 1L <= curEnd) {
                    if (next.last > curEnd) curEnd = next.last
                } else {
                    merged.add(curStart..curEnd)
                    curStart = next.first
                    curEnd = next.last
                }
            }
            merged.add(curStart..curEnd)
            return merged
        }

        fun subtractIntervalsFrom(chunk: LongRange, merged: List<LongRange>, startIndex: Int): List<LongRange> {
            if (startIndex >= merged.size) return listOf(chunk)
            val gaps = ArrayList<LongRange>()
            var cursor = chunk.first
            for (i in startIndex until merged.size) {
                val done = merged[i]
                if (done.last < cursor) continue
                if (done.first > chunk.last) break
                if (done.first > cursor) gaps.add(cursor until done.first)
                if (done.last >= chunk.last) return gaps
                cursor = done.last + 1L
            }
            if (cursor <= chunk.last) gaps.add(cursor..chunk.last)
            return gaps
        }
    }
}
