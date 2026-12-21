package dev.streamdroplet.engine

import dev.streamdroplet.domain.Analysis
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.MediaInfoParser
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.StreamPick
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoQuality
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FastDownloaderBenchmark {
    @get:Rule val temp = TemporaryFolder()

    private val info = (MediaInfoParser.parse(
        """{"id":"bench","extractor_key":"Test","formats":[
            {"format_id":"137","vcodec":"avc1","height":1080},
            {"format_id":"140","acodec":"mp4a"}
        ]}"""
    ) as Analysis.Item).info

    private val output = OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080)

    @Test
    fun benchmarkSyntheticScenarios() {
        assumeTrue(System.getenv("STREAMDROPLET_BENCHMARK") == "1")
        val runs = System.getenv("STREAMDROPLET_BENCHMARK_RUNS")?.toIntOrNull() ?: 5
        val downloader = FastDownloader("unused", "")

        println("=== FastDownloader Synthetic Benchmark (runs=$runs) ===")

        runScenario(
            name = "1_local_gigabit_128MiB",
            runs = runs,
            videoBytes = 128 shl 20,
            audioBytes = 0,
            perConnBytesPerSec = 0L,
            globalBytesPerSec = 0L,
            rttMs = 0L,
            stragglerRequestIndex = -1,
            stragglerBytesPerSec = 0L,
            maxConcurrentBefore429 = Int.MAX_VALUE,
            downloader = downloader
        )

        runScenario(
            name = "2_per_conn_throttled_48MiB_2.5MBps_conn_40MBps_link",
            runs = runs,
            videoBytes = 48 shl 20,
            audioBytes = 0,
            perConnBytesPerSec = 2_500_000L,
            globalBytesPerSec = 40_000_000L,
            rttMs = 35L,
            stragglerRequestIndex = -1,
            stragglerBytesPerSec = 0L,
            maxConcurrentBefore429 = Int.MAX_VALUE,
            downloader = downloader
        )

        runScenario(
            name = "3_high_rtt_48MiB_80ms_60MBps_link",
            runs = runs,
            videoBytes = 48 shl 20,
            audioBytes = 0,
            perConnBytesPerSec = 0L,
            globalBytesPerSec = 60_000_000L,
            rttMs = 80L,
            stragglerRequestIndex = -1,
            stragglerBytesPerSec = 0L,
            maxConcurrentBefore429 = Int.MAX_VALUE,
            downloader = downloader
        )

        runScenario(
            name = "4_straggler_tail_32MiB_one_slow_800KBps_req",
            runs = runs,
            videoBytes = 32 shl 20,
            audioBytes = 0,
            perConnBytesPerSec = 0L,
            globalBytesPerSec = 40_000_000L,
            rttMs = 20L,
            stragglerRequestIndex = 5,
            stragglerBytesPerSec = 800_000L,
            maxConcurrentBefore429 = Int.MAX_VALUE,
            downloader = downloader
        )

        runScenario(
            name = "5_video_plus_audio_32MiB_4MiB_2.5MBps_conn",
            runs = runs,
            videoBytes = 32 shl 20,
            audioBytes = 4 shl 20,
            perConnBytesPerSec = 2_500_000L,
            globalBytesPerSec = 40_000_000L,
            rttMs = 30L,
            stragglerRequestIndex = -1,
            stragglerBytesPerSec = 0L,
            maxConcurrentBefore429 = Int.MAX_VALUE,
            downloader = downloader
        )

        runScenario(
            name = "6_rate_limited_429_24MiB_cap6",
            runs = runs,
            videoBytes = 24 shl 20,
            audioBytes = 0,
            perConnBytesPerSec = 4_000_000L,
            globalBytesPerSec = 40_000_000L,
            rttMs = 20L,
            stragglerRequestIndex = -1,
            stragglerBytesPerSec = 0L,
            maxConcurrentBefore429 = 6,
            downloader = downloader
        )
    }

    @Test
    fun benchmarkLiveYoutube() {
        assumeTrue(System.getenv("STREAMDROPLET_BENCHMARK_LIVE") == "1")
        val runs = System.getenv("STREAMDROPLET_BENCHMARK_RUNS")?.toIntOrNull() ?: 3
        val videoUrl = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"
        val downloader = FastDownloader("unused", "")
        val extractor = FastYouTubeExtractor(temp.newFolder("yt-cache"))
        val speeds = mutableListOf<Double>()
        var failures = 0
        repeat(runs) { run ->
            val workDir = temp.newFolder("live-$run")
            val cached = runBlocking { extractor.extract(videoUrl) }
            if (cached == null) {
                failures++
                println("live run=$run extract=null")
                return@repeat
            }
            val request = DownloadRequest(
                source = Links.parse(videoUrl).links.single(),
                output = OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080),
                streams = StreamPick("299", "140", false),
                embedCover = false
            )
            val plan = resolveFastPlan(request, cached) as? FastPlan.Video
            if (plan == null) {
                failures++
                println("live run=$run plan=null")
                return@repeat
            }
            val totalBytes = requireNotNull(plan.video.contentLength) + (plan.audio?.contentLength ?: 0L)
            val startNs = System.nanoTime()
            try {
                val (videoFile, audioFile) = runBlocking {
                    withTimeout(180_000) { downloader.transfer(plan, workDir) {} }
                }
                val elapsedSec = (System.nanoTime() - startNs) / 1e9
                assertEquals(plan.video.contentLength, videoFile.length())
                assertEquals(plan.audio?.contentLength, audioFile?.length())
                val mbps = totalBytes / elapsedSec / 1e6
                speeds += mbps
                println("live run=$run OK bytes=$totalBytes elapsed=${"%.2f".format(elapsedSec)}s speed=${"%.2f".format(mbps)} MB/s")
            } catch (e: Exception) {
                failures++
                println("live run=$run FAILED ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                workDir.deleteRecursively()
            }
        }
        if (speeds.isNotEmpty()) {
            val sorted = speeds.sorted()
            val median = sorted[sorted.size / 2]
            println("LIVE SUMMARY: ok=${speeds.size}/$runs failures=$failures median=${"%.2f".format(median)} MB/s range=${"%.2f".format(sorted.first())}..${"%.2f".format(sorted.last())} MB/s")
        } else {
            println("LIVE SUMMARY: ok=0/$runs failures=$failures")
        }
    }

    @Test
    fun benchmarkLiveYoutubeAudio() {
        assumeTrue(System.getenv("STREAMDROPLET_BENCHMARK_LIVE_AUDIO") == "1")
        val runs = System.getenv("STREAMDROPLET_BENCHMARK_RUNS")?.toIntOrNull() ?: 5
        val videoUrl = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"
        val downloader = FastDownloader("ffmpeg", "")
        val extractor = FastYouTubeExtractor(temp.newFolder("yt-audio-cache"))
        val times = mutableListOf<Double>()
        var failures = 0
        repeat(runs) { run ->
            val workDir = temp.newFolder("live-audio-$run")
            val startNs = System.nanoTime()
            try {
                val cached = runBlocking { extractor.extract(videoUrl) }
                val request = DownloadRequest(
                    source = Links.parse(videoUrl).links.single(),
                    output = OutputChoice.Audio(AudioFormat.M4A, null),
                    streams = StreamPick(null, "140", false),
                    embedCover = true
                )
                val plan = requireNotNull(cached?.let { resolveFastPlan(request, it) } as? FastPlan.Audio)
                val spec = DownloadSpec(
                    url = videoUrl,
                    argv = emptyList(),
                    processId = "bench-audio-$run",
                    workDir = workDir,
                    logFile = File(workDir, "job.log"),
                    request = request
                )
                runBlocking {
                    withTimeout(60_000) {
                        downloader.download(
                            plan = plan,
                            spec = spec,
                            onForbiddenRefresh = {
                                extractor.extract(videoUrl, refreshVisitor = true)
                                    ?.let { resolveFastPlan(request, it) }
                            }
                        ) {}
                    }
                }
                val outputPath = File(workDir, "outputs.txt").readLines().last { it.isNotBlank() }
                val outFile = File(outputPath)
                assertEquals(true, outFile.isFile && outFile.length() > 10_000_000L)
                val elapsedSec = (System.nanoTime() - startNs) / 1e9
                times += elapsedSec
                println("live-audio run=$run OK bytes=${outFile.length()} elapsed=${"%.2f".format(elapsedSec)}s")
                System.out.flush()
            } catch (e: Exception) {
                failures++
                println("live-audio run=$run FAILED ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                workDir.deleteRecursively()
            }
        }
        if (times.isNotEmpty()) {
            val sorted = times.sorted()
            val median = sorted[sorted.size / 2]
            println("LIVE AUDIO SUMMARY: ok=${times.size}/$runs failures=$failures median=${"%.2f".format(median)}s range=${"%.2f".format(sorted.first())}..${"%.2f".format(sorted.last())}s")
        } else {
            println("LIVE AUDIO SUMMARY: ok=0/$runs failures=$failures")
        }
    }

    private fun runScenario(
        name: String,
        runs: Int,
        videoBytes: Int,
        audioBytes: Int,
        perConnBytesPerSec: Long,
        globalBytesPerSec: Long,
        rttMs: Long,
        stragglerRequestIndex: Int,
        stragglerBytesPerSec: Long,
        maxConcurrentBefore429: Int,
        downloader: FastDownloader
    ) {
        val videoData = Random(42).nextBytes(videoBytes)
        val videoHash = sha256(videoData)
        val audioData = if (audioBytes > 0) Random(99).nextBytes(audioBytes) else null
        val audioHash = audioData?.let(::sha256)
        val dataMap = buildMap {
            put("137", videoData)
            if (audioData != null) put("140", audioData)
        }

        val speeds = mutableListOf<Double>()
        val times = mutableListOf<Double>()
        val reqCounts = mutableListOf<Int>()
        val peakConns = mutableListOf<Int>()
        val http429s = mutableListOf<Int>()

        KeepAliveBenchServer(
            data = dataMap,
            perConnBytesPerSec = perConnBytesPerSec,
            globalBytesPerSec = globalBytesPerSec,
            rttMs = rttMs,
            stragglerRequestIndex = stragglerRequestIndex,
            stragglerBytesPerSec = stragglerBytesPerSec,
            maxConcurrentBefore429 = maxConcurrentBefore429
        ).use { server ->
            val videoStream = DirectStream("137", "${server.url}/137", "mp4", "avc1.64002a", null, videoBytes.toLong(), emptyMap(), true)
            val audioStream = audioData?.let {
                DirectStream("140", "${server.url}/140", "m4a", null, "mp4a.40.2", audioBytes.toLong(), emptyMap(), true)
            }
            val plan = FastPlan.Video(output, videoStream, audioStream, false, info)
            val totalBytes = videoBytes.toLong() + audioBytes.toLong()

            run {
                server.resetCounters()
                val dir = temp.newFolder("$name-warmup")
                val (vf, af) = runBlocking { withTimeout(60_000) { downloader.transfer(plan, dir) {} } }
                assertArrayEquals(videoHash, sha256(vf))
                if (audioHash != null) assertArrayEquals(audioHash, sha256(requireNotNull(af)))
                dir.deleteRecursively()
            }

            repeat(runs) { i ->
                server.resetCounters()
                val dir = temp.newFolder("$name-$i")
                val startNs = System.nanoTime()
                val (vf, af) = runBlocking { withTimeout(60_000) { downloader.transfer(plan, dir) {} } }
                val elapsedSec = (System.nanoTime() - startNs) / 1e9
                assertArrayEquals(videoHash, sha256(vf))
                if (audioHash != null) assertArrayEquals(audioHash, sha256(requireNotNull(af)))
                dir.deleteRecursively()
                times += elapsedSec
                speeds += (totalBytes / elapsedSec / 1e6)
                reqCounts += server.totalRequests.get()
                peakConns += server.peakConcurrent.get()
                http429s += server.total429s.get()
            }
        }

        val sortedSpeeds = speeds.sorted()
        val sortedTimes = times.sorted()
        val medSpeed = sortedSpeeds[sortedSpeeds.size / 2]
        val medTime = sortedTimes[sortedTimes.size / 2]
        val line = "%-52s med=%6.2f MB/s (%5.2fs) range=%6.2f..%6.2f MB/s reqs=%d peakConn=%d 429s=%d".format(
            name, medSpeed, medTime, sortedSpeeds.first(), sortedSpeeds.last(),
            reqCounts.sorted()[reqCounts.size / 2],
            peakConns.sorted()[peakConns.size / 2],
            http429s.sum()
        )
        println(line)
        System.out.flush()
        System.getenv("STREAMDROPLET_BENCHMARK_OUT")?.let { outPath ->
            File(outPath).apply { parentFile?.mkdirs() }.appendText(
                "$name\t${"%.4f".format(medSpeed)}\t${"%.4f".format(medTime)}\t${"%.4f".format(sortedSpeeds.first())}\t${"%.4f".format(sortedSpeeds.last())}\t${reqCounts.sorted()[reqCounts.size / 2]}\t${peakConns.sorted()[peakConns.size / 2]}\t${http429s.sum()}\n"
            )
        }
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest()
    }

    private class KeepAliveBenchServer(
        private val data: Map<String, ByteArray>,
        private val perConnBytesPerSec: Long,
        private val globalBytesPerSec: Long,
        private val rttMs: Long,
        private val stragglerRequestIndex: Int,
        private val stragglerBytesPerSec: Long,
        private val maxConcurrentBefore429: Int
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        private val activeConcurrent = AtomicInteger()
        val peakConcurrent = AtomicInteger()
        val totalRequests = AtomicInteger()
        val total429s = AtomicInteger()
        private val globalLock = Any()
        private var globalNextNs = System.nanoTime()
        val url = "http://127.0.0.1:${serverSocket.localPort}"

        init {
            pool.submit {
                while (!serverSocket.isClosed) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: SocketException) {
                        break
                    }
                    pool.submit { handleConnection(client) }
                }
            }
        }

        fun resetCounters() {
            totalRequests.set(0)
            peakConcurrent.set(0)
            total429s.set(0)
            synchronized(globalLock) { globalNextNs = System.nanoTime() }
        }

        private fun handleConnection(socket: Socket) {
            socket.use { sock ->
                sock.soTimeout = 30_000
                sock.tcpNoDelay = true
                val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
                val output = BufferedOutputStream(sock.getOutputStream(), 256 * 1024)
                while (!serverSocket.isClosed) {
                    val reqLine = readLine(input) ?: return
                    if (reqLine.isEmpty()) continue
                    val parts = reqLine.split(' ')
                    if (parts.size < 2) return
                    val path = parts[1]
                    val id = path.removePrefix("/").substringBefore('?')
                    val headers = HashMap<String, String>()
                    while (true) {
                        val line = readLine(input) ?: return
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                        }
                    }
                    val keepAlive = !headers["connection"].equals("close", ignoreCase = true)
                    val reqNum = totalRequests.incrementAndGet()
                    val nowConcurrent = activeConcurrent.incrementAndGet()
                    peakConcurrent.accumulateAndGet(nowConcurrent, ::maxOf)
                    try {
                        if (rttMs > 0) Thread.sleep(rttMs)
                        if (nowConcurrent > maxConcurrentBefore429) {
                            total429s.incrementAndGet()
                            val resp = "HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: ${if (keepAlive) "keep-alive" else "close"}\r\n\r\n"
                            output.write(resp.toByteArray())
                            output.flush()
                            if (!keepAlive) return
                            continue
                        }
                        val payload = data[id] ?: run {
                            output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            output.flush()
                            return
                        }
                        val rangeHeader = headers["range"]
                        val (start, end, status) = if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                            val bounds = rangeHeader.removePrefix("bytes=").split('-')
                            val s = bounds[0].toInt()
                            val e = if (bounds.size > 1 && bounds[1].isNotEmpty()) bounds[1].toInt() else payload.size - 1
                            Triple(s, minOf(e, payload.size - 1), 206)
                        } else {
                            Triple(0, payload.size - 1, 200)
                        }
                        val length = end - start + 1
                        val headerText = buildString {
                            append("HTTP/1.1 $status OK\r\n")
                            append("Content-Length: $length\r\n")
                            if (status == 206) append("Content-Range: bytes $start-$end/${payload.size}\r\n")
                            append("Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n\r\n")
                        }
                        output.write(headerText.toByteArray())
                        output.flush()

                        val rateForThisReq = if (stragglerRequestIndex > 0 && reqNum == stragglerRequestIndex) {
                            stragglerBytesPerSec
                        } else {
                            perConnBytesPerSec
                        }
                        writePaced(output, payload, start, length, rateForThisReq)
                        output.flush()
                        if (!keepAlive) return
                    } catch (_: IOException) {
                        return
                    } finally {
                        activeConcurrent.decrementAndGet()
                    }
                }
            }
        }

        private fun writePaced(
            output: BufferedOutputStream,
            payload: ByteArray,
            start: Int,
            length: Int,
            connRate: Long
        ) {
            if (connRate <= 0L && globalBytesPerSec <= 0L) {
                output.write(payload, start, length)
                return
            }
            val slice = 32 * 1024
            var offset = start
            val end = start + length
            var connNextNs = System.nanoTime()
            while (offset < end) {
                val n = minOf(slice, end - offset)
                val now = System.nanoTime()
                var targetNs = now
                if (connRate > 0L) {
                    val dur = (n * 1_000_000_000L) / connRate
                    connNextNs = maxOf(now, connNextNs) + dur
                    targetNs = maxOf(targetNs, connNextNs)
                }
                if (globalBytesPerSec > 0L) {
                    val dur = (n * 1_000_000_000L) / globalBytesPerSec
                    val gTarget = synchronized(globalLock) {
                        globalNextNs = maxOf(System.nanoTime(), globalNextNs) + dur
                        globalNextNs
                    }
                    targetNs = maxOf(targetNs, gTarget)
                }
                val waitNs = targetNs - System.nanoTime()
                if (waitNs > 1_000_000L) {
                    Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                }
                output.write(payload, offset, n)
                output.flush()
                offset += n
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) {
                    if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                    return sb.toString()
                }
                sb.append(b.toChar())
            }
        }

        override fun close() {
            serverSocket.close()
            pool.shutdownNow()
        }
    }
}
