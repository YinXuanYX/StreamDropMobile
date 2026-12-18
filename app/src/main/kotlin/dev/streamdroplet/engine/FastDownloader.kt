package dev.streamdroplet.engine

import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.FormatSelector
import dev.streamdroplet.domain.MediaInfo
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.codecName
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

internal class FastFallbackException(message: String) : Exception(message)

internal data class FastPlan(
    val output: OutputChoice.Video,
    val video: DirectStream,
    val audio: DirectStream?,
    val encodeAudioToAac: Boolean,
    val info: MediaInfo
)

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

internal data class ContentRange(val start: Long, val end: Long, val total: Long)

private val rangePattern = Regex("""bytes ([0-9]+)-([0-9]+)/([0-9]+)""")

internal fun parseContentRange(header: String?): ContentRange? {
    val fields = rangePattern.matchEntire(header ?: return null)?.groupValues ?: return null
    val start = fields[1].toLongOrNull() ?: return null
    val end = fields[2].toLongOrNull() ?: return null
    val total = fields[3].toLongOrNull() ?: return null
    return ContentRange(start, end, total).takeIf { start <= end && end < total }
}

internal fun sanitizeOutputFilename(title: String?, fallbackId: String, ext: String): String {
    fun clean(value: String) = value.filterNot { it.isISOControl() }
        .replace(Regex("""[/\\:*?"<>|]"""), "_").replace(Regex("""\s+"""), " ").trim('.', ' ')

    val stem = clean(title.orEmpty()).ifBlank { clean(fallbackId) }.ifBlank { "video" }
    val suffix = ".$ext"
    val bytes = stem.toByteArray()
    var end = minOf(bytes.size, 150 - suffix.toByteArray().size)
    while (end < bytes.size && (bytes[end].toInt() and 0xc0) == 0x80) end--
    return String(bytes, 0, end, Charsets.UTF_8).trimEnd('.', ' ') + suffix
}

private val mp4VideoCodecs = setOf("H.264", "HEVC", "VP9", "AV1")
private val safeFormatId = Regex("[A-Za-z0-9._+-]{1,180}")

