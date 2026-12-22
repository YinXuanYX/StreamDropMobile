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
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Cookie
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
            val plan = requireNotNull(resolveFastPlan(request, cached(video.copy(vcodec = codec), audio)) as? FastPlan.Video)
            assertFalse(plan.encodeAudioToAac)
            assertEquals(audio, plan.audio)
        }
        assertNull(resolveFastPlan(request, cached(video.copy(vcodec = "vp8"), audio)))
        val opus = cached(video, audio.copy(acodec = "opus"))
        assertNull(resolveFastPlan(request, opus))
        val convert = request.copy(streams = StreamPick("137", "140", true))
        assertTrue(requireNotNull(resolveFastPlan(convert, opus) as? FastPlan.Video).encodeAudioToAac)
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
        fun select(quality: VideoQuality) = (resolveFastPlan(
            request.copy(streams = null, output = output.copy(quality = quality)), entry
        ) as? FastPlan.Video)?.video?.formatId
        assertEquals("136", select(VideoQuality.P720))
        assertEquals("137", select(VideoQuality.P1440))
        assertEquals("137", select(VideoQuality.P360))
        assertEquals("137", select(VideoQuality.BEST))
    }

    @Test fun unsupportedRequestsAndMissingStreamsFallBack() {
        val entry = cached(video, audio)
        assertNull(resolveFastPlan(request.copy(embedCover = true), entry))
        assertNotNull(resolveFastPlan(request.copy(output = OutputChoice.Audio(AudioFormat.MP3, 192)), entry) as? FastPlan.Audio)
        assertNull(resolveFastPlan(request.copy(output = OutputChoice.Audio(AudioFormat.MP3, null)), entry))
        assertNull(resolveFastPlan(request.copy(output = OutputChoice.Audio(AudioFormat.FLAC, 320)), entry))
        assertNull(resolveFastPlan(request.copy(output = OutputChoice.Audio(AudioFormat.MP3, 192), streams = StreamPick("137", null, false)), entry))
        assertNull(resolveFastPlan(request.copy(streams = StreamPick(null, "140", false)), entry))
        assertNull(resolveFastPlan(request, cached(video)))
        assertNull(resolveFastPlan(request, cached(audio)))
        assertNull(resolveFastPlan(request, cached(video.copy(contentLength = null), audio)))
        assertNull(resolveFastPlan(request, cached(video, audio.copy(contentLength = 0))))
        assertNull(resolveFastPlan(request, cached(video.copy(isDirectHttp = false), audio)))
        assertNull(resolveFastPlan(request, cached(video, audio.copy(url = "file:///private"))))
        assertNull(resolveFastPlan(request, cached(video.copy(url = "https://"), audio)))
    }

    @Test fun audioPlanEnforcesFormatBitrateCodecAndCoverRules() {
        val thumb = "https://cdn.test/thumb.jpg"
        val infoWithThumb = info.copy(thumbnailUrl = thumb)
        val opusAudio = DirectStream("251", "https://cdn.test/opus", "webm", null, "opus", 88L, emptyMap(), true)
        fun entry(vararg streams: DirectStream, thumbnailUrl: String? = thumb) = CachedExtraction(
            "clip", request.source.input, null, 0, Long.MAX_VALUE, infoWithThumb.copy(thumbnailUrl = thumbnailUrl),
            streams.associateBy { it.formatId }, null
        )
        fun audioReq(
            format: AudioFormat,
            bitrateKbps: Int?,
            audioId: String = "140",
            embedCover: Boolean = false
        ) = request.copy(
            output = OutputChoice.Audio(format, bitrateKbps),
            streams = StreamPick(null, audioId, false),
            embedCover = embedCover
        )

        for (aacCodec in listOf("mp4a.40.2", "aac", "MP4A.40.5", "AAC")) {
            val plan = resolveFastPlan(audioReq(AudioFormat.M4A, null), entry(audio.copy(acodec = aacCodec))) as? FastPlan.Audio
            assertNotNull("Expected M4A original eligible for $aacCodec", plan)
            assertNull(plan!!.coverUrl)
        }
        for (badCodec in listOf("opus", "vorbis", null)) {
            assertNull(
                "Expected M4A original fallback for $badCodec",
                resolveFastPlan(audioReq(AudioFormat.M4A, null), entry(audio.copy(acodec = badCodec)))
            )
        }
        assertNotNull(resolveFastPlan(audioReq(AudioFormat.M4A, 192), entry(audio)) as? FastPlan.Audio)
        assertNotNull(resolveFastPlan(audioReq(AudioFormat.M4A, 192, audioId = "251"), entry(opusAudio)) as? FastPlan.Audio)
        assertNull(resolveFastPlan(audioReq(AudioFormat.M4A, 0), entry(audio)))

        assertNotNull(resolveFastPlan(audioReq(AudioFormat.MP3, 320), entry(audio)) as? FastPlan.Audio)
        assertNull(resolveFastPlan(audioReq(AudioFormat.MP3, null), entry(audio)))
        assertNull(resolveFastPlan(audioReq(AudioFormat.MP3, 0), entry(audio)))

        assertNotNull(resolveFastPlan(audioReq(AudioFormat.FLAC, null), entry(audio)) as? FastPlan.Audio)
        assertNull(resolveFastPlan(audioReq(AudioFormat.FLAC, 320), entry(audio)))
        assertNotNull(resolveFastPlan(audioReq(AudioFormat.WAV, null), entry(audio)) as? FastPlan.Audio)
        assertNull(resolveFastPlan(audioReq(AudioFormat.WAV, 128), entry(audio)))
        assertNotNull(resolveFastPlan(audioReq(AudioFormat.OPUS, null, audioId = "251"), entry(opusAudio)) as? FastPlan.Audio)
        assertNull(resolveFastPlan(audioReq(AudioFormat.OPUS, 128, audioId = "251"), entry(opusAudio)))

        for ((format, kbps) in listOf(AudioFormat.M4A to null, AudioFormat.M4A to 192, AudioFormat.MP3 to 320, AudioFormat.FLAC to null)) {
            val withCover = resolveFastPlan(audioReq(format, kbps, embedCover = true), entry(audio)) as? FastPlan.Audio
            assertEquals("Expected thumbnail coverUrl for $format/$kbps", thumb, withCover?.coverUrl)
            for (badThumb in listOf(null, "", "   ", "file:///thumb.jpg", "https://")) {
                assertNull(
                    "Expected fallback when embedCover=true and thumbnail=$badThumb for $format",
                    resolveFastPlan(audioReq(format, kbps, embedCover = true), entry(audio, thumbnailUrl = badThumb))
                )
            }
            val withoutCover = resolveFastPlan(audioReq(format, kbps, embedCover = false), entry(audio, thumbnailUrl = null)) as? FastPlan.Audio
            assertNotNull(withoutCover)
            assertNull(withoutCover!!.coverUrl)
        }
        // OPUS + embedCover falls back (Ogg Opus cover embedding needs mutagen in yt-dlp)
        assertNull(resolveFastPlan(audioReq(AudioFormat.OPUS, null, audioId = "251", embedCover = true), entry(opusAudio)))
        val wavWithCoverFlag = resolveFastPlan(audioReq(AudioFormat.WAV, null, embedCover = true), entry(audio, thumbnailUrl = null)) as? FastPlan.Audio
        assertNotNull(wavWithCoverFlag)
        assertNull(wavWithCoverFlag!!.coverUrl)
        val wavWithThumb = resolveFastPlan(audioReq(AudioFormat.WAV, null, embedCover = true), entry(audio, thumbnailUrl = thumb)) as? FastPlan.Audio
        assertNotNull(wavWithThumb)
        assertNull(wavWithThumb!!.coverUrl)

        assertNull(resolveFastPlan(audioReq(AudioFormat.MP3, 192), entry(audio.copy(contentLength = null))))
        assertNull(resolveFastPlan(audioReq(AudioFormat.MP3, 192), entry(audio.copy(contentLength = 0L))))
        assertNull(resolveFastPlan(audioReq(AudioFormat.MP3, 192), entry(audio.copy(isDirectHttp = false))))
        assertNull(resolveFastPlan(audioReq(AudioFormat.MP3, 192), entry(audio.copy(url = "file:///audio.m4a"))))
    }

    @Test fun audioBatchSelectionMatchesFormatAndBitrate() {
        val multiInfo = (MediaInfoParser.parse(
            """{"id":"clip","extractor_key":"Youtube","thumbnail":"https://cdn.test/t.jpg","formats":[
                {"format_id":"140","ext":"m4a","acodec":"mp4a.40.2","abr":128},
                {"format_id":"251","ext":"webm","acodec":"opus","abr":160}
            ]}"""
        ) as Analysis.Item).info
        val opusOnlyInfo = (MediaInfoParser.parse(
            """{"id":"clip","extractor_key":"Youtube","thumbnail":"https://cdn.test/t.jpg","formats":[
                {"format_id":"251","ext":"webm","acodec":"opus","abr":160}
            ]}"""
        ) as Analysis.Item).info
        val opusStream = DirectStream("251", "https://cdn.test/opus", "webm", null, "opus", 88L, emptyMap(), true)
        val multiEntry = CachedExtraction(
            "clip", request.source.input, null, 0, Long.MAX_VALUE, multiInfo,
            mapOf("140" to audio, "251" to opusStream), null
        )
        val opusOnlyEntry = CachedExtraction(
            "clip", request.source.input, null, 0, Long.MAX_VALUE, opusOnlyInfo,
            mapOf("251" to opusStream), null
        )

        fun batchPlan(format: AudioFormat, bitrateKbps: Int?, entry: CachedExtraction = multiEntry, embedCover: Boolean = false) =
            resolveFastPlan(
                request.copy(output = OutputChoice.Audio(format, bitrateKbps), streams = null, embedCover = embedCover),
                entry
            ) as? FastPlan.Audio

        assertEquals("140", batchPlan(AudioFormat.M4A, null)?.audio?.formatId)
        assertEquals("251", batchPlan(AudioFormat.M4A, 192)?.audio?.formatId)
        assertEquals("251", batchPlan(AudioFormat.M4A, 320)?.audio?.formatId)
        assertEquals("251", batchPlan(AudioFormat.MP3, 320)?.audio?.formatId)
        assertEquals("251", batchPlan(AudioFormat.FLAC, null)?.audio?.formatId)
        assertEquals("251", batchPlan(AudioFormat.WAV, null)?.audio?.formatId)
        assertEquals("251", batchPlan(AudioFormat.OPUS, null, embedCover = false)?.audio?.formatId)
        assertEquals("https://cdn.test/t.jpg", batchPlan(AudioFormat.M4A, null, embedCover = true)?.coverUrl)

        assertNull(batchPlan(AudioFormat.M4A, null, entry = opusOnlyEntry))
        assertEquals("251", batchPlan(AudioFormat.M4A, 192, entry = opusOnlyEntry)?.audio?.formatId)
    }

    @Test fun audioFfmpegArgsCoverAllFormatsCodecsCoversAndMetadata() {
        val audioIn = File("a.part")
        val coverIn = File("cover.img")

        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-i", coverIn.path,
                "-map", "0:a:0", "-map", "1:v:0",
                "-c:a", "copy",
                "-c:v", "mjpeg", "-disposition:v:0", "attached_pic",
                "-metadata", "title=My Song", "-metadata", "artist=Creator", "-metadata", "comment=https://site.test",
                "out.m4a"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, coverIn, File("out.m4a"), AudioFormat.M4A, null,
                "mp4a.40.2", true, "My Song", "Creator", "https://site.test"
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-map", "0:a:0", "-c:a", "copy", "out.m4a"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, null, File("out.m4a"), AudioFormat.M4A, null,
                "mp4a.40.2", false, "My Song", "Creator", "https://site.test"
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-i", coverIn.path,
                "-map", "0:a:0", "-map", "1:v:0",
                "-c:a", "aac", "-b:a", "192k",
                "-c:v", "mjpeg", "-disposition:v:0", "attached_pic",
                "-metadata", "title=My Song", "-metadata", "artist=Creator",
                "out.m4a"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, coverIn, File("out.m4a"), AudioFormat.M4A, 192,
                "opus", true, "My Song", "Creator", null
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-i", coverIn.path,
                "-map", "0:a:0", "-map", "1:v:0",
                "-c:a", "libmp3lame", "-b:a", "320k", "-id3v2_version", "3",
                "-c:v", "mjpeg", "-disposition:v:0", "attached_pic",
                "-metadata", "title=My Song", "-metadata", "artist=Creator", "-metadata", "comment=https://site.test",
                "out.mp3"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, coverIn, File("out.mp3"), AudioFormat.MP3, 320,
                "opus", true, "My Song", "Creator", "https://site.test"
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-map", "0:a:0",
                "-c:a", "libmp3lame", "-b:a", "128k", "-id3v2_version", "3",
                "out.mp3"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, null, File("out.mp3"), AudioFormat.MP3, 128,
                "mp4a.40.2", false, "My Song", "Creator", "https://site.test"
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-i", coverIn.path,
                "-map", "0:a:0", "-map", "1:v:0",
                "-c:a", "flac",
                "-c:v", "mjpeg", "-disposition:v:0", "attached_pic",
                "-metadata", "title=My Song",
                "out.flac"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, coverIn, File("out.flac"), AudioFormat.FLAC, null,
                "opus", true, "My Song", " ", null
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-map", "0:a:0", "-c:a", "flac", "out.flac"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, null, File("out.flac"), AudioFormat.FLAC, null,
                "opus", false, "My Song", "Creator", "https://site.test"
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-map", "0:a:0", "-c:a", "pcm_s16le",
                "-metadata", "title=My Song", "-metadata", "artist=Creator", "-metadata", "comment=https://site.test",
                "out.wav"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, null, File("out.wav"), AudioFormat.WAV, null,
                "mp4a.40.2", true, "My Song", "Creator", "https://site.test"
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-map", "0:a:0", "-c:a", "pcm_s16le", "out.wav"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, null, File("out.wav"), AudioFormat.WAV, null,
                "mp4a.40.2", false, "My Song", "Creator", "https://site.test"
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-map", "0:a:0", "-c:a", "copy",
                "-metadata", "title=My Song", "-metadata:s:a:0", "title=My Song",
                "-metadata", "artist=Creator", "-metadata:s:a:0", "artist=Creator",
                "-metadata", "comment=https://site.test", "-metadata:s:a:0", "comment=https://site.test",
                "out.opus"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, null, File("out.opus"), AudioFormat.OPUS, null,
                "OPUS", true, "My Song", "Creator", "https://site.test"
            )
        )
        assertEquals(
            listOf(
                "libffmpeg.so", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
                "-i", audioIn.path, "-map", "0:a:0", "-c:a", "libopus", "out.opus"
            ),
            buildFfmpegAudioArgs(
                "libffmpeg.so", audioIn, null, File("out.opus"), AudioFormat.OPUS, null,
                "mp4a.40.2", false, "My Song", "Creator", "https://site.test"
            )
        )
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

    private fun plan(server: RangeServer, withAudio: Boolean = false): FastPlan.Video {
        val headers = mapOf("rAnGe" to "bytes=0-1", "Accept-encoding" to "gzip", "X-Test" to "private-value")
        fun local(stream: DirectStream) = stream.copy(
            url = "${server.url}/${stream.formatId}?sig=secret",
            contentLength = server.data.getValue(stream.formatId).size.toLong(), headers = headers
        )
        return FastPlan.Video(output, local(video), audio.takeIf { withAudio }?.let(::local), false, info)
    }

    private fun transfer(server: RangeServer, withAudio: Boolean = false, emit: (String) -> Unit = {}) = runBlocking {
        withTimeout(10_000) { downloader.transfer(plan(server, withAudio), temp.root, emitLine = emit) }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    @Test fun parallelAudioAndVideoAreByteExactAndReportOnlySafeProgress() {
        val data = mapOf("137" to Random(1).nextBytes(10 shl 20), "140" to Random(2).nextBytes(2 shl 20))
        val ready = CountDownLatch(8)
        RangeServer(data, etag = "\"v1\"") {
            ready.countDown()
            if (ready.await(5, TimeUnit.SECONDS)) 206 else 403
        }.use { server ->
            val lines = mutableListOf<String>()
            val (picture, sound) = transfer(server, withAudio = true) { lines.add(it) }
            assertArrayEquals(sha256(data.getValue("137")), sha256(picture.readBytes()))
            assertArrayEquals(sha256(data.getValue("140")), sha256(requireNotNull(sound).readBytes()))
            val planned = data.flatMap { (id, bytes) ->
                planInitialSegments(bytes.size.toLong()).map { id to it.first.toInt()..it.last.toInt() }
            }
            val requested = server.requests.map { it.id to it.range }
            assertEquals(8, planned.size)
            assertEquals("Every planned range goes out at once", planned.toSet(), requested.take(8).toSet())
            assertTrue("A slow machine may only split planned ranges: $requested", requested.drop(8).all { (id, range) ->
                planned.any { (plannedId, whole) -> id == plannedId && range.first in whole && range.last in whole }
            })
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
        RangeServer(mapOf("137" to data), etag = "\"v1\"") {
            firstLine.await(3, TimeUnit.SECONDS)
            206
        }.use { server ->
            val url = "${server.url}/137?sig=secret"
            File(temp.root, "stream-137.meta").writeText(metaText(data.size, url, "\"v1\""))
            val lines = mutableListOf<String>()
            val result = transfer(server) {
                lines.add(it)
                firstLine.countDown()
            }
            assertEquals(half until data.size, server.requests.single().range)
            assertEquals(half.toLong(), (Progress.parse(lines.first()) as ProgressLine.Download).downloadedBytes)
            assertArrayEquals(data, result.first.readBytes())
            val metaText = File(temp.root, "stream-137.meta").readText()
            assertFalse("Signed URL must not be persisted in .meta", metaText.contains("sig=secret"))
            assertTrue(metaText.contains("urlHash=${hex(url)}"))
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
                assertEquals(status, error.httpStatus)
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
        RangeServer(mapOf("137" to bytes), etag = "\"v1\"") {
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
                withTimeout(5_000) { downloader.transfer(FastPlan.Video(output, stream, null, false, info), temp.root) {} }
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

        RangeServer(data, etag = "\"v1\"") { req ->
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

    @Test fun dynamicRangeBisectionStealsSlowInFlightSpanWithoutDoubleCounting() {
        val total = 4 shl 20
        val half = 2 shl 20
        val data = Random(11).nextBytes(total)
        val slowBytesSent = AtomicLong()
        val slowFirstAttempt = AtomicBoolean(true)

        FlexibleRangeServer(mapOf("137" to data)) { req ->
            val start = req.range.first
            val end = req.range.last
            if (start == 0 && end == half - 1 && slowFirstAttempt.compareAndSet(true, false)) {
                req.sendHeaders(206, start, end, total, keepAlive = false, etag = "\"bisect-v1\"")
                val slice = 16 * 1024
                var offset = start
                while (offset <= end) {
                    val n = minOf(slice, end - offset + 1)
                    try {
                        req.output.write(data, offset, n)
                        req.output.flush()
                    } catch (_: IOException) {
                        break
                    }
                    offset += n
                    slowBytesSent.addAndGet(n.toLong())
                    Thread.sleep(40)
                }
                false
            } else {
                req.sendFullRange(206, data, start, end, keepAlive = true, etag = "\"bisect-v1\"")
            }
        }.use { server ->
            val events = mutableListOf<ProgressLine.Download>()
            val workDir = temp.newFolder("bisect")
            val (picture, _) = runBlocking {
                withTimeout(15_000) {
                    FastDownloader("unused", "").transfer(planForUrl("${server.url}/137", total.toLong()), workDir) { line ->
                        events.add(Progress.parse(line) as ProgressLine.Download)
                    }
                }
            }
            assertArrayEquals(sha256(data), sha256(picture))
            val stolen = server.requests.filter { it.range.first in (512 shl 10) until half }
            assertTrue("Expected a 4 KiB-aligned stolen range from slow chunk 0, got ${server.requests.map { it.range }}",
                stolen.any { it.range.first % 4096 == 0 })
            assertTrue("Expected early cancel to stop draining stolen bytes, sent=${slowBytesSent.get()}",
                slowBytesSent.get() < half)
            var prev = 0L
            for (event in events) {
                val downloaded = requireNotNull(event.downloadedBytes)
                assertTrue("Progress went backwards: $prev -> $downloaded", downloaded >= prev)
                assertTrue("Progress exceeded total: $downloaded > $total", downloaded <= total.toLong())
                prev = downloaded
            }
            assertEquals("finished", events.last().status)
            assertEquals(total.toLong(), events.last().downloadedBytes)
            val sidecarLines = File(workDir, "stream-137.chunks").readLines().drop(1)
            assertTrue("Expected bisected byte-range entries in sidecar: $sidecarLines", sidecarLines.any { '-' in it })
            val beforeResumeReqs = server.requests.size
            runBlocking {
                withTimeout(5_000) {
                    FastDownloader("unused", "").transfer(planForUrl("${server.url}/137", total.toLong()), workDir) {}
                }
            }
            assertEquals(beforeResumeReqs, server.requests.size)
        }
    }

    @Test fun stragglerTailHedgingFinishesStalledSmallTailAndCancelsSlowSocket() {
        val total = 2 shl 20
        val half = 1 shl 20
        val stallPoint = 512 shl 10
        val data = Random(12).nextBytes(total)
        val firstChunkStalled = AtomicBoolean(true)
        val slowSocketCancelled = AtomicBoolean(false)
        val slowCancelledLatch = CountDownLatch(1)
        val releaseStall = CountDownLatch(1)

        FlexibleRangeServer(mapOf("137" to data)) { req ->
            val start = req.range.first
            val end = req.range.last
            if (start == 0 && end == half - 1 && firstChunkStalled.compareAndSet(true, false)) {
                req.sendHeaders(206, start, end, total, keepAlive = false, etag = "\"bisect-v1\"")
                req.output.write(data, 0, stallPoint)
                req.output.flush()
                req.socket.soTimeout = 100
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
                while (System.nanoTime() < deadline && releaseStall.count > 0) {
                    try {
                        val b = req.input.read()
                        if (b == -1) {
                            slowSocketCancelled.set(true)
                            slowCancelledLatch.countDown()
                            break
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: IOException) {
                        slowSocketCancelled.set(true)
                        slowCancelledLatch.countDown()
                        break
                    }
                }
                false
            } else {
                req.sendFullRange(206, data, start, end, keepAlive = true, etag = "\"bisect-v1\"")
            }
        }.use { server ->
            val events = mutableListOf<ProgressLine.Download>()
            val workDir = temp.newFolder("hedge")
            val startedNs = System.nanoTime()
            try {
                val (picture, _) = runBlocking {
                    withTimeout(10_000) {
                        FastDownloader("unused", "").transfer(planForUrl("${server.url}/137", total.toLong()), workDir) { line ->
                            events.add(Progress.parse(line) as ProgressLine.Download)
                        }
                    }
                }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
                assertTrue("Expected hedge to finish well before 12s stall, elapsed=${elapsedMs}ms", elapsedMs < 5_000)
                assertArrayEquals(sha256(data), sha256(picture))
                assertTrue("Expected hedged request for remaining small tail",
                    server.requests.any { it.range == stallPoint until half })
                assertTrue("Expected slow socket to be cancelled after hedge won",
                    slowCancelledLatch.await(2, TimeUnit.SECONDS) && slowSocketCancelled.get())
                var prev = 0L
                for (event in events) {
                    val downloaded = requireNotNull(event.downloadedBytes)
                    assertTrue("Progress went backwards: $prev -> $downloaded", downloaded >= prev)
                    assertTrue("Progress exceeded total: $downloaded > $total", downloaded <= total.toLong())
                    prev = downloaded
                }
                assertEquals("finished", events.last().status)
                assertEquals(total.toLong(), events.last().downloadedBytes)
                val committed = File(workDir, "stream-137.chunks").readLines().drop(1).filterNot { '-' in it }
                assertEquals("Each chunk commits once, beside any partial ranges", listOf("0", "1"), committed.sorted())
            } finally {
                releaseStall.countDown()
            }
        }
    }

    @Test fun adaptiveConcurrencyScalesUpOnPerConnectionThrottledServer() {
        val total = 20 shl 20
        val data = Random(13).nextBytes(total)
        val perConnRate = 1_200_000L

        FlexibleRangeServer(mapOf("137" to data)) { req ->
            Thread.sleep(10)
            req.sendPacedRange(data, req.range.first, req.range.last, perConnRate, etag = "\"v1\"")
        }.use { server ->
            val workDir = temp.newFolder("scale-up")
            val (picture, _) = runBlocking {
                withTimeout(20_000) {
                    FastDownloader("unused", "").transfer(planForUrl("${server.url}/137", total.toLong()), workDir) {}
                }
            }
            assertArrayEquals(sha256(data), sha256(picture))
            assertTrue("Expected adaptive concurrency to scale above initial 6 workers, peak=${server.peakConcurrent.get()}",
                server.peakConcurrent.get() >= 10)
        }
    }

    @Test fun adaptiveConcurrencyBacksOffCleanlyOn429CappedServer() {
        val total = 24 shl 20
        val data = Random(14).nextBytes(total)
        val perConnRate = 2_000_000L
        val total429s = AtomicInteger()

        FlexibleRangeServer(mapOf("137" to data)) { req ->
            Thread.sleep(15)
            if (req.activeConcurrent > 6) {
                total429s.incrementAndGet()
                req.sendEmptyStatus(429, keepAlive = true)
            } else {
                req.sendPacedRange(data, req.range.first, req.range.last, perConnRate, etag = "\"v1\"")
            }
        }.use { server ->
            val workDir = temp.newFolder("cap-429")
            val (picture, _) = runBlocking {
                withTimeout(20_000) {
                    FastDownloader("unused", "").transfer(planForUrl("${server.url}/137", total.toLong()), workDir) {}
                }
            }
            assertArrayEquals(sha256(data), sha256(picture))
            assertTrue("Expected bounded 429 probe count (1..4), got ${total429s.get()}", total429s.get() in 1..4)
            assertTrue("Expected capped request count without repeated probing, got ${server.requests.size}",
                server.requests.size <= 10)
        }
    }

    @Test fun resumeMergesByteRangeAndLegacyIndexLinesAndTruncatesPartialLine() {
        val total = 4 shl 20
        val data = Random(15).nextBytes(total)
        val threeMiB = 3 shl 20
        val workDir = temp.newFolder("resume-ranges")
        val part = File(workDir, "stream-137.part")
        part.writeBytes(data.copyOf(threeMiB).copyOf(total))
        File(workDir, "stream-137.chunks").writeText(
            "v1 $total 2\n0\n0-524287\n2097152-3145727\n3145728-41943"
        )
        val firstLine = CountDownLatch(1)
        RangeServer(mapOf("137" to data), etag = "\"v1\"") {
            firstLine.await(3, TimeUnit.SECONDS)
            206
        }.use { server ->
            File(workDir, "stream-137.meta").writeText(metaText(total, "${server.url}/137?test=1", "\"v1\""))
            val lines = mutableListOf<String>()
            val (picture, _) = runBlocking {
                withTimeout(10_000) {
                    FastDownloader("unused", "").transfer(planForUrl("${server.url}/137?test=1", total.toLong()), workDir) { line ->
                        lines.add(line)
                        firstLine.countDown()
                    }
                }
            }
            assertEquals(threeMiB until total, server.requests.single().range)
            assertEquals(threeMiB.toLong(), (Progress.parse(lines.first()) as ProgressLine.Download).downloadedBytes)
            assertArrayEquals(sha256(data), sha256(picture))
            runBlocking {
                withTimeout(5_000) {
                    FastDownloader("unused", "").transfer(planForUrl("${server.url}/137?test=1", total.toLong()), workDir) {}
                }
            }
            assertEquals(1, server.requests.size)
        }

        val largeTotal = 28 shl 20
        val largeData = Random(16).nextBytes(largeTotal)
        val completedBytes = 24 shl 20
        val legacyDir = temp.newFolder("resume-legacy-large")
        File(legacyDir, "stream-137.part").writeBytes(largeData.copyOf(completedBytes).copyOf(largeTotal))
        val legacyChunks = planChunks(largeTotal.toLong(), 4L shl 20)
        assertEquals(7, legacyChunks.size)
        File(legacyDir, "stream-137.chunks").writeText("v1 $largeTotal ${legacyChunks.size}\n0\n1\n2\n3\n4\n5\n")

        RangeServer(mapOf("137" to largeData), etag = "\"v2\"").use { server ->
            File(legacyDir, "stream-137.meta").writeText(metaText(largeTotal, "${server.url}/137?test=1", "\"v2\""))
            val (picture, _) = runBlocking {
                withTimeout(10_000) {
                    FastDownloader("unused", "").transfer(planForUrl("${server.url}/137?test=1", largeTotal.toLong()), legacyDir) {}
                }
            }
            assertEquals(completedBytes until largeTotal, server.requests.single().range)
            assertArrayEquals(sha256(largeData), sha256(picture))
            assertEquals("v1 $largeTotal ${planInitialSegments(largeTotal.toLong()).size}",
                File(legacyDir, "stream-137.chunks").readLines().first())
            runBlocking {
                withTimeout(5_000) {
                    FastDownloader("unused", "").transfer(planForUrl("${server.url}/137?test=1", largeTotal.toLong()), legacyDir) {}
                }
            }
            assertEquals(1, server.requests.size)
        }
    }

    @Test fun redirectUrlPinningSkipsExtraHopsAndResetsOnFailure() {
        val total = 49 shl 20
        val data = Random(17).nextBytes(total)
        val expectedHash = sha256(data)

        run {
            val redirectHits = AtomicInteger()
            val cdnHits = AtomicInteger()
            FlexibleRangeServer(mapOf("137" to data)) { req ->
                when (req.path) {
                    "/redirect/137" -> {
                        redirectHits.incrementAndGet()
                        req.sendRedirect("/cdn1/137")
                    }
                    "/cdn1/137" -> {
                        cdnHits.incrementAndGet()
                        req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                    }
                    else -> req.sendEmptyStatus(404, keepAlive = false)
                }
            }.use { server ->
                val workDir = temp.newFolder("redirect-pin")
                val (picture, _) = runBlocking {
                    withTimeout(15_000) {
                        FastDownloader("unused", "").transfer(planForUrl("${server.url}/redirect/137", total.toLong()), workDir) {}
                    }
                }
                assertArrayEquals(expectedHash, sha256(picture))
                assertTrue("Expected pinned CDN URL to serve later chunks directly: redirects=${redirectHits.get()}, cdn=${cdnHits.get()}",
                    redirectHits.get() < cdnHits.get())
            }
        }

        for (failureStatus in listOf(403, 404)) {
            val cdn1Served = AtomicInteger()
            val cdn1Failures = AtomicInteger()
            val cdn2Hits = AtomicInteger()
            FlexibleRangeServer(mapOf("137" to data)) { req ->
                when (req.path) {
                    "/redirect/137" -> {
                        val target = if (cdn1Served.get() >= 6) "/cdn2/137" else "/cdn1/137"
                        req.sendRedirect(target)
                    }
                    "/cdn1/137" -> {
                        val n = cdn1Served.incrementAndGet()
                        if (n <= 6) {
                            req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                        } else {
                            cdn1Failures.incrementAndGet()
                            req.sendEmptyStatus(failureStatus, keepAlive = true)
                        }
                    }
                    "/cdn2/137" -> {
                        cdn2Hits.incrementAndGet()
                        req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                    }
                    else -> req.sendEmptyStatus(404, keepAlive = false)
                }
            }.use { server ->
                val workDir = temp.newFolder("redirect-reset-$failureStatus")
                val (picture, _) = runBlocking {
                    withTimeout(15_000) {
                        FastDownloader("unused", "").transfer(planForUrl("${server.url}/redirect/137", total.toLong()), workDir) {}
                    }
                }
                assertArrayEquals(expectedHash, sha256(picture))
                assertTrue("Expected pinned URL to encounter HTTP $failureStatus", cdn1Failures.get() >= 1)
                assertTrue("Expected fallback to original URL redirector -> /cdn2/137", cdn2Hits.get() >= 1)
            }
        }
    }

    @Test fun downloadRecoversFrom403ViaRefreshPreservingCompletedChunkAndMuxing() {
        val total = 10 shl 20
        val data = Random(18).nextBytes(total)
        val chunks = planInitialSegments(total.toLong())
        assertTrue("Expected at least 3 chunks for 10 MiB payload, got ${chunks.size}", chunks.size >= 3)
        val chunk0 = chunks[0].first.toInt()..chunks[0].last.toInt()
        val chunk2 = chunks[2].first.toInt()..chunks[2].last.toInt()
        val work = temp.newFolder("refresh-recover")
        val sidecar = File(work, "tmp/sd-fast/stream-137.chunks")
        val staleFailed = CountDownLatch(1)
        val refreshCalls = AtomicInteger()
        val fakeFfmpeg = createFakeMuxScript()
        val muxDownloader = FastDownloader(
            fakeFfmpeg.absolutePath,
            "",
            OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        )
        val spec = DownloadSpec(
            url = request.source.input,
            argv = emptyList(),
            processId = "refresh-ok",
            workDir = work,
            logFile = File(work, "job.log"),
            request = request.copy(streams = StreamPick("137", null, false), embedMetadata = false)
        )

        FlexibleRangeServer(mapOf("137" to data)) { req ->
            when (req.query) {
                "sig=stale" -> when (req.range) {
                    chunk0 -> req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                    chunk2 -> {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (System.nanoTime() < deadline) {
                            if (sidecar.isFile && sidecar.readText().lines().drop(1).contains("0")) break
                            Thread.sleep(10)
                        }
                        staleFailed.countDown()
                        req.sendEmptyStatus(403, keepAlive = false)
                    }
                    else -> {
                        staleFailed.await(5, TimeUnit.SECONDS)
                        req.sendEmptyStatus(403, keepAlive = false)
                    }
                }
                "sig=fresh" -> req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                else -> req.sendEmptyStatus(404, keepAlive = false)
            }
        }.use { server ->
            val lines = mutableListOf<String>()
            val initialPlan = planForUrl("${server.url}/137?sig=stale", total.toLong())
            val refreshedPlan = planForUrl("${server.url}/137?sig=fresh", total.toLong())
            runBlocking {
                withTimeout(15_000) {
                    muxDownloader.download(
                        initialPlan,
                        spec,
                        onForbiddenRefresh = {
                            refreshCalls.incrementAndGet()
                            assertTrue("Expected .part preserved across 403 refresh", File(work, "tmp/sd-fast/stream-137.part").isFile)
                            assertTrue("Expected chunk 0 preserved in sidecar", sidecar.readLines().drop(1).contains("0"))
                            refreshedPlan
                        }
                    ) { lines.add(it) }
                }
            }
            assertEquals(1, refreshCalls.get())
            val freshRequests = server.requests.filter { it.query == "sig=fresh" }
            assertFalse("Chunk 0 must be kept across a re-signed URL: $freshRequests", freshRequests.any { it.range.first == 0 })
            assertTrue("Expected chunk 2 fetched from refreshed URL: $freshRequests",
                freshRequests.any { it.range == chunk2 })
            assertFalse("Expected fast staging dir removed after mux", File(work, "tmp/sd-fast").exists())
            assertTrue(lines.contains("[sdpp] Merger started"))
            assertTrue(lines.contains("[sdpp] Merger finished"))
            val outputPath = File(work, "outputs.txt").readText().trim()
            val outputFile = File(outputPath)
            assertTrue("Expected muxed output file to exist at $outputPath", outputFile.isFile)
            assertArrayEquals(sha256(data), sha256(outputFile))
            assertEquals("NA", File(work, "playlist-index.txt").readText().trim())
        }
    }

    @Test fun downloadForbiddenRefreshIsBoundedAndDiscardsFastDirOnFailure() {
        val data = Random(19).nextBytes(4096)

        run {
            val work = temp.newFolder("refresh-null")
            val spec = DownloadSpec(request.source.input, emptyList(), "refresh-null", work, File(work, "job.log"), request)
            val refreshCalls = AtomicInteger()
            RangeServer(mapOf("137" to data)) { 403 }.use { server ->
                assertThrows(TransferInterruptedException::class.java) {
                    runBlocking {
                        withTimeout(5_000) {
                            downloader.download(plan(server), spec, onForbiddenRefresh = {
                                refreshCalls.incrementAndGet()
                                null
                            }) {}
                        }
                    }
                }
                assertEquals(1, refreshCalls.get())
                assertTrue("A refresh that cannot run says nothing about the saved bytes", File(work, "tmp/sd-fast").exists())
            }
        }

        run {
            val work = temp.newFolder("refresh-still-403")
            val spec = DownloadSpec(request.source.input, emptyList(), "refresh-still-403", work, File(work, "job.log"), request)
            val refreshCalls = AtomicInteger()
            RangeServer(mapOf("137" to data)) { 403 }.use { server ->
                val initial = plan(server)
                val error = assertThrows(FastFallbackException::class.java) {
                    runBlocking {
                        withTimeout(5_000) {
                            downloader.download(initial, spec, onForbiddenRefresh = {
                                refreshCalls.incrementAndGet()
                                initial
                            }) {}
                        }
                    }
                }
                assertEquals(403, error.httpStatus)
                assertEquals(4, refreshCalls.get())
                assertEquals(5, server.requests.size)
                assertFalse(File(work, "tmp/sd-fast").exists())
            }
        }

        run {
            val work = temp.newFolder("refresh-second-token")
            val spec = DownloadSpec(
                request.source.input, emptyList(), "refresh-second", work, File(work, "job.log"),
                request.copy(streams = StreamPick("137", null, false), embedMetadata = false)
            )
            val refreshCalls = AtomicInteger()
            FlexibleRangeServer(mapOf("137" to data)) { req ->
                if (req.query == "sig=2") {
                    req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                } else {
                    req.sendEmptyStatus(403, keepAlive = false)
                }
            }.use { server ->
                val muxing = FastDownloader(createFakeMuxScript().absolutePath, "", loopbackClient())
                runBlocking {
                    withTimeout(10_000) {
                        muxing.download(planForUrl("${server.url}/137?sig=0", data.size.toLong()), spec, onForbiddenRefresh = {
                            planForUrl("${server.url}/137?sig=${refreshCalls.incrementAndGet()}", data.size.toLong())
                        }) {}
                    }
                }
                assertEquals("A refused replacement token must be replaced too", 2, refreshCalls.get())
                assertArrayEquals(sha256(data), sha256(File(File(work, "outputs.txt").readText().trim())))
            }
        }

        run {
            val work = temp.newFolder("refresh-not-404")
            val spec = DownloadSpec(request.source.input, emptyList(), "refresh-404", work, File(work, "job.log"), request)
            val refreshCalls = AtomicInteger()
            RangeServer(mapOf("137" to data)) { 404 }.use { server ->
                val error = assertThrows(FastFallbackException::class.java) {
                    runBlocking {
                        withTimeout(5_000) {
                            downloader.download(plan(server), spec, onForbiddenRefresh = {
                                refreshCalls.incrementAndGet()
                                plan(server)
                            }) {}
                        }
                    }
                }
                assertEquals(404, error.httpStatus)
                assertEquals(0, refreshCalls.get())
                assertFalse(File(work, "tmp/sd-fast").exists())
            }
        }
    }

    @Test fun probeContentLengthResolvesLengthRedirectUrlScopedCookiesAndRejectsInvalidResponses() {
        val total = 65_536
        val data = Random(20).nextBytes(total)
        val cookies = listOf(
            Cookie.Builder().name("match").value("ok").hostOnlyDomain("127.0.0.1").path("/").build(),
            Cookie.Builder().name("wrong_host").value("no").domain("other.test").path("/").build(),
            Cookie.Builder().name("wrong_path").value("no").hostOnlyDomain("127.0.0.1").path("/other").build(),
            Cookie.Builder().name("https_only").value("no").hostOnlyDomain("127.0.0.1").path("/").secure().build()
        )
        val seenHeaders = ConcurrentLinkedQueue<Pair<String, Map<String, String>>>()

        FlexibleRangeServer(mapOf("137" to data)) { req ->
            seenHeaders.add(req.path to req.headers)
            when (req.path) {
                "/redirect/137" -> req.sendRedirect("/cdn/137")
                "/cdn/137" -> req.sendFullRange(206, data, 0, 0, keepAlive = true)
                "/status-200" -> req.sendFullRange(200, data, 0, 1023, keepAlive = false)
                "/status-403" -> req.sendEmptyStatus(403, keepAlive = false)
                "/bad-range-star" -> req.sendRawResponse(
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes */$total\r\nContent-Length: 1\r\nConnection: close\r\n\r\n",
                    byteArrayOf(0)
                )
                "/bad-range-span" -> req.sendRawResponse(
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-1/$total\r\nContent-Length: 2\r\nConnection: close\r\n\r\n",
                    byteArrayOf(0, 1)
                )
                "/bad-range-missing" -> req.sendRawResponse(
                    "HTTP/1.1 206 Partial Content\r\nContent-Length: 1\r\nConnection: close\r\n\r\n",
                    byteArrayOf(0)
                )
                "/gzip-encoded" -> req.sendRawResponse(
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/$total\r\nContent-Encoding: gzip\r\nContent-Length: 1\r\nConnection: close\r\n\r\n",
                    byteArrayOf(0)
                )
                else -> req.sendEmptyStatus(404, keepAlive = false)
            }
        }.use { server ->
            val probeStream = video.copy(
                url = "${server.url}/redirect/137",
                contentLength = null,
                headers = mapOf("Range" to "bytes=5-9", "Accept-Encoding" to "gzip", "Cookie" to "raw=leak", "X-Test" to "keep"),
                cookies = cookies
            )
            val resolved = runBlocking { withTimeout(5_000) { downloader.probeContentLength(probeStream) } }
            assertNotNull(resolved)
            assertEquals(total.toLong(), resolved!!.contentLength)
            assertEquals("${server.url}/cdn/137", resolved.url)

            val cdnHeaders = seenHeaders.single { it.first == "/cdn/137" }.second
            assertEquals("bytes=0-0", cdnHeaders["range"])
            assertEquals("identity", cdnHeaders["accept-encoding"])
            assertEquals("match=ok", cdnHeaders["cookie"])
            assertEquals("keep", cdnHeaders["x-test"])

            for (badPath in listOf("/status-200", "/status-403", "/bad-range-star", "/bad-range-span", "/bad-range-missing", "/gzip-encoded")) {
                val result = runBlocking {
                    withTimeout(5_000) {
                        downloader.probeContentLength(probeStream.copy(url = "${server.url}$badPath"))
                    }
                }
                assertNull("Expected null for $badPath", result)
            }
        }

        val schemeChangeClient = OkHttpClient.Builder().addInterceptor { chain ->
            val downgradedRequest = chain.request().newBuilder().url("http://cdn.test/v").build()
            Response.Builder()
                .request(downgradedRequest)
                .protocol(Protocol.HTTP_1_1)
                .code(206)
                .message("Partial Content")
                .header("Content-Range", "bytes 0-0/12345")
                .body(byteArrayOf(0).toResponseBody())
                .build()
        }.build()
        val schemeResult = runBlocking {
            FastDownloader("unused", "", schemeChangeClient)
                .probeContentLength(video.copy(url = "https://origin.test/v", contentLength = null))
        }
        assertEquals(12345L, schemeResult?.contentLength)
        assertEquals("https://origin.test/v", schemeResult?.url)
    }

    @Test fun resolveUnknownLengthsProbesOnlyPickedNullLengthStreamsAndSkipsKnownOnes() {
        val data = Random(21).nextBytes(32_768)
        FlexibleRangeServer(mapOf("137" to data)) { req ->
            req.sendFullRange(206, data, 0, 0, keepAlive = true)
        }.use { server ->
            val unpickedUnknown = video.copy(formatId = "136", url = "${server.url}/136", contentLength = null)
            val knownEntry = cached(
                video.copy(url = "${server.url}/137", contentLength = 123L),
                audio.copy(url = "${server.url}/140", contentLength = 99L),
                unpickedUnknown
            )
            val unchanged = runBlocking { withTimeout(5_000) { downloader.resolveUnknownLengths(request, knownEntry) } }
            assertSame(knownEntry, unchanged)
            assertTrue("Must skip network calls when picked lengths are known", server.requests.isEmpty())

            val archiveStream = DirectStream(
                "137", "${server.url}/137", "mp4", "h264", null, null, emptyMap(), isDirectHttp = true
            )
            val progressiveReq = request.copy(streams = StreamPick("137", null, false))
            val unknownEntry = cached(archiveStream, unpickedUnknown)
            assertNull(resolveFastPlan(progressiveReq, unknownEntry))

            val probed = runBlocking { withTimeout(5_000) { downloader.resolveUnknownLengths(progressiveReq, unknownEntry) } }
            assertEquals(1, server.requests.size)
            assertEquals("/137", server.requests.single().path)
            assertEquals(0..0, server.requests.single().range)
            assertNull("Unpicked stream must remain untouched", probed.streamsById.getValue("136").contentLength)
            val plan = requireNotNull(resolveFastPlan(progressiveReq, probed) as? FastPlan.Video)
            assertEquals(data.size.toLong(), plan.video.contentLength)
        }
    }

    @Test fun resolveUnknownLengthsProbesEligibleAudioAndSkipsIneligibleAudio() {
        val data = Random(22).nextBytes(24_576)
        FlexibleRangeServer(mapOf("140" to data)) { req ->
            req.sendFullRange(206, data, 0, 0, keepAlive = true)
        }.use { server ->
            val unknownAac = audio.copy(url = "${server.url}/140", contentLength = null)
            val unknownOpus = DirectStream("251", "${server.url}/251", "webm", null, "opus", null, emptyMap(), true)
            val thumbInfo = info.copy(thumbnailUrl = "https://cdn.test/thumb.jpg")
            fun entry(vararg streams: DirectStream, thumb: String? = thumbInfo.thumbnailUrl) = CachedExtraction(
                "clip", request.source.input, null, 0, Long.MAX_VALUE, thumbInfo.copy(thumbnailUrl = thumb),
                streams.associateBy { it.formatId }, null
            )

            val opusCoverReq = request.copy(
                output = OutputChoice.Audio(AudioFormat.OPUS, null),
                streams = StreamPick(null, "251", false),
                embedCover = true
            )
            val eOpusCover = entry(unknownOpus)
            assertSame(eOpusCover, runBlocking { withTimeout(5_000) { downloader.resolveUnknownLengths(opusCoverReq, eOpusCover) } })
            val m4aOrigOpusReq = request.copy(
                output = OutputChoice.Audio(AudioFormat.M4A, null),
                streams = StreamPick(null, "251", false),
                embedCover = false
            )
            val eOpus = entry(unknownOpus)
            assertSame(eOpus, runBlocking { withTimeout(5_000) { downloader.resolveUnknownLengths(m4aOrigOpusReq, eOpus) } })

            val missingThumbReq = request.copy(
                output = OutputChoice.Audio(AudioFormat.MP3, 192),
                streams = StreamPick(null, "140", false),
                embedCover = true
            )
            val eNoThumb = entry(unknownAac, thumb = null)
            assertSame(eNoThumb, runBlocking { withTimeout(5_000) { downloader.resolveUnknownLengths(missingThumbReq, eNoThumb) } })
            assertTrue("Ineligible audio requests must not send probe requests", server.requests.isEmpty())

            val eligibleReq = request.copy(
                output = OutputChoice.Audio(AudioFormat.M4A, null),
                streams = StreamPick(null, "140", false),
                embedCover = true
            )
            val eEligible = entry(unknownAac, unknownOpus)
            assertNull(resolveFastPlan(eligibleReq, eEligible))
            val probed = runBlocking { withTimeout(5_000) { downloader.resolveUnknownLengths(eligibleReq, eEligible) } }
            assertEquals(1, server.requests.size)
            assertEquals("/140", server.requests.single().path)
            assertEquals(0..0, server.requests.single().range)
            assertNull(probed.streamsById.getValue("251").contentLength)
            val plan = requireNotNull(resolveFastPlan(eligibleReq, probed) as? FastPlan.Audio)
            assertEquals(data.size.toLong(), plan.audio.contentLength)
            assertEquals("https://cdn.test/thumb.jpg", plan.coverUrl)
        }
    }

    @Test fun audioDownloadTransfersAudioAndCoverInParallelAndExtractsOutput() {
        val audioBytes = Random(23).nextBytes(4 shl 20)
        val coverBytes = Random(24).nextBytes(32_768)
        val bothInFlight = CountDownLatch(2)
        val coverStarted = AtomicBoolean(false)
        val audioStarted = AtomicBoolean(false)
        val work = temp.newFolder("audio-e2e")
        val coverCopyTarget = File(work, "captured-cover.img")
        val fakeFfmpeg = createFakeAudioMuxScript(coverCopyTarget)
        val audioDownloader = FastDownloader(
            fakeFfmpeg.absolutePath,
            "",
            OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        )
        val audioRequest = request.copy(
            output = OutputChoice.Audio(AudioFormat.M4A, null),
            streams = StreamPick(null, "140", false),
            embedCover = true,
            embedMetadata = true
        )
        val spec = DownloadSpec(
            url = request.source.input,
            argv = emptyList(),
            processId = "audio-ok",
            workDir = work,
            logFile = File(work, "job.log"),
            request = audioRequest
        )

        FlexibleRangeServer(mapOf("140" to audioBytes)) { req ->
            when (req.path) {
                "/audio/140" -> {
                    if (audioStarted.compareAndSet(false, true)) bothInFlight.countDown()
                    bothInFlight.await(3, TimeUnit.SECONDS)
                    req.sendFullRange(206, audioBytes, req.range.first, req.range.last, keepAlive = true)
                }
                "/cover.jpg" -> {
                    if (coverStarted.compareAndSet(false, true)) bothInFlight.countDown()
                    bothInFlight.await(3, TimeUnit.SECONDS)
                    req.sendFullRange(200, coverBytes, 0, coverBytes.size - 1, keepAlive = true)
                }
                else -> req.sendEmptyStatus(404, keepAlive = false)
            }
        }.use { server ->
            val audioPlan = FastPlan.Audio(
                output = OutputChoice.Audio(AudioFormat.M4A, null),
                audio = audio.copy(url = "${server.url}/audio/140", contentLength = audioBytes.size.toLong(), headers = emptyMap()),
                coverUrl = "${server.url}/cover.jpg",
                info = info.copy(title = "My Track", uploader = "Artist", webpageUrl = "https://site.test/track")
            )
            val lines = mutableListOf<String>()
            runBlocking {
                withTimeout(15_000) {
                    audioDownloader.download(audioPlan, spec) { lines.add(it) }
                }
            }
            assertTrue("Expected audio and cover to download concurrently", bothInFlight.count == 0L)
            assertArrayEquals("Cover image must match downloaded bytes", sha256(coverBytes), sha256(coverCopyTarget))
            assertFalse("Expected fast staging dir cleaned after extract", File(work, "tmp/sd-fast").exists())

            val downloadEvents = lines.mapNotNull { Progress.parse(it) as? ProgressLine.Download }
            assertTrue(downloadEvents.any { it.formatId == "140" && it.status == "downloading" })
            assertEquals(1, downloadEvents.count { it.formatId == "140" && it.status == "finished" })
            val startedIdx = lines.indexOf("[sdpp] ExtractAudio started")
            val finishedIdx = lines.indexOf("[sdpp] ExtractAudio finished")
            assertTrue("Expected ExtractAudio started before finished: $lines", startedIdx >= 0 && finishedIdx > startedIdx)
            assertTrue(lines.none { "Merger" in it })

            val outputPath = File(work, "outputs.txt").readText().trim()
            val outputFile = File(outputPath)
            assertEquals("My Track.m4a", outputFile.name)
            assertTrue("Expected extracted audio file at $outputPath", outputFile.isFile)
            assertArrayEquals(sha256(audioBytes), sha256(outputFile))
            assertEquals("NA", File(work, "playlist-index.txt").readText().trim())
        }
    }

    @Test fun coverNetworkFaultRetriesAndNeverDiscardsAudio() {
        val total = 2 shl 20
        val audioBytes = Random(71).nextBytes(total)
        val coverBytes = Random(72).nextBytes(8_192)
        for (recovers in listOf(true, false)) {
            val work = temp.newFolder("cover-blip-$recovers")
            val coverHits = AtomicInteger()
            val spec = DownloadSpec(
                request.source.input, emptyList(), "cover-blip-$recovers", work, File(work, "job.log"),
                request.copy(output = OutputChoice.Audio(AudioFormat.M4A, null), embedCover = true)
            )
            FlexibleRangeServer(mapOf("140" to audioBytes)) { req ->
                when {
                    req.path == "/140" ->
                        req.sendFullRange(206, audioBytes, req.range.first, req.range.last, keepAlive = true, etag = "\"a1\"")
                    recovers && coverHits.incrementAndGet() > 2 ->
                        req.sendFullRange(200, coverBytes, 0, coverBytes.size - 1, keepAlive = true)
                    else -> false
                }
            }.use { server ->
                val plan = FastPlan.Audio(
                    OutputChoice.Audio(AudioFormat.M4A, null),
                    audio.copy(url = "${server.url}/140", contentLength = total.toLong(), headers = emptyMap()),
                    "${server.url}/cover.jpg",
                    info
                )
                val copied = File(work, "copied-cover.img")
                val dl = FastDownloader(createFakeAudioMuxScript(copied).absolutePath, "", loopbackClient(), retryWindowMs = 1_500L)
                fun download() = runBlocking { withTimeout(15_000) { dl.download(plan, spec) {} } }
                if (recovers) {
                    download()
                    assertArrayEquals(sha256(coverBytes), sha256(copied))
                } else {
                    assertThrows(TransferInterruptedException::class.java) { download() }
                    val saved = File(work, "tmp/sd-fast/stream-140.chunks").readLines().drop(1)
                    assertTrue("Finished audio must survive a cover fault: $saved", saved.containsAll(listOf("0", "1")))
                }
            }
        }
    }

    @Test fun shortLivedConnectionsStillMakeProgress() {
        val total = 2 shl 20
        val data = Random(73).nextBytes(total)
        FlexibleRangeServer(mapOf("137" to data)) { req ->
            val sent = minOf(100_000, req.range.last - req.range.first + 1)
            req.sendHeaders(206, req.range.first, req.range.last, total, keepAlive = false, etag = "\"v1\"")
            req.output.write(data, req.range.first, sent)
            req.output.flush()
            false
        }.use { server ->
            val dl = FastDownloader("unused", "", loopbackClient(), retryWindowMs = 3_000L)
            val (file, _) = runBlocking {
                withTimeout(25_000) { dl.transfer(planForUrl("${server.url}/137", total.toLong()), temp.newFolder("short-lived")) {} }
            }
            assertArrayEquals(sha256(data), sha256(file))
        }
    }

    @Test fun audioDownloadCoverFailureCancelsInFlightAudioAndCleansFastDir() {
        val audioBytes = Random(25).nextBytes(4096)

        for (coverCase in listOf("404", "500", "403", "empty", "oversized")) {
            val work = temp.newFolder("cover-fail-$coverCase")
            val keepFile = File(work, "tmp/yt-dlp.part").apply {
                parentFile!!.mkdirs()
                writeText("keep")
            }
            val audioStarted = CountDownLatch(1)
            val releaseAudio = CountDownLatch(1)
            val refreshCalls = AtomicInteger()
            val spec = DownloadSpec(
                url = request.source.input,
                argv = emptyList(),
                processId = "cover-fail-$coverCase",
                workDir = work,
                logFile = File(work, "job.log"),
                request = request.copy(output = OutputChoice.Audio(AudioFormat.MP3, 320), embedCover = true)
            )

            FlexibleRangeServer(mapOf("140" to audioBytes)) { req ->
                when (req.path) {
                    "/audio/140" -> {
                        audioStarted.countDown()
                        releaseAudio.await(8, TimeUnit.SECONDS)
                        req.sendFullRange(206, audioBytes, req.range.first, req.range.last, keepAlive = false)
                    }
                    "/cover.jpg" -> {
                        audioStarted.await(3, TimeUnit.SECONDS)
                        when (coverCase) {
                            "404" -> req.sendEmptyStatus(404, keepAlive = false)
                            "500" -> req.sendEmptyStatus(500, keepAlive = false)
                            "403" -> req.sendEmptyStatus(403, keepAlive = false)
                            "empty" -> req.sendEmptyStatus(200, keepAlive = false)
                            "oversized" -> req.sendRawResponse(
                                "HTTP/1.1 200 OK\r\nContent-Length: 11000000\r\nConnection: close\r\n\r\n"
                            )
                            else -> req.sendEmptyStatus(500, keepAlive = false)
                        }
                    }
                    else -> req.sendEmptyStatus(404, keepAlive = false)
                }
            }.use { server ->
                val audioPlan = FastPlan.Audio(
                    output = OutputChoice.Audio(AudioFormat.MP3, 320),
                    audio = audio.copy(url = "${server.url}/audio/140", contentLength = audioBytes.size.toLong(), headers = emptyMap()),
                    coverUrl = "${server.url}/cover.jpg",
                    info = info
                )
                try {
                    val error = assertThrows(FastFallbackException::class.java) {
                        runBlocking {
                            withTimeout(5_000) {
                                downloader.download(audioPlan, spec, onForbiddenRefresh = {
                                    refreshCalls.incrementAndGet()
                                    audioPlan
                                }) {}
                            }
                        }
                    }
                    assertEquals("Cover download failed", error.message)
                    assertNull("Cover failure must not mimic audio HTTP 403", error.httpStatus)
                    assertEquals("Cover failure must not trigger audio refresh ($coverCase)", 0, refreshCalls.get())
                    assertFalse("Expected tmp/sd-fast cleaned ($coverCase)", File(work, "tmp/sd-fast").exists())
                    assertFalse("Expected no outputs.txt ($coverCase)", File(work, "outputs.txt").exists())
                    assertEquals("keep", keepFile.readText())
                } finally {
                    releaseAudio.countDown()
                }
            }
        }
    }

    @Test fun audioDownloadRecoversFrom403ViaRefreshPreservingCompletedChunk() {
        val total = 10 shl 20
        val audioBytes = Random(26).nextBytes(total)
        val coverBytes = Random(27).nextBytes(8_192)
        val chunks = planInitialSegments(total.toLong())
        assertTrue(chunks.size >= 3)
        val chunk0 = chunks[0].first.toInt()..chunks[0].last.toInt()
        val chunk2 = chunks[2].first.toInt()..chunks[2].last.toInt()
        val work = temp.newFolder("audio-refresh-recover")
        val sidecar = File(work, "tmp/sd-fast/stream-140.chunks")
        val staleFailed = CountDownLatch(1)
        val refreshCalls = AtomicInteger()
        val coverCopyTarget = File(work, "refreshed-cover.img")
        val fakeFfmpeg = createFakeAudioMuxScript(coverCopyTarget)
        val audioDownloader = FastDownloader(
            fakeFfmpeg.absolutePath,
            "",
            OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        )
        val spec = DownloadSpec(
            url = request.source.input,
            argv = emptyList(),
            processId = "audio-refresh-ok",
            workDir = work,
            logFile = File(work, "job.log"),
            request = request.copy(
                output = OutputChoice.Audio(AudioFormat.M4A, null),
                streams = StreamPick(null, "140", false),
                embedCover = true,
                embedMetadata = false
            )
        )

        FlexibleRangeServer(mapOf("140" to audioBytes)) { req ->
            when (req.path) {
                "/140" -> if (req.query == "sig=fresh") {
                    req.sendFullRange(206, audioBytes, req.range.first, req.range.last, keepAlive = true, etag = "\"a1\"")
                } else when (req.range) {
                    chunk0 -> req.sendFullRange(206, audioBytes, req.range.first, req.range.last, keepAlive = true, etag = "\"a1\"")
                    chunk2 -> {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (System.nanoTime() < deadline) {
                            if (sidecar.isFile && sidecar.readText().lines().drop(1).contains("0")) break
                            Thread.sleep(10)
                        }
                        staleFailed.countDown()
                        req.sendEmptyStatus(403, keepAlive = false)
                    }
                    else -> {
                        staleFailed.await(5, TimeUnit.SECONDS)
                        req.sendEmptyStatus(403, keepAlive = false)
                    }
                }
                "/cover.jpg" -> req.sendFullRange(200, coverBytes, 0, coverBytes.size - 1, keepAlive = true)
                else -> req.sendEmptyStatus(404, keepAlive = false)
            }
        }.use { server ->
            val initialPlan = FastPlan.Audio(
                output = OutputChoice.Audio(AudioFormat.M4A, null),
                audio = audio.copy(url = "${server.url}/140?sig=stale", contentLength = total.toLong(), headers = emptyMap()),
                coverUrl = "${server.url}/cover.jpg",
                info = info
            )
            val refreshedPlan = initialPlan.copy(
                audio = initialPlan.audio.copy(url = "${server.url}/140?sig=fresh")
            )
            val lines = mutableListOf<String>()
            runBlocking {
                withTimeout(15_000) {
                    audioDownloader.download(
                        initialPlan,
                        spec,
                        onForbiddenRefresh = {
                            refreshCalls.incrementAndGet()
                            assertTrue(File(work, "tmp/sd-fast/stream-140.part").isFile)
                            assertTrue(sidecar.readLines().drop(1).contains("0"))
                            refreshedPlan
                        }
                    ) { lines.add(it) }
                }
            }
            assertEquals(1, refreshCalls.get())
            val freshRequests = server.requests.filter { it.query == "sig=fresh" }
            assertFalse("Chunk 0 must be kept across a re-signed URL: $freshRequests", freshRequests.any { it.range.first == 0 })
            assertTrue("Chunk 2 must be fetched from refreshed URL", freshRequests.any { it.range == chunk2 })
            assertFalse(File(work, "tmp/sd-fast").exists())
            assertTrue(lines.contains("[sdpp] ExtractAudio started"))
            assertTrue(lines.contains("[sdpp] ExtractAudio finished"))
            assertArrayEquals(sha256(coverBytes), sha256(coverCopyTarget))
            val outputFile = File(File(work, "outputs.txt").readText().trim())
            assertTrue(outputFile.isFile)
            assertArrayEquals(sha256(audioBytes), sha256(outputFile))
            assertEquals("NA", File(work, "playlist-index.txt").readText().trim())
        }
    }

    @Test fun realFfmpegAudioArgsPassFfprobeAssertForAllFormats() {
        val ffmpegExe = findExecutableOnPath("ffmpeg")
        val ffprobeExe = findExecutableOnPath("ffprobe")
        val pythonExe = findExecutableOnPath("python") ?: findExecutableOnPath("python3")
        val assertScript = listOf(
            File("tools/proof/ffprobe_assert.py"),
            File("../tools/proof/ffprobe_assert.py")
        ).firstOrNull { it.isFile }
        assumeTrue(
            "Requires ffmpeg, ffprobe, python, and tools/proof/ffprobe_assert.py on PATH",
            ffmpegExe != null && ffprobeExe != null && pythonExe != null && assertScript != null
        )

        val dir = temp.newFolder("real-ffmpeg-audio")
        val srcM4a = File(dir, "stream-140.part")
        val srcWebm = File(dir, "stream-251.part")
        val srcMp3 = File(dir, "stream-mp3.part")
        val coverImg = File(dir, "cover.img")

        runTool(
            ffmpegExe!!, "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "anoisesrc=d=5:c=pink:r=48000:a=0.3",
            "-ac", "2", "-c:a", "aac", "-b:a", "128k", "-f", "mp4", srcM4a.path
        )
        runTool(
            ffmpegExe, "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "anoisesrc=d=5:c=pink:r=48000:a=0.3",
            "-ac", "2", "-c:a", "libopus", "-b:a", "128k", "-f", "webm", srcWebm.path
        )
        runTool(
            ffmpegExe, "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "anoisesrc=d=5:c=pink:r=48000:a=0.3",
            "-ac", "2", "-c:a", "libmp3lame", "-b:a", "128k", "-f", "mp3", srcMp3.path
        )
        runTool(
            ffmpegExe, "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "color=c=blue:s=320x180:d=1",
            "-frames:v", "1", "-f", "mjpeg", coverImg.path
        )

        val srcM4aHash = audioPacketHash(ffmpegExe, srcM4a)
        val srcMp3Hash = audioPacketHash(ffmpegExe, srcMp3)

        data class AudioCase(
            val name: String,
            val input: File,
            val cover: File?,
            val format: AudioFormat,
            val bitrateKbps: Int?,
            val sourceAcodec: String?,
            val assertFlags: List<String>
        )

        val cases = listOf(
            AudioCase(
                "m4a-copy", srcM4a, coverImg, AudioFormat.M4A, null, "mp4a.40.2",
                listOf("--format", "m4a", "--acodec", "aac", "--require-attached-pic")
            ),
            AudioCase(
                "m4a-192", srcM4a, coverImg, AudioFormat.M4A, 192, "mp4a.40.2",
                listOf("--format", "m4a", "--acodec", "aac", "--audio-kbps", "192", "--require-attached-pic")
            ),
            AudioCase(
                "mp3-320", srcM4a, coverImg, AudioFormat.MP3, 320, "mp4a.40.2",
                listOf("--format", "mp3", "--acodec", "mp3", "--audio-kbps", "320", "--require-attached-pic")
            ),
            AudioCase(
                "mp3-copy", srcMp3, coverImg, AudioFormat.MP3, 128, "mp3",
                listOf("--format", "mp3", "--acodec", "mp3", "--audio-kbps", "128", "--require-attached-pic")
            ),
            AudioCase(
                "flac", srcM4a, coverImg, AudioFormat.FLAC, null, "mp4a.40.2",
                listOf("--format", "flac", "--acodec", "flac", "--require-cover")
            ),
            AudioCase(
                "wav", srcM4a, null, AudioFormat.WAV, null, "mp4a.40.2",
                listOf("--format", "wav", "--acodec", "pcm_s16le", "--forbid-cover")
            ),
            AudioCase(
                "opus-copy", srcWebm, null, AudioFormat.OPUS, null, "opus",
                listOf("--format", "opus", "--acodec", "opus", "--forbid-cover")
            ),
            AudioCase(
                "opus-encode", srcM4a, null, AudioFormat.OPUS, null, "mp4a.40.2",
                listOf("--format", "opus", "--acodec", "opus", "--forbid-cover")
            )
        )

        for (case in cases) {
            val outFile = File(dir, "${case.name}.${case.format.ext}")
            val args = buildFfmpegAudioArgs(
                ffmpegPath = ffmpegExe,
                audioFile = case.input,
                coverFile = case.cover,
                outputFile = outFile,
                format = case.format,
                bitrateKbps = case.bitrateKbps,
                sourceAcodec = case.sourceAcodec,
                embedMetadata = true,
                title = "Proof Title",
                uploader = "Proof Artist",
                webpageUrl = "https://example.test/watch?v=proof"
            )
            runTool(*args.toTypedArray())
            val probeJson = runTool(
                ffprobeExe!!, "-v", "error", "-print_format", "json", "-show_format", "-show_streams", outFile.path
            )
            val probeFile = File(dir, "${case.name}.ffprobe.json")
            probeFile.writeText(probeJson, Charsets.UTF_8)
            val assertOut = runTool(
                pythonExe!!, "-I", "-X", "utf8", assertScript!!.path, probeFile.path,
                "--title", "Proof Title", "--artist", "Proof Artist", *case.assertFlags.toTypedArray()
            )
            assertTrue("Expected PASS from ffprobe_assert.py for ${case.name}, got: $assertOut", assertOut.startsWith("PASS "))
            if (case.name == "m4a-copy") {
                assertEquals("M4A original must stream-copy audio packets bit-identically", srcM4aHash, audioPacketHash(ffmpegExe, outFile))
            } else if (case.name == "m4a-192") {
                assertFalse("M4A 192k must re-encode audio packets", srcM4aHash == audioPacketHash(ffmpegExe, outFile))
            } else if (case.name == "mp3-copy") {
                assertEquals("MP3 source must stream-copy audio packets bit-identically", srcMp3Hash, audioPacketHash(ffmpegExe, outFile))
            }
        }

        val srcM4aBytes = srcM4a.readBytes()
        val coverBytes = coverImg.readBytes()
        FlexibleRangeServer(mapOf("140" to srcM4aBytes)) { req ->
            when (req.path) {
                "/140" -> req.sendFullRange(206, srcM4aBytes, req.range.first, req.range.last, keepAlive = true)
                "/cover.jpg" -> req.sendFullRange(200, coverBytes, 0, coverBytes.size - 1, keepAlive = true)
                else -> req.sendEmptyStatus(404, keepAlive = false)
            }
        }.use { server ->
            val work = temp.newFolder("real-ffmpeg-e2e")
            val realDownloader = FastDownloader(ffmpegExe, "", OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            val audioReq = request.copy(
                output = OutputChoice.Audio(AudioFormat.M4A, null),
                streams = StreamPick(null, "140", false),
                embedCover = true,
                embedMetadata = true
            )
            val plan = FastPlan.Audio(
                output = OutputChoice.Audio(AudioFormat.M4A, null),
                audio = audio.copy(url = "${server.url}/140", contentLength = srcM4aBytes.size.toLong(), headers = emptyMap()),
                coverUrl = "${server.url}/cover.jpg",
                info = info.copy(title = "E2E Proof Track", uploader = "E2E Artist", webpageUrl = "https://example.test/e2e")
            )
            val spec = DownloadSpec(
                url = request.source.input,
                argv = emptyList(),
                processId = "real-e2e",
                workDir = work,
                logFile = File(work, "job.log"),
                request = audioReq
            )
            runBlocking { withTimeout(20_000) { realDownloader.download(plan, spec) {} } }
            val savedFile = File(File(work, "outputs.txt").readText().trim())
            assertTrue("Expected saved audio file at ${savedFile.path}", savedFile.isFile)
            val probeJson = runTool(
                ffprobeExe!!, "-v", "error", "-print_format", "json", "-show_format", "-show_streams", savedFile.path
            )
            val probeFile = File(dir, "e2e-m4a.ffprobe.json")
            probeFile.writeText(probeJson, Charsets.UTF_8)
            val assertOut = runTool(
                pythonExe!!, "-I", "-X", "utf8", assertScript!!.path, probeFile.path,
                "--format", "m4a", "--acodec", "aac", "--title", "E2E Proof Track", "--artist", "E2E Artist",
                "--require-attached-pic"
            )
            assertTrue("Expected PASS from ffprobe_assert.py for e2e m4a, got: $assertOut", assertOut.startsWith("PASS "))
            assertEquals(srcM4aHash, audioPacketHash(ffmpegExe, savedFile))
        }
    }

    @Test fun sidecarWriteFailureFailsTransferPromptlyInsteadOfHanging() {
        val data = Random(31).nextBytes(2 shl 20)
        RangeServer(mapOf("137" to data)).use { server ->
            val workDir = temp.newFolder("sidecar-fail")
            val failingDownloader = FastDownloader(
                ffmpegPath = "unused",
                ffmpegLibPath = "",
                client = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
                openSidecar = { file ->
                    val delegate = java.io.FileOutputStream(file, true)
                    object : java.io.OutputStream() {
                        override fun write(b: Int) {
                            throw IOException("No space left on device")
                        }
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            throw IOException("No space left on device")
                        }
                        override fun close() = delegate.close()
                    }
                }
            )
            val error = assertThrows(IOException::class.java) {
                runBlocking {
                    withTimeout(5_000) {
                        failingDownloader.transfer(planForUrl("${server.url}/137?test=1", data.size.toLong()), workDir) {}
                    }
                }
            }
            assertEquals("No space left on device", error.message)
        }
    }

    @Test fun hedgedRangeRateLimitNeverOrphansGroupInEitherOrder() {
        val total = 1_800_000
        val videoData = Random(32).nextBytes(total)
        val audioData = Random(42).nextBytes(total)
        val chunks = planInitialSegments(total.toLong())
        assertEquals(2, chunks.size)
        val chunk0 = chunks[0].first.toInt()..chunks[0].last.toInt()
        assertTrue("Chunk must be < 1 MiB so bisection cannot masquerade as a hedge", chunk0.last - chunk0.first + 1 < (1 shl 20))

        run {
            val chunk0Attempts = AtomicInteger()
            val inFlightChunk0 = AtomicInteger()
            val peakInFlightChunk0 = AtomicInteger()
            val hedgeArrived = CountDownLatch(1)
            val hedge429Sent = CountDownLatch(1)
            val primary429Sent = CountDownLatch(1)
            val primarySawHedge = AtomicBoolean(false)
            val hedgeSawPrimary429 = AtomicBoolean(false)
            val retrySawHedge429 = AtomicBoolean(false)
            val retryServed = AtomicBoolean(false)
            FlexibleRangeServer(mapOf("137" to videoData, "140" to audioData)) { req ->
                val payload = if (req.path.endsWith("/140")) audioData else videoData
                if (req.path.endsWith("/137") && req.range == chunk0) {
                    val concurrent = inFlightChunk0.incrementAndGet()
                    peakInFlightChunk0.accumulateAndGet(concurrent, ::maxOf)
                    try {
                        when (chunk0Attempts.incrementAndGet()) {
                            1 -> {
                                primarySawHedge.set(hedgeArrived.await(5, TimeUnit.SECONDS))
                                primary429Sent.countDown()
                                req.sendEmptyStatus(429, keepAlive = true)
                            }
                            2 -> {
                                hedgeArrived.countDown()
                                hedgeSawPrimary429.set(primary429Sent.await(5, TimeUnit.SECONDS))
                                Thread.sleep(50)
                                hedge429Sent.countDown()
                                req.sendEmptyStatus(429, keepAlive = true)
                            }
                            else -> {
                                retrySawHedge429.set(hedge429Sent.await(5, TimeUnit.SECONDS))
                                retryServed.set(true)
                                req.sendFullRange(206, payload, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                            }
                        }
                    } finally {
                        inFlightChunk0.decrementAndGet()
                    }
                } else {
                    req.sendFullRange(206, payload, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                }
            }.use { server ->
                val workDir = temp.newFolder("hedge-429-primary-first")
                val dl = FastDownloader("unused", "", OkHttpClient.Builder().retryOnConnectionFailure(false).build(), maxWorkers = 4)
                val dualPlan = FastPlan.Video(
                    output,
                    video.copy(url = "${server.url}/137", contentLength = total.toLong(), headers = emptyMap()),
                    audio.copy(url = "${server.url}/140", contentLength = total.toLong(), headers = emptyMap()),
                    false,
                    info
                )
                val (vf, af) = runBlocking { withTimeout(15_000) { dl.transfer(dualPlan, workDir) {} } }
                assertTrue("Expected overlapping hedge requests for $chunk0, peak=${peakInFlightChunk0.get()}", peakInFlightChunk0.get() >= 2)
                assertTrue("Primary timed out waiting for hedge", primarySawHedge.get())
                assertTrue("Hedge timed out waiting for primary 429", hedgeSawPrimary429.get())
                assertTrue("Retry timed out waiting for hedge 429", retrySawHedge429.get())
                assertTrue("Expected chunk 0 to be requeued and retried", retryServed.get())
                assertEquals(3, server.requests.count { it.path == "/137" && it.range == chunk0 })
                assertArrayEquals(sha256(videoData), sha256(vf))
                assertArrayEquals(sha256(audioData), sha256(requireNotNull(af)))
            }
        }

        run {
            val chunk0Attempts = AtomicInteger()
            val inFlightChunk0 = AtomicInteger()
            val peakInFlightChunk0 = AtomicInteger()
            val hedgeArrived = CountDownLatch(1)
            val hedge429Sent = CountDownLatch(1)
            val primary429Sent = CountDownLatch(1)
            val primarySawHedge429 = AtomicBoolean(false)
            val retrySawPrimary429 = AtomicBoolean(false)
            val retryServed = AtomicBoolean(false)
            FlexibleRangeServer(mapOf("137" to videoData, "140" to audioData)) { req ->
                val payload = if (req.path.endsWith("/140")) audioData else videoData
                if (req.path.endsWith("/137") && req.range == chunk0) {
                    val concurrent = inFlightChunk0.incrementAndGet()
                    peakInFlightChunk0.accumulateAndGet(concurrent, ::maxOf)
                    try {
                        when (chunk0Attempts.incrementAndGet()) {
                            1 -> {
                                primarySawHedge429.set(hedge429Sent.await(5, TimeUnit.SECONDS))
                                Thread.sleep(50)
                                primary429Sent.countDown()
                                req.sendEmptyStatus(429, keepAlive = true)
                            }
                            2 -> {
                                hedgeArrived.countDown()
                                hedge429Sent.countDown()
                                req.sendEmptyStatus(429, keepAlive = true)
                            }
                            else -> {
                                retrySawPrimary429.set(primary429Sent.await(5, TimeUnit.SECONDS))
                                retryServed.set(true)
                                req.sendFullRange(206, payload, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                            }
                        }
                    } finally {
                        inFlightChunk0.decrementAndGet()
                    }
                } else {
                    req.sendFullRange(206, payload, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                }
            }.use { server ->
                val workDir = temp.newFolder("hedge-429-hedge-first")
                val dl = FastDownloader("unused", "", OkHttpClient.Builder().retryOnConnectionFailure(false).build(), maxWorkers = 4)
                val dualPlan = FastPlan.Video(
                    output,
                    video.copy(url = "${server.url}/137", contentLength = total.toLong(), headers = emptyMap()),
                    audio.copy(url = "${server.url}/140", contentLength = total.toLong(), headers = emptyMap()),
                    false,
                    info
                )
                val (vf, af) = runBlocking { withTimeout(15_000) { dl.transfer(dualPlan, workDir) {} } }
                assertTrue("Expected overlapping hedge requests for $chunk0, peak=${peakInFlightChunk0.get()}", peakInFlightChunk0.get() >= 2)
                assertTrue("Hedge never arrived", hedgeArrived.count == 0L)
                assertTrue("Primary timed out waiting for hedge 429", primarySawHedge429.get())
                assertTrue("Retry timed out waiting for primary 429", retrySawPrimary429.get())
                assertTrue(retryServed.get())
                assertEquals(3, server.requests.count { it.path == "/137" && it.range == chunk0 })
                assertArrayEquals(sha256(videoData), sha256(vf))
                assertArrayEquals(sha256(audioData), sha256(requireNotNull(af)))
            }
        }

        run {
            val attempts = AtomicInteger()
            val inFlightChunk0 = AtomicInteger()
            val peakInFlightChunk0 = AtomicInteger()
            val hedgeArrived = CountDownLatch(1)
            val primarySawHedge = AtomicBoolean(false)
            val survivingHedge429s = AtomicInteger()
            FlexibleRangeServer(mapOf("137" to videoData)) { req ->
                if (req.range == chunk0) {
                    val concurrent = inFlightChunk0.incrementAndGet()
                    peakInFlightChunk0.accumulateAndGet(concurrent, ::maxOf)
                    try {
                        val n = attempts.incrementAndGet()
                        when {
                            n == 1 -> {
                                primarySawHedge.set(hedgeArrived.await(5, TimeUnit.SECONDS))
                                req.sendEmptyStatus(429, keepAlive = true)
                            }
                            n in 2..5 -> {
                                if (n == 2) hedgeArrived.countDown()
                                survivingHedge429s.incrementAndGet()
                                req.sendRawResponse(
                                    "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 0\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                )
                            }
                            else -> req.sendFullRange(206, videoData, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                        }
                    } finally {
                        inFlightChunk0.decrementAndGet()
                    }
                } else {
                    req.sendFullRange(206, videoData, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                }
            }.use { server ->
                val workDir = temp.newFolder("hedge-promoted-retries")
                val dl = FastDownloader("unused", "", OkHttpClient.Builder().retryOnConnectionFailure(false).build(), maxWorkers = 2)
                val (file, _) = runBlocking {
                    withTimeout(20_000) {
                        dl.transfer(planForUrl("${server.url}/137", total.toLong()), workDir) {}
                    }
                }
                assertTrue("Expected overlapping hedge requests for $chunk0, peak=${peakInFlightChunk0.get()}", peakInFlightChunk0.get() >= 2)
                assertTrue("Primary timed out waiting for hedge", primarySawHedge.get())
                assertEquals("Expected surviving promoted hedge to absorb 4 consecutive 429s", 4, survivingHedge429s.get())
                assertEquals(6, server.requests.count { it.range == chunk0 })
                assertArrayEquals(sha256(videoData), sha256(file))
            }
        }
    }

    @Test fun crossOriginRedirectDoesNotPinOrLeakAuthorization() {
        val total = 12 shl 20
        val data = Random(34).nextBytes(total)
        val originBHits = AtomicInteger()
        val originBAuthHeaders = ConcurrentLinkedQueue<String>()
        val originBCustomHeaders = ConcurrentLinkedQueue<String>()
        val originBUserAgents = ConcurrentLinkedQueue<String>()
        val originBHosts = ConcurrentLinkedQueue<String>()
        val originAHits = AtomicInteger()
        var expectedOriginBHost = ""

        FlexibleRangeServer(mapOf("137" to data)) { req ->
            val host = req.headers["host"]
            if (host != expectedOriginBHost) {
                return@FlexibleRangeServer req.sendEmptyStatus(400, keepAlive = false)
            }
            originBHits.incrementAndGet()
            originBHosts.add(host)
            req.headers["authorization"]?.let(originBAuthHeaders::add)
            req.headers["x-custom"]?.let(originBCustomHeaders::add)
            req.headers["user-agent"]?.let(originBUserAgents::add)
            req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
        }.use { originB ->
            expectedOriginBHost = originB.url.removePrefix("http://")
            FlexibleRangeServer(mapOf("137" to data)) { req ->
                originAHits.incrementAndGet()
                assertEquals("Bearer secret-token", req.headers["authorization"])
                assertEquals("keep", req.headers["x-custom"])
                req.sendRedirect("${originB.url}/cdn/137")
            }.use { originA ->
                val stream = video.copy(
                    url = "${originA.url}/redirect/137",
                    contentLength = total.toLong(),
                    headers = mapOf("Authorization" to "Bearer secret-token", "X-Custom" to "keep", "User-Agent" to "SDTest/1.0")
                )
                val workDir = temp.newFolder("cross-origin-auth")
                val (file, _) = runBlocking {
                    withTimeout(15_000) {
                        downloader.transfer(FastPlan.Video(output, stream, null, false, info), workDir) {}
                    }
                }
                assertArrayEquals(sha256(data), sha256(file))
                assertTrue("Expected Origin A to stay unpinned across all requests: A=${originAHits.get()} B=${originBHits.get()}",
                    originAHits.get() == originBHits.get() && originAHits.get() >= 3)
                assertTrue("Expected Host header preserved on Origin B: $originBHosts", originBHosts.all { it == expectedOriginBHost })
                assertTrue("Authorization header leaked to Origin B: $originBAuthHeaders", originBAuthHeaders.isEmpty())
                assertTrue("Custom header leaked across redirect to Origin B: $originBCustomHeaders", originBCustomHeaders.isEmpty())
                assertEquals(originBHits.get(), originBUserAgents.count { it == "SDTest/1.0" })

                originAHits.set(0)
                originBHits.set(0)
                originBAuthHeaders.clear()
                originBCustomHeaders.clear()
                originBHosts.clear()
                val probed = runBlocking {
                    withTimeout(5_000) {
                        downloader.probeContentLength(stream.copy(contentLength = null))
                    }
                }
                assertNotNull(probed)
                assertEquals(total.toLong(), probed!!.contentLength)
                assertEquals("Probe must not pin cross-origin redirect URL", stream.url, probed.url)
                assertEquals(listOf(expectedOriginBHost), originBHosts.toList())
                assertTrue("Authorization leaked during probe: $originBAuthHeaders", originBAuthHeaders.isEmpty())
                assertTrue("Custom header leaked during probe: $originBCustomHeaders", originBCustomHeaders.isEmpty())
            }
        }
    }

    @Test fun unverifiableResumeAndInconsistentValidatorsNeverSpliceBytes() {
        val total = 2 shl 20
        val oldData = Random(51).nextBytes(total)
        val newData = Random(52).nextBytes(total)
        val half = total / 2

        run {
            val work = temp.newFolder("resume-no-meta")
            File(work, "stream-137.part").writeBytes(oldData.copyOf(half).copyOf(total))
            File(work, "stream-137.chunks").writeText("v1 $total 2\n0\n")
            FlexibleRangeServer(mapOf("137" to newData)) { req ->
                req.sendFullRange(206, newData, req.range.first, req.range.last, keepAlive = true, etag = "\"new\"")
            }.use { server ->
                val (file, _) = runBlocking {
                    withTimeout(10_000) {
                        downloader.transfer(planForUrl("${server.url}/137", total.toLong()), work) {}
                    }
                }
                assertTrue(server.requests.any { it.range == 0 until half })
                assertArrayEquals(sha256(newData), sha256(file))
            }
        }

        run {
            val work = temp.newFolder("resume-same-url-no-validator")
            val streamUrlPlaceholder = metaText(total, "http://same.example/137", null)
            File(work, "stream-137.part").writeBytes(oldData.copyOf(half).copyOf(total))
            File(work, "stream-137.chunks").writeText("v1 $total 2\n0\n")
            File(work, "stream-137.meta").writeText(streamUrlPlaceholder)
            FlexibleRangeServer(mapOf("137" to newData)) { req ->
                req.sendFullRange(206, newData, req.range.first, req.range.last, keepAlive = true)
            }.use { server ->
                val (file, _) = runBlocking {
                    withTimeout(10_000) {
                        downloader.transfer(planForUrl("${server.url}/137", total.toLong()), work) {}
                    }
                }
                assertTrue(server.requests.any { it.range == 0 until half })
                assertArrayEquals(sha256(newData), sha256(file))
            }
        }

        run {
            val work = temp.newFolder("refresh-completed-stale-etag")
            File(work, "stream-140.part").writeBytes(oldData)
            File(work, "stream-140.chunks").writeText("v1 $total 2\n0\n1\n")
            FlexibleRangeServer(mapOf("140" to newData)) { req ->
                req.sendFullRange(206, newData, req.range.first, req.range.last, keepAlive = true, etag = "\"a2\"")
            }.use { server ->
                val url = "${server.url}/fresh/140"
                File(work, "stream-140.meta").writeText(metaText(total, url, "\"a1\""))
                val plan = FastPlan.Audio(
                    OutputChoice.Audio(AudioFormat.M4A, null),
                    audio.copy(url = url, contentLength = total.toLong(), headers = emptyMap()),
                    null,
                    info
                )
                val (file, _) = runBlocking {
                    withTimeout(10_000) {
                        downloader.transfer(plan, work, verifyIdentityOnResume = true) {}
                    }
                }
                assertTrue("Completed stream must be revalidated during refresh", server.requests.any { it.range == 0..0 })
                assertArrayEquals(sha256(newData), sha256(file))
            }
        }

        run {
            val work = temp.newFolder("fresh-inconsistent-validator")
            val chunk0 = 0 until half
            val chunk0Done = CountDownLatch(1)
            val chunk1Seen = AtomicBoolean(false)
            FlexibleRangeServer(mapOf("137" to oldData)) { req ->
                if (req.range == chunk0) {
                    val etag = if (chunk1Seen.get()) "\"v2\"" else null
                    val body = if (chunk1Seen.get()) newData else oldData
                    val keep = req.sendFullRange(206, body, req.range.first, req.range.last, keepAlive = true, etag = etag)
                    chunk0Done.countDown()
                    keep
                } else {
                    chunk0Done.await(5, TimeUnit.SECONDS)
                    chunk1Seen.set(true)
                    req.sendFullRange(206, newData, req.range.first, req.range.last, keepAlive = true, etag = "\"v2\"")
                }
            }.use { server ->
                val (file, _) = runBlocking {
                    withTimeout(10_000) {
                        downloader.transfer(planForUrl("${server.url}/137", total.toLong()), work) {}
                    }
                }
                assertArrayEquals(sha256(newData), sha256(file))
            }
        }

        run {
            val work = temp.newFolder("refresh-cross-origin-same-etag")
            val sidecar = File(work, "tmp/sd-fast/stream-137.chunks")
            val staleFailed = CountDownLatch(1)
            FlexibleRangeServer(mapOf("137" to newData)) { req ->
                req.sendFullRange(206, newData, req.range.first, req.range.last, keepAlive = true, etag = "\"1\"")
            }.use { originB ->
                FlexibleRangeServer(mapOf("137" to oldData)) { req ->
                    when (req.range) {
                        0 until half -> req.sendFullRange(206, oldData, req.range.first, req.range.last, keepAlive = true, etag = "\"1\"")
                        else -> {
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (System.nanoTime() < deadline) {
                                if (sidecar.isFile && sidecar.readText().lines().drop(1).contains("0")) break
                                Thread.sleep(10)
                            }
                            staleFailed.countDown()
                            req.sendEmptyStatus(403, keepAlive = false)
                        }
                    }
                }.use { originA ->
                    val err = assertThrows(FastFallbackException::class.java) {
                        runBlocking {
                            withTimeout(10_000) {
                                downloader.transfer(planForUrl("${originA.url}/137", total.toLong()), File(work, "tmp/sd-fast")) {}
                            }
                        }
                    }
                    assertEquals(403, err.httpStatus)
                    val (file, _) = runBlocking {
                        withTimeout(10_000) {
                            downloader.transfer(
                                planForUrl("${originB.url}/137", total.toLong()),
                                File(work, "tmp/sd-fast"),
                                verifyIdentityOnResume = true
                            ) {}
                        }
                    }
                    assertTrue("Cross-origin refresh with colliding ETag must restart from byte 0",
                        originB.requests.any { it.range == 0 until half })
                    assertArrayEquals(sha256(newData), sha256(file))
                }
            }
        }

        run {
            val work = temp.newFolder("resume-changed-url-completed-video")
            File(work, "stream-137.part").writeBytes(oldData)
            File(work, "stream-137.chunks").writeText("v1 $total 2\n0\n1\n")
            File(work, "stream-137.meta").writeText(metaText(total, "http://old.example/137", "\"1\""))
            FlexibleRangeServer(mapOf("137" to newData, "140" to newData)) { req ->
                req.sendFullRange(206, newData, req.range.first, req.range.last, keepAlive = true, etag = "\"1\"")
            }.use { server ->
                val plan = FastPlan.Video(
                    output,
                    video.copy(url = "${server.url}/137", contentLength = total.toLong(), headers = emptyMap()),
                    audio.copy(url = "${server.url}/140", contentLength = total.toLong(), headers = emptyMap()),
                    false,
                    info
                )
                val (vf, af) = runBlocking { withTimeout(10_000) { downloader.transfer(plan, work) {} } }
                assertTrue("Completed video with changed URL must be re-downloaded", server.requests.any { it.path == "/137" && it.range == 0 until half })
                assertArrayEquals(sha256(newData), sha256(vf))
                assertArrayEquals(sha256(newData), sha256(requireNotNull(af)))
            }
        }

        run {
            val work = temp.newFolder("fresh-no-validator-changing-content")
            val hits = AtomicInteger()
            FlexibleRangeServer(mapOf("137" to oldData)) { req ->
                val payload = if (hits.getAndIncrement() == 0) oldData else newData
                req.sendFullRange(206, payload, req.range.first, req.range.last, keepAlive = true)
            }.use { server ->
                val (file, _) = runBlocking {
                    withTimeout(10_000) {
                        downloader.transfer(planForUrl("${server.url}/137", total.toLong()), work) {}
                    }
                }
                val result = file.readBytes()
                assertTrue(
                    "Unverifiable transfer must use a single uninterrupted response (never mix old and new bytes)",
                    result.contentEquals(oldData) || result.contentEquals(newData)
                )
            }
        }

        run {
            val singleTotal = 1_572_864
            val singleA = Random(57).nextBytes(singleTotal)
            val singleB = Random(58).nextBytes(singleTotal)
            val hits = AtomicInteger()
            val work = temp.newFolder("single-chunk-slow-headers-no-validator")
            FlexibleRangeServer(mapOf("137" to singleA)) { req ->
                val n = hits.incrementAndGet()
                if (n == 1) {
                    Thread.sleep(500)
                    req.sendFullRange(206, singleA, req.range.first, req.range.last, keepAlive = true)
                } else {
                    req.sendFullRange(206, singleB, req.range.first, req.range.last, keepAlive = true)
                }
            }.use { server ->
                val dl = FastDownloader("unused", "", OkHttpClient.Builder().retryOnConnectionFailure(false).build(), maxWorkers = 2)
                val (file, _) = runBlocking {
                    withTimeout(10_000) {
                        dl.transfer(planForUrl("${server.url}/137", singleTotal.toLong()), work) {}
                    }
                }
                val result = file.readBytes()
                assertTrue(
                    "1.5 MiB unverifiable transfer must not split before headers arrive",
                    result.contentEquals(singleA) || result.contentEquals(singleB)
                )
            }
        }

        run {
            val work = temp.newFolder("stable-redirector-different-resources")
            val redirectHits = AtomicInteger()
            FlexibleRangeServer(mapOf("137" to oldData)) { req ->
                when (req.path) {
                    "/redirect/137" -> {
                        val target = if (redirectHits.getAndIncrement() == 0 && req.range.first == 0) "/resA/137" else "/resB/137"
                        req.sendRedirect(target)
                    }
                    "/resA/137" -> req.sendFullRange(206, oldData, req.range.first, req.range.last, keepAlive = true, etag = "\"1\"")
                    "/resB/137" -> req.sendFullRange(206, newData, req.range.first, req.range.last, keepAlive = true, etag = "\"1\"")
                    else -> req.sendEmptyStatus(404, keepAlive = false)
                }
            }.use { server ->
                val (file, _) = runBlocking {
                    withTimeout(10_000) {
                        downloader.transfer(planForUrl("${server.url}/redirect/137", total.toLong()), work) {}
                    }
                }
                val result = file.readBytes()
                assertTrue(
                    "Redirecting different ranges to different resources with colliding ETags must never splice bytes",
                    result.contentEquals(oldData) || result.contentEquals(newData)
                )
            }
        }
    }

    @Test fun completedStreamRevalidationHonorsRetryAfterWithoutDeletingState() {
        val total = 2 shl 20
        val data = Random(55).nextBytes(total)
        val work = temp.newFolder("revalidate-retry-after")
        val first429Ns = AtomicLong(0L)
        val secondProbeDelayMs = AtomicLong(-1L)
        val hits = AtomicInteger()
        FlexibleRangeServer(mapOf("140" to data)) { req ->
            when (hits.incrementAndGet()) {
                1 -> {
                    first429Ns.set(System.nanoTime())
                    req.sendRawResponse(
                        "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 2\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    )
                }
                else -> {
                    secondProbeDelayMs.compareAndSet(-1L, (System.nanoTime() - first429Ns.get()) / 1_000_000L)
                    req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"a1\"")
                }
            }
        }.use { server ->
            val url = "${server.url}/fresh/140"
            File(work, "stream-140.part").writeBytes(data)
            File(work, "stream-140.chunks").writeText("v1 $total 2\n0\n1\n")
            File(work, "stream-140.meta").writeText(metaText(total, url, "\"a1\""))
            val plan = FastPlan.Audio(
                OutputChoice.Audio(AudioFormat.M4A, null),
                audio.copy(url = url, contentLength = total.toLong(), headers = emptyMap()),
                null,
                info
            )
            val (file, _) = runBlocking {
                withTimeout(10_000) {
                    downloader.transfer(plan, work, verifyIdentityOnResume = true) {}
                }
            }
            assertEquals(2, hits.get())
            assertTrue("Expected Retry-After: 2 honored during revalidation, got ${secondProbeDelayMs.get()} ms",
                secondProbeDelayMs.get() >= 1_800L)
            assertTrue("Revalidation must only probe bytes 0-0", server.requests.all { it.range == 0..0 })
            assertArrayEquals(sha256(data), sha256(file))
        }
    }

    @Test fun truncatedResponseNeverCommitsAsComplete() {
        val total = 1024
        val data = Random(53).nextBytes(total)

        run {
            val work = temp.newFolder("truncated-200-cl")
            FlexibleRangeServer(mapOf("137" to data)) { req ->
                req.sendRawResponse(
                    "HTTP/1.1 200 OK\r\nContent-Length: 2048\r\nConnection: close\r\n\r\n",
                    data
                )
            }.use { server ->
                assertThrows(FastFallbackException::class.java) {
                    runBlocking {
                        withTimeout(5_000) {
                            downloader.transfer(planForUrl("${server.url}/137", total.toLong()), work) {}
                        }
                    }
                }
                val sidecar = File(work, "stream-137.chunks")
                assertTrue(!sidecar.isFile || sidecar.readLines().drop(1).isEmpty())
            }
        }

        run {
            val work = temp.newFolder("truncated-chunked-206")
            val dataB = Random(56).nextBytes(total)
            val attempts = AtomicInteger()
            FlexibleRangeServer(mapOf("137" to data)) { req ->
                if (attempts.incrementAndGet() == 1) {
                    val chunkHex = total.toString(16)
                    req.sendRawResponse(
                        "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-${total - 1}/$total\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n$chunkHex\r\n",
                        data + "\r\n".toByteArray()
                    )
                } else {
                    req.sendFullRange(206, dataB, req.range.first, req.range.last, keepAlive = true)
                }
            }.use { server ->
                val (file, _) = runBlocking {
                    withTimeout(10_000) {
                        downloader.transfer(planForUrl("${server.url}/137", total.toLong()), work) {}
                    }
                }
                assertTrue("Expected retry after premature chunked EOF, got ${attempts.get()}", attempts.get() >= 2)
                assertEquals("Retry after unverifiable truncation must restart from byte 0", 0..total - 1, server.requests.last().range)
                assertArrayEquals("Output must be 100% representation B (never 1023 A + 1 B)", sha256(dataB), sha256(file))
            }
        }
    }

    @Test fun retryAfterIsEnforcedAcrossWorkerRetirementAndRequeue() {
        val total = 10 shl 20
        val data = Random(54).nextBytes(total)
        val chunks = planInitialSegments(total.toLong())
        val chunk0 = chunks[0].first.toInt()..chunks[0].last.toInt()
        val first429Ns = AtomicLong(0L)
        val secondChunk0DelayMs = AtomicLong(-1L)
        val chunk0Hits = AtomicInteger()

        FlexibleRangeServer(mapOf("137" to data)) { req ->
            if (req.range == chunk0) {
                val n = chunk0Hits.incrementAndGet()
                if (n == 1) {
                    first429Ns.set(System.nanoTime())
                    req.sendRawResponse(
                        "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 2\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    )
                } else {
                    val elapsedMs = (System.nanoTime() - first429Ns.get()) / 1_000_000L
                    secondChunk0DelayMs.compareAndSet(-1L, elapsedMs)
                    req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                }
            } else {
                req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
            }
        }.use { server ->
            val work = temp.newFolder("retry-after-requeue")
            val dl = FastDownloader("unused", "", OkHttpClient.Builder().retryOnConnectionFailure(false).build(), maxWorkers = 3)
            val (file, _) = runBlocking {
                withTimeout(15_000) {
                    dl.transfer(planForUrl("${server.url}/137", total.toLong()), work) {}
                }
            }
            assertArrayEquals(sha256(data), sha256(file))
            assertTrue("Expected Retry-After: 2 to be enforced across requeue, got ${secondChunk0DelayMs.get()} ms",
                secondChunk0DelayMs.get() >= 1_800L)
        }
    }

    @Test fun refreshWithDifferentRepresentationRestartsAffectedStreamWithoutSplicing() {
        val total = 10 shl 20
        val dataA = Random(35).nextBytes(total)
        val dataB = Random(36).nextBytes(total)
        val chunks = planInitialSegments(total.toLong())
        assertTrue(chunks.size >= 3)
        val chunk0 = chunks[0].first.toInt()..chunks[0].last.toInt()
        val chunk2 = chunks[2].first.toInt()..chunks[2].last.toInt()

        val fakeFfmpeg = createFakeMuxScript()
        val muxDownloader = FastDownloader(
            fakeFfmpeg.absolutePath, "", OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        )
        for (case in listOf("etag-mismatch", "no-validator")) {
            val work = temp.newFolder("refresh-$case")
            val sidecar = File(work, "tmp/sd-fast/stream-137.chunks")
            val staleFailed = CountDownLatch(1)
            val refreshCalls = AtomicInteger()
            val spec = DownloadSpec(
                request.source.input, emptyList(), "refresh-$case", work, File(work, "job.log"),
                request.copy(streams = StreamPick("137", null, false), embedMetadata = false)
            )
            val staleEtag = if (case == "etag-mismatch") "\"v1\"" else null
            val freshEtag = if (case == "etag-mismatch") "\"v2\"" else null

            FlexibleRangeServer(mapOf("137" to dataA)) { req ->
                when (req.path) {
                    "/stale/137" -> when (req.range) {
                        chunk0 -> req.sendFullRange(206, dataA, req.range.first, req.range.last, keepAlive = true, etag = staleEtag)
                        chunk2 -> {
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (System.nanoTime() < deadline) {
                                if (sidecar.isFile && sidecar.readText().lines().drop(1).contains("0")) break
                                Thread.sleep(10)
                            }
                            staleFailed.countDown()
                            req.sendEmptyStatus(403, keepAlive = false)
                        }
                        else -> {
                            staleFailed.await(5, TimeUnit.SECONDS)
                            req.sendEmptyStatus(403, keepAlive = false)
                        }
                    }
                    "/fresh/137" -> req.sendFullRange(206, dataB, req.range.first, req.range.last, keepAlive = true, etag = freshEtag)
                    else -> req.sendEmptyStatus(404, keepAlive = false)
                }
            }.use { server ->
                runBlocking {
                    withTimeout(15_000) {
                        muxDownloader.download(
                            planForUrl("${server.url}/stale/137", total.toLong()),
                            spec,
                            onForbiddenRefresh = {
                                refreshCalls.incrementAndGet()
                                planForUrl("${server.url}/fresh/137", total.toLong())
                            }
                        ) {}
                    }
                }
                assertEquals(1, refreshCalls.get())
                val freshChunk0 = server.requests.any { it.path == "/fresh/137" && it.range == chunk0 }
                assertTrue("Expected chunk 0 to be re-fetched after $case", freshChunk0)
                val outFile = File(File(work, "outputs.txt").readText().trim())
                assertArrayEquals("Output must match refreshed payload exactly ($case)", sha256(dataB), sha256(outFile))
            }
        }

        run {
            val videoA = Random(37).nextBytes(total)
            val videoB = Random(38).nextBytes(total)
            val audioBytes = Random(39).nextBytes(total)
            val work = temp.newFolder("refresh-two-stream")
            val audioSidecar = File(work, "tmp/sd-fast/stream-140.chunks")
            val videoSidecar = File(work, "tmp/sd-fast/stream-137.chunks")
            val staleFailed = CountDownLatch(1)
            FlexibleRangeServer(mapOf("137" to videoA, "140" to audioBytes)) { req ->
                when (req.path) {
                    "/stale/137" -> when (req.range) {
                        chunk0 -> req.sendFullRange(206, videoA, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
                        chunk2 -> {
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (System.nanoTime() < deadline) {
                                if (videoSidecar.isFile && videoSidecar.readText().lines().drop(1).contains("0") &&
                                    audioSidecar.isFile && audioSidecar.readText().lines().drop(1).contains("0")) break
                                Thread.sleep(10)
                            }
                            staleFailed.countDown()
                            req.sendEmptyStatus(403, keepAlive = false)
                        }
                        else -> {
                            staleFailed.await(5, TimeUnit.SECONDS)
                            req.sendEmptyStatus(403, keepAlive = false)
                        }
                    }
                    "/stale/140" -> req.sendFullRange(206, audioBytes, req.range.first, req.range.last, keepAlive = true, etag = "\"a1\"")
                    "/fresh/137" -> req.sendFullRange(206, videoB, req.range.first, req.range.last, keepAlive = true, etag = "\"v2\"")
                    "/fresh/140" -> req.sendFullRange(206, audioBytes, req.range.first, req.range.last, keepAlive = true, etag = "\"a1\"")
                    else -> req.sendEmptyStatus(404, keepAlive = false)
                }
            }.use { server ->
                val initialPlan = FastPlan.Video(
                    output,
                    video.copy(url = "${server.url}/stale/137", contentLength = total.toLong(), headers = emptyMap()),
                    audio.copy(url = "${server.url}/stale/140", contentLength = total.toLong(), headers = emptyMap()),
                    false,
                    info
                )
                val refreshedPlan = initialPlan.copy(
                    video = initialPlan.video.copy(url = "${server.url}/fresh/137"),
                    audio = initialPlan.audio!!.copy(url = "${server.url}/fresh/140")
                )
                val dl = FastDownloader("unused", "", OkHttpClient.Builder().retryOnConnectionFailure(false).build())
                val firstErr = assertThrows(FastFallbackException::class.java) {
                    runBlocking { withTimeout(15_000) { dl.transfer(initialPlan, work) {} } }
                }
                assertEquals(403, firstErr.httpStatus)
                val (vf, af) = runBlocking {
                    withTimeout(15_000) {
                        dl.transfer(refreshedPlan, work, verifyIdentityOnResume = true) {}
                    }
                }
                assertArrayEquals(sha256(videoB), sha256(vf))
                assertArrayEquals(sha256(audioBytes), sha256(requireNotNull(af)))
                assertTrue("Changed video must re-fetch chunk 0", server.requests.any { it.path == "/fresh/137" && it.range == chunk0 })
                assertTrue("Changed audio URL must also re-fetch chunk 0", server.requests.any { it.path == "/fresh/140" && it.range == chunk0 })
            }
        }
    }

    @Test fun retryAfterAndConfigurableMaxWorkersBehaveAsBounded() {
        assertEquals(0L, parseRetryAfterMs("0", nowMs = 1_000L, maxMs = 15_000L))
        assertEquals(2_000L, parseRetryAfterMs("2", nowMs = 1_000L, maxMs = 15_000L))
        assertEquals(15_000L, parseRetryAfterMs("999", nowMs = 1_000L, maxMs = 15_000L))
        assertEquals(0L, parseRetryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT", nowMs = 1_700_000_000_000L, maxMs = 15_000L))
        assertNull(parseRetryAfterMs("not-a-date", nowMs = 1_000L, maxMs = 15_000L))

        assertThrows(IllegalArgumentException::class.java) { FastDownloader("unused", "", maxWorkers = 0) }
        assertThrows(IllegalArgumentException::class.java) { FastDownloader("unused", "", maxWorkers = 17) }

        val mp3Args = buildFfmpegAudioArgs(
            "ffmpeg", File("in.mp3"), null, File("out.mp3"),
            AudioFormat.MP3, 128, "MP3", false, null, null, null
        )
        assertTrue(mp3Args.contains("-c:a") && mp3Args[mp3Args.indexOf("-c:a") + 1] == "copy")
        assertFalse(mp3Args.contains("libmp3lame"))

        val data = Random(40).nextBytes(10 shl 20)
        FlexibleRangeServer(mapOf("137" to data)) { req ->
            req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true)
        }.use { server ->
            val work = temp.newFolder("single-worker")
            val single = FastDownloader("unused", "", maxWorkers = 1)
            val (file, _) = runBlocking {
                withTimeout(15_000) {
                    single.transfer(planForUrl("${server.url}/137", data.size.toLong()), work) {}
                }
            }
            assertArrayEquals(sha256(data), sha256(file))
            assertEquals(1, server.peakConcurrent.get())
            assertNull(work.listFiles()?.firstOrNull { it.name.endsWith(".tmp") })
        }
    }

    @Test fun transient502RetriesWithoutCrushingConcurrencyCap() {
        val total = 16 shl 20
        val data = Random(41).nextBytes(total)
        val firstChunk502 = AtomicBoolean(false)
        FlexibleRangeServer(mapOf("137" to data)) { req ->
            if (req.range.first == 0 && firstChunk502.compareAndSet(false, true)) {
                req.sendEmptyStatus(502, keepAlive = true)
            } else {
                req.sendPacedRange(data, req.range.first, req.range.last, 4_000_000L, etag = "\"v1\"")
            }
        }.use { server ->
            val work = temp.newFolder("transient-502")
            val dl = FastDownloader("unused", "", maxWorkers = 6)
            val (file, _) = runBlocking {
                withTimeout(15_000) {
                    dl.transfer(planForUrl("${server.url}/137", total.toLong()), work) {}
                }
            }
            assertTrue(firstChunk502.get())
            assertArrayEquals(sha256(data), sha256(file))
            assertTrue("Expected remaining concurrency to stay healthy after a single 502: peak=${server.peakConcurrent.get()}",
                server.peakConcurrent.get() >= 4)
        }
    }

    @Test fun outageOfSeveralSecondsKeepsProgressAndFinishesByteExact() {
        val total = 32 shl 20
        val data = Random(61).nextBytes(total)
        val offline = AtomicBoolean(false)
        val sent = AtomicLong()
        FlexibleRangeServer(mapOf("137" to data)) { req ->
            if (offline.get()) return@FlexibleRangeServer false
            val keep = req.sendPacedRange(data, req.range.first, req.range.last, 2_000_000L, etag = "\"v1\"")
            sent.addAndGet((req.range.last - req.range.first + 1).toLong())
            keep
        }.use { server ->
            val work = temp.newFolder("outage")
            val port = server.url.substringAfterLast(':')
            val dl = FastDownloader("unused", "", loopbackClient(offline::get))
            val doneBytes = AtomicLong()
            val file = runBlocking {
                withTimeout(45_000) {
                    val transfer = async(Dispatchers.IO) {
                        dl.transfer(planForUrl("http://cdn.test:$port/137", total.toLong()), work) { line ->
                            (Progress.parse(line) as? ProgressLine.Download)?.downloadedBytes?.let(doneBytes::set)
                        }.first
                    }
                    while (doneBytes.get() < total / 3) delay(20)
                    offline.set(true)
                    server.dropConnections()
                    delay(4_000)
                    assertTrue("Transfer must outlive the outage", transfer.isActive)
                    val before = server.requests.size
                    offline.set(false)
                    val result = transfer.await()
                    val refetched = server.requests.drop(before).filter { it.range.first == 0 }
                    assertTrue("Outage must not restart the file: $refetched", refetched.isEmpty())
                    result
                }
            }
            assertArrayEquals(sha256(data), sha256(file))
        }
    }

    @Test fun outagePastTheRetryWindowKeepsStateForTheNextAttempt() {
        val total = 10 shl 20
        val data = Random(62).nextBytes(total)
        val offline = AtomicBoolean(false)
        val chunk0 = planInitialSegments(total.toLong())[0].let { it.first.toInt()..it.last.toInt() }
        val work = temp.newFolder("outage-window")
        val fastDir = File(work, "tmp/sd-fast")
        val sidecar = File(fastDir, "stream-137.chunks")
        val spec = DownloadSpec(
            request.source.input, emptyList(), "outage-window", work, File(work, "job.log"),
            request.copy(streams = StreamPick("137", null, false), embedMetadata = false)
        )
        FlexibleRangeServer(mapOf("137" to data)) { req ->
            if (req.range != chunk0 && req.query == "sig=1") {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < deadline) {
                    if (sidecar.isFile && sidecar.readText().lines().drop(1).contains("0")) break
                    Thread.sleep(10)
                }
                offline.set(true)
                return@FlexibleRangeServer false
            }
            req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = false, etag = "\"v1\"")
        }.use { server ->
            val port = server.url.substringAfterLast(':')
            val dl = FastDownloader(
                createFakeMuxScript().absolutePath, "", loopbackClient(offline::get), maxWorkers = 3, retryWindowMs = 1_000L
            )
            assertThrows(TransferInterruptedException::class.java) {
                runBlocking {
                    withTimeout(15_000) { dl.download(planForUrl("http://cdn.test:$port/137?sig=1", total.toLong()), spec) {} }
                }
            }
            assertTrue("A network failure must keep finished chunks", sidecar.readLines().drop(1).contains("0"))

            offline.set(false)
            runBlocking {
                withTimeout(15_000) { dl.download(planForUrl("http://cdn.test:$port/137?sig=2", total.toLong()), spec) {} }
            }
            assertFalse(server.requests.any { it.query == "sig=2" && it.range.first == 0 })
            assertArrayEquals(sha256(data), sha256(File(File(work, "outputs.txt").readText().trim())))
        }
    }

    @Test fun reSignedUrlResumesFinishedChunksAndRevalidatesFinishedStreams() {
        val total = 2 shl 20
        val half = total / 2
        val videoData = Random(63).nextBytes(total)
        val audioData = Random(64).nextBytes(total)
        val modified = "Mon, 07 Dec 2026 07:05:04 GMT"

        fun resume(name: String, savedQuery: String, savedHost: String, freshQuery: String, freshHost: String, audioModified: String) =
            FlexibleRangeServer(mapOf("137" to videoData, "140" to audioData)) { req ->
                val isVideo = "itag=137" in req.query
                val stamp = if (!isVideo && "sig=new" in req.query) audioModified else modified
                req.sendFullRange(
                    206, if (isVideo) videoData else audioData, req.range.first, req.range.last,
                    keepAlive = true, lastModified = stamp
                )
            }.use { server ->
                val port = server.url.substringAfterLast(':')
                fun plan(host: String, query: String) = FastPlan.Video(
                    output,
                    video.copy(url = "http://$host:$port/videoplayback?itag=137&$query", contentLength = total.toLong(), headers = emptyMap()),
                    audio.copy(url = "http://$host:$port/videoplayback?itag=140&$query", contentLength = total.toLong(), headers = emptyMap()),
                    false,
                    info
                )
                val work = temp.newFolder(name)
                val dl = FastDownloader("unused", "", loopbackClient())
                runBlocking { withTimeout(10_000) { dl.transfer(plan(savedHost, savedQuery), work) {} } }
                File(work, "stream-137.chunks").writeText("v1 $total 2\n0\n")
                val before = server.requests.size
                val (vf, af) = runBlocking { withTimeout(10_000) { dl.transfer(plan(freshHost, freshQuery), work) {} } }
                assertArrayEquals(sha256(videoData), sha256(vf))
                assertArrayEquals(sha256(audioData), sha256(requireNotNull(af)))
                val later = server.requests.drop(before)
                later.filter { "itag=137" in it.query }.map { it.range } to later.filter { "itag=140" in it.query }.map { it.range }
            }

        val missing = listOf(half until total)
        val probe = listOf(0..0)
        val saved = "lmt=17&clen=$total&sig=old&expire=1"
        val signedAgain = "lmt=17&clen=$total&sig=new&expire=2"
        assertEquals("Same host, new signature", missing to probe,
            resume("resign-same-host", saved, "rr1.test", signedAgain, "rr1.test", modified))
        assertEquals("YouTube may answer from another host", missing to probe,
            resume("resign-youtube-host", saved, "rr1.googlevideo.com", signedAgain, "rr5.googlevideo.com", modified))

        val (reuploadedVideo, reuploadedAudio) = resume(
            "resign-youtube-other-file", saved, "rr1.googlevideo.com",
            "lmt=18&clen=$total&sig=new&expire=2", "rr1.googlevideo.com", modified
        )
        assertTrue("Another lmt is another file: $reuploadedVideo", reuploadedVideo.any { it.first == 0 && it.last > 0 })
        assertTrue("Another lmt is another file: $reuploadedAudio", reuploadedAudio.any { it.first == 0 && it.last > 0 })

        val (_, otherHostAudio) = resume("resign-unknown-host", saved, "rr1.test", signedAgain, "rr5.test", modified)
        assertTrue("Last-Modified alone cannot vouch for another host: $otherHostAudio", otherHostAudio.any { it.first == 0 && it.last > 0 })

        val (_, changedAudio) = resume(
            "resign-changed-audio", saved, "rr1.test", signedAgain, "rr1.test", "Tue, 08 Dec 2026 07:05:04 GMT"
        )
        assertTrue("A finished stream whose file changed must restart: $changedAudio", changedAudio.any { it.first == 0 && it.last > 0 })
    }

    @Test fun interruptedChunkResumesFromItsSavedBytes() {
        val total = 24 shl 20
        val data = Random(68).nextBytes(total)
        FlexibleRangeServer(mapOf("137" to data)) { req ->
            req.sendPacedRange(data, req.range.first, req.range.last, 12_000_000L, etag = "\"v1\"")
        }.use { server ->
            val work = temp.newFolder("partial-chunk")
            val dl = FastDownloader("unused", "", maxWorkers = 1)
            val doneBytes = AtomicLong()
            runBlocking {
                val job = launch(Dispatchers.IO) {
                    dl.transfer(planForUrl("${server.url}/137?sig=1", total.toLong()), work) { line ->
                        (Progress.parse(line) as? ProgressLine.Download)?.downloadedBytes?.let(doneBytes::set)
                    }
                }
                withTimeout(10_000) { while (doneBytes.get() < total / 2) delay(10) }
                job.cancelAndJoin()
            }
            val before = server.requests.size
            val (file, _) = runBlocking {
                withTimeout(15_000) { dl.transfer(planForUrl("${server.url}/137?sig=2", total.toLong()), work) {} }
            }
            val resumedAt = server.requests.drop(before).minOf { it.range.first }
            assertTrue("The second chunk must resume mid-way, not at ${8 shl 20}: $resumedAt", resumedAt >= (total * 0.45).toInt())
            assertArrayEquals(sha256(data), sha256(file))
        }
    }

    @Test fun identicalMirrorsStayParallelButUnprovenOnesNeverSplice() {
        val total = 12 shl 20
        val data = Random(65).nextBytes(total)
        val other = Random(66).nextBytes(total)
        val modified = "Wed, 03 Dec 2014 05:27:21 GMT"

        fun run(name: String, mirrorData: ByteArray, mirrorModified: String?): Pair<ByteArray, List<IntRange>> {
            val hops = AtomicInteger()
            fun serve(req: FlexRequest, payload: ByteArray, stamp: String?) = req.sendPacedRange(
                payload, req.range.first, req.range.last, 8_000_000L, etag = "\"547e9f39\"", lastModified = stamp
            )
            return FlexibleRangeServer(mapOf("137" to data)) { serve(it, data, modified.takeIf { mirrorModified != null }) }.use { first ->
                FlexibleRangeServer(mapOf("137" to mirrorData)) { serve(it, mirrorData, mirrorModified) }.use { second ->
                    FlexibleRangeServer(mapOf("137" to data)) { req ->
                        val target = if (hops.incrementAndGet() % 2 == 0) second else first
                        req.sendRedirect("${target.url}/0/items/137")
                    }.use { redirector ->
                        val (file, _) = runBlocking {
                            withTimeout(20_000) {
                                downloader.transfer(planForUrl("${redirector.url}/download/137", total.toLong()), temp.newFolder(name)) {}
                            }
                        }
                        if (mirrorModified == modified) {
                            assertTrue("Both mirrors must serve ranges", first.requests.isNotEmpty() && second.requests.isNotEmpty())
                        }
                        sha256(file) to redirector.requests.map { it.range }
                    }
                }
            }
        }

        val whole = 0 until total
        val (mirrored, ranges) = run("mirror-identical", data, modified)
        assertArrayEquals(sha256(data), mirrored)
        assertFalse("Identical mirrors must not collapse to one connection: $ranges", whole in ranges)

        for ((name, stamp) in listOf("mirror-etag-only" to null, "mirror-other-date" to "Thu, 04 Dec 2014 05:27:21 GMT")) {
            val (hash, _) = run(name, other, stamp)
            assertTrue("$name must be one whole file, never a mix",
                hash.contentEquals(sha256(data)) || hash.contentEquals(sha256(other)))
        }
    }

    @Test fun scopedCookiesFollowSubdomainRedirectsButRawHeadersDoNot() {
        val data = Random(67).nextBytes(4096)
        val cdnHeaders = ConcurrentLinkedQueue<Map<String, String>>()
        FlexibleRangeServer(mapOf("137" to data)) { req ->
            cdnHeaders.add(req.headers)
            req.sendFullRange(206, data, req.range.first, req.range.last, keepAlive = true, etag = "\"v1\"")
        }.use { cdn ->
            val cdnPort = cdn.url.substringAfterLast(':')
            fun fetch(name: String, host: String, cookies: List<Cookie>) =
                FlexibleRangeServer(mapOf("137" to data)) { it.sendRedirect("http://$host:$cdnPort/f") }.use { origin ->
                    cdnHeaders.clear()
                    val stream = video.copy(
                        url = "http://www.site.test:${origin.url.substringAfterLast(':')}/f",
                        contentLength = data.size.toLong(),
                        headers = mapOf("Cookie" to "raw=leak", "Authorization" to "Bearer secret", "X-Custom" to "private"),
                        cookies = cookies
                    )
                    runBlocking {
                        withTimeout(10_000) {
                            FastDownloader("unused", "", loopbackClient())
                                .transfer(FastPlan.Video(output, stream, null, false, info), temp.newFolder(name)) {}
                        }
                    }
                    cdnHeaders.toList().also { all ->
                        assertTrue(all.isNotEmpty())
                        assertTrue("Private headers crossed origins: $all", all.none { "authorization" in it || "x-custom" in it })
                    }
                }

            val jar = listOf(
                Cookie.Builder().name("tok").value("1").domain("site.test").path("/").build(),
                Cookie.Builder().name("host").value("no").hostOnlyDomain("www.site.test").path("/").build()
            )
            assertTrue(fetch("cookie-subdomain", "cdn.site.test", jar).all { it["cookie"] == "tok=1" })
            assertTrue(fetch("cookie-foreign", "cdn.other.test", jar).none { "cookie" in it })
            assertTrue(fetch("cookie-raw", "cdn.site.test", emptyList()).none { "cookie" in it })
        }
    }

    private fun findExecutableOnPath(name: String): String? {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val candidates = if (isWindows) listOf("$name.exe", name) else listOf(name)
        val pathDirs = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        for (dir in pathDirs) {
            if (dir.isBlank()) continue
            for (candidate in candidates) {
                val file = File(dir, candidate)
                if (file.isFile && file.canExecute()) return file.absolutePath
            }
        }
        return null
    }

    private fun runTool(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val exit = process.waitFor()
        assertEquals("Command failed (${command.joinToString(" ")}): $output", 0, exit)
        return output
    }

    private fun audioPacketHash(ffmpegExe: String, media: File): String =
        runTool(ffmpegExe, "-v", "error", "-i", media.path, "-map", "0:a:0", "-c", "copy", "-f", "hash", "-").trim()

    private fun createFakeAudioMuxScript(coverCopyTarget: File): File {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        return if (isWindows) {
            temp.newFile("fake-audio-ffmpeg-${System.nanoTime()}.cmd").apply {
                writeText(
                    "@echo off\r\n" +
                        "set \"src=%~7\"\r\n" +
                        "set \"cov=%~9\"\r\n" +
                        "copy /b \"%cov%\" \"${coverCopyTarget.absolutePath}\" >nul\r\n" +
                        ":loop\r\n" +
                        "if \"%~1\"==\"\" goto done\r\n" +
                        "set \"last=%~1\"\r\n" +
                        "shift\r\n" +
                        "goto loop\r\n" +
                        ":done\r\n" +
                        "copy /b \"%src%\" \"%last%\" >nul\r\n"
                )
            }
        } else {
            temp.newFile("fake-audio-ffmpeg-${System.nanoTime()}.sh").apply {
                writeText(
                    "#!/bin/sh\n" +
                        "src=\"\$7\"\n" +
                        "cov=\"\$9\"\n" +
                        "cp \"\$cov\" \"${coverCopyTarget.absolutePath}\"\n" +
                        "for last in \"\$@\"; do :; done\n" +
                        "cp \"\$src\" \"\$last\"\n"
                )
                setExecutable(true)
            }
        }
    }

    private fun createFakeMuxScript(): File {
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val script = if (isWindows) {
            temp.newFile("fake-ffmpeg.cmd").apply {
                writeText(
                    "@echo off\r\n" +
                        "set \"src=%~7\"\r\n" +
                        ":loop\r\n" +
                        "if \"%~1\"==\"\" goto done\r\n" +
                        "set \"last=%~1\"\r\n" +
                        "shift\r\n" +
                        "goto loop\r\n" +
                        ":done\r\n" +
                        "copy /b \"%src%\" \"%last%\" >nul\r\n"
                )
            }
        } else {
            temp.newFile("fake-ffmpeg.sh").apply {
                writeText("#!/bin/sh\nsrc=\"\$7\"\nfor last in \"\$@\"; do :; done\ncp \"\$src\" \"\$last\"\n")
                setExecutable(true)
            }
        }
        return script
    }

    private fun planForUrl(url: String, length: Long): FastPlan.Video = FastPlan.Video(
        output,
        video.copy(url = url, contentLength = length, headers = emptyMap()),
        null,
        false,
        info
    )

    private fun hex(text: String): String =
        sha256(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun metaText(total: Int, url: String, etag: String?): String {
        val parsed = url.toHttpUrl()
        val origin = hex("${parsed.scheme}://${parsed.host}:${parsed.port}")
        return "v3\ntotal=$total\nurlHash=${hex(url)}\norigin=$origin\nresource=${hex(parsed.encodedPath)}\n" +
            etag?.let { "etag=$it\n" }.orEmpty()
    }

    /** Resolves every host to loopback, and fails lookups while [offline] as a phone without a network does. */
    private fun loopbackClient(offline: () -> Boolean = { false }): OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (offline()) throw UnknownHostException("offline")
                return listOf(InetAddress.getByName("127.0.0.1"))
            }
        })
        .build()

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

    private data class Received(val id: String, val range: IntRange, val headers: Map<String, String>)

    private class FlexRequest(
        val path: String,
        val query: String,
        val range: IntRange,
        val headers: Map<String, String>,
        val activeConcurrent: Int,
        val socket: Socket,
        val input: BufferedInputStream,
        val output: BufferedOutputStream
    ) {
        fun sendHeaders(
            code: Int,
            start: Int,
            end: Int,
            total: Int,
            keepAlive: Boolean,
            etag: String? = null,
            lastModified: String? = null
        ) {
            val length = end - start + 1
            val text = buildString {
                append("HTTP/1.1 $code Test\r\n")
                append("Content-Length: $length\r\n")
                if (code == 206) append("Content-Range: bytes $start-$end/$total\r\n")
                if (etag != null) append("ETag: $etag\r\n")
                if (lastModified != null) append("Last-Modified: $lastModified\r\n")
                append("Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n\r\n")
            }
            output.write(text.toByteArray())
            output.flush()
        }

        fun sendFullRange(
            code: Int,
            payload: ByteArray,
            start: Int,
            end: Int,
            keepAlive: Boolean,
            etag: String? = null,
            lastModified: String? = null
        ): Boolean {
            sendHeaders(code, start, end, payload.size, keepAlive, etag, lastModified)
            output.write(payload, start, end - start + 1)
            output.flush()
            return keepAlive
        }

        fun sendPacedRange(
            payload: ByteArray, start: Int, end: Int, bytesPerSec: Long, etag: String? = null, lastModified: String? = null
        ): Boolean {
            sendHeaders(206, start, end, payload.size, keepAlive = true, etag = etag, lastModified = lastModified)
            val slice = 32 * 1024
            var offset = start
            var nextNs = System.nanoTime()
            while (offset <= end) {
                val n = minOf(slice, end - offset + 1)
                val dur = (n * 1_000_000_000L) / bytesPerSec
                nextNs = maxOf(System.nanoTime(), nextNs) + dur
                val waitNs = nextNs - System.nanoTime()
                if (waitNs > 1_000_000L) {
                    Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                }
                output.write(payload, offset, n)
                output.flush()
                offset += n
            }
            return true
        }

        fun sendRedirect(location: String): Boolean {
            val text = "HTTP/1.1 302 Found\r\nLocation: $location\r\nContent-Length: 0\r\nConnection: keep-alive\r\n\r\n"
            output.write(text.toByteArray())
            output.flush()
            return true
        }

        fun sendEmptyStatus(code: Int, keepAlive: Boolean): Boolean {
            val text = "HTTP/1.1 $code Test\r\nContent-Length: 0\r\nConnection: ${if (keepAlive) "keep-alive" else "close"}\r\n\r\n"
            output.write(text.toByteArray())
            output.flush()
            return keepAlive
        }

        fun sendRawResponse(headersText: String, body: ByteArray = ByteArray(0)): Boolean {
            output.write(headersText.toByteArray())
            if (body.isNotEmpty()) output.write(body)
            output.flush()
            return false
        }
    }

    private data class RecordedFlexRequest(val path: String, val range: IntRange, val query: String)

    private class FlexibleRangeServer(
        private val data: Map<String, ByteArray>,
        private val handler: (FlexRequest) -> Boolean
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        private val openSockets = ConcurrentLinkedQueue<Socket>()
        private val activeConcurrent = AtomicInteger()
        val peakConcurrent = AtomicInteger()
        val requests = ConcurrentLinkedQueue<RecordedFlexRequest>()
        val url = "http://127.0.0.1:${serverSocket.localPort}"

        init {
            pool.submit {
                while (!serverSocket.isClosed) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: SocketException) {
                        break
                    }
                    openSockets.add(client)
                    pool.submit { serve(client) }
                }
            }
        }

        private fun serve(socket: Socket) {
            try {
                socket.use { sock ->
                    sock.soTimeout = 15_000
                    sock.tcpNoDelay = true
                    val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
                    val output = BufferedOutputStream(sock.getOutputStream(), 256 * 1024)
                    while (!serverSocket.isClosed) {
                        val reqLine = readLine(input) ?: return
                        if (reqLine.isEmpty()) continue
                        val parts = reqLine.split(' ')
                        if (parts.size < 2) return
                        val path = parts[1].substringBefore('?')
                        val query = parts[1].substringAfter('?', "")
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
                        val rangeHeader = headers["range"]
                        val range = if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                            val bounds = rangeHeader.removePrefix("bytes=").split('-')
                            bounds[0].toInt()..bounds[1].toInt()
                        } else {
                            val defaultSize = data.values.firstOrNull()?.size ?: 1
                            0 until defaultSize
                        }
                        requests.add(RecordedFlexRequest(path, range, query))
                        val nowConcurrent = activeConcurrent.incrementAndGet()
                        peakConcurrent.accumulateAndGet(nowConcurrent, ::maxOf)
                        val keep = try {
                            handler(FlexRequest(path, query, range, headers, nowConcurrent, sock, input, output))
                        } catch (_: IOException) {
                            return
                        } finally {
                            activeConcurrent.decrementAndGet()
                        }
                        if (!keep || !keepAlive) return
                    }
                }
            } catch (_: IOException) {
            } finally {
                openSockets.remove(socket)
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

        fun dropConnections() {
            for (sock in openSockets) {
                val _ = runCatching { sock.close() }
            }
        }

        override fun close() {
            serverSocket.close()
            dropConnections()
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private class RangeServer(
        val data: Map<String, ByteArray>,
        val etag: String? = null,
        val respond: (Received) -> Int = { 206 }
    ) : AutoCloseable {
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
                if (etag != null && (code == 206 || code == 200)) append("ETag: $etag\r\n")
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
