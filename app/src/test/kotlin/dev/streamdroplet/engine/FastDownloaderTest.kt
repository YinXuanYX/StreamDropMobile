package dev.streamdroplet.engine

import dev.streamdroplet.domain.Analysis
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.MediaInfoParser
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.Progress
import dev.streamdroplet.domain.ProgressLine
import dev.streamdroplet.domain.StreamPick
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoQuality
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Cookie
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FastDownloaderTest {
    @get:Rule val temp = TemporaryFolder()

    private val video = DirectStream("137", "https://cdn.test/v", "mp4", "avc1.64002a", null, 123L, emptyMap(), true)
    private val audio = DirectStream("140", "https://cdn.test/a", "m4a", null, "mp4a.40.2", 99L, emptyMap(), true)
    private val output = OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080)
    private val request = DownloadRequest(
        source = Links.parse("https://example.org/video").links.single(), output = output,
        streams = StreamPick("137", "140", false), embedCover = false
    )
    private val info = (MediaInfoParser.parse(
        """{"id":"clip","extractor_key":"Test","formats":[
            {"format_id":"137","vcodec":"avc1","height":1080},
            {"format_id":"136","vcodec":"avc1","height":720},
            {"format_id":"140","acodec":"mp4a"}
        ]}"""
    ) as Analysis.Item).info

    private fun cached(vararg streams: DirectStream) = CachedExtraction(
        "clip", request.source.input, null, 0, Long.MAX_VALUE, info, streams.associateBy { it.formatId }, null
    )

    @Test fun chunksCoverEveryByteOnce() {
        assertTrue(planChunks(-1).isEmpty())
        assertTrue(planChunks(0).isEmpty())
        val mib = 1L shl 20
        val sizes = mapOf(
            100_000L to 1, 1_572_864L to 1, 1_572_865L to 2, 2 * mib to 2,
            4 * mib to 2, 5 * mib to 5, 10 * mib to 6, 40 * mib to 10, 282 * mib to 71
        )
        for ((size, count) in sizes) {
            val chunks = planChunks(size)
            assertEquals(count, chunks.size)
            var next = 0L
            for (chunk in chunks) {
                assertEquals(next, chunk.first)
                assertTrue(chunk.last - chunk.first + 1 in 1..4 * mib)
                next = chunk.last + 1
            }
            assertEquals(size, next)
        }
        assertEquals(listOf(0L..999_999L, 1_000_000L..1_999_999L), planChunks(2_000_000))
        assertTrue(planChunks(5 * mib, mib).all { it.last - it.first < mib })
    }

    @Test fun parsesOnlyExactBoundedRanges() {
        assertEquals(ContentRange(0, 0, 1), parseContentRange("bytes 0-0/1"))
        assertEquals(ContentRange(1, 999, 4_000_000_000L), parseContentRange("bytes 1-999/4000000000"))
        for (header in listOf(null, "", "bytes */9", "bytes 0-1/*", "bytes 4-3/5", "bytes 2-5/5",
            "bytes 0-9/8", "items 0-1/2", "bytes 0-1/2 ", "bytes -1-1/2", "bytes 0-1/99999999999999999999")) {
            assertNull(header, parseContentRange(header))
        }
    }

    @Test fun filenameSanitizesBothTitleAndFallbackAndPreservesCodePoints() {
        assertEquals("a_b_c_d______ e.mp4", sanitizeOutputFilename(" ..a/b\\c:d*?\"<>|   e\u0000.. ", "id", "mp4"))
        assertEquals("clip_id.webm", sanitizeOutputFilename(" .\t.", "clip/id", "webm"))
        assertEquals("clip.mkv", sanitizeOutputFilename(null, "clip", "mkv"))
        for (unit in listOf("海", "🦦", "海🦦")) {
            val name = sanitizeOutputFilename(unit.repeat(100), "id", "mp4")
            assertTrue(name.toByteArray().size in 144..150)
            assertTrue(name.endsWith(".mp4"))
            assertTrue(unit.repeat(100).startsWith(name.removeSuffix(".mp4")))
            assertEquals(name, String(name.toByteArray(), Charsets.UTF_8))
        }
    }

    @Test fun mp4RequiresCompatibleCodecsOrExplicitAudioConversion() {
        for (codec in listOf("AVC1.42", "h264", "HEV1", "hvc1", "h265", "hevc", "bytevc1", "vp9", "VP09", "av01")) {
            val plan = requireNotNull(resolveFastPlan(request, cached(video.copy(vcodec = codec), audio)))
            assertFalse(plan.encodeAudioToAac)
            assertEquals(audio, plan.audio)
        }
        assertNull(resolveFastPlan(request, cached(video.copy(vcodec = "vp8"), audio)))
        val opus = cached(video, audio.copy(acodec = "opus"))
        assertNull(resolveFastPlan(request, opus))
        val convert = request.copy(streams = StreamPick("137", "140", true))
        assertTrue(requireNotNull(resolveFastPlan(convert, opus)).encodeAudioToAac)
        val progressive = request.copy(streams = StreamPick("137", null, false))
        assertNotNull(resolveFastPlan(progressive, cached(video.copy(acodec = "aac"))))
        assertNull(resolveFastPlan(progressive, cached(video.copy(acodec = "opus"))))
    }

    @Test fun mkvAndWebmUseTheirOwnContainerRules() {
        val mkv = request.copy(output = output.copy(container = VideoContainer.MKV))
        val webm = request.copy(output = output.copy(container = VideoContainer.WEBM), embedCover = true)
        val picture = video.copy(vcodec = "vp8", ext = "webm")
        val sound = audio.copy(acodec = "opus", ext = "webm")
        assertNotNull(resolveFastPlan(mkv, cached(picture, audio)))
        assertNotNull(resolveFastPlan(webm, cached(picture, sound)))
        assertNull(resolveFastPlan(webm, cached(picture, audio)))
        assertNull(resolveFastPlan(webm, cached(video, sound)))
    }

    @Test fun batchSelectionUsesExactThenLowerThenDefaultQuality() {
        val entry = cached(video, audio, video.copy(formatId = "136"))
        fun select(quality: VideoQuality) = resolveFastPlan(
            request.copy(streams = null, output = output.copy(quality = quality)), entry
        )?.video?.formatId
        assertEquals("136", select(VideoQuality.P720))
        assertEquals("137", select(VideoQuality.P1440))
        assertEquals("137", select(VideoQuality.P360))
        assertEquals("137", select(VideoQuality.BEST))
    }

    @Test fun unsupportedRequestsAndMissingStreamsFallBack() {
        val entry = cached(video, audio)
        assertNull(resolveFastPlan(request.copy(embedCover = true), entry))
        assertNull(resolveFastPlan(request.copy(output = OutputChoice.Audio(AudioFormat.MP3, 192)), entry))
        assertNull(resolveFastPlan(request.copy(streams = StreamPick(null, "140", false)), entry))
        assertNull(resolveFastPlan(request, cached(video)))
        assertNull(resolveFastPlan(request, cached(audio)))
        assertNull(resolveFastPlan(request, cached(video.copy(contentLength = null), audio)))
        assertNull(resolveFastPlan(request, cached(video, audio.copy(contentLength = 0))))
        assertNull(resolveFastPlan(request, cached(video.copy(isDirectHttp = false), audio)))
        assertNull(resolveFastPlan(request, cached(video, audio.copy(url = "file:///private"))))
        assertNull(resolveFastPlan(request, cached(video.copy(url = "https://"), audio)))
    }

    private fun mux(
        container: VideoContainer = VideoContainer.MP4,
        convert: Boolean = false,
        metadata: Boolean = true,
        separate: Boolean = true,
        hasAudio: Boolean = true
    ) = buildFfmpegMuxArgs(
        "libffmpeg.so", File("v"), File("a").takeIf { separate }, File("clip.${container.ext}"),
        container, convert, hasAudio, metadata, "My title", "Creator", "https://site.test", "2026-01-01T00:00:00Z"
    )

    @Test fun mp4CombinesMappingCopyAndMetadataInOneCommand() {
        assertEquals(
            listOf("libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin", "-i", "v",
                "-i", "a", "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy", "-c:a", "copy",
                "-metadata", "title=My title", "-metadata", "artist=Creator", "-metadata", "comment=https://site.test",
                "-metadata", "creation_time=2026-01-01T00:00:00Z", "clip.mp4"),
            mux()
        )
    }

    @Test fun mp4CanEncodeAudioAndAlwaysKeepsTheClaimTime() {
        val args = mux(convert = true, metadata = false)
        assertTrue(args.windowed(4).contains(listOf("-c:a", "aac", "-b:a", "192k")))
        assertEquals(1, args.count { it == "-metadata" })
        assertEquals("creation_time=2026-01-01T00:00:00Z", args[args.lastIndex - 1])
    }

    @Test fun progressiveInputMapsAllAndOtherContainersOmitClaimTime() {
        for (container in listOf(VideoContainer.MKV, VideoContainer.WEBM)) {
            val args = mux(container, separate = false)
            assertTrue(args.none { it.startsWith("creation_time=") })
            assertEquals(1, args.count { it == "-i" })
            assertTrue(args.windowed(2).contains(listOf("-map", "0")))
            assertTrue(args.windowed(2).contains(listOf("-c:a", "copy")))
        }
        assertFalse("-c:a" in mux(separate = false, hasAudio = false))
    }

    private val downloader = FastDownloader("unused", "", OkHttpClient.Builder().retryOnConnectionFailure(false).build())

    private fun plan(server: RangeServer, withAudio: Boolean = false): FastPlan {
        val headers = mapOf("rAnGe" to "bytes=0-1", "Accept-encoding" to "gzip", "X-Test" to "private-value")
        fun local(stream: DirectStream) = stream.copy(
            url = "${server.url}/${stream.formatId}?sig=secret",
            contentLength = server.data.getValue(stream.formatId).size.toLong(), headers = headers
        )
        return FastPlan(output, local(video), audio.takeIf { withAudio }?.let(::local), false, info)
    }

    private fun transfer(server: RangeServer, withAudio: Boolean = false, emit: (String) -> Unit = {}) = runBlocking {
        withTimeout(10_000) { downloader.transfer(plan(server, withAudio), temp.root, emit) }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    @Test fun parallelAudioAndVideoAreByteExactAndReportOnlySafeProgress() {
        val data = mapOf("137" to Random(1).nextBytes(10 shl 20), "140" to Random(2).nextBytes(2 shl 20))
        val ready = CountDownLatch(8)
        RangeServer(data) {
            ready.countDown()
            if (ready.await(5, TimeUnit.SECONDS)) 206 else 403
        }.use { server ->
            val lines = mutableListOf<String>()
            val (picture, sound) = transfer(server, withAudio = true) { lines.add(it) }
            assertArrayEquals(sha256(data.getValue("137")), sha256(picture.readBytes()))
            assertArrayEquals(sha256(data.getValue("140")), sha256(requireNotNull(sound).readBytes()))
            assertEquals(8, server.requests.size)
            assertTrue(server.requests.all { it.headers["accept-encoding"] == "identity" && it.headers["x-test"] == "private-value" })
            assertTrue(lines.none { "secret" in it || "private-value" in it || "http" in it })
            val events = lines.map { Progress.parse(it) as ProgressLine.Download }
            for ((id, bytes) in data) {
                val updates = events.filter { it.formatId == id }
                assertEquals("downloading", updates.first().status)
                assertEquals("finished", updates.last().status)
                assertEquals(1, updates.count { it.status == "finished" })
                assertEquals(bytes.size.toLong(), updates.last().downloadedBytes)
                assertTrue(updates.all { it.totalBytes == bytes.size.toLong() && it.speedBytesPerSec != null })
            }
        }
    }

    @Test fun resumeCreditsAndSkipsCompletedChunks() {
        val data = Random(3).nextBytes(2 shl 20)
        val half = data.size / 2
        File(temp.root, "stream-137.part").writeBytes(data.copyOf(half).copyOf(data.size))
        File(temp.root, "stream-137.chunks").writeText("v1 ${data.size} 2\n0\n0\n")
        val firstLine = CountDownLatch(1)
        RangeServer(mapOf("137" to data)) {
            firstLine.await(3, TimeUnit.SECONDS)
            206
        }.use { server ->
            val lines = mutableListOf<String>()
            val result = transfer(server) {
                lines.add(it)
                firstLine.countDown()
            }
            assertEquals(half until data.size, server.requests.single().range)
            assertEquals(half.toLong(), (Progress.parse(lines.first()) as ProgressLine.Download).downloadedBytes)
            assertArrayEquals(data, result.first.readBytes())
            transfer(server)
            assertEquals(1, server.requests.size)
        }
    }

    @Test fun staleOrTruncatedPartCannotClaimCompletion() {
        val data = Random(4).nextBytes(4096)
        val sidecar = File(temp.root, "stream-137.chunks")
        RangeServer(mapOf("137" to data)).use { server ->
            sidecar.writeText("v1 4096 1\n0\n")
            val part = File(temp.root, "stream-137.part")
            part.writeBytes(ByteArray(4095))
            assertArrayEquals(data, transfer(server).first.readBytes())
            part.writeBytes(ByteArray(4096))
            sidecar.writeText("v1 4097 1\n0\n")
            assertArrayEquals(data, transfer(server).first.readBytes())
            part.writeBytes(ByteArray(4096))
            sidecar.writeText("v1 4096 1\n0")
            assertArrayEquals(data, transfer(server).first.readBytes())
            assertEquals(3, server.requests.size)
        }
    }

    @Test fun permanentHttpErrorsNeverRetry() {
        for (status in listOf(403, 404, 410, 416)) {
            RangeServer(mapOf("137" to ByteArray(4096))) { status }.use { server ->
                val error = assertThrows(FastFallbackException::class.java) { transfer(server) }
                assertEquals("HTTP $status", error.message)
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test fun forbiddenAudioCancelsBlockedVideoAndCleansOnlyFastFiles() {
        val work = temp.newFolder()
        val other = File(work, "tmp/yt-dlp.part")
        requireNotNull(other.parentFile).mkdirs()
        other.writeText("keep")
        val spec = DownloadSpec(request.source.input, emptyList(), "test", work, File(work, "job.log"), request)
        val videoStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        RangeServer(mapOf("137" to ByteArray(100), "140" to ByteArray(100))) {
            if (it.id == "137") {
                videoStarted.countDown()
                release.await(8, TimeUnit.SECONDS)
                206
            } else if (videoStarted.await(3, TimeUnit.SECONDS)) 403 else 404
        }.use { server ->
            try {
                val error = assertThrows(FastFallbackException::class.java) {
                    runBlocking {
                        withTimeout(5_000) { downloader.download(plan(server, withAudio = true), spec) {} }
                    }
                }
                assertEquals("HTTP 403", error.message)
                assertEquals(2, server.requests.size)
                assertFalse(File(work, "tmp/sd-fast").exists())
                assertFalse(File(work, "outputs.txt").exists())
                assertEquals("keep", other.readText())
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun ignoredPartialRangeOrMismatchedContentRangeNeverWritesCompletion() {
        for (status in listOf(200, BAD_RANGE)) {
            RangeServer(mapOf("137" to ByteArray(2 shl 20))) { status }.use { server ->
                assertThrows(FastFallbackException::class.java) { transfer(server) }
                assertEquals(1, File(temp.root, "stream-137.chunks").readLines().size)
            }
        }
    }

    @Test fun acceptsWholeFile200() {
        val bytes = Random(5).nextBytes(1024)
        RangeServer(mapOf("137" to bytes)) { 200 }.use { server ->
            assertArrayEquals(bytes, transfer(server).first.readBytes())
        }
    }

    @Test fun retries503AndShortBodyWithoutDoubleCounting() {
        val count = AtomicInteger()
        val bytes = Random(6).nextBytes(200_000)
        RangeServer(mapOf("137" to bytes)) {
            when (count.incrementAndGet()) {
                1 -> 503
                2 -> SHORT_BODY
                else -> 206
            }
        }.use { server ->
            val events = mutableListOf<ProgressLine.Download>()
            assertArrayEquals(bytes, transfer(server) { events.add(Progress.parse(it) as ProgressLine.Download) }.first.readBytes())
            assertEquals(3, server.requests.size)
            assertTrue(events.all { requireNotNull(it.downloadedBytes) <= bytes.size })
            assertEquals(bytes.size.toLong(), events.last().downloadedBytes)
        }
    }

    @Test fun cancellationInterruptsBlockedSocketAndKeepsResumeState() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        RangeServer(mapOf("137" to ByteArray(1024))) {
            started.countDown()
            release.await(8, TimeUnit.SECONDS)
            206
        }.use { server ->
            try {
                runBlocking {
                    val job = launch(Dispatchers.IO) { downloader.transfer(plan(server), temp.root) {} }
                    assertTrue(started.await(4, TimeUnit.SECONDS))
                    withTimeout(2_000) { job.cancelAndJoin() }
                }
                assertEquals("v1 1024 1\n", File(temp.root, "stream-137.chunks").readText())
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun sendsOnlyMatchingScopedCookiesAndStripsRawCookieHeader() {
        val bytes = Random(7).nextBytes(4096)
        val cookies = listOf(
            Cookie.Builder().name("match").value("ok").hostOnlyDomain("127.0.0.1").path("/").build(),
            Cookie.Builder().name("wrong_host").value("no").domain("other.test").path("/").build(),
            Cookie.Builder().name("wrong_path").value("no").hostOnlyDomain("127.0.0.1").path("/other").build(),
            Cookie.Builder().name("https_only").value("no").hostOnlyDomain("127.0.0.1").path("/").secure().build()
        )
        RangeServer(mapOf("137" to bytes)).use { server ->
            val stream = video.copy(
                url = "${server.url}/137?sig=1",
                contentLength = bytes.size.toLong(),
                headers = mapOf("Cookie" to "raw=leak", "X-Test" to "keep"),
                cookies = cookies
            )
            val result = runBlocking {
                withTimeout(5_000) { downloader.transfer(FastPlan(output, stream, null, false, info), temp.root) {} }
            }
            assertArrayEquals(bytes, result.first.readBytes())
            val req = server.requests.single()
            assertEquals("match=ok", req.headers["cookie"])
            assertEquals("keep", req.headers["x-test"])
        }
    }

    @Test fun slowProgressCallbackDoesNotBlockWorkersAndDrainsSequentiallyBeforeReturn() {
        val data = mapOf("137" to Random(8).nextBytes(100 * 1024), "140" to Random(9).nextBytes(100 * 1024))
        val emitBlocked = CountDownLatch(1)
        val firstCall = AtomicBoolean(true)
        val inEmit = AtomicBoolean(false)
        val concurrentEmit = AtomicBoolean(false)
        val afterTransfer = AtomicBoolean(false)
        val emittedAfterTransfer = AtomicBoolean(false)
        val audioCompletedWhileEmitBlocked = AtomicBoolean(false)
        val lines = mutableListOf<String>()

        RangeServer(data) { req ->
            if (req.id == "140") emitBlocked.await(3, TimeUnit.SECONDS)
            206
        }.use { server ->
            val (picture, sound) = transfer(server, withAudio = true) { line ->
                if (!inEmit.compareAndSet(false, true)) concurrentEmit.set(true)
                try {
                    if (afterTransfer.get()) emittedAfterTransfer.set(true)
                    lines.add(line)
                    if (firstCall.compareAndSet(true, false)) {
                        emitBlocked.countDown()
                        val sidecar = File(temp.root, "stream-140.chunks")
                        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500)
                        while (System.nanoTime() < deadline) {
                            if (sidecar.isFile && sidecar.readText().lines().drop(1).any { it == "0" }) {
                                audioCompletedWhileEmitBlocked.set(true)
                                break
                            }
                            Thread.sleep(5)
                        }
                    }
                } finally {
                    inEmit.set(false)
                }
            }
            afterTransfer.set(true)
            assertArrayEquals(data.getValue("137"), picture.readBytes())
            assertArrayEquals(data.getValue("140"), requireNotNull(sound).readBytes())
            assertTrue(audioCompletedWhileEmitBlocked.get())
            assertFalse(concurrentEmit.get())
            assertFalse(emittedAfterTransfer.get())
            val events = lines.map { Progress.parse(it) as ProgressLine.Download }
            assertEquals(1, events.count { it.formatId == "137" && it.status == "finished" })
            assertEquals(1, events.count { it.formatId == "140" && it.status == "finished" })
        }
    }

    private data class Received(val id: String, val range: IntRange, val headers: Map<String, String>)

    private class RangeServer(val data: Map<String, ByteArray>, val respond: (Received) -> Int = { 206 }) : AutoCloseable {
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        val requests = ConcurrentLinkedQueue<Received>()
        val url = "http://127.0.0.1:${socket.localPort}"

        init {
            pool.submit {
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: SocketException) {
                        break
                    }
                    pool.submit { client.use(::serve) }
                }
            }
        }

        private fun serve(client: Socket) {
            client.soTimeout = 5000
            val reader = client.getInputStream().bufferedReader()
            val id = reader.readLine().substringAfter("GET /").substringBefore('?')
            val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotBlank() }
                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            val (start, end) = headers.getValue("range").removePrefix("bytes=").split('-').map(String::toInt)
            val request = Received(id, start..end, headers)
            requests.add(request)
            val bytes = data.getValue(id)
            val reply = respond(request)
            val code = if (reply == BAD_RANGE || reply == SHORT_BODY) 206 else reply
            val length = if (code == 206 || code == 200) end - start + 1 else 0
            val total = if (reply == BAD_RANGE) bytes.size + 1 else bytes.size
            val response = buildString {
                append("HTTP/1.1 $code Test\r\nConnection: close\r\nContent-Length: $length\r\n")
                if (code == 206) append("Content-Range: bytes $start-$end/$total\r\n")
                append("\r\n")
            }
            val output = client.getOutputStream()
            output.write(response.toByteArray())
            output.write(bytes, start, if (reply == SHORT_BODY) length / 2 else length)
            output.flush()
        }

        override fun close() {
            socket.close()
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val BAD_RANGE = -1
        const val SHORT_BODY = -2
    }
}