internal fun resolveFastPlan(request: DownloadRequest, cached: CachedExtraction): FastPlan? {
    val output = request.output as? OutputChoice.Video ?: return null
    if (request.embedCover && output.container.holdsCover) return null
    val pick = request.streams ?: run {
        val options = FormatSelector.options(cached.info).video[output.container].orEmpty()
        val quality = output.quality
        val selected = options.find { it.quality == quality }
            ?: options.filter { (it.quality.tier ?: Int.MAX_VALUE) < (quality.tier ?: Int.MAX_VALUE) }
                .maxByOrNull { it.quality.tier ?: 0 }
            ?: FormatSelector.defaultQuality(options)?.let { default -> options.find { it.quality == default } }
        selected?.pick ?: return null
    }
    fun resolve(id: String) = cached.streamsById[id]?.takeIf {
        it.isDirectHttp && (it.contentLength ?: 0) > 0 && it.url.toHttpUrlOrNull() != null &&
            safeFormatId.matches(it.formatId)
    }
    val video = resolve(pick.videoId ?: return null) ?: return null
    val audio = pick.audioId?.let { resolve(it) ?: return null }
    if (audio?.formatId.equals(video.formatId, ignoreCase = true)) return null
    when (output.container) {
        VideoContainer.MP4 -> {
            if (codecName(video.vcodec) !in mp4VideoCodecs) return null
            val codec = if (audio != null) audio.acodec else video.acodec
            if (audio != null || codec != null) {
                val aac = codec.orEmpty().startsWith("mp4a", true) || codec.orEmpty().startsWith("aac", true)
                if (!aac && !(pick.encodeAudioToAac && audio != null)) return null
            }
        }
        VideoContainer.MKV -> Unit
        VideoContainer.WEBM -> if (video.ext != "webm" || audio != null && audio.ext != "webm") return null
    }
    return FastPlan(output, video, audio, pick.encodeAudioToAac && audio != null, cached.info)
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
    private val client: OkHttpClient = defaultClient
) {
    suspend fun download(plan: FastPlan, spec: DownloadSpec, emitLine: (String) -> Unit) = withContext(Dispatchers.IO) {
        val fastDir = File(spec.workDir, "tmp/sd-fast")
        val container = plan.output.container
        val title = plan.info.title ?: spec.title
        val output = File(spec.workDir, sanitizeOutputFilename(title, plan.info.id, container.ext))
        val staged = File(fastDir, "mux.${container.ext}")
        try {
            val (video, audio) = transfer(plan, fastDir, emitLine)
            emitLine("[sdpp] Merger started")
            val args = buildFfmpegMuxArgs(
                ffmpegPath, video, audio, staged, container, plan.encodeAudioToAac,
                audio != null || plan.video.acodec != null, spec.request?.embedMetadata == true,
                title, plan.info.uploader ?: spec.uploader, plan.info.webpageUrl ?: spec.url, spec.claimedAtUtc
            )
            if (mux(args) != 0 || !staged.isFile || staged.length() == 0L || !staged.renameTo(output)) {
                throw FastFallbackException("Mux failed")
            }
            fastDir.deleteRecursively()
            emitLine("[sdpp] Merger finished")
            File(spec.workDir, "outputs.txt").writeText(output.canonicalPath + "\n")
            File(spec.workDir, "playlist-index.txt").writeText("NA\n")
        } catch (error: CancellationException) {
            discardUnfinishedMux(staged)
            throw error
        } catch (error: Exception) {
            discardFastState(fastDir)
            throw error
        }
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

    internal suspend fun transfer(plan: FastPlan, fastDir: File, emitLine: (String) -> Unit): Pair<File, File?> =
        coroutineScope {
            fastDir.mkdirs()
            val video = StreamProgress(plan.video)
            val audio = plan.audio?.let(::StreamProgress)
            val reporter = Reporter(listOfNotNull(video, audio), emitLine)
            val reporting = launch(Dispatchers.IO) { reporter.run() }
            try {
                val sound = audio?.let { async(Dispatchers.IO) { downloadStream(it, fastDir, 2, reporter) } }
                val picture = async(Dispatchers.IO) { downloadStream(video, fastDir, 6, reporter) }
                val files = picture.await() to sound?.await()
                reporter.close()
                reporting.join()
                files
            } finally {
                reporter.close()
                if (!reporting.isCompleted) reporting.cancel()
            }
        }

    private suspend fun downloadStream(
        progress: StreamProgress,
        fastDir: File,
        workers: Int,
        reporter: Reporter
    ): File {
        val id = progress.stream.formatId
        val total = progress.total
        val chunks = planChunks(total)
        val part = File(fastDir, "stream-$id.part")
        val sidecar = File(fastDir, "stream-$id.chunks")
        val header = "v1 $total ${chunks.size}"
        val completed = readCompleted(sidecar, header, part.length() == total, chunks.indices)
        progress.resumed = completed.sumOf { chunks[it].byteCount }
        progress.done.set(progress.resumed)
        if (progress.resumed > 0) reporter.notify(progress)

        val streamClient = if (progress.stream.cookies.isNotEmpty()) {
            client.newBuilder().cookieJar(object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
                override fun loadForRequest(url: HttpUrl): List<Cookie> =
                    progress.stream.cookies.filter { it.matches(url) }
            }).build()
        } else {
            client
        }

        RandomAccessFile(part, "rw").use { file ->
            file.setLength(total)
            val channel = file.channel
            val queue = Channel<Int>(workers)
            coroutineScope {
                repeat(minOf(workers, chunks.size - completed.size)) {
                    launch(Dispatchers.IO) {
                        val buffer = ByteArray(64 * 1024)
                        for (index in queue) {
                            downloadChunk(streamClient, chunks[index], channel, buffer, progress, reporter)
                            synchronized(sidecar) { sidecar.appendText("$index\n") }
                        }
                    }
                }
                for (index in chunks.indices) if (index !in completed) queue.send(index)
                queue.close()
            }
        }
        reporter.finish(progress)
        return part
    }

    private fun readCompleted(sidecar: File, header: String, partMatches: Boolean, indices: IntRange): Set<Int> {
        if (partMatches && sidecar.isFile) {
            val text = sidecar.readText()
            if (text.startsWith("$header\n")) {
                val complete = truncateUnterminatedTrailingLine(sidecar, text)
                return complete.lineSequence().drop(1).mapNotNull { it.toIntOrNull() }.filter { it in indices }.toSet()
            }
        }
        sidecar.writeText("$header\n")
        return emptySet()
    }

    private fun truncateUnterminatedTrailingLine(sidecar: File, text: String): String {
        val complete = text.substring(0, text.lastIndexOf('\n') + 1)
        if (complete.length != text.length) sidecar.writeText(complete)
        return complete
    }

    private suspend fun downloadChunk(
        streamClient: OkHttpClient,
        range: LongRange,
        file: FileChannel,
        buffer: ByteArray,
        progress: StreamProgress,
        reporter: Reporter
    ) {
        val hasScopedCookies = progress.stream.cookies.isNotEmpty()
        val request = Request.Builder().url(progress.stream.url).apply {
            for ((name, value) in progress.stream.headers) {
                if (
                    !name.equals("Range", true) &&
                    !name.equals("Accept-Encoding", true) &&
                    !(hasScopedCookies && name.equals("Cookie", true))
                ) header(name, value)
            }
            header("Range", "bytes=${range.first}-${range.last}")
            header("Accept-Encoding", "identity")
        }.build()

        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            var written = 0L
            try {
                val call = streamClient.newCall(request)
                suspendCancellableCoroutine<Unit> { continuation ->
                    continuation.invokeOnCancellation { call.cancel() }
                    continuation.resumeWith(runCatching {
                        call.execute().use { response ->
                            validate(response, range, progress.total)
                            val input = requireNotNull(response.body).byteStream()
                            while (true) {
                                continuation.context.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (written + count > range.byteCount) throw FastFallbackException("Oversized range")
                                val bytes = ByteBuffer.wrap(buffer, 0, count)
                                while (bytes.hasRemaining()) {
                                    file.write(bytes, range.first + written + bytes.position())
                                }
                                written += count
                                if (progress.done.getAndAdd(count.toLong()) == 0L) reporter.notify(progress)
                            }
                            if (written != range.byteCount) throw IOException("Incomplete range")
                        }
                    })
                }
                return
            } catch (error: IOException) {
                progress.done.addAndGet(-written)
                currentCoroutineContext().ensureActive()
                if (attempt >= 30) throw error
                delay(minOf(20_000L, 1_000L shl minOf(attempt, 5)))
                attempt++
            }
        }
    }

    private fun validate(response: Response, range: LongRange, total: Long) {
        when (val code = response.code) {
            206 -> if (parseContentRange(response.header("Content-Range")) != ContentRange(range.first, range.last, total)) {
                throw FastFallbackException("Invalid Content-Range")
            }
            200 -> if (range.first != 0L || range.last != total - 1) throw FastFallbackException("Server ignored Range")
            429, in 500..599 -> throw IOException("HTTP $code")
            else -> throw FastFallbackException("HTTP $code")
        }
        if (!response.header("Content-Encoding", "identity").equals("identity", true)) {
            throw FastFallbackException("Encoded range")
        }
    }

    private companion object {
        val defaultClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(16, 2, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            })
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
