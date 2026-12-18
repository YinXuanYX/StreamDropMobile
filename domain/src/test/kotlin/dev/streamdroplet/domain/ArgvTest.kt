package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ArgvTest {
    private val tail = listOf("-J", "--no-playlist", "--flat-playlist", "--lazy-playlist", "-I", "1:200", "--ignore-no-formats-error", "--")
    private val mp4 = DownloadRequest(
        source = SourceRef(
            "https://www.youtube.com/watch?v=aqz-KE-bpKQ", SourceKey("youtube:aqz-KE-bpKQ"), SourceKind.ITEM, SiteKey("youtube.com")
        ),
        output = OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080),
        streams = StreamPick("299", "258", false),
        embedCover = false
    )

    @Test
    fun buildsTheAnalysisCommand() {
        assertEquals(listOf("--ignore-config", "--cache-dir", "/data/no_backup/ytdlp-cache") + tail, Argv.analysis("/data/no_backup/ytdlp-cache"))
    }

    @Test
    fun passesCookiesBeforeTheAnalysisFlags() {
        assertEquals(
            listOf("--ignore-config", "--cache-dir", "/cache", "--cookies", "/attempts/1/cookies.txt") + tail,
            Argv.analysis("/cache", cookies = "/attempts/1/cookies.txt")
        )
    }

    @Test
    fun loadMoreReadsTheNextWindowOfTheCollection() {
        assertEquals(
            listOf(
                "--ignore-config", "--cache-dir", "/cache",
                "-J", "--yes-playlist", "--flat-playlist", "--lazy-playlist", "-I", "201:400", "--"
            ),
            Argv.loadMore("/cache", 201..400)
        )
        assertEquals(listOf("--cookies", "/c.txt"), Argv.loadMore("/cache", 1..2, cookies = "/c.txt").subList(3, 5))
        assertThrows(IllegalArgumentException::class.java) { Argv.loadMore("/cache", 0..200) }
        assertThrows(IllegalArgumentException::class.java) { Argv.loadMore("/cache", 5..4) }
    }

    @Test
    fun buildsTheMp4DownloadCommandInPlanOrder() {
        val expected = listOf(
            "--ignore-config", "--cache-dir", "/cache",
            "--no-playlist", "-I", "1",
            "--no-mtime", "--newline", "--part", "--continue", "-N", "4",
            "--retries", "30", "--fragment-retries", "30",
            "--retry-sleep", "http:exp=1:20", "--retry-sleep", "fragment:exp=1:20",
            "--abort-on-unavailable-fragments",
            "--embed-metadata",
            "--progress-template",
            "download:[sd] %(progress.status)s %(progress.downloaded_bytes)s %(progress.total_bytes)s " +
                "%(progress.total_bytes_estimate)s %(progress.speed)s %(progress.eta)s %(info.format_id)s",
            "--progress-template", "postprocess:[sdpp] %(progress.postprocessor)s %(progress.status)s",
            "-P", "home:/work/job-1", "-P", "temp:/work/job-1/tmp",
            "-o", "%(title,id).150B.%(ext)s",
            "--print-to-file", "after_move:filepath", "/work/job-1/outputs.txt",
            "--print-to-file", "after_move:%(playlist_index|NA)d", "/work/job-1/playlist-index.txt",
            "-f", "299+258/bv*+ba[acodec^=mp4a]/bv*+ba/b",
            "-S", "res:1080,vcodec:h264,acodec:aac",
            "--merge-output-format", "mp4", "--remux-video", "mp4",
            "--postprocessor-args", "Merger+ffmpeg_o:-metadata creation_time=2026-12-09T15:22:00.000000Z",
            "--postprocessor-args", "Metadata+ffmpeg_o:-metadata creation_time=2026-12-09T15:22:00.000000Z",
            "--"
        )

        assertEquals(expected, download(mp4))
        assertEquals(expected, download(mp4, workDir = "/work/job-1/"))
    }

    @Test
    fun bestQualityDropsTheTierFromTheSort() {
        val best = mp4.copy(output = OutputChoice.Video(VideoContainer.MP4, VideoQuality.BEST))

        assertEquals("res,vcodec:h264,acodec:aac", download(best).valueOf("-S"))
    }

    @Test
    fun anAudioTrackWithoutAacIsEncodedDuringTheMerge() {
        val opus = mp4.copy(streams = StreamPick("299", "251", true))

        assertEquals(
            "Merger+ffmpeg_o:-c:v copy -c:a aac -b:a 192k -metadata creation_time=2026-12-09T15:22:00.000000Z",
            download(opus).valueOf("--postprocessor-args")
        )
    }

    @Test
    fun selectorPutsThePickBeforeTheFallback() {
        val fallback = "bv*+ba[acodec^=mp4a]/bv*+ba/b"

        assertEquals("18/$fallback", download(mp4.copy(streams = StreamPick("18", null, false))).valueOf("-f"))
        assertEquals(fallback, download(mp4.copy(streams = null)).valueOf("-f"))
    }

    @Test
    fun coverTagsAndCookiesFollowTheRequest() {
        val cover = download(mp4.copy(embedCover = true))
        val untagged = download(mp4.copy(embedMetadata = false))
        val signedIn = download(mp4, cookies = "/attempts/1/cookies.txt")

        assertEquals(listOf("--embed-thumbnail", "--convert-thumbnails", "jpg", "--"), cover.takeLast(4))
        assertFalse("--embed-metadata" in untagged)
        assertEquals(listOf("--cache-dir", "/cache", "--cookies", "/attempts/1/cookies.txt", "--no-playlist"), signedIn.subList(1, 6))
    }

    @Test
    fun mkvTakesTheBestStreamsAndNoMp4Options() {
        val mkv = mp4.copy(output = OutputChoice.Video(VideoContainer.MKV, VideoQuality.P720), streams = StreamPick("247", "251", false))

        assertEquals(
            listOf("-f", "247+251/bv*+ba/b", "-S", "res:720", "--merge-output-format", "mkv", "--remux-video", "mkv", "--"),
            download(mkv).outputArgs()
        )
        assertEquals("18/bv*+ba/b", download(mkv.copy(streams = StreamPick("18", null, false))).valueOf("-f"))
        assertEquals("bv*+ba/b", download(mkv.copy(streams = null)).valueOf("-f"))
        assertEquals("res", download(mkv.copy(output = OutputChoice.Video(VideoContainer.MKV, VideoQuality.BEST))).valueOf("-S"))
    }

    @Test
    fun webmFallsBackToWebmStreamsOnly() {
        val webm = mp4.copy(output = OutputChoice.Video(VideoContainer.WEBM, VideoQuality.P1080), streams = StreamPick("303", "251", false))
        val fallback = "bv*[ext=webm]+ba[ext=webm]/b[ext=webm]"

        assertEquals(
            listOf("-f", "303+251/$fallback", "-S", "res:1080", "--merge-output-format", "webm", "--remux-video", "webm", "--"),
            download(webm).outputArgs()
        )
        assertEquals("43/$fallback", download(webm.copy(streams = StreamPick("43", null, false))).valueOf("-f"))
        assertEquals(fallback, download(webm.copy(streams = null)).valueOf("-f"))
        assertEquals("res", download(webm.copy(output = OutputChoice.Video(VideoContainer.WEBM, VideoQuality.BEST))).valueOf("-S"))
    }

    @Test
    fun onlyContainersThatHoldACoverEmbedIt() {
        val mkv = mp4.copy(output = OutputChoice.Video(VideoContainer.MKV, VideoQuality.P1080), embedCover = true)
        val webm = mkv.copy(output = OutputChoice.Video(VideoContainer.WEBM, VideoQuality.P1080))

        assertEquals(listOf("--embed-thumbnail", "--convert-thumbnails", "jpg", "--"), download(mkv).takeLast(4))
        assertEquals(download(webm.copy(embedCover = false)), download(webm))
    }

    @Test
    fun mp3EncodesThePickAtTheChosenBitrate() {
        listOf(128, 192, 256, 320).forEach { kbps ->
            assertEquals(
                listOf("-f", "140/ba/b", "-x", "--audio-format", "mp3", "--audio-quality", "${kbps}K", "--"),
                download(audio(AudioFormat.MP3, kbps)).outputArgs()
            )
        }
        assertEquals("ba/b", download(audio(AudioFormat.MP3, 320).copy(streams = null)).valueOf("-f"))
        assertThrows(IllegalArgumentException::class.java) { download(audio(AudioFormat.MP3, null)) }
    }

    @Test
    fun originalM4aPrefersAacAndAsksForNoEncode() {
        val original = audio(AudioFormat.M4A, null)

        assertEquals(
            listOf("-f", "140/ba[acodec^=mp4a]/ba/b", "-x", "--audio-format", "m4a", "--"),
            download(original).outputArgs()
        )
        assertEquals("ba[acodec^=mp4a]/ba/b", download(original.copy(streams = null)).valueOf("-f"))
    }

    @Test
    fun m4aAtABitrateEncodesOnceEvenWhenTheSourceIsAlreadyM4a() {
        listOf(128, 192, 256).forEach { kbps ->
            assertEquals(
                listOf(
                    "-f", "140/ba/b", "-x", "--audio-format", "m4a", "--audio-quality", "${kbps}K",
                    "--postprocessor-args", "ExtractAudio+ffmpeg_o:-c:a aac -b:a ${kbps}k",
                    "--replace-in-metadata", "video:ext", "^m4a$", "mp4", "--"
                ),
                download(audio(AudioFormat.M4A, kbps)).outputArgs()
            )
        }
        assertEquals("ba/b", download(audio(AudioFormat.M4A, 128).copy(streams = null)).valueOf("-f"))
    }

    @Test
    fun opusPrefersAnOpusStream() {
        val opus = audio(AudioFormat.OPUS, null).copy(streams = StreamPick(null, "251", false))

        assertEquals(
            listOf("-f", "251/ba[acodec=opus]/ba/b", "-x", "--audio-format", "opus", "--"),
            download(opus).outputArgs()
        )
        assertEquals(
            listOf("-f", "ba[acodec=opus]/ba/b", "-x", "--audio-format", "opus", "--"),
            download(opus.copy(streams = null)).outputArgs()
        )
    }

    @Test
    fun flacAndWavConvertTheBestStream() {
        listOf(AudioFormat.FLAC to "flac", AudioFormat.WAV to "wav").forEach { (format, name) ->
            val lossless = audio(format, null)

            assertEquals(listOf("-f", "140/ba/b", "-x", "--audio-format", name, "--"), download(lossless).outputArgs())
            assertEquals(
                listOf("-f", "ba/b", "-x", "--audio-format", name, "--"),
                download(lossless.copy(streams = null)).outputArgs()
            )
        }
    }

    @Test
    fun opusFlacAndWavRejectABitrate() {
        listOf(AudioFormat.OPUS, AudioFormat.FLAC, AudioFormat.WAV).forEach { format ->
            assertThrows(IllegalArgumentException::class.java) { download(audio(format, 128)) }
        }
    }

    @Test
    fun audioKeepsTagsAndAddsACoverOnlyWhenAsked() {
        listOf(
            audio(AudioFormat.MP3, 320),
            audio(AudioFormat.M4A, null),
            audio(AudioFormat.M4A, 128),
            audio(AudioFormat.OPUS, null),
            audio(AudioFormat.FLAC, null)
        ).forEach { request ->
            val plain = download(request)

            assertTrue("--embed-metadata" in plain)
            assertEquals(
                plain.dropLast(1) + listOf("--embed-thumbnail", "--convert-thumbnails", "jpg", "--"),
                download(request.copy(embedCover = true))
            )
        }
    }

    @Test
    fun wavKeepsTagsAndNeverEmbedsACover() {
        val wav = audio(AudioFormat.WAV, null)
        val covered = download(wav.copy(embedCover = true))

        assertTrue("--embed-metadata" in covered)
        assertFalse("--embed-thumbnail" in covered)
        assertFalse("--convert-thumbnails" in covered)
        assertEquals(download(wav), covered)
    }

    @Test
    fun formatsTheClaimTimeInUtcWithMicroseconds() {
        assertEquals("2026-12-09T15:22:00.000000Z", Argv.formatUtc(1_796_829_720_000))
        assertEquals("1970-01-01T00:00:00.007000Z", Argv.formatUtc(7))
    }

    @Test
    fun redactionReplacesTheLongestAppPathFirst() {
        val roots = listOf("/data/user/0/dev.streamdroplet", "", "/storage/Android/data/dev.streamdroplet/", "/storage/Android/data/dev.streamdroplet/files/")

        assertEquals(
            "home:<app>/work/1 <app>/cache <app>/no_backup /storage/emulated/0/Movies",
            Argv.redact(
                "home:/storage/Android/data/dev.streamdroplet/files/work/1 /storage/Android/data/dev.streamdroplet/cache " +
                    "/data/user/0/dev.streamdroplet/no_backup /storage/emulated/0/Movies",
                roots
            )
        )
    }

    @Test
    fun redactionStripsSignedParametersAndKeepsTheRest() {
        assertEquals(
            "https://r1.googlevideo.com/videoplayback?expire=<redacted>&itag=299&SIG=<redacted>&lsig=<redacted>&signature=<redacted>&token=<redacted>'",
            Argv.redact("https://r1.googlevideo.com/videoplayback?expire=1765&itag=299&SIG=AOq0&lsig=ALClD&signature=9F.2&token=t%3D1'")
        )
        assertEquals("https://www.youtube.com/watch?v=aqz-KE-bpKQ", Argv.redact("https://www.youtube.com/watch?v=aqz-KE-bpKQ"))
        assertEquals("https://example.com/?design=1", Argv.redact("https://example.com/?design=1"))
    }

    @Test
    fun redactionStripsCookieHeaders() {
        assertEquals(
            "Cookie: <redacted>\nset-cookie: <redacted>\nAccept: */*",
            Argv.redact("Cookie: SID=abc; HSID=def\nset-cookie: LOGIN_INFO=xyz; Secure\nAccept: */*")
        )
    }

    @Test
    fun argvLogLineIsRedactedJson() {
        assertEquals(
            """argv=["-P","home:<app>/work/1","-o","%(title)s \"a\"","https://example.com/?token=<redacted>"]""",
            Argv.formatArgvLogLine(listOf("-P", "home:/data/app/work/1", "-o", "%(title)s \"a\"", "https://example.com/?token=secret"), listOf("/data/app"))
        )
    }

    private fun audio(format: AudioFormat, bitrateKbps: Int?) =
        mp4.copy(output = OutputChoice.Audio(format, bitrateKbps), streams = StreamPick(null, "140", false))

    private fun download(request: DownloadRequest, workDir: String = "/work/job-1", cookies: String? = null) =
        Argv.download(request, "/cache", workDir, "2026-12-09T15:22:00.000000Z", cookies)

    private fun List<String>.outputArgs() = drop(indexOf("-f"))

    private fun List<String>.valueOf(flag: String) = this[indexOf(flag) + 1]
}
